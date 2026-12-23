## v2.13 — 대한항공 브리지 추가: 예약·발권

같은 앱·같은 큐에 **대한항공(www.koreanair.com) 예약·발권** 엔진을 추가했습니다.
앱 화면에 `대한항공 로그인` · `대한항공` · `대한항공 상태` 버튼과 상태줄이 들어갑니다.

### 지원 작업 (`kal_*`)

- `kal_status` — 로그인 여부, 회원명·스카이패스 번호(마스킹), 등급, 현재 URL
- `kal_search` — 편도/왕복 검색(일반 유상 / `award` 보너스 마일리지) → 편명·출도착시각·공항·운임/마일리지·잔여석·매진
- `kal_mileage` — 보유/사용 가능 마일리지, 회원 등급, 소멸 예정
- `kal_reservations` — 내 예약 목록(PNR·e-티켓·구간·일시·상태·발권 여부) / 비회원 조회
- `kal_book_prepare` — 항공편·운임 → 탑승객 → 좌석/부가서비스 → **결제 직전 스냅샷**(최종 금액·운임/유류할증료/세금·마일리지·환불/변경 규정·여정)
- `kal_issue` — 예약·발권
  - `confirm: true` 가 없으면 결제 버튼을 누르지 않고 `needs_confirm` + 금액/구간 요약
  - `confirm: true` 여도 카드 입력·3DS·간편인증·보안키패드 등 **사용자 직접 인증이 필요한 화면**이면
    `awaiting_user_auth` 로 핸드오프 — 앱 화면의 대한항공 WebView를 전면으로 띄우고 알림을 보냅니다.
    사용자가 폰에서 인증을 마친 뒤 다시 요청하면 발권 결과를 확인합니다.
  - 발권 완료 화면이면 `ticketed` + PNR·전자항공권 번호(180-…)·구간
- `kal_navigate` / `kal_dom_snapshot` — 화면 이동, 실기기 DOM 튜닝용 안전 스냅샷(민감 입력칸 value `***`)

### 안전

- 카드번호·CVC·결제 비밀번호·PIN 같은 민감값은 파라미터로 받지 않고(거부), 로그·큐·응답·스냅샷에 평문으로 남기지 않습니다.
- 회원명·스카이패스 번호·탑승객 이름은 마스킹합니다.

### 검증

- 대한항공 회귀: **199검사 통과 / 실패 0** (`run_koreanair_tests.py`)
- 쿠팡 회귀: 535검사 통과 / 실패 0 · 네이버 회귀: 206검사 통과 / 실패 0
- Apps Script 큐: 39/39 통과
- APK: `versionCode 22` · `versionName 2.13` · `apksigner verify` → `Verifies` (v2·v3)
  - 이전 버전과 같은 키(인증서 SHA-256 `2d325673...`)로 서명 → 덮어쓰기 설치 가능
  - 공개 배포본(Apps Script URL·토큰 기본값 비움). dex·resources 에 `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**
  - `coupang-bridge-v2.13.apk` 2,331,043B · md5 `8e91305b279136a60e5313fa0e890142` ·
    sha256 `fcd6a86353ba2c62d2be517b82562e5d272679fb4ebafd0d99d7672bc315a270`

### 앱 설치 후 할 일

1. **Apps Script 재배포(필요)**: `kal_*` type 8종은 `Code.gs` v2.13의 ALLOWED_TYPES에 추가됐습니다.
   재배포 전에도 `kal-status --legacy`(health), `kal-search --legacy`(search+site), `kal-navigate --legacy`(open+site)만 동작합니다.
2. 앱 화면에서 **`대한항공 로그인`**을 눌러 한 번 직접 로그인합니다(세션은 쿠키로 유지).
3. **`대한항공 상태`**로 로그인·회원명(마스킹)·스카이패스 번호(마스킹)를 확인합니다.
4. 첫 검색 전에 `kal-dom-snapshot` 으로 실제 DOM을 한 번 읽어 셀렉터를 맞추는 튜닝이 필요할 수 있습니다.
   (대한항공 실제 DOM 셀렉터는 아직 실기기 실측 전입니다.)

> 이 APK 는 개인용 브리지 앱입니다. 결제·인증 입력은 Z폴드8 화면에서 사용자가 직접 합니다.
