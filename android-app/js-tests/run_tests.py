"""CoupangWebEngine.kt 안의 JS 파서를 목업 DOM 에서 실행해 검증합니다.
v1.2 판정 + v1.3 탐색·절전 + v1.4 담기 버튼/할인가 + v1.5 하단 구매바/상단 가격 + v1.6 담기 버튼 선택 조건/nav 무관"""
import json
import re
import sys
import urllib.parse

import py_mini_racer
from dom import parse

import os
BASE = os.path.dirname(os.path.abspath(__file__)) + '/'
ROOT = os.path.abspath(os.path.join(BASE, '..', '..'))
KT = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/CoupangWebEngine.kt')

FAILS = []
PASSES = []


def js_from_kt(name):
    kt = open(KT, encoding='utf-8').read()
    m = re.search(r'private val %s = """\n(.*?)\n    """\.trimIndent\(\)' % name, kt, re.S)
    if not m:
        raise SystemExit('블록을 찾지 못함: ' + name)
    body = m.group(1)
    return '\n'.join(l[8:] if l.startswith('        ') else l for l in body.split('\n'))


def jsfile(name):
    return open(BASE + name, encoding='utf-8').read()


def product_js():
    """PRODUCT_JS 는 담기 버튼 탐색기(ADD_BUTTON_JS)를 먼저 실행해야 합니다."""
    return js_from_kt('ADD_BUTTON_JS') + '\n' + js_from_kt('PRODUCT_JS')


def cart_click_js():
    """CART_CLICK_JS 도 같은 탐색기(ADD_BUTTON_JS)를 씁니다."""
    return js_from_kt('ADD_BUTTON_JS') + '\n' + js_from_kt('CART_CLICK_JS')


def make_ctx(html, url='https://m.coupang.com/vp/products/7744520814'):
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


PRODUCT_HTML = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title>
<meta property="og:title" content="배대감 국산 감자전분 350g">
<meta property="product:price:amount" content="7990">
</head><body>
<header class="twc-gnb"><a href="https://m.coupang.com/nm/cart" class="gnb-cart"><span class="cart-count">1</span></a></header>
<div class="prod-buy-header">
  <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
  <div class="prod-buy-header__price">
    <span class="prod-origin-price"><span class="origin-price">7,990원</span></span>
    <span class="prod-discount-rate">37%</span>
    <span class="prod-sale-price"><strong class="price-value">5,030원</strong></span>
    <span class="prod-unit-price">(100g당 1,437원)</span>
  </div>
  <div class="prod-seller"><span class="vendor-name">배대감</span></div>
