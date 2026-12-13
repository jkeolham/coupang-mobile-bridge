#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""쿠팡·네이버 모바일 브리지 — 메이(사용자 쪽 클라이언트)용 명령줄 도구

    python3 may-client/coupang_bridge.py health
    python3 may-client/coupang_bridge.py search "감자전분" --limit 5
    python3 may-client/coupang_bridge.py product 7654321
    python3 may-client/coupang_bridge.py cart-add 7654321 --qty 1
    python3 may-client/coupang_bridge.py cart "감자전분"          # 검색 → 1번 상품 담기
    python3 may-client/coupang_bridge.py recent

v2.5 — 네이버 쇼핑(스마트스토어·브랜드스토어)도 같은 앱·큐로 처리합니다.

    python3 may-client/coupang_bridge.py naver-search "신라면" --limit 5
    python3 may-client/coupang_bridge.py naver-product "https://brand.naver.com/nongshim/products/9747895127"
    python3 may-client/coupang_bridge.py naver-cart-add "https://brand.naver.com/kwangdong/products/5348388501"
    python3 may-client/coupang_bridge.py naver-status            # 네이버 로그인/쿠키 상태

  네이버 대상은 `--site naver` 로도 고를 수 있습니다(`search "신라면" --site naver`).
  기존 명령에 `--site naver` 를 붙이면 Apps Script 를 재배포하지 않아도 지금 바로 동작합니다
  (type 은 search/product/cart_add 그대로 + params.site="naver").
  스크립트를 재배포한 뒤에는 `--naver-type` 을 붙여 naver_search 같은 전용 type 을 쓸 수 있습니다.

설정은 같은 폴더의 bridge.env 또는 환경변수에서 읽습니다.

    BRIDGE_URL=https://script.google.com/macros/s/..../exec
    BRIDGE_TOKEN=....

Python 3 표준 라이브러리만 씁니다. Google Apps Script 는 302 로 응답을 넘기므로
리다이렉트를 따라가는 것이 중요합니다(urllib 기본 동작 = curl -sL 과 같음).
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
DEFAULT_ENV = os.path.join(HERE, "bridge.env")
TIMEOUT = 40


def load_env_file(path):
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8") as fh:
        for raw in fh:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            os.environ.setdefault(key.strip(), value.strip().strip("'\""))


def config(args):
    url = (args.url or os.environ.get("BRIDGE_URL") or "").strip()
    token = (args.token or os.environ.get("BRIDGE_TOKEN") or "").strip()
    if not url or not token:
        print("BRIDGE_URL / BRIDGE_TOKEN 이 없습니다. %s 를 만들거나 --url/--token 을 주세요."
              % DEFAULT_ENV, file=sys.stderr)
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


def site_of(args):
    return getattr(args, "site", None) or "coupang"


def add_option_args(p):
    """v2.9: 상품 옵션 지정 인자(itemId / vendorItemId / 옵션 이름)."""
    p.add_argument("--item-id", dest="item_id", default="",
                   help="옵션 번호(itemId). 검색 결과의 item_id 를 그대로 넘기면 그 옵션으로 엽니다")
    p.add_argument("--vendor-item-id", dest="vendor_item_id", default="",
                   help="옵션 번호(vendorItemId)")
    p.add_argument("--option", default="",
                   help="옵션 이름으로 고르기(예: '500ml, 24개')")


def with_option(params, args):
    """product/cart_add 공통: 옵션 인자를 params 에 담습니다(빈 값은 보내지 않음)."""
    for key in ("item_id", "vendor_item_id", "option"):
        value = (getattr(args, key, "") or "").strip()
        if value:
            params[key] = value
    return params


def job_type(base, args):
    """네이버 대상이면 type 이름을 고릅니다.

    기본은 기존 type(search/product/cart_add) + params.site="naver" — **재배포 전에도 동작**합니다.
    --naver-type 을 주면 naver_search 처럼 전용 type 을 씁니다(스크립트 재배포 후).
    """
    if site_of(args) != "naver":
        return base
    if getattr(args, "naver_type", False):
        return "naver_" + base
    return base


