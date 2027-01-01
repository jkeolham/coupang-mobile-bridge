## v2.21 — 대한항공 `kal-search` 한정 데스크톱 UA 전환 · KDS hydrate 대기 · 콜드 재로드 가드

모바일 WebView 레이아웃에서 `kal-search` 의 예매 검색 폼(KDS 웹컴포넌트)이 hydrate 되지 않아 공항·좌석 등급 모달을
열지 못하던 문제를 **`kal-search` 실행 동안만 데스크톱 User-Agent·PC 뷰포트로 전환**해 풀었습니다.
전환은 `try { … } finally { … }` 로 감싸 `kal-search` 가 끝나면(성공·실패·예외 모두) 원래 모바일 UA·WebSettings 로
그대로 되돌립니다. 쿠팡·네이버와 대한항공 `kal-status`·`kal-mileage` 등 다른 작업은 전혀 바뀌지 않습니다.

### 실측 근거 (Z폴드8 v2.20 · `kal-search GMP CJU 2027-09-14 --award --adults 1 --raw`)

- 모바일 레이아웃 예매 화면은 KDS 컴포넌트 10종이 `defined` 지만 **`hydrated: 3` 에 고정**(달력 버튼·체크박스뿐),
  `fromto_button: 0`, `autocomplete_input: 0`, `mobile: true` → `kds-fromto_1` 이 빈 요소라 공항 모달이 열리지 않고
  `open_origin_state_*` 가 모두 `open: false` → `search_form_not_filled`.
- 같은 `kal-status` 콜드 첫 호출이 `about:blank` 에 머물러 `page_not_loaded` 로 끝났고, 재호출은 통과했습니다.
- v2.18 에서 실측해 둔 **데스크톱 shadow DOM 경로**(`kds-fromto_1` shadow `button.ui-fromto__button`,
  `kds-autocomplete_1` shadow `input[role=combobox][placeholder="도시, 공항"]` → `li.ui-autocomplete__list-item[role=option]`,
  `#seatModal` 라디오 라벨)를 쓰기 위해 `kal-search` 동안만 UA 를 데스크톱으로 바꿉니다.

### 수정 (`KoreanAirWebEngine.kt`)

- **`desktopUserAgent(currentUa)` (신규)**: 현재 WebView 의 모바일 크롬 UA 에서 `Chrome/<버전>` 을 그대로 떼어
  `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/<버전> Safari/537.36`
  을 만듭니다. WebView 버전과 Chrome 버전이 어긋나지 않으며, 버전을 못 찾으면 `130.0.0.0` 을 씁니다.
- **`applyDesktopUserAgent()` · `restoreDesktopUserAgent()` (신규)**: `search()` 진입 시 메인 스레드에서
  `userAgentString`·`useWideViewPort = true`·`loadWithOverviewMode = true` 를 적용하고, **원래 UA·`useWideViewPort`·
  `loadWithOverviewMode` 값을 스냅샷에 보관**했다가 `finally` 에서 그대로 되돌립니다. 전환이 실패하면 모바일 UA 그대로 진행합니다.
- **`KAL_DESKTOP_HYDRATE_JS` (신규)**: `document.querySelectorAll('[class*="hydrated"]').length`, shadow 경계까지 센
  `.hydrated` 수, `button.ui-fromto__button` 수(`fromto_button`), `input[role="combobox"]`·`input.ui-form-field__item-element`
  수(`autocomplete_input`), 모바일 레이아웃 여부(`mobile`), 페이지 `navigator.userAgent` 가 데스크톱인지(`desktop_ua`),
  UA 앞부분(`ua_preview`)을 돌려줍니다(비밀값 없음).
- **`waitForDesktopHydration()` · `hydratedReady()` (신규)**: `booking/search` 로드 뒤 `hydrated > 5` 또는
  `fromto_button > 0` 이 될 때까지 최대 **10초**(`HYDRATE_WAIT_MS`, 350ms 폴링) 기다립니다.
  데스크톱 UA 로 열지 못했으면(모바일 레이아웃) 기다려도 hydrate 되지 않으므로 한 번만 확인하고 넘어갑니다.
- **`kal_search` 진단 (`modal_steps` 첫 단계 `desktop_ua`)**: `desktop_ua_active`, `ua_preview`, `hydrated_after_load`,
  `hydrated_deep`, `fromto_button`, `autocomplete_input`, `mobile_layout`, `page_desktop_ua`, `page_ua_preview`,
  `ready`, `waited_ms` 를 기록합니다. 성공·오류 응답 최상위에도 `desktop_ua_active`·`ua_preview` 를 싣습니다.
