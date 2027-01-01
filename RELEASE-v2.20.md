## v2.20 — 대한항공 모바일 예매 검색 폼 보정 (`kal-search` 모달·자동완성·좌석등급)

모바일(휴대폰) 레이아웃에서 `kal-search` 가 출발지를 고르지 못하고 `search_form_not_filled` 로 끝나던 문제를 보정했습니다.
실기기(v2.19) `modal_steps` 와 DOM 스냅샷을 근거로 했습니다.

### 실측으로 확인한 원인 (v2.19 Z폴드8 · `kal-search GMP CJU 2027-09-14 --award --adults 1`)

- 모바일 예매 화면은 KDS 웹컴포넌트(`kds-fromto_1`·`kds-dateinput_1`·`kds-class_1`·`kds-passenger_1`·
  `kds-dialog_1`·`kds-autocomplete_1`)가 **hydrate 되지 않은 채로** 그려집니다.
  (실측 스냅샷에서 `hydrated` 클래스가 붙은 요소는 달력의 버튼 2개와 체크박스 하나뿐이었습니다.)
- 그래서 `open_origin` 이 `kds-fromto_1` 을 눌렀지만 **빈 요소**라 아무 일도 일어나지 않았고(`clicked: true`,
  `modal_steps` 의 `open_destination` 도 같은 상태), 공항 검색 모달(`#airportModal`) 안의 `kds-autocomplete` 에는
  입력칸이 없어 `type_origin: typed:false`, `pick_origin: clicked:false` 로 끝났습니다.
- 좌석 등급 모달(`#seatModal`)에도 라디오 라벨이 없어 `pick_cabin: clicked:false` 였습니다.
- 달력은 12달이 한 번에 렌더되어 `date_depart_0` 이 정상 클릭됐고(`14 14일, 화요일, 공휴일 , 가는 날 선택됨`),
  제출 버튼은 `div.booking-gate__button`("항공편 검색")으로 존재합니다.

### 수정 (`KoreanAirWebEngine.kt`)

- **`KAL_MODAL_OPEN_JS` (신규)**: 모달이 실제로 열렸는지(`kds-dialog_1[is-open="true"]`·대화상자 크기·패널 크기)와
  내용이 준비됐는지(공항: 자동완성 입력칸, 좌석: 라디오 라벨, 달력: 날짜 셀)를 봅니다.
- **`KAL_HYDRATE_KICK_JS` (신규)**: `customElements.upgrade` 로 업그레이드를 한 번 시도하고,
  `hydrated` 수·그림자 버튼·자동완성 입력칸·모바일 레이아웃 여부를 `modal_steps.hydrate_kick` 에 남깁니다.
- **`KAL_OPEN_FIELD_JS`**: 필드를 누를 후보(그림자 버튼 → `kds-*_1` → 호스트 행 → 글자 폴백)를 **순서대로** 만들고
  `__TRY__` 인덱스로 하나씩 누릅니다. 누를 때 `pointerdown`·`mousedown`·`click`·`mouseup` 을 보내고
  `scrollIntoView` 로 화면에 올립니다. 모달 열림 판정은 필드별 모달 범위(`#airportModal`·`#seatModal`·`#passengerModal`)로 좁혔습니다.
- **Kotlin `openFieldWithRetry()`**: 후보를 차례로 눌러 보고 `KAL_MODAL_OPEN_JS` 로 열림을 확인하며 다음 후보로 넘어갑니다.
- **Kotlin `pickAirportModal()`**: 모달이 열리면 자동완성 입력칸이 나타날 때까지 최대 2.2초 기다린 뒤(지연 hydrate),
  코드 입력 → 목록에서 항목 클릭(늦게 뜨는 경우 몇 번 더 확인) → 도시명으로 재입력 → `모든 지역 보기` 전체 목록 폴백
  순으로 시도합니다.
- **`KAL_PICK_AIRPORT_JS`**: `#airportModal` 안쪽을 shadow 경계까지 훑어(`role=combobox`·`ui-form-field__item-element`·
  placeholder `도시, 공항`) 입력칸을 찾고, `focusin`·`input`(InputEvent)·`change`·`keydown/keyup` 을 보냅니다.
  항목은 `[role="option"]`·`.ui-autocomplete__list-item` 우선, 없으면 모달 안 버튼·li 글자에서 코드/도시명을 찾습니다.