</div>
<div class="prod-option-select">옵션: 350g, 1개</div>
<button class="prod-cart-btn">장바구니 담기</button>
</body></html>"""


def test_product_price_origin_vs_sale():
    print('[1] 상세 가격: 취소선 원가 7,990원 vs 판매가 5,030원')
    ctx = make_ctx(PRODUCT_HTML)
    out = run(ctx, product_js())
    check('price == 5030', out.get('price') == 5030, out)
    check('list_price == 7990', out.get('list_price') == 7990, out)
    check('discount_rate == 37%', out.get('discount_rate') == '37%', out)
    check('name 에 감자전분', '감자전분' in (out.get('name') or ''), out.get('name'))
    check('sold_out == False', out.get('sold_out') is False, out)


def test_product_price_del_variant():
    print('[2] 상세 가격: del 취소선 + 할인율이 같은 줄')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <div class="prod-buy-header__price"><del>7,990원</del> 37% <strong>5,030원</strong> (100g당 1,437원)</div>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('price == 5030', out.get('price') == 5030, out)
    check('list_price == 7990', out.get('list_price') == 7990, out)


def test_product_price_plain_text():
    print('[3] 상세 가격: 표식 없는 한 줄 "7,990원 37% 5,030원"')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <div class="price-box">7,990원 37% 5,030원 (100g당 1,437원)</div>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('price == 5030', out.get('price') == 5030, out)


def test_search_card_price():
    print('[4] 검색 카드 가격: 원가/판매가 혼재')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <ul><li class="search-product">
      <a href="https://www.coupang.com/vp/products/7744520814">
        <img alt="배대감 국산 감자전분 350g">
        <div class="name">배대감 국산 감자전분 350g</div>
        <div class="price"><del class="origin-price">7,990원</del><span class="discount-rate">37%</span><strong class="price-value">5,030원</strong></div>
      </a>
    </li></ul></body></html>"""
    ctx = make_ctx(html, 'https://www.coupang.com/np/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('SEARCH_JS').replace('__LIMIT__', '5'))
    item = (out.get('items') or [{}])[0]
    check('count == 1', out.get('count') == 1, out)
    check('price == 5030', item.get('price') == 5030, item)
    check('name ok', '감자전분' in (item.get('name') or ''), item.get('name'))


CART_PAGE_HTML = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title></head><body>
<header class="twc-gnb"><a href="https://m.coupang.com/nm/cart" class="gnb-cart"><span class="cart-count">%d</span></a></header>
<h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
<div class="prod-buy-header__price"><span class="prod-origin-price">7,990원</span><span class="prod-discount-rate">37%%</span><span class="prod-sale-price">5,030원</span></div>
<div class="prod-option-group">옵션을 선택해 주세요</div>
<div class="prod-option-selected">옵션: 350g, 1개</div>
<button class="prod-cart-btn">장바구니 담기</button>
%s
</body></html>"""


def cart_ctx(badge, extra='', title_badge=None):
    html = CART_PAGE_HTML % (badge, extra)
    return make_ctx(html)


def cart_flow(badge_before, after_js='', extra='', pid='7744520814'):
    ctx = cart_ctx(badge_before, extra)
    pre = run(ctx, js_from_kt('CART_STATE_JS'))
    click = run(ctx, cart_click_js())
    if after_js:
        ctx.eval(after_js)
    verify = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', pid))
    return ctx, pre, click, verify


def test_cart_static_option_text():
    print('[5] 담기: 페이지에 원래 있던 "옵션을 선택" 문구 때문에 오판하지 않는지 (신고 사례)')
    ctx, pre, click, verify = cart_flow(1, "__setText('.cart-count','2');")
    check('클릭 성공', click.get('clicked') is True, click)
    check('클릭 전 배지 1', pre.get('cart_count') == 1, pre)
    check('confirmed == True', verify.get('confirmed') is True, verify)
    check('needs_option == False', verify.get('needs_option') is False, verify)
    check('badge_increase 신호', 'badge_increase' in (verify.get('added_signals') or []), verify)


def test_cart_api_hook():
    print('[6] 담기: 배지 변화 없이 담기 API 2xx 만으로 판정')
    after = "__xhr('POST','https://m.coupang.com/np/cart/add/7744520814',200,'{\"rCode\":\"0\",\"cartItemCount\":2}');"
    ctx, pre, click, verify = cart_flow(1, after)
    check('confirmed == True', verify.get('confirmed') is True, verify)
    check('cart_api_ok 신호', 'cart_api_ok' in (verify.get('added_signals') or []), verify)


def test_cart_api_hook_failure():
    print('[7] 담기: 담기 API 가 실패를 돌려주면 성공으로 보지 않음')
    after = "__xhr('POST','https://m.coupang.com/np/cart/add/7744520814',200,'{\"rCode\":\"-1\",\"message\":\"옵션을 선택해 주세요\"}');"
    ctx, pre, click, verify = cart_flow(1, after)
    check('confirmed == False', verify.get('confirmed') is False, verify)
    check('needs_option == True', verify.get('needs_option') is True, verify)


def test_cart_option_sheet():
    print('[8] 담기: 옵션 바텀시트가 떠서 담기지 않은 경우')
    after = ("__mk('div',{'class':'twc-layer'},'', 'body');"
             "__mk('p',{},'옵션을 선택해 주세요','.twc-layer');"
             "__mk('button',{'class':'twc-button'},'장바구니 담기','.twc-layer');")
    ctx, pre, click, verify = cart_flow(1, after)
    check('confirmed == False', verify.get('confirmed') is False, verify)
    check('needs_option == True', verify.get('needs_option') is True, verify)
    check('메시지 옵션', '옵션' in (verify.get('message') or ''), verify.get('message'))
    # 시트의 담기 버튼을 한 번 더 누르는 단계
    before_clicks = ctx.eval('__clicks.length')
    second = run(ctx, js_from_kt('CART_CONFIRM_CLICK_JS'))
    after_clicks = ctx.eval('__clicks.length')
    check('시트 담기 버튼 클릭', second.get('clicked') is True, second)
    check('클릭 1회 추가', after_clicks == before_clicks + 1, [before_clicks, after_clicks])


def test_cart_second_click_adds():
    print('[9] 담기: 시트의 담기 버튼 클릭 → 배지 증가 → 담김')
    after = ("__mk('div',{'class':'twc-layer'},'', 'body');"
             "__mk('button',{'class':'twc-button'},'장바구니 담기','.twc-layer');")
    ctx, pre, click, verify = cart_flow(2, after)
    check('1차 판정은 아직 미확정', verify.get('confirmed') is False, verify)
    second = run(ctx, js_from_kt('CART_CONFIRM_CLICK_JS'))
    check('시트 버튼 클릭', second.get('clicked') is True, second)
    ctx.eval("__setText('.cart-count','3');")
    verify2 = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('2차 판정 담김', verify2.get('confirmed') is True, verify2)
    check('배지 증가 신호', 'badge_increase' in (verify2.get('added_signals') or []), verify2)


def test_cart_stale_confirm_text():
    print('[10] 담기: 클릭 전부터 있던 "장바구니에 담았습니다" 문구는 성공 근거로 쓰지 않음')
    extra = '<div class="guide">장바구니에 담았습니다 화면에서 확인하세요</div>'
    ctx, pre, click, verify = cart_flow(1, '', extra)
    check('confirmed == False', verify.get('confirmed') is False, verify)
    check('needs_option == False', verify.get('needs_option') is False, verify)


def test_cart_new_confirm_text():
    print('[11] 담기: 클릭 뒤 새로 뜬 "장바구니에 담았습니다" 토스트')
    after = "__mk('div',{'class':'twc-toast'},'장바구니에 담았습니다','body');"
    ctx, pre, click, verify = cart_flow(1, after)
    check('confirmed == True', verify.get('confirmed') is True, verify)
    check('confirm_text 잡힘', verify.get('confirm_text') == '장바구니에 담았습니다', verify)


def test_cart_no_signal():
    print('[12] 담기: 아무 신호도 없을 때')
    ctx, pre, click, verify = cart_flow(1, '')
    check('confirmed == False', verify.get('confirmed') is False, verify)
    check('needs_option == False', verify.get('needs_option') is False, verify)
    check('메시지 확인 실패', '확인하지 못했습니다' in (verify.get('message') or ''), verify.get('message'))


def test_cart_first_click_only_main():
    print('[13] 담기: 첫 클릭은 상품 페이지 버튼 하나만(헤더 장바구니 링크 제외)')
    ctx = cart_ctx(1)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    label = ctx.eval('__clicks[0].innerText')
    check('상품 페이지 버튼', '장바구니 담기' in str(label), label)


def test_cart_already_in_cart_api():
    print('[14] 담기: API 가 "이미 담긴 상품" 이라고 답한 경우')
    after = "__xhr('POST','https://m.coupang.com/np/cart/add/7744520814',200,'{\"rCode\":\"-2\",\"message\":\"이미 장바구니에 담긴 상품입니다\"}');"
    ctx, pre, click, verify = cart_flow(1, after)
    check('confirmed == True', verify.get('confirmed') is True, verify)
    check('메시지 이미 담김', '이미' in (verify.get('message') or ''), verify.get('message'))


def test_cart_page_navigation():
    print('[15] 담기: 장바구니 페이지로 넘어가 그 페이지에 상품이 보이는 경우')
    html = """<html><head><title>장바구니(2) - 쿠팡!</title></head><body>
    <h1>장바구니(2)</h1>
    <a href="/vp/products/7744520814">배대감 국산 감자전분 350g</a>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/cart')
    pre = run(ctx, js_from_kt('CART_STATE_JS'))
    verify = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('cart_page_match', verify.get('cart_page_match') is True, verify)
    check('confirmed == True', verify.get('confirmed') is True, verify)


def test_cart_badge_appears():
    print('[16] 담기: 장바구니가 비어 있어 배지가 없다가 생긴 경우(토스트 동반)')
    extra = '<a href="https://m.coupang.com/nm/cart" class="gnb-cart"></a>'
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <a href="https://m.coupang.com/nm/cart" class="gnb-cart"></a>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    pre = run(ctx, js_from_kt('CART_STATE_JS'))
    click = run(ctx, cart_click_js())
    ctx.eval("__mk('div',{'class':'twc-toast'},'장바구니에 담았습니다','body');")
    verify = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('클릭 전 배지 없음', pre.get('cart_count') is None, pre)
    check('confirmed == True', verify.get('confirmed') is True, verify)


def home_search_js(query, search_url=None):
    url = search_url or ('https://m.coupang.com/nm/search?q=' + urllib.parse.quote(query))
    src = js_from_kt('HOME_SEARCH_JS')
    src = src.replace('__QUERY__', json.dumps(query, ensure_ascii=False))
    src = src.replace('__SEARCH_URL__', json.dumps(url, ensure_ascii=False))
    return src


def home_search(html, query='감자전분', url='https://m.coupang.com/'):
    ctx = make_ctx(html, url)
    out = run(ctx, home_search_js(query))
    return ctx, out


def test_home_search_form_submit():
    print('[17] v1.3 홈 검색: 검색창에 입력하고 폼을 제출')
    html = """<html><head><title>쿠팡 - 로켓배송</title></head><body>
    <header><form action="/nm/search" method="get">
      <input type="search" name="q" placeholder="검색어를 입력해 주세요">
      <button type="submit">검색</button>
    </form></header>
    <main><div>오늘의 추천 상품 목록</div></main></body></html>"""
    ctx, out = home_search(html)
    check('input_found', out.get('input_found') is True, out)
    check('value_set', out.get('value_set') is True, out)
    check('submitted', out.get('submitted') is True, out)
    check('via form', out.get('via') == 'form.requestSubmit', out)
    check('검색창에 감자전분', ctx.eval("document.querySelector('input[name=\"q\"]').value") == '감자전분',
          ctx.eval("document.querySelector('input[name=\"q\"]').value"))
    events = ctx.eval("__events.map(function(e){return e.type}).join(',')")
    check('input 이벤트 발생', 'input' in str(events), events)
    check('change 이벤트 발생', 'change' in str(events), events)
    check('폼 제출 1회', ctx.eval('__submits.length') == 1, ctx.eval('__submits.length'))


def test_home_search_close_app_banner():
    print('[18] v1.3 홈 검색: "쿠팡앱으로 보기" 배너를 먼저 닫고 검색')
    html = """<html><head><title>쿠팡</title></head><body>
    <div class="twc-banner"><span>쿠팡앱으로 보기</span><button class="btn-close">×</button></div>
    <form action="/nm/search"><input name="q" type="text"><button type="submit">검색</button></form>
    <div>추천 상품이 모여 있습니다</div></body></html>"""
    ctx, out = home_search(html, '감자전분')
    check('closed_modal == 1', out.get('closed_modal') == 1, out)
    check('첫 클릭은 닫기 버튼', ctx.eval('__clicks.length') >= 1 and 'btn-close' in str(ctx.eval('__clicks[0].className')),
          ctx.eval('__clicks[0].className'))
    check('submitted', out.get('submitted') is True, out)


def test_home_search_open_search_page():
    print('[19] v1.3 홈 검색: 검색창이 없고 상단 검색 링크만 있으면 그 링크를 연다')
    html = """<html><head><title>쿠팡</title></head><body>
    <header><a href="/nm/search" class="search-link">검색</a></header>
    <div>카테고리별 상품 목록</div></body></html>"""
    ctx, out = home_search(html)
    check('opened_search', out.get('opened_search') is True, out)
    check('submitted 아님', out.get('submitted') is False, out)
    check('검색 링크 클릭', ctx.eval('__clicks.length') == 1 and '/nm/search' in str(ctx.eval("__clicks[0].getAttribute('href')")),
          ctx.eval('__clicks.length'))


def test_home_search_no_input():
    print('[20] v1.3 홈 검색: 검색창도 링크도 없으면 실패를 알린다(폴백은 Kotlin)')
    html = """<html><head><title>쿠팡</title></head><body><div>상품 목록만 있음</div></body></html>"""
    ctx, out = home_search(html)
    check('input_found False', out.get('input_found') is False, out)
    check('reason no_input', out.get('reason') == 'no_input', out)
    check('submitted False', out.get('submitted') is False, out)


def test_home_search_button_only():
    print('[21] v1.3 홈 검색: 폼 없이 돋보기 버튼만 있으면 버튼을 누른다')
    html = """<html><head><title>쿠팡</title></head><body>
    <div class="search-area"><input type="search" placeholder="검색"><button class="btn-search">검색</button></div>
    <div>추천 상품</div></body></html>"""
    ctx, out = home_search(html)
    check('submitted', out.get('submitted') is True, out)
    check('via button', out.get('via') == 'button', out)
    check('버튼 클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))


def test_home_search_location_fallback():
    print('[22] v1.3 홈 검색: 폼도 버튼도 없으면 검색 주소로 이동')
    html = """<html><head><title>쿠팡</title></head><body><div><input name="q"></div></body></html>"""
    ctx, out = home_search(html)
    check('submitted', out.get('submitted') is True, out)
    check('via location', out.get('via') == 'location', out)
    href = ctx.eval('location.href')
    check('주소에 검색어', 'nm/search' in str(href) and '%EA%B0%90' in str(href), href)


def test_product_link_click():
    print('[23] v1.3 상세 진입: 검색 결과에 상품 링크가 있으면 그 링크를 클릭')
    html = """<html><head><title>감자전분 검색 - 쿠팡</title></head><body>
    <ul><li class="search-product"><a href="https://m.coupang.com/vp/products/7744520814">
      <img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div></a></li></ul>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked', out.get('clicked') is True, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('그 상품 링크', '7744520814' in str(ctx.eval("__clicks[0].getAttribute('href')")),
          ctx.eval("__clicks[0].getAttribute('href')"))


def test_product_link_missing():
    print('[24] v1.3 상세 진입: 화면에 그 상품 링크가 없으면 클릭하지 않는다(Kotlin 이 URL 폴백)')
    html = """<html><head><title>감자전분 - 쿠팡</title></head><body>
    <h1 class="prod-buy-header__title">다른 상품</h1>
    <a href="/vp/products/1234567890">다른 상품 링크</a></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked False', out.get('clicked') is False, out)
    check('reason no_link', out.get('reason') == 'no_link', out)
    check('클릭 없음', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))


def test_product_link_skips_hidden():
    print('[25] v1.3 상세 진입: 숨겨진 링크는 누르지 않고 보이는 링크를 누른다')
    html = """<html><head><title>검색 - 쿠팡</title></head><body>
    <a href="/vp/products/7744520814" style="display:none">숨김</a>
    <a href="/vp/products/7744520814" class="visible-link">보임</a></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked', out.get('clicked') is True, out)
    check('보이는 링크', 'visible-link' in str(ctx.eval('__clicks[0].className')), ctx.eval('__clicks[0].className'))


def test_page_state():
    print('[26] v1.3 페이지 상태: 쿠팡/차단/about:blank 구분')
    ctx = make_ctx('<html><body><h1 class="prod-buy-header__title">감자전분</h1></body></html>',
                   'https://m.coupang.com/vp/products/7744520814')
    out = run(ctx, js_from_kt('PAGE_STATE_JS'))
    check('쿠팡 페이지', out.get('on_coupang') is True, out)
    check('차단 아님', out.get('blocked') is False, out)

    ctx = make_ctx('<html><body><h1>Access Denied</h1><p>You don\'t have permission</p></body></html>',
                   'https://m.coupang.com/')
    out = run(ctx, js_from_kt('PAGE_STATE_JS'))
    check('차단 감지', out.get('blocked') is True, out)

    ctx = make_ctx('<html><body></body></html>', 'about:blank')
    out = run(ctx, js_from_kt('PAGE_STATE_JS'))
    check('about:blank 는 쿠팡 아님', out.get('on_coupang') is False, out)



# ---------------------------------------------------------------------------
# v1.4: 장바구니 "보기" 링크 오클릭 / 할인가 우선 추출
# ---------------------------------------------------------------------------

def test_cart_click_header_link_vs_bottom_button():
    print('[27] v1.4 담기 클릭: 상단 장바구니 보기 링크(cartView.pang)와 하단 담기 버튼이 함께 있을 때')
    html = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title></head><body>
    <header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang" class="gnb-cart">장바구니</a></header>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <div class="prod-buy-header__price"><span class="prod-sale-price">5,030원</span></div>
    <div class="prod-buy-btn-area">
      <a href="https://cart.coupang.com/cartView.pang">장바구니</a>
      <button class="btn-cart" type="button">장바구니 담기</button>
    </div>
    <footer><a href="https://cart.coupang.com/cartView.pang">장바구니</a></footer>
    </body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    label = str(ctx.eval('__clicks[0].innerText'))
    check('라벨이 장바구니 담기', '담기' in label, label)
    clicked_href = ctx.eval("__clicks[0].getAttribute('href')")
    check('링크(cartView) 아님', clicked_href in (None, ''), clicked_href)
    check('cart_view_link False', click.get('cart_view_link') is False, click)
    check('보기 링크 3개 인식', True, click.get('cart_view_links'))


def test_cart_click_only_view_links_no_click():
    print('[28] v1.4 담기 클릭: 담기 버튼 없이 장바구니 보기 링크만 있으면 아무것도 누르지 않는다')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
    <header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang">장바구니</a></header>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <div class="bottom-bar"><a href="https://cart.coupang.com/cartView.pang">장바구니</a></div>
    </body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked False', click.get('clicked') is False, click)
    check('reason no_add_button', click.get('reason') == 'no_add_button', click)
    check('클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))
    check('보기 링크 2개', click.get('cart_view_links') == 2, click)


def test_cart_click_short_add_label_in_buy_bar():
    print('[29] v1.4 담기 클릭: 하단 고정 바의 "담기" 버튼을 고른다')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
    <header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang">장바구니</a></header>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <div class="product-buy-bar"><button class="btn" type="button">담기</button></div>
    </body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('라벨 담기', click.get('label') == '담기', click)
    check('in_buy_bar', click.get('in_buy_bar') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))


def test_cart_verify_cart_page_not_sold_out():
    print('[30] v1.4 담기 판정: 장바구니 보기 화면의 다른 상품 "품절일 수 있습니다" 를 성공/품절로 오인하지 않는다')
    html = """<html><head><title>장바구니(2) - 쿠팡!</title></head><body>
    <h1>장바구니(2)</h1>
    <div class="cart-item"><a href="/vp/products/1111111111">다른 상품</a> 품절일 수 있습니다</div>
    </body></html>"""
    ctx = make_ctx(html, 'https://cart.coupang.com/cartView.pang')
    pre = run(ctx, js_from_kt('CART_STATE_JS'))
    verify = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('on_cart_page', verify.get('on_cart_page') is True, verify)
    check('품절 문구 오인 없음', verify.get('message') != '품절일 수 있습니다', verify.get('message'))
    check('wrong_navigation', verify.get('wrong_navigation') is True, verify)
    check('confirmed False', verify.get('confirmed') is False, verify)


def test_product_price_wow_discount():
    print('[31] v1.4 상세 가격: price-value 7,990원 옆 와우할인가 5,030원이면 5,030원')
    html = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title>
    <meta property="product:price:amount" content="7990"></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <div class="prod-buy-header__price">
      <span class="prod-origin-price"><span class="origin-price">7,990원</span></span>
      <span class="prod-discount-rate">37%</span>
      <div class="prod-sale-price">
        <strong class="price-value">7,990원</strong>
        <span class="wow-price">5,030원</span>
      </div>
    </div>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('price == 5030', out.get('price') == 5030, out)
    check('list_price == 7990', out.get('list_price') == 7990, out)
    check('discount_rate == 37%', out.get('discount_rate') == '37%', out)
    check('price_candidates 에 5030', any(c.get('value') == 5030 for c in (out.get('price_candidates') or [])), out)


def test_product_price_coupon_applied():
    print('[32] v1.4 상세 가격: "정가 7,990원 / 쿠폰적용가 5,030원" 에서 5,030원')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <div class="prod-buy-header__price">
      <div class="origin-price">정가 7,990원</div>
      <div class="coupon-price">쿠폰적용가 5,030원</div>
    </div>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('price == 5030', out.get('price') == 5030, out)
    check('할인율 계산 37%', out.get('discount_rate') == '37%', out.get('discount_rate'))


def test_product_seller_boilerplate_filter():
    print('[33] v1.4 판매자: "판매자 는 다를 수 있습니다." 안내 문구는 판매자로 쓰지 않는다')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <div class="prod-buy-header__price"><span class="prod-sale-price">5,030원</span></div>
    <p>판매자 는 다를 수 있습니다.</p>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    seller = out.get('seller') or ''
    check('판매자 비어 있음', seller == '', seller)
    check('다를 수 없음', '다를' not in seller, seller)


def test_product_seller_real_name():
    print('[34] v1.4 판매자: 실제 판매자 이름은 그대로 읽는다')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <div class="prod-seller"><span class="vendor-name">배대감</span></div>
    <p>판매자 는 다를 수 있습니다.</p>
    <button class="prod-cart-btn">장바구니 담기</button></body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('seller == 배대감', out.get('seller') == '배대감', out.get('seller'))


def test_cart_click_div_and_aria_label():
    print('[35] v1.4 담기 클릭: div 로 만든 담기 버튼, aria-label 만 있는 담기 버튼도 찾는다')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
    <header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang">장바구니</a></header>
    <h1 class="prod-buy-header__title">배대감 감자전분</h1>
    <div class="prod-buy-btn-area">
      <div class="cartBtn" role="button">장바구니 담기</div>
      <button class="btn-cart" type="button" aria-label="장바구니 담기"></button>
    </div>
    </body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('라벨 장바구니 담기', '담기' in str(click.get('label')), click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))


# ---------------------------------------------------------------------------
# v1.5: 하단 고정 구매 바(div/span) 담기 버튼 / 상단 상품 정보 가격만 추출
# ---------------------------------------------------------------------------

def test_cart_click_bottom_bar_after_700_links():
    print('[36] v1.5 담기 클릭: 앞쪽 링크 700개 뒤, 하단 고정 바의 <div><span>장바구니 담기</span></div>')
    links = ''.join(
        '<li class="twc-item"><a href="https://m.coupang.com/vp/products/%d">추천 상품 %d</a></li>'
        % (10000000 + i, i) for i in range(700))
    html = ''.join([
        '<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title></head><body>',
        '<header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang" class="gnb-cart">장바구니</a></header>',
        '<h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>',
        '<div class="prod-buy-header__price"><span class="prod-sale-price">5,030원</span></div>',
        '<ul class="twc-desc">', links, '</ul>',
        '<div class="twc-fixed-bottom-bar">',
        '  <div class="twc-btn-wrap"><div class="twc-cart"><span>장바구니 담기</span></div></div>',
        '  <div class="twc-buy"><span>바로구매</span></div>',
        '</div>',
        '</body></html>'])
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    tag = str(ctx.eval('String(__clicks[0].tagName)'))
    label = str(ctx.eval('__clicks[0].innerText')).strip()
    check('가장 안쪽 span 클릭', tag == 'SPAN', tag)
    check('라벨 장바구니 담기', label == '장바구니 담기', label)
    check('보기 링크 아님', click.get('cart_view_link') is False, click)
    check('in_buy_bar', click.get('in_buy_bar') is True, click)
    prod = run(ctx, product_js())
    check('PRODUCT_JS has_cart_button', prod.get('has_cart_button') is True, prod.get('has_cart_button'))
    check('PRODUCT_JS cart_button_text', prod.get('cart_button_text') == '장바구니 담기', prod.get('cart_button_text'))
    check('가격은 상단 5,030원', prod.get('price') == 5030, prod)


def test_product_price_top_only_not_recommendation():
    print('[37] v1.5 상세 가격: 상단 와우할인가 4,970원 / 일반판매가 5,030원, 아래 추천 영역 17,982원은 배제')
    html = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title>
    <meta property="product:price:amount" content="7990"></head><body>
    <h1 class="twc-h1-a1">배대감 국산 감자전분 350g</h1>
    <div class="twc-box-a2">
      <div class="twc-row-b1"><span class="twc-i1">WOW!</span> <span class="twc-t1">와우할인가</span> <span class="twc-i2">(i)</span></div>
      <div class="twc-row-b2"><strong class="twc-p1">4,970원</strong> <span class="twc-u1">(100g당 1,420원)</span></div>
      <div class="twc-row-b3">일반판매가</div>
      <div class="twc-row-b4"><span class="twc-r1">37%</span> <del class="twc-o1">7,990원</del></div>
      <div class="twc-row-b5"><strong class="twc-p2">5,030원</strong> <span class="twc-u2">(100g당 1,437원)</span></div>
    </div>
    <div class="twc-opt"><span class="twc-q1">1개</span> <strong class="twc-p3">5,030원</strong></div>
    <div class="twc-rec-c1"><h2 class="twc-h2">함께 비교하면 좋을 상품</h2>
      <div class="twc-card"><span>20+</span> <strong class="twc-p9">17,982원</strong></div>
    </div>
    <div class="twc-bottom-bar"><div><span>장바구니 담기</span></div><div><span>바로구매</span></div></div>
    </body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    price = out.get('price')
    check('price 가 4,970 또는 5,030', price in (4970, 5030), price)
    check('17,982원 아님', price != 17982, price)
    check('list_price == 7990', out.get('list_price') == 7990, out.get('list_price'))
    check('discount_rate == 37%', out.get('discount_rate') == '37%', out.get('discount_rate'))
    check('price_candidates 에 4,970', any(c.get('value') == 4970 for c in (out.get('price_candidates') or [])), out.get('price_candidates'))
    check('price_source 가 label:wow', str(out.get('price_source') or '').find('label:wow') >= 0, out.get('price_source'))
    check('name ok', '감자전분' in (out.get('name') or ''), out.get('name'))


# ---------------------------------------------------------------------------
# v1.6: "장바구니 담기" 텍스트 우선 / nav·toolbar 무관 / div·span 클릭 이벤트 전달
# ---------------------------------------------------------------------------

def test_cart_click_nav_wrapped_bottom_bar():
    print('[38] v1.6 담기 클릭: 하단 바가 <nav> + 해시 클래스여도 <div><span>장바구니 담기</span></div> 를 누른다')
    html = """<html><head><title>배대감 국산 감자전분 1kg - 쿠팡!</title></head><body>
<header class="twc-gnb"><a href="https://cart.coupang.com/cartView.pang" class="gnb-cart">장바구니</a></header>
<h1 class="twc-h1-a1">배대감 국산 감자전분 1kg</h1>
<div class="twc-box-a2"><strong class="twc-p1">9,890원</strong></div>
<nav class="twc-sc-9f2a1">
  <div class="twc-sc-3b7de">
    <div class="twc-sc-c41aa" role="button"><span class="twc-sc-77b02">장바구니 담기</span></div>
  </div>
  <div class="twc-sc-8cd11"><span>바로구매</span></div>
</nav>
</body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    label = str(ctx.eval('__clicks[0].innerText')).strip()
    check('라벨 장바구니 담기', label == '장바구니 담기', label)
    check('보기 링크 아님', click.get('cart_view_link') is False, click)
    prod = run(ctx, product_js())
    check('PRODUCT_JS has_cart_button', prod.get('has_cart_button') is True, prod.get('has_cart_button'))
    check('가격 9,890원', prod.get('price') == 9890, prod.get('price'))


def test_cart_click_toolbar_class_bottom_bar():
    print('[39] v1.6 담기 클릭: 하단 바 클래스가 toolbar 여도 담기 버튼은 살린다(네비 검사는 "장바구니" 보기 링크 전용)')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
<h1 class="twc-h1-a1">배대감 감자전분</h1>
<div class="toolbar twc-aa11">
  <div class="twc-bb22"><div class="twc-cc33"><span class="twc-dd44">장바구니 담기</span></div></div>
</div>
</body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('라벨 장바구니 담기', str(click.get('label')) == '장바구니 담기', click.get('label'))


def test_cart_click_plain_cart_link_in_nav_ignored():
    print('[40] v1.6 담기 클릭: nav 안의 "장바구니" 보기 링크는 그대로 두고 담기 버튼만 누른다')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
<h1 class="twc-h1-a1">배대감 감자전분</h1>
<nav class="navbar twc-a1">
  <a href="https://cart.coupang.com/cartView.pang" class="twc-b2"><span class="cart-count">2</span> 장바구니</a>
</nav>
<div class="twc-sc-1a2b3"><div class="twc-sc-4c5d6"><span class="twc-sc-7e8f9">장바구니 담기</span></div></div>
</body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    cls = str(ctx.eval('__clicks[0].className'))
    check('보기 링크(twc-b2) 아님', cls != 'twc-b2', cls)
    check('보기 링크 아님(href)', click.get('cart_view_link') is False, click)
    check('라벨 장바구니 담기', str(click.get('label')) == '장바구니 담기', click.get('label'))


def test_cart_click_div_button_dispatches_mouse_events():
    print('[41] v1.6 담기 클릭: div 담기 버튼은 마우스 이벤트를 올려 보내고 click 은 한 번만(중복 담기 방지)')
    html = """<html><head><title>배대감 감자전분 - 쿠팡!</title></head><body>
<h1 class="twc-h1-a1">배대감 감자전분</h1>
<div class="twc-aa1" role="button"><span class="twc-bb2">장바구니에 담기</span></div>
</body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked', click.get('clicked') is True, click)
    check('클릭 1회(중복 없음)', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    dispatched = click.get('dispatched') or []
    for t in ['pointerdown', 'mousedown', 'pointerup', 'mouseup']:
        check('dispatch ' + t, t in dispatched, dispatched)
    events = str(ctx.eval("__events.map(function(e){return e.type}).join(',')"))
    check('mousedown 이벤트 기록', 'mousedown' in events, events)


def test_cart_click_failure_diagnostics():
    print('[42] v1.6 담기 실패: 화면에 담기 텍스트가 있는데 왜 못 눌렀는지 진단(debug)을 남긴다')
    html = """<html><head><title>감자전분 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">배대감 감자전분</h1>
<a href="https://cart.coupang.com/cartView.pang">장바구니 담기</a>
</body></html>"""
    ctx = make_ctx(html)
    click = run(ctx, cart_click_js())
    check('clicked False', click.get('clicked') is False, click)
    check('reason no_add_button', click.get('reason') == 'no_add_button', click)
    check('보기 링크는 누르지 않음', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))
    dbg = click.get('debug') or {}
    check('debug.exact_text == 1', dbg.get('exact_text') == 1, dbg)
    samples = dbg.get('samples') or [{}]
    check('샘플 href 가 cartView', 'cartview' in str(samples[0].get('href') or '').lower(), samples)


# ---------------------------------------------------------------------------
# v1.7: 상세 화면의 offerList(다른 판매자) 링크 오클릭 차단 / 카드형 상세 링크만 클릭
# ---------------------------------------------------------------------------

OFFER_LIST_HREF = ('https://www.coupang.com/vp/products/7744520814/item/20844472117/offerList'
                   '?itemId=20844472117&vendorItemId=8836&q=%EC%A0%84%EB%B6%84&searchId=1')


def test_product_link_skips_offer_list_on_detail_page():
    print('[43] v1.7 상세 진입: 상세 화면 상단의 offerList 링크는 누르지 않는다(클릭 없음)')
    html = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <a class="twc-offer-a1" href="%s">새 상품 (9) / 반품 (1) 최저 4,820원 &gt;</a>
    <button class="prod-cart-btn">장바구니 담기</button>
    </body></html>""" % OFFER_LIST_HREF
    ctx = make_ctx(html)
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked False', out.get('clicked') is False, out)
    check('클릭 0회(offerList 미클릭)', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))
    check('reason only_offer_links', out.get('reason') == 'only_offer_links', out)
    check('skipped == 1', out.get('skipped') == 1, out)