def with_site(params, args):
    if site_of(args) == "naver":
        params = dict(params)
        params["site"] = "naver"
    return params


def _force_naver(args):
    """네이버 전용 하위 명령(naver-*)은 --site 없이도 네이버로 보냅니다."""
    args.site = "naver"
    return args


def brief(resp, query=None):
    """사람이 읽는 요약 한 덩어리."""
    if not resp:
        return "(빈 응답)"
    result = resp.get("result") or {}
    if not resp.get("done"):
        return "아직 처리 중입니다 (status=%s, attempts=%s)" % (resp.get("status"), resp.get("attempts"))
    if not resp.get("ok_result"):
        return "실패: %s" % (resp.get("error") or json.dumps(result, ensure_ascii=False))
    if result.get("blocked"):
        return "요청이 차단되었습니다(차단 페이지). 잠시 뒤 다시 시도하세요."
    kind = result.get("type") or ""
    naver = (result.get("site") == "naver") or kind.startswith("naver_")
    tag = "[네이버] " if naver else ""
    if kind in ("search", "naver_search"):
        # 앱은 v1.2 부터 query 를 돌려줍니다. 그 전 버전이거나 값이 비면 요청어를 씁니다.
        shown_query = result.get("query") or query or ""
        lines = [tag + "검색 '%s' → %d건" % (shown_query, result.get("count", 0))]
        for i, item in enumerate(result.get("items", []), 1):
            price = item.get("price")
            price_text = ("%s원" % format(price, ",")) if isinstance(price, int) else "가격 미확인"
            shop = item.get("mall") or ("로켓" if item.get("rocket") else "일반")
            lines.append("%d. %s | %s | %s%s" % (
                i, item.get("name", ""), price_text, shop,
                " | " + item.get("url", "") if item.get("url") else ""))
        return "\n".join(lines)
    if kind in ("product", "naver_product"):
        extra = ""
        if result.get("selected_option") or result.get("option_requested"):
            chosen = result.get("selected_option") or ""
            asked = result.get("option_requested") or ""
            if chosen:
                extra += " | 옵션 %s" % chosen
            elif asked:
                extra += " | 옵션 미선택(요청 %s)" % asked
            if result.get("option_price"):
                extra += " %s원" % format(result.get("option_price"), ",")
        if naver:
            bits = []
            if result.get("seller") or result.get("store_name"):
                bits.append("판매처 %s" % (result.get("seller") or result.get("store_name")))
            if result.get("shipping"):
                bits.append(result.get("shipping"))
            if result.get("options"):
                bits.append("옵션 %d개" % len(result.get("options") or []))
            if bits:
                extra = " | " + " · ".join(bits)
        return tag + "%s | %s | 판매자 %s | %s%s" % (
            result.get("name", ""),
            ("%s원" % format(result.get("price"), ",")) if result.get("price") else "가격 미확인",
            result.get("seller") or result.get("store_name") or "?",
            "품절" if result.get("sold_out") else "판매중",
            extra)
    if kind in ("cart_add", "naver_cart_add"):
        pid = result.get("product_id", "")
        opt_badge = ""
        if result.get("selected_option"):
            opt_badge = " [%s]" % result.get("selected_option")
            if result.get("option_price"):
                opt_badge += " %s원" % format(result.get("option_price"), ",")
        elif result.get("option_requested"):
            opt_badge = " [옵션 미선택: %s]" % result.get("option_requested")
        badge = ""
        before_count = result.get("cart_count_before")
        after_count = result.get("cart_count_after")
        if isinstance(before_count, int) and isinstance(after_count, int) and after_count != before_count:
            badge = " (배지 %d → %d)" % (before_count, after_count)
        if result.get("confirmed"):
            msg = result.get("message") or ""
            extra = " (%s)" % msg if msg and "배지" not in msg else ""
            return "장바구니 담김: %s%s%s%s" % (pid, opt_badge, badge, extra)
        if result.get("needs_option"):
            return "옵션 선택 필요: %s%s%s — 폰 화면에서 옵션을 골라 주세요" % (pid, opt_badge, badge)
        if result.get("login_required"):
            return tag + "로그인 필요: 폰에서 %s 로그인" % ("네이버" if naver else "쿠팡")
        extra = (" (%s)" % result.get("message")) if result.get("message") else ""
        return tag + "확인 필요: %s%s%s" % (pid, badge, extra)
    if kind in ("open", "naver_open"):
        return tag + "화면 이동: %s" % result.get("url")
    if kind in ("clear_cookies", "clear_block_cookies", "cookie_status"):
        lines = [result.get("message") or "완료"]
        found = result.get("found") or {}
        if found:
            for host, names in found.items():
                lines.append(" · %s: %s" % (host, ", ".join(names)))
        remaining = result.get("remaining") or {}
        if remaining:
            for host, names in remaining.items():
                lines.append(" · 남음 %s: %s" % (host, ", ".join(names)))
        return "\n".join(lines)
    if kind == "naver_login_status" or (isinstance(result.get("naver"), dict)):
        n = result.get("naver") or result
        lines = [n.get("message") or ("네이버 로그인됨" if n.get("logged_in") else "네이버 로그인 안 됨")]
        lines.append(" · logged_in=%s · cookie_count=%s" % (n.get("logged_in"), n.get("cookie_count")))
        if n.get("login_url"):
            lines.append(" · 로그인: 앱 화면의 '네이버 로그인' 버튼(또는 %s)" % n.get("login_url"))
        return "\n".join(lines)
    return json.dumps(result, ensure_ascii=False)