- **`KAL_AIRPORT_TOTAL_JS` (신규)**: `모든 지역 보기` → `대한민국` → 도시 이름 클릭 폴백.
- **`KAL_PICK_CABIN_JS`**: `#seatModal`/`#bookingSeatModal`/`.ui-class__dialog` 을 깊은 탐색으로 찾고,
  라디오 라벨·`[role=radio]`·`kds-radio-group_1` 안 선택지에서 등급을 고른 뒤 `저장 및 닫기`·`선택`·`확인` 버튼을 누릅니다.
  Kotlin `pickCabinModal()` 은 모달 열기 재시도와 선택 반복(최대 4회)을 합니다.
- **`KAL_PICK_AIRPORT_JS`·`KAL_OPEN_FIELD_JS`·`KAL_PICK_CABIN_JS` 의 데스크톱 경로**(그림자 버튼 `ui-fromto__button`·
  `ui-booking-tool__button`, `label.ui-radio__label` 등)는 그대로 유지합니다.
- `KAL_STATUS_JS`·`KAL_MILEAGE_JS`·`KAL_MOBILE_LOGIN_JS`·`verifyMobileLogin()` 은 변경 없습니다(v2.19 로그인 확인·마일리지 파싱 유지).
- 공항 검색 항목은 `[K19]` 회귀 테스트로 가짜 값만 넣어 고정했습니다.
- 버전 `versionCode 28 → 29`, `versionName "2.19" → "2.20"`.

### 호환성

- 쿠팡·네이버 WebView 엔진, `JobRunner`, FCM, 인앱 업데이트(`GitHub Releases`), v2.14 상단 슬림 바 UI 는 변경 없습니다.
- `kal_*` 8종 액션과 `kal_issue` 안전 게이트(`needs_confirm` / `awaiting_user_auth` / 민감값 거부)는 그대로입니다.
- Apps Script(`Code.gs`)는 변경 없음 — 재배포 불필요.

### 검증

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **345검사 통과 / 실패 0**
  ([K19] 모바일 공항 모달 지연 hydrate 회귀 19검사 추가 — 미 hydrate 상태 후보 순회·이벤트·모달 판정·입력 불가,
  hydrate 후 shadow combobox 입력·`role=option` 선택, 모바일 좌석등급 선택, 전체 목록 폴백)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **555검사 통과 / 실패 0**
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **206검사 통과 / 실패 0**
- Apps Script 큐: `python3 apps-script/tests/queue_test.py` → **39/39 통과**
- APK: `versionCode 29` · `versionName 2.20` · `zipalign -c -p 4` OK · `apksigner verify` → `Verifies` (v2 true)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673…3fa2`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(초기 스크립트 URL·토큰 비움). dex·resources 에서 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정·회원번호·실명 **0건**
  - `coupang-bridge-v2.20.apk` 2,992,369B · md5 `8477ceb9601968592c57542132852671` ·
    sha256 `fb56607c899c16d818a3cfcfd4f5462ce59a9dfa7dd442d9d101ac03261ea826`

### 업데이트 방법

앱 화면에서 **`설정 ▾` → `업데이트 확인`** 을 누르면 새 버전을 내려받아 설치 화면이 열립니다.
또는 GitHub Releases `v2.20` 의 `coupang-bridge-v2.20.apk` 를 받아 덮어쓰기 설치하면 됩니다.
기존 설정(토큰·스크립트 URL·로그인 쿠키)은 그대로 유지됩니다.

### 실기기 확인 안내

v2.19 설치 후에도 모바일 예매 화면의 KDS 컴포넌트가 hydrate 되지 않는다면, v2.20 은
① 필드를 누를 대상을 바꿔 가며 모달 열림을 확인하고(최대 3개 후보) ② 열린 뒤 입력칸이 나타날 때까지 기다리며
③ 입력·선택이 안 되면 `모든 지역 보기` 전체 목록으로 우회합니다.
설치 뒤 `kal-search GMP CJU 2027-09-14 --award --adults 1 --raw` 결과의 `modal_steps` 중
`hydrate_kick`(hydrated 수)·`open_origin_state_0..2`·`airport_ready_origin`·`pick_origin_0` 을 보면 어디까지 진행됐는지 확인할 수 있습니다.
그래도 열리지 않으면 `hydrate_kick.hydrated` 가 0~3 에 머무는지가 판단 근거가 됩니다(웹컴포넌트 정의 자체가 로드되지 않는 경우).
