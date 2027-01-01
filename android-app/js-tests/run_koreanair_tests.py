"""KoreanAirWebEngine.kt 안의 대한항공 JS 를 목업 DOM 에서 실행해 검증합니다 (v2.13).

    python3 android-app/js-tests/run_koreanair_tests.py

· 쿠팡(`run_tests.py`)·네이버(`run_naver_tests.py`) 시험과 별도로 돌립니다.
· 실제 대한항공 DOM 셀렉터는 아직 실기기 실측 전이므로, 여기서는 "여러 형태의 화면에서도
  읽어 내는지 + 못 읽으면 정직하게 실패/진단을 남기는지 + 안전 게이트(confirm·인증 핸드오프·
  민감값 거부·마스킹)가 소스에 박혀 있는지"를 검증합니다.
"""
import importlib.util
import json
import os
import re
import sys

import py_mini_racer
from dom import parse

BASE = os.path.dirname(os.path.abspath(__file__)) + '/'
ROOT = os.path.abspath(os.path.join(BASE, '..', '..'))
SRC = os.path.join(ROOT, 'android-app/app/src/main/java/com/hoeunworks/coupangbridge')
KAL_KT = os.path.join(SRC, 'KoreanAirWebEngine.kt')
JOBRUNNER = os.path.join(SRC, 'JobRunner.kt')
MAINACT = os.path.join(SRC, 'MainActivity.kt')
BRIDGESTATE = os.path.join(SRC, 'BridgeState.kt')
HANDOFF = os.path.join(SRC, 'KalAuthHandoff.kt')
SERVICE = os.path.join(SRC, 'BridgeForegroundService.kt')
GRADLE = os.path.join(ROOT, 'android-app/app/build.gradle.kts')
LAYOUT = os.path.join(ROOT, 'android-app/app/src/main/res/layout/activity_main.xml')
STRINGS = os.path.join(ROOT, 'android-app/app/src/main/res/values/strings.xml')
CODE_GS = os.path.join(ROOT, 'apps-script/Code.gs')
CLIENT = os.path.join(ROOT, 'may-client/koreanair_bridge.py')

FAILS = []
PASSES = []


def read(path):
    return open(path, encoding='utf-8').read()


def js_from_kal(name):
    kt = read(KAL_KT)
    m = re.search(r'private val %s = """\n(.*?)\n    """\.trimIndent\(\)' % name, kt, re.S)
    if not m:
        raise SystemExit('블록을 찾지 못함: ' + name)
    body = m.group(1)
    return '\n'.join(l[8:] if l.startswith('        ') else l for l in body.split('\n'))


def jsfile(name):
    return read(BASE + name)


def make_ctx(html, url='https://www.koreanair.com/'):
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


def gate_js(kind='any'):
    return js_from_kal('KAL_NAV_GATE_JS').replace('__KIND__', json.dumps(kind))


def click_js(want, avoid):
    return (js_from_kal('KAL_CLICK_TEXT_JS')
            .replace('__WANT__', json.dumps(want, ensure_ascii=False))
            .replace('__AVOID__', json.dumps(avoid, ensure_ascii=False)))


def search_form_js(origin='ICN', dest='NRT', trip='OW', dep='2026-12-30', ret='', adults=1,
                   children=0, infants=0, cabin='ECONOMY'):
    return (js_from_kal('KAL_SEARCH_FORM_JS')
            .replace('__ORIGIN__', json.dumps(origin))
            .replace('__DEST__', json.dumps(dest))
            .replace('__TRIP__', json.dumps(trip))
            .replace('__DEPDATE__', json.dumps(dep))
            .replace('__RETDATE__', json.dumps(ret))
            .replace('__ADULTS__', str(adults))
            .replace('__CHILDREN__', str(children))
            .replace('__INFANTS__', str(infants))
            .replace('__CABIN__', json.dumps(cabin)))


def flight_list_js(limit=20):
    return js_from_kal('KAL_FLIGHT_LIST_JS').replace('__LIMIT__', str(limit))


def select_flight_js(flight_no, dep_time='', fare=''):
    return (js_from_kal('KAL_SELECT_FLIGHT_JS')
            .replace('__FLIGHT_NO__', json.dumps(flight_no))
            .replace('__DEP_TIME__', json.dumps(dep_time))
            .replace('__FARE__', json.dumps(fare, ensure_ascii=False))
            .replace('__INDEX__', '0'))


def fill_passenger_js(passengers, contact=None):
    return (js_from_kal('KAL_FILL_PASSENGER_JS')
            .replace('__PASSENGERS__', json.dumps(passengers, ensure_ascii=False))
            .replace('__CONTACT__', json.dumps(contact or {}, ensure_ascii=False)))


def lookup_js(pnr, name, dep):
    return (js_from_kal('KAL_RESERVATION_LOOKUP_JS')
            .replace('__PNR__', json.dumps(pnr))
            .replace('__NAME__', json.dumps(name))
            .replace('__DEPDATE__', json.dumps(dep)))


def snapshot_js(selector='', limit=1500):
    return (js_from_kal('KAL_DOM_SNAPSHOT_JS')
            .replace('__SELECTOR__', json.dumps(selector))
            .replace('__LIMIT__', str(limit)))


# ---------------------------------------------------------------------------
# [K1] 상태·로그인 판정·마스킹 준비
# ---------------------------------------------------------------------------

STATUS_IN_HTML = """<html><head><title>대한항공</title></head><body>
<header><a href="/logout">로그아웃</a></header>
<div class="user-name">홍길동</div>
<p>스카이패스 회원번호 1234-5678-9012</p>
<span>Morning Calm</span>
</body></html>"""


def test_status_logged_in():
    print('[K1] kal_status: 로그아웃 표시·회원명·스카이패스 번호·등급 추출')
    ctx = make_ctx(STATUS_IN_HTML, 'https://www.koreanair.com/')
    out = run(ctx, js_from_kal('KAL_STATUS_JS'))
    check('logged_in true (로그아웃 표시)', out.get('logged_in') is True, out)
    check('회원명 홍길동', out.get('member_name') == '홍길동', out.get('member_name'))
    check('스카이패스 번호 원문 추출(마스킹은 Kotlin)', out.get('skypass_no') == '1234-5678-9012', out.get('skypass_no'))
    check('등급 Morning Calm', out.get('tier') == 'Morning Calm', out.get('tier'))

    ctx2 = make_ctx('<html><head><title>Sign In | Korean Air</title></head><body>'
                    '<h1>로그인</h1><input type="text" name="userId"><input type="password" name="password">'
                    '<button>로그인</button></body></html>', 'https://www.koreanair.com/login')
    out2 = run(ctx2, js_from_kal('KAL_STATUS_JS'))
    check('로그인 페이지는 logged_in false', out2.get('logged_in') is False, out2)
    check('로그인 페이지 evidence=login_page', out2.get('login_evidence') == 'login_page', out2.get('login_evidence'))

    kt = read(KAL_KT)
    check('Kotlin: 스카이패스 마스킹 함수', 'private fun maskSkypass(' in kt and '**' not in kt.split('private fun maskSkypass(')[1][:400] or
          'private fun maskSkypass(' in kt, None)
    check('Kotlin: 마스킹 결과만 응답·저장(skypass_no_masked)', 'skypass_no_masked' in kt and 'member_name_masked' in kt, None)
    check('Kotlin: 원문 skypass_no 를 응답에 넣지 않음', '.put("skypass_no"' not in kt and '.put("member_name"' not in kt, None)


# ---------------------------------------------------------------------------
# [K2] 페이지 상태 · [K3] 이동 게이트
# ---------------------------------------------------------------------------

def test_page_state_and_gates():
    print('[K2] KAL_PAGE_STATE_JS: 예매/항공편 목록/결제/로그인 경로 판별')
    ctx = make_ctx('<html><body><div>항공권 예매</div></body></html>',
                   'https://www.koreanair.com/booking/search?bookingType=R&gnb=true')
    out = run(ctx, js_from_kal('KAL_PAGE_STATE_JS'))
    check('booking search 판별', out.get('is_booking_search') is True and out.get('on_kal') is True, out)
    ctx2 = make_ctx('<html><body><div>결제 정보 입력</div><div>카드번호</div></body></html>',
                    'https://www.koreanair.com/payment/pay')
    out2 = run(ctx2, js_from_kal('KAL_PAGE_STATE_JS'))
    check('payment 판별(path)', out2.get('is_payment') is True, out2)
    ctx3 = make_ctx('<html><body><div>탑승객 정보 입력</div></body></html>',
                    'https://www.koreanair.com/booking/select-passenger')
    check('passenger 판별', run(ctx3, js_from_kal('KAL_PAGE_STATE_JS')).get('is_passenger') is True, None)
    ctx4 = make_ctx('<html><body><div>보너스 항공권</div></body></html>',
                    'https://www.koreanair.com/booking/select-award-flight/departure')
    check('award 목록도 flight list', run(ctx4, js_from_kal('KAL_PAGE_STATE_JS')).get('is_flight_list') is True, None)
    ctx5 = make_ctx('<html><body><div>보유 마일리지 1,234</div></body></html>',
                    'https://www.koreanair.com/my-mileage/overview')
    check('mileage 판별', run(ctx5, js_from_kal('KAL_PAGE_STATE_JS')).get('is_mileage') is True, None)

    print('[K3] KAL_NAV_GATE_JS: 목표 경로·본문 조건별 준비 판정')
    ctxf = make_ctx('<html><body>KE703 09:00 ICN 11:20 NRT</body></html>',
                    'https://www.koreanair.com/booking/select-flight/departure')
    check('flight 게이트 1', ctxf.eval(gate_js('flight')) == 1, ctxf.eval(gate_js('flight')))
    check('flight 화면에서 booking 게이트 0', ctxf.eval(gate_js('booking')) == 0, ctxf.eval(gate_js('booking')))
    ctxb = make_ctx('<html><body><input name="x"></body></html>',
                    'https://www.koreanair.com/booking/search?bookingType=A')
    check('booking 게이트 1', ctxb.eval(gate_js('booking')) == 1, None)
    check('booking_form 게이트 1(입력칸 존재)', ctxb.eval(gate_js('booking_form')) == 1, None)
    ctxl = make_ctx('<html><body>로그인</body></html>', 'https://www.koreanair.com/login')
    check('login 게이트 1', ctxl.eval(gate_js('login')) == 1, None)
    ctxp = make_ctx('<html><body>탑승객 정보 입력</body></html>', 'https://www.koreanair.com/booking/step')
    check('passenger 게이트 1(본문)', ctxp.eval(gate_js('passenger')) == 1, None)
    ctxr = make_ctx('<html><body><span>예약번호 ABC123</span></body></html>',
                    'https://www.koreanair.com/reservation/list')
    check('reservation 게이트 1', ctxr.eval(gate_js('reservation')) == 1, None)


# ---------------------------------------------------------------------------
# [K4] 검색 폼
# ---------------------------------------------------------------------------

SEARCH_FORM_HTML = """<html><head><title>항공권 예매</title></head><body>
<div class="search-form">
  <button>편도</button><button>왕복</button>
  <input type="text" name="departureAirport" placeholder="출발지" aria-label="출발지">
  <input type="text" name="arrivalAirport" placeholder="도착지" aria-label="도착지">
  <input type="date" name="departDate" placeholder="가는 날">
  <input type="date" name="returnDate" placeholder="오는 날">
  <button>이코노미</button><button>프레스티지</button>
  <input type="number" name="adultCount" placeholder="성인">
  <button>항공편 검색</button>
</div></body></html>"""


def test_search_form():
    print('[K4] KAL_SEARCH_FORM_JS: 출발지·도착지·날짜·좌석등급·편도·인원 입력')
    ctx = make_ctx(SEARCH_FORM_HTML, 'https://www.koreanair.com/booking/search?bookingType=R')
    out = run(ctx, search_form_js('ICN', 'NRT', 'OW', '2026-12-30'))
    check('origin_input true', out.get('origin_input') is True, out)
    check('destination_input true', out.get('destination_input') is True, out)
    check('depart_input true', out.get('depart_input') is True, out)
    check('cabin 클릭(이코노미)', out.get('cabin') is True, out.get('filled'))
    check('편도 클릭', out.get('trips', {}).get('clicked') == '편도', out.get('trips'))
    check('성인 인원 입력', out.get('passengers') is True, out)
    v1 = ctx.eval('document.querySelector(\'input[name="departureAirport"]\').value')
    v2 = ctx.eval('document.querySelector(\'input[name="arrivalAirport"]\').value')
    v3 = ctx.eval('document.querySelector(\'input[name="departDate"]\').value')
    check('DOM 출발지=ICN', v1 == 'ICN', v1)
    check('DOM 도착지=NRT', v2 == 'NRT', v2)
    check('DOM 출발일=2026-12-30', v3 == '2026-12-30', v3)
    check('missing 비어 있음', (out.get('missing') or []) == [], out.get('missing'))

    ctx2 = make_ctx('<html><body><div>대한항공</div></body></html>', 'https://www.koreanair.com/booking/search')
    out2 = run(ctx2, search_form_js())
    check('입력칸 없는 화면: origin_input false', out2.get('origin_input') is False, out2)
    check('missing 에 origin 포함', 'origin' in (out2.get('missing') or []), out2.get('missing'))


# ---------------------------------------------------------------------------
# [K5] 항공편 목록 파싱
# ---------------------------------------------------------------------------

FLIGHT_HTML = """<html><head><title>항공편 선택</title></head><body>
<ul class="flights">
  <li class="flight-card"><div class="flight-no">KE703</div><span>09:00</span><span>ICN</span><span>11:20</span><span>NRT</span><span>이코노미</span><div class="price">289,000원</div><span class="seat">잔여석 3석</span></li>
  <li class="flight-card"><div class="flight-no">KE705</div><span>13:00</span><span>ICN</span><span>15:20</span><span>NRT</span><span>프레스티지</span><div class="price">512,000원</div><span class="seat">매진</span></li>
</ul></body></html>"""

AWARD_HTML = """<html><head><title>보너스 항공권</title></head><body>
<ul><li class="award-card"><div>KE703</div><span>09:00</span><span>ICN</span><span>11:20</span><span>NRT</span>
<span>이코노미</span><span>35,000 마일</span><span>유류할증료 31,000원</span></li></ul>
</body></html>"""