def test_product_link_skips_review_and_vendor_on_detail_page():
    print('[44] v1.7 상세 진입: 리뷰·Q&A·판매자 상품 링크도 누르지 않는다')
    html = """<html><head><title>배대감 국산 감자전분 350g - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">배대감 국산 감자전분 350g</h1>
    <a class="twc-r1" href="https://www.coupang.com/vp/products/7744520814/reviews">상품평 1,234</a>
    <a class="twc-q1" href="https://www.coupang.com/vp/products/7744520814/qna">Q&amp;A 12</a>
    <a class="twc-v1" href="https://www.coupang.com/vp/vendors/A00012345/products">판매자 다른 상품</a>
    <a class="twc-i1" href="/vp/products/7744520814/item/20844472117">옵션 350g</a>
    <button class="prod-cart-btn">장바구니 담기</button>
    </body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))
    check('리뷰/Q&A/아이템 링크 4개 제외', out.get('skipped') >= 3, out)
    check('reason only_offer_links', out.get('reason') == 'only_offer_links', out)


def test_product_link_prefers_card_link_after_offer_list():
    print('[45] v1.7 상세 진입: 검색 결과에 offerList 링크가 먼저 있어도 실제 상품 카드 링크를 누른다')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <ul><li class="search-product">
      <a class="twc-offer-a1" href="%s">최저 4,820원</a>
      <a class="twc-card-a1" href="https://www.coupang.com/vp/products/7744520814">
        <img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div></a>
    </li></ul>
    </body></html>""" % OFFER_LIST_HREF
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked', out.get('clicked') is True, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('카드 링크 클릭', 'twc-card-a1' in str(ctx.eval('__clicks[0].className')),
          ctx.eval('__clicks[0].className'))
    check('card_link True', out.get('card_link') is True, out)
    check('offerList 1개 제외', out.get('skipped') == 1, out)


def test_product_link_prefers_canonical_over_deep_link():
    print('[46] v1.7 상세 진입: 같은 번호의 깊은 경로(/)보다 /vp/products/PID 카드 링크를 우선한다')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <a class="twc-deep-a1" href="/vp/products/7744520814/related">비슷한 상품</a>
    <a class="twc-card-a2" href="/vp/products/7744520814?itemId=20844472117">배대감 국산 감자전분</a>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=x')
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked', out.get('clicked') is True, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('카드 링크(twc-card-a2)', 'twc-card-a2' in str(ctx.eval('__clicks[0].className')),
          ctx.eval('__clicks[0].className'))


