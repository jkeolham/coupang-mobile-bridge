# 빌드 메모 (v2.21 대한항공 `kal-search` 한정 데스크톱 UA 전환 — 공개 배포 APK 로컬 빌드)

v2.20 실기기(`job_20270101_192345_0423`)에서 모바일 예매 화면 KDS 웹컴포넌트가 `hydrated: 3` 에 고정돼
`search_form_not_filled` 로 끝난 것을, `kal-search` 동안만 데스크톱 UA·PC 뷰포트로 전환해 해결했습니다.
`android-app/local-script.properties` 가 없는(설정값 빈) 상태로 빌드했습니다 — `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 빈 값.

- 변경: `KoreanAirWebEngine.kt` — 상수 `DESKTOP_UA_CHROME_FALLBACK`·`DESKTOP_UA_TEMPLATE`·`HYDRATE_WAIT_MS`(10초)·
  `COLD_RETRY_WAIT_MS`(10초), `desktopUserAgent()`(현재 UA 의 Chrome 버전 유지 → Windows 데스크톱 UA),
  `applyDesktopUserAgent()`·`restoreDesktopUserAgent()`(원래 UA·useWideViewPort·loadWithOverviewMode 스냅샷 보관 후
  `search()` finally 에서 원복), 신규 `KAL_DESKTOP_HYDRATE_JS`·`waitForDesktopHydration()`·`hydratedReady()`,
  `searchLocked` `modal_steps` 첫 단계 `desktop_ua`(`desktop_ua_active`·`ua_preview`·`hydrated_after_load`·
  `fromto_button`·`autocomplete_input` 등), `ensureKalPage()` about:blank 1회 재로드(최대 10초·`cold_retry`).
  `js-tests/run_koreanair_tests.py` [K20] 28검사 추가, 버전 검사 2.21/30 으로 갱신(run_tests.py·run_naver_tests.py 포함).
  `app/build.gradle.kts` `versionCode` 29 → **30**, `versionName` "2.20" → **"2.21"**
- 빌드: `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`,
  `/workspace/.android-build/gradle-8.10.2/bin/gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease clean assembleDebug`
  → **BUILD SUCCESSFUL in 26s** (clean 빌드)
- 검증: `aapt dump badging` → `versionCode='30' versionName='2.21'` · `zipalign -c -p 4` OK · `apksigner verify` → Verifies(v2 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v2.16~v2.20 과 동일)
- 비밀값 스캔 0건: dex·resources 안 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정(`ttolmany`·`jkeol.ham`)·`coupang_8`·실명 0건
  (`회원번호` 3건은 라벨 매칭용 정규식 문자열뿐, `jkeolham` 2건은 공개 저장소 URL)
- 결과물: `/workspace/downloads/coupang-bridge-v2.21.apk` (= `-debug.apk`, 2,996,997B, md5 `baf45a4238c1d4c7c6372a0eb9a7fd9b`,
  sha256 `eefe9c08f1929c8a5aa06b726e90f0f3878e4ace057fb034f36204ae4b6139c1`)
- 회귀: 대한항공 **373 / 0** ([K20] 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**

---

# 빌드 메모 (v2.20 대한항공 모바일 kal-search 보정 — 공개 배포 APK 로컬 빌드)

v2.19 실기기(`job_20270101_183504_0401`)에서 `kal-search` 가 `open_origin` 뒤 `search_form_not_filled` 로 끝난 것을
모바일 KDS 웹컴포넌트의 지연 hydrate 문제로 보고 보정했습니다.
`android-app/local-script.properties` 가 없는(설정값 빈) 상태로 빌드했습니다 — `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 빈 값.

- 변경: `KoreanAirWebEngine.kt` — 신규 `KAL_MODAL_OPEN_JS`·`KAL_HYDRATE_KICK_JS`·`KAL_AIRPORT_TOTAL_JS`,
  `KAL_OPEN_FIELD_JS` 후보 순회(`__TRY__`)·포인터/마우스 이벤트·모달 범위 판정, `KAL_PICK_AIRPORT_JS` 깊은 탐색 입력/선택,
  `KAL_PICK_CABIN_JS` 깊은 탐색·`선택` 버튼, Kotlin `modalOpenState`·`openFieldWithRetry`·`pickAirportLoop`·
  `pickAirportFromTotal`, `pickAirportModal`(2.2초 hydrate 대기·입력·선택·도시명 재입력·전체목록 폴백), `pickCabinModal`(재시도), 
  `searchLocked` `hydrate_kick` 단계. `js-tests/run_koreanair_tests.py` [K19] 19검사 추가, 버전 검사 2.20/29 로 갱신
  (run_tests.py·run_naver_tests.py 포함). `app/build.gradle.kts` `versionCode` 28 → **29**, `versionName` "2.19" → **"2.20"**
- 빌드: `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`,
  `/workspace/.android-build/gradle-8.10.2/bin/gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease clean assembleDebug`
  → **BUILD SUCCESSFUL in 38s** (clean 빌드)
- 검증: `aapt dump badging` → `versionCode='29' versionName='2.20'` · `zipalign -c -p 4` OK · `apksigner verify` → Verifies(v2 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v2.16~v2.19 와 동일)
- 비밀값 스캔 0건: dex·resources 안 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정·실명 0건
  (`회원번호` 3건은 라벨 매칭용 정규식 문자열뿐)
- 결과물: `/workspace/downloads/coupang-bridge-v2.20.apk` (= `-debug.apk`, 2,992,369B, md5 `8477ceb9601968592c57542132852671`,
  sha256 `fb56607c899c16d818a3cfcfd4f5462ce59a9dfa7dd442d9d101ac03261ea826`)
