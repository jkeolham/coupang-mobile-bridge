"""NaverWebEngine.kt 안의 네이버 JS(검색·상세·장바구니)를 목업 DOM 에서 실행해 검증합니다.

v2.5 — 네이버 쇼핑(스마트스토어·브랜드스토어) 통합 회귀 시험.
기존 쿠팡 시험(`run_tests.py`)과 별도로 돌립니다.

    python3 android-app/js-tests/run_tests.py         # 쿠팡(기존)
    python3 android-app/js-tests/run_naver_tests.py   # 네이버(v2.5)

실제 기기에서 확인한 상품 주소(2026-12-13, @hamjanggeol2 아이유 전달):
    브랜드스토어  https://brand.naver.com/hitejinro-b/products/10361757850   (하이트제로 500ml 24캔)
    브랜드스토어  https://brand.naver.com/nongshim/products/9747895127       (농심 신라면)
    브랜드스토어  https://brand.naver.com/kwangdong/products/5348388501      (광동 삼다수 2L)
    스마트스토어  https://smartstore.naver.com/kwangjin-farm/products/13408044387 (카라향, 품절)
"""
import json
import os
import re
import sys

import py_mini_racer
from dom import parse

BASE = os.path.dirname(os.path.abspath(__file__)) + '/'
ROOT = os.path.abspath(os.path.join(BASE, '..', '..'))
NAVER_KT = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/NaverWebEngine.kt')
CAMP_KT = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/CoupangWebEngine.kt')
JOBRUNNER = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/JobRunner.kt')
MAINACT = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/MainActivity.kt')
BRIDGESTATE = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/BridgeState.kt')
GRADLE = os.path.join(ROOT, 'android-app/app/build.gradle.kts')
LAYOUT = os.path.join(ROOT, 'android-app/app/src/main/res/layout/activity_main.xml')
STRINGS = os.path.join(ROOT, 'android-app/app/src/main/res/values/strings.xml')
CODE_GS = os.path.join(ROOT, 'apps-script/Code.gs')
CLIENT = os.path.join(ROOT, 'may-client/coupang_bridge.py')

FAILS = []
PASSES = []


def js_from_naver(name):
    kt = open(NAVER_KT, encoding='utf-8').read()
    m = re.search(r'private val %s = """\n(.*?)\n    """\.trimIndent\(\)' % name, kt, re.S)
    if not m:
        raise SystemExit('블록을 찾지 못함: ' + name)
    body = m.group(1)
    return '\n'.join(l[8:] if l.startswith('        ') else l for l in body.split('\n'))


def read(path):
    return open(path, encoding='utf-8').read()


def jsfile(name):
    return read(BASE + name)


def make_ctx(html, url='https://search.shopping.naver.com/search/all?query=%EC%8B%A0%EB%9D%BC%EB%A9%B4'):
    p = parse(html)
    dom = jsfile('mockdom.js')
    dom = dom.replace('__TREE__', json.dumps(p['tree'], ensure_ascii=False))
    dom = dom.replace('__TITLE__', json.dumps(p['title'], ensure_ascii=False))
    dom = dom.replace('__URL__', json.dumps(url))
    ctx = py_mini_racer.MiniRacer()
    ctx.eval(dom)
    return ctx


def run(ctx, src):
    raw = ctx.eval(src)
    if raw is None:
        raise SystemExit('JS 가 null 을 돌려줌')
    try:
        return json.loads(raw)
    except ValueError:
        raise SystemExit('JSON 아님: ' + str(raw)[:300])


def check(label, cond, actual=None):
    if cond:
        PASSES.append(label)
        print('  ok  ' + label)
    else:
        FAILS.append(label)
        print('  FAIL ' + label + ('  → ' + json.dumps(actual, ensure_ascii=False) if actual is not None else ''))


def search_js(limit=10):
    return js_from_naver('NAVER_SEARCH_JS').replace('__LIMIT__', str(limit))


def search_ready_js(query=''):
    """v2.6: NAVER_SEARCH_READY_JS 는 `__QUERY__`(목표 검색어) 자리를 받습니다."""
    return js_from_naver('NAVER_SEARCH_READY_JS').replace('__QUERY__', json.dumps(query, ensure_ascii=False))


def product_ready_js(pid='', spa_min=200):
    """v2.6: NAVER_PRODUCT_READY_JS 는 목표 상품 번호(__PID__)와 본문 최소 길이(__SPA_MIN__)를 받습니다."""
    return (js_from_naver('NAVER_PRODUCT_READY_JS')
            .replace('__PID__', json.dumps(pid, ensure_ascii=False))
            .replace('__SPA_MIN__', str(spa_min)))


def cart_ready_js(pid='', spa_min=200):
    return (js_from_naver('NAVER_CART_READY_JS')
            .replace('__PID__', json.dumps(pid, ensure_ascii=False))
            .replace('__SPA_MIN__', str(spa_min)))


def nav_gate_js(kind='product', pid='', query=''):
    return (js_from_naver('NAVER_NAV_GATE_JS')
            .replace('__KIND__', json.dumps(kind, ensure_ascii=False))
            .replace('__PID__', json.dumps(pid, ensure_ascii=False))
            .replace('__QUERY__', json.dumps(query, ensure_ascii=False)))


def buy_sheet_js():
    return js_from_naver('NAVER_ADD_BUTTON_JS') + '\n' + js_from_naver('NAVER_BUY_SHEET_JS')


def diag_js():
    return js_from_naver('NAVER_DIAG_JS')


def cart_bar_probe_js():
    """v2.7: 구매바 출현 신호는 탐색기(NAVER_ADD_BUTTON_JS) 뒤에서 실행해야 합니다."""
    return js_from_naver('NAVER_ADD_BUTTON_JS') + '\n' + js_from_naver('NAVER_CART_BAR_PROBE_JS')


def cart_scroll_js(px=240):
    """v2.7: 지연 마운트를 유도하는 스크롤(`__SCROLL_PX__` 자리)."""
    return js_from_naver('NAVER_CART_SCROLL_JS').replace('__SCROLL_PX__', str(px))


def product_js():
    """NAVER_PRODUCT_JS 는 담기 버튼 탐색기(NAVER_ADD_BUTTON_JS)를 먼저 실행해야 합니다."""
    return js_from_naver('NAVER_ADD_BUTTON_JS') + '\n' + js_from_naver('NAVER_PRODUCT_JS')


def cart_click_js():
    return js_from_naver('NAVER_ADD_BUTTON_JS') + '\n' + js_from_naver('NAVER_CART_CLICK_JS')


def verify_js(before='1'):
    return js_from_naver('NAVER_CART_VERIFY_JS').replace('__BEFORE__', before)


# ---------------------------------------------------------------------------
# 검색
# ---------------------------------------------------------------------------