- **`ensureKalPage()` 콜드 재로드 가드**: 홈을 연 뒤에도 URL 이 `about:blank`(또는 빈 값)이면 홈을 **1회만** 다시 로드해
  최대 **10초**(`COLD_RETRY_WAIT_MS`) 기다립니다. `kal_status` 응답에 `cold_retry` 로 남깁니다.
- 기존 `kal_status`·`kal_mileage`·`kal_reservations`·`kal_book_prepare`·`kal_issue`·`kal_navigate`·`kal_dom_snapshot`
  흐름과 v2.20 모바일 모달 경로는 그대로 둡니다(모바일 UA 로 진행될 때만 기존 경로).
- 버전 `versionCode 29 → 30`, `versionName "2.20" → "2.21"`.

### 호환성

- 쿠팡·네이버 WebView 엔진, `JobRunner`, FCM, 인앱 업데이트(`GitHub Releases`), 상단 슬림 바 UI 는 변경 없습니다.
- `kal_*` 8종 액션과 `kal_issue` 안전 게이트(`needs_confirm` / `awaiting_user_auth` / 민감값 거부)는 그대로입니다.
- Apps Script(`Code.gs`)는 변경 없음 — 재배포 불필요.

### 검증

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **373검사 통과 / 실패 0**
  ([K20] 데스크톱 UA 전환/원복·hydrate 대기·진단·콜드 about:blank 재로드 회귀 28검사 추가 —
  모바일 미 hydrate 프로브(3/0/0), 데스크톱 hydrate 프로브(hydrated>5·fromto 2·combobox 1·navigator 판정),
  스냅샷 보관·복원 소스, `modal_steps.desktop_ua` 키, `ensureKalPage` 1회 재로드·`cold_retry`)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **555검사 통과 / 실패 0**
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **206검사 통과 / 실패 0**
- Apps Script 큐: `python3 apps-script/tests/queue_test.py` → **39/39 통과**
- APK: `versionCode 30` · `versionName 2.21` · `zipalign -c -p 4` OK · `apksigner verify` → `Verifies` (v2 true)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673…3fa2`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(초기 스크립트 URL·토큰 비움). dex·resources 에서 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정·회원번호·실명 **0건**
  - `coupang-bridge-v2.21.apk` 2,996,997B · md5 `baf45a4238c1d4c7c6372a0eb9a7fd9b` ·
    sha256 `eefe9c08f1929c8a5aa06b726e90f0f3878e4ace057fb034f36204ae4b6139c1`

### 업데이트 방법

앱 화면에서 **`설정 ▾` → `업데이트 확인`** 을 누르면 새 버전을 내려받아 설치 화면이 열립니다.
또는 GitHub Releases `v2.21` 의 `coupang-bridge-v2.21.apk` 를 받아 덮어쓰기 설치하면 됩니다.
기존 설정(토큰·스크립트 URL·로그인 쿠키)은 그대로 유지됩니다.

### 실기기 확인 안내

설치 뒤 `kal-search GMP CJU 2027-09-14 --award --adults 1 --raw` 결과의 `modal_steps` **첫 단계** `desktop_ua` 를 보면
전환이 실제로 먹었는지 한눈에 확인할 수 있습니다.

1. `desktop_ua_active: true` · `ua_preview` 에 `Windows NT 10.0 … Chrome/…` (전환이 실패하면 `false` · 모바일 UA 유지)
2. `page_desktop_ua: true` — 페이지 안 `navigator.userAgent` 까지 데스크톱으로 바뀌었는지
3. `hydrated_after_load`(> 5 기대) · `fromto_button`(2 기대) · `autocomplete_input`(1 기대) · `mobile_layout: false` · `ready: true`
4. 이어지는 `open_origin`·`pick_origin` 이 데스크톱 경로(`via: kds_fromto`, shadow `button.ui-fromto__button` → `#airportModal`
   combobox 입력 → `li.ui-autocomplete__list-item[role=option]`)로 진행되는지, 제출 후 `/booking/select-flight` 에서 `flights` 가 파싱되는지

`hydrated_after_load` 가 5 이하이고 `fromto_button: 0` 이면 데스크톱 UA 로도 페이지가 모바일 번들을 내려준 것이므로,
`page_ua_preview`·`page_desktop_ua` 와 함께 `kal_dom_snapshot` 으로 실제 DOM 을 확인해 다음 튜닝 근거로 삼습니다.
`kal-status` 첫 호출이 `page_not_loaded` 로 끝나면 응답의 `cold_retry: true` 여부로 재로드 가드가 돌았는지 확인할 수 있습니다.