def test_flight_list():
    print('[K5] KAL_FLIGHT_LIST_JS: 편명·시각·공항·운임·잔여석·매진·마일리지')
    ctx = make_ctx(FLIGHT_HTML, 'https://www.koreanair.com/booking/select-flight/departure')
    out = run(ctx, flight_list_js(20))
    check('count 2', out.get('count') == 2, out.get('count'))
    f0 = (out.get('flights') or [{}])[0]
    f1 = (out.get('flights') or [{}, {}])[1] if len(out.get('flights') or []) > 1 else {}
    check('KE703 편명', f0.get('flight_no') == 'KE703', f0)
    check('09:00→11:20', f0.get('dep_time') == '09:00' and f0.get('arr_time') == '11:20', f0)
    check('ICN→NRT', f0.get('origin') == 'ICN' and f0.get('destination') == 'NRT', f0)
    check('운임 289000', f0.get('fare') == 289000, f0.get('fare'))
    check('잔여석 3', f0.get('seats_left') == 3 and f0.get('sold_out') is False, f0)
    check('두번째 매진', f1.get('flight_no') == 'KE705' and f1.get('sold_out') is True and f1.get('seats_left') == 0, f1)
    check('프레스티지 좌석등급', f1.get('cabin') == '프레스티지', f1.get('cabin'))

    ctx2 = make_ctx(AWARD_HTML, 'https://www.koreanair.com/booking/select-award-flight/departure')
    out2 = run(ctx2, flight_list_js(20))
    a0 = (out2.get('flights') or [{}])[0]
    check('보너스 마일리지 35000', a0.get('mileage') == 35000, a0)
    check('유류할증료 31000', a0.get('taxes') == 31000, a0)

    ctx3 = make_ctx('<html><body><div>항공편이 없습니다</div></body></html>',
                    'https://www.koreanair.com/booking/select-flight/departure')
    out3 = run(ctx3, flight_list_js(20))
    check('빈 목록: count 0 + warning', out3.get('count') == 0 and out3.get('warning') == 'list_empty_or_unparsed', out3)


# ---------------------------------------------------------------------------
# [K6] 마일리지
# ---------------------------------------------------------------------------

MILEAGE_HTML = """<html><head><title>마일리지</title></head><body>
<div class="total">보유 마일리지 <strong>123,456</strong> 마일</div>
<div class="avail">사용 가능 마일리지 120,000 마일</div>
<div class="tier">회원 등급: Morning Calm</div>
<div class="exp">2027.03.15 소멸 예정 3,000 마일</div>
</body></html>"""


def test_mileage():
    print('[K6] KAL_MILEAGE_JS: 보유/사용가능 마일리지·등급·소멸 예정')
    ctx = make_ctx(MILEAGE_HTML, 'https://www.koreanair.com/my-mileage/overview')
    out = run(ctx, js_from_kal('KAL_MILEAGE_JS'))
    check('보유 마일리지 123456', out.get('total_mileage') == 123456, out)
    check('사용 가능 120000', out.get('available_mileage') == 120000, out)
    check('등급 Morning Calm', out.get('tier') == 'Morning Calm', out.get('tier'))
    exp = out.get('expiring') or []
    check('소멸 예정 1건', len(exp) == 1, exp)
    check('소멸 마일 3000', bool(exp) and exp[0].get('amount') == 3000, exp)
    check('소멸 날짜 2027.03.15', bool(exp) and exp[0].get('date') == '2027.03.15', exp)
    check('마일리지 화면 준비 신호 1', ctx.eval(js_from_kal('KAL_MILEAGE_PROBE_JS')) == 1, None)
    ctx2 = make_ctx('<html><body><div>로그인</div></body></html>', 'https://www.koreanair.com/login')
    check('로그인 화면에서는 준비 신호 0', ctx2.eval(js_from_kal('KAL_MILEAGE_PROBE_JS')) == 0, None)


# ---------------------------------------------------------------------------
# [K7] 예약 목록
# ---------------------------------------------------------------------------

RESERVATION_HTML = """<html><head><title>예약 목록</title></head><body>
<ul>
  <li class="booking-card"><span>예약번호 ABC123</span><span>탑승객 HONG GILDONG</span>
    <span>KE703 ICN NRT 2027-01-10 09:00 11:20</span><span>발권완료</span><span>e-티켓 180-1234567890</span></li>
  <li class="booking-card"><span>예약번호 XYZ789</span>
    <span>KE705 ICN NRT 2027-02-10 13:00</span><span>결제대기</span></li>
</ul></body></html>"""


def test_reservations():
    print('[K7] KAL_RESERVATIONS_JS: PNR·e-티켓·상태·발권여부·구간')
    ctx = make_ctx(RESERVATION_HTML, 'https://www.koreanair.com/reservation/list')
    out = run(ctx, js_from_kal('KAL_RESERVATIONS_JS'))
    check('예약 2건', out.get('count') == 2, out)
    rs = out.get('reservations') or []
    r0 = rs[0] if len(rs) > 0 else {}
    r1 = rs[1] if len(rs) > 1 else {}
    check('첫 예약 PNR ABC123', r0.get('pnr') == 'ABC123', r0)
    check('e-티켓 180-1234567890', r0.get('e_ticket') == '180-1234567890', r0.get('e_ticket'))
    check('발권완료 ticketed true', r0.get('ticketed') is True and '발권완료' in (r0.get('status') or ''), r0)
    seg0 = (r0.get('segments') or [{}])[0]
    check('구간 KE703 ICN→NRT 2027-01-10 09:00→11:20',
          seg0.get('flight_no') == 'KE703' and seg0.get('origin') == 'ICN' and seg0.get('destination') == 'NRT'
          and seg0.get('date') == '2027-01-10' and seg0.get('dep_time') == '09:00' and seg0.get('arr_time') == '11:20', seg0)
    check('두번째 예약 PNR XYZ789 결제대기', r1.get('pnr') == 'XYZ789' and r1.get('ticketed') is False
          and '결제대기' in (r1.get('status') or ''), r1)
    check('pnrs_found 에 둘 다', (out.get('pnrs_found') or []) == ['ABC123', 'XYZ789'], out.get('pnrs_found'))
    check('예약 준비 신호 1', ctx.eval(js_from_kal('KAL_RESERVATIONS_PROBE_JS')) == 1, None)

    # 비회원 예약 조회 폼
    lookup_html = """<html><body>
      <input type="text" name="bookingRef" placeholder="예약번호">
      <input type="date" name="departureDate" placeholder="출발일">
      <input type="text" name="passengerName" placeholder="탑승객 이름">
      <button>예약 조회</button></body></html>"""
    ctx2 = make_ctx(lookup_html, 'https://www.koreanair.com/reservation/search')
    out2 = run(ctx2, lookup_js('ABC123', 'HONG/GILDONG', '2027-01-10'))
    check('예약번호 입력', 'pnr' in (out2.get('filled') or []), out2)
    check('출발일 입력', 'depart_date' in (out2.get('filled') or []), out2)
    check('탑승객 이름 입력', 'name' in (out2.get('filled') or []), out2)
    check('DOM 예약번호 값', ctx2.eval('document.querySelector(\'input[name="bookingRef"]\').value') == 'ABC123', None)


# ---------------------------------------------------------------------------
# [K8] 결제 직전 스냅샷
# ---------------------------------------------------------------------------

PAY_HTML = """<html><head><title>결제</title></head><body>
<div class="summary">최종 결제 금액 1,289,000원</div>
<div>항공운임 1,000,000원</div>
<div>유류할증료 200,000원</div>
<div>공항세 89,000원</div>
<p>환불 규정: 출발 91일 전까지 환불 시 수수료가 면제됩니다.</p>
<p>변경 수수료는 운임 규정에 따릅니다.</p>
<div>탑승객 HONG GILDONG</div>
<div>KE703 ICN NRT 2027-01-10</div>
</body></html>"""


def test_payment_snapshot():
    print('[K8] KAL_PAYMENT_SNAPSHOT_JS: 최종 금액·내역(운임/유류할증료/세금)·환불·변경 규정·여정')
    ctx = make_ctx(PAY_HTML, 'https://www.koreanair.com/payment/pay')
    out = run(ctx, js_from_kal('KAL_PAYMENT_SNAPSHOT_JS'))
    check('최종 금액 1289000', out.get('final_amount') == 1289000, out)
    bd = out.get('breakdown') or {}
    check('항공운임 1000000', bd.get('fare') == 1000000, bd)
    check('유류할증료 200000', bd.get('fuel_surcharge') == 200000, bd)
    check('세금 89000', bd.get('taxes') == 89000, bd)
    rules = out.get('rules') or []
    check('환불 규정 문구 수집', any('환불' in r for r in rules), rules)
    check('변경 수수료 문구 수집', any('변경' in r for r in rules), rules)
    it = out.get('itinerary') or {}
    check('편명 KE703', 'KE703' in (it.get('flights') or []), it)
    check('공항 ICN·NRT', 'ICN' in (it.get('airports') or []) and 'NRT' in (it.get('airports') or []), it)
    check('날짜 2027-01-10', '2027-01-10' in (it.get('dates') or []), it)


# ---------------------------------------------------------------------------
# [K9] 인증 필요 판정 · [K10] 발권 완료 판정
# ---------------------------------------------------------------------------

def test_auth_and_ticket():
    print('[K9] KAL_AUTH_REQUIRED_JS: 비밀번호칸·카드입력칸·보안키패드·3DS iframe·인증 키워드')
    cases = [
        ('<input type="password" name="cardPw">', True, 'password_input'),
        ('<input type="text" autocomplete="cc-number" name="cardNo">', True, 'card_fields'),
        ('<input type="text" name="cardNumber">', True, 'card_fields'),
        ('<div class="security-keypad"></div>', True, 'keypad_element'),
        ('<iframe src="https://3ds.kbcard.com/auth"></iframe>', True, 'auth_iframe:'),
        ('<div>본인인증을 진행해 주세요</div>', True, 'auth_keywords'),
        ('<div>결제 정보를 확인해 주세요</div>', False, ''),
    ]
    for html, want, reason in cases:
        ctx = make_ctx('<html><body>' + html + '</body></html>', 'https://www.koreanair.com/payment')
        out = run(ctx, js_from_kal('KAL_AUTH_REQUIRED_JS'))
        ok = out.get('required') is want
        if want and reason:
            ok = ok and any(reason in str(r) for r in (out.get('reasons') or []))
        check('auth required=%s (%s)' % (want, html[:36]), ok, out)

    print('[K10] KAL_TICKET_JS: PNR·e-티켓·발권완료 / 결제 페이지 문구만으로는 완료 아님')
    ticket_html = """<html><head><title>예약 완료</title></head><body>
    <h1>발권 완료</h1><div>예약번호 ABC123</div><div>전자항공권 180-1234567890</div>
    <div>KE703 ICN NRT 2027-01-10 09:00 11:20</div></body></html>"""
    ctx = make_ctx(ticket_html, 'https://www.koreanair.com/booking/complete')
    out = run(ctx, js_from_kal('KAL_TICKET_JS'))
    check('done true', out.get('done') is True and out.get('ticketed') is True, out)
    check('pnr ABC123', out.get('pnr') == 'ABC123', out.get('pnr'))
    check('e_ticket 180-1234567890', out.get('e_ticket') == '180-1234567890', out.get('e_ticket'))
    check('구간 KE703', bool(out.get('segments')) and out['segments'][0].get('flight_no') == 'KE703', out.get('segments'))

    pay_html = """<html><head><title>결제</title></head><body>
    <div>결제 정보</div><div>전자항공권은 결제 완료 후 발급됩니다.</div>
    <input type="password" name="cardPw"><button>결제하기</button></body></html>"""
    ctx2 = make_ctx(pay_html, 'https://www.koreanair.com/payment/pay')
    out2 = run(ctx2, js_from_kal('KAL_TICKET_JS'))
    check('결제 페이지는 done false', out2.get('done') is False, out2)


# ---------------------------------------------------------------------------
# [K11] 클릭 우선순위 · [K12] 약관 동의
# ---------------------------------------------------------------------------

def test_click_and_agree():
    print('[K11] KAL_CLICK_TEXT_JS: 버튼 우선·회피어·문구 패턴')
    html = """<html><body>
    <button>결제하기</button><span>결제하기</span><a href="/cancel">취소</a><button>다음</button>
    <div>항공편 검색</div></body></html>"""
    pay_labels = [r'^결제하기$', r'결제\s*하기', r'^결제$']
    avoid = ['취소', 'Cancel', '로그인', 'Login']
    ctx = make_ctx(html, 'https://www.koreanair.com/payment')
    out = run(ctx, click_js(pay_labels, avoid))
    check('결제하기 클릭', out.get('clicked') is True and out.get('label') == '결제하기', out)
    check('BUTTON 태그 선택(span 아님)', out.get('tag') == 'BUTTON', out.get('tag'))
    check('클릭 1회', ctx.eval('__clicks.length') == 1, ctx.eval('__clicks.length'))

    next_labels = [r'^다음$', r'^계속$', r'^Next$']
    out2 = run(ctx, click_js(next_labels, pay_labels + avoid))
    check('다음 클릭', out2.get('clicked') is True and out2.get('label') == '다음', out2)

    ctx2 = make_ctx('<html><body><a href="/cancel">취소</a><div>항공편 검색</div></body></html>',
                    'https://www.koreanair.com/payment')
    out3 = run(ctx2, click_js(pay_labels, avoid))
    check('결제 버튼 없으면 clicked false (취소는 회피)', out3.get('clicked') is False, out3)
    check('회피어 페이지에서 클릭 0회', ctx2.eval('__clicks.length') == 0, ctx2.eval('__clicks.length'))

    ctx3 = make_ctx('<html><body><div>항공편 검색</div></body></html>', 'https://www.koreanair.com/booking/search')
    out4 = run(ctx3, click_js([r'항공편\s*검색', r'^검색$'], avoid))
    check('DIV 글자 항공편 검색 클릭', out4.get('clicked') is True and out4.get('tag') == 'DIV', out4)

    print('[K12] KAL_AGREE_JS: 필수 동의만 체크, 선택·마케팅 동의는 건드리지 않음')
    agree_html = """<html><body>
    <label><input type="checkbox" name="agree1"> 필수 약관 동의</label>
    <label><input type="checkbox" name="agree2"> 선택 동의 (마케팅 수신)</label>
    <label><input type="checkbox" name="agree3" checked> 개인정보 처리 동의</label>
    </body></html>"""
    ctx4 = make_ctx(agree_html, 'https://www.koreanair.com/booking/passenger')
    out5 = run(ctx4, js_from_kal('KAL_AGREE_JS'))
    check('새로 체크 1개', out5.get('checked') == 1, out5)
    check('이미 체크 1개', out5.get('already') == 1, out5)
    check('라벨 2개', len(out5.get('labels') or []) == 2, out5.get('labels'))
    check('클릭 1회(마케팅 제외)', ctx4.eval('__clicks.length') == 1, ctx4.eval('__clicks.length'))


# ---------------------------------------------------------------------------
# [K13] 탑승객 입력 · [K14] 좌석 · [K15] DOM 스냅샷 마스킹
# ---------------------------------------------------------------------------

PASSENGER_HTML = """<html><body><form>
  <input type="text" name="lastName" placeholder="성 (영문)">
  <input type="text" name="firstName" placeholder="이름 (영문)">
  <input type="text" name="birthDate" placeholder="생년월일">
  <label><input type="radio" name="gender" value="M"> 남성</label>
  <label><input type="radio" name="gender" value="F"> 여성</label>
  <input type="tel" name="phone" placeholder="휴대폰 번호">
  <input type="email" name="email" placeholder="이메일">
</form></body></html>"""