SEARCH_HTML = """<html><head><title>신라면 : 네이버쇼핑</title></head><body>
<div class="gnb"><a href="https://shopping.naver.com/cart">장바구니</a></div>
<ul class="list">
  <li class="product_item">
    <a href="https://brand.naver.com/nongshim/products/9747895127">
      <img alt="농심 신라면 120g, 5개">
      <strong class="product_title">농심 신라면 120g, 5개</strong>
      <span class="price"><del>5,500원</del><em class="discount">12%</em><strong class="sale_price">4,830원</strong></span>
      <span class="delivery">무료배송</span>
    </a>
  </li>
  <li class="product_item">
    <a href="https://smartstore.naver.com/kwangjin-farm/products/13408044387">
      <img alt="광진농원 카라향 3kg">
      <strong class="product_title">광진농원 카라향 3kg</strong>
      <span class="price"><strong class="sale_price">19,900원</strong></span>
      <span class="delivery">배송비 3,000원</span>
    </a>
  </li>
  <li class="product_item">
    <a href="https://brand.naver.com/nongshim/products/9747895127?NaPm=dup">농심 신라면 120g, 5개 (중복)</a>
  </li>
</ul>
</body></html>"""


def test_search_cards():
    print('[N1] 네이버 검색 결과 카드: 브랜드스토어·스마트스토어, 취소선 원가/할인가, 배송비')
    ctx = make_ctx(SEARCH_HTML)
    out = run(ctx, search_js(10))
    items = out.get('items') or []
    check('count == 2 (중복 상품 제거)', out.get('count') == 2, out)
    first = items[0] if items else {}
    check('product_id == 9747895127', first.get('product_id') == '9747895127', first)
    check('mall == brand', first.get('mall') == 'brand', first)
    check('store == nongshim', first.get('store') == 'nongshim', first)
    check('name 에 신라면', '신라면' in (first.get('name') or ''), first.get('name'))
    check('price == 4830 (취소선 5,500원 제외)', first.get('price') == 4830, first)
    check('shipping 무료배송', first.get('shipping') == '무료배송' and first.get('shipping_fee') == 0, first)
    check('url 이 brand 상품 주소', first.get('url') == 'https://brand.naver.com/nongshim/products/9747895127', first)
    second = items[1] if len(items) > 1 else {}
    check('두 번째는 smartstore', second.get('mall') == 'smartstore', second)
    check('배송비 3,000원', second.get('shipping_fee') == 3000, second)
    check('site == naver', out.get('site') == 'naver', out.get('site'))
    check('query 디코딩', out.get('query') == '신라면', out.get('query'))