def main(argv=None):
    parser = argparse.ArgumentParser(description="쿠팡 모바일 브리지 클라이언트")
    parser.add_argument("--env", default=DEFAULT_ENV, help="설정 파일 경로")
    parser.add_argument("--url", help="Apps Script 배포 URL")
    parser.add_argument("--token", help="브리지 토큰")
    parser.add_argument("--raw", action="store_true", help="JSON 원문만 출력")
    parser.add_argument("--wait", type=int, default=60, help="결과를 기다릴 최대 초 (기본 60)")
    parser.add_argument("--site", choices=["coupang", "naver"], default="coupang",
                        help="대상 사이트 (기본 coupang). 네이버는 재배포 전에도 이 옵션으로 동작합니다")
    parser.add_argument("--naver-type", action="store_true",
                        help="네이버 작업을 naver_search 같은 전용 type 으로 보냅니다(Apps Script 재배포 후)")

    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("health", help="큐/폰 상태 확인")
    sub.add_parser("recent", help="최근 완료 작업")

    p = sub.add_parser("search", help="상품 검색")
    p.add_argument("query")
    p.add_argument("--limit", type=int, default=10)

    p = sub.add_parser("product", help="상품 상세")
    p.add_argument("product_id")
    add_option_args(p)

    p = sub.add_parser("cart-add", help="장바구니 담기")
    p.add_argument("product_id")
    p.add_argument("--qty", type=int, default=1)
    add_option_args(p)

    p = sub.add_parser("cart", help="검색해서 N번째 상품을 장바구니에 담기")
    p.add_argument("query")
    p.add_argument("--index", type=int, default=1)
    p.add_argument("--limit", type=int, default=5)
    add_option_args(p)

    # v2.5 네이버 쇼핑
    p = sub.add_parser("naver-search", help="네이버 쇼핑(스마트스토어·브랜드스토어) 검색")
    p.add_argument("query")
    p.add_argument("--limit", type=int, default=10)

    p = sub.add_parser("naver-product", help="네이버 상품 상세(전체 URL 또는 product_id+--store)")
    p.add_argument("target", help="상품 전체 URL 또는 상품 번호")
    p.add_argument("--store", help="스토어 슬러그(예: nongshim). 상품 번호만 줄 때 필요")
    p.add_argument("--mall", choices=["smartstore", "brand"], default="smartstore")

    p = sub.add_parser("naver-cart-add", help="네이버 상품을 장바구니에 담기(결제 없음)")
    p.add_argument("target", help="상품 전체 URL 또는 상품 번호")
    p.add_argument("--store", help="스토어 슬러그(예: nongshim). 상품 번호만 줄 때 필요")
    p.add_argument("--mall", choices=["smartstore", "brand"], default="smartstore")
    p.add_argument("--qty", type=int, default=1)

    p = sub.add_parser("naver-cart", help="네이버 검색 → N번째 상품을 장바구니에 담기")
    p.add_argument("query")
    p.add_argument("--index", type=int, default=1)
    p.add_argument("--limit", type=int, default=5)

    sub.add_parser("naver-status", help="네이버 로그인·쿠키 상태(폰 health 의 naver 필드)")

    p = sub.add_parser("open", help="폰 화면을 특정 쿠팡 URL 로 이동")
    p.add_argument("url")

    p = sub.add_parser("result", help="작업 결과 조회")
    p.add_argument("job_id")

    p = sub.add_parser("cancel", help="대기 중 작업 취소")
    p.add_argument("job_id")

    # v2.1 쿠키 초기화 / 현황
    p = sub.add_parser("cookies", help="쿠키 초기화 (기본: 차단 쿠키만, --all: 전체)")
    p.add_argument("--all", action="store_true", help="전체 쿠키 초기화(쿠팡 로그인도 풀림)")
    p.add_argument("--no-refresh", action="store_true", help="홈을 다시 열지 않음")
    sub.add_parser("cookie-status", help="차단 쿠키 현황 확인")

    # --raw 는 하위 명령 뒤에도 쓸 수 있게 미리 걷어냅니다.
    raw_argv = list(argv) if argv is not None else sys.argv[1:]
    wants_raw = "--raw" in raw_argv
    raw_argv = [a for a in raw_argv if a != "--raw"]

    args = parser.parse_args(raw_argv)
    args.raw = wants_raw
    load_env_file(args.env)
    url, token = config(args)

    if args.cmd == "health":
        resp = call(url, token)
        print(json.dumps(resp, ensure_ascii=False, indent=2))
        return 0 if resp.get("ok") else 2

    if args.cmd == "recent":
        print(json.dumps(get(url, token, "recent", limit=10), ensure_ascii=False, indent=2))
        return 0

    if args.cmd == "result":
        print(json.dumps(get(url, token, "result", job_id=args.job_id), ensure_ascii=False, indent=2))
        return 0

    if args.cmd == "cancel":
        print(json.dumps(get(url, token, "cancel", job_id=args.job_id), ensure_ascii=False, indent=2))
        return 0

    if args.cmd == "search":
        job_id = enqueue(url, token, job_type("search", args),
                         with_site({"query": args.query, "limit": args.limit}, args))
    elif args.cmd == "product":
        # v2.8: 상품 전체 URL 도 받습니다(검색 결과의 주소를 그대로 넘길 때).
        tgt = args.product_id.strip()
        prod_params = {"url": tgt} if tgt.startswith("http") else {"product_id": tgt}
        job_id = enqueue(url, token, job_type("product", args), with_option(with_site(prod_params, args), args))
    elif args.cmd == "cart-add":
        job_id = enqueue(url, token, job_type("cart_add", args),
                         with_option(with_site({"product_id": args.product_id, "quantity": args.qty}, args), args))
    elif args.cmd == "open":
        job_id = enqueue(url, token, job_type("open", args), with_site({"url": args.url}, args))
    elif args.cmd == "cookies":
        job_kind = "clear_cookies" if args.all else "clear_block_cookies"
        job_id = enqueue(url, token, job_kind, {"refresh": not args.no_refresh})
    elif args.cmd == "cookie-status":
        job_id = enqueue(url, token, "cookie_status", {})
    elif args.cmd == "naver-search":
        job_id = enqueue(url, token, job_type("search", _force_naver(args)),
                         with_site({"query": args.query, "limit": args.limit}, _force_naver(args)))
    elif args.cmd in ("naver-product", "naver-cart-add"):
        target = args.target.strip()
        params = {"site": "naver"}
        if target.startswith("http"):
            params["url"] = target
        else:
            params["product_id"] = target
            if args.store:
                params["store"] = args.store
                params["mall"] = args.mall
        if args.cmd == "naver-product":
            job_id = enqueue(url, token, job_type("product", _force_naver(args)), params)
        else:
            params["quantity"] = args.qty
            job_id = enqueue(url, token, job_type("cart_add", _force_naver(args)), params)
    elif args.cmd == "naver-cart":
        nargs = _force_naver(args)
        search_id = enqueue(url, token, job_type("search", nargs),
                            with_site({"query": args.query, "limit": args.limit}, nargs))
        found = wait_result(url, token, search_id, args.wait)
        items = (found.get("result") or {}).get("items") or []
        if not found.get("ok_result") or len(items) < args.index:
            print(brief(found), file=sys.stderr)
            print("검색 결과에서 %d번째 상품을 찾지 못했습니 다." % args.index, file=sys.stderr)
            return 1
        item = items[args.index - 1]
        params = {"site": "naver", "quantity": 1}
        if item.get("url"):
            params["url"] = item["url"]
        if item.get("product_id"):
            params["product_id"] = item["product_id"]
        if item.get("store"):
            params["store"] = item["store"]
        if item.get("mall"):
            params["mall"] = item["mall"]
        if not params.get("url") and not (params.get("product_id") and params.get("store")):
            print("상품 주소를 얻지 못했습니다: " + json.dumps(item, ensure_ascii=False), file=sys.stderr)
            return 1
        print("[검색] " + brief(found, query=args.query).splitlines()[0], file=sys.stderr)
        job_id = enqueue(url, token, job_type("cart_add", nargs), params)
    elif args.cmd == "naver-status":
        # 재배포 전후 모두 동작하도록 health 작업의 naver 필드를 읽습니다.
        job_id = enqueue(url, token, "health", {"site": "naver"})
    elif args.cmd == "cart":
        search_id = enqueue(url, token, "search", {"query": args.query, "limit": args.limit})
        found = wait_result(url, token, search_id, args.wait)
        items = (found.get("result") or {}).get("items") or []
        if not found.get("ok_result") or len(items) < args.index:
            print(brief(found), file=sys.stderr)
            print("검색 결과에서 %d번째 상품을 찾지 못했습니다." % args.index, file=sys.stderr)
            return 1
        item = items[args.index - 1]
        product_id = item.get("product_id")
        if not product_id:
            print("상품 ID를 얻지 못했습니다: " + json.dumps(item, ensure_ascii=False), file=sys.stderr)
            return 1
        print("[검색] " + brief(found, query=args.query).splitlines()[0], file=sys.stderr)
        # v2.8: 검색 결과의 상세 URL(있으면 itemId 포함)을 함께 넘겨 앱이 그 주소 그대로 열게 합니다.
        # v2.9: 카드의 옵션 번호(itemId/vendorItemId)도 함께 넘겨 500ml 같은 특정 옵션을 담습니다.
        params = {"product_id": product_id, "quantity": 1}
        if item.get("url"):
            params["url"] = item["url"]
        for key in ("item_id", "vendor_item_id"):
            if item.get(key):
                params[key] = item[key]
        if getattr(args, "option", ""):
            params["option"] = args.option
        job_id = enqueue(url, token, "cart_add", params)
    else:
        parser.print_help()
        return 2

    resp = wait_result(url, token, job_id, args.wait)
    if args.raw:
        print(json.dumps(resp, ensure_ascii=False, indent=2))
    else:
        fallback_query = args.query if args.cmd == "search" else None
        print(brief(resp, query=fallback_query))
        print("(job %s)" % job_id, file=sys.stderr)
    if not resp.get("done"):
        return 1
    return 0 if resp.get("ok_result") else 1


if __name__ == "__main__":
    sys.exit(main())