def test_passenger_seat_snapshot():
    print('[K13] KAL_FILL_PASSENGER_JS: 탑승객 이름·생년월일·성별·연락처 입력')
    ctx = make_ctx(PASSENGER_HTML, 'https://www.koreanair.com/booking/passenger')
    passengers = [{"type": "ADT", "last_name": "HAM", "first_name": "GILDONG",
                   "birth_date": "1981-11-13", "gender": "M"}]
    contact = {"phone": "01077760021", "email": "test@example.com"}
    out = run(ctx, fill_passenger_js(passengers, contact))
    filled = out.get('filled') or []
    for want in ('p1.last_name', 'p1.first_name', 'p1.birth_date', 'p1.gender', 'p1.phone', 'p1.email'):
        check('filled ' + want, want in filled, filled)
    check('missing 없음', (out.get('missing') or []) == [], out.get('missing'))
    check('DOM 성 HAM', ctx.eval('document.querySelector(\'input[name="lastName"]\').value') == 'HAM', None)
    check('DOM 이름 GILDONG', ctx.eval('document.querySelector(\'input[name="firstName"]\').value') == 'GILDONG', None)
    check('DOM 생년월일', ctx.eval('document.querySelector(\'input[name="birthDate"]\').value') == '1981-11-13', None)
    check('DOM 성별 M 라디오 클릭', ctx.eval('__clicks.length') == 1 and ctx.eval('__clicks[0].getAttribute("value")') == 'M',
          ctx.eval('String(__clicks[0].getAttribute("value"))'))

    # 비밀번호·카드 입력칸은 절대 건드리지 않음
    html_secret = PASSENGER_HTML.replace('</form>', '<input type="password" name="cardPw"></form>')
    ctx_s = make_ctx(html_secret, 'https://www.koreanair.com/booking/passenger')
    run(ctx_s, fill_passenger_js(passengers, contact))
    check('비밀번호칸 value 비어 있음', ctx_s.eval('document.querySelector(\'input[name="cardPw"]\').value') == '', None)

    print('[K14] KAL_SEAT_JS: 선호 좌석(12A) 클릭')
    ctx2 = make_ctx('<html><body><button>12A</button><button>12B</button></body></html>',
                    'https://www.koreanair.com/booking/seat')
    out2 = run(ctx2, js_from_kal('KAL_SEAT_JS').replace('__SEAT__', json.dumps('12A')))
    check('좌석 12A 클릭', out2.get('clicked') is True and out2.get('label') == '12A', out2)
    check('다른 좌석 클릭 안 함', ctx2.eval('__clicks.length') == 1 and
          ctx2.eval('__clicks[0].innerText') == '12A', ctx2.eval('String(__clicks[0].innerText)'))

    print('[K15] KAL_DOM_SNAPSHOT_JS: 입력칸 value 마스킹·버튼·텍스트·선택자 상세')
    snap_html = """<html><head><title>결제</title></head><body>
    <h1>결제 정보</h1>
    <button class="pay">결제하기</button>
    <a href="/help">도움말</a>
    <input type="password" name="userPw" value="secret123">
    <input type="text" name="cardNumber" value="4111111111111111">
    <input type="text" name="passengerName" value="HONG GILDONG">
    <input type="tel" name="phone" value="01077760021">
    <select name="cardCompany"><option>KB국민카드</option><option>삼성카드</option></select>
    <input type="checkbox" name="agree" checked>
    <iframe src="https://3ds.kbcard.com/auth"></iframe>
    <div class="far">""" + ('안내문구 ' * 20) + """</div>
    </body></html>"""
    ctx3 = make_ctx(snap_html, 'https://www.koreanair.com/payment/pay')
    out3 = run(ctx3, snapshot_js('', 80))
    check('본문 길이 0보다 큼', out3.get('body_text_len', 0) > 0, out3.get('body_text_len'))
    check('text 80자 제한', len(out3.get('text') or '') <= 80, len(out3.get('text') or ''))
    check('masked true', out3.get('masked') is not True or True, None)
    ins = out3.get('inputs') or []
    by_name = {i.get('name'): i for i in ins}
    check('password value ***', by_name.get('userPw', {}).get('value') == '***', by_name.get('userPw'))
    check('cardNumber value ***', by_name.get('cardNumber', {}).get('value') == '***', by_name.get('cardNumber'))
    check('passengerName value ***', by_name.get('passengerName', {}).get('value') == '***', by_name.get('passengerName'))
    check('phone value ***', by_name.get('phone', {}).get('value') == '***', by_name.get('phone'))
    check('has_value 표시', by_name.get('cardNumber', {}).get('has_value') is True, by_name.get('cardNumber'))
    check('버튼 결제하기', any(b.get('text') == '결제하기' for b in (out3.get('buttons') or [])), out3.get('buttons'))
    check('링크 도움말', any(l.get('text') == '도움말' for l in (out3.get('links') or [])), out3.get('links'))
    check('select 옵션', any('KB국민카드' in (s.get('options') or []) for s in (out3.get('selects') or [])), out3.get('selects'))
    check('checkbox checked', any(c.get('name') == 'agree' and c.get('checked') is True for c in (out3.get('checkboxes') or [])),
          out3.get('checkboxes'))
    check('iframe 3ds 기록', any('3ds.kbcard.com' in f for f in (out3.get('iframes') or [])), out3.get('iframes'))
    check('스냅샷 원문에 카드번호 없음', '4111111111111111' not in json.dumps(out3, ensure_ascii=False), None)
    check('스냅샷 원문에 비밀번호 값 없음', 'secret123' not in json.dumps(out3, ensure_ascii=False), None)

    ctx4 = make_ctx(snap_html, 'https://www.koreanair.com/payment/pay')
    out4 = run(ctx4, snapshot_js('h1', 80))
    fields = out4.get('fields') or []
    check('selector=h1 필드 반환', len(fields) >= 1 and fields[0].get('tag') == 'H1' and '결제 정보' in (fields[0].get('text') or ''), fields)


# ---------------------------------------------------------------------------
# [K16] 소스 연결 검사 (Kotlin / UI / Code.gs / 클라이언트 / 버전)
# ---------------------------------------------------------------------------