- 회귀: 대한항공 **345 / 0** ([K19] 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**

---

# 빌드 메모 (v2.19 대한항공 모바일 레이아웃 보정 — 공개 배포 APK 로컬 빌드)

모바일(휴대폰) 레이아웃 실기기 스냅샷 기준으로 `kal-status` 로그인 확인과 `kal-search` 예매 폼을 보정했습니다.
`android-app/local-script.properties` 가 없는(설정값 빈) 상태로 빌드했습니다 — `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 빈 값.

- 변경: `KoreanAirWebEngine.kt` — `KAL_STATUS_JS`(`header_rendered`·`mobile_layout`), 신규 `verifyMobileLogin()`·`KAL_MOBILE_LOGIN_JS`
  (마일리지 화면으로 모바일 로그인 판정), `status` 타임아웃 60초, `KAL_OPEN_FIELD_JS` 모바일 필드 행 클릭
  (`booking-gate__tool-basic`·`kds-fromto_1`·`kds-dateinput_1`·`kds-class_1`·`kds-passenger_1`, `mobile_<field>`·
  `mobile_dialog_open`), `KAL_CLICK_TEXT_JS` `booking-gate__button` 우선.
  `JobRunner.kt`·`MainActivity.kt` status 60초 상한. `js-tests/mockdom.js` 밑줄 태그 선택자 지원.
  `js-tests/run_koreanair_tests.py` [K18] 모바일 레이아웃 회귀 추가, 버전 검사 2.19/28 로 갱신.
  `app/build.gradle.kts` `versionCode` 27 → **28**, `versionName` "2.18" → **"2.19"**
- 빌드: `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`,
  `/workspace/.android-build/gradle-8.10.2/bin/gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease clean assembleDebug`
  → **BUILD SUCCESSFUL in 1m 7s** (clean 빌드)
- 검증: `aapt dump badging` → `versionCode='28' versionName='2.19'` · `zipalign -c -p 4` OK · `apksigner verify` → Verifies(v2 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v2.16~v2.18 과 동일)
- 비밀값 스캔 0건: dex·resources 안 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·계정·회원번호·실명 0건
- 결과물: `/workspace/downloads/coupang-bridge-v2.19.apk` (= `-debug.apk`, 2,985,213B, md5 `30bec572bd5d84b74fe0493037161bae`,
  sha256 `58b0989a92ab51e0826c01e46410b5a284123d84df202d742d9f453079c7488f`)
- 회귀: 대한항공 **326 / 0** ([K18] 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**

---

# 빌드 메모 (v2.18 대한항공 실측 shadow DOM 파싱·검색 폼 — debug APK 로컬 빌드)

로컬 검증·빌드까지만 했고 push·태그·Release 는 하지 않았습니다. `android-app/local-script.properties` 가
없는(설정값 빈) 상태로 빌드했습니다 — `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 빈 값.

- 변경: `KoreanAirWebEngine.kt` — 대한항공 JS 전반 shadow DOM 깊은 탐색(`KAL_STATUS_JS`·`KAL_OPEN_MY_JS`·`KAL_MYGROUP_JS`·
  `KAL_MILEAGE_PROBE_JS`·`KAL_MILEAGE_JS`·`KAL_OPEN_FIELD_JS`·`KAL_PICK_AIRPORT_JS`·`KAL_PICK_DATE_JS`·`KAL_DATE_NAV_JS`·
  `KAL_PICK_CABIN_JS`·`KAL_CONFIRM_MODAL_JS`·`KAL_CLICK_TEXT_JS`·`KAL_DOM_SNAPSHOT_JS`·신규 `KAL_PICK_PASSENGER_JS`),
  Kotlin `readMyPanel()`·`pickPassengerModal()`·`pickDateModal(openField, confirmAfter)`·마일리지 대기 25초.
  `app/build.gradle.kts` `versionCode` 26 → **27**, `versionName` "2.17" → **"2.18"**
- 빌드: `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`,
  `/workspace/.android-build/gradle-8.10.2/bin/gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease clean assembleDebug`
  → **BUILD SUCCESSFUL in 24s** (clean 빌드; 증분 빌드는 classes3.dex 뒤에 구멍이 생겨 APK 가 커지는 것을 확인해 clean 으로 다시 빌드)
- 검증: `aapt dump badging` → `versionCode='27' versionName='2.18'` · `zipalign -c -p 4` OK · `apksigner verify` → Verifies(v2 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v2.16·v2.17 debug 와 동일)
- 비밀값 스캔 0건: dex·resources 안 `script.google.com`·`AKfycb`·`BRIDGE_TOKEN`·`coupang_8`·`ttolmany`·회원번호·실명 0
- 결과물: `/workspace/downloads/coupang-bridge-v2.18-debug.apk` (2,982,697B, md5 `313a115ab16ebe7057ef4cc4bbd82005`,
  sha256 `6acff089d8e9eda9f787a0c31d9fe7e91dd41ed686754361e2d920f389f8af71`)
- 회귀: 대한항공 **307 / 0** ([K17] 추가) · 쿠팡 **555 / 0** · 네이버 **206 / 0** · Apps Script **39/39**

---

# 빌드 메모 (2026-12-23 v2.14 슬림 상단 바·설정/로그 접기·스크롤 — 설정값 비운 공개 배포본)

GitHub `v2.14` 릴리즈에 올린 **공개 배포본**. v2.13 과 같은 방식으로
`android-app/local-script.properties` 만 비운 상태로 빌드한 뒤 원본으로 복원했습니다
(백업: `/workspace/.android-build/local-script.properties.bak.v214`).

- 변경: `activity_main.xml` — 슬림 상단 바(`tvHeaderSummary`·`btnToggleSettings`), 한 줄 빠른 조작 바
  (`btnQuickCoupang`·`btnQuickNaver`·`btnQuickKal`·`btnQuickBack`·`btnQuickReload`), 설정 패널을
  `MaxHeightScrollView`(`settingsScroll`, 최대 화면 높이 50%)로 감쌈(기본 `gone`), 하단 로그 토글
  `btnToggleLog` 추가(`tvLog` 기본 `gone`). `MaxHeightScrollView.kt`(신규), `Prefs.kt`(`settings_collapsed`·
  `log_collapsed`, 기본 `true`), `MainActivity.kt`(`applySettingsCollapsed`·`applyLogCollapsed`·
  `collapseSettingsForWeb`·헤더 요약·빠른 조작 바), `strings.xml`·`colors.xml`(문구·`log_button`).
  `versionCode` 22 → **23**, `versionName` "2.13" → **"2.14"**
- 빌드: `local-script.properties` → `scriptUrl=` / `scriptToken=` (백업 후)
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease assembleDebug`
  → **BUILD SUCCESSFUL in 1m 23s** (unsigned 2,323,300B)
- 서명: `zipalign -p -f 4` → `apksigner sign --ks /workspace/.android/debug.keystore --ks-key-alias androiddebugkey`
  (인증서 SHA-256 `2d325673…3fa2`, v1.3~와 동일)
- `apksigner verify` → `Verifies`(v2 true / v3 true), `aapt dump badging` → `versionCode='23' versionName='2.14'`
- **비밀값 미포함 확인**: APK 안 dex·resources 에서 `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**
  (디버그 APK 도 같음)
- **탑재 확인**: dex 에 `MaxHeightScrollView`(2) · `btnToggleSettings`(1) · `btnQuickCoupang`(1) ·
  `btnToggleLog`(1) · `tvHeaderSummary`(1) · `settings_collapsed`(1) · `log_collapsed`(1) ·
  `applySettingsCollapsed`(2) · `collapseSettingsForWeb`(1) · `2.14`(3) · `btnKalLogin`(1) ·
  `btnNaverLogin`(1) · `btnClearLog`(1). resources.arsc 에 `설정 ▾`·`접기 ▴`·`로그 ▾`·`로그 숨김`·`요청 로그`·
  `v%1$s · %2$s · %3$s`
- 결과물: `downloads/coupang-bridge-v2.14.apk` (2,343,331B, md5 `049c2ffb3d33fa884ca8313413b719a1`,
  sha256 `87cece60e7994c9d8b38a8f2ad96ebe8ad6d7e3bb8665502c26da1dd1346dbab`),
  `downloads/coupang-bridge-v2.14-debug.apk` (2,951,913B, md5 `2bb6737fbd0ccf79f7119d0ad90f1be5`)
- 릴리즈 에셋 이름: `coupang-bridge-v2.14.apk` → https://github.com/jkeolham/coupang-mobile-bridge/releases/download/v2.14/coupang-bridge-v2.14.apk
- 회귀 시험: 쿠팡 **83개 시나리오 555검사 통과 / 실패 0**(v2.14 UI 검사 20개 추가), 네이버 **30개 시나리오 206검사 통과 / 실패 0**,
  대한항공 **199검사 통과 / 실패 0**, Apps Script **39/39**
- ⚠ 설정값 주의: 공개본은 기본 URL·토큰이 비어 있습니다. 앱 `[스크립트]` 저장 이력이 없는 기기는 설치 후 한 번 넣어야 합니다.
- ⚠ v2.13 → v2.14 덮어쓰기 후에는 설정 패널이 기본 접힘 상태로 시작합니다. 상단 바 오른쪽의 `설정 ▾` 버튼을 누르면 기존 버튼이 모두 나옵니다.

---

# 빌드 메모 (2026-12-23 v2.13 대한항공 브리지 추가 — 설정값 비운 공개 배포본)

GitHub `v2.13` 릴리즈에 올린 **공개 배포본**. v2.12 와 같은 방식으로
`android-app/local-script.properties` 만 비운 상태로 빌드한 뒤 원본으로 복원했습니다
(백업: `/workspace/.android-build/local-script.properties.bak`).

- 변경: `KoreanAirWebEngine.kt`(신규, `kal_status`·`kal_search`·`kal_mileage`·`kal_reservations`·
  `kal_book_prepare`·`kal_issue`·`kal_navigate`·`kal_dom_snapshot` + `KalAuth`), `KalAuthHandoff.kt`(신규, 알림+앱 전면),
  `JobRunner.kt`(`isKalJob`·`runKalJob`·health `koreanair`·`summarizeKal`), `BridgeState.kt`(kal 상태·`kalPendingAuth`),
  `MainActivity.kt`/`activity_main.xml`/`strings.xml`(대한항공 버튼·상태줄·핸드오프), `apps-script/Code.gs`(kal_* 허용·site 정규화·요약),
  `may-client/koreanair_bridge.py`(신규), `js-tests/run_koreanair_tests.py`(신규). `versionCode` 21 → **22**, `versionName` "2.12" → **"2.13"**
- 빌드: `local-script.properties` → `scriptUrl=` / `scriptToken=` (백업 후)
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease assembleDebug`
  → **BUILD SUCCESSFUL in 44s** (unsigned 2,313,168B)
- 서명: `zipalign -p -f 4` → `apksigner sign --ks /workspace/.android/debug.keystore` (인증서 SHA-256 `2d325673…3fa2`, v1.3~와 동일)
- `apksigner verify` → `Verifies`(v2 true / v3 true), `aapt dump badging` → `versionCode='22' versionName='2.13'`
- **비밀값 미포함 확인**: APK 안 dex·resources 에서 `script.google.com`·`coupang_8cdade`·`AKfycbxo`·`BRIDGE_TOKEN` **0건**
  (디버그 APK 도 같음)
- **탑재 확인**: dex 에 `KoreanAirWebEngine`(22) · `KalAuthHandoff`(3) · `kal_issue`(3) · `kal_book_prepare`(2) ·
  `kal_dom_snapshot`(4) · `kal_search`(3) · `kal_mileage`(2) · `kal_reservations`(2) · `kal_status`(5) ·
  `kal_navigate`(1) · `awaiting_user_auth`(1) · `needs_confirm`(1) · `ticketing_unconfirmed`(1) ·
  `sensitive_input_rejected`(1) · `maskSkypass`(1) · `btnKalLogin`(1) · `kal_auth`(5) · `2.13`(3)
- 결과물: `downloads/coupang-bridge-v2.13.apk` (2,331,043B, md5 `8e91305b279136a60e5313fa0e890142`,
  sha256 `fcd6a86353ba2c62d2be517b82562e5d272679fb4ebafd0d99d7672bc315a270`),
  `downloads/coupang-bridge-v2.13-debug.apk` (2,941,273B, md5 `3eba2f6e3c80a8e85a3487f215674a94`)
- 릴리즈 에셋 이름: `coupang-bridge-v2.13.apk` → https://github.com/jkeolham/coupang-mobile-bridge/releases/download/v2.13/coupang-bridge-v2.13.apk
- 회귀 시험: 쿠팡 **82개 시나리오 535검사 통과 / 실패 0**, 네이버 **30개 시나리오 206검사 통과 / 실패 0**,
  대한항공 **199검사 통과 / 실패 0**, Apps Script **39/39**
- ⚠ 설정값 주의: 공개본은 기본 URL·토큰이 비어 있습니다. 앱 `[스크립트]` 저장 이력이 없는 기기는 설치 후 한 번 넣어야 합니다.
- ⚠ Apps Script 재배포: `kal_*` type 은 `Code.gs` v2.13 재배포가 있어야 큐에 들어갑니다(재배포 전에는 kal-search/navigate/status 의 `--legacy` 경로만).
- ⚠ 대한항공 실제 DOM 셀렉터는 실기기 미실측 — `kal-dom-snapshot` 으로 튜닝 전제.

---

# 빌드 메모 (2026-12-15 v2.12 구매 바 대기·판매자 진입 탐색 — 설정값 비운 공개 배포본)

GitHub `v2.12` 릴리즈에 올린 **공개 배포본**. v2.11 과 같은 방식으로
`android-app/local-script.properties` 만 비운 상태로 빌드한 뒤 원본으로 복원했습니다
(백업: `/workspace/.android-build/local-script.properties.bak`).

- 변경: `CoupangWebEngine.kt` — `CART_READY_JS` 구매 바 액션 대기(v2.12), `clickAddButton()` 재탐색,
  `SELLER_ENTRY_JS` 의 `보기(77)`·`판매처 보기` 확대 + `entry_candidates`/`bar_ready` 진단,
  `ADD_BUTTON_JS` 의 `H.sampleButtons`/`H.barInfo` 와 `diag.buttons`,
  `PRODUCT_LINK_JS` 옵션 번호 가드(`item_key_mismatch`) + `item_id_requested`·`item_id_landed`·`item_id_mismatch`,
  `PRODUCT_JS.cleanSeller` 의 `보기(77)` 오표기 수정. `versionCode` 20 → **21**, `versionName` "2.11" → **"2.12"**
- 빌드: `local-script.properties` → `scriptUrl=` / `scriptToken=` (백업 후)
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **BUILD SUCCESSFUL in 47s** (unsigned 2,259,884B), 구매 바 신호 규칙을 '하단 고정'으로 좁힌 뒤 재빌드 **BUILD SUCCESSFUL in 32s**
- 서명: `zipalign -p -f 4` → `apksigner sign --ks /workspace/.android/debug.keystore` (인증서 SHA-256 `2d325673…3fa2`, v1.3~와 동일)
- `apksigner verify` → `Verifies`(v2 true / v3 true), `aapt dump badging` → `versionCode='21' versionName='2.12'`
- **비밀값 미포함 확인**: `classes.dex`·`resources.arsc` 에서 `script.google.com`·`coupang_8cdade`·`AKfycbxo`·`BRIDGE_TOKEN` **0건**
- **탑재 확인**: dex 에 `item_id_mismatch`(1) · `item_id_landed`(1) · `entry_candidates`(2) · `bar_ready`(4) ·
  `BUY_BAR_WAIT_MS`(1) · `clickAddButton`(1) · `판매처`(4) · `2.12`(29)
- 결과물: `downloads/coupang-bridge-v2.12.apk` (2,277,795B, md5 `217bdbead4016a422d6d29f1c422f037`,
  sha256 `caece2f9677d5b8f35dbba8ddc811ee26bd32729fa0b8550b1bd169b4f6ec295`)
- 릴리즈 에셋 이름: `coupang-bridge-v2.12.apk` → https://github.com/jkeolham/coupang-mobile-bridge/releases/download/v2.12/coupang-bridge-v2.12.apk
- 회귀 시험: 쿠팡 **82개 시나리오 534검사 통과 / 실패 0**, 네이버 **30개 시나리오 206검사 통과 / 실패 0**, Apps Script **29/29**
- ⚠ 설정값 주의: 공개본은 기본 URL·토큰이 비어 있습니다. 앱 `[스크립트]` 저장 이력이 없는 기기는 설치 후 한 번 넣어야 합니다.

---

# 빌드 메모 (2026-12-15 v2.11 다중 판매자 대응 — 설정값 비운 공개 배포본)

GitHub `v2.11` 릴리즈에 올린 **공개 배포본**. v2.10 과 같은 방식으로
`android-app/local-script.properties` 만 비운 상태로 빌드한 뒤 원본으로 복원했습니다(백업: `/workspace/.android-build/local-script.properties.bak`).

- 변경: `CoupangWebEngine.kt` 에 `SELLER_ENTRY_JS`·`SELLER_ENTRY_CLICK_JS`·`SELLER_LIST_JS`·`sellerCartFlow()` 추가,
  `cartAdd` 가 담기 버튼을 못 찾으면 판매자 목록 흐름을 타고, 결과·실패 진단에 `seller_flow` 를 남깁니다.
  `app/build.gradle.kts` `versionCode` 19 → **20**, `versionName` "2.10" → **"2.11"**
- 빌드: `local-script.properties` → `scriptUrl=` / `scriptToken=` (백업 후)
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **BUILD SUCCESSFUL in 1m 14s** (unsigned 2,255,376B)
- 서명: `zipalign -p -f 4` → `apksigner sign --ks ~/.android/debug.keystore` (인증서 SHA-256 `2d325673…3fa2`, v1.3~와 동일)
- `apksigner verify` → `Verifies`(v2 true / v3 true), `aapt dump badging` → `versionCode='20' versionName='2.11'`
- **비밀값 미포함 확인**: `classes.dex`·`resources.arsc` 에서 `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**
- **탑재 확인**: dex 에 `seller_flow`(1) · `sellerCartFlow`(1) · `data-cb-seller`(8) · `판매자 보기`(4) · `2.11`(4)
- 결과물: `downloads/coupang-bridge-v2.11.apk` (2,273,699B, md5 `e446938209f4e006762b0e447cac6e11`,
  sha256 `ae45aa96772354538d3dfabfbf6368723b55799ce4cab189116157820a863506`)
- 릴리즈 에셋 이름: `coupang-bridge-v2.11.apk` → https://github.com/jkeolham/coupang-mobile-bridge/releases/download/v2.11/coupang-bridge-v2.11.apk
- 회귀 시험: 쿠팡 **76개 시나리오 489검사 통과 / 실패 0**, 네이버 **30개 시나리오 206검사 통과 / 실패 0**,
  Apps Script **29/29**
- ⚠ 설정값 주의: 공개본은 기본 URL·토큰이 비어 있습니다. 앱 `[스크립트]` 저장 이력이 없는 기기는 설치 후 한 번 넣어야 합니다.

---

# 빌드 메모 (2026-12-14 00:01 v2.10 공개 릴리즈 APK — 설정값 비운 배포본)

GitHub `v2.10` 릴리즈에 올린 **공개 배포본**. 소스는 `0ac44c0`(v2.10) 그대로이고
`android-app/local-script.properties` 만 비운 상태로 빌드한 뒤 즉시 원본으로 복원했습니다.

- 빌드: `local-script.properties` → `scriptUrl=` / `scriptToken=` (백업 후)
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **BUILD SUCCESSFUL in 44s** (unsigned 2,250,348B)
- 서명: `zipalign -p -f 4` → `apksigner sign --ks ~/.android/debug.keystore` (인증서 SHA-256 `2d325673…3fa2`, v1.3~와 동일)
- `apksigner verify` → `Verifies`(v2 true / v3 true), `aapt dump badging` → `versionCode='19' versionName='2.10'`
- **비밀값 미포함 확인**: `classes.dex`·`resources.arsc` 에서 `script.google.com`·`coupang_8cdade`·`AKfycbxoKsfxgrux` **0건**
- 결과물: `downloads/coupang-bridge-v2.10-public.apk` (2,269,603B, md5 `3709d4ee755768baa12f6d510281c0ee`,
  sha256 `fbc383ad87f2ff4646445e68a5281a93c1ffab01d6651fe1964a39ea5c2f7f23`)
- 릴리즈 에셋 이름: `coupang-bridge-v2.10.apk` → https://github.com/jkeolham/coupang-mobile-bridge/releases/download/v2.10/coupang-bridge-v2.10.apk
  (내려받아 sha256 일치, 같은 URL 로 200·길이 2,269,603·`PK` 확인 — 앱 `AppUpdater.download()` 와 같은 경로)
- ⚠ 설정값 주의: `Prefs` 에 저장된 URL·토큰이 없으면 공개본은 기본값이 비어 있습니다.
  앱 `[스크립트]` 저장 이력이 없는 기기는 설치 후 URL·토큰을 한 번 넣어야 합니다(저장 후에는 업데이트에도 유지).

---

# 빌드 메모 (2026-12-13 v2.10 옵션 오선택·단가 오파싱 수정 + 인앱 업데이트 빌드)

현재 소스는 **v2.10 (versionCode 19)** 입니다. v2.9 실기기 시험(`tests/2026-12-13-v29/`)에서
① `--option "500ml, 24개"` 가 하단 추천 카드를 눌러 다른 상품(나랑드사이다)을 열고도
`option_selected: true` 로 보고하던 문제와 ② `price: 237`(100ml당 단가) 오파싱을 고쳤고,
GitHub Releases 를 읽는 인앱 업데이트(`업데이트 확인` 버튼)를 넣었습니다.

## 2026-12-13 v2.10 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → 첫 시도(하드코딩 상수 상태) **BUILD SUCCESSFUL in 1m 3s**.
- v2.10 에서 Apps Script 기본값을 `local-script.properties`(git 제외) → `BuildConfig` 주입으로 바꾸면서
  `app/build.gradle.kts` 에서 두 번 실패했습니다.
  - `Unresolved reference: load` — `Properties().apply { ... use { load(it) } }` 안에서 `load` 가 잡히지 않음
    → `val scriptProps = Properties()` + `run { ... use { input -> scriptProps.load(input) } }`
  - `Unresolved reference: util` — 스크립트에서 `java.util.Properties()` 가 확장 접근자와 섞임
    → 파일 맨 위 `import java.util.Properties`
  고친 뒤 **BUILD SUCCESSFUL in 53s**. `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 에 실제 값이 들어간 것을 확인했습니다
  (APK 동작은 v2.9 와 동일, 저장소 소스에는 값이 없음).
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.9 와 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='19' versionName='2.10'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`, `compileSdkVersion='35'`
- 패키징된 매니페스트(`aapt dump xmltree ... AndroidManifest.xml`):
  `REQUEST_INSTALL_PACKAGES`, `provider androidx.core.content.FileProvider`
  (`authorities=com.hoeunworks.coupangbridge.fileprovider`, `exported=0x0(false)`, `grantUriPermissions=0xffffffff(true)`),
  `meta-data android.support.FILE_PROVIDER_PATHS → @xml/file_paths` 확인
- `classes.dex` 표식 확인: `AppUpdater` · `releases/latest` · `tag_name` · `browser_download_url` ·
  `canRequestPackageInstalls` · `application/vnd.android.package-archive` · `fileprovider` · `__PRODUCT_ID__` ·
  `option_not_found` · `(100ml당)` · `2.10`
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → **71개 시나리오 통과 455 / 실패 0**
  (신규 [66] 추천 카드 대신 옵션 영역 클릭, [67] 추천 영역만 일치하면 클릭 0회, [68] `24캔`↔`24개` 단위 매칭,
   [69] 같은 상품번호·다른 옵션번호 링크 제외, [70] `237원 (100ml당)` 제외, [71] 매니페스트·FileProvider·업데이터·버튼.
   [52]·[56]·[57]·[65] 의 버전 검사는 `2.10`/`19` 로 갱신)
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과 / 실패 0**
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (변경 없음 — 재배포 불필요)
- 산출물: `/workspace/downloads/coupang-bridge-v2.10.apk` (2,269,603B, md5 `18d4920bc6eebfe335e9ba12d1c62c1a`,
  sha256 `c64d398d371aef645b15e4f32783d376aa227b2d70d5dab768914cba6c6f598e`)

### v2.10 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 18 → **19**, `versionName` "2.9" → **"2.10"**. `local-script.properties`(git 제외) 를 읽어 `buildConfigField SCRIPT_URL`/`SCRIPT_TOKEN` 주입(없으면 빈 문자열) |
| `CoupangWebEngine.kt` | `OPTION_SELECT_JS` 재작성: `__PRODUCT_ID__`·`pidOfHref`·`idsInHref`·`linkOf`·`foreignHref`·`foreign`(자기/안쪽 링크가 다른 상품·다른 옵션이면 제외), `REC_SELS`/`OPTION_SELS`·`inAny`·`inRecZone`·`inOptionZone`, `UNITS`/`QTY_RE`/`isQty`/`tokenRe`(수량 단위 유지), `pick(optionZoneOnly)` 점수(옵션 영역 0 / 전역 10 + 태그 순위), `clickEl`. 순서를 ①이미 선택 ②`<select>` ③옵션 영역 목록 클릭 ④"옵션 선택" 열기(라벨 또는 `aria-expanded=false` 콤보박스) ⑤전역 목록 클릭 으로 변경. 결과에 `product_id` 추가. `applyOption(option, itemId, productId, deadline, readyJs)` 로 상품번호 전달, `product`/`cartAdd` 호출부 수정. `PRODUCT_JS` `amountsIn()` 에 금액 뒤 단위가격(`(100ml당)` 등) 제외 규칙 2개 추가 |
| `AppUpdater.kt` (신규) | `REPO`/`API_LATEST`, `versionParts`/`isNewer`(숫자 비교), `latestRelease()`(tag_name·`*.apk` 에셋), `download()`(cacheDir/updates, 크기·`PK` 확인, 진행률), `canInstall`/`openInstallPermission`, `installIntent()`(FileProvider URI), `checkAndInstall()` |
| `AndroidManifest.xml`·`res/xml/file_paths.xml` | `REQUEST_INSTALL_PACKAGES`, `FileProvider` + `FILE_PROVIDER_PATHS`(`cache-path updates/`) |
| `MainActivity.kt`·`res/layout/activity_main.xml`·`res/values/strings.xml` | `btnUpdate`/`tvUpdate`(업데이트 확인 버튼·상태 줄), `checkForUpdate()`(별도 스레드 → `AppUpdater.checkAndInstall`, 토스트·로그) |
| `AppsScriptQueueClient.kt` | `DEFAULT_SCRIPT_URL`/`DEFAULT_SCRIPT_TOKEN` 을 `BuildConfig` 값으로 (소스에 비밀 없음) |
| `js-tests/run_tests.py`·`run_naver_tests.py` | [66]~[71] 추가, `option_ctx()` 에 `product_id`, 버전 검사 2.10/19 |
| `README.md`·`BUILD-NOTES.md` | v2.10 절, 변경 이력, 공개 저장소 준비물(google-services.json·local.properties·local-script.properties) 안내, 개인 계정·드라이브 ID 표기 제거 |

---

# 빌드 메모 (2026-12-13 v2.9 옵션(itemId) 보존·선택 빌드)

현재 소스는 **v2.9 (versionCode 18)** 입니다. 메이가 `하이트제로 500ml` 최저가를 담으려다,
검색 카드는 "500ml, 24개 23,700원"인데 상세를 열면 기본 옵션 "350ml, 24개 17,900원"이 뜨고
옵션을 고를 수 없어 막혔습니다. 검색 파서가 카드의 `?itemId=`(vendorItemId)를 버리던 것을 고쳤습니다.

## 2026-12-13 v2.9 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → 1회차는 `BridgeForegroundService.kt` 의 `/api/product`·`/api/cart/add` 호출이 새 인자 순서와 맞지 않아
  `Argument type mismatch: actual type is 'kotlin.Long', but 'kotlin.String?' was expected` 로 **BUILD FAILED**(2m 37s).
  로컬 HTTP API 호출부도 `item_id`/`vendor_item_id`/`option` 을 넘기도록 고친 뒤 **BUILD SUCCESSFUL in 51s**.
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk`(2,234,416B) → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.8 과 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='18' versionName='2.9'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`, `compileSdkVersion='35'`
- `classes.dex` 표식 확인: `OPTION_SELECT`(3) · `applyOption` · `selected_option` · `option_selected` ·
  `option_not_found` · `selector_opened` · `item_id_only` · `vendor_item_id` · `__cbOption` ·
  `옵션 미선택으로 담기 중단` · `단위가격도 판매가가 아닙니다` · `itemId=` · `2.9`
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → **65개 시나리오 통과 415 / 실패 0**
  (신규 [61] 검색 카드 itemId 보존, [62] 이미 선택된 옵션, [63] 목록에서 500ml만 클릭, [64] 옵션 열기/없음,
   [65] 소스·클라이언트 연결. [52]·[56]·[57] 버전 검사는 `2.9`/`18` 로 갱신)
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과 / 실패 0**
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (params 를 그대로 넘기므로 재배포 불필요)
- 산출물: `/workspace/downloads/coupang-bridge-v2.9.apk` (2,253,163B, md5 `07494fd97e4e871b8e292be401b36b93`,
  sha256 `1e862c1bc0904e9bd8cc0248015d54a8106fa5bf8876d920306781a8efdc8a85`)
  - 드라이브: `coupang-bridge-v2.9.apk` (id (생략), (개인 Google 계정) 루트,
    크기 2,253,163B · 다시 내려받아 md5 일치 확인, 권한은 소유자 1건뿐 — `anyone` 공유 없음)

### v2.9 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 17 → **18**, `versionName` "2.8" → **"2.9"** |
| `CoupangWebEngine.kt` | `SEARCH_JS`: `itemIdOf()`·`item_id`/`vendor_item_id` 필드·`url` 에 `?itemId=`·중복 카드 병합 시 옵션 주소 유지. `resolveProductUrl(productId,url,itemId,vendorItemId)`, `firstItemId()`, `OPTION_SELECT_JS`(신규), `applyOption()`, `attachOption()`. `product`/`cartAdd` 새 인자·옵션 미선택 시 담기 중단. `PRODUCT_JS`: `__cbOption` 반영 + 단위가격(`100ml당`) 제외. 상수 `OPTION_SELECT_BUDGET_MS`(12초)·`OPTION_SELECT_TRIES`(5)·`OPTION_READY_WAIT_MS`(6초) |
| `JobRunner.kt`·`BridgeForegroundService.kt` | `item_id`/`vendor_item_id`/`option` 을 엔진으로 전달 |
| `may-client/coupang_bridge.py` | `product`·`cart-add`·`cart` 에 `--item-id`·`--vendor-item-id`·`--option`, `add_option_args()`·`with_option()`, `cart` 가 카드의 `item_id` 전달, `brief()` 에 옵션 표시 |
| `js-tests/run_tests.py` | [61]~[65] 추가, 버전 검사 2.9/18 |
| `js-tests/run_naver_tests.py` | 버전 검사 2.9/18 |
| `README.md` | 앱 버전 v2.9/18, v2.9 절(관찰·수정·검증), API 표, 변경 이력 |

---

# 빌드 메모 (2026-12-13 v2.8 쿠팡 상품 딥링크 홈 리다이렉트 대응 빌드)

현재 소스는 **v2.8 (versionCode 17)** 입니다. 실기기(아이유 실사용)에서 쿠팡 `product`·`cart_add` 만 실패하던 문제를
job 결과 원문 + 같은 기기 재현으로 확인하고, 착지 오판과 Referer/이동 경로를 고쳤습니다. 네이버 엔진은 무변경입니다.

## 2026-12-13 v2.8 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **`BUILD SUCCESSFUL in 55s`** (첫 시도에 컴파일·패키징 통과)
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk`(2,231,408B) → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.7 과 동일, 덮어쓰기 설치 가능).
  `apksigner` 는 `JAVA_HOME` 의 `java` 가 PATH 에 있어야 실행됩니다(이번에 `exec: java: not found` 로 한 번 실패 → PATH 보정).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='17' versionName='2.8'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`, `compileSdkVersion='35'`
- `classes.dex` 표식 확인: `navigateToProductViaSearch` · `alternateHostUrl` · `isCoupangHomeUrl` · `refererFor` ·
  `stopOnHomeBounce` · `notProductError` · `canRetryNav` · `bounce_url` · `final_url` · `2.8`
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → **61개 시나리오 통과 372 / 실패 0**
  (기존 [1]~[57] 유지 + 신규 [58] www 검색 카드 클릭, [59] 홈 튕김 착지 가드·검색 우회·반대 호스트 소스 검사, [60] 클라이언트 URL 전달,
   [52]·[56]·[57] 의 버전 검사만 `2.8`/`17` 로 갱신)
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 통과 206 / 실패 0** (`NaverWebEngine.kt` 무변경)
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (변경 없음 — 재배포 불필요)
- 산출물: `/workspace/downloads/coupang-bridge-v2.8.apk` (2,249,067B, md5 `4ff66e6f608ac1b6fb739fbf4a98fd2e`)
  - 드라이브: `coupang-mobile-bridge-v2.8.apk` (id (생략), (개인 Google 계정) 루트,
    크기 2,249,067B · 다시 내려받아 md5 일치 확인(내용 교체 후 재검증), 권한은 소유자 1건뿐 — `anyone` 공유 없음)

### v2.8 진단 근거(실기기 job 원문)

| job | 결과 |
|---|---|
| `job_20261213_213748_0119` (`product 6375335592`) | `ok:true`, `url:https://www.coupang.com/`, `product_id:null`, `price:1340`(홈 피드), `has_cart_button:false`, `elapsed_ms:3669` |
| `job_20261213_214025_0122` (`cart_add 8327965321`) | `no_add_button`, `cart_count_before:null`, `debug.total:0`, `cart_view_links:3` |
| `job_20261213_214335_0127` (`cart "하이트제로 500ml"` → 6375335592) | 같음 |
| `job_20261213_220213_0129` (`search "하이트제로 500ml"`, v2.7) | 정상 5건, 그러나 `url:https://www.coupang.com/np/search?...`(데스크톱) |
| `job_20261213_220237_0130` (`health`) | `version 2.7`, UA `...SM-F971N... Chrome/158... Mobile Safari/537.36`(모바일 UA 유지), `requested_with: unsupported` |
| `job_20261213_220250_0131` (`product` + www URL, v2.7) | 또 `https://www.coupang.com/` 홈 착지 → m/www 모두 홈으로 튕김 확인 |

### v2.8 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 16 → **17**, `versionName` "2.7" → **"2.8"** |
| `CoupangWebEngine.kt` | 상수 `DESKTOP_HOME_URL`·`DESKTOP_PRODUCT_URL_PREFIX`. 필드 `lastBounceUrl`·`attempts`. `isCoupangHomeUrl()`·`landingUrl()`·`refererFor()`·`alternateHostUrl()`·`canRetryNav()`·`noteAttempt()`·`attemptsJson()`·`notProductError()` 신규. `navigateToProduct()` 를 직접 이동(호스트 Referer) → `navigateToProductViaSearch()` → 반대 호스트 순으로 재작성. `isOnProductPage()` 가 라이브 주소가 홈이면 `lastPageUrl` 폴백보다 먼저 실패. `loadAndWait(..., stopOnHomeBounce)`·`waitForReady(..., stopOnHomeBounce, sinceSeq)`. `product`/`cart_add` 결과에 `final_url`·`attempts`, 실패는 `not_product_page`+`bounce`/`bounce_url` |
| `may-client/coupang_bridge.py` | `cart` 가 검색 결과 `url` 을 `cart_add` params 로 전달, `product` 가 전체 URL 인자 허용 |
| `js-tests/run_tests.py` | [58] www 카드 클릭(JS), [59] v2.8 소스 검사, [60] 클라이언트 검사 추가 + 버전 검사 2.8/17 |
| `README.md` | 앱 버전 v2.8/17, **v2.8 절**(관찰·원인·수정·검증), 변경 이력 v2.8 행, 시험 문구 61시나리오 369검사 |

---

# 빌드 메모 (2026-12-13 v2.7 하단 구매바·옵션 필터 수정 빌드)

현재 소스는 **v2.7 (versionCode 16)** 입니다. v2.6 실기기 재테스트에서 남은 `cart_add` 실패(하단 구매바 지연 마운트)와
`options` 에 뷰어 설정 버튼이 섞이는 문제를 고쳤습니다. `CoupangWebEngine.kt` 는 그대로입니다(쿠팡 JS 시험 342검사 통과).

## 2026-12-13 v2.7 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **`BUILD SUCCESSFUL in 51s`** (첫 시도에 통과, 소스 수정 없이 완료).
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.6 과 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='16' versionName='2.7'`, `sdkVersion:'26'`
- `classes.dex` 표식 확인: `ensureCartBar` · `BOTTOM_BAR_WAIT_MS` · `NAVER_CART_BAR_PROBE_JS` · `NAVER_CART_SCROLL_JS` ·
  `window.scrollBy(0, __SCROLL_PX__)` · `iconCartScore` · `nearBuyLabel` · `inBottomBar` · `isBarish` · `VIEWER_TEXT` ·
  `options_viewer_skipped` · `bottom_bar_buttons` · `paymentBlocked` · `payment_page_blocked` · `2.7`
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 통과 206 / 실패 0**
  (기존 [N1]~[N23] 유지 + 신규 [N24] 뷰어 옵션 제외, [N25] 하단 바 `div`/`span` 장바구니·구매하기 + div 구매하기로 시트 열기,
   [N26] 하단 좌표만으로 판정, [N27] 아이콘-only 장바구니(찜·공유 제외), [N28] `bottom_bar_buttons` 진단,
   [N29] 스크롤 → 지연 마운트 신호 0→1·품절 문구 즉시 1)
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **통과 342 / 실패 0**
  ([52]·[56]·[57] 의 버전 검사만 `2.7`/`16` 으로 갱신)
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (변경 없음 — 재배포 불필요)
- 산출물: `/workspace/downloads/coupang-bridge-v2.7.apk` (2,249,067B, md5 `95ec3acd95e8515cefe9f79e541c11fc`,
  sha256 `a0d84802ec2cc9fd439dcab6bb0d4a6eba77318cdf802fced60332dd16a94c63`)
  - 드라이브: `coupang-bridge-v2.7.apk` (id (생략), (개인 Google 계정) 루트 `(내 드라이브 루트)`,
    크기 2,249,067B · 다시 내려받아 md5 일치 확인(내용 교체 후 재검증), 권한은 소유자 1건뿐 — `anyone` 공유 없음)

### v2.7 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 15 → **16**, `versionName` "2.6" → **"2.7"** |
| `NaverWebEngine.kt` | `cartAdd()` 가 상세 확인 뒤 `ensureCartBar(deadline)` 호출(스크롤 유도 4초 폴링), 클릭 직후 `isPaymentPage` 면 `paymentBlocked()` 로 중단. 상수 `BOTTOM_BAR_WAIT_MS`(4초)·`BOTTOM_BAR_POLL_MS`(400ms)·`BOTTOM_BAR_SCROLL_PX`(240), 진단 필드 `lastBottomBarScrolls`·`lastBottomBarWaitMs` + `navDiag()` 의 `bottom_bar_buttons`·`bottom_bar_scrolls`·`bottom_bar_wait_ms`. `sheetPaymentBlocked()` 는 `paymentBlocked(pid, trigger, …)` 로 위임 |
| `NaverWebEngine.kt` JS | 신규 `NAVER_CART_BAR_PROBE_JS`(장바구니/구매하기/품절 신호)·`NAVER_CART_SCROLL_JS`(`__SCROLL_PX__`). `NAVER_ADD_BUTTON_JS`: `H.inBottomFixed` 를 `innerHeight-180` 로, `H.isBarish`·`H.inBottomBar`·`H.iconTarget`·`H.nearBuyLabel`·`H.iconCartScore` 추가, `H.score` 아이콘 경로·`H.scan` 아이콘 탐색, `H.findBuyButton` 이 `div`/`span` 포함, `H.isBuyOpenLabel` 에 `옵션 선택`, `H.diag` 에 `bottom` 샘플. `NAVER_DIAG_JS` 에 `bottom_bar_buttons`. `NAVER_PRODUCT_JS` 에 `VIEWER_TEXT`·`inViewer()` 필터와 `options_viewer_skipped` |
| `js-tests/mockdom.js` | `style` 의 `top/left/width/height` 로 `getBoundingClientRect` 계산, 부모 `top` 상속, `getComputedStyle().position`, `window.innerHeight`(800)·`scrollBy`·`scrollTo`·`pageYOffset`·`__onScroll`·`__scrolls` |
| `js-tests/run_naver_tests.py` | v2.7 시나리오 6개 추가(206검사)·헬퍼 `cart_bar_probe_js`·`cart_scroll_js`, 소스 검사 9개 추가, 버전 검사 2.7/16 |
| `js-tests/run_tests.py` | [52]·[56]·[57] 버전 검사 `2.7`/`16` 으로 갱신 |
| `README.md` | 앱 버전 v2.7/16, v2.7 절(관찰·수정·검증), 자체 시험 문구·변경 이력 |

---

# (이하 v2.6 빌드 메모)

현재 소스는 **v2.6 (versionCode 15)** 입니다. v2.5 실기기 테스트에서 나온 네이버 쇼핑 문제 3건을 고쳤습니다.
쿠팡 경로는 `CoupangWebEngine.kt` 를 건드리지 않아 v2.4/v2.5 동작이 그대로 유지됩니다(쿠팡 JS 시험 342검사 통과).

## 2026-12-13 v2.6 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → **`BUILD SUCCESSFUL in 1m 20s`** (첫 시도에 컴파일·패키징 통과, 소스 수정 없이 완료).
  (이 환경 4GB 에서는 v2.2 이후와 같이 `lintVitalAnalyzeRelease` 가 OOM 이라 `-x lintVitalRelease`)
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk`(2,225,836B) → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.5 와 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='15' versionName='2.6'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`, `compileSdkVersion='35'`
- `classes*.dex` 표식 확인: `about:blank` · `NAVER_NAV_GATE_JS` · `NAVER_DIAG_JS` · `NAVER_BUY_SHEET_JS` · `findBuyButton` ·
  `visible_buttons` · `dom_mobile` · `spa_settled` · `payment_page_blocked` · `preloaded_keys` · `ready_wait_ms` · `2.6`
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **24개 시나리오 통과 161 / 실패 0**
  (기존 [N1]~[N16] 유지 + 신규 [N17] 모바일 가격 DOM, [N18] PRELOADED 다중 경로·추천 오인 방지, [N19] 다른 상품번호/짧은 본문 대기 0,
   [N20] 검색어 게이트, [N21] 구매하기→바텀시트 장바구니, [N22] 헤더·blind 제외, [N23] 진단 필드)
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **통과 342 / 실패 0**
  ([52]·[56]·[57] 의 버전 검사는 `versionName 2.6` / `versionCode 15` 로 갱신, 나머지 불변)
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (변경 없음)
- 산출물: `/workspace/downloads/coupang-bridge-v2.6.apk` (2,244,971B, md5 `2008dd70354c514c5e15dd14845afd6c`,
  sha256 `59978b8c1ec7549f0be60f5225613230b6d9162e815278735f80c6a3a57587a0`)
  - 드라이브: `coupang-bridge-v2.6.apk` (id (생략), (개인 Google 계정) 루트 `(내 드라이브 루트)`,
    크기 2,244,971B · 다시 내려받아 md5 일치 확인, 권한은 소유자 1건뿐 — `anyone` 공유 없음)

### v2.6 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 14 → **15**, `versionName` "2.5" → **"2.6"** |
| `NaverWebEngine.kt` | **확실한 네비게이션**: `clearBeforeLoad()`(`about:blank` 로드 후 href 확인, 최대 1.5초) → 목표 URL 로드 → `waitForReady(readyJs, spaDeadline, spa)`(SPA 는 연속 2회 안정화) → 안 되면 `waitForGate(gateJs)`(목표 URL + `readyState=complete`). `jsLiteral()` 로 상품번호·검색어를 JS 리터럴로 안전 주입, `productReadyJs/cartReadyJs/searchReadyJs/navGateJs` 로 플레이스홀더(`__PID__`·`__QUERY__`·`__SPA_MIN__`·`__KIND__`) 치환. `lastReadyWaitMs`·`lastSpaSettled`·`lastTargetLabel` 필드와 `navDiag()` 추가. 상수 `NAV_CLEAR_TIMEOUT_MS`·`SPA_RENDER_WAIT_MS`(10초)·`SPA_STABLE_POLLS`·`SPA_MIN_BODY_CHARS`(200)·`SHEET_OPEN_WAIT_MS`(3.5초). `isPaymentPage()`/`sheetPaymentBlocked()`, 담기 시트 재탐색 루프 |
| `NaverWebEngine.kt` JS | 신규 `NAVER_NAV_STATE_JS`·`NAVER_NAV_GATE_JS`·`NAVER_DIAG_JS`·`NAVER_BUY_SHEET_JS`. `NAVER_SEARCH_READY_JS` 에 검색어 게이트, `NAVER_PRODUCT_READY_JS`/`NAVER_CART_READY_JS` 에 상품번호+SPA 본문 조건. `NAVER_ADD_BUTTON_JS` 에 `H.inHeader`·`H.isBlind`·`H.findBuyButton`·aria-label 후보. `NAVER_CART_CLICK_JS` 실패에 `buy_candidate`·`in_header`. `NAVER_PRODUCT_JS` 가격을 다중 PRELOADED 경로 점수화 + 모바일 DOM(`dom_mobile`)으로 재작성, 옵션 셀렉터 확장 |
| `js-tests/run_naver_tests.py` | v2.6 시나리오 7개 추가(161검사)·플레이스홀더 치환 헬퍼(`product_ready_js`·`search_ready_js`·`nav_gate_js`·`buy_sheet_js`·`diag_js`), 버전 검사 2.6/15 |
| `js-tests/run_tests.py` | [52]·[56]·[57] 버전 검사 `2.6`/`15` 로 갱신 |
| `README.md` | 앱 버전 v2.6/15, v2.6 절(원인·수정·검증), 담기 설명 보완, 자체 시험 문구·변경 이력 |

---

# (이하 v2.5 빌드 메모)

현재 소스는 **v2.5 (versionCode 14)** 입니다. 쿠팡 브리지(Z폴드8 WebView + Apps Script 큐 + FCM)를 그대로 쓰면서
**네이버 쇼핑(스마트스토어·브랜드스토어)** 의 검색·상세·장바구니 담기·로그인 상태를 추가했습니다.
쿠팡 경로는 `CoupangWebEngine.kt` 를 건드리지 않아 v2.4 동작이 그대로 유지됩니다(쿠팡 JS 시험 342검사 통과).

## 2026-12-13 v2.5 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음):
  `JAVA_HOME=/workspace/.android-build/jdk-17.0.21.1+2`, `ANDROID_HOME=/workspace/.android-build/sdk`,
  `GRADLE_USER_HOME=/workspace/.android-build/gradle-home`, Gradle 8.10.2.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → 1회차는 `res/values/strings.xml` 의 `naver_status_logged_out` 에서 **홑따옴표(`'네이버 로그인'`) 때문에 AAPT 오류**
  (`Invalid unicode escape sequence in string`) → 따옴표를 뺀 문구로 고친 뒤 **`BUILD SUCCESSFUL in 48s`**.
  (이 환경 4GB 에서는 v2.2 이후와 같이 `lintVitalAnalyzeRelease` 가 OOM 이라 `-x lintVitalRelease`)
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.4 와 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='14' versionName='2.5'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`, `compileSdkVersion='35'`
- `classes.dex` 표식 확인: `NaverWebEngine`(23) · `NaverAuth`(4) · `naver_search` · `naver_product` · `naver_cart_add` ·
  `naver_login_status` · `NID_AUT`/`NID_SES` · `search.shopping.naver.com` · `nidlogin` · `shopping.naver.com/cart` ·
  `__PRELOADED_STATE__` · `simpleProductForDetailPage` · `__NEXT_DATA__` · `__nbCart` · `__nbHook` · `cart_button_not_found` ·
  `바로구매` · `네이버 로그인`/`네이버 장바구니`/`네이버 상태` · `isNaverJob` · 기존 `CoupangWebEngine`(36)·`retryOnNetworkError`·`_abck`
- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **17개 시나리오 통과 105 / 실패 0**
  ([N1] 검색 카드/취소선/배송비, [N2] 목록 우선·광고, [N3] `__NEXT_DATA__` 폴백, [N4] 준비 신호, [N5] 페이지 상태,
   [N6] `__PRELOADED_STATE__` 상세, [N7] JSON-LD·품절, [N8] 품절 문구, [N10a] 성인(연령) 확인 화면, [N9] 옵션, [N10] 담기 버튼 선택(바로구매 금지),
   [N11] 보기 링크만 있을 때 클릭 0회, [N12] 담기 API 훅, [N13] 새 확인 문구/이전 문구 무시, [N14] 옵션 필요, [N15] 배지 증가,
   [N16] 소스 연결 검사)
- 쿠팡 회귀 시험: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **통과 342 / 실패 0**
  ([52]·[56]·[57] 의 버전 검사는 `versionName 2.5` / `versionCode 14` 로 갱신, 나머지 불변)
- Apps Script 로직: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (21건 + naver 8건: type 적재·site 정규화·요약·재배포 전 우회·health)
- 릴레이 계약: `python3 n100-relay/selftest_local.py` → 12/12 통과 (변경 없음, 릴레이는 v2.0 이후 미사용)
- 산출물: `/workspace/downloads/coupang-bridge-v2.5.apk` (2,236,779B, md5 `083455683a355f9a11c0ecbfdf2b1f97`,
  sha256 `1c73499ec73ddd57748c0ea5e6760dd7b32de6d39255cefa6b87995e2cba724d`)
  - 드라이브: `coupang-bridge-v2.5.apk` (id (생략), (개인 Google 계정) 루트 `(내 드라이브 루트)`,
    크기 2,236,779B · md5 일치 확인, `--replace` 로 같은 파일 ID 유지). `anyone` 공유는 하지 않음(소유자 계정으로 바로 받음).

### v2.5 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 13 → **14**, `versionName` "2.4" → **"2.5"** |
| `NaverWebEngine.kt` (신규) | 네이버 쇼핑 엔진 + `NaverAuth`. 같은 WebView 재사용(쿠팡 `WebViewClient` 무변경), `beginWork/endWork` 로 절전·기상 공유, `callDeadline`/`timeUp`/`loadAndWait`/`waitForReady`/`currentUrl` 기반 이동·오류(chrome-error) 판정, 검색·상세·담기·`loginStatus`·`open`·`loadLogin/loadHome/loadCart`. JS 상수 `NAVER_PAGE_STATE_JS`·`NAVER_SEARCH_READY_JS`·`NAVER_SEARCH_JS`·`NAVER_PRODUCT_READY_JS`·`NAVER_PRODUCT_JS`·`NAVER_CART_READY_JS`·`NAVER_ADD_BUTTON_JS`·`NAVER_CART_STATE_JS`·`NAVER_CART_CLICK_JS`·`NAVER_CART_CONFIRM_CLICK_JS`·`NAVER_CART_VERIFY_JS` |
| `JobRunner.kt` | `isNaverJob`(`type` naver_* 또는 `params.site/target == naver`), `runNaverJob`(kind 매핑·timeout·`NaverAuth.status`), 담기 미확인 시 `naver_cart_add` 도 실패 처리, `typeLabel`/`summarize` 네이버 문구, `health` 에 `naver` |
| `MainActivity.kt` | `네이버 로그인`/`네이버 장바구니`/`네이버 상태` 버튼, `tvNaver` 상태줄, 시작 시 `NaverAuth.status()` 백그라운드 확인 |
| `BridgeState.kt` | `naverLogin`·`naverCookieCount`·`naverLoginCheckedAt`, `naverSnapshot()`, `snapshot()` 에 `naver` |
| `res/layout/activity_main.xml` | 네이버 버튼 줄 + `tvNaver` |
| `res/values/strings.xml` | `naver_login`·`naver_cart`·`naver_status`·`naver_login_started`·`naver_status_unknown/logged_in/logged_out` |
| `apps-script/Code.gs` | `ALLOWED_TYPES` 에 `naver_search`·`naver_product`·`naver_cart_add`·`naver_login_status`, `NAVER_TYPES`·`normalizeSite_`(`params.site` 통일), `summarize_` 에 site·naver 종류, `health_` 에 `schema:'2.5'`·`allowed_types`·`sites`·`naver_note` |
| `apps-script/tests/queue_test.py` | naver 8검사 추가(29/29) |
| `may-client/coupang_bridge.py` | `--site {coupang,naver}`·`--naver-type`, `naver-search`·`naver-product`·`naver-cart-add`·`naver-cart`·`naver-status`, `job_type`/`with_site`/`_force_naver`, `brief()` 에 네이버 결과·로그인 상태 |
| `js-tests/run_naver_tests.py` (신규) | 네이버 목업 DOM 회귀 16시나리오(102검사) |
| `js-tests/run_tests.py` | [52]·[56]·[57] 버전 검사 `2.5`/`14` 로 갱신 |
| `README.md` | v2.5 절(파싱 우선순위·API 표·사용법·검증), 앱 버전·폴더·자체 시험·변경 이력 |

---

# (이하 v2.4 빌드 메모)

# 빌드 메모 (2026-12-12 v2.4 백그라운드 네트워크 차단 방지·chrome-error 즉시 감지 빌드)

현재 소스는 **v2.4 (versionCode 13)** 입니다. 실기기 v2.3 테스트(`0068 product 6525861606`)에서
화면이 꺼진 백그라운드 상태에 Android(One UI/Doze)가 네트워크를 끊어
`chrome-error://chromewebdata/`(제목 "웹페이지를 사용할 수 없음")로 70초를 기다린 뒤 `load_timeout` 이 되던 문제를 고쳤습니다.

## 2026-12-12 v2.4 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음). `.android-build` 는 지우지 않고 유지.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease`
  → 1회차는 `PushWorkerService.kt` 의 `Notification.Builder.setSilent()`(플랫폼 API 에 없음, `NotificationCompat` 전용) 컴파일 오류로
  `BUILD FAILED in 1m 57s` → `.setSound(null)`(채널은 `setSound(null,null)` + `enableVibration(false)`)로 고친 뒤
  **`BUILD SUCCESSFUL in 1m 5s`**. (이 환경 4GB 에서는 v2.2 이후와 같이 `lintVitalAnalyzeRelease` 가 OOM 이라 `-x lintVitalRelease`)
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.3 과 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='13' versionName='2.4'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- 패키징된 매니페스트(`aapt dump xmltree ... AndroidManifest.xml`)의 `PushWorkerService`:
  `android:exported=0x0(false)`, `android:foregroundServiceType=(type 0x11)0x800`(= `FOREGROUND_SERVICE_TYPE_SHORT_SERVICE`).
  (`shortService` 문자열은 컴파일되어 dex 에 남지 않으므로 dex 표식 검사 대상이 아닙니다.)
- `classes.dex` 표식 확인: `PushWorkerService` · `FOREGROUND_SERVICE_TYPE_SHORT_SERVICE` 대신 상수 0x800(위 매니페스트 확인) ·
  `chrome-error://` · `lastMainFrameError` · `network_error` · `retryOnNetworkError` · `NET_RETRY_MIN_MS` ·
  `foreground_worker` · `worker_notification_title` · `메인 프레임 네트워크 오류` ·
  `네트워크 오류로 페이지를 열지 못했습니다` · `작업용 포그라운드` · `2.4`
- JS/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **통과 342 / 실패 0**
  (v2.4 신규 [57] `PushWorkerService`·매니페스트 `shortService`·FCM high priority·JobRunner 종료,
  [58] `PageError`·`onReceivedError` 기록·대기 루프 즉시 탈출·1회 재시도/`network_error`.
  기존 [52]·[56] 의 버전 검사는 `versionName 2.4` / `versionCode 13` 으로 갱신)
- Apps Script 로직 테스트: `python3 apps-script/tests/queue_test.py` → 21/21 통과 (Code.gs 변경 없음)
- 릴레이 계약 테스트: `python3 n100-relay/selftest_local.py` → 12/12 통과 (변경 없음)
- 산출물: `/workspace/downloads/coupang-bridge-v2.4.apk` (2,212,203B, md5 `2a44a421b4cebba111fd122109a27bdb`,
  sha256 `b5e6cb005d2c178a32f836a66a570b5a0b7ee5cb3f50c1db0f51c6e060528003`)
  - 드라이브: `coupang-bridge-v2.4.apk` (id (생략), (개인 Google 계정), 크기 일치 2,212,203B)
    공유(`anyone` reader)는 `needs_approval` — "Change file sharing = Ask first" 라서 사용자 승인 카드 대기
    (`ask:...:sar_01m9mwqdj17b5ce55w5bm8aatp:1`).

### v2.4 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 12 → **13**, `versionName` "2.3" → **"2.4"** |
| `PushWorkerService.kt` (신규) | 푸시 작업이 도는 동안만 유지하는 짧은 포그라운드 서비스. `start()`(=`startForegroundService`, 예외 시 false) / `stop()`, `onStartCommand` 첫 줄 `startForeground`(API 34+ 는 `FOREGROUND_SERVICE_TYPE_SHORT_SERVICE` 명시, 실패 시 `stopSelf`), `IMPORTANCE_LOW` 무음 채널(`bridge_push_work`), `START_NOT_STICKY`, 150초 워치독, `BridgeState.foregroundWorker` 반영 |
| `AndroidManifest.xml` | `<service android:name=".PushWorkerService" android:exported="false" android:foregroundServiceType="shortService" />` (API 34 형식, 별도 권한 없음 — `FOREGROUND_SERVICE` 기존 선언 사용) |
| `CoupangFcmService.kt` | `onMessageReceived` 에서 `message.priority == RemoteMessage.PRIORITY_HIGH`(또는 앱이 화면에 보임)이면 `PushWorkerService.start(this, source)` 후 `JobRunner.submitPush` — 시작 거부 시 로그만 남기고 기존 경로로 폴백 |
| `JobRunner.kt` | `handlePush` finally 에서 더 처리할 작업이 없으면(`wakeAgain` 아님) `PushWorkerService.stop(app)`, `health` 에 `foreground_worker`, 헤더 주석 |
| `BridgeState.kt` | `foregroundWorker`·`appVisible` + `snapshot()` 노출 |
| `MainActivity.kt` | `onResume`/`onPause` 에서 `BridgeState.appVisible` 기록 |
| `CoupangWebEngine.kt` | `PageError`(코드·설명·URL·시각), `lastMainFrameError`, `onReceivedError(isForMainFrame && http/https)` 기록(`ERR_ABORTED(-3)` 제외), `resetPageError()`/`onErrorPage()`/`pageErrorLine()`/`networkError()`, `retryOnNetworkError()`(여유 15초 이상일 때만 1.5초 뒤 1회), `waitForMove`/`waitForReady`/`waitForSearchPage` 즉시 탈출, `search`/`product`/`cartAdd` 시작 시 초기화 + 오류 시 `stage: network_error`, 오류 상태에서는 상세 재이동 생략 |
| `res/values/strings.xml` | `worker_channel_name`·`worker_channel_description`·`worker_notification_title`·`worker_notification_text` |
| `js-tests/run_tests.py` | [57]·[58] 추가, [52]·[56] 버전 검사 갱신 |
| `README.md` | v2.4 절·변경 이력·앱 버전·폴더 구성(`PushWorkerService.kt`) |

---

## 2026-12-12 v2.3 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음). `.android-build` 는 지우지 않고 유지.
- 빌드 명령(포그라운드, `--no-daemon`):
  `gradle --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -x lintVitalRelease assembleRelease assembleDebug`
  → 1회차 `BUILD SUCCESSFUL in 1m 58s`, 최종 수정 후 재빌드 `BUILD SUCCESSFUL in 1m 1s`.
  (v2.2 와 같이 이 환경(4GB)에서는 `lintVitalAnalyzeRelease` 가 OOM 이라 `-x lintVitalRelease` 로 건너뜀)
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.2 와 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='12' versionName='2.3'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- `classes.dex` 표식 확인: `결과 전송 성공` · `결과 전송 실패` · `남은 시간이 적어 재이동을 건너뜁니다` · `이미 해당 상품 상세 페이지에 있습니다` ·
  `sinceSeq` · `callDeadline` · `ENSURE_MIN_MS` · `verdictBudget` · `COMPLETE_ATTEMPTS` · `COMPLETE_RESERVE_MS` ·
  `widgetZone` · `widget_skipped` · `result_nodes` · `div[class*="productList"]` · `searchResult` · `2.3`
- JS/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 56개 시나리오 **통과 286 / 실패 0**
  (v2.3 신규 [53]~[56]. 기존 [52] 의 버전 검사는 규칙에 맞춰 `versionName 2.3` / `versionCode 12` 로 갱신)
- Apps Script 로직 테스트: `python3 apps-script/tests/queue_test.py` → 21/21 통과 (Code.gs 변경 없음)
- 릴레이 계약 테스트: `python3 n100-relay/selftest_local.py` → 12/12 통과 (변경 없음)
- 산출물: `/workspace/downloads/coupang-bridge-v2.3.apk` (2,204,011B, md5 `8668ef8ff9e66a85e844b9c629ea624c`,
  sha256 `91abdd10d961b427ec0d30e72689758c54d75a9786ead40b8d84e115bc8ff93b`),
  `/workspace/downloads/coupang-bridge-v2.3-debug.apk` (2,877,839B, md5 `b8a739a40ef1e8ad1cdedb9d8857d333`)
  - 드라이브: `coupang-bridge-v2.3.apk` (id (생략), (개인 Google 계정), 크기 일치)
    공유(`anyone` reader)는 `needs_approval` — "Change file sharing = Ask first" 라서 사용자 승인 카드 대기.

### v2.3 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 11 → **12**, `versionName` "2.2" → **"2.3"** |
| `WebViewHost.kt` | `createHeadless()` 의 선제 `view.loadUrl(HOME_URL)` **제거**(엔진이 필요할 때 한 번만 이동 — 로드·타임아웃 중첩 제거) |
| `JobRunner.kt` | `completeWithRetry()`(1.5초 간격 최대 3회, `COMPLETE_ATTEMPTS`/`COMPLETE_RETRY_DELAY_MS`), `WAKE_LOCK_MAX_MS` 90→110초, `MIN_JOB_MS`(8초)·`COMPLETE_RESERVE_MS`(12초), `runJob(app, type, params, deadline)` — WebView 생성 시간까지 포함한 마감으로 타임아웃 상한, 예산 부족 시 다음 작업 미시작, 작업 로그에 `elapsed_ms` 표시 |
| `CoupangWebEngine.kt` | `callDeadline`/`deadlineLeft()`/`timeUp()` + `evalScript` 대기 상한(300ms~8초), `loadAndWait` 예산 자름, `ENSURE_MIN_MS`(6초) 미만이면 상세 재이동 생략, `verdictBudget()` 로 담기 판정 폴링 제한, `isOnProductPage(pid, sinceSeq)` — `pageSeq` 증가 + `readyState != loading` 이면 `lastPageUrl` 로 통과, `SEARCH_READY_JS` 재작성(검색 경로 + 실제 결과 항목/종결 문구), `SEARCH_JS` 결과 목록 우선 + `widgetZone()` 으로 추천·최근 본 위젯 제외(`widget_skipped`, `result_nodes`), "이미 상세 화면" 준비 대기 15→10초 |
| `js-tests/run_tests.py` | [53]~[56] 추가, [52] 버전 검사 갱신 |
| `README.md` | v2.3 절·변경 이력·앱 버전 표기 |

---

## 2026-12-12 v2.2 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용. **새로 받은 것은 `androidx.webkit:webkit:1.11.0` 과 그 전이 의존성뿐**입니다.
- ⚠ 이번 빌드 환경(메모리 4GB)에서 `assembleRelease` 가 **`lintVitalAnalyzeRelease` 중 Gradle 데몬 OOM** 으로 죽었습니다
  (`hs_err_pid42.log`: `Native memory allocation (mmap) failed`). 그래서 이번만 **lint vital 을 건너뛰고**(`-x lintVitalRelease`)
  `-Xmx1536m --max-workers=2` 로 다시 돌려 `BUILD SUCCESSFUL in 44s`. `assembleDebug` 는 그대로 성공(1m 7s).
  다음 빌드에서 메모리가 넉넉하면 lint 까지 정상 수행됩니다.
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.1 과 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='11' versionName='2.2'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- `classes.dex` 표식: `; wv)` · `Version/4.0 ` · `setRequestedWithHeaderOriginAllowList` · `REQUESTED_WITH_HEADER_ALLOW_LIST` ·
  `deleteAllData` · `try{localStorage.clear();sessionStorage.clear();}catch(e){}` · `WebViewProfile` · `UA 위장` ·
  `storage_cleared` · `user_agent_raw` · `webview_profile` · `wv_stripped` · `androidx/webkit` 전부 확인
- JS/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 52개 시나리오 **통과 241 / 실패 0**
  (v2.2 신규 [52] = 위장 헬퍼·`; wv)`/`Version/4.0 ` 제거·UA 적용·빈 허용목록으로 X-Requested-With 차단·기능 지원 확인·
  JS/DOM/DB/3자 쿠키 설정·화면·헤드리스 양쪽 적용·WebStorage 삭제·스토리지 JS·전체/차단 초기화 인자·`webview_profile` 노출·webkit 의존성·버전)
  - 기존 [51] 의 `versionName 2.1` 검사는 버전이 계속 올라가는 규칙에 맞춰 `versionCode >= 10` 검사로 바꿨습니다.
- Apps Script 로직 테스트: `python3 apps-script/tests/queue_test.py` → 21/21 통과
- 릴레이 계약 테스트: `python3 n100-relay/selftest_local.py` → 12/12 통과
- 산출물: `/workspace/downloads/coupang-bridge-v2.2.apk` (2,199,915B, md5 `67e4686358b87b99a5b10877272a1c1e`,
  sha256 `d3504d0e89a080a323d713a805a04a681f6ba749599ebefe5751a7c9feb3e8de`),
  `/workspace/downloads/coupang-bridge-v2.2-debug.apk` (2,769,717B, md5 `826077cdc4ce7481d3bb77531ea4651a`,
  sha256 `d08396888628042f52d2bb01f1f0e600390d98da5aec2c6f6140de92dcf11c47`)
  - 드라이브: `coupang-bridge-v2.2.apk` (id (생략), (개인 Google 계정) 루트 `(내 드라이브 루트)`)
    파일 크기·md5 가 로컬 산출물과 일치. 공유(`anyone` reader)는 `needs_approval` — 사용자 승인 카드 대기.

### v2.2 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 10 → **11**, `versionName` "2.1" → **"2.2"**, `androidx.webkit:webkit:1.11.0` 추가 |
| `WebViewProfile.kt` (신규) | `configure()`(공통 설정+위장) · `disguiseUserAgent()`(`; wv)`→`)`, `Version/4.0 ` 제거) · `chromeLikeUserAgent()` · `hideRequestedWithHeader()`(`REQUESTED_WITH_HEADER_ALLOW_LIST` + `setRequestedWithHeaderOriginAllowList(settings, emptySet())`) · 결과를 `BridgeState.log`·`BridgeState.webViewProfile` 에 기록 |
| `MainActivity.kt` | `setupWebView()` 의 개별 `settings.apply{...}`/쿠키 설정을 `WebViewProfile.configure(view, "화면")` 로 교체, 미사용 import 정리 |
| `WebViewHost.kt` | 헤드리스 WebView 도 `WebViewProfile.configure(view, "백그라운드")` 사용(같은 설정 보장) |
| `CoupangWebEngine.kt` | `STORAGE_CLEAR_JS` 상수, `clearAllCookies(refreshHome, clearStorage=true)` 에 `WebStorage.getInstance().deleteAllData()` + 페이지 스토리지 정리, `clearBlockCookies(refreshHome, clearStorage=false)` 에 `storage_cleared` 보고, `wipeWebStorageNow()`/`wipeWebStorage()` 도우미 |
| `BridgeState.kt` | `webViewProfile: JSONObject?` 추가, `snapshot()` 에 `webview_profile` |
| `BridgeForegroundService.kt` | `/health` 에 `webview_profile`, `/api/clear-cookies*` 에 `storage` 옵션 |
| `JobRunner.kt` | `health` 결과에 `webview_profile`, `clear_cookies`/`clear_block_cookies` 에 `storage` 파라미터 |
| `js-tests/run_tests.py` | [52] v2.2 시나리오 추가, [51] 버전 검사 완화 |
| `README.md` | v2.2 절·API 표·폴더 구성·변경 이력 |

---

# (이하 v2.1 빌드 메모)

## 2026-12-12 v2.1 빌드에서 확인한 것
- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음). `assembleRelease assembleDebug` → `BUILD SUCCESSFUL in 2m 22s`.
  `compileDebugKotlin` 중 Kotlin 데몬이 한 번 재시작됐지만 빌드는 정상 완료(경고만).
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.0 과 동일, 덮어쓰기 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='10' versionName='2.1'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- `classes.dex` 표식: `clearBlockCookies`(4) · `clearAllCookies`(5) · `cookieStatus` · `_abck`/`bm_sz`/`ak_bmsc`/`bm_sv`/`bm_mi`/`bm_so` ·
  `clear_cookies` · `clear_block_cookies` · `removeAllCookies` · `removeSessionCookies` · `Max-Age=0` · `/api/clear-cookies`
  / `resources.arsc` 에 `쿠키초기화`, `전체 쿠키 초기화` 확인
