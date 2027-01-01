#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""대한항공 모바일 브리지 — 메이(사용자 쪽 클라이언트)용 명령줄 도구 (v2.13)

쿠팡 모바일 브리지 앱(v2.13+)의 대한항공 엔진(kal_* 작업)을 Apps Script 큐로 호출합니다.

    python3 may-client/koreanair_bridge.py kal-status
    python3 may-client/koreanair_bridge.py kal-search ICN NRT 2026-12-30 --adults 1 --cabin economy
    python3 may-client/koreanair_bridge.py kal-search ICN NRT 2026-12-30 --return-date 2027-01-05 --trip-type RT --award
    python3 may-client/koreanair_bridge.py kal-mileage
    python3 may-client/koreanair_bridge.py kal-reservations [--pnr ABC123 --depart-date 2027-01-10 --passenger-name HONG/GILDONG]
    python3 may-client/koreanair_bridge.py kal-book-prepare --json booking.json
    python3 may-client/koreanair_bridge.py kal-issue --json booking.json            # confirm 없음 → needs_confirm (결제 안 함)
    python3 may-client/koreanair_bridge.py kal-issue --json booking.json --confirm  # 사용자 인증 화면이면 awaiting_user_auth
    python3 may-client/koreanair_bridge.py kal-navigate https://www.koreanair.com/
    python3 may-client/koreanair_bridge.py kal-dom-snapshot [--selector css] [--limit 1500]

안전 규칙
  · 카드번호·CVC·비밀번호·PIN 같은 민감값은 이 도구가 먼저 거부합니다(큐로 보내지 않음).
    결제·인증 입력은 Z폴드8 앱 화면에서 사용자가 직접 합니다.
  · kal-issue 는 --confirm 이 있어야만 confirm=true 를 붙입니다. 없으면 앱이 결제 버튼을 누르지 않고
    needs_confirm + 최종 금액/구간 요약을 돌려줍니다.
  · --confirm 뒤에도 사용자 직접 인증(3DS·간편인증·보안키패드·카드 입력) 화면이면 앱이
    awaiting_user_auth 로 핸드오프(앱 전면 + 알림)합니다. 사용자가 폰에서 인증을 마친 뒤 같은 명령을 다시
    보내면 발권 결과(PNR·e-티켓)를 확인합니다(이미 발권 완료면 다시 결제를 누르지 않음).

Apps Script 재배포 전(--legacy)
  · kal-status --legacy  → health 작업의 koreanair 필드 조회(재배포 전에도 동작)
  · kal-search --legacy  → 기존 type search + params.site="koreanair"
  · kal-navigate --legacy → 기존 type open + params.site="koreanair"
  나머지 kal_* 는 Apps Script ALLOWED_TYPES 재배포(Code.gs v2.13)가 필요합니다.

설정은 같은 폴더의 bridge.env(없으면 .env) 또는 환경변수에서 읽습니다.
    BRIDGE_URL=https://script.google.com/macros/s/..../exec
    BRIDGE_TOKEN=....
Python 3 표준 라이브러리만 씁니다.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
TIMEOUT = 45
KAL_HOSTS = ("koreanair.com",)

# 민감값 키(소문자 토큰) — 이 키가 payload 어디든 있으면 보내지 않습니다.
SENSITIVE_TOKENS = {
    "cvc", "cvv", "csc", "pin", "password", "passwd", "cardnumber", "cardno",
    "cardnum", "cardpw", "securitycode", "paypin", "authpin", "residentnumber", "ssn",
}
SENSITIVE_PARTS = (
    "cardnumber", "cardno", "cardpw", "cardpassword", "cvc", "cvv", "csc",
    "password", "passwd", "securitycode", "paypin", "authpin", "residentnumber", "ssn",
)


def is_sensitive_key(key):
    k = str(key).lower()
    tokens = [t for t in "".join(c if c.isalnum() else " " for c in k).split() if t]
    if any(t in SENSITIVE_TOKENS for t in tokens):
        return True
    joined = "".join(tokens)
    return any(part in joined for part in SENSITIVE_PARTS)


def sensitive_key_in(obj):
    """payload 안에 민감값 키가 있으면 '경로.키' 를 돌려줍니다(값은 보지 않음)."""
    if isinstance(obj, dict):
        for key, value in obj.items():
            if is_sensitive_key(key):
                return str(key)
            deep = sensitive_key_in(value)
            if deep:
                return "%s.%s" % (key, deep)
    elif isinstance(obj, list):
        for idx, value in enumerate(obj):
            deep = sensitive_key_in(value)
            if deep:
                return "[%d].%s" % (idx, deep)
    return None