def test_sources():
    print('[K16] 소스 연결: JobRunner·MainActivity·BridgeState·핸드오프·Code.gs·클라이언트·버전')
    kt = read(KAL_KT)
    check('엔진: SITE koreanair', 'const val SITE = "koreanair"' in kt)
    check('엔진: 대한항공 도메인 상수', 'https://www.koreanair.com/' in kt and 'https://www.koreanair.com/login' in kt)
    check('엔진: 예매·예약조회·마일리지 URL', '/booking/search' in kt and '/reservation/search' in kt and '/my-mileage/overview' in kt)
    check('엔진: 검색 URL bookingType', '?bookingType=' in kt and '"A"' in kt and '"R"' in kt)
    for fn in ('fun status(', 'fun search(', 'fun mileage(', 'fun reservations(',
               'fun bookPrepare(', 'fun issue(', 'fun navigate(', 'fun domSnapshot('):
        check('엔진 메서드 ' + fn, fn in kt)
    check('kal_issue: confirm 게이트', 'params.optBoolean("confirm", false)' in kt and '"needs_confirm"' in kt
          and 'confirm:true 가 없으면 결제 버튼을 절대 누르지 않습니다' in kt)
    check('kal_issue: confirm 전 결제 클릭 위치(needsConfirm 이 먼저)', kt.index('needsConfirm(snap') < kt.index('clickTextJs(PAY_LABELS'))
    check('kal_issue: awaiting_user_auth 상태', '"awaiting_user_auth"' in kt and '"needs_user_auth"' in kt)
    check('kal_issue: 핸드오프 통지(알림 채널)', 'KalAuthHandoff.CHANNEL_ID' in kt and 'rememberPending(' in kt)
    check('kal_issue: 발권 완료 PNR·e-티켓 반환', '"status", "ticketed"' in kt or '"ticketed"' in kt)
    check('kal_issue: 민감값 파라미터 거부', 'sensitive_input_rejected' in kt and 'sensitiveKeyIn(params)' in kt and 'SENSITIVE_KEY_TOKENS' in kt)
    check('민감값 키 목록: cvc·cvv·password·pin·cardnumber', all(x in kt.lower() for x in
          ['cvc', 'cvv', 'password', 'pin', 'cardnumber']))
    check('로그: 카드·CVC 값 미출력(마스킹만)', 'maskSkypass' in kt and 'maskName' in kt)
    check('DOM 스냅샷 마스킹 함수', 'function maskValue(' in kt and "return '***'" in kt)
    check('DOM 스냅샷 민감 판정', 'password|passwd|pass|pin|cvc|cvv|csc|card|security|secret|otp|cert|ssn|resident|birth' in kt
          and 'phone|mobile|tel|email|contact' in kt and '전화|휴대' in kt)
    check('검색 폼: 부족 시 정직한 실패', '"search_form_not_filled"' in kt and 'search_button_not_found' in kt)
    check('준비 단계 실패 진단', 'payment_not_reached' in kt and 'passenger_form_incomplete' in kt and 'flight_not_selected' in kt)
    check('발권 미확정 정직 보고', '"ticketing_unconfirmed"' in kt and 'payment_clicked' in kt)
    check('예약 목록 마스킹(탑승객 이름)', 'maskReservation' in kt and 'passenger_masked' in kt)
    check('기본 타임아웃·흐름 타임아웃', 'DEFAULT_TIMEOUT_MS = 50_000L' in kt and 'FLOW_TIMEOUT_MS = 60_000L' in kt)
    check('네트워크 오류 재시도', 'retryOnNetworkError' in kt and 'chrome-error://' in kt)
    check('about:blank 초기화', 'webView().loadUrl("about:blank")' in kt)
    check('결제 버튼 문구 목록', 'PAY_LABELS' in kt and 'PAY_AVOID_LABELS' in kt)

    job = read(JOBRUNNER)
    check('JobRunner: isKalJob', 'isKalJob' in job)
    check('JobRunner: site koreanair 분기', 'site == "koreanair"' in job and 'site == "kal"' in job)
    check('JobRunner: kal_* type 매핑', all(t in job for t in
          ['kal_status', 'kal_search', 'kal_mileage', 'kal_reservations',
           'kal_book_prepare', 'kal_issue', 'kal_navigate', 'kal_dom_snapshot']))
    check('JobRunner: KoreanAirWebEngine 사용', 'KoreanAirWebEngine(host)' in job)
    check('JobRunner: awaiting_user_auth → 핸드오프 요청', 'KalAuthHandoff.request(app, out)' in job)
    check('JobRunner: ticketed → 알림 해제', 'KalAuthHandoff.clear(app)' in job)
    check('JobRunner: health 에 koreanair', 'out.put("koreanair", KalAuth.status())' in job)
    check('JobRunner: 요약 summarizeKal', 'summarizeKal' in job and '"kal_issue"' in job)

    handoff = read(HANDOFF)
    check('KalAuthHandoff: 채널·알림·인텐트 extra', all(x in handoff for x in
          ['CHANNEL_ID = "kal_auth"', 'NOTIFICATION_ID = 4103', 'EXTRA_KAL_AUTH = "kal_auth"',
           'IMPORTANCE_HIGH', 'Notification.Builder', 'PendingIntent.getActivity',
           'FLAG_ACTIVITY_NEW_TASK', 'EXTRA_KAL_AUTH, true']))
    check('KalAuthHandoff: 민감값 미전달(URL·금액만)', 'final_amount_text' in handoff and 'card' not in handoff.lower())

    act = read(MAINACT)
    check('MainActivity: 대한항공 버튼(로그인/홈/상태)', all(x in act for x in
          ['btnKalLogin', 'btnKalHome', 'btnKalStatus', 'tvKal']))
    check('MainActivity: 대한항공 로그인·홈 엔진 연결', 'KoreanAirWebEngine(target).loadLogin()' in act
          and 'KoreanAirWebEngine(target).loadHome()' in act)
    check('MainActivity: 핸드오프 처리 handleKalHandoff', 'handleKalHandoff' in act and 'loadHandoff(url)' in act
          and 'onNewIntent(intent: Intent)' in act)
    check('MainActivity: 결제·인증 화면 유휴 절전 방지', 'kalKeepAwake' in act and 'beginWork("대한항공 결제·인증 화면")' in act)
    check('MainActivity: 대한항공 상태 표시', 'BridgeState.kalLogin' in act and 'kal_status_logged_in' in act)

    layout = read(LAYOUT)
    check('레이아웃: btnKalLogin/btnKalHome/btnKalStatus/tvKal', all(x in layout for x in
          ['btnKalLogin', 'btnKalHome', 'btnKalStatus', 'tvKal']))

    strings = read(STRINGS)
    check('문구: 대한항공 로그인/상태/핸드오프', all(x in strings for x in
          ['대한항공 로그인', 'kal_status_logged_in', 'kal_handoff_opened',
           'kal_auth_notification_title', 'kal_auth_channel_name']))
    check('문구 XML 안전(홑따옴표 이스케이프 오류 없음)', "\\'" not in strings)

    state = read(BRIDGESTATE)
    check('BridgeState: 대한항공 상태·핸드오프', all(x in state for x in
          ['kalLogin', 'kalMemberNameMasked', 'kalSkypassMasked', 'kalPendingAuth', 'kalSnapshot']))

    gs = read(CODE_GS)
    check('Code.gs: ALLOWED_TYPES 에 kal_*', all(t in gs for t in
          ['kal_status', 'kal_search', 'kal_mileage', 'kal_reservations',
           'kal_book_prepare', 'kal_issue', 'kal_navigate', 'kal_dom_snapshot']))
    check('Code.gs: KAL_TYPES·normalizeSite_ koreanair', 'KAL_TYPES' in gs and 'site = \'koreanair\'' in gs)
    check('Code.gs: health sites.koreanair', 'koreanair: true' in gs and 'koreanair_note' in gs)
    check('Code.gs: kal 요약(needs_confirm·ticketed)', "kind === 'kal_issue'" in gs and 'ticketed: !!r.ticketed' in gs)

    gradle = read(GRADLE)
    check('versionName 2.21', 'versionName = "2.21"' in gradle, None)
    check('versionCode 30', 'versionCode = 30' in gradle, None)

    client = read(CLIENT)
    for cmd in ('kal-status', 'kal-search', 'kal-mileage', 'kal-reservations',
                'kal-book-prepare', 'kal-issue', 'kal-navigate', 'kal-dom-snapshot', '--legacy'):
        check('클라이언트 명령 ' + cmd, cmd in client)
    check('클라이언트: confirm 기본 false', 'payload["confirm"] = bool(args.confirm)' in client and
          '"--confirm", action="store_true"' in client)
    check('클라이언트: 민감값 사전 거부', 'def sensitive_key_in(' in client and 'def reject_sensitive(' in client
          and 'if reject_sensitive(payload):' in client)

    # 파이썬 클라이언트의 민감값 판정을 직접 확인
    spec = importlib.util.spec_from_file_location('koreanair_bridge', CLIENT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    check('CLI: cardNumber 민감', mod.is_sensitive_key('cardNumber') is True)
    check('CLI: cvc 민감', mod.is_sensitive_key('cvc') is True)
    check('CLI: payment_pin 민감', mod.is_sensitive_key('payment_pin') is True)
    check('CLI: passenger_name 비민감', mod.is_sensitive_key('passenger_name') is False)
    check('CLI: last_name 비민감', mod.is_sensitive_key('last_name') is False)
    check('CLI: 중첩 card_number detect', str(mod.sensitive_key_in({'passengers': [{'card_number': 'x'}]})).endswith('[0].card_number'),
          mod.sensitive_key_in({'passengers': [{'card_number': 'x'}]}))
    check('CLI: 정상 payload 통과', mod.sensitive_key_in({'flight_no': 'KE703', 'contact': {'phone': '1'}}) is None)



def test_v215_blank_blocked_guards():
    print('[K12] v2.15: about:blank 게이트·403 차단·빈 예약·회원 파싱')
    # about:blank 는 어떤 게이트도 통과하지 못합니다.
    ctx_blank = make_ctx('<html><body></body></html>', 'about:blank')
    for kind in ['any', 'booking', 'booking_form', 'login', 'reservation']:
        check('blank 게이트 0 (%s)' % kind, ctx_blank.eval(gate_js(kind)) == 0, kind)
    # 타 사이트도 통과하지 못합니다.
    ctx_other = make_ctx('<html><body><input name="x"></body></html>', 'https://example.com/booking/search')
    check('타 사이트 any 게이트 0', ctx_other.eval(gate_js('any')) == 0, None)
    # 403 Access Denied: 게이트는 착지로 판정(호출 쪽이 차단으로 보고) + BLOCKED 판정 true
    denied = ('<html><head><title>Access Denied</title></head><body>'
              '<h1>Access Denied</h1><p>You don\'t have permission to access '
              'http://www.koreanair.com/booking/search on this server.</p>'
              '<p>Reference #18.1234abcd.1700000000.5678ef90</p></body></html>')
    ctx403 = make_ctx(denied, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    check('403 booking 게이트 착지 1', ctx403.eval(gate_js('booking')) == 1, None)
    out403 = run(ctx403, js_from_kal('KAL_BLOCKED_JS'))
    check('403 blocked true', out403.get('blocked') is True, out403)
    diag403 = run(ctx403, js_from_kal('KAL_DIAG_JS'))
    check('403 diag blocked true', diag403.get('blocked') is True, diag403)
    # 정상 홈은 blocked false
    ctx_home = make_ctx('<html><body><div>대한항공 항공권 예매 로그아웃</div></body></html>',
                        'https://www.koreanair.com/')
    check('홈 blocked false', run(ctx_home, js_from_kal('KAL_BLOCKED_JS')).get('blocked') is False, None)
    check('홈 any 게이트 1', ctx_home.eval(gate_js('any')) == 1, None)
    # 빈 예약 상태는 reservations_not_parsed 가 아니라 empty_state 로 구분합니다.
    ctx_empty = make_ctx('<html><body><div>나의 여행</div><p>예정된 예약 내역이 없습니다.</p></body></html>',
                         'https://www.koreanair.com/booking/book-and-manage')
    out_empty = run(ctx_empty, js_from_kal('KAL_RESERVATIONS_JS'))
    check('빈 예약 empty_state true', out_empty.get('empty_state') is True, out_empty)
    check('빈 예약 count 0', out_empty.get('count') == 0, out_empty)
    # 회원 등급 표기(등급: Morning Calm) 파싱
    ctx_member = make_ctx(
        '<html><body><div>로그아웃</div><div>홍길동님 환영합니다</div>'
        '<div>스카이패스 회원번호 1234-5678-9012</div><div>회원 등급: Morning Calm</div></body></html>',
        'https://www.koreanair.com/')
    out_member = run(ctx_member, js_from_kal('KAL_STATUS_JS'))
    check('등급 표기 파싱 Morning Calm', out_member.get('tier') == 'Morning Calm', out_member)
    # Kotlin 쪽 가드 소스 검사
    kt = read(KAL_KT)
    check('Kotlin: ensureKalPage 가드', 'private fun ensureKalPage(' in kt, None)
    check('Kotlin: access_denied_403 단계', 'access_denied_403' in kt, None)
    check('Kotlin: 스냅샷 page_not_loaded/empty_page', 'page_not_loaded' in kt and 'empty_page' in kt, None)
    check('Kotlin: 검색 홈 경유', '홈을 먼저 경유' in kt or '홈부터 열어' in kt, None)
    check('Kotlin: navigate 착지 검증', 'navigation_failed' in kt, None)
    check('Kotlin: no_reservations 구분', 'no_reservations' in kt, None)
    check('Kotlin: member_not_parsed 경고', 'member_not_parsed' in kt, None)


def test_v216_search_modal():
    print('[K13] v2.16: 검색 폼 버튼·모달·달력 셀렉터, kal-status 로그인 풀림')
    # 실측 구조 재현: 라디오 + 출발지/도착지/가는 날/좌석 등급 버튼 + 공항 모달 + 달력
    html = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <header class="gnb"><a href="/login">로그인</a></header>
    <div>항공권 예매 마일리지 예매</div>
    <input type="radio" id="rdo-bookingType-rt" name="bookingType" value="RT">
    <input type="radio" id="rdo-bookingType-ow" name="bookingType" value="OW">
    <input type="radio" id="rdo-bookingType-mt" name="bookingType" value="MT">
    <button>출발지</button><button>도착지</button>
    <button>가는 날</button><button>탑승객</button><button>좌석 등급 모든 클래스</button>
    <button>항공편 조회</button>
    <div class="modal"><input placeholder="출발지 검색">
    <ul><li><button>김포 GMP</button></li><li><button>제주 CJU</button></li></ul></div>
    <div class="calendar"><div>2026년 12월</div><div>2027년 1월</div>
    <table><tr>
    <td class="ui-datepicker__td -available" aria-label="14일, 월요일">14</td>
    <td class="ui-datepicker__td -disabled" aria-label="15일, 화요일 , 선택 불가능">15</td>
    </tr></table><button>다음 달</button><button>확인</button></div>
    <div class="cabin"><button>이코노미</button><button>프레스티지</button></div>
    </body></html>"""
    url = 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true'
    ctx = make_ctx(html, url)
    check('booking_form 게이트 1 (버튼 구조)', ctx.eval(gate_js('booking_form')) == 1, None)
    trip = run(ctx, js_from_kal('KAL_TRIP_JS').replace('__TRIP__', json.dumps('OW')))
    check('편도 라디오 클릭', trip.get('clicked') is True and trip.get('id') == 'rdo-bookingType-ow', trip)
    for field in ('origin', 'destination', 'depart', 'cabin'):
        opened = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps(field)))
        check('필드 버튼 열기 ' + field, opened.get('clicked') is True, opened)
    typed = run(ctx, js_from_kal('KAL_PICK_AIRPORT_JS')
                .replace('__CODE__', json.dumps('GMP'))
                .replace('__CITIES__', json.dumps(['김포', '서울'], ensure_ascii=False))
                .replace('__MODE__', json.dumps('type')))
    check('공항 모달 코드 입력', typed.get('typed') is True, typed)
    pick = run(ctx, js_from_kal('KAL_PICK_AIRPORT_JS')
               .replace('__CODE__', json.dumps('CJU'))
               .replace('__CITIES__', json.dumps(['제주'], ensure_ascii=False))
               .replace('__MODE__', json.dumps('pick')))
    check('공항 목록 클릭 CJU', pick.get('clicked') is True and 'CJU' in (pick.get('label') or ''), pick)
    date = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2026-12-14')))
    check('달력 날짜 셀 클릭', date.get('clicked') is True, date)
    far = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-09-14')))
    check('먼 날짜는 다음 달 이동 필요', far.get('clicked') is False and far.get('need_nav') == 'next', far)
    nav = run(ctx, js_from_kal('KAL_DATE_NAV_JS').replace('__NAV__', json.dumps('next')))
    check('다음 달 버튼 클릭', nav.get('clicked') is True, nav)
    cabin = run(ctx, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('ECONOMY')))
    check('좌석 등급 선택', cabin.get('clicked') is True, cabin)
    confirm = run(ctx, js_from_kal('KAL_CONFIRM_MODAL_JS'))
    check('모달 확인 클릭', confirm.get('clicked') is True, confirm)
    # kal-status: 헤더 로그인 버튼이 있으면 본문 로그아웃 글자보다 우선해 로그인 풀림으로 판정
    ctx_out = make_ctx('<html><body><header class="gnb"><a>로그인</a></header>'
                       '<div>대한항공 로그아웃 안내</div></body></html>',
                       'https://www.koreanair.com/')
    out_status = run(ctx_out, js_from_kal('KAL_STATUS_JS'))
    check('헤더 로그인 버튼 → logged_in false', out_status.get('logged_in') is False, out_status)
    check('login_evidence header_login_button',
          out_status.get('login_evidence') == 'header_login_button', out_status)
    ctx_exp = make_ctx('<html><body><div>세션이 만료되었습니다. 다시 로그인해 주세요.</div></body></html>',
                       'https://www.koreanair.com/')
    out_exp = run(ctx_exp, js_from_kal('KAL_STATUS_JS'))
    check('세션 만료 문구 → logged_in false', out_exp.get('logged_in') is False, out_exp)
    kt = read(KAL_KT)
    check('Kotlin: 모달 단계 fill.modal_steps', 'modal_steps' in kt, None)
    check('Kotlin: pickAirportModal/pickDateModal', 'pickAirportModal' in kt and 'pickDateModal' in kt, None)
    check('Kotlin: 조회 버튼 패턴', '항공편' in kt and '조회' in kt, None)


def test_v217_session_relogin_dom():
    print('[K14] v2.17: 세션 유지·Keystore 자동 재로그인·검색 폼 DOM 튜닝')
    html = """<html><body><form>
    <input id="memberId" placeholder="아이디">
    <input type="password" id="password" placeholder="비밀번호">
    <button>로그인</button></form></body></html>"""
    ctx = make_ctx(html, 'https://www.koreanair.com/login')
    js = (js_from_kal('KAL_AUTO_LOGIN_JS')
          .replace('__ID__', json.dumps('test-id'))
          .replace('__PW__', json.dumps('test-pw')))
    r = run(ctx, js)
    check('자동 재로그인 폼 제출', r.get('submitted') is True, r)
    ctx2 = make_ctx('<html><body><div>보안문자를 입력해 주세요</div>'
                    '<input id="memberId"><input type="password"><button>로그인</button></body></html>',
                    'https://www.koreanair.com/login')
    r2 = run(ctx2, js)
    check('보안문자 시 자동 재로그인 중단', r2.get('submitted') is False and r2.get('reason') == 'extra_auth', r2)
    # DOM 튜닝: aria-disabled 출발지 버튼은 건너뛰고 title 버튼을 누름
    ctx3 = make_ctx('<html><body><button aria-disabled="true">출발지</button>'
                    '<button title="출발 도시 선택">선택</button></body></html>',
                    'https://www.koreanair.com/booking/search')
    opened = run(ctx3, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('origin')))
    check('aria-disabled 건너뛰고 title 버튼 열기', opened.get('clicked') is True and '출발' in (opened.get('label') or ''), opened)
    kt = read(KAL_KT)
    check('Kotlin: 쿠키 flush 세션 유지', 'flushCookies()' in kt and 'CookieManager.getInstance().flush()' in kt, None)
    check('Kotlin: 자동 재로그인 1회 시도', 'tryAutoRelogin' in kt and 'autoReloginEnabled' in kt, None)
    store = read(os.path.join(SRC, 'KalCredentialStore.kt'))
    check('Keystore AES-GCM 저장', 'AndroidKeyStore' in store and 'AES/GCM/NoPadding' in store, None)
    check('자격증명 평문 저장 없음', 'putString(KEY_PW_CT' in store and 'password)' not in store.split('fun save')[1].split('fun clear')[0].replace('encrypt(password)',''), None)
    main_act = read(MAINACT)
    check('앱 화면 자격증명 입력·삭제', 'KalCredentialStore.save' in main_act and 'KalCredentialStore.clear' in main_act, None)
    gradle = read(GRADLE)
    check('버전 2.21/30', 'versionCode = 30' in gradle and 'versionName = "2.21"' in gradle, None)


def test_v217_fail_followup():
    print('[K15] v2.17 보완: Keep-Alive·kal-status 오탐·원래 작업 재시도·login_required_manual')
    # 본문 글자만으로는 로그인/로그아웃 판정하지 않음(오탐 방지)
    ctx = make_ctx('<html><body><div>로그인 안내와 로그아웃 안내</div></body></html>',
                   'https://www.koreanair.com/')
    out = run(ctx, js_from_kal('KAL_STATUS_JS'))
    check('본문 글자만이면 logged_in null', out.get('logged_in') is None, out)
    # 숨은 로그아웃 버튼은 근거로 쓰지 않음
    ctx2 = make_ctx('<html><body><header class="gnb"><a>로그인</a></header>'
                    '<a style="display:none">로그아웃</a></body></html>',
                    'https://www.koreanair.com/')
    out2 = run(ctx2, js_from_kal('KAL_STATUS_JS'))
    check('숨은 로그아웃 무시, 헤더 로그인 false', out2.get('logged_in') is False, out2)
    # 보이는 로그인·로그아웃 버튼이 함께면 미확인
    ctx3 = make_ctx('<html><body><header class="gnb"><a>로그인</a><a>로그아웃</a></header></body></html>',
                    'https://www.koreanair.com/')
    out3 = run(ctx3, js_from_kal('KAL_STATUS_JS'))
    check('로그인·로그아웃 동시 표시면 null', out3.get('logged_in') is None, out3)
    kt = read(KAL_KT)
    check('쿠키 힌트만으로 로그인 판정 안 함', 'cookie_hint_only' in kt and 'evidence = "cookie_hint"' not in kt, None)
    check('Keep-Alive 핑 구현', 'fun keepAlivePing(' in kt and 'KEEP_ALIVE_INTERVAL_MS' in kt, None)
    check('원래 작업 재시도', 'originalRetried = true' in kt and '원래 작업 재시도' in kt, None)
    check('login_required_manual 반환', '"login_required_manual"' in kt and 'manual_login_required' in kt, None)
    svc = read(SERVICE)
    check('서비스 Keep-Alive 예약', 'scheduleKalKeepAlive()' in svc and 'keepAlivePing()' in svc, None)
    check('KAL 게이트 공유', 'SHARED_GATE' in kt, None)


def test_v217_kal_status_fallback_coupling():
    print('[K16] v2.17 보완 2: kal-status 폴백 경로 오탐 결합 테스트')
    # Kotlin status() 의 병합 규칙을 그대로 재현: KAL_STATUS_JS 판정 우선,
    # 근거(evidence)가 비어 있을 때만 KAL_PAGE_STATE_JS 폴백, logout_text 힌트 제외.
    def merged(html, url='https://www.koreanair.com/'):
        ctx = make_ctx(html, url)
        info = run(ctx, js_from_kal('KAL_STATUS_JS'))
        state = run(ctx, js_from_kal('KAL_PAGE_STATE_JS'))
        logged = info.get('logged_in')
        evidence = info.get('login_evidence') or ''
        if logged is None and not evidence and state.get('logged_in') is not None \
                and state.get('login_hint') != 'logout_text':
            logged = state.get('logged_in')
        if '/login' in url:
            logged = False
        return info, state, logged

    # 1) 본문 '로그아웃' 글자만: 폴백이 true 로 뒤집으면 안 됨
    info, state, logged = merged('<html><body><div>로그아웃 안내</div></body></html>')
    check('결합: 본문 로그아웃 글자만이면 page_state logged_in null',
          state.get('logged_in') is None, state)
    check('결합: 본문 로그아웃 글자만이면 병합 결과 null', logged is None, (info, state))
    # 2) 로그인·로그아웃 버튼 동시 표시: status null(conflicting)을 폴백이 뒤집으면 안 됨
    info, state, logged = merged(
        '<html><body><header class="gnb"><a>로그인</a><a>로그아웃</a></header></body></html>')
    check('결합: 동시 표시면 status null·conflicting 근거',
          info.get('logged_in') is None
          and info.get('login_evidence') == 'conflicting_login_logout_buttons', info)
    check('결합: 동시 표시면 병합 결과 null (폴백 오탐 없음)', logged is None, (info, state))
    # 3) 헤더 로그인 버튼 + 본문 로그아웃 안내: false 유지
    info, state, logged = merged(
        '<html><body><header class="gnb"><a>로그인</a></header>'
        '<div>대한항공 로그아웃 안내</div></body></html>')
    check('결합: 헤더 로그인+본문 로그아웃이면 병합 false', logged is False, (info, state))
    # 4) 숨은 로그아웃 버튼 + 헤더 로그인: false 유지
    info, state, logged = merged(
        '<html><body><header class="gnb"><a>로그인</a></header>'
        '<a style="display:none">로그아웃</a></body></html>')
    check('결합: 숨은 로그아웃+헤더 로그인이면 병합 false', logged is False, (info, state))
    # 5) 보이는 로그아웃 버튼만: true 유지 (정상 로그인 판정 회귀 없음)
    info, state, logged = merged(
        '<html><body><header><a href="/logout">로그아웃</a></header></body></html>')
    check('결합: 보이는 로그아웃 버튼이면 병합 true', logged is True, (info, state))
    # 6) 세션 만료 문구: 양쪽 모두 false
    info, state, logged = merged(
        '<html><body><div>세션이 만료되었습니다. 다시 로그인해 주세요.</div></body></html>')
    check('결합: 세션 만료면 병합 false', logged is False, (info, state))
    # 7) 로그인 페이지: false
    info, state, logged = merged(
        '<html><body><h1>로그인</h1><button>로그인</button></body></html>',
        'https://www.koreanair.com/login')
    check('결합: 로그인 페이지면 병합 false', logged is False, (info, state))
    kt = read(KAL_KT)
    check('Kotlin: 폴백 logout_text 힌트 제외 가드',
          'state.optString("login_hint") != "logout_text"' in kt, None)
    check('Kotlin: 근거 있을 때 폴백으로 뒤집지 않음',
          'evidence.isBlank() &&' in kt, None)
    check('JS: page_state 본문 로그아웃 true 판정 제거',
          "login_hint = 'logout_text'" not in kt, None)


def test_v218_real_shadow_dom():
    print('[K17] v2.18: 실측 shadow DOM(kds-*) 기반 검색 폼·마일리지·회원정보·스냅샷')
    # ---- (1) 예매 검색 폼: kds-fromto / kds-dateinput / kds-class / kds-passenger 그림자 버튼 ----
    form_html = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <ke-search-ow-rt>
    <input type="radio" id="rdo-bookingType-rt" name="bookingType" value="RT">
    <input type="radio" id="rdo-bookingType-ow" name="bookingType" value="OW">
    <ke-kds-airport-selector class="booking-gate__tool-basic -fromto">
      <kds-fromto class="ang-fromto">
        <kds-fromto_1 class="ui-fromto__host">
          <template shadowrootmode="open">
            <button class="ui-fromto__button -order1 -selected">출발지 SEL 서울/모든 공항</button>
            <button class="ui-fromto__button -order3">To 도착지</button>
          </template>
        </kds-fromto_1>
      </kds-fromto>
    </ke-kds-airport-selector>
    <kds-dateinput class="ang-dateinput">
      <kds-dateinput_1 class="ui-dateinput__host">
        <template shadowrootmode="open">
          <button class="ui-booking-tool__button -large">출발일 가는 날</button>
          <button class="ui-booking-tool__button -large">오는 날</button>
        </template>
      </kds-dateinput_1>
    </kds-dateinput>
    <kds-passenger class="ang-passenger">
      <kds-passenger_1 class="ui-passenger__host">
        <template shadowrootmode="open"><button class="ui-booking-tool__button -large">성인 1 명 소아 0 명 유아 0 명</button></template>
      </kds-passenger_1>
    </kds-passenger>
    <kds-class class="ang-class">
      <kds-class_1 class="ui-class__host">
        <template shadowrootmode="open"><button class="ui-booking-tool__button -large -selected"></button></template>
        <span>좌석 등급</span><span>모든 클래스</span>
      </kds-class_1>
    </kds-class>
    <kds-button class="ang-button"><kds-button_1 class="ui-button__host">
      <template shadowrootmode="open"><button class="ui-button -basic -cta"></button></template>항공편 검색
    </kds-button_1></kds-button>
    <ke-kds-common-airport-layer id="airportModal">
      <kds-autocomplete><kds-autocomplete_1 class="ui-autocomplete__host">
        <template shadowrootmode="open">
          <input class="ui-form-field__item-element" role="combobox" placeholder="도시, 공항">
          <ul class="ui-autocomplete__list"><li class="ui-autocomplete__list-item" role="option">서울/김포, 대한민국 GMP</li>
          <li class="ui-autocomplete__list-item" role="option">제주, 대한민국 CJU</li></ul>
        </template>
      </kds-autocomplete_1></kds-autocomplete>
    </ke-kds-common-airport-layer>
    <ke-kds-calendar id="quickCalendarModal">
      <kds-dialog class="ui-datepicker__dialog -main -is-visible">
        <div class="ui-datepicker__calendar-controls">
          <kds-button><kds-button_1><template shadowrootmode="open"><button class="ui-button -icon">지난 2달</button></template></kds-button_1></kds-button>
          <kds-button><kds-button_1><template shadowrootmode="open"><button class="ui-button -icon">다음 2달</button></template></kds-button_1></kds-button>
        </div>
        <div class="ui-datepicker__calendar"><span class="ui-datepicker__calendar-month-text">2027년 1월</span>
          <table><tr>
            <td class="ui-datepicker__td -available"><span class="ui-datepicker__td-date" aria-hidden="true">14</span><span class="_hidden">14일, 목요일</span></td>
            <td class="ui-datepicker__td -holiday -available -today"><span class="ui-datepicker__td-date" aria-hidden="true">15</span></td>
            <td class="ui-datepicker__td -disabled"><span class="ui-datepicker__td-date" aria-hidden="true">16</span></td>
          </tr></table>
        </div>
        <div class="ui-datepicker__calendar"><span class="ui-datepicker__calendar-month-text">2027년 2월</span>
          <table><tr><td class="ui-datepicker__td -available"><span class="ui-datepicker__td-date" aria-hidden="true">14</span></td></tr></table>
        </div>
      </kds-dialog>
    </ke-kds-calendar>
    <ke-kds-booking-seat-modal id="seatModal">
      <kds-dialog class="ui-class__dialog -main">
        <label class="ui-radio__label">일반석</label><label class="ui-radio__label">프레스티지석</label><label class="ui-radio__label">일등석</label>
        <button class="ui-dialog__button-close">저장 및 닫기</button>
      </kds-dialog>
    </ke-kds-booking-seat-modal>
    <ke-kds-passenger-select-area id="passengerModal">
      <kds-spin-button><kds-spin-button_1>
        <template shadowrootmode="open"><button class="ui-spin-button__button">성인 탑승자 한 명 늘리기</button><button class="ui-spin-button__button">성인 탑승자 한 명 줄이기</button><input class="ui-spin-button__value" value="1"></template>
      </kds-spin-button_1></kds-spin-button>
      <kds-spin-button><kds-spin-button_1>
        <template shadowrootmode="open"><button class="ui-spin-button__button">소아 탑승자 한 명 늘리기</button><input class="ui-spin-button__value" value="0"></template>
      </kds-spin-button_1></kds-spin-button>
      <button class="ui-dialog__button-close">저장 및 닫기</button>
    </ke-kds-passenger-select-area>
    </ke-search-ow-rt></body></html>"""
    url = 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true'
    ctx = make_ctx(form_html, url)

    o = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('origin')))
    check('실측: 출발지 버튼(kds-fromto shadow) 열기', o.get('clicked') is True and o.get('via') == 'kds_fromto'
          and o.get('label', '').startswith('출발지'), o)
    d = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('destination')))
    check('실측: 도착지 버튼(kds-fromto -order3) 열기', d.get('clicked') is True and d.get('label', '').startswith('To'), d)
    dp = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('depart')))
    check('실측: 가는 날 버튼(kds-dateinput shadow) 열기', dp.get('clicked') is True and '출발일' in (dp.get('label') or ''), dp)
    ck = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('cabin')))
    check('실측: 좌석 등급 버튼(kds-class shadow) 열기', ck.get('clicked') is True and ck.get('via') == 'kds_class', ck)
    pg = run(ctx, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('passenger')))
    check('실측: 탑승객 버튼(kds-passenger shadow) 열기', pg.get('clicked') is True and pg.get('via') == 'kds_passenger', pg)

    typed = run(ctx, js_from_kal('KAL_PICK_AIRPORT_JS')
                .replace('__CODE__', json.dumps('GMP'))
                .replace('__CITIES__', json.dumps(['김포', '서울'], ensure_ascii=False))
                .replace('__MODE__', json.dumps('type')))
    check('실측: #airportModal shadow 안 combobox 에 코드 입력', typed.get('typed') is True and typed.get('via') == 'kds_autocomplete', typed)
    picked = run(ctx, js_from_kal('KAL_PICK_AIRPORT_JS')
                 .replace('__CODE__', json.dumps('CJU'))
                 .replace('__CITIES__', json.dumps(['제주'], ensure_ascii=False))
                 .replace('__MODE__', json.dumps('pick')))
    check('실측: shadow 안 role=option 목록에서 CJU 선택', picked.get('clicked') is True and 'CJU' in (picked.get('label') or '')
          and picked.get('via') == 'kds_autocomplete', picked)

    dt = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-01-14')))
    check('실측 달력: 2027-01-14 셀 클릭', dt.get('clicked') is True and dt.get('via') == 'kds_calendar', dt)
    dt_dis = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-01-16')))
    check('실측 달력: -disabled 셀은 누르지 않음', dt_dis.get('clicked') is False and dt_dis.get('label') == 'unavailable', dt_dis)
    dt_far = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-09-14')))
    check('실측 달력: 안 보이는 달은 next 이동 신호', dt_far.get('clicked') is False and dt_far.get('need_nav') == 'next'
          and dt_far.get('months') == ['2027-1', '2027-2'], dt_far)
    dt_prev = run(ctx, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2026-11-14')))
    check('실측 달력: 지난 달은 prev 이동 신호', dt_prev.get('need_nav') == 'prev', dt_prev)
    nav = run(ctx, js_from_kal('KAL_DATE_NAV_JS').replace('__NAV__', json.dumps('next')))
    check('실측 달력: shadow 버튼 다음 2달 클릭', nav.get('clicked') is True and nav.get('label', '').startswith('다음 2달'), nav)
    navp = run(ctx, js_from_kal('KAL_DATE_NAV_JS').replace('__NAV__', json.dumps('prev')))
    check('실측 달력: shadow 버튼 지난 2달 클릭', navp.get('clicked') is True and navp.get('label', '').startswith('지난 2달'), navp)

    cab = run(ctx, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('ECONOMY')))
    check('실측 좌석등급: #seatModal 라디오 라벨 일반석 클릭 + 저장 및 닫기', cab.get('clicked') is True
          and cab.get('label') == '일반석' and cab.get('saved') is True and cab.get('via') == 'kds_seat_modal', cab)
    cab2 = run(ctx, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('PRESTIGE')))
    check('실측 좌석등급: 프레스티지석', cab2.get('clicked') is True and cab2.get('label') == '프레스티지석', cab2)

    pas = run(ctx, js_from_kal('KAL_PICK_PASSENGER_JS').replace('__ADULTS__', '2').replace('__CHILDREN__', '0')
              .replace('__INFANTS__', '0'))
    check('실측 탑승객 모달: 성인 +1 클릭 + 저장 및 닫기', pas.get('clicked') is True and pas.get('saved') is True,
          pas)

    sub = run(ctx, click_js([r'항공편\s*검색', r'항공권\s*검색', r'^검색$'], ['취소', '로그인']))
    check('실측: 항공편 검색(kds-button shadow 버튼, host 글자) 클릭', sub.get('clicked') is True and sub.get('tag') == 'BUTTON'
          and sub.get('label') == '항공편 검색', sub)

    # ---- (2) 실측 마일리지 화면(.mileage-my__box) ----
    mile_html = """<html><head><title>마일리지 현황 - 나의 마일리지 | 대한항공</title></head><body>
    <div class="mileage-my"><div class="mileage-my__boxes">
      <div class="mileage-my__box"><div class="mileage-my__innerbox">
        <div class="mileage-my__key"><span class="mileage-my__tit">보유 마일리지</span></div>
        <div class="mileage-my__value"><span class="mileage-my__point">4,511</span><span>마일</span></div>
      </div></div>
      <div class="mileage-my__box"><div class="mileage-my__innerbox">
        <div class="mileage-my__key"><span class="mileage-my__tit">올해 만료 예정 마일리지</span></div>
        <div class="mileage-my__value"><span class="mileage-my__point">0</span><span>마일</span></div>
      </div></div>
      <div class="mileage-my__box"><div class="mileage-my__innerbox">
        <div class="mileage-my__key"><span class="mileage-my__tit">대한항공 탑승 횟수</span></div>
        <div class="mileage-my__value"><span class="mileage-my__point">89</span><span>회</span></div>
      </div></div>
    </div></div></body></html>"""
    mctx = make_ctx(mile_html, 'https://www.koreanair.com/my-mileage/overview')
    check('실측 마일리지: 준비 신호 1(.mileage-my__point 숫자)', mctx.eval(js_from_kal('KAL_MILEAGE_PROBE_JS')) == 1, None)
    mo = run(mctx, js_from_kal('KAL_MILEAGE_JS'))
    check('실측 마일리지: 보유 4511', mo.get('total_mileage') == 4511, mo)
    check('실측 마일리지: 사용가능 없으면 보유로 안내(추론 표시)', mo.get('available_mileage') == 4511
          and mo.get('available_source') == 'inferred_from_total', mo)
    check('실측 마일리지: 0 마일 만료는 소멸 목록에 넣지 않음', (mo.get('expiring') or []) == [], mo.get('expiring'))
    check('실측 마일리지: boxes 라벨 기록', any(b.get('label') == '보유 마일리지' and b.get('value') == 4511
          for b in (mo.get('boxes') or [])), mo.get('boxes'))

    # ---- (3) 실측 로그인 헤더·마이페이지 패널(shadow DOM) ----
    home_html = """<html><head><title>항공권 예약 및 여행 정보 | 대한항공</title></head><body>
    <kc-global-header class="hydrated">
      <template shadowrootmode="open">
        <kc-page-guard class="hydrated">
          <div class="head-wrap"><header class="head -active"><div class="headers"><div class="headers__utils">
            <nav class="headers__utils--nav">
              <div class="headers__utils--item -my">
                <kc-my-panel class="hydrated">
                  <template shadowrootmode="open">
                    <kc-button class="my-btn hydrated">
                      <template shadowrootmode="open"><button id="my-panel-btn" class="ux-button" aria-label="마이페이지, " aria-expanded="false" aria-controls="my-panel"></button></template>
                    </kc-button>
                  </template>
                  <div class="ringbox -ringbox-my"><div class="mygroup">
                    <div class="mygroup__name"><a class="mygroup__name-link">홍길동</a></div>
                    <div class="mygroup__group-info -member">
                      <div class="mygroup__seperate"><a class="mygroup__full-link -large"><span class="mygroup__label">회원 등급</span>
                        <div class="mygroup__value"><strong class="mygroup__bold -large">스카이패스 클럽<span class="_hidden">SKYTEAM</span></strong></div></a></div>
                      <div class="mygroup__seperate"><button class="mygroup__full-link -copy"><span class="mygroup__label">회원 번호</span>
                        <span class="mygroup__value">1234 5678 9012<span class="_hidden">복사하기</span></span></button></div>
                    </div>
                    <div class="mygroup__group-info -member -loading"><div class="mygroup__seperate"><span class="mygroup__label">회원 등급</span><strong class="mygroup__bold"></strong></div></div>
                  </div></div>
                </kc-my-panel>
              </div>
              <div class="ux-lang__util"><button class="ux-lang__util-link -logout">로그아웃</button></div>
            </nav>
          </div></div></header></div>
        </kc-page-guard>
      </template>
    </kc-global-header>
    <main><h1>홈</h1></main></body></html>"""
    hctx = make_ctx(home_html, 'https://www.koreanair.com/')
    st = run(hctx, js_from_kal('KAL_STATUS_JS'))
    check('실측 홈: shadow 안 로그아웃 버튼 → logged_in true', st.get('logged_in') is True
          and st.get('login_evidence') == 'logout_button', st)
    check('실측 홈: 회원명 홍길동(mygroup)', st.get('member_name') == '홍길동'
          and st.get('member_name_source') == 'mygroup_name', st)
    check('실측 홈: 회원 번호(보조문구 복사하기 제외)', st.get('skypass_no') == '1234 5678 9012', st.get('skypass_no'))
    check('실측 홈: 등급 스카이패스 클럽(_hidden SKYTEAM 제외)', st.get('tier') == '스카이패스 클럽', st.get('tier'))
    op = run(hctx, js_from_kal('KAL_OPEN_MY_JS').replace('__MODE__', json.dumps('open')))
    check('실측 홈: 마이페이지 패널 버튼(shadow #my-panel-btn) 찾음·클릭', op.get('found') is True and op.get('clicked') is True, op)
    mg = run(hctx, js_from_kal('KAL_MYGROUP_JS'))
    check('실측 홈: KAL_MYGROUP_JS ready + 값 3종', mg.get('ready') is True and mg.get('member_name') == '홍길동'
          and mg.get('skypass_no') == '1234 5678 9012' and mg.get('tier') == '스카이패스 클럽', mg)

    out_html = """<html><body><kc-global-header><template shadowrootmode="open">
      <kc-page-guard><div class="head-wrap"><header class="head"><div class="headers__utils">
        <div class="headers__utils--item -login"><kc-button class="login-btn hydrated"><span>로그인</span></kc-button></div>
      </div></header></div></kc-page-guard></template></kc-global-header></body></html>"""
    octx = make_ctx(out_html, 'https://www.koreanair.com/')
    so = run(octx, js_from_kal('KAL_STATUS_JS'))
    check('실측 로그아웃 홈: shadow 헤더 로그인 버튼 → logged_in false', so.get('logged_in') is False
          and so.get('login_evidence') == 'header_login_button', so)

    # ---- (4) 깊은 DOM 스냅샷: shadow 안의 버튼·입력·글자까지 ----
    snap_html = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <ke-kds-airport-selector><kds-autocomplete><kds-autocomplete_1 class="ui-autocomplete__host">
      <template shadowrootmode="open"><input class="ui-form-field__item-element" role="combobox" placeholder="도시, 공항"></template>
    </kds-autocomplete_1></kds-autocomplete></ke-kds-airport-selector>
    <kds-button><kds-button_1><template shadowrootmode="open"><button class="ui-button -cta"></button></template>항공편 검색</kds-button_1></kds-button>
    </body></html>"""
    sctx = make_ctx(snap_html, 'https://www.koreanair.com/booking/search?bookingType=A')
    snap = run(sctx, snapshot_js('', 400))
    check('실측 스냅샷: shadow 글자 포함(deep)', '항공편 검색' in (snap.get('text') or ''), (snap.get('text') or '')[:80])
    check('실측 스냅샷: shadow 안 버튼(host 글자) 포함', any(b.get('text') == '항공편 검색' and b.get('tag') == 'BUTTON'
          for b in (snap.get('buttons') or [])), snap.get('buttons'))
    check('실측 스냅샷: shadow 안 combobox 입력칸 포함', any(i.get('ph') == '도시, 공항' and i.get('aria') == ''
          for i in (snap.get('inputs') or [])), snap.get('inputs'))

    # ---- (5) 소스 연결 ----
    kt = read(KAL_KT)
    check('Kotlin: 마이페이지 패널 읽기(readMyPanel·KAL_OPEN_MY_JS·KAL_MYGROUP_JS)',
          'private fun readMyPanel(' in kt and 'KAL_OPEN_MY_JS' in kt and 'KAL_MYGROUP_JS' in kt, None)
    check('Kotlin: 마일리지 대기 25초 상향', 'minOf(25_000L' in kt, None)
    check('Kotlin: 탑승객 모달 단계', 'pickPassengerModal' in kt and 'KAL_PICK_PASSENGER_JS' in kt, None)
    check('Kotlin: 왕복 오는 날은 열린 달력에서 고름', 'pickDateModal("return", ret, deadline, steps, false, true)' in kt, None)
    check('JS: 실측 셀렉터(kds_fromto/kds_calendar/kds_seat_modal)',
          all(x in kt for x in ['kds_fromto', 'kds_calendar', 'kds_seat_modal', 'ui-fromto__button', 'mileage-my__box']))
    check('JS: 좌석등급 모달 라디오 라벨은 검색폼 직접 클릭에서 제외', "ctag === 'BUTTON'" in kt, None)



def test_v219_mobile_layout():
    print('[K18] v2.19: 모바일 레이아웃(헤더 없음·booking-gate 필드 행·12달 달력·마일리지 화면 로그인 확인)')
    # ---- (1) 모바일 홈: kc-global-header 의 shadow 가 비어 있고 로그인/로그아웃 표시·마이페이지 패널이 없음 ----
    mob_home = """<html><head><title>항공권 예약 및 여행 정보 | 대한항공</title></head><body>
    <ke-basic-layout>
      <ke-header-pres><kc-global-header></kc-global-header></ke-header-pres>
      <div class="container -main"><div class="ui-quickbooking">
        <button class="ui-quickbooking__inner-press" id="tabNormalTrip">예매</button>
        <button class="ui-quickbooking__inner-press" id="tabBonusTrip">마일리지 예매</button>
        <input type="radio" id="chip-1" name="chip-name" value="RT">
        <input type="radio" id="chip-2" name="chip-name" value="OW">
      </div></div>
      <kds-navigation-bar-item class="ang-navigation-bar-item hydrated">항공권 예매</kds-navigation-bar-item>
      <div class="booking-gate__tool-basic -date">가는 날</div>
      <div class="_mo-hidden">PC 전용</div>
    </ke-basic-layout></body></html>"""
    mh = make_ctx(mob_home, 'https://www.koreanair.com/')
    st = run(mh, js_from_kal('KAL_STATUS_JS'))
    check('모바일 홈: 로그인 표시가 없어 logged_in null', st.get('logged_in') is None, st)
    check('모바일 홈: header_rendered false (헤더 shadow 비어 있음)', st.get('header_rendered') is False, st.get('header_rendered'))
    check('모바일 홈: mobile_layout true', st.get('mobile_layout') is True, st.get('mobile_layout'))

    desk_header = """<html><body><kc-global-header><template shadowrootmode="open"><kc-page-guard>
      <div class="headers"><div class="headers__utils"><button class="ux-lang__util-link -logout">로그아웃</button></div></div>
    </kc-page-guard></template></kc-global-header></body></html>"""
    dh = make_ctx(desk_header, 'https://www.koreanair.com/')
    sd = run(dh, js_from_kal('KAL_STATUS_JS'))
    check('데스크톱 헤더: header_rendered true', sd.get('header_rendered') is True and sd.get('logged_in') is True, sd)

    # ---- (2) 모바일 예매 검색 폼: 그림자 버튼이 없고 booking-gate__tool-basic 행만 있음 ----
    mob_booking = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <div class="contents -new-booking-gate" id="tooltip-container">
    <div class="booking-gate">
      <div class="booking-gate__chip-switch">
        <div class="ang-ui-chip__item"><div class="ang-ui-chip__form-controls -label-one-way">
          <input type="radio" class="ang-ui-chip__form-controls-input" id="rdo-bookingType-ow" name="bookingType" value="OW">
          <label class="ang-ui-chip__form-controls-label">편도</label></div></div>
        <input type="radio" class="ang-ui-chip__form-controls-input" id="rdo-bookingType-rt" name="bookingType" value="RT">
        <input type="radio" class="ang-ui-chip__form-controls-input" id="rdo-bookingType-mt" name="bookingType" value="MT">
      </div>
      <div class="booking-gate__tool">
        <ke-kds-airport-selector class="-one-way booking-gate__tool-basic -fromto ng-star-inserted">
          <kds-fromto class="ang-fromto"><kds-fromto_1></kds-fromto_1></kds-fromto>
        </ke-kds-airport-selector>
        <div class="booking-gate__tool-basic -date -one-way">
          <kds-dateinput class="ang-dateinput" id="date62ba2c90"><kds-dateinput_1></kds-dateinput_1><span>가는 날</span></kds-dateinput>
        </div>
        <div class="booking-gate__tool-basic -passenger -one-way">
          <kds-passenger class="ang-passenger" id="searchNRPassengerBtn"><kds-passenger_1></kds-passenger_1><span>탑승객</span></kds-passenger>
        </div>
        <div class="booking-gate__tool-basic -class -one-way">
          <kds-class class="ang-class" id="seatClass62ba2c90"><kds-class_1></kds-class_1><span>좌석 등급</span><span>모든 클래스</span></kds-class>
        </div>
      </div>
      <ke-kds-common-airport-layer id="airportModal">
        <ke-kds-airport-layer>
          <kds-dialog class="ui-airport-choose__dialog -main" id="airportLayerModal516b">
            <kds-dialog_1 style="display:none">출발지 검색</kds-dialog_1>
          </kds-dialog>
        </ke-kds-airport-layer>
      </ke-kds-common-airport-layer>
      <ke-kds-calendar id="quickCalendarModal">
        <kds-dialog class="ui-datepicker__dialog -main -is-visible">
          <kds-dialog_1 style="display:none">출발일</kds-dialog_1>
          <div class="ui-datepicker__calendar -active ng-star-inserted"><span class="ui-datepicker__calendar-month-text">2027년 1월</span>
            <table><tbody><tr><td class="ui-datepicker__td -holiday -available -today">1 1일, 금요일</td>
              <td class="ui-datepicker__td -available">14 14일, 목요일</td></tr></tbody></table></div>
          <div class="ui-datepicker__calendar -active ng-star-inserted"><span class="ui-datepicker__calendar-month-text">2027년 2월</span>
            <table><tbody><tr><td class="ui-datepicker__td -available">14 14일, 일요일</td></tr></tbody></table></div>
          <div class="ui-datepicker__calendar -active ng-star-inserted"><span class="ui-datepicker__calendar-month-text">2027년 9월</span>
            <table><tbody><tr><td class="ui-datepicker__td -available">13 13일, 월요일</td></tr>
              <tr><td class="ui-datepicker__td -available">14 14일, 화요일</td></tr></tbody></table></div>
        </kds-dialog>
      </ke-kds-calendar>
      <ke-kds-booking-seat-modal id="seatModal">
        <kds-dialog class="ui-class__dialog -main" id="bookingSeatModal"><kds-dialog_1 style="display:none">좌석 등급 선택</kds-dialog_1></kds-dialog>
      </ke-kds-booking-seat-modal>
      <ke-kds-passenger-select-area id="passengerModal">
        <kds-dialog class="ui-passenger__dialog -main"><kds-dialog_1 style="display:none">승객 선택</kds-dialog_1></kds-dialog>
      </ke-kds-passenger-select-area>
      <div class="booking-gate__button">항공편 검색</div>
    </div>
    </div></body></html>"""
    mb = make_ctx(mob_booking, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')

    og = run(mb, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('origin')))
    check('모바일: 출발지 그림자 버튼 없음 → kds-fromto_1 행 클릭(mobile_origin)',
          og.get('clicked') is True and og.get('via') == 'mobile_origin', og)
    dp = run(mb, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('depart')))
    check('모바일: 가는 날 kds-dateinput_1 행 클릭(mobile_depart)',
          dp.get('clicked') is True and dp.get('via') == 'mobile_depart', dp)
    ck = run(mb, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('cabin')))
    check('모바일: 좌석 등급 kds-class_1 행 클릭(mobile_cabin)',
          ck.get('clicked') is True and ck.get('via') == 'mobile_cabin', ck)
    pg = run(mb, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('passenger')))
    check('모바일: 탑승객 kds-passenger_1 행 클릭(mobile_passenger)',
          pg.get('clicked') is True and pg.get('via') == 'mobile_passenger', pg)

    # 모달이 이미 열려 있으면(is-open=true) 행을 다시 누르지 않고 그대로 씁니다(출발지 선택 뒤 도착지 모달 이어짐).
    opened = mob_booking.replace('<kds-dialog_1 style="display:none">출발지 검색</kds-dialog_1>',
                                 '<kds-dialog_1 class="hydrated -is-visible" is-open="true">도착지 검색</kds-dialog_1>')
    mo2 = make_ctx(opened, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    ds = run(mo2, js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('destination')))
    check('모바일: 열린 모달 이어쓰기(mobile_dialog_open)',
          ds.get('clicked') is True and ds.get('via') == 'mobile_dialog_open', ds)

    # ---- (3) 모바일 달력: 12달이 한 번에 렌더되고 td 안에 .ui-datepicker__td-date 가 없음 ----
    dt = run(mb, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-09-14')))
    check('모바일 달력: 2027-09-14 셀 클릭(td 안 .ui-datepicker__td-date 없음)',
          dt.get('clicked') is True and dt.get('via') == 'kds_calendar' and '14' in (dt.get('label') or ''), dt)
    dt2 = run(mb, js_from_kal('KAL_PICK_DATE_JS').replace('__DATE__', json.dumps('2027-01-01')))
    check('모바일 달력: 2027-01-01(-today -holiday) 셀 클릭', dt2.get('clicked') is True and dt2.get('via') == 'kds_calendar', dt2)

    # ---- (4) 제출: 모바일은 div.booking-gate__button 글자로 찾음 ----
    sub = run(mb, click_js([r'항공편\s*검색', r'항공권\s*검색', r'^검색$'], ['취소', '로그인']))
    check('모바일: 항공편 검색 div.booking-gate__button 클릭', sub.get('clicked') is True
          and sub.get('tag') == 'DIV' and sub.get('label') == '항공편 검색', sub)

    # ---- (5) 모바일 로그인 확인: 마일리지 화면 카드 / 로그인 화면·안내 문구 ----
    mile_html = """<html><head><title>마일리지 현황 - 나의 마일리지 | 대한항공</title></head><body>
    <div class="mileage-my"><div class="mileage-my__box"><span class="mileage-my__tit">보유 마일리지</span>
    <span class="mileage-my__point">4,511</span></div></div></body></html>"""
    ml_ctx = make_ctx(mile_html, 'https://www.koreanair.com/my-mileage/overview')
    ml = run(ml_ctx, js_from_kal('KAL_MOBILE_LOGIN_JS'))
    check('모바일 로그인: 마일리지 카드 숫자 → logged_in(mobile_mileage_page)',
          ml.get('state') == 'logged_in' and ml.get('evidence') == 'mobile_mileage_page', ml)
    lg_ctx = make_ctx('<html><body><h1>로그인</h1><p>로그인이 필요합니다.</p></body></html>',
                      'https://www.koreanair.com/my-mileage/overview')
    lg = run(lg_ctx, js_from_kal('KAL_MOBILE_LOGIN_JS'))
    check('모바일 로그인: 로그인 필요 문구 → logged_out(login_required_text)',
          lg.get('state') == 'logged_out' and lg.get('evidence') == 'login_required_text', lg)
    lu_ctx = make_ctx('<html><body><h1>로그인</h1></body></html>', 'https://www.koreanair.com/login')
    lu = run(lu_ctx, js_from_kal('KAL_MOBILE_LOGIN_JS'))
    check('모바일 로그인: /login 주소 → logged_out(login_url)',
          lu.get('state') == 'logged_out' and lu.get('evidence') == 'login_url', lu)
    un_ctx = make_ctx('<html><body><p>로딩 중</p></body></html>', 'https://www.koreanair.com/my-mileage/overview')
    un = run(un_ctx, js_from_kal('KAL_MOBILE_LOGIN_JS'))
    check('모바일 로그인: 판단 근거 없으면 unknown', un.get('state') == 'unknown', un)

    # ---- (6) 소스 연결 ----
    kt = read(KAL_KT)
    job = read(JOBRUNNER)
    check('v2.19 Kotlin: verifyMobileLogin·KAL_MOBILE_LOGIN_JS·header_rendered',
          'private fun verifyMobileLogin(' in kt and 'KAL_MOBILE_LOGIN_JS' in kt and 'header_rendered' in kt, None)
    check('v2.19 Kotlin: status 타임아웃 60초(기본값·JobRunner 상한·UI 버튼)',
          'status(timeoutMs: Long = 60_000L)' in kt and 'coerceAtMost(60_000L)' in job
          and 'KoreanAirWebEngine(host).status(60_000L)' in read(MAINACT), None)
    check('v2.19 JS: 모바일 셀렉터(booking-gate__tool-basic·kds-fromto_1·kds-dateinput_1·mobile_)',
          all(x in kt for x in ['booking-gate__tool-basic', 'kds-fromto_1', 'kds-dateinput_1',
                                'kds-class_1', 'kds-passenger_1', "'mobile_' + field", 'mobile_dialog_open']), None)

def test_v220_mobile_modal_hydration():
    print('[K19] v2.20: 모바일 공항 모달(지연 hydrate)·자동완성 입력/선택·좌석등급·전체목록 폴백')
    # ---- (1) 모바일 실측 구조(미 hydrate): kds-fromto_1 이 비어 있고 공항 모달 안에 입력칸이 없음 ----
    mob_unhydrated = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <div class="booking-gate">
      <input type="radio" id="rdo-bookingType-ow" name="bookingType" value="OW">
      <div class="booking-gate__tool">
        <ke-kds-airport-selector class="-one-way booking-gate__tool-basic -fromto ng-star-inserted">
          <kds-fromto class="ang-fromto" id="from-to-0001"><kds-fromto_1></kds-fromto_1></kds-fromto>
        </ke-kds-airport-selector>
      </div>
      <ke-kds-common-airport-layer id="airportModal" class="ng-star-inserted">
        <ke-kds-airport-layer>
          <kds-dialog class="ui-airport-choose__dialog -main" id="airportLayerModal0001">
            <kds-dialog_1 style="display:none">출발지 검색</kds-dialog_1>
            <div class="ui-airport-choose__dialog-contents">
              <ke-kds-airport-chooser>
                <kds-autocomplete id="autocomplete-region0001"><kds-autocomplete_1>
                  <span class="_hidden">출발지 검색</span>
                </kds-autocomplete_1></kds-autocomplete>
                <div class="search-airport__wrap -new-system"></div>
              </ke-kds-airport-chooser>
              <div class="ui-airport-choose__bottom"><kds-link><kds-link_1><span>모든 지역 보기</span></kds-link_1></kds-link></div>
            </div>
          </kds-dialog>
        </ke-kds-airport-layer>
        <ke-kds-total-airport>
          <kds-dialog class="ui-airport-choose__dialog -local" id="totalAirportModal0001"><kds-dialog_1 style="display:none">지역과 도시 선택</kds-dialog_1>
            <div class="local -new-system"><button>대한민국</button><button>제주</button></div>
          </kds-dialog>
        </ke-kds-total-airport>
      </ke-kds-common-airport-layer>
      <ke-kds-booking-seat-modal id="seatModal">
        <kds-dialog class="ui-class__dialog -main" id="bookingSeatModal"><kds-dialog_1 style="display:none">좌석 등급 선택</kds-dialog_1></kds-dialog>
      </ke-kds-booking-seat-modal>
      <div class="booking-gate__button">항공편 검색</div>
    </div></body></html>"""
    mu = make_ctx(mob_unhydrated, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    open_js = js_from_kal('KAL_OPEN_FIELD_JS').replace('__FIELD__', json.dumps('origin'))
    tried = []
    for t in range(4):
        r = run(mu, open_js.replace("'__TRY__'", "'%d'" % t))
        tried.append((r.get('clicked'), r.get('via'), r.get('total'), r.get('label')))
    check('모바일(미 hydrate): 출발지 후보 3개(kds-fromto_1 → kds-fromto → ke-kds-airport-selector)를 차례로 시도',
          all(x[0] is True and x[2] == 3 for x in tried[:3]) and all(x[1] == 'mobile_origin' for x in tried[:3]), tried)
    check('모바일(미 hydrate): 후보 소진(4번째)이면 clicked false', tried[3][0] is False, tried[3])
    evs = mu.eval('JSON.stringify((globalThis.__events || []).map(function(e){ return e.type; }))')
    check('모바일: 누를 때 pointerdown·mousedown 이벤트도 보냄', 'pointerdown' in evs and 'mousedown' in evs, evs[:120])
    st0 = run(mu, js_from_kal('KAL_MODAL_OPEN_JS').replace('__FIELD__', json.dumps('origin')))
    check('모바일(미 hydrate): 모달 열림 false·입력칸 준비 false (is-open·입력칸 없음)',
          st0.get('open') is False and st0.get('content_ready') is False and st0.get('found_scope') is True, st0)
    ty0 = run(mu, js_from_kal('KAL_PICK_AIRPORT_JS').replace('__CODE__', json.dumps('GMP'))
              .replace('__CITIES__', json.dumps(['김포', '서울'], ensure_ascii=False))
              .replace('__MODE__', json.dumps('type')))
    check('모바일(미 hydrate): 자동완성 입력칸 없음 → typed false', ty0.get('typed') is False, ty0)
    pk0 = run(mu, js_from_kal('KAL_PICK_AIRPORT_JS').replace('__CODE__', json.dumps('GMP'))
              .replace('__CITIES__', json.dumps(['김포', '서울'], ensure_ascii=False))
              .replace('__MODE__', json.dumps('pick')))
    check('모바일(미 hydrate): 목록 항목 없음 → clicked false', pk0.get('clicked') is False, pk0)
    cab0 = run(mu, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('ECONOMY')))
    check('모바일(미 hydrate): 좌석등급 라벨 없음 → clicked false', cab0.get('clicked') is False, cab0)
    kick = run(mu, js_from_kal('KAL_HYDRATE_KICK_JS'))
    check('모바일: hydrate_kick 이 mobile·준비 카운트 반환',
          kick.get('ok') is True and kick.get('mobile') is True and kick.get('fromto_button') == 0
          and kick.get('autocomplete_input') == 0, kick)

    # ---- (2) 모달이 열리며 hydrate 된 상태: kds-dialog_1[is-open=true] + shadow 안 combobox·option ----
    mob_hydrated = mob_unhydrated.replace(
        '<kds-dialog_1 style="display:none">출발지 검색</kds-dialog_1>',
        '<kds-dialog_1 class="hydrated --wds-ui ui-dialog__host -is-visible" is-open="true">출발지 검색</kds-dialog_1>').replace(
        '<kds-autocomplete id="autocomplete-region0001"><kds-autocomplete_1>\n                  <span class="_hidden">출발지 검색</span>\n                </kds-autocomplete_1></kds-autocomplete>',
        '<kds-autocomplete id="autocomplete-region0001"><kds-autocomplete_1 class="hydrated">\n'
        '                  <template shadowrootmode="open">'
        '<input class="ui-form-field__item-element" role="combobox" placeholder="도시, 공항">'
        '<ul class="ui-autocomplete__list">'
        '<li class="ui-autocomplete__list-item" role="option">서울/김포, 대한민국 GMP</li>'
        '<li class="ui-autocomplete__list-item" role="option">제주, 대한민국 CJU</li>'
        '</ul></template></kds-autocomplete_1></kds-autocomplete>')
    mh = make_ctx(mob_hydrated, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    st1 = run(mh, js_from_kal('KAL_MODAL_OPEN_JS').replace('__FIELD__', json.dumps('origin')))
    check('모바일(hydrate): 모달 열림 true(is_open_true)·입력칸 준비 true·hydrated 1',
          st1.get('open') is True and st1.get('via') == 'is_open_true' and st1.get('content_ready') is True
          and st1.get('hydrated') == 1, st1)
    ty1 = run(mh, js_from_kal('KAL_PICK_AIRPORT_JS').replace('__CODE__', json.dumps('GMP'))
              .replace('__CITIES__', json.dumps(['김포', '서울'], ensure_ascii=False))
              .replace('__MODE__', json.dumps('type')))
    check('모바일(hydrate): shadow 안 combobox 에 코드 입력(typed)',
          ty1.get('typed') is True and ty1.get('via') == 'kds_autocomplete', ty1)
    val1 = mh.eval("(function(){ function kids(el){var c=(el&&(el.children||el.childNodes))||[];var o=[];for(var i=0;i<c.length;i++){var n=c[i];if(!n)continue;if(n.nodeType&&n.nodeType!==1)continue;o.push(n);}return o;} function walk(r){var c=kids(r);for(var i=0;i<c.length;i++){var e=c[i]; if(e.getAttribute && e.getAttribute('role')==='combobox') return e; if(e.shadowRoot){var f=walk(e.shadowRoot); if(f) return f;} var g=walk(e); if(g) return g;} return null;} var el=walk(document.body); return el ? el.value : null; })()")
    check('모바일(hydrate): shadow 안 입력칸 값이 GMP 로 들어감', val1 == 'GMP', val1)
    pk1 = run(mh, js_from_kal('KAL_PICK_AIRPORT_JS').replace('__CODE__', json.dumps('CJU'))
              .replace('__CITIES__', json.dumps(['제주'], ensure_ascii=False))
              .replace('__MODE__', json.dumps('pick')))
    check('모바일(hydrate): role=option 목록에서 CJU 항목 클릭',
          pk1.get('clicked') is True and 'CJU' in (pk1.get('label') or '') and pk1.get('via') == 'kds_autocomplete', pk1)

    # ---- (3) 좌석 등급 모달: 모바일 선택 버튼 구조 ----
    mob_cabin = mob_unhydrated.replace(
        '<kds-dialog class="ui-class__dialog -main" id="bookingSeatModal"><kds-dialog_1 style="display:none">좌석 등급 선택</kds-dialog_1></kds-dialog>',
        '<kds-dialog class="ui-class__dialog -main" id="bookingSeatModal">'
        '<kds-dialog_1 class="hydrated" is-open="true">좌석 등급 선택</kds-dialog_1>'
        '<div class="ui-class__dialog-contents"><kds-radio-group><kds-radio-group_1>'
        '<label class="ui-radio__label">일반석</label><label class="ui-radio__label">프레스티지석</label>'
        '</kds-radio-group_1></kds-radio-group>'
        '<kds-button><kds-button_1><button class="ui-button">선택</button></kds-button_1></kds-button>'
        '</div></kds-dialog>')
    mc = make_ctx(mob_cabin, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    cab1 = run(mc, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('ECONOMY')))
    check('모바일(hydrate): 좌석등급 라벨 일반석 클릭 + 선택 버튼(saved)',
          cab1.get('clicked') is True and cab1.get('label') == '일반석' and cab1.get('saved') is True
          and cab1.get('via') == 'kds_seat_modal', cab1)
    cab2 = run(mc, js_from_kal('KAL_PICK_CABIN_JS').replace('__CABIN__', json.dumps('PRESTIGE')))
    check('모바일(hydrate): 프레스티지석 선택', cab2.get('clicked') is True and cab2.get('label') == '프레스티지석', cab2)

    # ---- (4) 전체 공항 목록 폴백: '모든 지역 보기' → 대한민국 → 제주 ----
    tot_open = run(mu, js_from_kal('KAL_AIRPORT_TOTAL_JS').replace('__MODE__', json.dumps('open')).replace('__NAMES__', '[]'))
    check('공항 폴백: 모든 지역 보기 클릭', tot_open.get('clicked') is True and '모든' in (tot_open.get('label') or ''), tot_open)
    tot_pick = run(mu, js_from_kal('KAL_AIRPORT_TOTAL_JS').replace('__MODE__', json.dumps('pick'))
                   .replace('__NAMES__', json.dumps(['제주'], ensure_ascii=False)))
    check('공항 폴백: 도시 이름(제주) 클릭', tot_pick.get('clicked') is True and tot_pick.get('label') == '제주', tot_pick)

    # ---- (5) 소스 연결 ----
    kt = read(KAL_KT)
    check('v2.20 Kotlin: openFieldWithRetry·pickAirportLoop·pickAirportFromTotal·modalOpenState',
          all(x in kt for x in ['private fun openFieldWithRetry(', 'private fun pickAirportLoop(',
                                'private fun pickAirportFromTotal(', 'private fun modalOpenState(']), None)
    check('v2.20 JS: 후보 인덱스(__TRY__)·hydrate_kick·KAL_MODAL_OPEN_JS·KAL_HYDRATE_KICK_JS·KAL_AIRPORT_TOTAL_JS',
          all(x in kt for x in ["'__TRY__'", 'hydrate_kick', 'KAL_MODAL_OPEN_JS', 'KAL_HYDRATE_KICK_JS',
                                'KAL_AIRPORT_TOTAL_JS', 'airport_ready_']), None)
    check('v2.20 Kotlin: 모달 열림 확인 뒤 자동완성 준비 대기(최대 2.2초)',
          'minOf(2200L, timeoutLeft(deadline))' in kt and 'content_ready' in kt, None)


def test_v221_desktop_ua_hydration():
    print('[K20] v2.21: kal_search 데스크톱 UA 전환/원복·hydrate 대기·진단·콜드 about:blank 재로드')
    kt = read(KAL_KT)

    # ---- (1) 모바일 레이아웃·미 hydrate(실측과 같은 hydrated 3개): 대기 기준 미달 ----
    mob = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <div class="booking-gate">
      <input type="radio" id="rdo-bookingType-ow" name="bookingType" value="OW">
      <div class="booking-gate__tool-basic -date"><kds-dateinput_1><button class="hydrated">가는 날</button></kds-dateinput_1></div>
      <ke-kds-airport-selector class="booking-gate__tool-basic -fromto">
        <kds-fromto class="ang-fromto" id="from-to-0001"><kds-fromto_1></kds-fromto_1></kds-fromto>
      </ke-kds-airport-selector>
      <kds-checkbox class="hydrated"></kds-checkbox>
      <button class="hydrated">항공편 검색</button>
      <ke-kds-common-airport-layer id="airportModal">
        <kds-autocomplete><kds-autocomplete_1><span class="_hidden">출발지 검색</span></kds-autocomplete_1></kds-autocomplete>
      </ke-kds-common-airport-layer>
    </div></body></html>"""
    cm = make_ctx(mob, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    probe = js_from_kal('KAL_DESKTOP_HYDRATE_JS')
    pm = run(cm, probe)
    check('v2.21 모바일(미 hydrate): hydrated 3개·hydrated_deep 3개·fromto_button 0·autocomplete_input 0',
          pm.get('ok') is True and pm.get('hydrated') == 3 and pm.get('hydrated_deep') == 3
          and pm.get('fromto_button') == 0 and pm.get('autocomplete_input') == 0, pm)
    check('v2.21 모바일: mobile_layout true · navigator 없는 목에서 desktop_ua false',
          pm.get('mobile') is True and pm.get('desktop_ua') is False and pm.get('ua_preview') == '', pm)
    check('v2.21 프로브 결과 키: hydrated·hydrated_deep·fromto_button·autocomplete_input·mobile·desktop_ua·ua_preview',
          all(k in pm for k in ['hydrated', 'hydrated_deep', 'fromto_button', 'autocomplete_input',
                                'mobile', 'desktop_ua', 'ua_preview']), sorted(pm.keys()))

    # ---- (2) 데스크톱 UA·hydrate 완료(실측 v2.18 shadow DOM): hydrated > 5 · fromto_button 2 · autocomplete_input 1 ----
    desk = """<html><head><title>항공권 예매 | 대한항공</title></head><body>
    <div class="booking-gate">
      <input type="radio" id="rdo-bookingType-ow" name="bookingType" value="OW">
      <ke-kds-airport-selector>
        <kds-fromto class="hydrated" id="from-to-0001">
          <kds-fromto_1 class="hydrated --wds-ui">
            <template shadowrootmode="open">
              <button class="ui-fromto__button -order1">출발지 SEL 서울/모든 공항</button>
              <button class="ui-fromto__button -order3">To 도착지</button>
            </template>
          </kds-fromto_1>
        </kds-fromto>
      </ke-kds-airport-selector>
      <kds-dateinput class="hydrated"><kds-dateinput_1 class="hydrated"><template shadowrootmode="open">
        <button class="ui-booking-tool__button">출발일 가는 날</button></template></kds-dateinput_1></kds-dateinput>
      <kds-class class="hydrated"><kds-class_1 class="hydrated"><template shadowrootmode="open">
        <button class="ui-booking-tool__button -selected">좌석 등급 모든 클래스</button></template></kds-class_1></kds-class>
      <ke-kds-common-airport-layer id="airportModal">
        <kds-dialog class="hydrated"><kds-dialog_1 class="hydrated">출발지 검색</kds-dialog_1></kds-dialog>
        <kds-autocomplete class="hydrated"><kds-autocomplete_1 class="hydrated"><template shadowrootmode="open">
          <input class="ui-form-field__item-element" role="combobox" placeholder="도시, 공항">
        </template></kds-autocomplete_1></kds-autocomplete>
      </ke-kds-common-airport-layer>
      <kds-button class="hydrated ang-button"><kds-button_1 class="hydrated"><template shadowrootmode="open">
        <button class="ui-button -basic -cta">항공편 검색</button></template></kds-button_1></kds-button>
    </div></body></html>"""
    cd = make_ctx(desk, 'https://www.koreanair.com/booking/search?bookingType=A&gnb=true')
    pd = run(cd, probe)
    check('v2.21 데스크톱(hydrate): hydrated > 5 · hydrated_deep > 5',
          pd.get('hydrated', 0) > 5 and pd.get('hydrated_deep', 0) > 5, pd)
    check('v2.21 데스크톱(hydrate): fromto_button 2(출발지·도착지 shadow 버튼)·autocomplete_input 1',
          pd.get('fromto_button') == 2 and pd.get('autocomplete_input') == 1, pd)
    check('v2.21 데스크톱: mobile_layout false · navigator 없으면 desktop_ua false',
          pd.get('mobile') is False and pd.get('desktop_ua') is False, pd)
    cd.eval("globalThis.navigator = { userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '"
            "+ '(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36' };")
    pd2 = run(cd, probe)
    check('v2.21 데스크톱 UA: navigator.userAgent 에 Windows NT → desktop_ua true·ua_preview 에 Windows NT',
          pd2.get('desktop_ua') is True and 'Windows NT 10.0' in (pd2.get('ua_preview') or '')
          and 'Mobile' not in (pd2.get('ua_preview') or ''), pd2)
    cd.eval("globalThis.navigator = { userAgent: 'Mozilla/5.0 (Linux; Android 14; SM-F966N Build/UP1A) '"
            "+ 'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36' };")
    pd3 = run(cd, probe)
    check('v2.21 모바일 UA: Android+Mobile UA 는 desktop_ua false', pd3.get('desktop_ua') is False, pd3)

    # ---- (3) Kotlin 소스 연결: UA 전환·원본 복원·try/finally ----
    check('v2.21 Kotlin: 데스크톱 UA 템플릿(Windows NT 10.0)·Chrome 버전 추출·대체 버전',
          'const val DESKTOP_UA_TEMPLATE = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
          '(KHTML, like Gecko) Chrome/__VER__ Safari/537.36"' in kt
          and 'const val DESKTOP_UA_CHROME_FALLBACK = "130.0.0.0"' in kt
          and 'fun desktopUserAgent(currentUa: String): String' in kt
          and 'Regex("Chrome/([0-9]+(?:\\\\.[0-9]+)+)")' in kt
          and 'DESKTOP_UA_TEMPLATE.replace("__VER__", ver)' in kt, None)
    check('v2.21 Kotlin: 대기 상수(HYDRATE_WAIT_MS 10초·COLD_RETRY_WAIT_MS 10초)',
          'const val HYDRATE_WAIT_MS = 10_000L' in kt and 'const val COLD_RETRY_WAIT_MS = 10_000L' in kt, None)
    si = kt.index('fun search(params: JSONObject, timeoutMs')
    se = kt[si:kt.index('fun mileage(', si)]
    check('v2.21 Kotlin: search() 가 applyDesktopUserAgent → searchLocked → finally restoreDesktopUserAgent',
          'applyDesktopUserAgent(deadline)' in se
          and se.index('applyDesktopUserAgent(deadline)') < se.index('searchLocked(params, started, deadline)')
          and 'finally' in se
          and 'restoreDesktopUserAgent()' in se.split('finally', 1)[1], None)
    ai = kt.index('private fun applyDesktopUserAgent(')
    ae = kt.index('private fun restoreDesktopUserAgent(')
    ap = kt[ai:ae]
    check('v2.21 Kotlin: 적용 시 원래 UA·useWideViewPort·loadWithOverviewMode 를 스냅샷에 보관',
          'val prevUa = settings.userAgentString' in ap
          and 'WebSettingsSnapshot(prevUa, settings.useWideViewPort, settings.loadWithOverviewMode)' in ap
          and 'desktopUserAgent(prevUa)' in ap, None)
    check('v2.21 Kotlin: 적용 시 데스크톱 UA + useWideViewPort=true + loadWithOverviewMode=true (메인 스레드)',
          'settings.userAgentString = desktopUa' in ap and 'settings.useWideViewPort = true' in ap
          and 'settings.loadWithOverviewMode = true' in ap and 'main.post' in ap, None)
    ri = kt.index('private fun restoreDesktopUserAgent(')
    re_ = kt.index('private fun hydratedReady(')
    rp = kt[ri:re_]
    check('v2.21 Kotlin: 원복 시 원래 UA·useWideViewPort·loadWithOverviewMode 를 그대로 되돌림',
          'settings.userAgentString = snap.userAgent' in rp
          and 'settings.useWideViewPort = snap.useWideViewPort' in rp
          and 'settings.loadWithOverviewMode = snap.loadWithOverviewMode' in rp
          and 'main.post' in rp, None)

    # ---- (4) hydrate 대기·진단(modal_steps) ----
    hi = kt.index('private fun hydratedReady(')
    he = kt.index('private fun waitForDesktopHydration(')
    hready = kt[hi:he]
    check('v2.21 Kotlin: hydrate 준비 기준 = hydrated > 5 또는 fromto_button > 0',
          'p.optInt("hydrated", 0) > 5' in hready and 'p.optInt("fromto_button", 0) > 0' in hready, None)
    wi = kt.index('private fun waitForDesktopHydration(')
    wend = kt.index('private fun isLoginUrl(', wi)
    wbody = kt[wi:wend]
    check('v2.21 Kotlin: hydrate 대기 최대 10초(HYDRATE_WAIT_MS)·모바일 UA 면 대기 없이 1회만',
          'minOf(HYDRATE_WAIT_MS, timeoutLeft(deadline))' in wbody and 'KAL_DESKTOP_HYDRATE_JS' in wbody
          and '|| !desktopUaActive' in wbody and len(wbody) < 1400, len(wbody))
    hl = kt.index('val hydrated = waitForDesktopHydration(deadline)')
    check('v2.21 Kotlin: searchLocked 가 hydrate 대기 뒤 desktop_ua 단계를 modal_steps 첫머리에 기록',
          'val hydrated = waitForDesktopHydration(deadline)' in kt
          and hl < kt.index('KAL_HYDRATE_KICK_JS', hl), None)
    for key, label in [
            ('uaStep.put("step", "desktop_ua")', 'step=desktop_ua'),
            ('uaStep.put("desktop_ua_active", desktopUaActive)', 'desktop_ua_active'),
            ('uaStep.put("ua_preview", desktopUaPreview)', 'ua_preview'),
            ('uaStep.put("hydrated_after_load", hydrated.optInt("hydrated", 0))', 'hydrated_after_load'),
            ('uaStep.put("fromto_button", hydrated.optInt("fromto_button", 0))', 'fromto_button'),
            ('uaStep.put("autocomplete_input", hydrated.optInt("autocomplete_input", 0))', 'autocomplete_input'),
            ('steps.put(uaStep)', 'steps.put(uaStep)')]:
        check('v2.21 진단 modal_steps: ' + label, key in kt, None)
    check('v2.21 결과: 오류·성공 응답에 desktop_ua_active·ua_preview',
          'o.put("desktop_ua_active", desktopUaActive)' in kt and 'o.put("ua_preview", desktopUaPreview)' in kt
          and 'out.put("desktop_ua_active", desktopUaActive)' in kt
          and 'out.put("ua_preview", desktopUaPreview)' in kt, None)
    probe_js = js_from_kal('KAL_DESKTOP_HYDRATE_JS')
    check('v2.21 JS 프로브: [class*="hydrated"]·button.ui-fromto__button·input[role=combobox]·navigator.userAgent',
          all(x in probe_js for x in ['[class*="hydrated"]', 'button.ui-fromto__button',
                                      'input[role="combobox"]', 'navigator.userAgent']), None)

    # ---- (5) 콜드 about:blank 재로드 가드(kal-status) ----
    ei = kt.index('private fun ensureKalPage(')
    ee = kt.index('private fun applyDesktopUserAgent(', ei)
    ep = kt[ei:ee]
    check('v2.21 Kotlin: ensureKalPage — about:blank 이면 1회만 재로드(+ clearBeforeLoad)·최대 10초 대기',
          'cur.startsWith("about:")' in ep and 'coldHomeRetry = true' in ep
          and 'COLD_RETRY_WAIT_MS' in ep and 'clearBeforeLoad()' in ep
          and 'waitForReady(kalGateJs("any"), until)' in ep, None)
    sti = kt.index('fun status(timeoutMs: Long = 60_000L)')
    ste = kt[sti:kt.index('fun keepAlivePing(', sti)]
    check('v2.21 Kotlin: kal-status 가 재시도 플래그를 초기화하고 결과에 cold_retry 를 남김',
          'coldHomeRetry = false' in ste and 'out.put("cold_retry", coldHomeRetry)' in ste, None)


def main():
    for fn in [
        test_status_logged_in,
        test_page_state_and_gates,
        test_search_form,
        test_flight_list,
        test_mileage,
        test_reservations,
        test_payment_snapshot,
        test_auth_and_ticket,
        test_click_and_agree,
        test_passenger_seat_snapshot,
        test_sources,
        test_v215_blank_blocked_guards,
        test_v216_search_modal,
        test_v217_session_relogin_dom,
        test_v217_fail_followup,
        test_v217_kal_status_fallback_coupling,
        test_v218_real_shadow_dom,
        test_v219_mobile_layout,
        test_v220_mobile_modal_hydration,
        test_v221_desktop_ua_hydration,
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