- JS/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 51개 시나리오 **통과 214 / 실패 0**
  (v2.1 신규 [51] = 쿠키 초기화 메서드·6개 쿠키 이름·3개 호스트·만료 지시자·flush/clearCache·removeAllCookies/removeSessionCookies·
  Prefs 미사용·버튼/길게 누르기/레이아웃/라벨·JobRunner type·로컬 API·Code.gs 허용 type·versionName 확인)
- Apps Script 로직 테스트: `python3 apps-script/tests/queue_test.py` → 21/21 통과 (`clear_cookies` 를 허용 type 에 추가한 뒤에도 `bad_type` 시험 유지)
- 릴레이 계약 테스트: `python3 n100-relay/selftest_local.py` → 12/12 통과
- 산출물: `/workspace/downloads/coupang-bridge-v2.1.apk` (2,158,870B, md5 `ddd9daf99a2659b2b28433bea8205064`,
  sha256 `10895064e005adfd1d1bbd7cf0839addcbe8c1dda35a82b4f029c8d5d22e55f4`), `/workspace/downloads/coupang-bridge-v2.1-debug.apk`
  - 드라이브: `coupang-bridge-v2.1.apk` (id (생략), (개인 Google 계정))
    파일 크기·md5·sha256 이 로컬 산출물과 일치. 공유(`anyone` reader)는 사용자 승인 카드가 필요해 대기 중.

