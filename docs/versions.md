# 쿠팡 모바일 브리지 버전 이력 (공개 저장소용)

v1.3~v2.12 의 자세한 변경·빌드 기록은 `README.md` 의 각 버전 절과 「변경 이력」 표,
`android-app/BUILD-NOTES.md` 에 있습니다. 이 문서는 새 버전부터 따로 모읍니다.

## v2.21 (2027-01-01) — 대한항공 `kal-search` 한정 데스크톱 UA 전환 · KDS hydrate 대기 · 콜드 재로드 가드

**버전**: `versionName` `"2.21"`, `versionCode` 30 (v2.20 의 29 → 30)

### 변경

- v2.20 실기기(`job_20270101_192345_0423`)에서 모바일 예매 화면은 KDS 컴포넌트가 `hydrated: 3` 에 고정되고
  `fromto_button: 0`, `autocomplete_input: 0`, `mobile: true` → `search_form_not_filled`. 데스크톱 UA 로 열어
  v2.18 에서 실측한 데스크톱 shadow DOM 경로를 타도록 `kal-search` 동안만 UA 를 전환합니다.
- `KoreanAirWebEngine.desktopUserAgent()`(신규): 현재 WebView UA 의 `Chrome/<버전>` 을 그대로 써서
  `Windows NT 10.0 … Chrome/<버전> Safari/537.36` 데스크톱 UA 생성(못 찾으면 `130.0.0.0`).
- `applyDesktopUserAgent()`·`restoreDesktopUserAgent()`(신규): `kal-search` 진입 시 메인 스레드에서
  `userAgentString`·`useWideViewPort=true`·`loadWithOverviewMode=true` 적용, 원래 UA·설정을 스냅샷에 보관해
  `finally` 에서 원복. 전환 실패 시 모바일 UA 유지. 다른 `kal_*` 작업·쿠팡·네이버는 원래 모바일 UA 그대로.
- `KAL_DESKTOP_HYDRATE_JS`(신규): `document.querySelectorAll('[class*="hydrated"]').length`·shadow 깊은 `.hydrated` 수·
  `fromto_button`(`button.ui-fromto__button`)·`autocomplete_input`(`input[role="combobox"]`·`ui-form-field__item-element`)·
  `mobile`·`desktop_ua`(페이지 `navigator.userAgent`)·`ua_preview`.
- `waitForDesktopHydration()`·`hydratedReady()`(신규): `booking/search` 로드 뒤 `hydrated > 5` 또는 `fromto_button > 0` 까지
  최대 10초(`HYDRATE_WAIT_MS`) 대기. 데스크톱 UA 가 아니면 1회만 확인.
- `modal_steps` 첫 단계 `desktop_ua` 에 `desktop_ua_active`·`ua_preview`·`hydrated_after_load`·`hydrated_deep`·
  `fromto_button`·`autocomplete_input`·`mobile_layout`·`page_desktop_ua`·`page_ua_preview`·`ready`·`waited_ms` 기록.
  성공·오류 응답 최상위에도 `desktop_ua_active`·`ua_preview`.
- `ensureKalPage()` 콜드 about:blank 가드: 홈이 `about:blank`/빈 URL 이면 1회만 재로드해 최대 10초(`COLD_RETRY_WAIT_MS`) 대기,
  `kal_status` 응답에 `cold_retry`. v2.20 실기기 콜드 첫 호출 `page_not_loaded` 1회 완화.
- `run_koreanair_tests.py` [K20] 28검사 추가, 버전 검사 2.21/30 갱신(`run_tests.py`·`run_naver_tests.py` 포함).

### 검증