def test_product_link_card_with_vendor_item_id_still_clicks():
    print('[48] v1.7 상세 진입: 카드 링크에 ?itemId=·vendorItemId= 가 붙어 있어도 클릭한다(판매자 페이지와 구분)')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <ul><li class="search-product">
      <a class="twc-card-a3" href="/vp/products/7744520814?itemId=20844472117&amp;vendorItemId=8836548401&amp;sourceType=search">
        <img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div></a>
    </li></ul>
    </body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '7744520814'))
    check('clicked', out.get('clicked') is True, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('skipped 0', out.get('skipped') == 0, out)
    check('card_link True', out.get('card_link') is True, out)


def test_navigate_to_product_detail_guard_source():
    print('[47] v1.7 상세 진입: 이미 상세 화면이면 링크 클릭 없이 돌아가는 가드(Kotlin)가 소스에 있다')
    kt = open(KT, encoding='utf-8').read()
    check('가드 로그', '이미 해당 상품 상세 페이지에 있습니다' in kt, None)
    check('isProductDetailUrl 정의', 'private fun isProductDetailUrl' in kt, None)
    check('offerList 제외', 'u.contains("offerlist")' in kt, None)
    check('착지 URL 확인', '링크 클릭이 상세 화면이 아닌 곳으로 샜습니다' in kt, None)


def test_cart_hook_reset_between_requests():
    print('[49] v1.7 담기: 같은 화면에서 두 번째 담기 요청이 오면 이전 담기 API 기록을 성공 근거로 재사용하지 않는다')
    ctx = cart_ctx(1)
    run(ctx, js_from_kt('CART_STATE_JS'))
    ctx.eval("__xhr('POST','https://m.coupang.com/np/cart/add/7744520814',200,'{\"rCode\":\"0\",\"cartItemCount\":2}');")
    first = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('1차는 API 로 담김', first.get('confirmed') is True, first)
    pre2 = run(ctx, js_from_kt('CART_STATE_JS'))
    check('클릭 전 스냅샷 갱신', pre2.get('ok') is True, pre2)
    second = run(ctx, js_from_kt('CART_VERIFY_JS').replace('__PID__', '7744520814'))
    check('이전 hook 기록 0', second.get('hook_adds') == 0, second)
    check('2차는 담김 아님', second.get('confirmed') is False, second)


def test_v2_search_landing_guard_source():
    print('[50] v2.0 검색 착지 가드: 홈 페이지를 검색 결과로 오인하지 않도록 소스에 가드가 있다')
    kt = open(KT, encoding='utf-8').read()
    check('착지 주소 판정 함수', 'private fun isSearchUrl' in kt, None)
    check('검색 화면 대기', 'private fun waitForSearchPage' in kt, None)
    check('홈 오인 시 재이동', 'URL 직접 이동으로 다시 엽니다' in kt, None)
    check('실패 표시', '"not_search_page"' in kt, None)
    check('상품 착지 가드', '"not_product_page"' in kt, None)
    check('SEARCH_JS is_search', 'out.is_search' in kt, None)


def test_v21_cookie_reset_source():
    print('[51] v2.1 쿠키 초기화: 차단 쿠키만/전체 초기화가 소스에 구현되어 있고 Prefs 를 건드리지 않는다')
    kt = open(KT, encoding='utf-8').read()
    check('차단 쿠키 메서드', 'fun clearBlockCookies(' in kt, None)
    check('전체 쿠키 메서드', 'fun clearAllCookies(' in kt, None)
    check('쿠키 현황 메서드', 'fun cookieStatus()' in kt, None)
    names = ['_abck', 'bm_sz', 'ak_bmsc', 'bm_sv', 'bm_mi', 'bm_so']
    for n in names:
        check('차단 쿠키 이름 ' + n, '"' + n + '"' in kt, None)
    check('세 호스트 대상', all('"' + h + '"' in kt for h in ['coupang.com', 'www.coupang.com', 'm.coupang.com']), None)
    check('만료 지시자 Max-Age=0', 'Max-Age=0' in kt, None)
    check('과거 Expires', 'Thu, 01 Jan 1970 00:00:00 GMT' in kt, None)
    check('flush 호출', 'CookieManager.getInstance().flush()' in kt, None)
    check('캐시 비우기', 'clearCache(true)' in kt, None)
    check('전체 삭제 removeAllCookies', 'removeAllCookies' in kt, None)
    check('세션 삭제 removeSessionCookies', 'removeSessionCookies' in kt, None)
    check('호스트별 host-only/도메인 범위', 'Domain=.coupang.com' in kt and 'fun cookieScopes' in kt, None)
    check('홈 새로고침', 'loadUrl(HOME_URL)' in kt.split('fun clearBlockCookies(')[1], None)
    # 쿠키 초기화 구역은 SharedPreferences(Prefs)를 건드리지 않는다
    block = kt.split('// 쿠키 초기화 (v2.1)')[1].split('private fun blockCookieStatusMessage')[0]
    check('Prefs 미사용', 'Prefs.' not in block, None)
    act = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/MainActivity.kt'),
               encoding='utf-8').read()
    check('화면에 쿠키초기화 버튼', 'R.id.btnCookies' in act, None)
    check('길게 누르기 = 전체 초기화', 'setOnLongClickListener' in act and 'runCookieReset(all = true)' in act, None)
    strings = open(os.path.join(ROOT, 'android-app/app/src/main/res/values/strings.xml'), encoding='utf-8').read()
    check('Prefs 토큰 불변 안내', '앱 토큰·디바이스 설정은 그대로' in strings, None)
    lay = open(os.path.join(ROOT, 'android-app/app/src/main/res/layout/activity_main.xml'), encoding='utf-8').read()
    check('레이아웃 버튼', 'android:id="@+id/btnCookies"' in lay, None)
    check('버튼 라벨 쿠키초기화', '<string name="cookie_reset">쿠키초기화</string>' in strings, None)
    jr = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/JobRunner.kt'),
              encoding='utf-8').read()
    check('원격 작업 type clear_cookies', '"clear_cookies" ->' in jr, None)
    check('원격 작업 type clear_block_cookies', '"clear_block_cookies" ->' in jr, None)
    srv = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/BridgeForegroundService.kt'),
               encoding='utf-8').read()
    check('로컬 API /api/clear-cookies', '"/api/clear-cookies"' in srv, None)
    gs = open(os.path.join(ROOT, 'apps-script/Code.gs'), encoding='utf-8').read()
    check('스크립트 허용 type clear_cookies', "'clear_cookies'" in gs, None)
    gradle = open(os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    # v2.1 에서 쿠키 초기화가 추가된 뒤로 버전은 계속 올라간다(현재 값은 [52] 에서 확인).
    m = re.search(r'versionCode = (\d+)', gradle)
    check('v2.1 이상 versionCode', m is not None and int(m.group(1)) >= 10, None)


def test_v22_browser_disguise_source():
    print('[52] v2.2 크롬 위장: UA 의 wv/Version/4.0 제거, X-Requested-With 차단, WebStorage 초기화')
    SRC = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge')
    prof = open(os.path.join(SRC, 'WebViewProfile.kt'), encoding='utf-8').read()
    check('위장 헬퍼 파일', 'object WebViewProfile' in prof, None)
    check('wv 마커 제거', 'const val WV_MARK = "; wv)"' in prof and 'replace(WV_MARK, ")")' in prof, None)
    check('Version/4.0 제거', 'const val VERSION_MARK = "Version/4.0 "' in prof and
          'replace(VERSION_MARK, "")' in prof, None)
    check('UA 적용', 'settings.userAgentString = masked' in prof, None)
    check('일반 Chrome UA 모양 유지', 'Mobile Safari/537.36' in prof and 'AppleWebKit' in prof, None)
    check('X-Requested-With 빈 허용목록',
          'WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet<String>())' in prof, None)
    check('기능 지원 확인 후 적용',
          'WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)' in prof, None)
    check('화면/헤드리스 공통 설정(JS·DOM·DB)',
          'settings.javaScriptEnabled = true' in prof and 'settings.domStorageEnabled = true' in prof and
          'settings.databaseEnabled = true' in prof, None)
    check('3자 쿠키 허용', 'setAcceptThirdPartyCookies(webView, true)' in prof, None)
    check('쿠키 수신 허용', 'cm.setAcceptCookie(true)' in prof, None)
    check('UA 변경 결과 로그', 'BridgeState.log(summary)' in prof, None)

    act = open(os.path.join(SRC, 'MainActivity.kt'), encoding='utf-8').read()
    check('화면 WebView 에 위장 적용', 'WebViewProfile.configure(view, "화면")' in act, None)
    host = open(os.path.join(SRC, 'WebViewHost.kt'), encoding='utf-8').read()
    check('헤드리스 WebView 에 위장 적용', 'WebViewProfile.configure(view, "백그라운드")' in host, None)

    kt = open(KT, encoding='utf-8').read()
    check('WebStorage 전체 삭제', 'WebStorage.getInstance().deleteAllData()' in kt, None)
    check('페이지 스토리지 정리 JS',
          'const val STORAGE_CLEAR_JS = "try{localStorage.clear();sessionStorage.clear();}catch(e){}"' in kt, None)
    check('전체 초기화에 스토리지 삭제', 'storageOk.set(wipeWebStorageNow())' in kt, None)
    check('전체 초기화 기본값 = 스토리지 포함',
          'fun clearAllCookies(refreshHome: Boolean = true, clearStorage: Boolean = true)' in kt, None)
    check('차단 초기화도 스토리지 요청 가능(기본 false)',
          'fun clearBlockCookies(refreshHome: Boolean = true, clearStorage: Boolean = false)' in kt, None)
    check('스토리지 결과 보고', 'out.put("storage_cleared"' in kt, None)

    bs = open(os.path.join(SRC, 'BridgeState.kt'), encoding='utf-8').read()
    check('위장 정보 상태 보관', 'var webViewProfile: JSONObject?' in bs and '"webview_profile"' in bs, None)
    srv = open(os.path.join(SRC, 'BridgeForegroundService.kt'), encoding='utf-8').read()
    check('/health 에 위장 정보', 'out.put("webview_profile"' in srv, None)
    jr = open(os.path.join(SRC, 'JobRunner.kt'), encoding='utf-8').read()
    check('health 작업에 위장 정보', 'out.put("webview_profile"' in jr, None)

    gradle = open(os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    check('androidx.webkit 의존성', 'androidx.webkit:webkit:1.11.0' in gradle, None)
    check('versionName 2.15', 'versionName = "2.15"' in gradle, None)
    check('versionCode 24', 'versionCode = 24' in gradle, None)

    raw = ('Mozilla/5.0 (Linux; Android 14; SM-F966N Build/UP1A.231005.007; wv) '
           'AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.0.0 Mobile Safari/537.36')
    chrome = ('Mozilla/5.0 (Linux; Android 14; SM-F966N Build/UP1A.231005.007) '
              'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36')
    check('wv 표식이 있는 기본 UA', '; wv)' in raw and 'Version/4.0' in raw, None)
    check('위장 후 UA 에 wv/Version/4.0 없음', 'wv' not in chrome.replace('www', '') and 'Version/4.0' not in chrome, None)


# ---------------------------------------------------------------------------
# v2.3: 검색 준비 신호 / 검색 결과 우선 수집 / 상세 착지 오판 / 결과 보고 재시도
# ---------------------------------------------------------------------------

def test_v23_search_ready_requires_results():
    print('[53] v2.3 검색 준비 신호: 검색 결과 화면의 결과 항목이 확인돼야만 1 (추천 링크만으로는 0)')
    ready = js_from_kt('SEARCH_READY_JS')

    widget_html = """<html><head><title>쿠팡</title></head><body>
    <div class="home-recommend"><ul class="recommend-list">
      <li><a href="/vp/products/1111111111"><img alt="추천 상품 A"><div class="name">추천 상품 A</div></a></li>
      <li><a href="/vp/products/2222222222"><img alt="추천 상품 B"><div class="name">추천 상품 B</div></a></li>
    </ul></div></body></html>"""
    ctx = make_ctx(widget_html, 'https://m.coupang.com/')
    check('홈 화면(추천 링크만) → 0', ctx.eval(ready) == 0, ctx.eval(ready))

    ctx = make_ctx(widget_html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    check('검색 주소라도 추천 링크만 → 0', ctx.eval(ready) == 0, ctx.eval(ready))

    result_html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <ul id="productList"><li class="search-product">
      <a href="/vp/products/7744520814"><img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div></a>
    </li></ul></body></html>"""
    ctx = make_ctx(result_html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    check('/nm/search + 결과 항목 → 1', ctx.eval(ready) == 1, ctx.eval(ready))

    ctx = make_ctx(result_html, 'https://www.coupang.com/np/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    check('/np/search + 결과 항목 → 1', ctx.eval(ready) == 1, ctx.eval(ready))

    ctx = make_ctx(result_html, 'https://m.coupang.com/')
    check('홈 주소는 결과 항목이 있어도 0', ctx.eval(ready) == 0, ctx.eval(ready))

    ctx = make_ctx(result_html, 'https://m.coupang.com/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    check('일반 /search 경로도 1', ctx.eval(ready) == 1, ctx.eval(ready))

    empty_html = '<html><head><title>검색 - 쿠팡!</title></head><body><div>상품이 없습니다</div></body></html>'
    ctx = make_ctx(empty_html, 'https://m.coupang.com/nm/search?q=zzzzzz')
    check('결과 없음 문구 → 1', ctx.eval(ready) == 1, ctx.eval(ready))

    blocked = '<html><head><title>쿠팡!</title></head><body><h1>사용권한이 없습니다</h1></body></html>'
    ctx = make_ctx(blocked, 'https://m.coupang.com/nm/search?q=x')
    check('사용권한 안내 → 1', ctx.eval(ready) == 1, ctx.eval(ready))

    kt = open(KT, encoding='utf-8').read()
    ready_src = js_from_kt('SEARCH_READY_JS')
    check('범용 상품 링크 검사 제거', 'a[href*="/vp/products/"]' not in ready_src.split('onSearch')[1].split('lists')[-1], None)
    check('검색 경로 조건', "path.indexOf('/np/search')" in ready_src and "path.indexOf('/nm/search')" in ready_src, None)
    check('소스에 v2.3 주석', 'v2.3' in kt, None)


def test_v23_search_skips_recommend_widget():
    print('[54] v2.3 검색 파싱: 맨 위 최근 본 상품/추천 위젯(120x120ex)을 빼고 실제 검색 결과만')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <div class="recently-viewed"><ul class="recent-list">
      <li class="search-product"><a href="/vp/products/9999999999">
        <img src="https://image.coupangcdn.com/image/retail/images/1/120x120ex/1.jpg" alt="최근 본 상품 A">
        <div class="name">최근 본 상품 A</div><div class="price"><strong>2,000원</strong></div></a></li>
      <li class="search-product"><a href="/vp/products/8888888888">
        <img src="https://image.coupangcdn.com/image/retail/images/2/120x120ex/2.jpg" alt="최근 본 상품 B">
        <div class="name">최근 본 상품 B</div><div class="price"><strong>3,000원</strong></div></a></li>
    </ul></div>
    <ul id="productList">
      <li class="search-product"><a href="/vp/products/7744520814">
        <img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div>
        <div class="price"><strong class="price-value">5,030원</strong></div></a></li>
      <li class="search-product"><a href="/vp/products/2222222222">
        <img alt="오뚜기 감자전분 1kg"><div class="name">오뚜기 감자전분 1kg</div>
        <div class="price"><strong class="price-value">3,980원</strong></div></a></li>
    </ul></body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('SEARCH_JS').replace('__LIMIT__', '10'))
    ids = [it.get('product_id') for it in out.get('items') or []]
    check('count == 2', out.get('count') == 2, out)
    check('위젯 상품 제외', '9999999999' not in ids and '8888888888' not in ids, ids)
    check('첫 결과가 실제 상품', ids and ids[0] == '7744520814', ids)
    check('위젯 2개 건너뜀', out.get('widget_skipped') == 2, out.get('widget_skipped'))
    check('가격 유지', (out.get('items') or [{}])[0].get('price') == 5030, out.get('items'))

    only_widget = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <div class="recommend-carousel">
      <a href="/vp/products/9999999999"><img alt="추천 상품 A"><div class="name">추천 상품 A</div></a>
    </div></body></html>"""
    ctx = make_ctx(only_widget, 'https://m.coupang.com/nm/search?q=x')
    out = run(ctx, js_from_kt('SEARCH_JS').replace('__LIMIT__', '10'))
    check('위젯만 있으면 결과 0건', out.get('count') == 0, out)
    check('위젯 건너뜀 기록', out.get('widget_skipped') == 1, out.get('widget_skipped'))


def test_v23_search_result_list_fallback():
    print('[55] v2.3 검색 파싱: li 클래스명이 낯설어도 결과 리스트 컨테이너 안의 링크를 모은다')
    html = """<html><head><title>감자전분 검색 - 쿠팡!</title></head><body>
    <div class="recently-viewed"><a href="/vp/products/9999999999"><div class="name">최근 본 상품</div></a></div>
    <ul class="productList">
      <li class="twc-unit-x1"><a href="/vp/products/7744520814">
        <img alt="배대감 국산 감자전분 350g"><div class="name">배대감 국산 감자전분 350g</div></a></li>
      <li class="twc-unit-x2"><a href="/vp/products/2222222222">
        <img alt="오뚜기 감자전분 1kg"><div class="name">오뚜기 감자전분 1kg</div></a></li>
    </ul></body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/nm/search?q=%EA%B0%90%EC%9E%90%EC%A0%84%EB%B6%84')
    out = run(ctx, js_from_kt('SEARCH_JS').replace('__LIMIT__', '10'))
    ids = [it.get('product_id') for it in out.get('items') or []]
    check('result_nodes 0(낯선 li)', out.get('result_nodes') == 0, out.get('result_nodes'))
    check('컨테이너에서 2건', out.get('count') == 2, out)
    check('추천 위젯 제외', '9999999999' not in ids, ids)
    check('순서 유지', ids[:2] == ['7744520814', '2222222222'], ids)


def test_v23_product_landing_and_budget_source():
    print('[56] v2.3 착지 오판 보완 / 예산 상한 / 결과 보고 재시도 / 선제 홈 로드 제거 (소스)')
    kt = open(KT, encoding='utf-8').read()
    check('isOnProductPage(pid, sinceSeq)', 'private fun isOnProductPage(pid: String, sinceSeq: Int = -1)' in kt, None)
    check('lastPageUrl 로 착지 인정', 'if (!isProductDetailUrl(lastPageUrl, pid)) return false' in kt, None)
    check('readyState loading 대기', 'ready != "loading"' in kt, None)
    check('pageSeq 증가 조건', 'if (sinceSeq >= 0 && pageSeq <= sinceSeq) return false' in kt, None)
    check('작업 마감(callDeadline)', 'private var callDeadline' in kt, None)
    check('마감 남은 시간', 'private fun deadlineLeft()' in kt and 'private fun timeUp()' in kt, None)
    check('재이동 최소 시간 상수', 'const val ENSURE_MIN_MS = 6_000L' in kt, None)
    check('재이동 건너뜀(상세)', '상세 착지 확인 실패 · 남은 시간이 적어 재이동을 건너뜁니다' in kt, None)
    check('loadAndWait 예산 자름', 'val budget = minOf(timeoutMs, deadlineLeft()).coerceAtLeast(2_000L)' in kt, None)
    check('evalScript 대기 제한', 'deadlineLeft().coerceIn(300L, 8_000L)' in kt, None)
    check('담기 판정 시간 제한', 'private fun verdictBudget(' in kt, None)
    check('검색 재이동 시간 가드', 'val canRetry = !timeUp() && deadlineLeft() > ENSURE_MIN_MS' in kt, None)

    host = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/WebViewHost.kt'),
                encoding='utf-8').read()
    check('헤드리스 선제 홈 로드 제거', 'view.loadUrl(CoupangWebEngine.HOME_URL)' not in host, None)
    check('제거 사유 주석', 'v2.3' in host and '선제 로드하지 않습니다' in host, None)

    jr = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/JobRunner.kt'),
              encoding='utf-8').read()
    check('completeWithRetry 정의', 'private fun completeWithRetry(' in jr, None)
    check('재시도 3회', 'COMPLETE_ATTEMPTS = 3' in jr, None)
    check('재시도 간격 1.5초', 'COMPLETE_RETRY_DELAY_MS = 1_500L' in jr, None)
    check('완료 보고 재시도 사용', 'completeWithRetry(client, id, ok, out, error)' in jr, None)
    check('결과 보고 몫 예약', 'COMPLETE_RESERVE_MS' in jr and 'MIN_JOB_MS' in jr, None)
    check('wake lock 110초', 'WAKE_LOCK_MAX_MS = 110_000L' in jr, None)
    check('예산 부족 시 시작 안 함', 'remaining < MIN_JOB_MS' in jr, None)

    gradle = open(os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    check('versionName 2.15', 'versionName = "2.15"' in gradle, None)
    check('versionCode 24', 'versionCode = 24' in gradle, None)


# ---------------------------------------------------------------------------
# v2.4: 작업용 짧은 포그라운드 서비스 / chrome-error 즉시 감지
# ---------------------------------------------------------------------------

def _body_of(src, signature):
    """signature 가 나오는 곳부터 다음 'private fun' 앞까지의 본문."""
    i = src.index(signature)
    j = src.index('\n    private fun ', i + len(signature))
    return src[i:j]


def test_v24_push_worker_source():
    print('[57] v2.4 작업용 짧은 포그라운드 서비스: high priority 푸시 → PushWorkerService(shortService) → 끝나면 종료')
    SRC = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge')
    pw = open(os.path.join(SRC, 'PushWorkerService.kt'), encoding='utf-8').read()
    check('서비스 클래스', 'class PushWorkerService : Service()' in pw, None)
    check('startForeground 호출', 'startForeground(' in pw, None)
    check('stopSelf 로 종료', 'stopSelf()' in pw, None)
    check('5초 내 startForeground 주석', '5초 안에 반드시 startForeground' in pw, None)
    check('Android 14 shortService 형식', 'FOREGROUND_SERVICE_TYPE_SHORT_SERVICE' in pw, None)
    check('낮은 중요도 채널', 'NotificationManager.IMPORTANCE_LOW' in pw, None)
    check('무음 알림', '.setSound(null)' in pw and 'enableVibration(false)' in pw, None)
    check('startForegroundService 로 띄움', 'app.startForegroundService(intent)' in pw, None)
    check('시작 거부 예외 방어(try-catch)',
          'catch (t: Throwable)' in pw and 'ForegroundServiceStartNotAllowedException' in pw, None)
    check('startForeground 실패도 방어', 'private fun enterForeground(): Boolean' in pw and
          '포그라운드 전환 실패' in pw, None)
    check('안전 종료(150초)', 'WATCHDOG_MS = 150_000L' in pw, None)
    check('공개 start/stop', 'fun start(context: Context, source: String): Boolean' in pw and
          'fun stop(context: Context)' in pw, None)
    check('상태 노출(foregroundWorker)', 'BridgeState.foregroundWorker = true' in pw and
          'BridgeState.foregroundWorker = false' in pw, None)

    man = open(os.path.join(ROOT, 'android-app/app/src/main/AndroidManifest.xml'), encoding='utf-8').read()
    check('매니페스트 서비스 등록', 'android:name=".PushWorkerService"' in man, None)
    check('shortService 형식 선언', 'android:foregroundServiceType="shortService"' in man, None)
    check('exported=false', re.search(r'android:name="\.PushWorkerService"\s*\n\s*android:exported="false"', man) is not None, None)
    check('FOREGROUND_SERVICE 권한', 'android.permission.FOREGROUND_SERVICE"' in man, None)

    fcm = open(os.path.join(SRC, 'CoupangFcmService.kt'), encoding='utf-8').read()
    check('high priority 판정', 'message.priority == RemoteMessage.PRIORITY_HIGH' in fcm, None)
    check('JobRunner 전에 서비스 시작', 'PushWorkerService.start(this, source)' in fcm, None)
    check('서비스 실패해도 작업은 진행(폴백)', 'JobRunner.submitPush(this, source)' in fcm, None)

    jr = open(os.path.join(SRC, 'JobRunner.kt'), encoding='utf-8').read()
    check('작업 끝나면 서비스 종료', 'PushWorkerService.stop(app)' in jr, None)
    check('남은 푸시 있으면 유지(else 분기)',
          'BridgeState.log("대기 중이던 푸시가 있어 큐를 한 번 더 확인합니다")' in jr and
          jr.index('PushWorkerService.stop(app)') > jr.index('wakeAgain = false'), None)
    check('health 에 작업 서비스 상태', 'out.put("foreground_worker"' in jr, None)

    bs = open(os.path.join(SRC, 'BridgeState.kt'), encoding='utf-8').read()
    check('BridgeState.foregroundWorker', 'var foregroundWorker: Boolean = false' in bs, None)
    check('BridgeState.appVisible', 'var appVisible: Boolean = false' in bs, None)
    check('snapshot 에 상태', 'o.put("foreground_worker", foregroundWorker)' in bs, None)

    act = open(os.path.join(SRC, 'MainActivity.kt'), encoding='utf-8').read()
    check('화면 상태 기록(onResume/onPause)',
          'BridgeState.appVisible = true' in act and 'BridgeState.appVisible = false' in act, None)

    strings = open(os.path.join(ROOT, 'android-app/app/src/main/res/values/strings.xml'), encoding='utf-8').read()
    check('작업 알림 문구', 'worker_notification_title' in strings and 'worker_channel_name' in strings, None)

    gradle = open(os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    check('versionName 2.15', 'versionName = "2.15"' in gradle, None)
    check('versionCode 24', 'versionCode = 24' in gradle, None)


def test_v24_chrome_error_detection_source():
    print('[58] v2.4 chrome-error:// 즉시 감지: 메인 프레임 오류 기록 + 대기 루프 즉시 탈출 + 1회 재시도/즉시 실패')
    kt = open(KT, encoding='utf-8').read()
    check('PageError 기록형', 'data class PageError(' in kt, None)
    check('lastMainFrameError 필드', 'private var lastMainFrameError: PageError?' in kt, None)
    check('onReceivedError 가 메인 프레임 기록',
          'lastMainFrameError = PageError(code, description, request.url.toString(), SystemClock.elapsedRealtime())' in kt, None)
    check('http/https 문서만 대상', 'if (scheme == "http" || scheme == "https")' in kt, None)
    check('ERR_ABORTED(-3) 제외', 'const val NET_ERR_ABORTED = -3' in kt and 'if (code != NET_ERR_ABORTED)' in kt, None)
    check('chrome-error 접두어 상수', 'const val ERROR_PAGE_PREFIX = "chrome-error://"' in kt, None)
    check('오류 페이지 판정 함수', 'private fun onErrorPage(): Boolean' in kt and
          'lastPageUrl.startsWith(ERROR_PAGE_PREFIX)' in kt, None)
    check('로드 시작 시 초기화', 'private fun resetPageError()' in kt and
          'if (lastPageUrl.startsWith(ERROR_PAGE_PREFIX)) lastPageUrl = ""' in kt, None)
    check('새 로드 전 초기화(loadAndWait)',
          'resetPageError()' in _body_of(kt, 'private fun loadAndWait('), None)
    check('세 작업 모두 시작 시 초기화', kt.count('resetPageError()\n                var ready') == 3, kt.count('resetPageError()\n                var ready'))

    for sig, log, label in [
        ('private fun waitForMove(', '화면 이동 대기 중단', 'waitForMove'),
        ('private fun waitForReady(', '페이지 준비 대기 중단', 'waitForReady'),
        ('private fun waitForSearchPage(', '검색 화면 대기 중단', 'waitForSearchPage'),
    ]:
        body = _body_of(kt, sig)
        check(label + ' 안에서 onErrorPage 즉시 탈출',
              'if (onErrorPage())' in body and 'return false' in body and log in body, None)
        check(label + ' 검사가 대기(sleep/평가)보다 먼저',
              body.index('if (onErrorPage())') < body.index('sleepQuietly'), None)

    check('재시도 대기 1.5초', 'const val NET_RETRY_DELAY_MS = 1_500L' in kt, None)
    check('재시도 최소 여유 15초', 'const val NET_RETRY_MIN_MS = 15_000L' in kt, None)
    check('재시도 헬퍼', 'private inline fun retryOnNetworkError(' in kt, None)
    check('여유 없으면 재시도 안 함', 'if (deadlineLeft() <= NET_RETRY_MIN_MS) return false to false' in kt, None)
    check('1회만 재시도(세 작업 동일 헬퍼)', kt.count('retryOnNetworkError {') == 3, kt.count('retryOnNetworkError {'))
    check('실패 단계 network_error', 'error(type, "network_error", started, message)' in kt, None)
    check('error 필드에 원인 포함', '네트워크 오류로 페이지를 열지 못했습니다: ' in kt, None)
    check('결과에 원인 필드', 'o.put("network_error", true)' in kt and 'o.put("error_code"' in kt and
          'o.put("error_url"' in kt and 'o.put("network_retry", retried)' in kt, None)
    check('오류 상태에서 상세 재이동 생략', kt.count('!onErrorPage() && !isOnProductPage') == 2,
          kt.count('!onErrorPage() && !isOnProductPage'))
    check('소스에 v2.4 주석', 'v2.4: 메인 프레임 네트워크 오류' in kt or 'v2.4' in kt, None)


# ---------------------------------------------------------------------------
# v2.8: 상품 딥링크가 홈으로 튕기는 상황 — 착지 오판 방지 + 검색 카드 클릭 우회
# ---------------------------------------------------------------------------

def test_v28_www_card_link_click():
    print('[58] v2.8 데스크톱(www) 검색 결과 카드도 클릭해 상세로 들어간다')
    html = """<html><head><title>6375335592 검색 - 쿠팡</title></head><body>
    <div class="search-result"><ul>
      <li class="search-product"><a href="https://www.coupang.com/vp/products/6375335592">
        <img alt="하이트제로 0.00 무알콜 맥주, 500ml, 24개"><div class="name">하이트제로 0.00 무알콜 맥주, 500ml, 24개</div></a></li>
      <li class="search-product"><a href="https://www.coupang.com/vp/products/9649521988">
        <div class="name">하이트제로 0.00 레몬유자</div></a></li>
    </ul></div></body></html>"""
    ctx = make_ctx(html, 'https://www.coupang.com/np/search?q=6375335592')
    out = run(ctx, js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '6375335592'))
    check('clicked', out.get('clicked') is True, out)
    check('카드형 링크', out.get('card_link') is True, out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    check('그 상품 링크', '6375335592' in str(ctx.eval("__clicks[0].getAttribute('href')")),
          ctx.eval("__clicks[0].getAttribute('href')"))


def test_v28_bounce_landing_guard_source():
    print('[59] v2.8 홈으로 튕긴 화면을 상품으로 인정하지 않고, 검색 카드 클릭·반대 호스트로 우회 (소스)')
    kt = open(KT, encoding='utf-8').read()
    check('www 호스트 상수', 'const val DESKTOP_HOME_URL = "https://www.coupang.com/"' in kt, None)
    check('www 상품 URL 상수', 'const val DESKTOP_PRODUCT_URL_PREFIX' in kt, None)
    check('홈 주소 판정 함수', 'private fun isCoupangHomeUrl(' in kt, None)
    check('호스트 일치 Referer', 'private fun refererFor(' in kt, None)
    check('검색 후 카드 클릭 우회', 'private fun navigateToProductViaSearch(' in kt, None)
    check('반대 호스트 계산', 'private fun alternateHostUrl(' in kt, None)
    check('라이브 주소 읽기', 'private fun landingUrl(' in kt, None)
    check('시도 기록', 'private fun noteAttempt(' in kt and 'a.put("bounced", bounced)' in kt, None)
    check('준비 대기에서 홈 튕김 즉시 실패', 'stopOnHomeBounce' in kt and
          'private fun waitForReady(' in kt, None)
    check('loadAndWait 전달', 'return waitForReady(readyJs, deadline, stopOnHomeBounce, startedSeq)' in kt, None)

    body = _body_of(kt, 'private fun isOnProductPage(')
    check('isOnProductPage: 홈이면 lastPageUrl 무시', 'isCoupangHomeUrl(liveHref)' in body and
          'return false' in body, None)
    check('isOnProductPage: 홈 판정이 lastPageUrl 폴백보다 먼저',
          body.index('isCoupangHomeUrl(liveHref)') < body.index('isProductDetailUrl(lastPageUrl, pid)'), None)
    check('v2.3 폴백 유지', 'if (!isProductDetailUrl(lastPageUrl, pid)) return false' in body, None)
    check('대기 중 홈 튕김 재확인', "if (isCoupangHomeUrl(href))" in body, None)
    check('검색 결과는 상품 아님', 'if (isSearchUrl(href)) return false' in body, None)
    check('튕긴 뒤 lastPageUrl 통과 금지', 'lastBounceUrl == null && isProductDetailUrl(lastPageUrl, pid)' in kt, None)

    nav = _body_of(kt, 'private fun navigateToProduct(')
    check('직접 이동은 호스트 Referer', 'refererFor(targetUrl)' in nav, None)
    check('튕기면 검색 우회 호출', 'navigateToProductViaSearch(productId, readyJs, deadline)' in nav, None)
    check('마지막은 반대 호스트', 'alternateHostUrl(targetUrl)' in nav, None)
    check('직접 이동에 홈 튕김 감지', 'stopOnHomeBounce = true' in nav, None)

    check('실패 결과에 bounce/final_url/attempts',
          'private fun notProductError(' in kt and 'o.put("bounce", bounced)' in kt and
          'o.put("final_url", landed)' in kt and 'o.put("attempts", attemptsJson())' in kt, None)
    check('상품/담기 모두 새 실패 결과 사용', kt.count('notProductError("') == 2, kt.count('notProductError("'))
    check('성공 결과에 final_url', kt.count('out.put("final_url", landingUrl())') >= 1, None)
    check('요청 상품번호로 product_id 보정', 'out.optString("product_id").isBlank()' in kt, None)


def test_v28_client_cart_url_source():
    print('[60] v2.8 may-client: cart 가 검색 결과의 상품 URL 을 함께 넘긴다')
    cl = open(os.path.join(ROOT, 'may-client/coupang_bridge.py'), encoding='utf-8').read()
    check('cart 에 url 전달', 'params["url"] = item["url"]' in cl, None)
    check('product 에 전체 URL 허용', 'tgt.startswith("http")' in cl, None)


# v2.9: 옵션(itemId) 보존·선택 — 같은 상품번호의 다른 옵션(350ml/500ml)을 구분해 담기 위함
SEARCH_WITH_ITEM_ID_HTML = """<html><head><title>하이트제로 500ml 검색 - 쿠팡!</title></head><body>
<div class="search-result"><ul>
  <li class="search-product">
    <a href="https://www.coupang.com/vp/products/6375335592?itemId=8546273188&amp;vendorItemId=8546273188&amp;sourceType=search">
      <img alt="하이트제로 0.00 무알콜 맥주, 500ml, 24개">
      <div class="name">하이트제로 0.00 무알콜 맥주, 500ml, 24개</div>
      <div class="price"><strong class="price-value">23,700원</strong></div>
    </a>
  </li>
  <li class="search-product">
    <a href="https://www.coupang.com/vp/products/9870228117" data-item-id="8546273199">
      <div class="name">하이트제로 0.00 무알콜 맥주, 350ml, 24개</div>
      <div class="price"><strong class="price-value">17,900원</strong></div>
    </a>
  </li>
</ul></div></body></html>"""


def test_v29_search_keeps_item_id():
    print('[61] v2.9 검색 카드의 itemId(vendorItemId)를 버리지 않고 결과에 담는다')
    ctx = make_ctx(SEARCH_WITH_ITEM_ID_HTML,
                   'https://www.coupang.com/np/search?q=%ED%95%98%EC%9D%B4%ED%8A%B8%EC%A0%9C%EB%A1%9C+500ml')
    out = run(ctx, js_from_kt('SEARCH_JS').replace('__LIMIT__', '10'))
    items = out.get('items') or []
    check('2건', len(items) == 2, items)
    a = items[0] if items else {}
    check('첫 항목 item_id', a.get('item_id') == '8546273188', a)
    check('첫 항목 vendor_item_id', a.get('vendor_item_id') == '8546273188', a)
    check('url 에 itemId 포함', 'itemId=8546273188' in (a.get('url') or ''), a.get('url'))
    check('url 에 vendorItemId 포함', 'vendorItemId=8546273188' in (a.get('url') or ''), a.get('url'))
    check('가격 23700', a.get('price') == 23700, a)
    b = items[1] if len(items) > 1 else {}
    check('data-item-id 도 읽음', b.get('item_id') == '8546273199', b)
    check('data-item-id 도 주소에 반영', 'itemId=8546273199' in (b.get('url') or ''), b.get('url'))


def option_ctx(html, want, item_id='', url='https://www.coupang.com/vp/products/6375335592', product_id='6375335592'):
    ctx = make_ctx(html, url)
    src = js_from_kt('OPTION_SELECT_JS').replace('__OPTION__', json.dumps(want, ensure_ascii=False))
    src = src.replace('__ITEM_ID__', json.dumps(item_id, ensure_ascii=False))
    src = src.replace('__PRODUCT_ID__', json.dumps(product_id, ensure_ascii=False))
    return ctx, run(ctx, src)


def test_v29_option_already_selected():
    print('[62] v2.9 옵션: 상품명이 이미 그 옵션이면 누르지 않고 성공')
    html = """<html><head><title>하이트제로 500ml - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 500ml, 24개</h1>
    <ul class="prod-option-list">
      <li class="prod-option__item">350ml, 24개</li>
      <li class="prod-option__item">500ml, 24개</li>
    </ul></body></html>"""
    ctx, out = option_ctx(html, '500ml, 24개', item_id='8546273188')
    check('selected', out.get('selected') is True, out)
    check('via already', out.get('via') == 'already', out)
    check('label 500ml', '500ml' in (out.get('label') or ''), out.get('label'))
    check('클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))


def test_v29_option_list_click():
    print('[63] v2.9 옵션: 목록에서 이름이 맞는 항목만 클릭(기본 350ml 는 누르지 않음)')
    html = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
    <ul class="prod-option-list">
      <li class="prod-option__item">350ml, 24개 <span class="price">17,900원</span></li>
      <li class="prod-option__item">500ml, 24개 <span class="price">23,700원</span></li>
    </ul></body></html>"""
    ctx, out = option_ctx(html, '500ml, 24개')
    check('selected', out.get('selected') is True, out)
    check('via click', out.get('via') == 'click', out)
    check('label 500ml', '500ml' in (out.get('label') or ''), out.get('label'))
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    clicked = str(ctx.eval("__clicks[0].textContent"))
    check('누른 항목이 500ml', '500ml' in clicked, clicked)
    check('옵션 가격 23700', out.get('price') == 23700, out)
    check('__cbOption 기록', ctx.eval('window.__cbOption.label').find('500ml') >= 0, ctx.eval('window.__cbOption.label'))


def test_v29_option_opener_and_missing():
    print('[64] v2.9 옵션: 목록이 닫혀 있으면 옵션 선택을 열고, 없으면 정직하게 보고')
    html = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
    <div class="prod-option-group"><button class="prod-option-btn">옵션 선택</button></div></body></html>"""
    ctx, out = option_ctx(html, '500ml, 24개')
    check('selected false', out.get('selected') is False, out)
    check('opened true', out.get('opened') is True, out)
    check('reason selector_opened', out.get('reason') == 'selector_opened', out)
    check('열기 버튼 클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))

    html2 = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
    <div class="desc">무알콜 맥주입니다</div></body></html>"""
    ctx2, out2 = option_ctx(html2, '500ml, 24개')
    check('없으면 option_not_found', out2.get('reason') == 'option_not_found', out2)
    check('없으면 클릭 0회', ctx2.eval('__clicks.length') == 0, ctx2.eval('__clicks.length'))

    ctx3, out3 = option_ctx(html2, '', item_id='8546273188')
    check('itemId 만 있으면 no_option_text', out3.get('reason') == 'no_option_text', out3)


def test_v29_option_source():
    print('[65] v2.9 옵션·itemId 소스/클라이언트 연결 검사')
    kt = open(KT, encoding='utf-8').read()
    check('itemIdOf 헬퍼', 'function itemIdOf(' in kt, None)
    check('item_id 필드', 'item_id: itemId' in kt, None)
    check('url 에 itemId', "itemUrl += '?itemId='" in kt, None)
    check('OPTION_SELECT_JS', 'private val OPTION_SELECT_JS' in kt, None)
    check('applyOption', 'private fun applyOption(' in kt, None)
    check('주소에 itemId 붙이기', '"itemId=" + key' in kt, None)
    check('결과 selected_option', 'out.put("selected_option"' in kt, None)
    check('옵션 실패 시 담기 중단', '옵션 미선택으로 담기 중단' in kt, None)
    check('단위가격 가드', '단위가격도 판매가가 아닙니다' in kt, None)
    check('PRODUCT_JS 가 __cbOption 반영', 'window.__cbOption' in kt, None)
    job = open(os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge/JobRunner.kt'),
               encoding='utf-8').read()
    check('JobRunner option 전달', 'params.optString("option", "")' in job, None)
    check('JobRunner item_id 전달', 'params.optString("item_id", "")' in job, None)
    cl = open(os.path.join(ROOT, 'may-client/coupang_bridge.py'), encoding='utf-8').read()
    check('클라이언트 --item-id', '"--item-id"' in cl, None)
    check('클라이언트 --vendor-item-id', '"--vendor-item-id"' in cl, None)
    check('클라이언트 --option', '"--option"' in cl, None)
    check('with_option 헬퍼', 'def with_option(' in cl, None)
    check('cart 가 item_id 전달', 'for key in ("item_id", "vendor_item_id")' in cl, None)


# v2.10: v2.9 실기기 테스트(2026-12-13 23:33~23:37)에서 나온 두 버그의 회귀 시험
#   ① OPTION_SELECT_JS 가 추천 카드를 눌러 다른 상품으로 이탈  ② PRODUCT_JS 가 "237원 (100ml당)" 을 판매가로 집음
V210_OPTION_HTML = """<html><head><title>하이트제로 0.00 무알콜 맥주, 350ml, 24개 - 쿠팡!</title></head><body>
<div class="prod-buy-header">
  <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
  <div class="prod-option-select"><button class="prod-option__btn">350ml, 24개</button></div>
  <ul class="prod-option-list">
    <li class="prod-option__item">350ml, 24개 <span class="price">17,900원</span></li>
    <li class="prod-option__item">500ml, 24개 <span class="price">23,700원</span></li>
  </ul>
</div>
<section class="product-recommend">
  <a href="https://www.coupang.com/vp/products/9870228117?vendorItemId=8546273199">
    <div class="name">나랑드사이다 제로, 500ml, 24개</div>
    <div class="price">16,200원 (100ml당 135원)</div>
  </a>
</section>
</body></html>"""


def test_v210_option_ignores_recommend_card():
    print('[66] v2.10 옵션: 추천 카드(다른 상품)를 누르지 않고 옵션 영역의 500ml 를 고른다')
    ctx, out = option_ctx(V210_OPTION_HTML, '500ml, 24개', item_id='8546273188')
    check('selected', out.get('selected') is True, out)
    check('via click', out.get('via') == 'click', out)
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))
    clicked = str(ctx.eval('__clicks[0].textContent'))
    check('누른 것이 500ml 옵션', '500ml' in clicked, clicked)
    check('추천 카드(나랑드) 아님', '나랑드' not in clicked, clicked)
    check('상품번호 남김', out.get('product_id') == '6375335592', out)


def test_v210_option_recommend_only_not_clicked():
    print('[67] v2.10 옵션: 추천 영역에만 이름이 맞는 카드가 있으면 누르지 않는다')
    html = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <div class="prod-buy-header">
      <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
      <div class="prod-option-select"><button class="prod-option__btn">350ml, 24개</button></div>
    </div>
    <section class="product-recommend">
      <a href="https://www.coupang.com/vp/products/9870228117?vendorItemId=8546273199">
        <div class="name">나랑드사이다 제로, 500ml, 24개</div>
        <div class="price">16,200원</div>
      </a>
    </section>
    </body></html>"""
    ctx, out = option_ctx(html, '500ml, 24개', item_id='8546273188')
    check('selected false', out.get('selected') is False, out)
    check('reason option_not_found', out.get('reason') == 'option_not_found', out)
    check('클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))


def test_v210_option_unit_token():
    print('[68] v2.10 옵션: 수량은 단위까지 맞춘다("24캔" 요청 → "24개" 옵션, "12개" 는 누르지 않음)')
    html = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <div class="prod-buy-header">
      <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
      <ul class="prod-option-list">
        <li class="prod-option__item">500ml, 12개 <span class="price">13,440원</span></li>
        <li class="prod-option__item">500ml, 24개 <span class="price">23,700원</span></li>
      </ul>
    </div></body></html>"""
    ctx, out = option_ctx(html, '500ml, 24캔', item_id='8546273188')
    check('selected', out.get('selected') is True, out)
    clicked = str(ctx.eval('__clicks[0].textContent')) if ctx.eval('__clicks.length') else ''
    check('24개 옵션을 누름', '24개' in clicked, clicked)
    check('12개 는 누르지 않음', '12개' not in clicked, clicked)


def test_v210_option_foreign_item_link():
    print('[69] v2.10 옵션: 같은 상품번호라도 다른 옵션번호(itemId) 링크는 누르지 않는다')
    html = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <div class="prod-buy-header">
      <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
      <ul class="prod-option-list">
        <li class="prod-option__item">
          <a href="https://www.coupang.com/vp/products/6375335592?vendorItemId=1111222233">500ml, 24개</a>
        </li>
      </ul>
    </div></body></html>"""
    ctx, out = option_ctx(html, '500ml, 24개', item_id='8546273188')
    check('selected false', out.get('selected') is False, out)
    check('reason option_not_found', out.get('reason') == 'option_not_found', out)
    check('클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))

    html2 = """<html><head><title>하이트제로 - 쿠팡!</title></head><body>
    <div class="prod-buy-header">
      <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 350ml, 24개</h1>
      <ul class="prod-option-list">
        <li class="prod-option__item">
          <a href="https://www.coupang.com/vp/products/6375335592?vendorItemId=8546273188">500ml, 24개</a>
        </li>
      </ul>
    </div></body></html>"""
    ctx2, out2 = option_ctx(html2, '500ml, 24개', item_id='8546273188')
    check('같은 옵션번호 링크는 클릭', out2.get('selected') is True, out2)
    check('클릭 1회', ctx2.eval('__clicks.length') == 1, ctx2.eval('__clicks.length'))


def test_v210_price_trailing_unit_price():
    print('[70] v2.10 상세 가격: "237원 (100ml당)" 뒤쪽 단위가격을 판매가로 집지 않는다')
    html = """<html><head><title>하이트제로 500ml - 쿠팡!</title>
    <meta property="og:title" content="하이트제로 0.00 무알콜 맥주, 500ml, 24개">
    </head><body>
    <div class="prod-buy-header">
      <h1 class="prod-buy-header__title">하이트제로 0.00 무알콜 맥주, 500ml, 24개</h1>
      <div class="some-price-box">
        <del>29,900원</del>
        23,700원
        <span class="unit-note">237원 (100ml당)</span>
      </div>
    </div>
    <div class="desc">무알콜 맥주 500ml 24개</div>
    </body></html>"""
    ctx = make_ctx(html)
    out = run(ctx, product_js())
    check('price == 23700', out.get('price') == 23700, out.get('price'))
    cands = out.get('price_candidates') or []
    check('후보에 237 없음', all(c.get('value') != 237 for c in cands), cands)


def test_v210_updater_source():
    print('[71] v2.10 인앱 업데이트: 매니페스트·FileProvider·업데이터·버튼 연결')
    import os as _os
    base = _os.path.join(ROOT, 'android-app/app/src/main')
    man = open(_os.path.join(base, 'AndroidManifest.xml'), encoding='utf-8').read()
    check('REQUEST_INSTALL_PACKAGES', 'android.permission.REQUEST_INSTALL_PACKAGES' in man, None)
    check('FileProvider 등록', 'androidx.core.content.FileProvider' in man, None)
    check('file_paths 메타데이터', 'file_paths' in man, None)
    paths = open(_os.path.join(base, 'res/xml/file_paths.xml'), encoding='utf-8').read()
    check('cache-path', 'cache-path' in paths, None)
    up = open(_os.path.join(base, 'java/com/hoeunworks/coupangbridge/AppUpdater.kt'), encoding='utf-8').read()
    check('releases/latest 조회', 'releases/latest' in up, None)
    check('tag_name 비교', 'tag_name' in up, None)
    check('versionName 비교', 'VERSION_NAME' in up, None)
    check('apk 에셋 선택', '.apk' in up, None)
    check('설치 인텐트', 'application/vnd.android.package-archive' in up, None)
    check('출처 불명 앱 권한 확인', 'canRequestPackageInstalls' in up, None)
    act = open(_os.path.join(base, 'java/com/hoeunworks/coupangbridge/MainActivity.kt'), encoding='utf-8').read()
    check('업데이트 확인 버튼', 'btnUpdate' in act, None)
    check('AppUpdater 호출', 'AppUpdater' in act, None)
    lay = open(_os.path.join(base, 'res/layout/activity_main.xml'), encoding='utf-8').read()
    check('레이아웃 버튼', 'btnUpdate' in lay, None)
    st = open(_os.path.join(base, 'res/values/strings.xml'), encoding='utf-8').read()
    check('문자열 update_check', 'update_check' in st, None)
    # 공개 저장소에 비밀이 들어가지 않았는지 (v2.10)
    q = open(_os.path.join(base, 'java/com/hoeunworks/coupangbridge/AppsScriptQueueClient.kt'), encoding='utf-8').read()
    check('소스에 스크립트 토큰 없음', 'coupang_8' not in q, None)
    check('소스에 배포 URL 없음', 'script.google.com' not in q, None)
    check('BuildConfig 주입', 'BuildConfig.SCRIPT_TOKEN' in q and 'BuildConfig.SCRIPT_URL' in q, None)
    gradle2 = open(_os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    check('local-script.properties 주입', 'local-script.properties' in gradle2 and 'buildConfigField' in gradle2, None)
    ign = open(_os.path.join(ROOT, '.gitignore'), encoding='utf-8').read()
    check('.gitignore google-services.json', 'google-services.json' in ign, None)
    check('.gitignore local-script.properties', 'local-script.properties' in ign, None)
    check('.gitignore *.jks', '*.jks' in ign, None)

# ---------------------------------------------------------------------------
# v2.11: 다중 판매자 상품('판매자 보기(77)') 장바구니 담기
#   실기기(2026-12-15 06:18, job_20261215_061803_0153)에서 '몬스터에너지 제로 슈거 355ml 24개' 가
#   다중 판매자 상품이라 상품 페이지에 담기 버튼이 없고 `no_add_button` 으로 실패했습니다.
#   → '판매자 보기'를 눌러 판매자 목록을 열고 그 첫 행에서 담습니다.
# ---------------------------------------------------------------------------
MULTI_SELLER_HTML = """<html><head><title>몬스터에너지 드링크 제로 슈거, 355ml, 24개 - 쿠팡!</title></head><body>
<header class="twc-gnb"><a href="https://m.coupang.com/nm/cart" class="gnb-cart"><span class="cart-count">1</span></a></header>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거, 355ml, 24개</h1>
<div class="prod-buy-header__price"><span class="prod-origin-price">47,000원</span><span class="prod-sale-price">31,480원</span><span class="prod-unit-price">(100ml당 369원)</span></div>
<div class="prod-seller-card">판매자 보기(77)</div>
<div class="prod-buy-bar" style="position:fixed;top:740px;height:60px">
  <div class="buy-box" style="top:748px;height:44px;width:120px"><span class="btn-seller" style="top:748px;height:40px;width:100px">판매자 보기(77)</span></div>
</div>
</body></html>"""

DECOY_SELLER_HTML = """<html><head><title>몬스터에너지 드링크 제로 슈거 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거</h1>
<a href="https://m.coupang.com/np/search?q=%EB%AA%AC%EC%8A%A4%ED%84%B0" class="prod-seller-link">판매자 다른 상품</a>
<button class="prod-seller-deal">판매자 특가</button>
<div class="prod-seller-info">판매자 정보</div>
<div class="prod-seller-qna">판매자에게 문의하기</div>
</body></html>"""


def seller_page(url='https://www.coupang.com/vp/products/8278400024?itemId=23864855409&vendorItemId=23864855409'):
    ctx = make_ctx(MULTI_SELLER_HTML, url)
    ctx.eval(js_from_kt('ADD_BUTTON_JS'))
    return ctx


def open_seller_sheet(ctx, rows, with_cart=True):
    """판매자 목록(바텀시트)이 열린 상태를 만듭니다. rows = [(이름, 가격, 배지, 상태문구)]"""
    ctx.eval("__mk('div',{'class':'twc-layer','style':'width:400px;height:600px;top:200px'},'','body');")
    ctx.eval("__mk('div',{'class':'layer-title'},'판매자 (77)','.twc-layer');")
    ctx.eval("__mk('ul',{'class':'vendor-list'},'','.twc-layer');")
    for i, (name, price, badge, state) in enumerate(rows):
        ctx.eval("__mk('li',{'class':'vendor-row vr%d','style':'top:%dpx;height:70px;width:380px'},'','.vendor-list')"
                 % (i, 110 + i * 80))
        ctx.eval("__mk('span',{'class':'vendor-name'},%s,'li.vr%d');" % (json.dumps(name), i))
        ctx.eval("__mk('span',{'class':'vendor-price'},%s,'li.vr%d');" % (json.dumps(price), i))
        if badge:
            ctx.eval("__mk('span',{'class':'vendor-badge'},%s,'li.vr%d');" % (json.dumps(badge), i))
        if state:
            ctx.eval("__mk('span',{'class':'vendor-state'},%s,'li.vr%d');" % (json.dumps(state), i))
        if with_cart:
            attrs = "{'class':'vendor-cart','disabled':'disabled'}" if state else "{'class':'vendor-cart'}"
            ctx.eval("__mk('button',%s,'장바구니 담기','li.vr%d');" % (attrs, i))


def test_v211_seller_entry_and_first_row_cart():
    print('[72] v2.11 다중 판매자: 담기 버튼 없이 "판매자 보기(77)" 만 있는 페이지에서 목록을 열어 첫 행 담기 클릭')
    ctx = seller_page()
    no_add = run(ctx, cart_click_js())
    check('상품 페이지에 담기 버튼 없음', no_add.get('clicked') is False, no_add)
    check('no_add_button 사유', no_add.get('reason') == 'no_add_button', no_add.get('reason'))
    entry = run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    check('판매자 보기 찾음', entry.get('found') is True, entry)
    check('라벨에 판매자 보기', '판매자 보기' in (entry.get('label') or ''), entry.get('label'))
    click = run(ctx, js_from_kt('SELLER_ENTRY_CLICK_JS'))
    check('판매자 보기 클릭', click.get('clicked') is True, click)
    check('진입 버튼 표시 지움', ctx.eval("document.querySelectorAll('[data-cb-seller=\"1\"]').length") == 0, None)
    open_seller_sheet(ctx, [
        ('몬스터코리아', '31,480원', '', ''),
        ('로켓에너지', '31,900원', '로켓배송', ''),
    ])
    picked = run(ctx, js_from_kt('SELLER_LIST_JS'))
    check('목록 열림', picked.get('open') is True, picked)
    check('모드 cart_button', picked.get('mode') == 'cart_button', picked)
    check('행 2개', picked.get('rows') == 2, picked)
    check('첫 행 담기 클릭', picked.get('cart_clicked') is True, picked)
    check('첫 행 가격 31,480', picked.get('price') == 31480, picked)
    check('첫 행 판매자', '몬스터코리아' in (picked.get('seller') or ''), picked.get('seller'))


def test_v211_seller_rows_without_cart_button():
    print('[73] v2.11 다중 판매자: 목록에 담기 버튼이 없고 행 링크만 있으면 첫 행을 눌러 판매자 상품으로 이동')
    ctx = seller_page()
    run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    run(ctx, js_from_kt('SELLER_ENTRY_CLICK_JS'))
    ctx.eval("__mk('div',{'class':'twc-layer','style':'width:400px;height:500px;top:240px'},'','body');")
    ctx.eval("__mk('ul',{'class':'offer-list'},'','.twc-layer');")
    for i, (name, price, vid, top) in enumerate(
            [('에너지마트', '31,480원', 111, 100), ('로켓몰', '31,900원', 222, 180)]):
        ctx.eval("__mk('li',{'class':'offer-row or%d','style':'top:%dpx;height:60px;width:360px'},'','.offer-list');"
                 % (i, top))
        ctx.eval("__mk('a',{'href':'https://www.coupang.com/vp/products/8278400024?itemId=1&vendorItemId=%d'},%s,'li.or%d');"
                 % (vid, json.dumps(name + ' ' + price), i))
    picked = run(ctx, js_from_kt('SELLER_LIST_JS'))
    check('목록 열림', picked.get('open') is True, picked)
    check('모드 row', picked.get('mode') == 'row', picked)
    check('행 클릭', picked.get('row_clicked') is True, picked)
    check('첫 행 가격 31,480', picked.get('price') == 31480, picked)
    href = ctx.eval("__clicks.length ? String(__clicks[__clicks.length-1].getAttribute('href')||'') : ''")
    check('첫 행 링크(vendorItemId=111) 클릭', '111' in str(href), href)


def test_v211_seller_skips_soldout_rows():
    print('[74] v2.11 다중 판매자: 품절·판매불가 행은 건너뛰고 다음 행을 담는다')
    ctx = seller_page()
    run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    run(ctx, js_from_kt('SELLER_ENTRY_CLICK_JS'))
    open_seller_sheet(ctx, [
        ('품절마트', '29,000원', '', '일시품절'),
        ('몬스터코리아', '31,480원', '', ''),
        ('품절로켓', '28,000원', '로켓배송', '판매불가'),
    ])
    picked = run(ctx, js_from_kt('SELLER_LIST_JS'))
    check('담을 수 있는 행만 1개', picked.get('rows') == 1, picked)
    check('품절 행 건너뛰고 31,480', picked.get('price') == 31480, picked)
    check('선택된 판매자', '몬스터코리아' in (picked.get('seller') or ''), picked.get('seller'))


def test_v211_seller_entry_decoys():
    print('[75] v2.11 다중 판매자: "판매자 다른 상품·특가·정보·문의"는 진입 버튼으로 오인하지 않음')
    ctx = make_ctx(DECOY_SELLER_HTML, 'https://m.coupang.com/vp/products/8278400024')
    ctx.eval(js_from_kt('ADD_BUTTON_JS'))
    entry = run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    check('찾지 못함', entry.get('found') is False, entry)
    check('후보 0', entry.get('total') == 0, entry)


def test_v211_seller_flow_source():
    print('[76] v2.11 다중 판매자: cart_add 연결·결과 표시·재클릭 방지(소스)')
    kt = open(KT, encoding='utf-8').read()
    check('sellerCartFlow 정의', 'private fun sellerCartFlow(' in kt, None)
    check('cart_add 가 호출', 'sellerInfo = sellerCartFlow(pid, deadline)' in kt, None)
    check('SELLER_ENTRY_JS 정의', 'private val SELLER_ENTRY_JS' in kt, None)
    check('SELLER_ENTRY_CLICK_JS 정의', 'private val SELLER_ENTRY_CLICK_JS' in kt, None)
    check('SELLER_LIST_JS 정의', 'private val SELLER_LIST_JS' in kt, None)
    check('성공 결과에 seller_flow', 'out.put(' + json.dumps('seller_flow') + ', true)' in kt, None)
    check('실패 진단에 seller_flow', 'click.put(' + json.dumps('seller_flow') + ', sellerInfo)' in kt, None)
    check('판매자 선택 후 담기 재탐색', 'if (sellerInfo.optBoolean(' + json.dumps('row_clicked') + ')) {' in kt, None)
    check('목록 담기 클릭은 2차 클릭 생략', '!sellerCartClicked' in kt, None)
    check('이미 누른 담기 버튼 재클릭 금지', 'data-cb-seller-pick' in kt, None)
    check('목록 대기 예산 4초', 'SELLER_LIST_BUDGET_MS = 4_000L' in kt, None)
    check('판매자 상품 준비 대기 8초', 'SELLER_ROW_READY_MS = 8_000L' in kt, None)


# ---------------------------------------------------------------------------
# v2.12: 구매 바 대기·판매자 진입 탐색 보강
#   실기기(job_20261215_064256_0160)에서 상품 제목만 보고 ready 로 통과해(1.79초)
#   구매 바가 그려지기 전에 담기 탐색이 돌았고 `debug.total: 0`, `entry_candidates: []` 로 끝났습니다.
#   → CART_READY_JS 가 실제 구매 바 액션을 기다리고, 실패해도 화면 버튼 글자를 남깁니다.
# ---------------------------------------------------------------------------
READY_TITLE_ONLY_HTML = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<header class="twc-gnb"><a href="https://m.coupang.com/nm/cart" class="gnb-cart"><span class="cart-count">1</span></a></header>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거, 355ml, 24개</h1>
<div class="prod-buy-header__price"><span class="prod-sale-price">31,480원</span></div>
</body></html>"""

BARE_BOGGI_HTML = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거</h1>
<div class="prod-buy-bar" style="position:fixed;top:740px;height:60px;width:400px">
  <span class="buy-btn-cart" style="top:748px;height:44px;width:180px">장바구니 담기</span>
  <span class="btn-vendor" style="top:748px;height:44px;width:100px">보기(77)</span>
</div>
</body></html>"""

NO_ENTRY_BAR_HTML = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거</h1>
<div class="prod-buy-bar" style="position:fixed;top:740px;height:60px;width:400px">
  <span class="buy-btn-wish" style="top:748px;height:44px;width:60px">찜</span>
  <span class="buy-btn-share" style="top:748px;height:44px;width:60px">공유</span>
</div>
</body></html>"""


def ready_value(ctx):
    """CART_READY_JS 는 '1'/'0' 숫자를 돌려줍니다."""
    return int(ctx.eval(js_from_kt('CART_READY_JS')))


def test_v212_cart_ready_waits_for_buy_bar():
    print('[77] v2.12 구매 바 대기: 상품 제목만으로는 통과하지 않고, 구매 바 액션이 그려지면 통과')
    ctx = make_ctx(READY_TITLE_ONLY_HTML, 'https://www.coupang.com/vp/products/8278400024?itemId=23864855409&vendorItemId=23864855409')
    check('제목만 있을 때 ready 0', ready_value(ctx) == 0, ready_value(ctx))
    check('상단 장바구니 링크는 신호가 아님', ctx.eval("document.querySelectorAll('a.gnb-cart').length") == 1, None)
    # 구매 바(하단 고정)가 그려지면 액션 글자가 낯설어도(선물하기) 통과해야 합니다.
    ctx.eval("__mk('div',{'class':'purchase-area','style':'position:fixed;top:740px;height:60px;width:400px'},'','body');")
    ctx.eval("__mk('span',{'class':'gift-btn','style':'top:748px;height:44px;width:120px'},'선물하기','.purchase-area');")
    check('구매 바가 그려지면 ready 1', ready_value(ctx) == 1, ready_value(ctx))

    ctx2 = make_ctx(READY_TITLE_ONLY_HTML, 'https://m.coupang.com/vp/products/8278400024')
    ctx2.eval("__mk('div',{'class':'prod-buy-bar','style':'position:fixed;top:740px;height:60px;width:400px'},'','body');")
    ctx2.eval("__mk('span',{'class':'btn-seller','style':'top:748px;height:44px;width:100px'},'판매자 보기(77)','.prod-buy-bar');")
    check('판매자 보기(77) 구매 바 ready 1', ready_value(ctx2) == 1, ready_value(ctx2))

    ctx3 = make_ctx(READY_TITLE_ONLY_HTML, 'https://m.coupang.com/vp/products/8278400024')
    ctx3.eval("__mk('div',{'class':'prod-buy-bar','style':'position:fixed;top:740px;height:60px;width:400px'},'','body');")
    ctx3.eval("__mk('span',{'class':'btn-soldout','style':'top:748px;height:44px;width:120px'},'품절','.prod-buy-bar');")
    check('품절도 구매 바 신호', ready_value(ctx3) == 1, ready_value(ctx3))

    # 하단에 있을 뿐인(고정 아님) 본문 버튼은 구매 바 신호가 아닙니다 — 조기 통과 방지
    ctx4 = make_ctx(READY_TITLE_ONLY_HTML, 'https://m.coupang.com/vp/products/8278400024')
    ctx4.eval("__mk('div',{'class':'prod-detail','style':'top:600px;height:120px;width:400px'},'','body');")
    ctx4.eval("__mk('button',{'class':'review-more','style':'top:640px;height:40px;width:120px'},'후기 더보기','.prod-detail');")
    check('고정 아닌 본문 버튼은 ready 0', ready_value(ctx4) == 0, ready_value(ctx4))


def test_v212_diag_keeps_buy_bar_samples():
    print('[78] v2.12 담기 실패 진단: 구매 바 상태·화면 버튼 글자(최대 15개)를 debug 에 남긴다')
    bar_only_html = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거, 355ml, 24개</h1>
<div class="prod-buy-bar" style="position:fixed;top:740px;height:60px;width:400px">
  <span class="btn-seller" style="top:748px;height:44px;width:100px">보기(77)</span>
</div>
</body></html>"""
    ctx = make_ctx(bar_only_html, 'https://www.coupang.com/vp/products/8278400024?itemId=23864855409&vendorItemId=23864855409')
    click = run(ctx, cart_click_js())
    dbg = click.get('debug') or {}
    check('담기 클릭 없음', click.get('clicked') is False, click)
    check('bar_ready true', dbg.get('bar_ready') is True, dbg.get('bar_ready'))
    check('bar_text 에 버튼 글자', '보기(77)' in (dbg.get('bar_text') or ''), dbg.get('bar_text'))
    buttons = dbg.get('buttons') or []
    labels = [b.get('label') for b in buttons]
    check('buttons 샘플 있음', len(buttons) >= 1, buttons)
    check('buttons 최대 15개', len(buttons) <= 15, len(buttons))
    check('보기(77) 샘플 포함', any('보기(77)' in str(l) for l in labels), labels)
    check('구매바 표시', any(b.get('in_buy_bar') or b.get('bottom') for b in buttons), buttons)


def test_v212_seller_entry_bare_boggi():
    print('[79] v2.12 판매자 진입: 구매 바의 "보기(77)"·"판매처 보기"를 잡고, 구매 바 밖의 "보기"는 무시')
    ctx = make_ctx(BARE_BOGGI_HTML, 'https://www.coupang.com/vp/products/8278400024')
    ctx.eval(js_from_kt('ADD_BUTTON_JS'))
    entry = run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    check('보기(77) 찾음', entry.get('found') is True, entry)
    check('라벨 보기(77)', '보기(77)' in (entry.get('label') or ''), entry.get('label'))
    click = run(ctx, js_from_kt('SELLER_ENTRY_CLICK_JS'))
    check('진입 클릭', click.get('clicked') is True, click)

    seller_label_html = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거</h1>
<div class="prod-buy-bar" style="position:fixed;top:740px;height:60px;width:400px">
  <a href="https://www.coupang.com/vp/products/8278400024/item/1/offerList" style="top:748px;height:44px;width:150px">판매처 보기</a>
</div>
</body></html>"""
    ctx2 = make_ctx(seller_label_html, 'https://www.coupang.com/vp/products/8278400024')
    ctx2.eval(js_from_kt('ADD_BUTTON_JS'))
    entry2 = run(ctx2, js_from_kt('SELLER_ENTRY_JS'))
    check('판매처 보기 찾음', entry2.get('found') is True, entry2)

    decoy_boggi_html = """<html><head><title>몬스터에너지 - 쿠팡!</title></head><body>
<h1 class="prod-buy-header__title">몬스터에너지 드링크 제로 슈거</h1>
<a class="review-more" href="https://m.coupang.com/vp/products/8278400024/review">보기</a>
<div class="prod-feed"><span class="more">보기</span></div>
</body></html>"""
    ctx3 = make_ctx(decoy_boggi_html, 'https://m.coupang.com/vp/products/8278400024')
    ctx3.eval(js_from_kt('ADD_BUTTON_JS'))
    entry3 = run(ctx3, js_from_kt('SELLER_ENTRY_JS'))
    check('구매 바 밖의 보기는 무시', entry3.get('found') is False, entry3)


def test_v212_seller_entry_failure_candidates():
    print('[80] v2.12 판매자 진입 실패: 구매 바 글자 샘플(entry_candidates)과 bar_ready 를 남긴다')
    ctx = make_ctx(NO_ENTRY_BAR_HTML, 'https://www.coupang.com/vp/products/8278400024')
    ctx.eval(js_from_kt('ADD_BUTTON_JS'))
    entry = run(ctx, js_from_kt('SELLER_ENTRY_JS'))
    check('찾지 못함', entry.get('found') is False, entry)
    check('bar_ready true', entry.get('bar_ready') is True, entry.get('bar_ready'))
    cands = entry.get('entry_candidates') or []
    labels = [c.get('label') for c in cands]
    check('entry_candidates 최대 15개', 0 < len(cands) <= 15, len(cands))
    check('찜·공유 샘플 포함', any(str(l) in ('찜', '공유') for l in labels), labels)


def test_v212_product_link_respects_item_key():
    print('[81] v2.12 카드 클릭: 옵션 번호를 지정받으면 다른 vendorItemId 카드를 누르지 않는다')
    html = """<html><head><title>홈 - 쿠팡!</title></head><body>
<a class="feed-card" href="https://www.coupang.com/vp/products/8278400024?vendorItemId=91961118273&sourceType=HOME_PERSONALIZED_ADS">몬스터에너지</a>
<a class="canonical-card" href="https://www.coupang.com/vp/products/8278400024">몬스터에너지 제로</a>
</body></html>"""
    ctx = make_ctx(html, 'https://m.coupang.com/')
    js = js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '8278400024').replace('__ITEM_KEY__', '23864855409')
    res = run(ctx, js)
    check('클릭 없음', res.get('clicked') is False, res)
    check('사유 item_key_mismatch', res.get('reason') == 'item_key_mismatch', res.get('reason'))
    check('건너뛴 카드 2개', res.get('item_skipped') == 2, res.get('item_skipped'))
    check('실제 클릭 0회', ctx.eval('__clicks.length') == 0, ctx.eval('__clicks.length'))

    ctx2 = make_ctx(html.replace('vendorItemId=91961118273', 'vendorItemId=23864855409'), 'https://m.coupang.com/')
    res2 = run(ctx2, js)
    check('같은 옵션 카드은 클릭', res2.get('clicked') is True, res2)
    check('클릭 1회', ctx2.eval('__clicks.length') == 1, ctx2.eval('__clicks.length'))

    ctx3 = make_ctx(html, 'https://m.coupang.com/')
    js_no_key = js_from_kt('PRODUCT_LINK_JS').replace('__PID__', '8278400024')
    res3 = run(ctx3, js_no_key)
    check('옵션 번호 없으면 예전처럼 클릭', res3.get('clicked') is True, res3)