### v2.1 코드 변경 지점

| 파일 | 변경 |
|---|---|
| `app/build.gradle.kts` | `versionCode` 9 → **10**, `versionName` "2.0" → **"2.1"** |
| `CoupangWebEngine.kt` | `BLOCK_COOKIE_NAMES`·`COOKIE_HOSTS`·`COOKIE_EXPIRE` 상수, `clearBlockCookies()`·`clearAllCookies()`·`cookieStatus()` 및 내부 도우미(`blockCookiesByHost`, `deleteBlockCookies`, `cookieScopes`, `flushAndRefresh`, `runOnMainAndWait`) |
| `MainActivity.kt` | 상단 `쿠키초기화` 버튼(한 번=차단 쿠키, 길게=전체 쿠키 확인 창) → `JobRunner.submit` 으로 백그라운드 실행, 결과 Toast·로그 |
| `res/layout/activity_main.xml` | `btnCookies` 버튼(배터리 설정·로그 지우기 줄) |
| `res/values/strings.xml` | `cookie_reset`(쿠키초기화) 등 문구 |
| `JobRunner.kt` | 큐 type `clear_cookies`·`clear_block_cookies`·`cookie_status` 실행 + 요약 문구 |
| `BridgeForegroundService.kt` | `POST /api/clear-cookies`(mode block/all), `/api/clear-cookies/block|all`, `GET/POST /api/cookie-status` |
| `apps-script/Code.gs` | `ALLOWED_TYPES` 에 세 type 추가, `summarize_` 에 쿠키 작업 요약 추가(**재배포 필요**) |
| `may-client/coupang_bridge.py` | `cookies [--all]`·`cookie-status` 명령, 요약 출력 |