def test_search_rank_li_first():
    print('[N2] 검색 결과: 목록(li) 항목이 위젯(div) 링크보다 먼저')
    html = """<html><head><title>검색</title></head><body>
    <div class="widget"><a href="https://smartstore.naver.com/widget/products/999">
      <img alt="추천 위젯 상품"><span class="price">1,000원</span></a></div>
    <div class="result_area">
      <li class="product_item"><a href="https://brand.naver.com/kwangdong/products/5348388501">
        <strong class="product_title">광동 삼다수 2L 6병</strong>
        <span class="price"><strong class="sale_price">5,400원</strong></span>
        <span class="ad">광고</span>
      </a></li>
    </div>
    </body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, search_js(10))
    items = out.get('items') or []
    check('li 결과가 첫 항목', bool(items) and items[0].get('product_id') == '5348388501', items)
    check('광고 표시', bool(items) and items[0].get('ad') is True, items[0] if items else None)
    check('count == 2', out.get('count') == 2, out)


def test_search_next_data_fallback():
    print('[N3] 검색 DOM 이 비었을 때 __NEXT_DATA__ JSON 폴백')
    payload = {
        "props": {"pageProps": {"compositeList": {"list": [
            {"item": {"link": "https://brand.naver.com/kwangdong/products/5348388501",
                      "productTitle": "광동 직영 삼다수 무라벨 2L",
                      "discountedSalePrice": 12900, "lowPrice": "9900"}},
            {"item": {"link": "https://smartstore.naver.com/kwangjin-farm/products/13408044387",
                      "productTitle": "광진농원 카라향 3kg", "price": "3,000"}}
        ]}}}
    }
    html = ('<html><head><title>검색</title></head><body>'
            '<script id="__NEXT_DATA__" type="application/json">'
            + json.dumps(payload, ensure_ascii=False) + '</script></body></html>')
    ctx = make_ctx(html)
    out = run(ctx, search_js(10))
    items = out.get('items') or []
    check('count == 2 (JSON 폴백)', out.get('count') == 2, out)
    check('first price == 12900 (discountedSalePrice)', bool(items) and items[0].get('price') == 12900, items[0] if items else None)
    check('second price == 3000 (문자열 price)', len(items) > 1 and items[1].get('price') == 3000, items)
    check('source == next_data', bool(items) and items[0].get('source') == 'next_data', items[0] if items else None)


def test_search_ready():
    print('[N4] 검색 준비 신호: 결과 항목/결과 없음/홈')
    ctx = make_ctx(SEARCH_HTML)
    check('결과 있음 → 1', ctx.eval(search_ready_js()) == 1)
    empty = """<html><head><title>검색</title></head><body><div>검색결과가 없습니다</div></body></html>"""
    ctx2 = make_ctx(empty)
    check('결과 없음 문구 → 1', ctx2.eval(search_ready_js()) == 1)
    home = """<html><head><title>네이버쇼핑</title></head><body><div>오늘의 추천</div></body></html>"""
    ctx3 = make_ctx(home, 'https://shopping.naver.com/')
    check('홈 → 0', ctx3.eval(search_ready_js()) == 0)
    restricted = """<html><head><title>잠시 후</title></head><body><div>일시적으로 접속이 제한되었습니다</div></body></html>"""
    ctx4 = make_ctx(restricted)
    check('접속 제한 문구 → 1', ctx4.eval(search_ready_js()) == 1)


def test_page_state():
    print('[N5] 페이지 상태: 브랜드 상품 / 로그인 / 장바구니')
    prod = make_ctx('<html><body><div>x</div></body></html>',
                    'https://brand.naver.com/nongshim/products/9747895127')
    out = run(prod, js_from_naver('NAVER_PAGE_STATE_JS'))
    check('on_naver true', out.get('on_naver') is True, out)
    check('is_product true', out.get('is_product') is True, out)
    check('host == brand.naver.com', out.get('host') == 'brand.naver.com', out)
    login = make_ctx('<html><body>로그인</body></html>', 'https://nid.naver.com/nidlogin.login?mode=form')
    out2 = run(login, js_from_naver('NAVER_PAGE_STATE_JS'))
    check('로그인 화면 is_login true', out2.get('is_login') is True, out2)
    cart = make_ctx('<html><body>장바구니</body></html>', 'https://shopping.naver.com/cart')
    out3 = run(cart, js_from_naver('NAVER_PAGE_STATE_JS'))
    check('장바구니 is_cart true', out3.get('is_cart') is True, out3)


# ---------------------------------------------------------------------------
# 상품 상세
# ---------------------------------------------------------------------------

PRODUCT_HTML = """<html><head><title>하이트제로 500ml 24캔 : 하이트진로 브랜드스토어</title>
<meta property="og:title" content="하이트제로 500ml 24캔">
</head><body>
<h2 class="product_title">하이트제로 500ml 24캔</h2>
<div class="price_area"><strong class="sale_price">24,900원</strong></div>
<div class="buy_bar fixed"><a class="btn_cart" href="javascript:void(0)">장바구니</a>
<a class="btn_buy" href="javascript:void(0)">바로구매</a></div>
</body></html>"""


def test_product_preloaded_state():
    print('[N6] 상품 상세: __PRELOADED_STATE__ (이름/할인가/정가/할인율/재고/이미지)')
    ctx = make_ctx(PRODUCT_HTML, 'https://brand.naver.com/hitejinro-b/products/10361757850')
    state = {
        "simpleProductForDetailPage": {
            "id": "10361757850", "productNo": 9000001,
            "dispName": "하이트제로 500ml 24캔",
            "dispDiscountedSalePrice": 24900, "salePrice": 30000, "discountedSalePrice": 24900,
            "benefitsView": {"discountedRatio": 17},
            "stockQuantity": 12,
            "representImage": {"url": "https://img.naver.com/hite.jpg"}
        }
    }
    ctx.eval('window.__PRELOADED_STATE__ = %s;' % json.dumps(state, ensure_ascii=False))
    out = run(ctx, product_js())
    check('mall == brand', out.get('mall') == 'brand', out)
    check('store == hitejinro-b', out.get('store') == 'hitejinro-b', out)
    check('product_id == 10361757850', out.get('product_id') == '10361757850', out)
    check('name == 하이트제로 500ml 24캔', out.get('name') == '하이트제로 500ml 24캔', out.get('name'))
    check('price == 24900', out.get('price') == 24900, out)
    check('list_price == 30000', out.get('list_price') == 30000, out)
    check('discount_rate == 17%', out.get('discount_rate') == '17%', out)
    check('sold_out false', out.get('sold_out') is False, out)
    check('stock 12', out.get('stock') == 12, out)
    check('image', out.get('image') == 'https://img.naver.com/hite.jpg', out.get('image'))
    check('price_source preloaded_state', out.get('price_source') == 'preloaded_state', out)
    check('has_cart_button true', out.get('has_cart_button') is True, out)


def test_product_json_ld():
    print('[N7] 상품 상세: JSON-LD(schema.org Product) 폴백 + 품절 판정')
    html = """<html><head><title>광동 삼다수 : 브랜드스토어</title>
    <script type="application/ld+json">{"@context":"https://schema.org","@type":"Product",
    "name":"광동 직영 삼다수 무라벨 2L 6병","image":"https://img.naver.com/sd.jpg",
    "offers":{"@type":"Offer","price":"5400","priceCurrency":"KRW",
    "availability":"https://schema.org/OutOfStock","seller":{"@type":"Organization","name":"광동제약"}}}</script>
    </head><body><div class="soldout">일시 품절</div></body></html>"""
    ctx = make_ctx(html, 'https://brand.naver.com/kwangdong/products/5348388501')
    out = run(ctx, product_js())
    check('name from JSON-LD', out.get('name') == '광동 직영 삼다수 무라벨 2L 6병', out.get('name'))
    check('price == 5400', out.get('price') == 5400, out)
    check('sold_out true (availability)', out.get('sold_out') is True, out)
    check('seller 광동제약', out.get('seller') == '광동제약', out)
    check('image from JSON-LD', out.get('image') == 'https://img.naver.com/sd.jpg', out.get('image'))


def test_product_sold_out_text():
    print('[N8] 상품 상세: 품절(스마트스토어 카라향) — 상태 JSON 없이 화면 문구로 판정')
    html = """<html><head><title>광진농원 카라향 3kg : 스마트스토어</title>
    <meta property="og:title" content="광진농원 카라향 3kg">
    <meta property="product:price:amount" content="19900">
    </head><body>
    <h2>광진농원 카라향 3kg</h2>
    <div class="soldout_area">일시 품절</div>
    <div>배송비 3,000원</div>
    </body></html>"""
    ctx = make_ctx(html, 'https://smartstore.naver.com/kwangjin-farm/products/13408044387')
    out = run(ctx, product_js())
    check('sold_out true', out.get('sold_out') is True, out)
    check('price 19900 from meta', out.get('price') == 19900, out)
    check('has_cart_button false', out.get('has_cart_button') is False, out)
    check('shipping_fee 3000', out.get('shipping_fee') == 3000, out)
    check('mall smartstore', out.get('mall') == 'smartstore', out)


def test_product_adult_check():
    print('[N10a] 상품 상세: 성인(연령) 확인 화면을 구분해 알려 줌')
    html = """<html><head><title>하이트제로 : 브랜드스토어</title></head><body>
    <div class="age_gate">본인확인 후 이용할 수 있습니다</div>
    </body></html>"""
    ctx = make_ctx(html, 'https://brand.naver.com/hitejinro-b/products/10361757850')
    out = run(ctx, product_js())
    check('ok false', out.get('ok') is False, out)
    check('stage adult_verification_required', out.get('stage') == 'adult_verification_required', out)
    check('adult_check true', out.get('adult_check') is True, out)


def test_product_options():
    print('[N9] 상품 상세: 옵션 목록(품절 옵션 구분)')
    html = """<html><head><title>신라면 : 브랜드스토어</title>
    <meta property="og:title" content="농심 신라면 120g, 5개">
    <meta property="product:price:amount" content="4830">
    </head><body>
    <h2>농심 신라면 120g, 5개</h2>
    <select class="product_option">
      <option value="">옵션을 선택하세요</option>
      <option value="1">5개입</option>
      <option value="2" disabled>30개입 (품절)</option>
    </select>
    <div class="buy_bar fixed"><button class="btn_cart">장바구니</button>
    <button class="btn_buy">바로구매</button></div>
    </body></html>"""
    ctx = make_ctx(html, 'https://brand.naver.com/nongshim/products/9747895127')
    out = run(ctx, product_js())
    opts = out.get('options') or []
    names = [o.get('name') for o in opts]
    check('옵션 2개(안내 문구 제외)', len(opts) == 2, opts)
    check('5개입 포함', '5개입' in names, names)
    check('품절 옵션 표시', any(o.get('sold_out') for o in opts), opts)
    check('has_cart_button true (button)', out.get('has_cart_button') is True, out)


# ---------------------------------------------------------------------------
# 장바구니
# ---------------------------------------------------------------------------

CART_HTML = """<html><head><title>광동 삼다수 : 브랜드스토어</title></head><body>
<div class="gnb"><a class="cart_link" href="https://shopping.naver.com/cart">장바구니</a>
<span class="cart-count">1</span></div>
<h2>광동 직영 삼다수 무라벨 2L 6병</h2>
<div class="buy_bar fixed">
  <a class="btn_cart" href="javascript:void(0)">장바구니</a>
  <a class="btn_buy" href="javascript:void(0)">바로구매</a>