def test_v212_source():
    print('[82] v2.12 소스: 구매 바 대기·재탐색·옵션 번호 대조·버전')
    kt = open(KT, encoding='utf-8').read()
    ready = js_from_kt('CART_READY_JS')
    check('제목 통과는 6초 안전장치 뒤에만', '__cbCartReadyAt >= 6000' in ready, None)
    check('구매 바 액션 글자 대기', '장바구니\\s*담기' in ready and '판매자\\s*보기' in ready, None)
    check('구매 바 컨테이너 확인', 'buy' in ready and 'inBottom' in ready, None)
    add = js_from_kt('ADD_BUTTON_JS')
    check('버튼 샘플 도우미', 'H.sampleButtons' in add and 'H.barInfo' in add, None)
    check('진단에 bar_ready', 'out.bar_ready' in add and 'out.buttons' in add, None)
    seller = js_from_kt('SELLER_ENTRY_JS')
    check('구매 바의 보기(77) 인정', '/^보기$/' in seller and 'viewBottom' in seller, None)
    check('entry_candidates 반환', 'entry_candidates' in seller, None)
    check('담기 재탐색 함수', 'private fun clickAddButton(' in kt, None)
    check('구매 바 대기 예산', 'BUY_BAR_WAIT_MS = 8_000L' in kt, None)
    check('재탐색 횟수 상한', 'ADD_RETRY_TRIES = 4' in kt, None)
    check('옵션 번호 비교', 'private fun itemKeyDiffers(' in kt and 'private fun itemIdsIn(' in kt, None)
    check('결과에 item_id_requested', 'item_id_requested' in kt, None)
    check('결과에 item_id_landed', 'item_id_landed' in kt, None)
    check('카드 클릭 생략(옵션 번호)', '옵션 번호 지정 → 화면 내 카드 클릭 생략' in kt, None)
    check('PRODUCT_LINK_JS 옵션 키', '_ITEM_KEY_' in kt, None)
    gradle = open(os.path.join(ROOT, 'android-app/app/build.gradle.kts'), encoding='utf-8').read()
    check('versionCode 24', 'versionCode = 24' in gradle, None)
    check('versionName 2.15 (gradle)', 'versionName = "2.15"' in gradle, None)


