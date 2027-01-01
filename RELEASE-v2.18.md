## v2.18 — 대한항공 Shadow DOM 파싱·검색 폼 수정

2027-01-01 실측 DOM 기준으로 대한항공의 shadow DOM 파싱(`kal-status`·`kal-mileage`·`kal-dom-snapshot`)과 검색 폼 조작(`kal-search`)을 고쳤습니다.
직전 릴리즈 v2.16 이후의 v2.17 변경(대한항공 세션 유지·Keystore 자동 재로그인)도 함께 포함됩니다.

### 실측으로 확인한 원인 (v2.17 이 파싱·입력에 실패한 이유)

대한항공은 Stencil 기반 웹컴포넌트(`kds-*`, `ke-*`)를 쓰고, **실제 버튼·입력칸이 shadow DOM 안**에 있습니다.
`document.querySelectorAll` 은 shadow 경계를 넘지 못해 v2.17 의 셀렉터들이 전부 비어 있었습니다.

- `kal-status`: 헤더(`kc-global-header` → shadow → `kc-page-guard`) 안의 로그아웃 버튼·마이페이지 패널이
  보이지 않아 본문 글자와 쿠키 이름에만 의존했습니다. 회원명·회원 번호·등급은
  `button#my-panel-btn[aria-expanded]`(shadow) → 마이페이지 패널 `.mygroup__group-info.-member`
  (회원 등급 `strong.mygroup__bold`, 회원 번호 `.mygroup__value`, 회원명 `a.mygroup__name-link`)에 있고,
  로딩 중에는 `-loading` 클래스가 붙습니다.
- `kal-mileage`: SPA 렌더가 9초를 넘겼습니다(작업 종료 시 본문 25자 → 1분 뒤 701자). 또 마일리지 값은
  `div.mileage-my__box` 카드 안 `span.mileage-my__tit`(라벨) + `span.mileage-my__point`(값)이고
  "보유 마일리지 4,511" / "올해 만료 예정 마일리지 0" 만 있습니다(별도 '사용 가능' 항목 없음, 등급 없음).
- `kal-search` (`search_form_not_filled`):
  - 출발지/도착지 = `kds-fromto` shadow 안 `button.ui-fromto__button` 두 개(`-order1` "출발지 …", `-order3` "To 도착지")
  - 가는 날/오는 날 = `kds-dateinput` shadow 안 `button.ui-booking-tool__button` ("출발일 가는 날")
  - 좌석 등급 = `kds-class` shadow 안 `button.ui-booking-tool__button`
  - 탑승객 = `kds-passenger` shadow 안 `button.ui-booking-tool__button`
  - 공항 검색 모달 `#airportModal` → `kds-autocomplete` shadow 안 `input[role=combobox][placeholder="도시, 공항"]`,
    결과는 같은 shadow 안 `li.ui-autocomplete__list-item[role=option]` ("서울/김포, 대한민국 GMP")
  - 달력 `#quickCalendarModal` → `div.ui-datepicker__calendar` **두 달 블록**만 렌더
    (제목 `.ui-datepicker__calendar-month-text` "2027년 1월", 셀 `td.ui-datepicker__td.-available >
    span.ui-datepicker__td-date` "14", 셀 자체가 role=button). 이동은 shadow 버튼 "지난 2달"/"다음 2달" 로 2달씩.
    왕복은 출발일을 고른 뒤 달력이 열린 채 남아 바로 오는 날을 고르면 닫힙니다.
  - 좌석 등급 모달 `#seatModal` → `label.ui-radio__label` 일반석/프레스티지석/일등석 + `button.ui-dialog__button-close` "저장 및 닫기"
  - 탑승객 모달 `#passengerModal` → `button.ui-spin-button__button` "성인 탑승자 한 명 늘리기/줄이기" + `input.ui-spin-button__value`
  - 제출: `kds-button.ang-button` → shadow `button.ui-button.-basic.-cta` (버튼 글자는 host 의 "항공편 검색")
- 실검색 제출 후 도착: `https://www.koreanair.com/booking/select-flight/departure` (기존 flight 게이트와 일치)

### 수정 (`android-app/app/src/main/java/com/hoeunworks/coupangbridge/KoreanAirWebEngine.kt`)

- shadow 경계를 깊게 훑는 도우미(deepAll/dq/dqIn/vtext)를 각 KAL JS 블록에 넣었습니다
  (`vtext` 는 `_hidden`·`aria-hidden` 보조문구 제외 — "복사하기", "SKYTEAM" 등).
- `KAL_STATUS_JS`: shadow 안 로그아웃/로그인 버튼 판정 유지 + `.mygroup__*` 회원명·회원 번호·등급 파싱 추가(폴백 유지).
- 새 `KAL_OPEN_MY_JS`·`KAL_MYGROUP_JS` + Kotlin `readMyPanel()`: 로그인돼 있고 회원 정보가 비면
  마이페이지 패널을 열어 읽고(`-loading` 해제 대기 최대 7초) 다시 닫습니다. `status()` 와 `mileage()` 가 씁니다.
- `KAL_MILEAGE_PROBE_JS`·`KAL_MILEAGE_JS`: `.mileage-my__box` 파싱, 대기 8초 → **25초**, '사용 가능' 이 없으면
  보유값으로 안내(`available_source: inferred_from_total`), 등급은 마이페이지 패널에서 보탬.
