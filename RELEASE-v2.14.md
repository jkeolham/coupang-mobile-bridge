## v2.14 — 슬림 상단 바·설정/로그 접기·스크롤

앱 화면에서 설정 패널과 하단 로그창이 WebView 공간을 너무 많이 차지하던 문제를 고쳤습니다.
이제 맨 위에는 **한 줄 상태 요약 + `설정 ▾` 버튼**만 남고, 설정 패널과 로그창은 접었다 펼 수 있습니다.

### 바뀐 화면 구조

1. **슬림 상단 바 (항상 표시, 1줄)**
   - 왼쪽: `v2.14 · FCM 대기 · 대한항공 확인 전` 같은 한 줄 상태 요약(`tvHeaderSummary`)
   - 오른쪽: **`설정 ▾` / `접기 ▴`** 토글 버튼(`btnToggleSettings`) — 브랜드 색 강조 버튼이라 찾기 쉽습니다.
2. **한 줄 빠른 조작 바**
   - `쿠팡` · `네이버` · `대한항공` · `←` · `↻` 만 작게 배치 (`btnQuickCoupang`·`btnQuickNaver`·`btnQuickKal`·`btnQuickBack`·`btnQuickReload`)
3. **설정 패널 접기/펼치기 + 스크롤**
   - 기존 상단 설정·버튼 전체(로컬 서버 스위치, FCM, 스크립트/지금 확인, IP/토큰/복사, 쿠팡·네이버·대한항공 버튼, 배터리/로그 지우기/쿠키초기화, 업데이트 확인)를 `MaxHeightScrollView`(`settingsScroll`) 안에 넣었습니다.
   - 내용이 길면 **화면 높이의 50%** 에서 잘려 안에서 스크롤됩니다(펼쳐도 WebView 가 완전히 가려지지 않음).
   - **기본은 접힘**이고, 접힘 상태는 `SharedPreferences`(`settings_collapsed`)에 저장되어 앱을 다시 열어도 유지됩니다.
   - `쿠팡`·`네이버 로그인`·`대한항공 로그인` 등 페이지를 여는 버튼을 누르면 설정 패널이 **자동으로 접히면서** 바뀐 화면이 바로 보입니다.
4. **하단 로그창 접기/펼치기**
   - 하단 `요청 로그` 바의 **`로그 ▾` / `로그 숨김`** 버튼(`btnToggleLog`)으로 검은 로그창(`tvLog`)을 접고 펼칩니다. **기본 접힘**이며 `log_collapsed` 로 저장됩니다.
   - 펼치면 기존처럼 최근 요청 로그(최대 5줄)를 보여 주고, `로그 지우기` 는 그대로 동작합니다.

접었을 때 화면은 상단 바 + 빠른 조작 바 + 하단 로그 바(약 90dp)만 남아 **WebView 가 화면의 85~90% 이상**을 차지합니다.

### 호환성

- 기존 버튼 ID·동작(쿠팡/장바구니/뒤로/새로고침, 네이버 로그인·장바구니·상태, 대한항공 로그인·홈·상태, 쿠키초기화, 배터리 설정, 로그 지우기, 업데이트 확인, FCM 재등록, 스크립트, 큐 확인)과 `SharedPreferences` 키는 그대로 유지했습니다.
- 쿠팡·네이버·대한항공 WebView 엔진, `JobRunner`, FCM, 인앱 업데이트(`GitHub Releases`)는 변경 없습니다.
- 새 `SharedPreferences` 키는 `settings_collapsed`·`log_collapsed` 두 개뿐입니다.

### 검증

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **83개 시나리오 555검사 통과 / 실패 0** (v2.14 UI 소스 검사 20개 추가)
- 네이버 회귀: 30개 시나리오 **206검사 통과 / 실패 0**
- 대한항공 회귀: **199검사 통과 / 실패 0**
- Apps Script 큐: **39/39 통과** (서버 변경 없음 — 재배포 불필요)
- APK: `versionCode 23` · `versionName 2.14` · `apksigner verify` → `Verifies` (v2·v3 true)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673…3fa2`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(Apps Script URL·토큰 기본값 비움). dex·resources 에서 `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**
  - `coupang-bridge-v2.14.apk` 2,343,331B · md5 `049c2ffb3d33fa884ca8313413b719a1` ·
    sha256 `87cece60e7994c9d8b38a8f2ad96ebe8ad6d7e3bb8665502c26da1dd1346dbab`

### 업데이트 방법

앱 화면에서 **`설정 ▾` → `업데이트 확인`** 을 누르면 새 버전을 내려받아 설치 화면이 열립니다.
또는 GitHub Releases `v2.14` 의 `coupang-bridge-v2.14.apk` 를 받아 덮어쓰기 설치하면 됩니다.
기존 설정(토큰·스크립트 URL·로그인 쿠키)은 그대로 유지됩니다.