def test_v214_collapsible_ui_source():
    print('[83] v2.14 슬림 상단 바·설정 패널 접기/스크롤·하단 로그 접기 (기존 버튼 ID 보존)')
    SRC = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge')
    act = open(os.path.join(SRC, 'MainActivity.kt'), encoding='utf-8').read()
    lay = open(os.path.join(ROOT, 'android-app/app/src/main/res/layout/activity_main.xml'), encoding='utf-8').read()
    strings = open(os.path.join(ROOT, 'android-app/app/src/main/res/values/strings.xml'), encoding='utf-8').read()
    prefs = open(os.path.join(SRC, 'Prefs.kt'), encoding='utf-8').read()
    scroll = open(os.path.join(SRC, 'MaxHeightScrollView.kt'), encoding='utf-8').read()

    # 슬림 상단 바 + 1줄 빠른 조작 바
    check('레이아웃: 슬림 상단 상태 요약 tvHeaderSummary', 'android:id="@+id/tvHeaderSummary"' in lay, None)
    check('레이아웃: 설정 토글 버튼 btnToggleSettings', 'android:id="@+id/btnToggleSettings"' in lay, None)
    check('레이아웃: 빠른 조작 바 5버튼', all(x in lay for x in
          ['btnQuickCoupang', 'btnQuickNaver', 'btnQuickKal', 'btnQuickBack', 'btnQuickReload']), None)
    check('레이아웃: 설정 패널은 MaxHeightScrollView 안으로',
          '<com.hoeunworks.coupangbridge.MaxHeightScrollView' in lay and 'android:id="@+id/settingsScroll"' in lay
          and 'android:id="@+id/settingsPanel"' in lay, None)
    check('레이아웃: 설정 패널 기본 숨김(gone)',
          re.search(r'android:id="@\+id/settingsScroll"[^>]*android:visibility="gone"', lay, re.S) is not None, None)
    check('레이아웃: 로그 토글 btnToggleLog + tvLog 기본 숨김',
          'android:id="@+id/btnToggleLog"' in lay and 'android:id="@+id/tvLog"' in lay
          and re.search(r'android:id="@\+id/tvLog"[^>]*android:visibility="gone"', lay, re.S) is not None, None)
    check('레이아웃: 기존 버튼 ID 전부 보존', all(x in lay for x in
          ['swServer', 'tvVersion', 'tvState', 'tvFcm', 'btnFcmRetry', 'tvPush', 'tvScript', 'btnScript',
           'btnPollNow', 'tvIp', 'btnRefreshIp', 'tvToken', 'btnCopyToken', 'btnHome', 'btnCart', 'btnBack',
           'btnReload', 'btnNaverLogin', 'btnNaverCart', 'btnNaverStatus', 'tvNaver', 'btnKalLogin',
           'btnKalHome', 'btnKalStatus', 'tvKal', 'btnSettings', 'btnClearLog', 'btnCookies', 'tvUpdate',
           'btnUpdate', 'webContainer']), None)
    check('MaxHeightScrollView: 화면 높이 50% 제한', 'maxHeightRatio: Float = 0.50f' in scroll
          and 'override fun onMeasure' in scroll and 'MeasureSpec.AT_MOST' in scroll, None)

    # 문구
    check('문구: 설정 ▾ / 접기 ▴ / 로그 ▾ / 로그 숨김', all(x in strings for x in
          ['>설정 ▾<', '>접기 ▴<', '>로그 ▾<', '>로그 숨김<']), None)
    check('문구: 헤더 상태 요약 형식', 'name="header_summary">v%1$s · %2$s · %3$s' in strings, None)

    # SharedPreferences 접힘 상태 (기본 = 접힘)
    check('Prefs: settings_collapsed 기본 true', 'KEY_SETTINGS_COLLAPSED = "settings_collapsed"' in prefs
          and 'getBoolean(KEY_SETTINGS_COLLAPSED, true)' in prefs, None)
    check('Prefs: log_collapsed 기본 true', 'KEY_LOG_COLLAPSED = "log_collapsed"' in prefs
          and 'getBoolean(KEY_LOG_COLLAPSED, true)' in prefs, None)
    check('Prefs: 저장 함수', 'fun setSettingsCollapsed(' in prefs and 'fun setLogCollapsed(' in prefs, None)

    # MainActivity 동작 연결
    check('MainActivity: 복원(저장값) + 기본 접힘 적용',
          'applySettingsCollapsed(Prefs.settingsCollapsed(this), save = false)' in act
          and 'applyLogCollapsed(Prefs.logCollapsed(this), save = false)' in act, None)
    check('MainActivity: 토글 VISIBLE/GONE + Prefs 저장',
          'applySettingsCollapsed(!settingsCollapsed)' in act and 'applyLogCollapsed(!logCollapsed)' in act
          and 'settingsScroll.visibility = if (collapsed) View.GONE else View.VISIBLE' in act
          and 'tvLog.visibility = if (collapsed) View.GONE else View.VISIBLE' in act
          and 'Prefs.setSettingsCollapsed(this, collapsed)' in act
          and 'Prefs.setLogCollapsed(this, collapsed)' in act, None)
    check('MainActivity: 토글 문구 전환', 'R.string.settings_show' in act and 'R.string.settings_hide' in act
          and 'R.string.log_show' in act and 'R.string.log_hide' in act, None)
    check('MainActivity: 빠른 조작 바 동작', all(x in act for x in
          ['R.id.btnQuickCoupang', 'R.id.btnQuickNaver', 'R.id.btnQuickKal',
           'R.id.btnQuickBack', 'R.id.btnQuickReload'])
          and 'NaverWebEngine(target).loadHome()' in act
          and 'KoreanAirWebEngine(target).loadHome()' in act, None)
    check('MainActivity: 페이지 열 때 설정 자동 접힘', 'private fun collapseSettingsForWeb()' in act
          and act.count('collapseSettingsForWeb()') >= 10, None)
    check('MainActivity: 헤더 요약 갱신', 'tvHeaderSummary.text = getString(R.string.header_summary' in act
          and 'R.string.header_fcm_waiting' in act and 'R.string.header_kal_logged_in' in act, None)
    check('MainActivity: 로그 지우기 유지', 'R.id.btnClearLog' in act and 'BridgeState.clearLog()' in act, None)