- 검색 폼: `KAL_OPEN_FIELD_JS`(kds-fromto/dateinput/class/passenger), `KAL_PICK_AIRPORT_JS`(shadow combobox·option),
  `KAL_PICK_DATE_JS`(월 블록 2개·-disabled 무시·need_nav), `KAL_DATE_NAV_JS`("다음 2달"), `KAL_PICK_CABIN_JS`(라디오 라벨+저장),
  `KAL_CONFIRM_MODAL_JS`(달력 안만), `KAL_CLICK_TEXT_JS`(shadow 버튼 + host 글자) 모두 실측 DOM 우선·구형 DOM 폴백.
- 새 `KAL_PICK_PASSENGER_JS` + Kotlin `pickPassengerModal()` (성인 1 기본이 아니거나 소아·유아가 있을 때만).
- 왕복 날짜: `pickDateModal(..., openField, confirmAfter)` — 출발일 뒤 달력을 열어 둔 채 오는 날을 고릅니다.
- `KAL_SEARCH_FORM_JS`: 숨은 좌석등급 모달의 라벨을 직접 클릭하지 않도록 버튼 계열만 클릭.
- `KAL_DOM_SNAPSHOT_JS`: shadow 안 버튼·입력·글자까지 담도록 깊은 스냅샷으로 확장(마스킹 그대로).
- 버전 `versionCode 25 → 27`, `versionName "2.16" → "2.18"`.

### v2.17 에서 함께 들어온 변경

- 세션 유지: 대한항공 화면 로드 직후 `CookieManager.flush()` 로 쿠키를 디스크에 내려 앱 재시작 뒤에도 세션이 남습니다.
- Keystore 자동 로그인: 앱 화면의 '대한항공 로그인' 버튼을 길게 누르면 아이디·비밀번호를 입력해 저장/삭제할 수 있고,
  값은 AndroidKeyStore AES-256-GCM 키로 암호화해 암호문·IV만 앱 전용 저장소에 남깁니다(평문은 로그·응답·상태에 싣지 않음).
- 로그인 화면으로 떨어지면 저장된 자격증명으로 1회만 자동 재로그인을 시도하고, 보안문자·추가 인증이 보이면
  우회하지 않고 중단해 `login_required_manual` 로 돌립니다.
- Keep-Alive 핑: 포그라운드 서비스가 10분 간격으로 대한항공 세션을 확인합니다(작업 중·인증 핸드오프 중·로그아웃 상태에서는 건너뜀).
- `kal-status` 오탐 수정: 본문 '로그아웃' 글자만으로 로그인됨을 내던 폴백 경로를 제거하고, 로그인·로그아웃 버튼이 함께 보이면 미확인(null)으로 둡니다.
- 자동 재로그인 성공 뒤 로그인 리다이렉트로 잃은 원래 목표 URL을 다시 열어 원래 작업을 이어갑니다.

### 호환성

- 쿠팡·네이버 WebView 엔진, `JobRunner`, FCM, 인앱 업데이트(`GitHub Releases`), v2.14 상단 슬림 바 UI는 변경 없습니다.
- `kal_*` 8종 액션과 `kal_issue` 안전 게이트(`needs_confirm` / `awaiting_user_auth` / 민감값 거부)는 그대로 유지했습니다.
- Apps Script(`Code.gs`)는 변경 없음 — 재배포 불필요.

### 검증

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **307검사 통과 / 실패 0** ([K17] 실측 shadow DOM 회귀 추가 — 마일리지, 회원 패널, 검색 폼, 스냅샷)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **555검사 통과 / 실패 0**
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **206검사 통과 / 실패 0**
- Apps Script 큐: `python3 apps-script/tests/queue_test.py` → **39/39 통과**
- 테스트 목업(mockdom.js): 선언적 shadow DOM(`<template shadowrootmode="open">`)·`matches`·하이픈 태그 선택자·shadow host innerText 지원 추가.
- APK: `versionCode 27` · `versionName 2.18` · `zipalign -c -p 4` OK · `apksigner verify` → `Verifies` (v2 true)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673…3fa2`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(Apps Script URL·토큰 기본값 비움). dex·resources 에서 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·`coupang_8`·`ttolmany`·회원번호·실명 **0건**
  - `coupang-bridge-v2.18.apk` 2,982,697B · md5 `313a115ab16ebe7057ef4cc4bbd82005` ·
    sha256 `6acff089d8e9eda9f787a0c31d9fe7e91dd41ed686754361e2d920f389f8af71`
- 참고: 실기기에서 shadow DOM 접근(열린 shadow root)과 모바일 레이아웃의 헤더·마이페이지 패널 차이, 검색 폼 동작 확인은 배포 후 실측이 필요합니다.

### 업데이트 방법

앱 화면에서 **`설정 ▾` → `업데이트 확인`** 을 누르면 새 버전을 내려받아 설치 화면이 열립니다.
또는 GitHub Releases `v2.18` 의 `coupang-bridge-v2.18.apk` 를 받아 덮어쓰기 설치하면 됩니다.
기존 설정(토큰·스크립트 URL·로그인 쿠키)은 그대로 유지됩니다.