def reject_sensitive(payload):
    hit = sensitive_key_in(payload)
    if hit:
        print("민감값 키('%s')는 브리지로 보낼 수 없습니다. 카드번호·CVC·비밀번호·PIN 은 "
              "폰의 대한항공 화면에서 직접 입력해 주세요." % hit, file=sys.stderr)
        return True
    return False


def env_candidates(explicit):
    if explicit:
        return [explicit]
    out = [os.path.join(HERE, "bridge.env"), os.path.join(HERE, ".env")]
    return out


def load_env_file(path):
    if not path or not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8") as fh:
        for raw in fh:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            os.environ.setdefault(key.strip(), value.strip().strip("'\""))


def config(args):
    env_path = None
    for path in env_candidates(getattr(args, "env", None)):
        if os.path.isfile(path):
            env_path = path
            load_env_file(path)
            break
    url = (args.url or os.environ.get("BRIDGE_URL") or "").strip()
    token = (args.token or os.environ.get("BRIDGE_TOKEN") or "").strip()
    if not url or not token:
        print("BRIDGE_URL / BRIDGE_TOKEN 이 없습니다. may-client/bridge.env 를 만들거나 --url/--token 을 주세요.",
              file=sys.stderr)
        sys.exit(2)
    return url, token


def call(url, token, payload=None, timeout=TIMEOUT):
    if payload is None:
        params = {"token": token, "action": "health"}
        sep = "&" if "?" in url else "?"
        req = urllib.request.Request(url + sep + urllib.parse.urlencode(params))
    else:
        body = dict(payload)
        body["token"] = token
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            url, data=data,
            headers={"Content-Type": "application/json; charset=utf-8",
                     "User-Agent": "may-coupang-bridge/1.0"},
        )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as err:
        print("HTTP 오류 %s: %s" % (err.code, err.read()[:300]), file=sys.stderr)
        sys.exit(2)
    except (urllib.error.URLError, OSError) as err:
        print("연결 실패: %s" % err, file=sys.stderr)
        sys.exit(2)
    try:
        return json.loads(raw)
    except ValueError:
        print("JSON 이 아닌 응답: %s" % raw[:300], file=sys.stderr)
        sys.exit(2)


def get(url, token, action, **params):
    q = {"token": token, "action": action}
    q.update({k: v for k, v in params.items() if v is not None})
    sep = "&" if "?" in url else "?"
    req = urllib.request.Request(url + sep + urllib.parse.urlencode(q))
    with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8", "replace"))


def enqueue(url, token, job_type, params):
    resp = call(url, token, {"action": "enqueue", "type": job_type, "params": params})
    if not resp.get("ok"):
        print(json.dumps(resp, ensure_ascii=False), file=sys.stderr)
        sys.exit(2)
    return resp["job_id"]


def wait_result(url, token, job_id, timeout):
    deadline = time.time() + timeout
    while True:
        resp = get(url, token, "wait", job_id=job_id, timeout=min(20, max(1, int(deadline - time.time()))))
        if resp.get("done") is False and resp.get("pending"):
            if time.time() >= deadline:
                return resp
            time.sleep(1)
            continue
        return resp


def fmt_money(value, currency="KRW"):
    if not isinstance(value, int):
        return "금액 미확인"
    if currency == "USD":
        return "$%s" % format(value, ",")
    return "%s원" % format(value, ",")