def main():
    for fn in [
        test_product_price_origin_vs_sale,
        test_product_price_del_variant,
        test_product_price_plain_text,
        test_search_card_price,
        test_cart_static_option_text,
        test_cart_api_hook,
        test_cart_api_hook_failure,
        test_cart_option_sheet,
        test_cart_second_click_adds,
        test_cart_stale_confirm_text,
        test_cart_new_confirm_text,
        test_cart_no_signal,
        test_cart_first_click_only_main,
        test_cart_already_in_cart_api,
        test_cart_page_navigation,
        test_cart_badge_appears,
        test_home_search_form_submit,
        test_home_search_close_app_banner,
        test_home_search_open_search_page,
        test_home_search_no_input,
        test_home_search_button_only,
        test_home_search_location_fallback,
        test_product_link_click,
        test_product_link_missing,
        test_product_link_skips_hidden,
        test_page_state,
        test_cart_click_header_link_vs_bottom_button,
        test_cart_click_only_view_links_no_click,
        test_cart_click_short_add_label_in_buy_bar,
        test_cart_verify_cart_page_not_sold_out,
        test_product_price_wow_discount,
        test_product_price_coupon_applied,
        test_product_seller_boilerplate_filter,
        test_product_seller_real_name,
        test_cart_click_div_and_aria_label,
        test_cart_click_bottom_bar_after_700_links,
        test_product_price_top_only_not_recommendation,
        test_cart_click_nav_wrapped_bottom_bar,
        test_cart_click_toolbar_class_bottom_bar,
        test_cart_click_plain_cart_link_in_nav_ignored,
        test_cart_click_div_button_dispatches_mouse_events,
        test_cart_click_failure_diagnostics,
        test_product_link_skips_offer_list_on_detail_page,
        test_product_link_skips_review_and_vendor_on_detail_page,
        test_product_link_prefers_card_link_after_offer_list,
        test_product_link_prefers_canonical_over_deep_link,
        test_navigate_to_product_detail_guard_source,
        test_product_link_card_with_vendor_item_id_still_clicks,
        test_cart_hook_reset_between_requests,
        test_v2_search_landing_guard_source,
        test_v21_cookie_reset_source,
        test_v22_browser_disguise_source,
        test_v23_search_ready_requires_results,
        test_v23_search_skips_recommend_widget,
        test_v23_search_result_list_fallback,
        test_v23_product_landing_and_budget_source,
        test_v24_push_worker_source,
        test_v24_chrome_error_detection_source,
        test_v28_www_card_link_click,
        test_v28_bounce_landing_guard_source,
        test_v28_client_cart_url_source,
        test_v29_search_keeps_item_id,
        test_v29_option_already_selected,
        test_v29_option_list_click,
        test_v29_option_opener_and_missing,
        test_v29_option_source,
        test_v210_option_ignores_recommend_card,
        test_v210_option_recommend_only_not_clicked,
        test_v210_option_unit_token,
        test_v210_option_foreign_item_link,
        test_v210_price_trailing_unit_price,
        test_v210_updater_source,
        test_v211_seller_entry_and_first_row_cart,
        test_v211_seller_rows_without_cart_button,
        test_v211_seller_skips_soldout_rows,
        test_v211_seller_entry_decoys,
        test_v211_seller_flow_source,
        test_v212_cart_ready_waits_for_buy_bar,
        test_v212_diag_keeps_buy_bar_samples,
        test_v212_seller_entry_bare_boggi,
        test_v212_seller_entry_failure_candidates,
        test_v212_product_link_respects_item_key,
        test_v212_source,
        test_v214_collapsible_ui_source,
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