---

# (이하 v2.0 빌드 메모)

현재 소스는 **v2.0 (versionCode 9)** 입니다. 이번 빌드부터 FCM(Firebase Cloud Messaging)으로 푸시를 받아
스스로 큐를 처리하는 구조이고, 로컬 HTTP 서버(8765)는 기본 OFF 입니다.

> **버전 규칙 (2026-12-12 사용자 지시)**: 이제부터는 **사소한 수정이라도 빌드할 때마다 `versionName` 과 `versionCode` 를 올립니다.**
> 같은 버전명으로 여러 번 덮어 올리면 폰에 어느 빌드가 깔렸는지 구분할 수 없습니다(이번 v2.0 작업 중 실제로 겪음).
> 버전 올리기는 `app/build.gradle.kts` 의 두 값만 바꾸면 화면·알림·`/health` 에 모두 반영됩니다.

## 2026-12-12 v2.0 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용. **새로 받은 것은 Firebase/Google Play 라이브러리뿐**입니다.
  첫 빌드는 의존성 다운로드로 300초를 넘겨 한 번 더 실행했습니다(캐시로 이어짐). 이후 재빌드는 `1m` 안팎.
- Gradle 변경: 루트 `build.gradle.kts` 에 `com.google.gms.google-services:4.4.2`(apply false),
  app 모듈에 플러그인 적용 + `com.google.firebase:firebase-messaging:24.1.0`. `app/google-services.json` 필요.
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v2.0 동일, 덮어 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='9' versionName='2.0'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- 병합 매니페스트: `.CoupangFcmService`(MESSAGING_EVENT), `.BridgeApplication`, `FirebaseInstanceIdReceiver`,
  `default_notification_channel_id=bridge_push` 확인. `lintVitalRelease` → No issues found.