def brief(resp):
    if not resp:
        return "(빈 응답)"
    result = resp.get("result") or {}
    if not resp.get("done"):
        return "아직 처리 중입니다 (status=%s, attempts=%s)" % (resp.get("status"), resp.get("attempts"))
    if not resp.get("ok_result"):
        err = resp.get("error") or result.get("error") or json.dumps(result, ensure_ascii=False)
        stage = result.get("stage") or ""
        return "실패%s: %s" % ((" [" + stage + "]") if stage else "", err)
    kind = result.get("type") or ""
    if kind == "kal_status" or (isinstance(result.get("koreanair"), dict)):
        s = result.get("koreanair") if isinstance(result.get("koreanair"), dict) else result
        lines = [s.get("message") or ("대한항공 로그인됨" if s.get("logged_in") else "대한항공 로그인 안 됨")]
        lines.append(" · logged_in=%s · member=%s · skypass=%s · tier=%s" % (
            s.get("logged_in"), s.get("member_name_masked"), s.get("skypass_no_masked"), s.get("tier")))
        if s.get("login_required_manual"):
            lines.append(" · login_required_manual: 폰 앱에서 직접 로그인 필요")
        if s.get("current_url"):
            lines.append(" · url=%s" % s.get("current_url"))
        return "\n".join(lines)
    if kind == "kal_search":
        mode = "보너스(마일리지)" if result.get("mode") == "award" else "일반"
        lines = ["대한항공 검색 %s→%s %s%s [%s] → %d편" % (
            result.get("origin"), result.get("destination"), result.get("depart_date"),
            (" ~ " + result.get("return_date")) if result.get("return_date") else "",
            mode, result.get("count", 0))]
        for i, f in enumerate(result.get("flights") or [], 1):
            fare = fmt_money(f.get("fare")) if f.get("fare") is not None else "운임 미확인"
            if f.get("mileage"):
                fare += " / %s마일" % format(f.get("mileage"), ",")
            seats = "매진" if f.get("sold_out") else (
                ("잔여 %s석" % f.get("seats_left")) if f.get("seats_left") is not None else "잔여석 미확인")
            lines.append("%d. %s %s→%s %s %s%s | %s" % (
                i, f.get("flight_no"), f.get("dep_time") or "?", f.get("arr_time") or "?",
                (f.get("origin") or "") + "→" + (f.get("destination") or ""),
                (" " + f.get("cabin")) if f.get("cabin") else "", fare, seats))
        if result.get("parse_warning"):
            lines.append(" · 주의: " + result.get("parse_warning"))
        return "\n".join(lines)
    if kind == "kal_mileage":
        lines = ["대한항공 마일리지: 보유 %s · 사용가능 %s · 등급 %s" % (
            result.get("total_mileage"), result.get("available_mileage"), result.get("tier") or "—")]
        for e in result.get("expiring") or []:
            lines.append(" · 소멸 예정 %s마일 %s" % (e.get("amount"), e.get("date") or ""))
        if result.get("parse_warning"):
            lines.append(" · 주의: " + result.get("parse_warning"))
        return "\n".join(lines)
    if kind == "kal_reservations":
        lines = ["대한항공 예약 %d건" % result.get("count", 0)]
        for i, r in enumerate(result.get("reservations") or [], 1):
            lines.append("%d. PNR %s | %s | %s | %s" % (
                i, r.get("pnr") or "?", r.get("status_text") or r.get("status") or "상태 미상",
                ("발권완료" if r.get("ticketed") else "미발권"), r.get("e_ticket") or "e-티켓 없음"))
            for seg in r.get("segments") or []:
                lines.append("    · %s %s→%s %s %s" % (
                    seg.get("flight_no"), seg.get("origin"), seg.get("destination"),
                    seg.get("date"), (seg.get("dep_time") or "") + ("→" + seg.get("arr_time") if seg.get("arr_time") else "")))
        if result.get("parse_warning"):
            lines.append(" · 주의: " + result.get("parse_warning"))
        return "\n".join(lines)
    if kind == "kal_book_prepare":
        pay = result.get("payment") or {}
        lines = ["대한항공 결제 직전(confirm 필요): %s %s" % (
            fmt_money(result.get("final_amount"), result.get("currency") or "KRW"),
            result.get("final_amount_text") or "")]
        bd = result.get("breakdown") or {}
        for label, key in (("운임", "fare"), ("유류할증료", "fuel_surcharge"), ("세금", "taxes"),
                           ("좌석", "seat_fee"), ("수하물", "baggage_fee"), ("할인", "discount")):
            if bd.get(key) is not None:
                lines.append(" · %s %s" % (label, fmt_money(bd.get(key))))
        if result.get("mileage_used") is not None:
            lines.append(" · 마일리지 사용 %s" % format(result.get("mileage_used"), ","))
        for rule in (result.get("rules") or [])[:3]:
            lines.append(" · 규정: " + rule)
        lines.append(" · URL: " + (result.get("url") or ""))
        lines.append(" · 결제 버튼은 누르지 않았습니다. 진행하려면 kal-issue --confirm 을 보내세요.")
        return "\n".join(lines)
    if kind == "kal_issue":
        status = result.get("status") or ""
        if status == "needs_confirm":
            return "\n".join([
                "대한항공 발권 확인 필요(needs_confirm): %s" % fmt_money(result.get("final_amount"), result.get("currency") or "KRW"),
                " · 결제 버튼을 누르지 않았습니다. 진행하려면 --confirm 을 붙여 다시 보내세요.",
                " · " + (result.get("message") or ""),
            ])
        if status == "awaiting_user_auth":
            return "\n".join([
                "대한항공 사용자 인증 대기(awaiting_user_auth): " + (result.get("message") or ""),
                " · 폰 앱이 대한항공 화면으로 열렸습니다. 직접 인증(카드 입력·3DS·간편인증)을 마친 뒤 같은 명령을 다시 보내 결과를 확인하세요.",
                " · 사유: " + ", ".join((result.get("auth") or {}).get("reasons") or []),
            ])
        if status == "ticketed":
            lines = ["대한항공 발권 완료: PNR %s · e-티켓 %s" % (result.get("pnr") or "?", result.get("e_ticket") or "?")]
            for seg in result.get("segments") or []:
                lines.append(" · %s %s→%s %s %s" % (
                    seg.get("flight_no"), seg.get("origin"), seg.get("destination"),
                    seg.get("date"), (seg.get("dep_time") or "") + ("→" + seg.get("arr_time") if seg.get("arr_time") else "")))
            return "\n".join(lines)
        return "대한항공 발권 상태 %s: %s" % (status or "?", result.get("error") or result.get("message") or "")
    if kind == "kal_navigate":
        return "대한항공 화면 이동: %s" % (result.get("url") or result.get("current_url") or "")
    if kind == "kal_dom_snapshot":
        lines = ["DOM 스냅샷: %s (%s)" % (result.get("title") or "?", result.get("url") or ""),
                 " · 본문 %s자 · 버튼 %d · 입력칸 %d · 셀렉트 %d · 체크박스 %d · iframe %d" % (
                     result.get("body_text_len", 0), len(result.get("buttons") or []),
                     len(result.get("inputs") or []), len(result.get("selects") or []),
                     len(result.get("checkboxes") or []), len(result.get("iframes") or []))]
        for b in (result.get("buttons") or [])[:12]:
            lines.append("   [%s] %s" % (b.get("tag"), b.get("text")))
        for i in (result.get("inputs") or [])[:12]:
            lines.append("   <input %s name=%s id=%s ph=%s value=%s>" % (
                i.get("type"), i.get("name"), i.get("id"), i.get("ph"), i.get("value")))
        if result.get("text"):
            lines.append(" · text: " + str(result.get("text"))[:400])
        return "\n".join(lines)
    return json.dumps(result, ensure_ascii=False)