- 대한항공 **373 / 0** ([K20] 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**
- APK `/workspace/downloads/coupang-bridge-v2.21.apk` (2,996,997B, md5 `baf45a4238c1d4c7c6372a0eb9a7fd9b`,
  sha256 `eefe9c08f1929c8a5aa06b726e90f0f3878e4ace057fb034f36204ae4b6139c1`),
  `versionCode='30' versionName='2.21'`, zipalign OK, apksigner Verifies(v2), 인증서 SHA-256 `2d325673…3fa2`(v2.16~동일), 비밀값 스캔 0건.

## v2.20 (2027-01-01) — 대한항공 모바일 `kal-search` 보정 (모달 열림 재시도·지연 hydrate 대기·자동완성·좌석등급)

**버전**: `versionName` `"2.20"`, `versionCode` 29 (v2.19 의 28 → 29)

### 변경

- v2.19 실기기(`job_20270101_183504_0401`)에서 `open_origin` 은 `kds-fromto_1` 을 눌렀지만 그 요소가 비어 있어
  (hydrate 전) 아무 일도 일어나지 않았고, `#airportModal` 의 `kds-autocomplete` 에 입력칸이 없어
  `type_origin: typed:false` → `search_form_not_filled` 로 끝났습니다.
- `KAL_MODAL_OPEN_JS`(신규): 모달 열림(`kds-dialog_1[is-open=true]`·대화상자·패널 크기)과 내용 준비
  (공항 자동완성 입력칸·좌석 라디오 라벨·달력 셀)를 판정.
- `KAL_HYDRATE_KICK_JS`(신규): `customElements.upgrade` 시도 + `hydrated` 수·그림자 버튼·자동완성 입력칸·모바일 여부를
  `modal_steps.hydrate_kick` 에 기록.
- `KAL_OPEN_FIELD_JS`: 후보(그림자 버튼 → `kds-*_1` → 호스트 행 → 글자 폴백)를 순서대로 만들고 `__TRY__` 인덱스로
  하나씩 `pointerdown`·`mousedown`·`click`·`mouseup`(scrollIntoView 포함)으로 누릅니다. 열림 판정은 필드별 모달 범위로 좁힘.
- Kotlin `openFieldWithRetry()`·`pickAirportLoop()`·`pickAirportFromTotal()`: 후보를 차례로 누르며 열림 확인,
  열린 뒤 자동완성 입력칸 대기(최대 2.2초) → 코드 입력 → 목록 클릭(재시도) → 도시명 재입력 → `모든 지역 보기` 폴백.
- `KAL_PICK_AIRPORT_JS`: `#airportModal` 깊은 탐색으로 combobox 입력칸을 찾아 `focusin`·`input`·`change`·`keydown/keyup`
  전송, `[role=option]`/`.ui-autocomplete__list-item` 우선 클릭, 없으면 모달 버튼·li 글자로 폴백.
- `KAL_AIRPORT_TOTAL_JS`(신규): `모든 지역 보기` → `대한민국` → 도시 이름 클릭 폴백.
- `KAL_PICK_CABIN_JS`: 모달을 깊은 탐색으로 찾아 라벨·`[role=radio]`·`kds-radio-group_1` 에서 등급 선택 후
  `저장 및 닫기`·`선택`·`확인` 클릭. `pickCabinModal()` 은 열기 재시도·선택 반복(최대 4회).
- 데스크톱 경로(그림자 버튼·라디오 라벨)와 v2.19 로그인 확인(`kal-status`·`kal-mileage`)은 그대로 유지.

### 검증

- 대한항공 **345 / 0** ([K19] 모바일 공항 모달 지연 hydrate 회귀 19검사 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**
- APK `/workspace/downloads/coupang-bridge-v2.20.apk` (2,992,369B, md5 `8477ceb9601968592c57542132852671`,
  sha256 `fb56607c899c16d818a3cfcfd4f5462ce59a9dfa7dd442d9d101ac03261ea826`),
  `versionCode='29' versionName='2.20'`, zipalign OK, apksigner Verifies(v2), 인증서 SHA-256 `2d325673…3fa2`(v2.16~동일), 비밀값 스캔 0건.

## v2.19 (2027-01-01) — 대한항공 모바일 레이아웃 보정 (로그인 확인·예매 검색 폼)

**버전**: `versionName` `"2.19"`, `versionCode` 28 (v2.18 의 27 → 28)

### 변경

- 모바일 실기기 스냅샷으로 확인한 모바일 전용 DOM 구조를 반영했습니다.
  - 모바일 `kc-global-header` shadow 는 비어 있고 로그인/로그아웃 버튼·마이페이지 패널이 없습니다.
  - 모바일 예매 검색 폼은 `div.booking-gate__tool-basic -date/-passenger/-class` 와
    `ke-kds-airport-selector.booking-gate__tool-basic.-fromto` 로 그려지며, 안쪽 `kds-*_1` shadow 버튼이
    아직 없는 상태가 있습니다. 달력은 12달이 한 번에 렌더(td 글자 날짜), 제출은 `div.booking-gate__button`.
- `KAL_STATUS_JS`: `header_rendered`·`mobile_layout` 반환.
- `status()`·`verifyMobileLogin()`·`KAL_MOBILE_LOGIN_JS`: 헤더가 없는 모바일에서는 마일리지 화면
  (`.mileage-my__point`)으로 로그인 여부를 판정(로그인 화면 이동·'로그인이 필요' 문구면 로그인 안 됨).
  `status` 타임아웃 60초(엔진 기본값·JobRunner 상한·앱 상태 버튼).
- `KAL_OPEN_FIELD_JS`: shadow 버튼이 없으면 모바일 필드 행(`kds-fromto_1`·`kds-dateinput_1`·`kds-class_1`·
  `kds-passenger_1` → 상위 컨테이너)을 누르고, 이미 열린 모달(`kds-dialog_1[is-open=true]`)은 이어 씁니다.
- `KAL_CLICK_TEXT_JS`: `div.booking-gate__button` 제출 후보 우선.
- `mockdom.js`: 밑줄 태그(`kds-fromto_1` 등) 선택자 지원.

### 검증

- 대한항공 **326 / 0** ([K18] 모바일 레이아웃 회귀 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**
- APK `/workspace/downloads/coupang-bridge-v2.19.apk` (2,985,213B, md5 `30bec572bd5d84b74fe0493037161bae`,
  sha256 `58b0989a92ab51e0826c01e46410b5a284123d84df202d742d9f453079c7488f`), `versionCode='28' versionName='2.19'`,
  zipalign OK, apksigner Verifies(v2), 인증서 SHA-256 `2d325673…3fa2`(v2.16~v2.18 동일), 비밀값 스캔 0건.

## v2.18 (2027-01-01) — 대한항공 실측 shadow DOM 파싱·검색 폼 정상 동작

**버전**: `versionName` `"2.18"`, `versionCode` 27 (v2.17 의 26 → 27)

### 변경

- `KoreanAirWebEngine.kt` 의 대한항공 JS 전반을 **shadow DOM 깊은 탐색**(deepAll/dq/vtext)으로 보강.
  실측: 대한항공은 Stencil 웹컴포넌트(`kds-*`·`ke-*`)를 쓰고 실제 버튼·입력이 shadow 안에 있습니다.
- `kal_status`: shadow 헤더의 로그아웃/로그인 버튼 판정 유지, 마이페이지 패널 `.mygroup__*` 에서
  회원명(`a.mygroup__name-link`)·회원 번호(`.mygroup__value`, 보조문구 `_hidden` 제외)·등급(`strong.mygroup__bold`) 파싱.
- `KAL_OPEN_MY_JS`·`KAL_MYGROUP_JS`·`readMyPanel()`: 로그인 상태에서 `button#my-panel-btn`(shadow)을 눌러
  패널을 열고 `-loading` 해제 대기(최대 7초) 후 값을 읽고 다시 닫습니다.
- `kal_mileage`: `.mileage-my__box` 카드(`.mileage-my__tit` + `.mileage-my__point`) 파싱, SPA 대기 8초 → 25초,
  '사용 가능' 항목이 없으면 보유값으로 안내(`available_source=inferred_from_total`), 등급은 패널에서 보탬.
- `kal_search`: `kds-fromto`/`kds-dateinput`/`kds-class`/`kds-passenger` shadow 버튼 열기, `#airportModal`
  shadow combobox 입력·`role=option` 선택, `#quickCalendarModal` 두 달 블록에서 날짜 셀 선택(2달씩 이동 "다음 2달"/"지난 2달"),
  `#seatModal` 라디오 라벨+저장 및 닫기, `KAL_PICK_PASSENGER_JS`(탑승객 스핀 버튼), `kds-button` shadow 제출 버튼.
  모두 실측 DOM 우선 + 구형 DOM 폴백.
- `KAL_DOM_SNAPSHOT_JS`: shadow 안 버튼·입력·글자까지 포함하는 깊은 스냅샷.
- `js-tests/mockdom.js`: 선언적 shadow DOM(`<template shadowrootmode="open">`), `matches`, 하이픈 태그 선택자, shadow host innerText 지원.

### 검증

- 대한항공 **307 / 0** ([K17] 실측 shadow DOM 회귀 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**
- debug APK `/workspace/downloads/coupang-bridge-v2.18-debug.apk` (2,982,697B, md5 `313a115ab16ebe7057ef4cc4bbd82005`,
  sha256 `6acff089d8e9eda9f787a0c31d9fe7e91dd41ed686754361e2d920f389f8af71`), `versionCode='27' versionName='2.18'`,
  zipalign OK, apksigner Verifies(v2), 인증서 SHA-256 `2d325673…3fa2`(v2.16·v2.17 동일), 비밀값 스캔 0건.

## v2.14 (2026-12-23) — 슬림 상단 바·설정/로그 접기·스크롤

**버전**: `versionName` `"2.14"`, `versionCode` 23 (v2.13 의 22 → 23)

### 변경

- `android-app/app/src/main/res/layout/activity_main.xml`
  - 슬림 상단 바(`topBar`): 왼쪽 `tvHeaderSummary`(버전 · FCM · 대한항공 한 줄 요약), 오른쪽 `btnToggleSettings`(`설정 ▾` / `접기 ▴`).
  - 한 줄 빠른 조작 바(`quickBar`): `btnQuickCoupang` · `btnQuickNaver` · `btnQuickKal` · `btnQuickBack` · `btnQuickReload`.
  - 기존 설정 패널 전체를 `MaxHeightScrollView`(`settingsScroll`) 안으로 넣음(기본 `gone`, 화면 높이 50% 안에서 스크롤).
  - 하단 로그 바(`logBar`) + `btnToggleLog`(`로그 ▾` / `로그 숨김`). `tvLog` 는 기본 `gone`.
  - 기존 버튼 ID·`tv*`·`swServer`·`webContainer` 모두 보존.
- `MaxHeightScrollView.kt` (신규): `onMeasure` 에서 화면 높이의 `maxHeightRatio`(0.50)로 높이를 제한하는 ScrollView.
- `Prefs.kt`: `settings_collapsed`·`log_collapsed` 키 추가(둘 다 기본 `true` = 접힘). `settingsCollapsed()`·`setSettingsCollapsed()`·
  `logCollapsed()`·`setLogCollapsed()`.
- `MainActivity.kt`: 저장된 접힘 상태 복원, `btnToggleSettings`/`btnToggleLog` 토글, `collapseSettingsForWeb()`
  (쿠팡·네이버 로그인·대한항공 로그인/홈·장바구니·빠른 조작 바 등 페이지를 여는 버튼을 누르면 설정 패널 자동 접힘),
  헤더 요약 갱신, 빠른 조작 바 5버튼 연결. `로그 지우기`(`btnClearLog`)는 기존 그대로.
- `strings.xml`: `header_summary`·`settings_show`·`settings_hide`·`log_show`·`log_hide`·`log_label`·`quick_*` 등.
- `colors.xml`: `log_button`.
- `js-tests/run_tests.py`: `test_v214_collapsible_ui_source` 20검사 추가 (83 시나리오 555검사).

### 검증

- 쿠팡 회귀: **555검사 통과 / 실패 0** · 네이버 회귀: **206검사 통과 / 실패 0** · 대한항공 회귀: **199검사 통과 / 실패 0** · Apps Script: **39/39 통과**
- 빌드: `/workspace/.android-build` 툴체인, `local-script.properties` 비운 상태로 `assembleRelease assembleDebug -x lintVitalRelease` → **BUILD SUCCESSFUL**
- APK: `/workspace/downloads/coupang-bridge-v2.14.apk` (2,343,331B, md5 `049c2ffb3d33fa884ca8313413b719a1`,
  sha256 `87cece60e7994c9d8b38a8f2ad96ebe8ad6d7e3bb8665502c26da1dd1346dbab`), `apksigner verify` → `Verifies`(v2·v3 true),
  `aapt dump badging` → `versionCode='23' versionName='2.14'`, 인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~와 동일 — 덮어쓰기 설치 가능)
- 비밀값 미포함 확인: dex·resources 에서 `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**
- 디버그 APK: `/workspace/downloads/coupang-bridge-v2.14-debug.apk` (2,951,913B, md5 `2bb6737fbd0ccf79f7119d0ad90f1be5`)

## v2.13 (2026-12-23) — 대한항공 브리지 추가: 예약·발권

**버전**: `versionName` `"2.13"`, `versionCode` 22 (v2.12 의 21 → 22)

### 추가

- `android-app/app/src/main/java/com/hoeunworks/coupangbridge/KoreanAirWebEngine.kt` (신규)
  - 대한항공(`https://www.koreanair.com/`) 예약·발권 엔진. 쿠팡/네이버와 같은 WebView·쿠키 세션을 씁니다.
  - `kal_status`: 로그인 여부, 회원명·스카이패스 번호(마스킹), 등급, 현재 URL
  - `kal_search`: 편도/왕복 검색(일반 유상 / 보너스 마일리지) → 편명·출도착시각·공항·운임/마일리지·잔여석·매진
  - `kal_mileage`: 보유/사용 가능 마일리지, 회원 등급, 소멸 예정 마일리지
  - `kal_reservations`: 내 예약 목록(PNR·e-티켓 180-…·구간·일시·상태·발권 여부) / 비회원 조회(PNR+출발일+이름)
  - `kal_book_prepare`: 항공편·운임 선택 → 탑승객(성명/생년월일/성별/연락처) → 좌석/부가서비스 → 결제 직전 스냅샷
    (최종 금액, 운임/유류할증료/세금 내역, 마일리지 사용, 환불/변경 규정, 여정)
  - `kal_issue`: 예약·발권.
    - `confirm: true` 없으면 결제 버튼을 누르지 않고 `status: "needs_confirm"` + 최종 금액/구간 요약 반환
    - `confirm: true` 이고 카드 입력칸·비밀번호칸·보안키패드·3DS iframe·간편인증 문구 등 사용자 직접 인증이
      필요한 화면이면 `status: "awaiting_user_auth"` 로 핸드오프(앱 전면 WebView + 알림)
    - 발권 완료 화면이면 `status: "ticketed"` + PNR·전자항공권 번호(180-XXXXXXXXXX)·구간·상태 반환
  - `kal_navigate`: 대한항공 도메인 화면 이동(back/reload/home/login/mileage/reservations/booking)
  - `kal_dom_snapshot`: 실기기 튜닝용 안전 스냅샷. 입력칸 value 는 민감 필드 전부 `***` 마스킹
- `KalAuthHandoff.kt` (신규): `awaiting_user_auth` 핸드오프. 채널 `kal_auth`(IMPORTANCE_HIGH) 알림 +
  `MainActivity.onNewIntent`(`EXTRA_KAL_AUTH`) 로 앱을 전면으로 열어 사용자가 직접 인증을 마치게 함.
  발권 완료(`ticketed`)면 알림 해제.
- `may-client/koreanair_bridge.py` (신규): `kal-status`·`kal-search`·`kal-mileage`·`kal-reservations`·
  `kal-book-prepare`·`kal-issue`(`--confirm`)·`kal-navigate`·`kal-dom-snapshot`. `--legacy` 는 Apps Script
  재배포 전 경로(`health`/`search`+site/`open`+site). 민감값 키는 클라이언트에서도 먼저 거부.
- UI(`MainActivity.kt`, `activity_main.xml`, `strings.xml`): `대한항공 로그인`·`대한항공`·`대한항공 상태` 버튼과
  상태줄(`tvKal`). 결제·인증 화면을 보는 동안은 WebView 유휴 절전을 막음(`kalKeepAwake`).
- `BridgeState.kt`: `kalLogin`·`kalCookieCount`·`kalLoginCheckedAt`·`kalMemberNameMasked`·`kalSkypassMasked`·
  `kalTier`·`kalPageUrl`·`kalPendingAuth`·`kalSnapshot()`. `snapshot()` 에 `koreanair` 추가.
- `JobRunner.kt`: `isKalJob`(`kal_*` 또는 `site=koreanair`)·`runKalJob`(엔진 호출, 핸드오프 요청/해제)·
  `health` 에 `koreanair`·`typeLabel`/`summarizeKal`.
- `apps-script/Code.gs`: ALLOWED_TYPES 에 `kal_*` 8종, `KAL_TYPES`, `normalizeSite_`(site=koreanair),
  `summarize_` 의 kal 요약, `health` 의 `sites.koreanair`·`koreanair_note`. **재배포 필요**.
- `apps-script/tests/queue_test.py`: 대한항공 10검사 추가 → 39/39.

### 안전 원칙

- 카드번호·CVC·비밀번호·PIN 등 민감값은 파라미터로 받지 않고(거부: `sensitive_input_rejected`), 로그·큐·응답·
  DOM 스냅샷에 평문으로 남기지 않습니다. 회원명·스카이패스 번호·탑승객 이름은 마스킹합니다.
- `kal_issue` 의 결제 클릭은 `confirm: true` 이고 사용자 직접 인증이 필요 없는 화면일 때만 일어납니다.
  결제 버튼을 누른 뒤 완료 화면을 확인하지 못하면 `ticketing_unconfirmed` + `payment_clicked: true` 로 보고하고
  자동으로 다시 누르지 않습니다.

### 검증

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **199검사 통과 / 실패 0**
  ([K1]~[K15] 목업 DOM JS 시험, [K16] 소스·UI·Code.gs·클라이언트·버전 연결 검사)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **535검사 통과 / 실패 0** (버전 검사만 2.13/22)
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **206검사 통과 / 실패 0**
- Apps Script 큐: `python3 apps-script/tests/queue_test.py` → **39/39 통과**
- 빌드: `/workspace/.android-build` 툴체인(JDK 17 / Platform 35 / Build-Tools 35.0.0 / Gradle 8.10.2),
  `local-script.properties` 비운 상태로 `assembleRelease assembleDebug -x lintVitalRelease` → **BUILD SUCCESSFUL**
  (v2.12 와 같은 방식; 빌드 뒤 원본 복원)
- APK: `/workspace/downloads/coupang-bridge-v2.13.apk` (2,331,043B, md5 `8e91305b279136a60e5313fa0e890142`,
  sha256 `fcd6a86353ba2c62d2be517b82562e5d272679fb4ebafd0d99d7672bc315a270`),
  `apksigner verify` → `Verifies`(v2·v3 true), `aapt dump badging` → `versionCode='22' versionName='2.13'`,
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~v2.12 와 동일 — 덮어쓰기 설치 가능)
- 비밀값 미포함 확인: APK 안 dex·resources 에서 `script.google.com`·`coupang_8cdade`·`AKfycbxo`·`BRIDGE_TOKEN` **0건**
- 디버그 APK: `/workspace/downloads/coupang-bridge-v2.13-debug.apk` (2,941,273B, md5 `3eba2f6e3c80a8e85a3487f215674a94`)

### 실기기 전제

대한항공 실제 DOM 셀렉터(검색 폼 입력칸 name/id, 항공편 카드 구조, 탑승객 입력칸, 결제 화면 금액 표기)는 아직
실기기에서 실측하지 않았습니다. 각 파서는 여러 패턴을 함께 보며 실패 시 `diag`(버튼·입력칸·iframe 목록, 값 없음)를
돌려줍니다. 첫 실기기 사용 때 `kal-dom-snapshot` 으로 화면 구조를 읽어 셀렉터를 맞추는 튜닝을 전제로 합니다.