- APK 크기가 685KB(v1.7) → 2.14MB 로 늘었습니다(Push/Play 서비스 라이브러리).
- JS 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 50개 시나리오 **통과 185 / 실패 0**
  (v2.0 신규 = 검색/상품 착지 가드가 소스에 있는지 확인하는 [50])
- 산출물: `/workspace/downloads/coupang-bridge-v2.0.apk` (2,146,582B, md5 `aa4301b70bca8de3f955e51a0e9d0362`,
  sha256 `830be03787f47bec2473a99cf55a78b9f9fb14f5719e1b4acd1850d4ca49825b`),
  `/workspace/downloads/coupang-bridge-v2.0-debug.apk`
  - 드라이브 업로드: `coupang-bridge-v2.0.apk` (id (생략), (개인 Google 계정) 루트)
    중간 빌드본을 올린 뒤 최종본으로 `--replace` 했고 같은 id·링크가 유지됩니다. 업로드본 md5 일치 확인.

## v2.0 에서 실제로 확인한 동작 (실기기, 2026-12-12 11:54~12:05 KST)

- Apps Script 가 v2 로 배포되어 있었고(`version:2`, `fcm.sa_configured:true`), enqueue 시 `fcm.sent:true`.
- 폰에 v2.0 앱이 설치되어 FCM 토큰을 등록했고, 큐에 넣은 `health` 작업이 **푸시 → poll → 실행 → complete** 로
  자동 처리됨. 결과에 `mode:"fcm"`, `server:false`, `headless_webview:false` 확인.