</div>
</body></html>"""


def test_cart_click_picks_add_not_buy():
    print('[N10] 담기 클릭: 구매 바의 장바구니를 누르고(바로구매 금지) 보기 링크는 건너뜀')
    ctx = make_ctx(CART_HTML, 'https://brand.naver.com/kwangdong/products/5348388501')
    out = run(ctx, cart_click_js())
    check('clicked true', out.get('clicked') is True, out)
    check('label == 장바구니', out.get('label') == '장바구니', out)
    check('바로구매 아님', '바로' not in (out.get('label') or ''), out)
    check('cart_view_link false', out.get('cart_view_link') is False, out)
    check('in_buy_bar true', out.get('in_buy_bar') is True, out)
    clicks = ctx.eval('__clicks.length')
    check('클릭 1회만', clicks == 1, clicks)


def test_cart_click_no_button():
    print('[N11] 담기 클릭: 보기 링크만 있는 화면에서는 누르지 않음')
    html = """<html><head><title>상품</title></head><body>
    <div class="gnb"><a href="https://shopping.naver.com/cart">장바구니</a></div>
    <h2>품절 상품</h2><div class="soldout">일시 품절</div>
    </body></html>"""
    ctx = make_ctx(html, 'https://smartstore.naver.com/kwangjin-farm/products/13408044387')
    out = run(ctx, cart_click_js())
    check('clicked false', out.get('clicked') is False, out)
    check('error cart_button_not_found', out.get('error') == 'cart_button_not_found', out)
    check('디버그 정보 있음', isinstance(out.get('debug'), dict), out.get('debug'))
    check('클릭 0회', ctx.eval('__clicks.length') == 0)


def test_cart_verify_api_hook():
    print('[N12] 담기 판정: 담기 API 2xx 응답 → confirmed')
    ctx = make_ctx(CART_HTML, 'https://brand.naver.com/kwangdong/products/5348388501')
    pre = run(ctx, js_from_naver('NAVER_CART_STATE_JS'))
    check('클릭 전 배지 1', pre.get('cart_count') == 1, pre)
    ctx.eval('__xhr("POST", "https://brand.naver.com/n/v2/carts", 200, "{\\"ok\\":true}")')
    out = run(ctx, verify_js('1'))
    check('hook_adds >= 1', out.get('hook_adds', 0) >= 1, out)
    check('confirmed true', out.get('confirmed') is True, out)
    check('cart_api_ok 신호', 'cart_api_ok' in (out.get('added_signals') or []), out)


def test_cart_verify_confirm_text():
    print('[N13] 담기 판정: 클릭 뒤 새로 뜬 확인 문구 → confirmed / 이전부터 있던 문구는 무시')
    ctx = make_ctx(CART_HTML, 'https://brand.naver.com/kwangdong/prododucts/5348388501'.replace('prododucts', 'products'))
    run(ctx, js_from_naver('NAVER_CART_STATE_JS'))
    ctx.eval('__mk("div", {"class":"layer_toast"}, "장바구니에 담았습니다")')
    out = run(ctx, verify_js('1'))
    check('confirmed true (새 문구)', out.get('confirmed') is True, out)
    check('confirm_text', out.get('confirm_text') == '장바구니에 담았습니다', out)

    stale = """<html><head><title>상품</title></head><body>
    <div class="layer_toast">장바구니에 담았습니다</div>
    <div class="buy_bar fixed"><a class="btn_cart" href="javascript:void(0)">장바구니</a></div>
    </body></html>"""
    ctx2 = make_ctx(stale, 'https://brand.naver.com/kwangdong/products/5348388501')
    run(ctx2, js_from_naver('NAVER_CART_STATE_JS'))
    out2 = run(ctx2, verify_js('1'))
    check('이전 문구는 무시(confirmed false)', out2.get('confirmed') is False, out2)


def test_cart_verify_option_needed():
    print('[N14] 담기 판정: 옵션 선택 안내가 새로 뜨면 needs_option')
    ctx = make_ctx(CART_HTML, 'https://brand.naver.com/kwangdong/products/5348388501')
    run(ctx, js_from_naver('NAVER_CART_STATE_JS'))
    ctx.eval('__mk("div", {"class":"option_layer"}, "옵션을 선택해 주세요")')
    out = run(ctx, verify_js('1'))
    check('needs_option true', out.get('needs_option') is True, out)
    check('메시지에 옵션', '옵션' in (out.get('message') or ''), out.get('message'))


def test_cart_verify_badge_up():
    print('[N15] 담기 판정: 장바구니 배지 1 → 2')
    ctx = make_ctx(CART_HTML, 'https://brand.naver.com/kwangdong/products/5348388501')
    run(ctx, js_from_naver('NAVER_CART_STATE_JS'))
    ctx.eval('__setText(".cart-count", "2")')
    out = run(ctx, verify_js('1'))
    check('confirmed true (badge_up)', out.get('confirmed') is True, out)
    check('badge_up 신호', 'badge_up' in (out.get('added_signals') or []), out)


# ---------------------------------------------------------------------------
# v2.6 — 직전 DOM 잔존·SPA 대기·모바일 가격·바텀시트
# ---------------------------------------------------------------------------

MOBILE_PRODUCT_HTML = """<html><head><title>하이트제로 500ml 24캔 : 하이트진로 브랜드스토어</title>
<meta property="og:title" content="하이트제로 500ml 24캔">
</head><body>
<div class="_2LY7DqCnwR">
  <span class="_3xG"><em class="_1r">17%</em><strong class="_9k">24,900</strong><span class="_1w">원</span></span>
  <del class="_1aB">30,000원</del>
  <p class="_2unit">100g당 1,038원</p>
  <p class="_ship">배송비 3,000원</p>
