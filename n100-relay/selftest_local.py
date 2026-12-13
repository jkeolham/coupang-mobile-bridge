#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""relay_poller.py 로컬 자체 시험 (인터넷·폰·Apps Script 없이 동작)

가짜 Apps Script 큐와 가짜 Z폴드8 앱을 띄워서 릴레이 계약을 실제 HTTP로 검증합니다.

    python3 selftest_local.py

검증 항목
  1. 토큰이 틀리면 거부되는가
  2. search 작업이 큐 → 릴레이 → 폰 → 결과 보고까지 한 바퀴 도는가
  3. 장바구니(cart_add)는 폰이 5xx를 내도 자동 재시도하지 않는가 (중복 담기 방지)
  4. 결과 보고가 실패해 같은 작업이 다시 배달되면, 다시 실행하지 않고 이전 결과를 보고하는가
"""

import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
RELAY = os.path.join(HERE, "relay_poller.py")
BRIDGE_TOKEN = "test-bridge-token"
DEVICE_TOKEN = "test-device-token"

results = []


def check(name, condition, detail=""):
    results.append((name, bool(condition), detail))
    print(("  PASS  " if condition else "  FAIL  ") + name + ((" — " + detail) if detail and not condition else ""))


# --------------------------------------------------------------------------
# 가짜 Apps Script 큐
# --------------------------------------------------------------------------

class BridgeState:
    def __init__(self):
        self.lock = threading.Lock()
        self.jobs = []           # 대기 작업
        self.served = {}         # job_id -> serve 횟수
        self.repeat = False      # True면 같은 작업을 계속 다시 내줌 (중복 배달 시험)
        self.completions = []    # 릴레이가 올린 결과
        self.last_error = None


def make_bridge_handler(state):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass

        def _send(self, obj, code=200):
            body = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            if q.get("token", [""])[0] != BRIDGE_TOKEN:
                return self._send({"ok": False, "error": "unauthorized"})
            action = q.get("action", ["health"])[0]
            if action == "health":
                return self._send({"ok": True, "queue": {"pending": len(state.jobs)}, "service": "mock"})
            if action == "poll":
                with state.lock:
                    for job in state.jobs:
                        n = state.served.get(job["id"], 0)
                        if state.repeat or n == 0:
                            state.served[job["id"]] = n + 1
                            return self._send({"ok": True, "job": job})
                return self._send({"ok": True, "job": None})
            return self._send({"ok": False, "error": "unknown_action"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length") or 0)
            try:
                body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
            except ValueError:
                return self._send({"ok": False, "error": "bad_json"})
            if body.get("token") != BRIDGE_TOKEN:
                return self._send({"ok": False, "error": "unauthorized"})
            if body.get("action") == "complete":
                with state.lock:
                    state.completions.append(body)
                return self._send({"ok": True, "job_id": body.get("job_id"), "status": "done"})
            return self._send({"ok": False, "error": "unknown_action"})

    return Handler


# --------------------------------------------------------------------------
# 가짜 Z폴드8 앱
# --------------------------------------------------------------------------

class DeviceState:
    def __init__(self):
        self.lock = threading.Lock()
        self.calls = []          # [(path, body)]
        self.fail_paths = set()  # 500 을 낼 경로


def make_device_handler(state):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass

        def _send(self, obj, code=200):
            body = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _auth_ok(self):
            return self.headers.get("Authorization") == "Bearer " + DEVICE_TOKEN

        def do_GET(self):
            if not self._auth_ok():
                return self._send({"ok": False, "error": "unauthorized"}, 401)
            if self.path == "/health":
                return self._send({"ok": True, "webview_ready": True, "tailscale_ip": "100.64.0.2"})
            return self._send({"ok": False, "error": "not_found"}, 404)

        def do_POST(self):
            if not self._auth_ok():
                return self._send({"ok": False, "error": "unauthorized"}, 401)
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
            path = self.path
            with state.lock:
                state.calls.append((path, body))
                failing = path in state.fail_paths
            if failing:
                return self._send({"ok": False, "error": "device exploded"}, 500)
            if path == "/api/search":
                return self._send({
                    "ok": True, "type": "search", "query": body.get("query"), "count": 1,
                    "items": [{"product_id": "7654321", "name": "감자전분 1kg", "price": 5900,
                               "price_text": "5,900원", "rocket": True,
                               "url": "https://www.coupang.com/vp/products/7654321",
                               "image": "https://image.coupang.com/x.jpg"}],
                })
            if path == "/api/cart/add":
                return self._send({"ok": True, "type": "cart_add", "product_id": body.get("product_id"),
                                   "clicked": True, "confirmed": True, "login_required": False})
            return self._send({"ok": True, "type": "unknown"})

    return Handler


def start_server(handler):
    srv = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, srv.server_address[1]


def run_relay(env_file, once=True, extra=None):
    cmd = [sys.executable, RELAY, "--env", env_file, "-v"]
    if once:
        cmd.append("--once")
    if extra:
        cmd.extend(extra)
    started = time.time()
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    return proc, time.time() - started


def write_env(path, bridge_url, device_url, bridge_token=BRIDGE_TOKEN, device_token=DEVICE_TOKEN):
    with open(path, "w", encoding="utf-8") as fh:
        fh.write("\n".join([
            "BRIDGE_URL=" + bridge_url,
            "BRIDGE_TOKEN=" + bridge_token,
            "FOLD8_URL=" + device_url,
            "FOLD8_TOKEN=" + device_token,
            "POLL_INTERVAL=0.2",
            "IDLE_POLL_INTERVAL=0.2",
            "MAX_IDLE_POLL_INTERVAL=0.2",
            "ACTIVE_WINDOW_SEC=5",
            "BRIDGE_TIMEOUT_SEC=5",
            "JOB_TIMEOUT_SEC=5",
            "DEVICE_RETRIES=2",
            "STATE_FILE=" + path + ".state.json",
            "LOG_LEVEL=DEBUG",
            "",
        ]))


def main():
    tmpdir = tempfile.mkdtemp(prefix="coupang-relay-test-")
    env_file = os.path.join(tmpdir, ".env")

    bridge_state = BridgeState()
    device_state = DeviceState()
    bridge_srv, bridge_port = start_server(make_bridge_handler(bridge_state))
    device_srv, device_port = start_server(make_device_handler(device_state))
    bridge_url = "http://127.0.0.1:%d/exec" % bridge_port
    device_url = "http://127.0.0.1:%d" % device_port
    print("가짜 큐 %s / 가짜 폰 %s" % (bridge_url, device_url))

    try:
        # 0) 잘못된 토큰은 거부
        write_env(env_file, bridge_url, device_url, bridge_token="wrong-token")
        proc, _ = run_relay(env_file, extra=["--check"])
        check("잘못된 토큰이면 점검 실패(exit 2)", proc.returncode == 2,
              "returncode=%s out=%s" % (proc.returncode, proc.stdout[-300:]))

        # 정상 토큰으로 .env 재작성
        write_env(env_file, bridge_url, device_url)
        proc, _ = run_relay(env_file, extra=["--check"])
        check("정상 설정이면 점검 통과(exit 0)", proc.returncode == 0,
              "returncode=%s out=%s err=%s" % (proc.returncode, proc.stdout[-400:], proc.stderr[-400:]))

        # 1) search 한 바퀴
        bridge_state.jobs = [{"id": "job_test_0001", "type": "search", "params": {"query": "감자전분", "limit": 3}}]
        proc, elapsed = run_relay(env_file)
        search_calls = [c for c in device_state.calls if c[0] == "/api/search"]
        completion = bridge_state.completions[-1] if bridge_state.completions else {}
        check("search 작업이 폰으로 전달됨", len(search_calls) == 1, "calls=%s" % device_state.calls)
        check("search 파라미터가 그대로 전달됨", search_calls and search_calls[0][1].get("query") == "감자전분")
        check("결과가 큐로 보고됨", completion.get("job_id") == "job_test_0001" and completion.get("ok") is True,
              "completion=%s" % completion)
        check("파싱 결과가 보고에 담김",
              (completion.get("result") or {}).get("items", [{}])[0].get("name") == "감자전분 1kg",
              "result=%s" % (completion.get("result") or {}))
        check("릴레이가 기기 응답 시간을 덧붙임",
              ((completion.get("result") or {}).get("relay") or {}).get("device_attempt") == 1)

        # 2) 장바구니는 5xx 여도 재시도하지 않음
        device_state.calls = []
        device_state.fail_paths = {"/api/cart/add"}
        bridge_state.jobs = [{"id": "job_test_0002", "type": "cart_add",
                              "params": {"product_id": "7654321", "quantity": 1}}]
        run_relay(env_file)
        cart_calls = [c for c in device_state.calls if c[0] == "/api/cart/add"]
        completion = bridge_state.completions[-1] if bridge_state.completions else {}
        check("cart_add 는 5xx 에도 1회만 시도", len(cart_calls) == 1, "calls=%d" % len(cart_calls))
        check("cart_add 실패가 큐에 보고됨", completion.get("job_id") == "job_test_0002" and completion.get("ok") is False,
              "completion=%s" % completion)

        # 3) search 는 네트워크/5xx 오류 시 재시도
        device_state.calls = []
        device_state.fail_paths = {"/api/search"}
        bridge_state.jobs = [{"id": "job_test_0003", "type": "search", "params": {"query": "재시도"}}]
        run_relay(env_file)
        retry_calls = [c for c in device_state.calls if c[0] == "/api/search"]
        check("search 는 5xx 에서 재시도(3회)", len(retry_calls) == 3, "calls=%d" % len(retry_calls))
        device_state.fail_paths = set()

        # 4) 같은 작업이 다시 배달되어도 두 번 실행하지 않음
        device_state.calls = []
        bridge_state.repeat = True
        bridge_state.jobs = [{"id": "job_test_0004", "type": "cart_add", "params": {"product_id": "111"}}]
        run_relay(env_file)
        first_calls = len([c for c in device_state.calls if c[0] == "/api/cart/add"])
        run_relay(env_file)
        second_calls = len([c for c in device_state.calls if c[0] == "/api/cart/add"])
        check("중복 배달 시 폰 호출은 1회뿐", first_calls == 1 and second_calls == 1,
              "first=%d second=%d" % (first_calls, second_calls))
        dup_reports = [c for c in bridge_state.completions if c.get("job_id") == "job_test_0004"]
        check("중복 배달 시 결과는 다시 보고됨", len(dup_reports) == 2, "reports=%d" % len(dup_reports))

    finally:
        bridge_srv.shutdown()
        device_srv.shutdown()

    passed = sum(1 for _, ok, _ in results if ok)
    total = len(results)
    print("\n결과: %d/%d 통과" % (passed, total))
    if passed != total:
        print("실패한 항목을 위에서 확인하세요.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