- 검색(`0030`), 상품 상세(`0031`), 장바구니 담기(`0033`) 모두 FCM 경로로 실기기 통과 확인(메이 확인),
  이 중 검색 결과에는 새 필드 `is_search:true` 가 찍혀 **수정 빌드가 설치된 것**까지 확인됨.
- 시험 중 잡은 버그: `search` 가 **홈 화면을 검색 결과로 잘못 보고**하는 경우가 있었습니다
  (`url:https://www.coupang.com/`, 2.2초, `ok:true`). 원인은 홈 `onPageFinished` 를 검색 화면 이동으로
  오인하는 경쟁 조건(v1.7 부터 존재). → 검색/상품 **착지 URL 가드**를 추가(`not_search_page` / `not_product_page`).
- 운영 주의 1: **N100 `coupang-relay` 가 돌고 있으면** 3초 폴링으로 작업을 먼저 가져가 8765(닫혀 있음)로
  POST 하다 실패합니다(`연결 실패: <urlopen error [Errno 111] Connection refused>`). v2.0 부터는 릴레이를
  꺼야 FCM 단독으로 동작합니다.
- 운영 주의 2: 짧은 시간에 여러 번 상품 페이지를 열면 쿠팡이 Akamai 차단 페이지를 돌려줍니다
  (`blocked:true, block_reason:"akamai"`). 결과에 정직하게 표시되므로 그대로 재시도 판단에 쓰면 됩니다.
- 화면 없는(헤드리스) WebView 경로는 이번에 실기기로 재현하지 못했습니다(앱을 닫은 상태에서 푸시를 받는 경우).
  코드는 생성 실패 시 `webview_unavailable` 로 정직하게 보고하고 작업을 매달리게 두지 않습니다.

## v2.0 구조 요약

| 구성 | 역할 |
|---|---|
| `AppsScriptQueueClient` | `/exec` POST→302→GET 리다이렉트를 직접 따라가 `register_fcm`/`poll`/`complete` |
| `CoupangFcmService` | `FirebaseMessagingService`. data 메시지 → `JobRunner.submitPush` |
| `JobRunner` | PARTIAL_WAKE_LOCK(90초) → poll(v2 `jobs` 배열 / v1 `job` 1건 모두 지원) → 작업 실행 → complete |
| `WebViewHost` | 화면이 없을 때 앱 컨텍스트로 헤드리스 WebView 생성(화면 크기로 measure/layout 강제), 끝나면 destroy |
| `BridgeApplication` | 조용한 알림 채널(`bridge_push`)만 생성 |
| `MainActivity` | FCM 토큰 조회·재등록, 마지막 푸시/결과 표시, `지금 확인`(수동 poll), `스크립트`(큐 URL·토큰 수정), 로컬 서버 스위치(기본 OFF) |

---

# (이하 v1.7 빌드 메모)

현재 소스는 **v1.7 (versionCode 8)** 입니다. 앱 화면 상단 `tvVersion`, 알림 제목, `GET /health` 의 `version`
필드가 모두 `BuildConfig.VERSION_NAME` 을 쓰므로 `app/build.gradle.kts` 의 `versionName` 만 올리면 셋 다 바뀝니다.

## 2026-12-12 v1.7 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인 그대로 사용(새로 받은 것 없음).
  `JAVA_HOME=jdk-17.0.21.1+2`, `ANDROID_HOME=sdk`, `GRADLE_USER_HOME=gradle-home`, `local.properties` 는 `sdk.dir` 그대로.
- **웜 캐시**: `assembleRelease` → `BUILD SUCCESSFUL in 1m`(1회차), 최종 수정 후 재빌드 `46s`, `assembleDebug` `38s`.
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v1.6 과 동일, 덮어 설치 가능).
- `apksigner verify` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='8' versionName='1.7'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- APK `classes.dex` 안에 v1.7 표식(`이미 해당 상품 상세 페이지에 있습니다`, `준비 신호가 없습니다 → URL 직접 이동으로 다시 엽니다`,
  `only_offer_links`, `isProductDetailUrl`) 확인
- JS 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 49개 시나리오 **통과 179 / 실패 0**
  (v1.7 신규 7개 = 43 상세 화면 안 `offerList` 링크는 클릭 0회 / 44 리뷰·Q&A·판매자·`/item/` 링크 스킵 /
  45 검색 결과에서 `offerList` 를 건너뛰고 카드 링크 클릭 / 46 같은 번호의 깊은 경로보다 `/vp/products/PID` 카드 링크 우선 /
  47 Kotlin 상세 가드·착지 URL 확인 코드 존재 / 48 `?itemId=`·`vendorItemId=` 가 붙은 카드 링크는 정상 클릭 /
  49 같은 화면에서 두 번째 담기 요청 시 이전 담기 API 기록(hook)을 성공 근거로 재사용하지 않음)
- 산출물: `/workspace/downloads/coupang-bridge-v1.7.apk` (685,408B, md5 `51a6002a49f7a1dadb4d0740273f652c`,
  sha256 `2a765c63ce4aad03cc6333c4721e6a29c1f1bdb68331f217b75af7cfb2b1c75b`), `/workspace/downloads/coupang-bridge-v1.7-debug.apk` (956,298B)
  - 드라이브 업로드: `coupang-bridge-v1.7.apk` (id (생략), (개인 Google 계정) 루트 `(내 드라이브 루트)`) —
    중간 빌드본을 먼저 올린 뒤 최종본으로 `--replace` 했고 같은 id·링크가 유지됩니다. 업로드본 md5 일치 확인.

---

# (이하 v1.6 빌드 메모)

## 2026-12-12 v1.6 빌드에서 확인한 것

- 보관된 `/workspace/.android-build` 툴체인을 그대로 써서 새로 받은 것이 없습니다(요청대로 보존).
  `JAVA_HOME=jdk-17.0.21.1+2`, `ANDROID_HOME=sdk`, `GRADLE_USER_HOME=gradle-home`, `local.properties` 는 `sdk.dir` 그대로.
- **웜 캐시라 한 번에 끝났습니다**: `assembleRelease assembleDebug` → `BUILD SUCCESSFUL in 1m 3s`
  (v1.5 처럼 300초 제한에 걸리지 않음. `--no-daemon` 포그라운드 실행).
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` → `zipalign -p -f 4` → debug 키 서명
  (인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` — v1.3~v1.5 와 동일, 덮어 설치 가능).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='7' versionName='1.6'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- APK `classes.dex` 안에 v1.6 표식(`exactAddLabel`, `pointerdown`, `cart_button_not_found`, `debug`) 확인
- JS 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 42개 시나리오 **통과 152 / 실패 0**
  (v1.6 신규 5개 = 38 `<nav>` 로 감싼 하단 바 `div>span` 담기 클릭 / 39 `toolbar` 클래스 하단 바 / 40 nav 안 `장바구니` 보기 링크는 두고 담기만 클릭 /
  41 `div` 버튼 마우스 이벤트 전달 + click 1회 / 42 담기 실패 시 `debug` 진단)