</div>
<div class="_buyBar"><button class="_cart">장바구니</button><button class="_buy">구매하기</button></div>
</body></html>"""


def test_product_mobile_price_dom():
    print('[N17] 모바일 상세: 난독화 클래스에서 판매가(원) 우선 — 취소선·100g당 단가·배송비 제외')
    ctx = make_ctx(MOBILE_PRODUCT_HTML, 'https://m.brand.naver.com/hitejinro-b/products/10361757850')
    out = run(ctx, product_js())
    check('price 24900 (del 30,000원 제외)', out.get('price') == 24900, out.get('price'))
    check('list_price 30000', out.get('list_price') == 30000, out.get('list_price'))
    check('price_source dom_mobile', out.get('price_source') == 'dom_mobile', out.get('price_source'))
    check('mall brand (m. 호스트)', out.get('mall') == 'brand', out.get('mall'))
    check('product_id', out.get('product_id') == '10361757850', out.get('product_id'))
    dom = out.get('price_dom') or []
    check('단가 1,038·배송비 3,000 후보 제외', all(c.get('value') not in (1038, 3000) for c in dom), dom)
    check('has_cart_button true (하단 바)', out.get('has_cart_button') is True, out)


def test_product_preloaded_variants():
    print('[N18] 모바일 상세: __PRELOADED_STATE__.product 경로·상품번호 일치, 추천 상품 오인 방지')
    html = """<html><head><title>신라면 : 농심</title></head><body>
    <div class="detail">농심 신라면 120g, 5개 · 4,830원 · 무료배송</div>
    <div class="buy_bar fixed"><button class="btn_cart">장바구니</button></div>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.brand.naver.com/nongshim/products/9747895127')
    state = {
        "product": {"id": "9747895127", "dispName": "농심 신라면 120g, 5개",
                    "salePrice": 4830, "normalPrice": 5500, "stockQuantity": 40},
        "recommend": {"id": "999", "name": "추천 다른 상품", "price": 1000}
    }
    ctx.eval('window.__PRELOADED_STATE__ = %s;' % json.dumps(state, ensure_ascii=False))
    out = run(ctx, product_js())
    check('price 4830 (상품번호 일치 객체)', out.get('price') == 4830, out.get('price'))
    check('추천 상품 1000 으로 새지 않음', out.get('price') != 1000, out.get('price'))
    check('name dispName', out.get('name') == '농심 신라면 120g, 5개', out.get('name'))
    check('price_source preloaded_state', out.get('price_source') == 'preloaded_state', out.get('price_source'))
    check('stock 40', out.get('stock') == 40, out.get('stock'))
    check('preloaded_path product', (out.get('preloaded_path') or '').startswith('product'), out.get('preloaded_path'))


def test_product_ready_navigation_gate():
    print('[N19] SPA 대기: 직전 상품·짧은 본문에서는 준비 신호 0 (직전 DOM 잔존 차단)')
    long_text = '하이트제로 500ml 24캔 상세 안내입니다. ' * 12
    html = ('<html><head><title>하이트제로</title></head><body><h2>하이트제로 500ml 24캔</h2>'
            '<div class="price_area"><strong>24,900원</strong></div>'
            '<div>%s</div></body></html>' % long_text)
    ctx_a = make_ctx(html, 'https://brand.naver.com/nongshim/products/9747895127')
    check('다른 상품 번호 요청 → 0', ctx_a.eval(product_ready_js('10361757850')) == 0)
    check('같은 상품 번호 → 1', ctx_a.eval(product_ready_js('9747895127')) == 1)
    check('최소 이동 판정: 다른 상품 → 0', ctx_a.eval(nav_gate_js('product', '10361757850')) == 0)
    check('최소 이동 판정: 같은 상품 → 1', ctx_a.eval(nav_gate_js('product', '9747895127')) == 1)
    tiny = '<html><body><h2>하이트제로</h2><div>24,900원</div></body></html>'
    ctx_b = make_ctx(tiny, 'https://brand.naver.com/nongshim/products/9747895127')
    check('본문 200자 미만 → 0 (React 미렌더)', ctx_b.eval(product_ready_js('9747895127')) == 0)
    check('본문 조건을 10자로 낮추면 1', ctx_b.eval(product_ready_js('9747895127', 10)) == 1)
    login = make_ctx('<html><body>로그인</body></html>', 'https://nid.naver.com/nidlogin.login?mode=form')
    check('로그인 화면 → 1', login.eval(product_ready_js('9747895127')) == 1)
    cart_tiny = make_ctx(tiny, 'https://brand.naver.com/nongshim/products/9747895127')
    check('담기 준비 신호도 본문 200자 미만 → 0', cart_tiny.eval(cart_ready_js('9747895127')) == 0)


def test_search_query_gate():
    print('[N20] 검색 대기: 주소의 검색어가 요청과 같아야 준비 완료(직전 검색 결과 잔존 방지)')
    url = 'https://search.shopping.naver.com/search/all?query=%EC%8B%A0%EB%9D%BC%EB%A9%B4'
    ctx = make_ctx(SEARCH_HTML, url)
    check('같은 검색어 → 1', ctx.eval(search_ready_js('신라면')) == 1)
    check('다른 검색어 → 0', ctx.eval(search_ready_js('콜라')) == 0)
    check('검색어 미지정 → 1', ctx.eval(search_ready_js('')) == 1)
    noq = make_ctx(SEARCH_HTML, 'https://m.search.shopping.naver.com/search/all')
    check('주소에 검색어가 없으면 관대하게 1', noq.eval(search_ready_js('콜라')) == 1)


SHEET_HTML = """<html><head><title>농심 신라면</title></head><body>
<div class="detail">농심 신라면 120g, 5개 4,830원</div>
<div class="buy_bar fixed">
  <button class="btn_buy">구매하기</button>
  <button class="btn_now">바로구매</button>
</div>
</body></html>"""