def add_search_args(p):
    p.add_argument("origin", help="출발 공항 코드(예: ICN)")
    p.add_argument("destination", help="도착 공항 코드(예: NRT)")
    p.add_argument("depart_date", help="출발일 YYYY-MM-DD")
    p.add_argument("--return-date", default="", help="귀국일(왕복)")
    p.add_argument("--trip-type", choices=["ow", "rt"], default=None, help="ow 편도 / rt 왕복(기본: 귀국일 있으면 rt)")
    p.add_argument("--cabin", choices=["economy", "prestige", "first"], default="economy")
    p.add_argument("--adults", type=int, default=1)
    p.add_argument("--children", type=int, default=0)
    p.add_argument("--infants", type=int, default=0)
    p.add_argument("--award", action="store_true", help="보너스(마일리지) 항공권 검색 — 로그인 필요")
    p.add_argument("--limit", type=int, default=20)


def search_params(args):
    trip = args.trip_type.upper() if args.trip_type else ("RT" if args.return_date else "OW")
    params = {
        "origin": args.origin.strip().upper(),
        "destination": args.destination.strip().upper(),
        "depart_date": args.depart_date.strip(),
        "trip_type": trip,
        "cabin": args.cabin.upper(),
        "adults": args.adults,
        "children": args.children,
        "infants": args.infants,
        "limit": args.limit,
        "mode": "award" if args.award else "paid",
    }
    if args.return_date:
        params["return_date"] = args.return_date.strip()
    return params


