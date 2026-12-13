#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
쿠팡 모바일 브리지 — N100 경량 릴레이 폴러
==========================================

    [Apps Script 큐]  <--poll(3~15초)--  이 스크립트  --POST-->  [Z폴드8 앱 :8765]
           ^                                                          |
           +---------------- 결과 보고 (complete) <--------------------+

· 자비스(AI) 개입 없음. 표준 라이브러리만 쓰는 단일 프로세스.
· N100에 외부 포트를 열지 않습니다. 바깥으로 나가는 요청은 Apps Script HTTPS 뿐이고,
  Z폴드8로는 Tailscale 사설 IP(100.x)로만 붙습니다.
· 실제 결제는 절대 하지 않습니다. 검색 / 상품 상세 / 장바구니 담기까지만.

실행 예:
    python3 relay_poller.py --check      # 설정·양쪽 연결 점검
    python3 relay_poller.py --once       # 작업 1건만 처리하고 종료 (테스트)
    python3 relay_poller.py              # 상시 실행 (systemd --user 권장)
"""

import argparse
import json
import logging
import os
import random
import signal
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

VERSION = "1.0.0"
HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_ENV_FILE = os.path.join(HERE, ".env")
DEFAULT_STATE_FILE = os.path.join(HERE, "state", "completed_jobs.json")

# 작업 종류 → Z폴드8 앱 엔드포인트
ENDPOINTS = {
    "search": "/api/search",
    "product": "/api/product",
    "cart_add": "/api/cart/add",
    "open": "/api/open",
    "health": "/health",
}

# 부작용이 있는 작업은 자동 재시도하지 않습니다(장바구니 중복 담기 방지).
NO_AUTO_RETRY = {"cart_add"}

LOG = logging.getLogger("coupang-relay")


# --------------------------------------------------------------------------
# 설정
# --------------------------------------------------------------------------

def load_env_file(path):
    """아주 단순한 KEY=VALUE 파서. 없으면 조용히 넘어갑니다."""
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8") as fh:
        for raw in fh:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("export "):
                line = line[len("export "):].strip()
            if "=" not in line:
                continue
            key, value = line.split("=", 1)
            key = key.strip()
            value = value.strip()
            if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
                value = value[1:-1]
            os.environ.setdefault(key, value)


class Config:
    def __init__(self):
        self.bridge_url = os.environ.get("BRIDGE_URL", "").strip()
        self.bridge_token = os.environ.get("BRIDGE_TOKEN", "").strip()
        self.device_url = os.environ.get("FOLD8_URL", "").strip().rstrip("/")
        self.device_token = os.environ.get("FOLD8_TOKEN", "").strip()
        self.active_interval = float(os.environ.get("POLL_INTERVAL", "3"))
        self.idle_interval = float(os.environ.get("IDLE_POLL_INTERVAL", "10"))
        self.max_idle_interval = float(os.environ.get("MAX_IDLE_POLL_INTERVAL", "15"))
        self.active_window = float(os.environ.get("ACTIVE_WINDOW_SEC", "90"))
        self.bridge_timeout = float(os.environ.get("BRIDGE_TIMEOUT_SEC", "25"))
        self.job_timeout = float(os.environ.get("JOB_TIMEOUT_SEC", "90"))
        self.device_retries = int(os.environ.get("DEVICE_RETRIES", "2"))
        self.state_file = os.environ.get("STATE_FILE", DEFAULT_STATE_FILE).strip() or DEFAULT_STATE_FILE
        self.log_level = os.environ.get("LOG_LEVEL", "INFO").upper()

    def problems(self):
        issues = []
        if not (_is_bridge_url(self.bridge_url)):
            issues.append("BRIDGE_URL 이 비었거나 https 가 아닙니다 (Apps Script 배포 URL .../exec)")
        if not self.bridge_token:
            issues.append("BRIDGE_TOKEN 이 비었습니다 (Apps Script 스크립트 속성의 BRIDGE_TOKEN 과 같은 값)")
        if not self.device_url.startswith("http://"):
            issues.append("FOLD8_URL 이 비었거나 http 가 아닙니다 (예: http://100.101.102.103:8765)")
        if not self.device_token:
            issues.append("FOLD8_TOKEN 이 비었습니다 (Z폴드8 앱 화면에 표시되는 토큰)")
        if self.active_interval <= 0 or self.idle_interval <= 0:
            issues.append("POLL_INTERVAL / IDLE_POLL_INTERVAL 은 0보다 커야 합니다")
        return issues


# --------------------------------------------------------------------------
# HTTP 클라이언트
# --------------------------------------------------------------------------

class HttpError(Exception):
    def __init__(self, message, status=None, body=None, retryable=True):
        super().__init__(message)
        self.status = status
        self.body = body
        self.retryable = retryable


def http_json(url, method="GET", payload=None, headers=None, timeout=20.0):
    """JSON을 주고받는 최소 HTTP 클라이언트.

    Google Apps Script 웹앱은 302로 응답을 넘기기 때문에 리다이렉트 추적이 필수입니다.
    urllib은 302 + POST를 GET으로 바꿔 따라가므로 `curl -sL`과 같은 동작이 됩니다.
    """
    data = None
    hdrs = {"Accept": "application/json", "User-Agent": "coupang-relay/%s" % VERSION}
    if headers:
        hdrs.update(headers)
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json; charset=utf-8"

    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            status = resp.status
    except urllib.error.HTTPError as err:  # 4xx/5xx
        body = ""
        try:
            body = err.read().decode("utf-8", "replace")
        except Exception:
            pass
        raise HttpError("HTTP %s: %s" % (err.code, body[:300]), status=err.code, body=body,
                        retryable=(err.code >= 500 or err.code == 429))
    except (urllib.error.URLError, socket.timeout, TimeoutError, ConnectionError) as err:
        raise HttpError("연결 실패: %s" % (err,), retryable=True)
    except OSError as err:
        raise HttpError("네트워크 오류: %s" % (err,), retryable=True)

    if not raw.strip():
        return {"ok": True, "status": status, "raw": ""}
    try:
        return json.loads(raw)
    except ValueError:
        raise HttpError("JSON 이 아닌 응답: %s" % raw[:200], status=status, body=raw, retryable=True)


# --------------------------------------------------------------------------
# Apps Script 큐
# --------------------------------------------------------------------------

class BridgeClient:
    def __init__(self, cfg):
        self.cfg = cfg

    def _url(self, **params):
        query = {"token": self.cfg.bridge_token}
        query.update({k: v for k, v in params.items() if v is not None})
        sep = "&" if "?" in self.cfg.bridge_url else "?"
        return self.cfg.bridge_url + sep + urllib.parse.urlencode(query)

    def _post(self, body):
        body = dict(body)
        body.setdefault("token", self.cfg.bridge_token)
        return http_json(self.cfg.bridge_url, method="POST", payload=body,
                         timeout=self.cfg.bridge_timeout)

    def health(self):
        return http_json(self._url(action="health"), timeout=self.cfg.bridge_timeout)

    def poll(self):
        return http_json(self._url(action="poll"), timeout=self.cfg.bridge_timeout)

    def complete(self, job_id, ok, result=None, error=None):
        return self._post({"action": "complete", "job_id": job_id, "ok": bool(ok),
                           "result": result, "error": error})


# --------------------------------------------------------------------------
# Z폴드8 앱
# --------------------------------------------------------------------------

class DeviceClient:
    def __init__(self, cfg):
        self.cfg = cfg
        self.base = cfg.device_url

    def _headers(self):
        return {"Authorization": "Bearer %s" % self.cfg.device_token}

    def health(self):
        return http_json(self.base + "/health", headers=self._headers(), timeout=10.0)

    def call(self, job_type, params):
        endpoint = ENDPOINTS.get(job_type)
        if not endpoint:
            raise HttpError("알 수 없는 작업 종류: %s" % job_type, retryable=False)
        if job_type == "health":
            return http_json(self.base + endpoint, headers=self._headers(), timeout=10.0)
        return http_json(self.base + endpoint, method="POST", payload=params or {},
                         headers=self._headers(), timeout=self.cfg.job_timeout)


# --------------------------------------------------------------------------
# 중복 실행 방지 원장
# --------------------------------------------------------------------------

class CompletedLedger:
    """결과 보고가 실패해 같은 작업이 다시 배달될 때, 다시 실행하지 않고
    이전 결과를 그대로 보고하기 위한 작은 파일 원장입니다."""

    LIMIT = 200

    def __init__(self, path):
        self.path = path
        self.items = {}
        self._load()

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                self.items = data
        except (OSError, ValueError):
            self.items = {}

    def get(self, job_id):
        return self.items.get(job_id)

    def put(self, job_id, ok, result, error):
        self.items[job_id] = {"ok": bool(ok), "result": result, "error": error,
                              "at": int(time.time())}
        if len(self.items) > self.LIMIT:
            for key in sorted(self.items, key=lambda k: self.items[k].get("at", 0))[:len(self.items) - self.LIMIT]:
                self.items.pop(key, None)
        try:
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(self.items, fh, ensure_ascii=False)
            os.replace(tmp, self.path)
        except OSError as err:
            LOG.warning("원장 저장 실패(무시하고 계속): %s", err)


# --------------------------------------------------------------------------
# 작업 실행
# --------------------------------------------------------------------------

def execute_job(cfg, device, job):
    """작업 1건을 Z폴드8에 보내고 (ok, result, error) 를 돌려줍니다."""
    job_type = job.get("type")
    params = job.get("params") or {}
    attempts = max(1, cfg.device_retries + 1)
    last_error = None

    for attempt in range(1, attempts + 1):
        started = time.time()
        try:
            response = device.call(job_type, params)
            elapsed_ms = int((time.time() - started) * 1000)
            LOG.info("기기 응답 job=%s type=%s %dms ok=%s", job.get("id"), job_type,
                     elapsed_ms, response.get("ok"))
            if isinstance(response, dict):
                response.setdefault("relay", {})
                if isinstance(response["relay"], dict):
                    response["relay"].update({"elapsed_ms": elapsed_ms,
                                              "device_attempt": attempt,
                                              "device_url": cfg.device_url})
            return True, response, None
        except HttpError as err:
            last_error = str(err)
            LOG.warning("기기 요청 실패(%d/%d) job=%s: %s", attempt, attempts, job.get("id"), err)
            if not err.retryable or job_type in NO_AUTO_RETRY or attempt >= attempts:
                break
            time.sleep(1.5 * attempt)
        except Exception as err:  # 예상 못한 예외도 작업 전체를 막지 않게
            last_error = "예기치 않은 오류: %s" % err
            LOG.exception("기기 요청 예외 job=%s", job.get("id"))
            break

    return False, None, last_error or "기기 응답 없음"


def process_job(cfg, bridge, device, ledger, job):
    job_id = job.get("id")
    cached = ledger.get(job_id)
    if cached:
        LOG.info("이미 처리한 작업 재배달 → 이전 결과 재보고 job=%s", job_id)
        _report(bridge, job_id, cached.get("ok", False), cached.get("result"), cached.get("error"))
        return

    ok, result, error = execute_job(cfg, device, job)
    ledger.put(job_id, ok, result, error)
    _report(bridge, job_id, ok, result, error)


def _report(bridge, job_id, ok, result, error):
    for attempt in range(1, 4):
        try:
            resp = bridge.complete(job_id, ok, result, error)
            if resp.get("ok"):
                LOG.info("결과 보고 완료 job=%s ok=%s", job_id, ok)
                return
            LOG.warning("결과 보고 거부 job=%s: %s", job_id, resp)
            return
        except HttpError as err:
            LOG.warning("결과 보고 실패(%d/3) job=%s: %s", attempt, job_id, err)
            if not err.retryable:
                return
            time.sleep(2 * attempt)


# --------------------------------------------------------------------------
# 메인 루프
# --------------------------------------------------------------------------

class Relay:
    def __init__(self, cfg):
        self.cfg = cfg
        self.bridge = BridgeClient(cfg)
        self.device = DeviceClient(cfg)
        self.ledger = CompletedLedger(cfg.state_file)
        self.running = True
        self.empty_polls = 0
        self.last_activity = 0.0
        self.bridge_failures = 0

    def stop(self, *_args):
        self.running = False
        LOG.info("종료 신호를 받았습니다. 현재 작업을 마치고 멈춥니다.")

    def sleep(self, seconds):
        end = time.time() + seconds
        while self.running and time.time() < end:
            time.sleep(min(0.5, max(0.0, end - time.time())))

    def next_interval(self):
        if time.time() - self.last_activity < self.cfg.active_window:
            return self.cfg.active_interval
        # 유휴 상태에서는 서서히 간격을 늘려 Apps Script 호출량을 아낍니다.
        step = min(self.empty_polls, 4)
        return min(self.cfg.max_idle_interval, self.cfg.idle_interval + step)

    def cycle(self):
        """폴링 1회. 처리한 작업 수를 돌려줍니다."""
        try:
            resp = self.bridge.poll()
        except HttpError as err:
            self.bridge_failures += 1
            wait = min(60, 5 * self.bridge_failures)
            LOG.error("큐 폴링 실패(%d회 연속): %s → %d초 뒤 재시도", self.bridge_failures, err, wait)
            self.sleep(wait)
            return 0
        self.bridge_failures = 0

        if not resp.get("ok"):
            LOG.error("큐 응답 오류: %s", resp)
            self.sleep(10)
            return 0

        job = resp.get("job")
        if not job:
            self.empty_polls += 1
            LOG.debug("대기 중인 작업 없음 (연속 %d회)", self.empty_polls)
            return 0

        self.empty_polls = 0
        self.last_activity = time.time()
        LOG.info("작업 수신 id=%s type=%s attempts=%s params=%s",
                 job.get("id"), job.get("type"), job.get("attempts"),
                 json.dumps(job.get("params") or {}, ensure_ascii=False)[:300])
        try:
            process_job(self.cfg, self.bridge, self.device, self.ledger, job)
        except Exception:
            LOG.exception("작업 처리 중 예외 job=%s", job.get("id"))
            _report(self.bridge, job.get("id"), False, None, "relay 내부 오류")
        return 1

    def run(self, once=False):
        LOG.info("릴레이 시작 v%s | 큐=%s | 폰=%s | 간격=%.1fs(유휴 %.1f~%.1fs)",
                 VERSION, _mask(self.cfg.bridge_url), self.cfg.device_url,
                 self.cfg.active_interval, self.cfg.idle_interval, self.cfg.max_idle_interval)
        while self.running:
            handled = self.cycle()
            if once:
                return handled
            if handled:
                self.sleep(self.cfg.active_interval)
            else:
                self.sleep(self.next_interval())
        return 0


def check(cfg):
    """설정과 양쪽 연결을 점검합니다."""
    problems = cfg.problems()
    if problems:
        for p in problems:
            print("[설정 오류] %s" % p)
        print("\n.env 파일을 확인하세요. 예시: %s" % os.path.join(HERE, ".env.example"))
        return 2

    print("[1/2] Apps Script 큐 확인...")
    try:
        health = BridgeClient(cfg).health()
    except HttpError as err:
        print("  실패: %s" % err)
        return 2
    if not health.get("ok"):
        print("  실패: %s (토큰이 맞는지 확인)" % health)
        return 2
    print("  OK: %s" % json.dumps(health.get("queue"), ensure_ascii=False))

    print("[2/2] Z폴드8 앱 확인 (%s)... " % cfg.device_url)
    try:
        dev = DeviceClient(cfg).health()
    except HttpError as err:
        print("  실패: %s" % err)
        print("  확인: ① 폰에서 브리지 서버 스위치가 켜져 있나 ② Tailscale 둘 다 연결됐나")
        print("        ③ FOLD8_URL 의 IP:포트(8765)가 폰 화면 표시와 같은가 ④ 토큰이 같은가")
        return 2
    if not dev.get("ok", True):
        print("  실패: %s" % dev)
        return 2
    print("  OK: %s" % json.dumps({k: v for k, v in dev.items() if k != "ok"}, ensure_ascii=False)[:400])
    print("\n모두 정상입니다. `python3 relay_poller.py` 로 상시 실행하세요.")
    return 0


def _is_bridge_url(url):
    if url.startswith("https://"):
        return True
    # 로컬 시험(selftest_local.py)용 예외
    return url.startswith("http://127.0.0.1") or url.startswith("http://localhost")


def _mask(url):
    if not url:
        return "(없음)"
    return url[:60] + ("…" if len(url) > 60 else "")


def main(argv=None):
    parser = argparse.ArgumentParser(description="쿠팡 모바일 브리지 N100 릴레이 폴러")
    parser.add_argument("--env", default=DEFAULT_ENV_FILE, help=".env 파일 경로")
    parser.add_argument("--once", action="store_true", help="작업 1건만 처리하고 종료")
    parser.add_argument("--check", action="store_true", help="설정·연결 점검만 하고 종료")
    parser.add_argument("--verbose", "-v", action="store_true", help="디버그 로그")
    parser.add_argument("--version", action="version", version="coupang-relay " + VERSION)
    args = parser.parse_args(argv)

    load_env_file(args.env)
    cfg = Config()

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else getattr(logging, cfg.log_level, logging.INFO),
        format="%(asctime)s %(levelname)-7s %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )

    if args.check:
        return check(cfg)

    problems = cfg.problems()
    if problems:
        for p in problems:
            LOG.error("[설정 오류] %s", p)
        LOG.error(".env 를 채운 뒤 다시 실행하세요 (%s)", os.path.join(HERE, ".env.example"))
        return 2

    relay = Relay(cfg)
    signal.signal(signal.SIGTERM, relay.stop)
    signal.signal(signal.SIGINT, relay.stop)
    relay.run(once=args.once)
    LOG.info("릴레이 종료")
    return 0


if __name__ == "__main__":
    sys.exit(main())