- 산출물: `/workspace/downloads/coupang-bridge-v1.6.apk` (685,408B, md5 `e0978e048fb276261912f6cc647dc515`,
  sha256 `54941ab20e2a73042c8b0cb6616f495ce0b7977045318a684c2eb15596542c29`), `/workspace/downloads/coupang-bridge-v1.6-debug.apk`
  - 드라이브 업로드: `coupang-bridge-v1.6.apk` (id (생략), (개인 Google 계정) 루트) — 업로드본 md5 일치 확인

> v1.5 APK 와 파일 크기가 우연히 같습니다(685,408B). 내용은 다릅니다(md5·dex 표식 확인).

---

## 2026-12-12 v1.5 빌드에서 확인한 것

- 빌드 환경은 **v1.4 와 같은 절차**로 `/workspace/.android-build` 에 다시 구성했습니다(JDK 17.0.21.1 / Platform 35 /
  Build-Tools 35.0.0 / Gradle 8.10.2). **이번부터는 사용자 요청으로 이 툴체인을 지우지 않고 보관합니다** —
  다음 빌드는 `local.properties` 와 `GRADLE_USER_HOME` 만 맞추면 바로 `assembleDebug`/`assembleRelease` 가 돕니다.
- 첫 빌드는 캐시가 없어 셸 300초 제한에 걸렸습니다(같은 명령을 한 번 더 실행하면 이어서 끝납니다 — v1.4 메모와 동일).
  - `assembleDebug` → `BUILD SUCCESSFUL in 3m 17s` (두 번째 호출), `assembleRelease` → `BUILD SUCCESSFUL in 1m 15s`
- 릴리스는 서명 설정이 없어 `app-release-unsigned.apk` 로 나옵니다. `zipalign -p -f 4` 후
  `apksigner sign --ks ~/.android/debug.keystore --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android`
  로 **v1.3·v1.4 와 같은 debug 키**로 서명했습니다(인증서 SHA-256 `2d32…3fa2` 동일 → 기존 앱 위에 덮어 설치됨).
- `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
- `aapt dump badging` → `versionCode='6' versionName='1.5'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- JS 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 37개 시나리오 **통과 126 / 실패 0**
  (v1.5 신규 2개 = 링크 700개 뒤 하단 고정 바 `div>span` 담기 버튼 클릭 / 상단 와우할인가 4,970원 vs 추천 영역 17,982원)
- 산출물: `/workspace/downloads/coupang-bridge-v1.5.apk` (685,408B, md5 `dfd3b35ddd19831d7ae0de1f16fbec8f`),
  `coupang-bridge-debug.apk`, `coupang-mobile-bridge.zip`(39개 파일)

---

# (이하 v1.4 빌드 메모)

현재 소스는 **v1.4 (versionCode 5)** 입니다.

## 2026-12-12 v1.4 빌드에서 확인한 것

- v1.3 과 **같은 절차**로 JDK 17 / Platform 35 / Build-Tools 35.0.0 / Gradle 8.10.2 를 다시 내려받아 빌드했습니다.
- 이번엔 `build-tools;34.0.0` 라이선스 요구로 `assembleDebug` 가 실패했습니다
  (`Failed to install the following Android SDK packages as some licences have not been accepted`).
  → `app/build.gradle.kts` 에 `buildToolsVersion = "35.0.0"` 을 넣어 설치된 build-tools 를 쓰게 했습니다.
- 압축을 풀면 `gradle` 실행 비트가 빠져 `Permission denied` 가 납니다. `chmod -R +x gradle-8.10.2/bin` 필요.
- 결과:
  - `assembleDebug` → `BUILD SUCCESSFUL` (3분 51초), `assembleRelease` → `BUILD SUCCESSFUL` (1분 44초)
  - 릴리스 APK 는 서명 설정이 없어 `app-release-unsigned.apk` 로 나옵니다. `zipalign -p -f 4` 후
    `apksigner sign --ks ~/.android/debug.keystore --ks-key-alias androiddebugkey` 로 **v1.3 과 같은 debug 키**로
    서명했습니다(인증서 SHA-256 `2d32…3fa2` 동일 → 기존 앱 위에 덮어 설치됨).
  - `apksigner verify --verbose` → `Verifies`, v2 true / v3 true
  - `aapt dump badging` → `versionCode='5' versionName='1.4'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
  - JS 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → 35개 시나리오 **통과 110 / 실패 0**

---

# (이하 v1.3 빌드 메모)

`app-debug.apk` (package `com.hoeunworks.coupangbridge`, minSdk 26 / targetSdk 34, debug 키 v2 서명) 를 실제로
빌드해 확인한 환경과, 다음에 다시 빌드할 때 같은 함정을 피하기 위한 메모입니다.

현재 소스는 **v1.3 (versionCode 4)** 입니다. 앱 화면 상단 `tvVersion`, 알림 제목, `GET /health` 의 `version`
필드가 모두 `BuildConfig.VERSION_NAME` 을 쓰므로 `app/build.gradle.kts` 의 `versionName` 만 올리면 셋 다 바뀝니다.

> 2026-12-12 v1.2 빌드에서 확인한 것: AGP 8.7.3 이 `build-tools;34.0.0` 과 `platform-tools` 를 스스로 받아옵니다
> (라이선스 파일만 있으면 됨). 이번엔 `build-tools_r35_linux.zip` 을 `35.0.0` 에 풀어 두고 그대로 썼습니다.
> 빌드는 **포그라운드**로 돌려야 합니다. 백그라운드(`nohup`/`setsid`)로 띄우면 셸 호출이 끝날 때 JVM 이 함께 정리되어
> 로그가 "Daemon will be stopped at the end of the build" 에서 멈춥니다. 셸 한 번에 300초까지이므로
> 첫 빌드는 여러 번 나눠 실행하면 됩니다(캐시가 남아 이어집니다).

## 2026-12-12 v1.3 빌드에서 실제로 쓴 절차

빈 환경에서 4개 압축만 받아 SDK 디렉터리를 직접 만들었습니다(다운로드는 1분 안에 끝났습니다).

```bash
B=/workspace/.android-build && mkdir -p $B/dl && cd $B/dl
curl -sL -o jdk17.tar.gz   https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse
curl -sL -o gradle.zip     https://services.gradle.org/distributions/gradle-8.10.2-bin.zip
curl -sL -o buildtools.zip https://dl.google.com/android/repository/build-tools_r35_linux.zip
curl -sL -o platform35.zip https://dl.google.com/android/repository/platform-35_r02.zip

cd $B && tar xzf dl/jdk17.tar.gz -C .
python3 - <<'PY'
import zipfile
B='/workspace/.android-build'
for src, dst in [('dl/gradle.zip', B), ('dl/buildtools.zip', B+'/sdk/build-tools-tmp'), ('dl/platform35.zip', B+'/sdk/platforms')]:
    with zipfile.ZipFile(B+'/'+src) as z: z.extractall(dst)
PY
mkdir -p $B/sdk/build-tools && mv $B/sdk/build-tools-tmp/android-15 $B/sdk/build-tools/35.0.0
chmod -R +x $B/sdk/build-tools/35.0.0
mkdir -p $B/sdk/licenses && printf '\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n' > $B/sdk/licenses/android-sdk-license
echo "sdk.dir=$B/sdk" > android-app/local.properties

cd android-app
export JAVA_HOME=$B/jdk-17.0.21.1+2 PATH=$B/jdk-17.0.21.1+2/bin:$PATH ANDROID_HOME=$B/sdk GRADLE_USER_HOME=$B/gradle-home
$B/gradle-8.10.2/bin/gradle --no-daemon --console=plain assembleDebug
```

이번 결과(2026-12-12 v1.3):

- `assembleDebug` → `BUILD SUCCESSFUL` (캐시 없는 첫 컴파일 4분 51초, assemble 2분 56초)
- `aapt dump badging` → `versionCode='4' versionName='1.3'`, `sdkVersion:'26'`, `targetSdkVersion:'34'`
- `apksigner verify --verbose` → `Verifies`, v2 scheme `true`
- APK `classes*.dex` 안에 v1.3 표식(`webview_sleeping`, `절전 진입`, `about:blank`, `form.requestSubmit`,
  `btn-close`, `opened_search`, `쿠팡 홈으로 이동`)이 들어간 것을 확인
- sha256: `9eca1fafa5711f55e22f233abd0705816182f59f4a6a16441e9c5250e6fa73cd`
  (md5 `503f006e119ed64ffead0efb68883e7b` — 드라이브 업로드본과 md5 일치 확인)

> `apksigner`/`aapt` 는 `JAVA_HOME` 의 `java` 를 찾습니다. 셸에서 `export PATH=$JAVA_HOME/bin:$PATH` 를 함께 해야
> `exec: java: not found` 로 실패하지 않습니다(2026-12-12 확인).

## 검증된 조합

| 항목 | 버전 / 경로 |
|---|---|
| JDK | Temurin 17.0.21.1 (`api.adoptium.net` linux x64 tar.gz) |
| Android SDK Platform | `platforms;android-35` (안드로이드 15) |
| Build-Tools | `35.0.0` |
| Gradle | 8.10.2 (`services.gradle.org` bin zip, wrapper 포함) |
| AGP / Kotlin | 8.7.3 / 2.0.21 |

## 재빌드 순서

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk      # 또는 android-app/local.properties 에 sdk.dir=...
cd android-app
./gradlew assembleDebug                        # 결과: app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

APK 확인:

```bash
$ANDROID_HOME/build-tools/35.0.0/apksigner verify --verbose app/build/outputs/apk/debug/app-debug.apk
$ANDROID_HOME/build-tools/35.0.0/aapt dump badging app/build/outputs/apk/debug/app-debug.apk | head -1
```

JS 파서 회귀 테스트(목업 DOM, `pip3 install py-mini-racer` 필요):

```bash
cd js-tests
python3 run_tests.py      # 상세 가격/검색 카드/장바구니 판정/홈 검색/링크 클릭 26개 시나리오
```

## 함정 메모

1. `sdkmanager` 로 `platforms;android-35` 를 받으면 2025년 이후 저장소가 **platform rev 2** 를 주고,
   그 `package.xml` 은 **SDK XML version 4** 입니다. AGP 8.7.3(sdklib 31.x)은 **version 3까지만** 읽어서
   `Failed to find target with hash string 'android-35'` 로 실패합니다.
   - 해결: platform 디렉터리를 `platform-35` 원본 zip 내용물(`android.jar`, `build.prop`,
     `source.properties`, `data/` 등)으로 직접 채우면 package.xml 없이도 AGP가 정상 인식합니다.
   - 2026-12-12 재빌드에서도 같은 방법을 썼습니다(원본 zip: `platform-35_r02.zip` → `android-35/` 내용물을
     `$ANDROID_HOME/platforms/android-35/` 로 복사).
2. `--licenses` 는 최신 cmdline-tools 에서 더 이상 필요 없다는 경고만 냅니다. 라이선스 파일
   (`android-sdk/licenses/android-sdk-license`)만 있으면 됩니다.
3. `local.properties` 는 `.gitignore` 대상이므로 배포 zip 에 들어가지 않습니다. 각자 `sdk.dir` 를 지정하세요.
4. sdkmanager 대신 **build-tools 는 `build-tools_r35_linux.zip` 을 받아 `build-tools/35.0.0/` 에 그대로 풀어도**
   AGP 8.7.3 이 인식합니다(package.xml 없이 `source.properties` 만으로 동작, 2026-12-12 확인).
5. Gradle 데몬을 `--no-daemon` 으로 돌릴 때 첫 빌드는 의존성 다운로드 때문에 5분 이상 걸릴 수 있습니다.
   중간에 끊기면 같은 명령을 다시 실행하세요(캐시가 남아 이어서 진행됩니다).
6. 셸에서 백그라운드로 빌드를 띄우지 마세요. 호출이 끝나면 JVM 이 정리되어 로그가 멈춥니다(2026-12-12 확인).
7. 이번 빌드 결과: `assembleDebug` → `BUILD SUCCESSFUL`, `apksigner verify` → `Verifies`(v2 true),
   `aapt dump badging` → `versionCode='3' versionName='1.2'`. APK 안 `classes*.dex` 에 새 JS 표식
   (`cart_api_ok`, `badge_increase`, `data-cb-main`, `price_source`)이 들어갔는지 확인했습니다.
8. JS 파서는 `js-tests/` 의 목업 DOM 테스트로 검증합니다(아래). v1.3 에서 홈 검색·배너 닫기·상품 링크 클릭·
   페이지 상태 판정 10개 시나리오를 더했습니다(총 26개, `통과 80 / 실패 0`).
9. 빌드가 끝나면 `/workspace/.android-build`(JDK·SDK·Gradle 캐시, 약 1.6GB)는 **2026-12-12 v1.5 부터 보관**합니다
   (사용자 요청: 추가 수정 빌드를 빠르게 돌리기 위함). 지울 때는 이 디렉터리만 지우면 되고, 다음 빌드 때 위 절차로 다시 만듭니다.