def load_payload(args):
    if getattr(args, "json_file", None):
        try:
            with open(args.json_file, "r", encoding="utf-8") as fh:
                data = json.load(fh)
        except (OSError, ValueError) as err:
            print("payload JSON 을 읽지 못했습니다: %s" % err, file=sys.stderr)
            sys.exit(2)
        if not isinstance(data, dict):
            print("payload JSON 은 객체여야 합니다.", file=sys.stderr)
            sys.exit(2)
        return data
    params = {}
    for key, attr in (("origin", "origin"), ("destination", "destination"),
                      ("depart_date", "depart_date"), ("return_date", "return_date"),
                      ("trip_type", "trip_type"), ("cabin", "cabin"),
                      ("flight_no", "flight_no"), ("depart_time", "depart_time"),
                      ("fare", "fare"), ("return_flight_no", "return_flight_no"),
                      ("seat", "seat"), ("last_name", "last_name"), ("first_name", "first_name"),
                      ("birth_date", "birth_date"), ("gender", "gender"),
                      ("phone", "phone"), ("email", "email")):
        value = getattr(args, attr, "") or ""
        if value:
            params[key] = value.strip()
    if getattr(args, "award", False):
        params["mode"] = "award"
    if getattr(args, "adults", None):
        params["adults"] = args.adults
    if any(k in params for k in ("last_name", "first_name", "birth_date", "gender")):
        params["passengers"] = [{
            "type": "ADT",
            "last_name": params.pop("last_name", ""),
            "first_name": params.pop("first_name", ""),
            "birth_date": params.pop("birth_date", ""),
            "gender": params.pop("gender", ""),
        }]
    contact = {}
    if params.get("phone"):
        contact["phone"] = params.pop("phone")
    if params.get("email"):
        contact["email"] = params.pop("email")
    if contact:
        params["contact"] = contact
    return params