def test_cart_bottomsheet():
    print('[N21] 담기: 구매하기 → 옵션 바텀시트 안 장바구니 (바로구매·결제 금지)')
    ctx = make_ctx(SHEET_HTML, 'https://m.brand.naver.com/nongshim/products/9747895127')
    first = run(ctx, cart_click_js())
    check('처음엔 담기 버튼 없음', first.get('clicked') is False, first)
    check('reason no_add_button', first.get('reason') == 'no_add_button', first)
    buy = first.get('buy_candidate') or {}
    check('구매하기 후보', buy.get('label') == '구매하기', buy)
    sheet = run(ctx, buy_sheet_js())
    check('시트 열기 opened', sheet.get('opened') is True, sheet)
    check('구매하기 라벨', sheet.get('buy_label') == '구매하기', sheet)
    check('클릭 1회(구매하기만)', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('바로구매 클릭 없음', '바로' not in str(ctx.eval('String(__clicks[0].innerText)')),
          ctx.eval('String(__clicks[0].innerText)'))
    ctx.eval('__mk("div", {"class":"option_sheet"});')
    ctx.eval('__mk("button", {"class":"option_cart"}, "장바구니");')
    second = run(ctx, cart_click_js())
    check('시트 안 장바구니 클릭', second.get('clicked') is True, second)
    check('라벨 장바구니', second.get('label') == '장바구니', second)
    check('클릭 누적 2회(구매하기+장바구니)', ctx.eval('__clicks.length') == 2, ctx.eval('__clicks.length'))


def test_cart_header_excluded():
    print('[N22] 담기: 상단 헤더·span.blind 제외, 하단 바 aria-label 아이콘 버튼 인정')
    html = """<html><head><title>상품</title></head><body>
    <header class="gnb"><a href="https://shopping.naver.com/cart"><span class="blind">장바구니</span></a></header>
    <div class="detail">광동 삼다수 2L 6병 5,400원</div>
    <div class="buy_bar fixed"><button aria-label="장바구니" class="ic_cart"></button></div>
    </body></html>"""
    ctx = make_ctx(html, 'https://brand.naver.com/kwangdong/products/5348388501')
    out = run(ctx, cart_click_js())
    check('clicked true (하단 aria 버튼)', out.get('clicked') is True, out)
    check('label 장바구니', out.get('label') == '장바구니', out)
    check('in_header false', out.get('in_header') is False, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    header_only = """<html><head><title>상품</title></head><body>
    <header class="gnb"><a href="https://shopping.naver.com/cart"><span class="blind">장바구니</span></a></header>
    <div class="detail">광동 삼다수 2L 6병 5,400원</div>
    </body></html>"""
    ctx2 = make_ctx(header_only, 'https://brand.naver.com/kwangdong/products/5348388501')
    out2 = run(ctx2, cart_click_js())
    check('헤더뿐이면 클릭 0', out2.get('clicked') is False, out2)
    check('debug 에 blind 샘플', 'blind' in json.dumps(out2.get('debug'), ensure_ascii=False), out2.get('debug'))
    check('헤더뿐이면 클릭 0회', ctx2.eval('__clicks.length') == 0, ctx2.eval('__clicks.length'))


def test_diag_fields():
    print('[N23] 진단 필드: final_url·has_preloaded_state·preloaded_keys·body_text_len·visible_buttons')
    html = """<html><head><title>하이트제로</title></head><body>
    <h2>하이트제로 500ml 24캔</h2>
    <div class="price"><strong>24,900원</strong></div>
    <div class="buy_bar fixed"><button class="btn_cart">장바구니</button><button class="btn_buy">구매하기</button></div>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.brand.naver.com/hitejinro-b/products/10361757850')
    ctx.eval('window.__PRELOADED_STATE__ = {"simpleProductForDetailPage": {"dispDiscountedSalePrice": 24900}};')
    out = run(ctx, diag_js())
    check('final_url', out.get('final_url') == 'https://m.brand.naver.com/hitejinro-b/products/10361757850',
          out.get('final_url'))
    check('has_preloaded_state', out.get('has_preloaded_state') is True, out)
    check('preloaded_keys', 'simpleProductForDetailPage' in (out.get('preloaded_keys') or []), out.get('preloaded_keys'))
    check('body_text_len > 0', (out.get('body_text_len') or 0) > 0, out.get('body_text_len'))
    btns = out.get('visible_buttons') or []
    labels = [b.get('text') for b in btns]
    check('visible_buttons 에 장바구니', '장바구니' in labels, btns)
    check('버튼 항목에 tag/cls/aria', bool(btns) and all(k in btns[0] for k in ('tag', 'cls', 'aria')), btns)


# ---------------------------------------------------------------------------
# v2.7 — 하단 고정 구매바(지연 마운트·아이콘 버튼·div/span)·뷰어 옵션 필터·진단
# ---------------------------------------------------------------------------

VIEWER_OPTIONS_HTML = """<html><head><title>신라면 : 브랜드스토어</title>
<meta property="og:title" content="농심 신라면 120g, 5개">
<meta property="product:price:amount" content="4830">
</head><body>
<h2>농심 신라면 120g, 5개</h2>
<div class="se-viewer se_component">
  <div class="option_toolbar">
    <button class="option_btn">설정</button>
    <button class="option_btn">글자 크기</button>
    <button class="option_btn">배경색</button>
    <button class="option_btn">나눔고딕</button>
  </div>
</div>
<ul class="option_list">
  <li class="option_item"><a>5개입</a></li>
  <li class="option_item"><a>30개입</a></li>
</ul>
</body></html>"""


def test_product_options_viewer_filtered():
    print('[N24] 상품 상세: 뷰어/에디터 설정 버튼(설정·글자 크기·배경색·나눔고딕)은 옵션에서 제외')
    ctx = make_ctx(VIEWER_OPTIONS_HTML, 'https://brand.naver.com/nongshim/products/9747895127')
    out = run(ctx, product_js())
    opts = out.get('options') or []
    names = [o.get('name') for o in opts]
    check('옵션은 실제 2개만', names == ['5개입', '30개입'], names)
    check('설정 제외', '설정' not in names, names)
    check('글자 크기 제외', '글자 크기' not in names, names)
    check('배경색 제외', '배경색' not in names, names)
    check('나눔고딕 제외', '나눔고딕' not in names, names)
    check('제외 건수 기록(options_viewer_skipped >= 4)', (out.get('options_viewer_skipped') or 0) >= 4,
          out.get('options_viewer_skipped'))


BOTTOM_DIV_HTML = """<html><head><title>농심 신라면 : 브랜드스토어</title></head><body>
<div class="detail">농심 신라면 120g, 5개 · 4,830원</div>
<div class="buy_bar" style="position: fixed; top: 740px; height: 56px; width: 400px">
  <div class="btn_cart" style="top: 744px; height: 48px; width: 96px">장바구니</div>
  <div class="btn_buy" style="top: 744px; height: 48px; width: 200px">구매하기</div>
</div>
</body></html>"""


def test_cart_bottom_bar_div_span():
    print('[N25] 담기: 하단 고정 바의 div/span 장바구니·구매하기를 인정 (button/a 만이 아님)')
    ctx = make_ctx(BOTTOM_DIV_HTML, 'https://m.brand.naver.com/nongshim/products/9747895127')
    out = run(ctx, cart_click_js())
    check('clicked true', out.get('clicked') is True, out)
    check('label 장바구니', out.get('label') == '장바구니', out)
    check('tag DIV', out.get('tag') == 'DIV', out.get('tag'))
    check('구매하기 클릭 없음', ctx.eval('__clicks.length') == 1 and
          '구매' not in str(ctx.eval('String(__clicks[0].innerText)')),
          ctx.eval('String(__clicks[0].innerText)'))

    buy_only = """<html><head><title>농심 신라면</title></head><body>
    <div class="detail">농심 신라면 4,830원</div>
    <div class="buy_bar" style="position: fixed; top: 740px; height: 56px; width: 400px">
      <div class="btn_buy" style="top: 744px; height: 48px; width: 220px">구매하기</div>
    </div>
    </body></html>"""
    ctx2 = make_ctx(buy_only, 'https://m.brand.naver.com/nongshim/products/9747895127')
    first = run(ctx2, cart_click_js())
    check('담기 버튼 없음 → no_add_button', first.get('clicked') is False and first.get('reason') == 'no_add_button', first)
    buy = first.get('buy_candidate') or {}
    check('구매하기 후보가 div', buy.get('label') == '구매하기' and buy.get('tag') == 'DIV', buy)
    sheet = run(ctx2, buy_sheet_js())
    check('div 구매하기로 시트 열기', sheet.get('opened') is True and sheet.get('buy_tag') == 'DIV', sheet)
    check('클릭 1회(구매하기만)', ctx2.eval('__clicks.length') == 1, ctx2.eval('__clicks.length'))


GEOMETRY_HTML = """<html><head><title>광동 삼다수</title></head><body>
<header class="gnb"><a href="https://shopping.naver.com/cart"><span class="blind">장바구니</span></a></header>
<div class="detail">광동 삼다수 2L 6병 5,400원</div>
<div class="layer2" style="top: 720px; height: 80px; width: 400px">
  <div class="txt2" style="top: 730px; height: 60px; width: 120px">장바구니</div>
</div>
</body></html>"""


def test_cart_bottom_geometry():
    print('[N26] 담기: 클래스 힌트가 없어도 화면 하단(innerHeight-180)이면 구매바로 판정')
    ctx = make_ctx(GEOMETRY_HTML, 'https://brand.naver.com/kwangdong/products/5348388501')
    out = run(ctx, cart_click_js())
    check('clicked true (하단 좌표)', out.get('clicked') is True, out)
    check('label 장바구니', out.get('label') == '장바구니', out.get('label'))
    check('selector text:cart', out.get('selector') == 'text:cart', out.get('selector'))
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))


ICON_BAR_HTML = """<html><head><title>하이트제로</title></head><body>
<div class="detail">하이트제로 500ml 24캔 · 24,900원</div>
<div class="bottom_area" style="position: fixed; top: 730px; height: 70px; width: 400px">
  <button class="ic_wish" aria-label="찜" style="top: 740px; height: 52px; width: 52px"><svg></svg></button>
  <button class="ic_share" aria-label="공유" style="top: 740px; height: 52px; width: 52px"><img></button>
  <button class="ic_cart" style="top: 740px; height: 52px; width: 52px"><svg></svg></button>
  <button class="btn_buy" style="top: 740px; height: 52px; width: 180px">구매하기</button>
</div>
</body></html>"""


def test_cart_icon_only_button():
    print('[N27] 담기: 구매하기 옆 정사각형 아이콘-only(svg) 장바구니 버튼 — 찜·공유는 제외')
    ctx = make_ctx(ICON_BAR_HTML, 'https://m.brand.naver.com/hitejinro-b/products/10361757850')
    out = run(ctx, cart_click_js())
    check('clicked true (아이콘 버튼)', out.get('clicked') is True, out)
    check('label 은 비어 있음', (out.get('label') or '') == '', out.get('label'))
    check('tag BUTTON', out.get('tag') == 'BUTTON', out.get('tag'))
    clicked_cls = str(ctx.eval('String(__clicks[0].className)'))
    check('누른 것은 ic_cart (찜·공유 아님)', 'ic_cart' in clicked_cls, clicked_cls)
    check('구매하기 클릭 없음', 'btn_buy' not in clicked_cls, clicked_cls)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))


def test_diag_bottom_bar_buttons():
    print('[N28] 진단: diag.bottom_bar_buttons — 하단 바 태그/텍스트/aria/클래스/y/h/아이콘')
    ctx = make_ctx(ICON_BAR_HTML, 'https://m.brand.naver.com/hitejinro-b/products/10361757850')
    out = run(ctx, diag_js())
    bar = out.get('bottom_bar_buttons') or []
    check('bottom_bar_buttons 존재', isinstance(bar, list) and len(bar) > 0, out.get('bottom_bar_buttons'))
    texts = [b.get('text') for b in bar]
    check('구매하기가 하단 목록에', '구매하기' in texts, texts)
    check('찜 아이콘 aria 기록', any(b.get('aria') == '찜' for b in bar), bar)
    check('ic_cart 아이콘 표시', any(b.get('cls') == 'ic_cart' and b.get('icon') is True for b in bar), bar)
    check('좌표 y/h 포함', all(isinstance(b.get('y'), int) and isinstance(b.get('h'), int) for b in bar), bar)
    check('하단 y 는 700 이상', all((b.get('y') or 0) >= 700 for b in bar), bar)
    rect = """<html><head><title>상품</title></head><body>
    <header class="gnb"><a href="https://shopping.naver.com/cart"><span class="blind">장바구니</span></a></header>
    <div class="detail">상품 4,830원</div>
    <div class="buy_bar" style="position: fixed; top: 740px; height: 56px; width: 400px">
      <div class="btn_cart" style="top: 744px; height: 48px; width: 96px">장바구니</div>
    </div></body></html>"""
    ctx2 = make_ctx(rect, 'https://brand.naver.com/nongshim/products/9747895127')
    out2 = run(ctx2, diag_js())
    labels2 = [b.get('text') for b in (out2.get('bottom_bar_buttons') or [])]
    check('fixed 바의 장바구니도 잡힘', '장바구니' in labels2, labels2)


LAZY_BAR_HTML = """<html><head><title>농심 신라면</title></head><body>
<div class="detail">농심 신라면 120g, 5개 · 4,830원</div>
<div class="bar" style="position: fixed; top: 736px; height: 64px; width: 400px"></div>
</body></html>"""


def test_cart_bar_scroll_lazy_mount():
    print('[N29] 담기: 스크롤(240px)로 지연 마운트 유도 → 구매바 출현 신호 0 → 1')
    ctx = make_ctx(LAZY_BAR_HTML, 'https://m.brand.naver.com/nongshim/products/9747895127')
    probe = cart_bar_probe_js()
    check('처음엔 구매바 없음 → 0', ctx.eval(probe) == 0, ctx.eval(probe))
    ctx.eval('window.__onScroll = function () { if (!window.__mounted) { window.__mounted = 1;'
             ' __mk("button", {"class": "btn_cart", "style": "top: 740px; height: 56px; width: 100px"}, "장바구니"); } };')
    moved = ctx.eval(cart_scroll_js(240))
    check('스크롤 실행 down', moved == 'down', moved)
    check('스크롤 1회·240px 기록', ctx.eval('__scrolls.length') == 1 and ctx.eval('__scrolls[0].y') == 240,
          ctx.eval('JSON.stringify(__scrolls)'))
    check('스크롤 뒤 구매바 출현 → 1', ctx.eval(probe) == 1, ctx.eval(probe))
    ctx2 = make_ctx('<html><body><div class="detail">일시 품절 상품입니다</div></body></html>',
                    'https://smartstore.naver.com/kwangjin-farm/products/13408044387')
    check('품절 문구는 바로 1(더 기다리지 않음)', ctx2.eval(probe) == 1, ctx2.eval(probe))


# ---------------------------------------------------------------------------
# 소스 연결 검사 (Kotlin / Code.gs / 앱 UI / 클라이언트)
# ---------------------------------------------------------------------------

def test_sources():
    print('[N16] 소스 연결: JobRunner 분기·Code.gs type·앱 UI 버튼·클라이언트 명령·버전')
    job = read(JOBRUNNER)
    check('JobRunner: isNaverJob', 'isNaverJob' in job)
    check('JobRunner: site/target naver 분기', 'params.optString("site")' in job and '.equals("naver", true)' in job)
    check('JobRunner: naver_* type 처리', all(t in job for t in
          ['naver_search', 'naver_product', 'naver_cart_add', 'naver_login_status']))
    check('JobRunner: NaverWebEngine 사용', 'NaverWebEngine(host)' in job or 'NaverWebEngine(' in job)
    check('JobRunner: 네이버 담기 미확인도 실패 처리', 'naver_cart_add' in job and 'confirmed' in job)

    gs = read(CODE_GS)
    check('Code.gs: ALLOWED_TYPES 에 naver_*', all(t in gs for t in
          ['naver_search', 'naver_product', 'naver_cart_add', 'naver_login_status']))
    check('Code.gs: site=naver 정규화', 'normalizeSite_' in gs and "params.site = site" in gs)
    check('Code.gs: 요약에 site', 'site: site' in gs or 'site: \'naver\'' in gs)
    check('Code.gs: health 에 sites', 'sites: { coupang: true, naver: true, koreanair: true }' in gs)

    act = read(MAINACT)
    check('MainActivity: 네이버 로그인 버튼', 'btnNaverLogin' in act and 'loadLogin()' in act)
    check('MainActivity: 네이버 상태 버튼', 'btnNaverStatus' in act and 'NaverAuth.status()' in act)
    check('MainActivity: 네이버 장바구니 버튼', 'btnNaverCart' in act and 'loadCart()' in act)
    check('MainActivity: 네이버 상태 표시', 'tvNaver' in act)

    layout = read(LAYOUT)
    check('레이아웃: btnNaverLogin/btnNaverCart/btnNaverStatus/tvNaver', all(x in layout for x in
          ['btnNaverLogin', 'btnNaverCart', 'btnNaverStatus', 'tvNaver']))

    strings = read(STRINGS)
    check('문구: 네이버 로그인/상태', '네이버 로그인' in strings and 'naver_status_logged_in' in strings)

    state = read(BRIDGESTATE)
    check('BridgeState: naver 상태', 'naverLogin' in state and 'naverSnapshot' in state)

    gradle = read(GRADLE)
    check('versionName 2.16', 'versionName = "2.16"' in gradle)
    check('versionCode 25', 'versionCode = 25' in gradle)

    naver = read(NAVER_KT)
    check('v2.6: about:blank 로 직전 화면 비우기', 'webView().loadUrl("about:blank")' in naver)
    check('v2.7: 하단 구매바 추가 대기 4초', 'BOTTOM_BAR_WAIT_MS = 4_000L' in naver and 'BOTTOM_BAR_POLL_MS' in naver)
    check('v2.7: 스크롤 유도 ensureCartBar', 'ensureCartBar' in naver and 'NAVER_CART_SCROLL_JS' in naver
          and 'window.scrollBy(0, __SCROLL_PX__)' in naver)
    check('v2.7: 구매바 출현 신호 NAVER_CART_BAR_PROBE_JS', 'NAVER_CART_BAR_PROBE_JS' in naver)
    check('v2.7: 하단 판정 innerHeight-180 + fixed', 'h - 180' in naver and 'H.inBottomFixed' in naver
          and 'H.inBottomBar' in naver)
    check('v2.7: 아이콘-only 장바구니 판정', 'H.iconCartScore' in naver and 'H.nearBuyLabel' in naver)
    check('v2.7: div/span 구매하기·옵션 선택 탐지',
          'button, a, [role="button"], div, span' in naver and '옵션\\s*선택' in naver)
    check('v2.7: 뷰어 옵션 제외(viewer/editor)', 'VIEWER_TEXT' in naver and 'se-viewer' in naver)
    check('v2.7: diag bottom_bar_buttons', 'bottom_bar_buttons' in naver and 'bottom_bar_scrolls' in naver)
    check('v2.7: 결제 화면 즉시 차단(paymentBlocked)', 'paymentBlocked' in naver and 'payment_page_blocked' in naver)
    check('v2.6: 목표 URL 최소 판정 NAVER_NAV_GATE_JS', 'NAVER_NAV_GATE_JS' in naver and '__KIND__' in naver)
    check('v2.6: SPA 대기 10초·안정화 2회', 'SPA_RENDER_WAIT_MS = 10_000L' in naver and 'SPA_STABLE_POLLS = 2' in naver)
    check('v2.6: 진단 NAVER_DIAG_JS·visible_buttons', 'NAVER_DIAG_JS' in naver and 'visible_buttons' in naver)
    check('v2.6: diag ready_wait_ms·spa_settled', 'ready_wait_ms' in naver and 'spa_settled' in naver)
    check('v2.6: 바텀시트 NAVER_BUY_SHEET_JS·findBuyButton', 'NAVER_BUY_SHEET_JS' in naver and 'findBuyButton' in naver)
    check('v2.6: 결제 화면 감지·중단', 'pay.naver.com' in naver and 'payment_page_blocked' in naver)
    check('v2.6: 헤더·blind 제외', 'H.inHeader' in naver and 'H.isBlind' in naver)
    check('엔진: 네이버 검색 URL', 'search.shopping.naver.com/search/all?query=' in naver)
    check('엔진: 로그인 URL(nid.naver.com)', 'nid.naver.com/nidlogin.login' in naver)
    check('엔진: 장바구니 URL', 'https://shopping.naver.com/cart' in naver)
    check('엔진: 바로구매 금지', '/바로|구매|결제|페이|pay|찜|공유|알림|문의/i' in naver)
    check('엔진: 결제 없음 주석', '결제는 절대 하지 않습니다' in naver)
    check('엔진: 네이버 쿠키 이름', 'NID_AUT' in naver and 'NID_SES' in naver)

    client = read(CLIENT)
    check('클라이언트: naver 명령', all(x in client for x in
          ['naver-search', 'naver-product', 'naver-cart-add', 'naver-status']))
    check('클라이언트: --site naver', '"--site"' in client and 'choices=["coupang", "naver"]' in client)
    check('클라이언트: --naver-type', '--naver-type' in client)


def main():
    for fn in [
        test_search_cards,
        test_search_rank_li_first,
        test_search_next_data_fallback,
        test_search_ready,
        test_page_state,
        test_product_preloaded_state,
        test_product_json_ld,
        test_product_sold_out_text,
        test_product_adult_check,
        test_product_options,
        test_cart_click_picks_add_not_buy,
        test_cart_click_no_button,
        test_cart_verify_api_hook,
        test_cart_verify_confirm_text,
        test_cart_verify_option_needed,
        test_cart_verify_badge_up,
        test_product_mobile_price_dom,
        test_product_preloaded_variants,
        test_product_ready_navigation_gate,
        test_search_query_gate,
        test_cart_bottomsheet,
        test_cart_header_excluded,
        test_diag_fields,
        test_product_options_viewer_filtered,
        test_cart_bottom_bar_div_span,
        test_cart_bottom_geometry,
        test_cart_icon_only_button,
        test_diag_bottom_bar_buttons,
        test_cart_bar_scroll_lazy_mount,
        test_sources,
    ]:
        try:
            fn()
        except SystemExit as e:
            FAILS.append(str(e.args[0]))
            print('  ERROR ' + str(e.args[0]))
        except Exception as e:  # noqa
            FAILS.append('%s: %s' % (fn.__name__, e))
            print('  ERROR %s: %s' % (fn.__name__, e))

    print('\n통과 %d / 실패 %d' % (len(PASSES), len(FAILS)))
    if FAILS:
        for f in FAILS:
            print(' - ' + f)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
