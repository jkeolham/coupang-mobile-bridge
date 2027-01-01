## v2.19 — 대한항공 모바일 레이아웃 보정 (로그인 확인·예매 검색 폼)

모바일(휴대폰) 레이아웃에서 대한항공 로그인 상태와 예매 검색 폼이 동작하도록 보정했습니다.
모바일 실기기 스냅샷으로 확인한 모바일 전용 DOM 구조를 반영했습니다.

### 실측으로 확인한 원인 (모바일 레이아웃이 데스크톱과 다른 점)

- **헤더가 없습니다.** 모바일 화면에서는 `kc-global-header` 의 shadow 가 비어 있고, 로그인/로그아웃 버튼과
  마이페이지 패널(`#my-panel-btn`·`.mygroup__*`)이 그려지지 않습니다. 그래서 화면 표시와 쿠키 이름 힌트만으로는
  로그인 여부를 판정하지 못해 `kal-status` 가 `logged_in: null` 로 나왔습니다.
  (마일리지 화면 `/my-mileage/overview` 는 모바일에서도 마일리지 카드가 정상 파싱됩니다.)
- **예매 검색 폼의 구조가 다릅니다.** 모바일 `booking/search?bookingType=A` 는
  `<div class="booking-gate__tool-basic -date / -passenger / -class">` 와
  `<ke-kds-airport-selector class="booking-gate__tool-basic -fromto">` 로 그려지고,
  그 안의 `kds-fromto_1`·`kds-dateinput_1`·`kds-class_1`·`kds-passenger_1` 컴포넌트의 shadow 가 비어 있어
  v2.18 이 찾던 `button.ui-fromto__button`·`button.ui-booking-tool__button` 이 없었습니다.
  그래서 `open_origin`/`open_destination` 이 `clicked: false` → `search_form_not_filled` 로 끝났습니다.
- **달력**은 12달 블록이 한 번에 렌더되고, 날짜 셀(`td.ui-datepicker__td.-available`) 안에
  `.ui-datepicker__td-date` span 없이 td 글자(`14 14일, 화요일`)로 날짜를 표시합니다.
- **제출**은 버튼 태그가 아니라 `<div class="booking-gate__button">항공편 검색</div>` 입니다.

### 수정 (`android-app/app/src/main/java/com/hoeunworks/coupangbridge/KoreanAirWebEngine.kt`)

- `KAL_STATUS_JS`: `header_rendered`(헤더가 그려졌는지)와 `mobile_layout` 을 함께 돌려줍니다.
- `status()` · 신규 `verifyMobileLogin()` · 신규 `KAL_MOBILE_LOGIN_JS`:
  헤더가 없는 모바일에서 화면 근거가 없으면 마일리지 화면을 열어 판정합니다.
  `.mileage-my__point` 에 숫자가 보이면 로그인됨(`mobile_mileage_page`),
  `/login` 으로 넘어가거나 '로그인이 필요' 안내만 보이면 로그인 안 됨(`mobile_login_redirect`·`login_required_text`).
  모바일 확인에 시간이 걸려 `status` 타임아웃을 60초로 늘렸습니다(엔진 기본값·JobRunner 상한·앱 상태 버튼).
- `KAL_OPEN_FIELD_JS`: shadow 버튼이 없으면 모바일 필드 행을 직접 누릅니다.
  `kds-fromto_1` → `kds-fromto` → `.booking-gate__tool-basic.-fromto` → `ke-kds-airport-selector` 순
  (날짜·좌석등급·탑승객도 같은 방식). 이미 열린 모달(`kds-dialog_1[is-open=true]` 또는 크기가 있는 대화상자)이
  있으면 다시 누르지 않고 이어 씁니다(`mobile_dialog_open` — 출발지 선택 뒤 도착지 모달로 이어지는 흐름).
- `KAL_CLICK_TEXT_JS`: 제출 후보로 `div.booking-gate__button` 을 우선합니다.
- `KAL_PICK_DATE_JS` 는 코드 변경 없이 모바일 12달 달력(td 글자 날짜)을 처리합니다(회귀 [K18] 로 고정).
- `android-app/js-tests/mockdom.js`: 밑줄 태그(`kds-fromto_1` 등) 선택자 지원.
- 버전 `versionCode 27 → 28`, `versionName "2.18" → "2.19"`.

### 호환성

- 데스크톱 레이아웃 경로(shadow 버튼 `ui-fromto__button`·`ui-booking-tool__button` 등)는 그대로 유지합니다.
  모바일 보정은 데스크톱 후보를 찾지 못했을 때만 탑니다.
- `kal_mileage`(보유·사용 가능 마일리지 파싱)는 변경 없습니다.
- 쿠팡·네이버 WebView 엔진, `JobRunner`, FCM, 인앱 업데이트(`GitHub Releases`), v2.14 상단 슬림 바 UI 는 변경 없습니다.
- `kal_*` 8종 액션과 `kal_issue` 안전 게이트(`needs_confirm` / `awaiting_user_auth` / 민감값 거부)는 그대로 유지했습니다.
- Apps Script(`Code.gs`)는 변경 없음 — 재배포 불필요.

### 검증

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **326검사 통과 / 실패 0**
  ([K18] 모바일 레이아웃 회귀 추가 — 헤더 없음·필드 행 열기·12달 달력·제출·마일리지 화면 로그인 확인)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **555검사 통과 / 실패 0**
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **206검사 통과 / 실패 0**
- Apps Script 큐: `python3 apps-script/tests/queue_test.py` → **39/39 통과**
- APK: `versionCode 28` · `versionName 2.19` · `zipalign -c -p 4` OK · `apksigner verify` → `Verifies` (v2 true)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673…3fa2`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(초기 스크립트 URL·토큰 비움). dex·resources 에서 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정·회원번호·실명 **0건**
  - `coupang-bridge-v2.19.apk` 2,985,213B · md5 `30bec572bd5d84b74fe0493037161bae` ·
    sha256 `58b0989a92ab51e0826c01e46410b5a284123d84df202d742d9f453079c7488f`
- 참고: 모바일 실기기에서 공항 검색 모달의 자동완성 입력칸이 hydrate 되는지, 출발지 선택 뒤 도착지 모달로 이어지는지는
  배포 후 스냅샷으로 한 번 더 확인이 필요합니다.

### 업데이트 방법

앱 화면에서 **`설정 ▾` → `업데이트 확인`** 을 누르면 새 버전을 내려받아 설치 화면이 열립니다.
또는 GitHub Releases `v2.19` 의 `coupang-bridge-v2.19.apk` 를 받아 덮어쓰기 설치하면 됩니다.
기존 설정(토큰·스크립트 URL·로그인 쿠키)은 그대로 유지됩니다.