def main(argv=None):
    parser = argparse.ArgumentParser(description="대한항공 모바일 브리지 클라이언트 (v2.13)")
    parser.add_argument("--env", default=None, help="설정 파일 경로(기본: may-client/bridge.env → .env)")
    parser.add_argument("--url", help="Apps Script 배포 URL")
    parser.add_argument("--token", help="브리지 토큰")
    parser.add_argument("--raw", action="store_true", help="JSON 원문만 출력")
    parser.add_argument("--wait", type=int, default=75, help="결과를 기다릴 최대 초 (기본 75)")

    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("kal-status", help="대한항공 로그인·회원 상태(마스킹)·현재 URL")
    p.add_argument("--legacy", action="store_true", help="Apps Script 재배포 전: health 작업으로 조회")

    p = sub.add_parser("kal-search", help="항공편 검색(일반 유상 / --award 보너스)")
    add_search_args(p)
    p.add_argument("--legacy", action="store_true", help="Apps Script 재배포 전: type search + site=koreanair")

    sub.add_parser("kal-mileage", help="마일리지 잔액·등급·소멸 예정")

    p = sub.add_parser("kal-reservations", help="예약 목록(회원) 또는 비회원 예약 조회")
    p.add_argument("--pnr", default="", help="비회원 조회: 예약번호 6자리")
    p.add_argument("--depart-date", default="", help="비회원 조회: 출발일 YYYY-MM-DD")
    p.add_argument("--passenger-name", default="", help="비회원 조회: 탑승객 영문 이름")

    p = sub.add_parser("kal-book-prepare", help="결제 직전 화면까지 진행 + 최종 금액/규정 스냅샷")
    p.add_argument("--json", dest="json_file", default=None, help="예약 payload JSON 파일")
    p.add_argument("--origin", default="")
    p.add_argument("--destination", default="")
    p.add_argument("--depart-date", default="")
    p.add_argument("--return-date", default="")
    p.add_argument("--trip-type", choices=["ow", "rt"], default="")
    p.add_argument("--cabin", choices=["economy", "prestige", "first"], default="")
    p.add_argument("--award", action="store_true")
    p.add_argument("--adults", type=int, default=0)
    p.add_argument("--flight", dest="flight_no", default="", help="선택한 편명(예: KE703)")
    p.add_argument("--depart-time", default="", help="같은 편명이 여러 개일 때 출발 시각")
    p.add_argument("--fare", default="", help="운임 등급 이름")
    p.add_argument("--return-flight-no", default="")
    p.add_argument("--seat", default="", help="선호 좌석(예: 12A)")
    p.add_argument("--last-name", default="")
    p.add_argument("--first-name", default="")
    p.add_argument("--birth-date", default="")
    p.add_argument("--gender", default="", help="M/F")
    p.add_argument("--phone", default="")
    p.add_argument("--email", default="")

    p = sub.add_parser("kal-issue", help="예약·발권( --confirm 없으면 결제 버튼을 누르지 않음 )")
    p.add_argument("--json", dest="json_file", default=None, help="예약 payload JSON 파일")
    p.add_argument("--confirm", action="store_true", help="결제·발권 진행 동의(없으면 needs_confirm)")
    p.add_argument("--origin", default="")
    p.add_argument("--destination", default="")
    p.add_argument("--depart-date", default="")
    p.add_argument("--return-date", default="")
    p.add_argument("--trip-type", choices=["ow", "rt"], default="")
    p.add_argument("--cabin", choices=["economy", "prestige", "first"], default="")
    p.add_argument("--award", action="store_true")
    p.add_argument("--adults", type=int, default=0)
    p.add_argument("--flight", dest="flight_no", default="")
    p.add_argument("--depart-time", default="")
    p.add_argument("--fare", default="")
    p.add_argument("--return-flight-no", default="")
    p.add_argument("--seat", default="")
    p.add_argument("--last-name", default="")
    p.add_argument("--first-name", default="")
    p.add_argument("--birth-date", default="")
    p.add_argument("--gender", default="")
    p.add_argument("--phone", default="")
    p.add_argument("--email", default="")

    p = sub.add_parser("kal-navigate", help="대한항공 도메인 화면 이동(안전 조회)")
    p.add_argument("url", nargs="?", default="")
    p.add_argument("--action", choices=["open", "back", "reload", "home", "login", "mileage", "reservations", "booking"],
                   default="open")
    p.add_argument("--legacy", action="store_true", help="Apps Script 재배포 전: type open + site=koreanair")

    p = sub.add_parser("kal-dom-snapshot", help="실기기 DOM 튜닝용 안전 스냅샷(민감 입력칸 마스킹)")
    p.add_argument("--selector", default="")
    p.add_argument("--limit", type=int, default=1500)
    # v2.18: 전역 --url(브리지 배포 URL)과 dest 가 겹치면 스냅샷 대상 URL 이 브리지 URL 을 덮어씁니다.
    p.add_argument("--url", dest="target_url", default="")

    raw_argv = list(argv) if argv is not None else sys.argv[1:]
    wants_raw = "--raw" in raw_argv
    raw_argv = [a for a in raw_argv if a != "--raw"]

    args = parser.parse_args(raw_argv)
    args.raw = wants_raw
    url, token = config(args)

    if args.cmd == "kal-status":
        if args.legacy:
            job_id = enqueue(url, token, "health", {"site": "koreanair"})
        else:
            job_id = enqueue(url, token, "kal_status", {})
    elif args.cmd == "kal-search":
        params = search_params(args)
        if args.legacy:
            params["site"] = "koreanair"
            job_id = enqueue(url, token, "search", params)
        else:
            job_id = enqueue(url, token, "kal_search", params)
    elif args.cmd == "kal-mileage":
        job_id = enqueue(url, token, "kal_mileage", {})
    elif args.cmd == "kal-reservations":
        params = {}
        if args.pnr.strip():
            params["pnr"] = args.pnr.strip().upper()
        if args.depart_date.strip():
            params["depart_date"] = args.depart_date.strip()
        if args.passenger_name.strip():
            params["passenger_name"] = args.passenger_name.strip()
        job_id = enqueue(url, token, "kal_reservations", params)
    elif args.cmd == "kal-book-prepare":
        payload = load_payload(args)
        if reject_sensitive(payload):
            return 2
        job_id = enqueue(url, token, "kal_book_prepare", payload)
    elif args.cmd == "kal-issue":
        payload = load_payload(args)
        if reject_sensitive(payload):
            return 2
        payload["confirm"] = bool(args.confirm)
        job_id = enqueue(url, token, "kal_issue", payload)
    elif args.cmd == "kal-navigate":
        params = {"url": args.url.strip(), "action": args.action}
        if args.legacy and args.url.strip():
            params["site"] = "koreanair"
            job_id = enqueue(url, token, "open", params)
        else:
            job_id = enqueue(url, token, "kal_navigate", params)
    elif args.cmd == "kal-dom-snapshot":
        params = {"selector": args.selector, "limit": args.limit}
        if args.target_url.strip():
            params["url"] = args.target_url.strip()
        job_id = enqueue(url, token, "kal_dom_snapshot", params)
    else:
        parser.print_help()
        return 2

    resp = wait_result(url, token, job_id, args.wait)
    if args.raw:
        print(json.dumps(resp, ensure_ascii=False, indent=2))
    else:
        print(brief(resp))
        print("(job %s)" % job_id, file=sys.stderr)
    if not resp.get("done"):
        return 1
    return 0 if resp.get("ok_result") else 1


if __name__ == "__main__":
    sys.exit(main())
