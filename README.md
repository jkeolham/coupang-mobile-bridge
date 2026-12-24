# 쿠팡 모바일 브리지 (Z폴드8 WebView + Tailscale + N100 경량 릴레이)

집/회사 IP와 Linux 서버 브라우저로는 쿠팡이 막히기 때문에, **실제 5G 안드로이드 폰의 WebView**로
쿠팡을 보고 그 결과를 메이가 받아 보는 구조입니다. 중간에 AI(자비스)는 전혀 개입하지 않고,
포트를 열지도 않습니다.

```
 메이 (Apps Script 호출)                     집 N100                           Z폴드8 (5G)
 ─────────────────────         ────────────────────────────       ─────────────────────────────
  enqueue(작업 등록) + wait(결과 조회)      relay_poller.py (systemd --user)      앱: LocalHttpServer :8765
        │                                  │  3초 폴링(유휴 시 15초)        │  Authorization: Bearer
        ▼                                  ▼                                ▼
 [Apps Script 큐]  ◀── poll ──────  큐에서 작업 꺼냄 ── POST ──▶  /api/search · /api/product
  (Script Properties)                     │                        /api/cart/add
        ▲                                  │                                │
        └────── complete(결과) ────────────┘                                ▼
                                                                   실제 Android WebView
                                                                        │
                                                                        ▼
                                                             www.coupang.com (모바일 IP)
```

- **외부 포트 개방 없음**: N100은 Apps Script HTTPS로 나가기만 하고, 폰은 Tailscale 사설 IP(100.x)로만 받습니다.
- **결제 자동화 없음**: 검색 / 상품 상세 / 장바구니 담기까지만. 결제는 폰에서 직접.
- **AI 개입 없음**: 큐에 쌓인 JSON 작업을 그대로 옮기는 얇은 중계만 있습니다.

**앱 버전: v2.16** (`versionCode` 25) — 앱 화면 상단과 알림 제목, `GET /health` 의 `version` 필드에 같은 값이 나옵니다.
쿠팡 + **네이버 쇼핑(스마트스토어·브랜드스토어)** + **대한항공 예약·발권** 을 한 앱·한 큐로 처리합니다.

> 빌드 규칙(2026-12-12 사용자 지시): **사소한 수정이라도 빌드할 때마다 `versionName`·`versionCode` 를 올립니다.**
> 같은 버전명으로 덮어 올리면 폰에 어느 빌드가 깔렸는지 구분할 수 없습니다.

---

## v2.0 — FCM 푸시 무전력 대기 (2026-12-12)

평소에 앱을 닫아 두고, **작업이 생겼을 때만 FCM 푸시로 폰이 깨어나 처리**하는 구조입니다.
Tailscale·N100 릴레이·포그라운드 서비스를 상시 띄우지 않아도 되므로 배터리 소모가 거의 없습니다.

```
 메이 → [Apps Script 큐 + FCM 발송] ──푸시──▶ Z폴드8 앱(CoupangFcmService)
             ▲                                        │
             └──────── poll / complete ───────────────┘  (WebView 로 쿠팡 작업)
```

| 항목 | v1.7 (이전) | v2.0 |
|---|---|---|
| 상시 대기 | 로컬 HTTP 서버 8765 + 포그라운드 서비스 + Tailscale | **FCM 수신만** (소켓·서비스 없음) |
| 작업 전달 | N100 릴레이가 폰 IP로 POST | Apps Script 가 FCM 푸시 → 앱이 큐를 직접 poll |
| WebView | Activity 안에서만 | Activity 없으면 **백그라운드(헤드리스) WebView** 를 만들어 쓰고 끝나면 파기 |
| 절전 | 요청 2분 뒤 `about:blank` + `pauseTimers()` | 동일(화면용) + 작업 후 백그라운드 WebView 즉시 정리 |
| 로컬 서버 | 기본 켜짐 | **기본 꺼짐**(스위치로 켤 수 있음) |

- 새 파일: `AppsScriptQueueClient.kt`(큐 직접 통신), `CoupangFcmService.kt`(푸시 수신),
  `JobRunner.kt`(WakeLock 90초 + poll → 작업 → complete), `WebViewHost.kt`(헤드리스 WebView), `BridgeApplication.kt`
- Firebase: `google-services.json` + `com.google.gms.google-services` 4.4.2 + `firebase-messaging:24.1.0`
- 앱 화면: `v2.0 · FCM 푸시 대기 중`, FCM 토큰 꼬리, 마지막 푸시 시각·결과, `FCM 재등록`, `지금 확인`, `스크립트`(큐 URL·토큰 수정)
- **전제**: Apps Script 웹앱이 `register_fcm` 액션과 FCM 발송을 지원해야 합니다(v1 배포본은 `unknown_action` 을 돌려줍니다).

---

## v2.1 — 쿠키 초기화 (2026-12-12)

Z폴드8에서 홈(`m.coupang.com`)은 열리는데 손으로 검색해도 Akamai 차단 페이지(`쿠팡!`)가 뜨는 상태를 풀기 위한 버전입니다.
WebView 안에 **오염된 Akamai 봇 탐지 쿠키**가 남아 있으면 앱을 지웠다 깔아도(데이터 삭제 전까지) 계속 차단되므로, 앱 안에서 쿠키를 지울 수 있게 했습니다.

| 방법 | 무엇을 지우나 | 로그인 | 쓰는 법 |
|---|---|---|---|
| 상단 **`쿠키초기화`** 버튼 한 번 | Akamai 차단 쿠키만 (`_abck`, `bm_sz`, `ak_bmsc`, `bm_sv`, `bm_mi`, `bm_so`) | **유지** | 앱 화면에서 누름 |
| 같은 버튼 **길게 누르기** | 전체 쿠키(`removeAllCookies` + `removeSessionCookies`) | 풀림(다시 로그인) | 확인 창에서 `전체 초기화` |
| `POST /api/clear-cookies` | `{"mode":"block"}`(기본) 또는 `{"mode":"all"}` | 모드에 따름 | 로컬 서버(8765)가 켜져 있을 때 |
| 큐 작업 `clear_block_cookies` / `clear_cookies` | 앱과 동일 | 모드에 따름 | `python3 may-client/coupang_bridge.py cookies [--all]` |

- 차단 쿠키 삭제는 `.coupang.com` · `www.coupang.com` · `m.coupang.com` 세 호스트에 대해 **host-only / `Domain=<host>` / `Domain=.coupang.com` 세 범위**로 `Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT` 를 보내고, `flush()` + `webView.clearCache(true)` 후 쿠팡 홈을 다시 엽니다.
- 결과는 `BridgeState.log`(앱 아래 로그)와 응답에 남습니다: `found`(지우기 전 있던 차단 쿠키), `removed`(지운 이름), `remaining`(남은 것), `login_cookie_count`(호스트별 쿠키 개수).
- **SharedPreferences(앱 토큰·디바이스 설정)는 어느 경로도 건드리지 않습니다.** 전체 초기화 뒤에도 FCM 등록과 브리지 토큰은 그대로입니다.
- 그래도 차단이 풀리지 않으면 길게 눌러 전체 초기화 → 앱 화면에서 다시 로그인하세요.
- 원격(큐) 경로를 쓰려면 Apps Script 를 다시 배포해야 합니다(`ALLOWED_TYPES` 에 `clear_cookies`·`clear_block_cookies`·`cookie_status` 추가됨).

---

## v2.2 — 일반 모바일 크롬 위장 + WebStorage 초기화 (2026-12-12)

같은 LTE 망·같은 Z폴드8에서 **삼성 인터넷은 `제로콜라` 검색이 정상**인데 브리지 앱의 WebView 만
전체 쿠키 초기화 직후에도 **0.9초 만에 Akamai 차단(`쿠팡!`)** 에 걸렸습니다. 남은 차이는 IP 가 아니라
**WebView 지문**이었고, Android WebView 가 기본으로 노출하던 세 가지를 지웠습니다.

| 원인 | v2.2 처리 |
|---|---|
| `User-Agent` 안의 `; wv)` · `Version/4.0 ` | `; wv)` → `)`, `Version/4.0 ` 삭제 → 일반 모바일 Chrome UA |
| 모든 요청의 `X-Requested-With: com.hoeunworks.coupangbridge` | `androidx.webkit` 의 `WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())` 로 차단 |
| `CookieManager` 로 안 지워지는 `localStorage`/`sessionStorage` | `clearAllCookies()` 에 `WebStorage.getInstance().deleteAllData()` + `localStorage.clear();sessionStorage.clear()`, `clearBlockCookies(storage=true)` 로도 선택 가능 |

- 위장·설정은 새 파일 `WebViewProfile.kt` 한 곳에 모았습니다. **화면 WebView(`MainActivity`)와 헤드리스 WebView(`WebViewHost`)가 같은 코드**를 씁니다
  (`javaScriptEnabled`·`domStorageEnabled`·`databaseEnabled`·쿠키 수용·3자 쿠키까지 동일).
- 적용 결과는 앱 로그에 `UA 위장(화면): AppleWebKit/537.36 ... · X-Requested-With 차단` 처럼 남고,
  `GET /health` 와 큐 `health` 작업의 **`webview_profile`** 필드(UA 전문, `wv_stripped`, `version_stripped`, `requested_with`, `where`)로 폰을 직접 보지 않고도 확인할 수 있습니다.
- `requested_with` 값: `blocked`(차단됨) / `unsupported`(설치된 WebView 가 기능 미지원) / `failed`.
- `X-Requested-With` 는 WebView 2022년 말 폐지 대상이라 최신 WebView 에서는 원래 안 붙을 수 있습니다. 그때도 결과는 `blocked`(허용 목록 빈 집합)로 남습니다.
- 쿠키 초기화 API 에 `storage` 옵션이 붙었습니다: `{"mode":"all"}` 은 기본으로 스토리지까지, `{"mode":"block","storage":true}` 는 로그인 쿠키를 남기고 스토리지만 추가 정리.
  전체 초기화 결과에 `storage_cleared` 가 추가됩니다.

---

## v2.3 — 백그라운드 지연·`leased` 고착, 검색 오판 수정 (2026-12-12)

실기기 v2.2 에서 작업 세 건이 연달아 실패하며 확인된 문제입니다(`job_20261212_165918_0064`,
`job_20261212_170008_0065`). 백그라운드 작업이 **48~151초**까지 늘어나고, 그 사이 wake lock 이 풀리면
작업이 큐에서 `leased` 로 남아 다음 푸시까지 멈췄습니다. 실패 사유는
`not_product_page`(현재 주소는 이미 `https://m.coupang.com/vp/products/1275124832` 인데도) 였고,
검색은 결과가 그려지기 전 **35~42ms** 만에 추천 캐러셀 상품을 집어 왔습니다.

| 증상 | 원인 | v2.3 처리 |
|---|---|---|
| 백그라운드 작업 48~151초 | `WebViewHost.createHeadless()` 가 마지막에 `loadUrl(HOME_URL)` 을 선제 호출하고, 곧바로 `CoupangWebEngine` 이 다시 `openHomeIfNeeded()`/`loadAndWait()` 로 같은 홈을 열어 **로드·타임아웃이 중첩** | 헤드리스 생성 시 선제 홈 로드를 **제거**(이동은 작업 엔진이 필요할 때 한 번만) |
| 한 작업이 80초 예산 초과 | `navigateToProduct()`(최대 25초) + `ensureOnProductPage()` 재이동(또 25초) + `evaluateJavascript` 대기(8초)가 겹침. `runJob` 은 작업 시작 시점의 남은 시간만 계산 | 엔진 전체 마감(`callDeadline`) 도입 — `loadAndWait`·`evalScript`·담기 판정 폴링이 마감 안에서 잘림. **남은 시간이 6초 미만이면 재이동을 걸지 않고** 지금 판정대로 반환. `runJob` 은 WebView 생성까지 포함한 마감(`PUSH_BUDGET_MS - complete 예약분`)으로 타임아웃 상한을 잡음 |
| `leased` 고착 | `client.completeJob()` 을 **1회만** 호출. 그 한 번이 네트워크 오류면 결과가 큐에 닿지 않고 lease(120초)가 만료될 때까지 밀림 | 결과 보고를 **1.5초 간격 최대 3회 재시도**(큐의 `complete` 는 같은 `job_id` 중복 보고를 멱등 처리). wake lock 90초 → **110초**, 예산이 8초 미만 남으면 새 작업을 시작하지 않음 |
| `not_product_page` 오판 | `lastPageUrl` 은 이미 상품 상세인데, 방금 던진 `PAGE_STATE_JS` 가 **이전 페이지 DOM 문맥**에서 실행되어 `href` 가 이전 주소로 나옴 | `isOnProductPage(pid, sinceSeq)` — 이번 호출에서 `pageSeq` 가 늘었고(= `onPageFinished` 로 그 상품 URL 착지) `document.readyState !== 'loading'` 이면 정상 통과. 이전 페이지 주소를 읽은 경우에만 `lastPageUrl` 로 판정 |
| 검색 35~42ms 조기 파싱 | `SEARCH_READY_JS` 가 `a[href*="/vp/products/"]` 하나만 보면 `1` 을 반환 | 주소가 **검색 결과 화면**(`/np/search`·`/nm/search`·`searchResult`·`/search`)이고, **실제 결과 항목**(`li.search-product`·`li[class*=ProductUnit]`·결과 리스트 컨테이너의 상품 링크)이나 `상품이 없습니다`·`사용권한` 문구가 뜬 뒤에만 `1`. 범용 상품 링크 검사 제거 |
| 추천(`120x120ex`) 상품 섞임 | `SEARCH_JS` 가 문서 전체 상품 링크를 순서대로 수집 | 실제 결과 목록(`li.search-product`/`ProductUnit` …) 우선 → 없으면 결과 리스트 컨테이너(`#productList`, `ul/div[class*=productList]` …) → 그래도 없으면 문서 전체에서 **추천·최근 본 상품·캐러셀 위젯(`recommend`/`recent`/`carousel`/`swiper`/`banner`/`related`/`최근 본`/`추천`) 제외**. 결과에 `widget_skipped`·`result_nodes` 진단 필드 추가 |

- 목업/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → **56개 시나리오 통과 286 / 실패 0**
  (v2.3 신규 [53] 검색 준비 신호 — 홈·추천 링크만 / 결과 항목 / 결과 없음 / 사용권한, [54] 최근 본 상품·추천 위젯 제외,
  [55] 결과 리스트 컨테이너 폴백, [56] 착지 오판·예산 상한·결과 보고 재시도·선제 홈 로드 제거 소스 검사)
- 릴레이·스크립트 계약 테스트도 그대로 통과: Apps Script 21/21, N100 릴레이 12/12.


---

## v2.4 — 백그라운드 네트워크 차단 방지 + 에러 즉시 감지 (2026-12-12)

실기기 v2.3 테스트에서 `search "시금치"`(`0067`)는 추천 캐러셀 없이 통과했지만,
`product 6525861606`(`0068`)은 **화면이 꺼진 백그라운드**로 내려간 뒤
`url: "chrome-error://chromewebdata/"`, `title: "웹페이지를 사용할 수 없음"`, `elapsed_ms: 69802`,
`load_timeout: true` 로 끝났고, 다음 푸시(`0069`)가 올 때까지 완료 보고가 밀렸습니다.
안드로이드(삼성 One UI 백그라운드 네트워크 제한 / Doze)가 앱 프로세스의 네트워크를 끊은 것이 원인입니다.

| 증상 | 원인 | v2.4 처리 |
|---|---|---|
| 화면 꺼짐 → `chrome-error://chromewebdata/`, 70초 뒤 `load_timeout` | 평소 "무전력 대기" 구조라 작업 중에도 앱이 백그라운드 상태. Doze·One UI 가 네트워크를 차단 | 푸시를 받으면 **작업이 도는 동안만** 짧은 포그라운드 서비스 `PushWorkerService`(`foregroundServiceType="shortService"`, API 34)를 `startForegroundService` 로 띄움. FCM high priority 푸시는 Android 12+ 에서도 FGS 시작이 허용되는 예외. `startForeground` 는 `onStartCommand` 첫 줄(5초 규칙), 실패(`ForegroundServiceStartNotAllowedException`·`startForeground` 예외)하면 조용히 기존 `JobRunner.submitPush` 경로로 폴백. 알림은 `IMPORTANCE_LOW` 무음 채널, `JobRunner.handlePush` 가 끝나면(남은 작업이 없으면) **즉시 종료**(`PushWorkerService.stop()` → `stopService`/`onDestroy`, 서비스 자체 워치독은 `stopSelf()`) — 유휴 시 무전력 대기 유지. 안전장치로 150초 워치독 |
| 오류 페이지를 알아채지 못해 마감까지 대기 | `onReceivedError` 는 `BridgeState.lastError` 에만 남기고, `waitForMove`/`waitForReady` 는 70초 마감까지 계속 폴링 | `onReceivedError(isForMainFrame && http/https)` 를 `lastMainFrameError`(코드·설명·URL·시각)로 기록. `waitForMove`·`waitForReady`·`waitForSearchPage` 루프가 `onErrorPage()`(`lastMainFrameError != null` 또는 `lastPageUrl` 이 `chrome-error://`)를 보면 **즉시 `return false`**. 새 로드(`loadAndWait`·각 작업 시작) 때 `resetPageError()`. `ERR_ABORTED(-3)` 는 리다이렉트·취소로도 생기므로 치명 오류에서 제외 |
| 실패 보고가 늦어 큐가 막힘 | 오류를 `load_timeout` 으로만 보고 | `product`/`cart_add`/`search` 는 네트워크 오류로 멈췄을 때 마감 여유가 15초 이상이면 **1.5초 쉬고 1회만 재시도**, 여유가 없거나 재시도도 실패하면 즉시 `stage: "network_error"` 로 실패 반환. `error` 필드에 원인(설명·코드·URL), `network_error: true`, `error_code`, `error_description`, `error_url`, `network_retry` 를 함께 담음. 오류 상태에서는 상세 재이동(25초 로드)을 걸지 않음 |

- 목업/소스 회귀 테스트: `python3 android-app/js-tests/run_tests.py` → **v2.10 시점 71개 시나리오 통과 455 / 실패 0**
  (이 절은 v2.4 기록입니다. v2.4 신규 [57] `PushWorkerService`/매니페스트 `shortService`/FCM high priority/JobRunner 종료 소스 검사,
  [58] `PageError`·`onReceivedError` 기록·대기 루프 즉시 탈출·1회 재시도/`network_error` 소스 검사.
  기존 [52]·[56] 의 버전 검사는 `2.4`/`13` 으로 갱신)
- 릴레이·스크립트 계약 테스트도 그대로 통과: Apps Script 21/21, N100 릴레이 12/12.

---

## v2.5 — 네이버 쇼핑(스마트스토어·브랜드스토어) 통합 (2026-12-13)

네이버 로그인은 원격 브라우저에서 `"이 환경에서는 로그인할 수 없어요"` 로 막히지만, **Z폴드8의 실제 WebView** 에서는
한 번 로그인하면 쿠키(NID_AUT·NID_SES)가 유지됩니다. 그래서 별도 앱 대신 이 앱의 **Apps Script 큐 + FCM + WebView** 를 그대로 쓰고,
네이버 전용 엔진만 추가했습니다. 결제는 여전히 하지 않습니다(검색·상세·장바구니 담기까지).

| 항목 | 내용 |
|---|---|
| 새 엔진 | `NaverWebEngine.kt` — 쿠팡 엔진과 **같은 WebView** 를 빌려 씀(로그인 쿠키 공유). 쿠팡 엔진의 `WebViewClient` 는 건드리지 않아 v2.4 동작에 회귀 없음 |
| 작업 타입 | `naver_search` · `naver_product` · `naver_cart_add` · `naver_login_status` (**Apps Script 재배포 후**) |
| 재배포 전 우회 | 기존 `search` / `product` / `cart_add` 에 **`params.site: "naver"`** 만 넣으면 지금 배포본에서도 폰이 네이버로 분기 |
| 앱 UI | 상단에 `네이버 로그인` · `네이버 장바구니` · `네이버 상태` 버튼과 네이버 로그인/쿠키 상태 줄(`네이버: 로그인됨 · 쿠키 N개`) |
| 클라이언트 | `may-client/coupang_bridge.py` 에 `naver-search` · `naver-product` · `naver-cart-add` · `naver-cart` · `naver-status`, 전역 `--site naver` / `--naver-type` |

### 네이버 파싱은 내장 JSON 우선

네이버는 클래스명이 난독화되고 자주 바뀌므로, 화면 셀렉터보다 **페이지에 박혀 있는 JSON** 을 먼저 읽습니다.

| 화면 | 먼저 읽는 것 | 그다음 폴백 |
|---|---|---|
| 상품 상세 | `window.__PRELOADED_STATE__.simpleProductForDetailPage` (`dispName` · `dispDiscountedSalePrice` · `salePrice` · `benefitsView.discountedRatio` · `stockQuantity` · `representImage.url`) | JSON-LD(`schema.org Product`) → `meta`(`og:title`·`product:price:amount`·`product:availability`) → 화면 가격 요소/글자 |
| 검색 결과 | 결과 카드(상품 링크를 품은 `li`/상품 클래스 div) | 문서 전체 상품 링크(추천 위젯은 뒤로) → `script#__NEXT_DATA__`(`compositeList.list[].item`) |

- 상품으로 인식하는 주소: `smartstore.naver.com/{store}/products/{id}`, `brand.naver.com/{brand}/products/{id}`, `search.shopping.naver.com/catalog/{id}`
- 결과에 항상 `site: "naver"` 를 담아 메이가 쿠팡 결과와 구분합니다. 진단이 필요하면 `diag`(링크 수·결과 수·`next_data_used`), `price_source`, `cart_button_not_found` 의 `debug` 를 보세요.
- **장바구니 담기**: 구매 바의 `장바구니` 버튼만 누릅니다. `바로구매`·`N pay` 라벨은 후보에서 제외하고, 장바구니 "보기" 링크(`shopping.naver.com/cart`)도 누르지 않습니다.
  v2.6 부터는 담기 버튼이 보이지 않으면 **`구매하기` 로 옵션 바텀시트를 열어 그 안의 `장바구니` 를 찾습니다**(결제·바로구매는 누르지 않음).
  담김 판정은 ① 담기 API 응답(XHR/fetch 훅) ② 장바구니 배지 증가 ③ 클릭 전에는 없던 확인 문구 ④ 장바구니 페이지 이동 순서입니다.
  옵션 상품이면 `needs_option: true` 로 돌려주고, 폰 화면에서 옵션을 고르면 됩니다.
- 상세/담기는 `url`(전체 주소) 또는 `product_id` + `store`(스토어 슬러그) + `mall`(`brand`/`smartstore`) 이 필요합니다.
  네이버는 상품 번호만으로 주소를 만들 수 없습니다(스토어 슬러그가 주소에 들어갑니다). `catalog` 주소는 담기 대상이 아닙니다.

### 네이버 API 요약

| 동작 | 요청 | 결과(`result`) |
|---|---|---|
| 검색 | `{"type":"naver_search","params":{"query":"신라면","limit":10}}` 또는 `{"type":"search","params":{"query":"신라면","site":"naver"}}` | `site:"naver", query, items[{product_id,name,price,mall,store,url,image,shipping,shipping_fee,ad}], count, blocked` |
| 상세 | `{"type":"naver_product","params":{"url":"https://brand.naver.com/nongshim/products/9747895127"}}` | `name, price, list_price, discount_rate, sold_out, stock, seller, store_name, shipping, shipping_fee, options[], has_cart_button, price_source` |
| 담기 | `{"type":"naver_cart_add","params":{"url":"...","quantity":1}}` | `confirmed, added, needs_option, login_required, signals[], cart_count_before/after, message` |
| 로그인 상태 | `{"type":"naver_login_status","params":{}}` (또는 `health` 의 `naver` 필드) | `logged_in, cookie_count, found{host:[NID_AUT,NID_SES]}, message` |
| 화면 이동 | `{"type":"naver_open","params":{"url":"https://shopping.naver.com/..."}}` | 네이버 도메인만 허용 |

- 오류 단계(`stage`): `bad_request`(url/store 누락), `login_required`(네이버 로그인 필요), `not_product_page`, `network_error`, `unsupported_catalog`, `parse_failed`, `load_timeout`, `cart_button_not_found`
- `GET /health` 와 `health` 작업에 `naver: {logged_in, cookie_count, checked_at, login_url, cart_url}` 이 추가됩니다.

### 사용법 (네이버)

```bash
python3 may-client/coupang_bridge.py naver-status                       # 네이버 로그인/쿠키 상태
python3 may-client/coupang_bridge.py naver-search "신라면" --limit 5
python3 may-client/coupang_bridge.py naver-product "https://brand.naver.com/nongshim/products/9747895127"
python3 may-client/coupang_bridge.py naver-cart-add "https://brand.naver.com/kwangdong/products/5348388501"
python3 may-client/coupang_bridge.py naver-cart "삼다수 2L"              # 검색 → 1번 상품 담기
python3 may-client/coupang_bridge.py product 9747895127 --site naver --store nongshim --mall brand
```

- 네이버 로그인은 앱 화면의 **`네이버 로그인`** 버튼으로 **사용자가 한 번 직접** 합니다(원격 자동 로그인 없음).
- `naver-status` 는 재배포 전후 모두 동작하도록 `health` 작업의 `naver` 필드를 읽습니다.
- 쿠팡용 로컬 HTTP 서버(8765)와 N100 릴레이는 네이버를 지원하지 않습니다(FCM 경로만 사용).

### 검증

- 네이버 회귀 시험: `python3 android-app/js-tests/run_naver_tests.py` → **17개 시나리오 105검사 통과**(검색 카드·`__NEXT_DATA__` 폴백·상세 `__PRELOADED_STATE__`/JSON-LD/품절/성인확인/옵션·담기 버튼 선택·담기 판정 4신호·라우팅/소스 검사)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **342검사 통과**
- Apps Script: `python3 apps-script/tests/queue_test.py` → **29/29 통과**(naver type·site 정규화·요약 추가)
- 실기기 미확인: 네이버는 이 빌드 환경 IP에서 418/429 로 막혀 실제 페이지를 직접 열어보지 못했습니다. 첫 실사용 결과의 `diag`/`price_source`/`debug` 로 셀렉터를 조정할 수 있습니다.

---

## v2.6 — 네이버 SPA 대기·직전 DOM 잔존·모바일 셀렉터 수정 (2026-12-13)

2026-12-13 저녁, Z폴드8에 v2.5를 깔고 `네이버 로그인` 을 마친 뒤의 **실기기 테스트**에서 세 가지가 드러났습니다.

| 관찰 | 원인 |
|---|---|
| `product`(카라향)가 **92ms** 만에 직전 농심 신라면 페이지 내용을 반환 | `loadUrl()` 직후 새 페이지가 시작되기 전인데도 직전 DOM에서 준비 신호가 이미 참 → 그대로 파싱 |
| `product`(농심)가 454ms 에 `price: null`, `options: []`, `has_cart_button: false` | React SPA 가 본문을 그리기 전의 껍데기 HTML 만 읽음 |
| `cart_add`(농심)가 188ms 에 `no_add_button` (`debug` 에 상단 헤더 `span.blind` "장바구니"만 잡힘) | 모바일은 하단 구매 바가 늦게 그려지고, 담기 버튼이 `구매하기` 바텀시트 안에만 있는 경우가 있음 |

### 고친 것

1. **확실한 네비게이션 + SPA 렌더 대기** (`NaverWebEngine.loadAndWait`)
   - 요청마다 **`about:blank` 로 직전 화면을 먼저 비우고** 목표 URL 을 엽니다.
   - `location.href` 에 **목표 상품 번호**(`/products/{id}`·`/catalog/{id}`) 또는 **검색어**(`query`)** 가 반영되고 `document.readyState === 'complete'` 이며 준비 신호가 참일 때까지 기다립니다.
   - 상품 상세·담기는 준비 신호에 **SPA 조건**(본문 200자 이상 + 가격(`원`) 또는 구매/장바구니/품절/성인인증 문구)을 넣고, 신호가 **연속 2회** 참이어야 통과합니다(최대 10초).
   - 10초 안에 SPA 조건이 안 맞으면 **최소 조건(목표 URL + `complete`)** 만 확인하고 진행하되 `diag.spa_settled=false` 로 남깁니다. 직전 상품 페이지는 목표 번호가 달라 이 단계에서도 절대 통과하지 않습니다.
2. **모바일 가격·옵션 추출** (`NAVER_PRODUCT_JS`)
   - `__PRELOADED_STATE__` 의 `simpleProductForDetailPage`·`product`·`productDetail`·`page.product`·`channel.product` 등과 가격 키를 가진 하위 객체를 모아 점수를 매깁니다(상품 번호 일치 +60, `dispDiscountedSalePrice` +30). 추천 상품 객체는 번호가 달라 걸러집니다(`preloaded_path` 로 어느 경로를 썼는지 표시).
   - 그래도 가격이 없으면 화면 글자에서 찾습니다: `class*="price"`·`strong`/`em`/`b`/`span` 중 `원` 금액, **취소선·`del`·`origin` 은 할인 전 원가(`list_price`)로만**, **100g당 단가·배송비·적립·쿠폰 금액은 제외**, 판매가 클래스·강조 태그·문서 위쪽을 가점(`price_source: "dom_mobile"`, `price_dom` 에 상위 3후보).
   - 옵션은 `select option`·`[role=option]`·`[class*=option]` 목록까지 넓게 봅니다.
3. **장바구니 버튼 탐지 + 바텀시트** (`NAVER_ADD_BUTTON_JS`·`NAVER_BUY_SHEET_JS`)
   - 상단 헤더(`header`/`nav`/`role=navigation`/`gnb`/`top_bar` 계열)와 `span.blind`·`sr-only` 는 후보에서 제외하고, `aria-label*="장바구니"` 아이콘 버튼과 하단 고정 바를 우선합니다.
   - 담기 버튼이 없으면 **`구매하기`** 를 한 번 눌러 옵션/수량 바텀시트를 열고, 그 안의 `장바구니` 를 최대 3.5초 동안 다시 찾습니다. **`바로구매`·`N pay`·`결제` 는 누르지 않으며**, 클릭이 `pay.naver.com`/주문 화면으로 이어지면 `stage: payment_page_blocked` 로 즉시 중단합니다.
4. **실기기 진단 강화**
   - `product`·`cart_add` 응답의 `diag` 에 `final_url`, `ready_wait_ms`, `spa_settled`, `has_preloaded_state`, `preloaded_keys`, `body_text_len`, `visible_buttons`(화면에 보이는 버튼/링크 태그·글자·클래스·aria-label 상위 15개), `title` 을 담습니다.
   - `no_add_button` 응답에는 `buy_candidate`(구매하기 후보)와 `sheet`(시트 열기 결과)를 함께 남깁니다. 검색 응답에는 `nav_diag`·`ready_wait_ms` 를 추가했습니다(`diag` 는 기존 링크/결과 수 진단 유지).

### 검증 (v2.6)

- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **24개 시나리오 161검사 통과**
  (신규 [N17] 모바일 가격 DOM — 취소선 30,000원·100g당 1,038원·배송비 3,000원 제외, [N18] `__PRELOADED_STATE__.product` 경로·추천 상품 오인 방지,
  [N19] 다른 상품 번호/짧은 본문에서 준비 신호 0, [N20] 검색어 불일치에서 0, [N21] `구매하기`→바텀시트 `장바구니`,
  [N22] 헤더·`span.blind` 제외 + `aria-label` 아이콘 버튼, [N23] 진단 필드)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **342검사 통과** (`CoupangWebEngine.kt` 무변경)
- Apps Script: `python3 apps-script/tests/queue_test.py` → **29/29 통과**
- APK: `coupang-bridge-v2.6.apk` (2,244,971B, md5 `2008dd70354c514c5e15dd14845afd6c`), `apksigner verify` → `Verifies` (v2·v3 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` (v1.3~v2.5와 동일 키 — 덮어쓰기 설치 가능)

---

## v2.7 — 하단 구매바·옵션 필터 수정 (2026-12-13)

2026-12-13 밤, v2.6 을 Z폴드8에 올린 **실기기 재테스트**에서 상품 상세 2건은 통과했지만 담기와 옵션에 문제가 남았습니다.

| 관찰 | 원인 |
|---|---|
| `cart_add`(농심 `9747895127`)가 `ready_wait_ms: 1269`, `spa_settled: true`, `body_text_len: 6012` 인데도 `no_buy_button`/`no_add_button`. `debug.cart_text: 1` 은 상단 `SPAN.blind` "장바구니" 하나뿐, `diag.visible_buttons` 는 상단 메뉴~`쿠폰 받기` 까지만 | 본문이 그려진 뒤에도 **하단 고정 구매바가 늦게 마운트**되고, 버튼이 `button`/`a` 가 아닌 `div`/`span` 이거나 아이콘-only 인 경우가 있어 탐색 범위와 대기 시간이 모자랐음 |
| 카라향 상세의 `options` 에 `설정`·`글자 크기`·`배경색` 이 섞임 | `[class*=option]` 탐색이 스마트에디터/뷰어의 설정 버튼까지 잡음 |

### 고친 것

1. **하단 구매바 대기 강화** (`ensureCartBar`)
   - `cart_add` 는 SPA 준비(`ready`)가 끝난 뒤에도 구매/장바구니 버튼이 없으면 **`window.scrollBy(0, 240)`** 으로 지연 마운트를 유도하며 **최대 4초**(`BOTTOM_BAR_WAIT_MS`, 400ms 간격) 하단 구매바(`장바구니`/`구매하기`/`품절`) 출현을 더 폴링합니다. 바닥에 닿으면 위로 되돌려 다시 내려갑니다.
   - 이미 버튼이 있으면 즉시 통과하고, 품절·판매중지·없는 상품 문구는 "더 기다릴 것이 없음"으로 바로 넘어갑니다. 결제/주문 화면이 감지되면 즉시 멈춥니다.
2. **하단 고정 바·아이콘-only 장바구니 탐지** (`NAVER_ADD_BUTTON_JS`)
   - 상단 `header`/`nav`/`gnb`·`span.blind` 제외는 유지하면서, 화면 아래(**`rect.bottom >= innerHeight - 180`**) 또는 **`position: fixed`** 조상 안의 `button, a, [role=button], div, span` 을 스캔합니다.
   - `장바구니`/`장바구니 담기`/`aria-label*="장바구니"` 외에, 하단 바에서 **`구매하기`/`선물하기` 바로 옆에 붙은 정사각형 아이콘-only 버튼**(내부 `svg`/`img`, 텍스트 없음 또는 4자 이하, `찜`/`좋아요`/`공유`/`알림`/`구매` 제외)도 장바구니 후보로 인정합니다(`iconCartScore`, 클래스에 `cart` 가 있으면 가점).
   - `구매하기` 탐지도 `button/a/[role=button]` 뿐 아니라 하단 바의 `div`/`span` 중 정확히 `구매하기`/`옵션 선택` 인 요소까지 포함합니다(`바로구매`·`N pay` 제외, 같은 텍스트를 품은 바깥 컨테이너는 건너뛰고 가장 안쪽을 누름).
   - 아이콘 버튼 클릭이 `pay.naver.com`/주문 화면으로 이어지면 `stage: payment_page_blocked` 로 즉시 중단합니다(결제는 하지 않음).
3. **`options` 뷰어 UI 필터링** (`NAVER_PRODUCT_JS`)
   - `.se-viewer`·`[class*=viewer]`·`[class*=editor]`(스마트에디터) 내부 요소와 `설정`·`글자 크기`·`배경색`·`글꼴`·`나눔고딕` 같은 뷰어 제어 텍스트를 옵션에서 제외합니다(`options_viewer_skipped` 로 건수 기록).
4. **하단 중심 진단** (`NAVER_DIAG_JS`)
   - `diag.bottom_bar_buttons` — 화면 하단 220px 또는 `position: fixed` 영역의 버튼/클릭 요소 **최대 15개**(태그·텍스트·`aria-label`·클래스·좌표 `y`/`h`·아이콘 유무). 상단 15개 제한에 잘리던 하단 구매바를 바로 볼 수 있습니다.
   - `diag.bottom_bar_scrolls`·`bottom_bar_wait_ms` 로 구매바를 찾기까지 스크롤한 횟수·대기 시간도 남깁니다.

### 검증 (v2.7)

- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과**
  (신규 [N24] 뷰어 옵션 제외(설정·글자 크기·배경색·나눔고딕), [N25] 하단 바 `div`/`span` 장바구니·구매하기 + div 구매하기로 시트 열기,
  [N26] 클래스 힌트 없이 하단 좌표만으로 판정, [N27] 아이콘-only 장바구니(찜·공유 제외),
  [N28] `bottom_bar_buttons` 진단, [N29] 스크롤 → 지연 마운트 신호 0→1, 품절 문구 즉시 1)
- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → 58개 시나리오 **342검사 통과** (`CoupangWebEngine.kt` 무변경, 버전 검사만 2.7/16 갱신)
- Apps Script: `python3 apps-script/tests/queue_test.py` → **29/29 통과**(서버 변경 없음 — 재배포 불필요)
- APK: `coupang-bridge-v2.7.apk` (2,249,067B, md5 `95ec3acd95e8515cefe9f79e541c11fc`), `apksigner verify` → `Verifies` (v2·v3 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` (v1.3~v2.6과 동일 키 — 덮어쓰기 설치 가능)

---

## v2.16 — 대한항공 예매 검색 폼 버튼·달력 모달 셀렉터 튜닝 (2026-12-24)

실측 스냅샷(2026-12-24, 로그인 상태 `/booking/search?bookingType=A`)에서 출발지·도착지·출발일·좌석등급이
일반 `<input>`이 아니라 버튼·모달 및 `ui-datepicker__td` 달력 구조임이 확인돼 단계별 조작으로 바꿨습니다.

- 편도/왕복: 실측 라디오 id `rdo-bookingType-ow/rt/mt` 클릭
- 출발지/도착지: 버튼 → 검색 모달에 공항 코드 입력 → 목록에서 코드·도시명 항목 클릭(도시명 재검색 포함)
- 가는 날/오는 날: 버튼 → 달력 모달에서 목표 월까지 이동(최대 14회) 후 `-available` 날짜 셀 클릭, 확인 버튼 처리
- 좌석 등급: 버튼 → 모달에서 등급 선택 후 확인. 조회 버튼 패턴에 `항공편 조회`·`조회` 추가
- `kal-status`: 헤더/GNB 로그인 버튼과 세션 만료 문구를 본문 로그아웃 글자보다 우선해 로그인 풀림 감지 보강
- 단계별 결과는 `fill.modal_steps`에 남겨 실패 시 진단 가능

## v2.15 — 대한항공 about:blank·403 차단 가드 (2026-12-24)

실측(2026-12-24)에서 `kal_dom_snapshot` 이 `url=about:blank, body_text_len=0` 을 `ok=true` 로 돌려주고,
`kal_search` 가 `/booking/search` 딥링크 403(Akamai) 뒤 `search_form_not_filled` 로 실패하던 문제를 고쳤습니다.

- **게이트 정정**: `KAL_NAV_GATE_JS` 의 `any` 게이트가 about:blank/타 사이트를 준비 완료로 통과시키던 것을
  대한항공 도메인일 때만 통과하도록 바꿨습니다. 차단 화면은 착지로 판정해 호출 쪽이 즉시 보고합니다.
- **KAL 페이지 보장 가드**(`ensureKalPage`): `kal_status`·`kal_dom_snapshot`(url 없음)은 빈 화면이면 홈을
  먼저 열어 착지를 확인하고, 그래도 안 되면 `page_not_loaded`/`empty_page` 오류로 정직하게 실패합니다.
- **검색 홈 경유**: `kal_search` 는 빈 화면/차단 상태면 홈을 먼저 경유한 뒤 예약 검색으로 이동하고,
  403 이면 딥링크를 반복 호출하지 않고 `access_denied_403` 으로 보고합니다(`diag.blocked` 포함).
- **navigate 착지 검증**: 고정 900ms 대기 후 무조건 ok 였던 `kal_navigate` 가 실제 착지 URL 을 확인해
  `current_url`·`navigation_failed`·`access_denied_403` 을 구분해 돌려줍니다.
- **예약/회원 파싱 정비**: 예약 없음(`no_reservations`)과 파싱 실패(`reservations_not_parsed`)를 구분하고,
  로그인 상태인데 회원명/스카이패스/등급이 비면 `parse_warning=member_not_parsed` 를 남깁니다.
  등급 표기(`회원 등급: Morning Calm`)와 회원명 후보 필터도 보강했습니다.

### 검증 (v2.15)

- 대한항공 회귀: 220검사 통과 / 실패 0 (v2.15 blank·403·빈 예약·회원 파싱 검사 21개 추가)
- 쿠팡 회귀: 555검사 통과 / 실패 0 · 네이버 회귀: 206검사 통과 / 실패 0
- 빌드: `assembleDebug` BUILD SUCCESSFUL, `versionCode='24' versionName='2.15'`
  (로컬 검증용 더미 `google-services.json` 사용 후 제거, 릴리즈 서명·배포는 별도)

---

## v2.14 — 슬림 상단 바·설정/로그 접기·스크롤 (2026-12-23)

설정 패널과 하단 로그창이 WebView 공간을 너무 많이 차지하던 문제를 고쳤습니다.

- **슬림 상단 바(항상 표시, 1줄)**: 왼쪽에 `v2.14 · FCM 대기 · 대한항공 확인 전` 같은 상태 요약(`tvHeaderSummary`), 오른쪽에 **`설정 ▾` / `접기 ▴`** 토글 버튼(`btnToggleSettings`, 브랜드 색 강조).
- **한 줄 빠른 조작 바**: `쿠팡` · `네이버` · `대한항공` · `←` · `↻` 만 작게 배치.
- **설정 패널 접기/펼치기 + 스크롤**: 기존 설정·버튼 전체를 `MaxHeightScrollView`(`settingsScroll`)로 감싸 화면 높이의 **50%** 안에서 스크롤됩니다. 기본은 접힘이고 `SharedPreferences` `settings_collapsed` 로 저장되어 재실행해도 유지됩니다. `쿠팡`·`네이버 로그인`·`대한항공 로그인` 등 페이지를 여는 버튼을 누르면 **자동으로 접힙니다**.
- **하단 로그창 접기/펼치기**: `요청 로그` 바의 **`로그 ▾` / `로그 숨김`** 버튼(`btnToggleLog`)으로 `tvLog` 를 접고 펼칩니다(기본 접힘, `log_collapsed` 저장). `로그 지우기` 는 그대로 동작합니다.
- 접었을 때 상단 바·빠른 조작 바·하단 로그 바(약 90dp)만 남아 WebView 가 화면의 85~90% 이상을 차지합니다.
- 기존 버튼 ID·동작·`SharedPreferences` 키·엔진·`JobRunner`·FCM·인앱 업데이트는 그대로이며, 새 키는 `settings_collapsed`·`log_collapsed` 뿐입니다.

### 검증 (v2.14)

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → 83개 시나리오 **555검사 통과 / 실패 0** (v2.14 UI 소스 검사 20개 추가)
- 네이버 회귀: 206검사 통과 / 실패 0 · 대한항공 회귀: 199검사 통과 / 실패 0 · Apps Script 큐: 39/39
- APK: `coupang-bridge-v2.14.apk` (2,343,331B, md5 `049c2ffb3d33fa884ca8313413b719a1`, sha256 `87cece60e7994c9d8b38a8f2ad96ebe8ad6d7e3bb8665502c26da1dd1346dbab`), `versionCode='23' versionName='2.14'`, `apksigner verify` → `Verifies` (v2·v3), 인증서 SHA-256 `2d325673…3fa2`(v1.3~와 동일 키 — 덮어쓰기 설치 가능), 공개본에 Apps Script URL·토큰 0건.

---

## v2.13 — 대한항공 브리지 추가: 예약·발권 (2026-12-23)

같은 앱·같은 큐에 **대한항공(www.koreanair.com) 예약·발권** 엔진을 추가했습니다. 앱 화면에는 `대한항공 로그인`·`대한항공`·`대한항공 상태` 버튼과 상태줄을 넣었고, 같은 WebView·쿠키를 그대로 씁니다.

### 지원 작업 (`kal_*`)

| type | 하는 일 |
|---|---|
| `kal_status` | 로그인 여부, 회원명·스카이패스 번호(마스킹), 등급, 현재 URL |
| `kal_search` | 편도/왕복 항공편 검색(일반 유상 / `mode: "award"`·`award: true` 보너스 마일리지) → 편명·출도착시각·공항·운임/마일리지·잔여석·매진 |
| `kal_mileage` | 보유/사용 가능 마일리지, 회원 등급, 소멸 예정 마일리지 |
| `kal_reservations` | 내 예약 목록(PNR·전자항공권 번호·구간·일시·상태·발권 여부). `pnr`+`depart_date`+`passenger_name` 을 주면 비회원 조회 |
| `kal_book_prepare` | 항공편·운임 선택 → 탑승객(이름/생년월일/성별/연락처) 입력 → 좌석/부가서비스 → **결제 직전 스냅샷**(최종 금액·운임/유류할증료/세금·마일리지 사용·환불/변경 규정·여정) |
| `kal_issue` | 예약·발권. `confirm: true` 가 없으면 결제 버튼을 누르지 않고 `status: "needs_confirm"` + 금액/구간 요약. 사용자 직접 인증(카드 입력·3DS·간편인증·보안키패드) 화면이면 `status: "awaiting_user_auth"` 로 **앱 전면 + 알림 핸드오프**. 발권 완료 화면이면 `status: "ticketed"` + PNR·e-티켓(180-…)·구간 |
| `kal_navigate` | 대한항공 도메인 화면 이동(`action: back/reload/home/login/mileage/reservations/booking`) |
| `kal_dom_snapshot` | 실기기 DOM 튜닝용 안전 스냅샷(입력칸 value 는 민감 필드 전부 `***`) |

### 안전 게이트

- **민감값 거부**: 카드번호·CVC·비밀번호·PIN 같은 키가 파라미터 어디든 있으면 앱과 `koreanair_bridge.py` 둘 다 `sensitive_input_rejected` 로 거부합니다. 로그·큐·응답에 값이 남지 않습니다.
- **confirm 게이트**: `kal_issue` 는 `confirm: true` 전에는 `KAL_PAY_LABELS` 버튼을 절대 누르지 않습니다(`needs_confirm`, `clicked_pay: false`).
- **사용자 인증 핸드오프**: `confirm: true` 여도 카드 입력칸·비밀번호칸·보안키패드·3DS iframe·간편인증 문구가 감지되면 결제를 누르지 않고 `awaiting_user_auth` 를 돌려주며, `KalAuthHandoff` 가 **알림(채널 `kal_auth`) + 앱 전면 이동**(`MainActivity.onNewIntent` → `loadHandoff(url)`)을 실행합니다. 사용자가 폰에서 인증을 마친 뒤 같은 `kal_issue` 를 다시 보내면 이미 발권됐는지 먼저 확인해 결과를 돌려주고, 다시 결제를 누르지 않습니다.
- **정직한 보고**: 검색 폼·항공편 카드·탑승객 입력칸을 찾지 못하거나 결제 화면에 도달하지 못하면 `search_form_not_filled`·`flight_not_selected`·`passenger_form_incomplete`·`payment_not_reached` 와 `diag`(버튼·입력칸·iframe 목록, 값 없음)를 돌려줍니다. 결제 버튼을 누른 뒤 결과를 확인하지 못하면 `ticketing_unconfirmed` + `payment_clicked: true` 로 남기고 자동으로 다시 누르지 않습니다.

### 클라이언트 · Apps Script

- `may-client/koreanair_bridge.py` 신규: `kal-status`·`kal-search`·`kal-mileage`·`kal-reservations`·`kal-book-prepare`·`kal-issue`(`--confirm` 없으면 confirm=false)·`kal-navigate`·`kal-dom-snapshot`.
- `apps-script/Code.gs` ALLOWED_TYPES 에 `kal_*` 추가, `KAL_TYPES`·`normalizeSite_`(`site=koreanair`)·`summarize_`·health `sites.koreanair`. **이 부분은 Apps Script 웹앱 재배포가 필요합니다.** 재배포 전에는 `kal-status --legacy`(health), `kal-search --legacy`(search+site), `kal-navigate --legacy`(open+site) 만 동작합니다.
- ⚠ **실기기 튜닝 전제**: 대한항공 실제 DOM 셀렉터(입력칸 name/id, 버튼 문구, 항공편 카드 구조)는 아직 실기기에서 실측하지 않았습니다. 첫 사용 때 `kal-dom-snapshot` 으로 화면 구조를 읽어 맞추는 것을 전제로 합니다.

### 검증 (v2.13)

- 대한항공 회귀: `python3 android-app/js-tests/run_koreanair_tests.py` → **199검사 통과 / 실패 0**
- 쿠팡 회귀: 535검사 통과 / 실패 0 (버전 검사만 2.13/22 갱신)
- 네이버 회귀: 30개 시나리오 206검사 통과 / 실패 0
- Apps Script 큐: **39/39** (대한항공 10검사 추가)
- APK: `coupang-bridge-v2.13.apk` (2,331,043B, md5 `8e91305b279136a60e5313fa0e890142`, sha256 `fcd6a86353ba2c62d2be517b82562e5d272679fb4ebafd0d99d7672bc315a270`), `versionCode='22' versionName='2.13'`, `apksigner verify` → `Verifies` (v2·v3), 인증서 SHA-256 `2d325673…3fa2`(v1.3~와 동일 키 — 덮어쓰기 설치 가능), 공개본에 Apps Script URL·토큰 0건.

---

## v2.12 — 구매 바 대기·판매자 진입 탐색 보강 (2026-12-15)

v2.11 실기기 테스트(`job_20261215_064256_0160`)가 **1.79초** 만에 `no_add_button`(`debug.total: 0`,
`entry_candidates: []`)으로 끝났습니다. 원인은 두 가지였습니다.

1. `CART_READY_JS` 가 상품 제목(`.prod-buy-header__title`)만 보고 `ready=1` 로 통과 → 하단 구매 바가 그려지기 전에
   담기 탐색이 돌았습니다.
2. 실패 결과의 `final_url` 이 `?vendorItemId=91961118273&sourceType=HOME_PERSONALIZED_ADS&searchId=feed-…&clickEventId=…`
   였습니다. 이 파라미터는 **홈 개인화 피드 카드를 눌렀을 때만** 붙습니다 — `navigateToProduct` 2단계(화면 내 카드 클릭)가
   홈 피드 카드를 눌러 요청한 `--vendor-item-id 23864855409` 를 `91961118273` 으로 덮어썼습니다.

### 수정

| 지점 | 변경 |
|---|---|
| `CART_READY_JS` | 담기·구매하기·판매자 보기·판매처 보기·보기(77)·품절·재고 없음·알림 신청 같은 **실제 구매 바 액션**이 DOM 에 나타날 때까지 대기. 구매 바 컨테이너(하단·고정)·하단 고정 영역의 짧은 버튼도 신호로 인정하고, 상단 장바구니 링크는 신호로 보지 않습니다. 6초가 지나도 없으면 제목만으로 통과(마감까지 붙잡지 않음) |
| `clickAddButton()` (신규) | 담기 후보가 0개면 최대 8초(`BUY_BAR_WAIT_MS`) 안에서 최대 4회(`ADD_RETRY_TRIES`) 재탐색. 구매 바가 그려진 뒤에도 한 번 더(SPA 재렌더 대응). '담기' 글자가 있는데 못 누른 경우는 즉시 중단 |
| `SELLER_ENTRY_JS` | 구매 바 안의 `보기(77)`·`보기`(‘판매자’ 없이 숫자만), `판매처 보기/변경`, `다른 판매자`, `77명 보기`, `판매자 보기 77` 인정. **구매 바 밖의 '보기' 링크는 무시**. 글자로 못 찾으면 `vendor/seller/offer` 클래스·`offerList` 링크를 마지막 후보로. 실패해도 `bar_ready`·`bar_text`·`entry_candidates`(최대 15개) 반환 |
| `ADD_BUTTON_JS.diag` | `bar_ready`·`bar_text`·`buttons`(구매 바·화면 아래쪽 버튼 글자 최대 15개, tag/label/cls/href/in_buy_bar/bottom) 추가 — 실패해도 화면 글자로 진단 가능 |
| `PRODUCT_LINK_JS` · `navigateToProduct` | 옵션 번호를 지정받으면 **카드 클릭을 생략**하고 그 옵션이 붙은 URL 로 직접 이동. 카드 클릭 시에도 다른 옵션 번호 카드는 누르지 않음(`item_key_mismatch`). 결과에 `item_id_requested`·`item_id_landed`·`item_id_mismatch`, `attempts[]` 마다 `item_ids` 기록 |
| `PRODUCT_JS` | `seller` 가 판매자 영역 버튼 글자(`보기(77)`)를 판매자명으로 집어 오던 표시 오류 수정 |

### 검증 (v2.12)

- 쿠팡 회귀: **82개 시나리오 534검사 통과 / 실패 0** (신규 [77]~[82])
- 네이버 회귀: 30개 시나리오 **206검사 통과 / 실패 0**, Apps Script 큐 29/29
- APK: `coupang-bridge-v2.12.apk` (2,277,795B, md5 `217bdbead4016a422d6d29f1c422f037`, sha256 `caece2f9677d5b8f35dbba8ddc811ee26bd32729fa0b8550b1bd169b4f6ec295`),
  `apksigner verify` → `Verifies`(v2·v3), 인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~와 동일 → 덮어쓰기 설치 가능),
  `aapt dump badging` → `versionCode='21' versionName='2.12'`, dex 에 `item_id_mismatch`·`item_id_landed`·`entry_candidates`·`bar_ready`·`BUY_BAR_WAIT_MS`·`clickAddButton` 포함,
  `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**(토큰 없는 공개 배포본)

> 남은 것: 폰에 v2.12를 덮어 설치한 뒤 `업데이트 확인` 이 `최신 버전입니다 (v2.12)` 를 보여 주는지,
> `cart-add 8278400024 --item-id 23864855409` 가 `seller_flow: true` + `confirmed: true` 로 담기는지 확인이 필요합니다.

### 실기기 검증 (2026-12-15 20:07~20:17, Z폴드8 v2.12)

원본 응답과 표는 `tests/2026-12-15-v212/SUMMARY.md`.

- **통과**: 쿠팡 검색 2/2, 상세 착지 3/3(직접 URL), 장바구니 담기 3/3 `confirmed: true`(`cart_api_ok`+`confirm_text`). 실제로 담긴 것 — 몬스터에너지 제로 슈거 355ml×24(`8278400024`/`23864855409`), 하이트제로 0.00 500ml×24(`6375335592`/`19355787097`).
- **인앱 업데이트 조건 충족**: `health`·FCM `app_version` 2.12, GitHub `releases/latest` `v2.12`(APK 2,277,795B). 버튼 직접 누름은 미확인.
- **콜드 진입 1회차 홈 튕김 → 2회차 성공**(울트라 상세·몬스터 담기 2건). 튕긴 뒤 대체 경로인 `상품번호로 검색` 은 상품 카드를 찾지 못해 무효(같은 실패 1건 더).
- **남은 결함(→ v2.13)**: `product` 가격이 `top_text` 후보의 최저값으로 떨어져 237원·320원·1,001원(실제 23,700·32,000·31,100원), `seller` 가 `특가`·법령 안내 문구, `--option "500ml, 24개"` 가 `option_not_found`(item_id 착지는 정상).
- **다중 판매자('판매자 보기') 플로우**: 이번 착지 3종 모두 구매 바에 `장바구니 담기` 가 있어 `seller_flow` 가 실행되지 않음(미검증).
- **네이버**: 로그인 쿠키(NID_AUT·NID_SES, 43개)는 정상이나 `search.shopping.naver.com` 이 "쇼핑 서비스 접속이 일시적으로…" → **NAVER 보안 확인(캡차)** 화면, 상세는 `about:blank` 45초 타임아웃(2회). 사람이 앱 WebView에서 보안 확인을 풀기 전까지 검색·상세 불가.

## v2.11 — 다중 판매자 상품('판매자 보기') 장바구니 담기 (2026-12-15)

2026-12-15 06:18 실기기(v2.10)에서 `몬스터에너지 드링크 제로 슈거, 355ml, 24개`
(`8278400024`)를 담으려다 `no_add_button` 으로 실패했습니다(`job_20261215_061803_0153`).
`exact_text: 0` — 상품 페이지 어디에도 글자 그대로의 "장바구니 담기" 가 없었고, 같은 상품의
`product` 응답은 `seller: 보기(77)`, `cart_button_text: 장바구니 담기` 처럼 **페이지 상태에 따라
구매 바가 바뀌는**(다중 판매자 = '판매자 보기(77)') 상품이었습니다. 울트라 355ml 24개도 `판매자 보기(171)`.

판매자 보기 상품은 **담기 버튼이 상품 페이지가 아니라 '판매자 보기'를 눌러 열리는 판매자 목록 안**에 있습니다.

### 수정

| 지점 | 변경 |
|---|---|
| `SELLER_ENTRY_JS` (신규) | 담기 버튼을 못 찾았을 때 `판매자 보기(77)`·`다른/전체 판매자 보기`·`판매자 선택/목록`·`판매자 77` 진입 버튼을 찾습니다. 괄호·`명` 안의 숫자는 걷어내고 비교하고, `판매자 다른 상품`·`판매자 특가`·`판매자 정보/문의/평점` 은 제외합니다. 구매 바 안·`vendor/seller/offer` 클래스·`offerList` 링크에 가점, 고른 요소를 `data-cb-seller="1"` 로 표시 |
| `SELLER_ENTRY_CLICK_JS` (신규) | 표시해 둔 진입 버튼을 `pointerdown/mousedown/pointerup/mouseup`+`click` 으로 눌러 판매자 목록(바텀시트·레이어·페이지)을 엽니다 |
| `SELLER_LIST_JS` (신규) | 열린 목록을 찾고(금액·`판매자`·`담기` 글자로 점수화, 같은 점수면 넓은 영역 = 목록), **담기 버튼이 있는 행**을 먼저 봅니다. 없으면 금액이 있는 판매자 링크/행(`vendorItemId`·`offerList`)을 행으로 봅니다. 품절·판매불가 행을 빼고 **화면 맨 위 첫 행**(쿠팡 기본 정렬)의 담기를 누르고, 담기 버튼이 없는 목록이면 그 행을 눌러 판매자 상품 화면으로 넘어갑니다 |
| `cartAdd` (`CART_CLICK_JS` 실패 시) | ① 목록의 담기를 직접 눌렀으면(`cart_clicked`) 그 클릭을 담기 클릭으로 보고 `pollCartVerdict` 로 검증, ② 판매자 행을 눌렀으면(`row_clicked`) `CART_READY_JS` 로 화면 전환을 기다리고 (옵션이 요청됐다면 다시 맞춘 뒤) 담기 버튼을 다시 찾아 클릭. 목록 대기 4초(`SELLER_LIST_BUDGET_MS`)·판매자 상품 대기 8초(`SELLER_ROW_READY_MS`) |
| 결과·진단 | 성공·실패 모두 `seller_flow`·`seller_entry`·`seller_rows`·`seller_mode`·`seller_pick`(선택된 판매자 행 글자)·`seller_price`·`seller_rocket` 을 남깁니다. 실패 시 `no_add_button` 아래에 `seller_flow` 진단(진입 후보·목록 열림·행 수·클릭 여부)이 붙습니다 |
| 중복 담기 방지 | 목록의 담기를 눌러 담은 경우에는 시트 `담기` 2차 클릭 단계를 생략하고(`sellerCartClicked`), 이미 누른 행의 버튼에는 `data-cb-seller-pick="1"` 을 붙여 `CART_CONFIRM_CLICK_JS` 가 다시 누르지 않습니다(수량 2개가 되는 것을 막음) |

### 검증 (v2.11)

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **76개 시나리오 489검사 통과 / 실패 0**
  (신규 [72] `판매자 보기(77)` 만 있는 페이지 → 목록 열어 첫 행 담기, [73] 담기 버튼 없는 행 목록 →첫 행 링크 클릭,
   [74] 품절·판매불가 행 건너뛰기, [75] `판매자 다른 상품/특가/정보` 오인 방지, [76] cart_add 연결·결과 표시·재클릭 방지 소스 검사)
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과 / 실패 0**
- Apps Script: `python3 apps-script/tests/queue_test.py` → 29/29 (재배포 불필요)
- APK: `coupang-bridge-v2.11.apk` (2,273,699B, md5 `e446938209f4e006762b0e447cac6e11`),
  `apksigner verify` → `Verifies`(v2·v3), 인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~와 동일 → 덮어쓰기 설치 가능)
- `aapt dump badging` → `versionCode='20' versionName='2.11'`, dex 에 `seller_flow`·`sellerCartFlow`·`data-cb-seller`·`판매자 보기` 포함,
  `script.google.com`·`coupang_8`·`AKfycb`·`BRIDGE_TOKEN` **0건**(토큰 없는 공개 배포본)

> 남은 것: 폰에 v2.11을 덮어 설치한 뒤 `업데이트 확인` 이 `최신 버전입니다 (v2.11)` 을 보여 주는지,
> `cart-add 8278400024 --item-id 23864855409` 가 `seller_flow: true` 와 함께 `confirmed: true` 로 담기는지 확인이 필요합니다.

## v2.10 — 옵션 오선택·단가 오파싱 수정 + GitHub Releases 인앱 업데이트 (2026-12-13)

v2.9 를 폰에 덮어 설치하고 `하이트제로 500ml 24캔` 을 다시 시험한 결과(`tests/2026-12-13-v29/`)에서
두 가지가 남았습니다.

| 관찰 | 실제 결과 |
|---|---|
| `product --option "500ml, 24개"` | `option_selected: true` 인데 **나랑드사이다** 상세로 이탈(하단 추천 카드 클릭) |
| `product --option "500ml, 24캔"` | 1,049ms 만에 같은 오선택 |
| `product --item-id` 만(옵션 없음) | 500ml 24개 페이지에 정확히 착지, 그러나 `price: 237`(100ml당 단가) |
| `cart-add --item-id`(옵션 없음) | 담기 성공(`cart_api_ok`+`confirm_text`, cart_count 70) |

원인은 `OPTION_SELECT_JS` 의 후보가 **문서 전체**였던 것입니다. `matchesText` 는 90자 이하 글자에
토큰이 다 들어가면 통과하므로, 하단 추천 카드(`나랑드사이다 제로, 500ml, 24개 16,200원 …`)가 그대로 걸렸고
`a` 링크의 상품번호를 보지 않아 다른 상품으로 이동했습니다. 토큰도 `tokensOf` 가 `개|캔` 을 떼어
`"500ml, 24"` 로 약해져 있었습니다.

### 수정

| 지점 | 변경 |
|---|---|
| `OPTION_SELECT_JS` — 상품번호 가드 | `__PRODUCT_ID__` 를 함께 넘겨, 후보를 감싼 링크(`closest('a')`)나 그 안쪽 링크의 상품번호가 요청 상품과 다르면 **무조건 제외**(`foreign`). `offerList`·`review`·`qna`·`vendor` 링크, 다른 옵션번호(`vendorItemId`)도 제외합니다 |
| `OPTION_SELECT_JS` — 영역 분리 | 추천·연관·캐러셀·비슷한 상품·`role=complementary` 하위 제외(`inRecZone`), 옵션 영역(`[class*=option]`·`[class*=prod-buy]`·`[role=listbox]`·바텀시트 등) 후보 우선(`inOptionZone`, 점수 0 vs 10) |
| `OPTION_SELECT_JS` — 열기 순서 | **옵션 영역 목록 클릭 → "옵션 선택" 드롭다운 열기 → (마지막 수단) 전역 목록 클릭** 순으로 바꿨습니다. `aria-expanded=false` 인 콤보박스도 열기 후보로 봅니다 |
| `OPTION_SELECT_JS` — 토큰 | 수량은 단위까지 한 토큰으로 유지(`24개`·`24캔`). 매칭은 `24\s*(개|캔|입|매|팩|병|봉|박스|세트)` 로 단위 표기 차이만 허용하고 **숫자만으로는 맞추지 않습니다**. 응답에 `product_id` 를 남깁니다 |
| `PRODUCT_JS` — 단위가격 | 금액 **뒤에** 오는 단위가격(`237원 (100ml당)`, `1,200원 (10g당)`, `990원 (1개당)`)을 판매가 후보에서 제외합니다. `23,700원 (100ml당 237원)` 처럼 괄호 안에 금액이 더 있으면 판매가로 인정합니다 |
| `AppUpdater.kt` (신규) | GitHub Releases `releases/latest` 의 `tag_name` 과 `BuildConfig.VERSION_NAME` 을 숫자로 비교(2.10 > 2.9) → 새 버전이면 `*.apk` 에셋을 `cacheDir/updates/` 로 내려받아(크기·`PK` 시그니처 확인) `FileProvider` URI 로 설치 화면을 엽니다. 출처 불명 앱 설치가 꺼져 있으면 설정 화면을 열고 안내합니다 |
| `AndroidManifest.xml`·`res/xml/file_paths.xml` | `REQUEST_INSTALL_PACKAGES` 권한, `FileProvider`(`${applicationId}.fileprovider`, `cache-path updates/`) 등록 |
| `MainActivity.kt`·`activity_main.xml`·`strings.xml` | **`업데이트 확인`** 버튼 + 상태 줄(`tvUpdate`). 누르면 백그라운드 스레드에서 확인·다운로드하고 결과를 토스트·상태 줄·로그에 남깁니다(최신이면 "최신 버전입니다 (v2.10)") |
| `AppsScriptQueueClient.kt`·`app/build.gradle.kts` | **공개 저장소에 배포 URL·스크립트 토큰을 두지 않습니다.** `android-app/local-script.properties`(git 제외)에서 `BuildConfig.SCRIPT_URL`/`SCRIPT_TOKEN` 으로 주입하고, 파일이 없으면 빈 문자열입니다(앱 화면 `스크립트` 설정으로 입력) |

### 검증 (v2.10)

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **71개 시나리오 455검사 통과 / 실패 0**
  (신규 [66] 추천 카드 대신 옵션 영역의 500ml 클릭, [67] 추천 영역만 일치하면 클릭 0회, [68] `24캔` 요청이 `24개` 옵션과 매칭·`12개` 제외,
   [69] 같은 상품번호·다른 옵션번호 링크 제외, [70] `237원 (100ml당)` 제외 → `price 23,700`, [71] 매니페스트·FileProvider·AppUpdater·버튼 연결)
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과 / 실패 0**
- Apps Script: `python3 apps-script/tests/queue_test.py` → 29/29
- APK: `coupang-bridge-v2.10.apk` (2,269,603B, md5 `18d4920bc6eebfe335e9ba12d1c62c1a`),
  `apksigner verify` → `Verifies`(v2·v3), 인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~v2.9와 동일 → 덮어쓰기 설치 가능)
- `aapt dump badging` → `versionCode='19' versionName='2.10'`, 패키징된 매니페스트에 `FileProvider`(`com.hoeunworks.coupangbridge.fileprovider`)·`REQUEST_INSTALL_PACKAGES` 확인

> 남은 것: 실제 폰에 v2.10을 덮어 설치한 뒤 ① `업데이트 확인` 버튼이 `최신 버전입니다 (v2.10)` 을 보여 주는지,
> ② `product 6375335592 --option "500ml, 24개"` 가 `option_via: click` 으로 500ml 를 고르는지 확인이 필요합니다.

## v2.9 — 옵션(itemId) 보존·선택: 같은 상품번호의 다른 옵션을 구분 (2026-12-13)

2026-12-13 밤, 메이가 `하이트제로 500ml` 최저가를 담으려다 막혔습니다.
검색 카드는 `6375335592` 를 **"500ml, 24개 23,700원"** 으로 보여 주는데, 상세를 열면
**"350ml, 24개 17,900원"**(기본 옵션)이 뜨고 옵션을 고를 방법이 없었습니다.

원인은 검색 파서가 카드 링크의 옵션 주소를 버린 것이었습니다. 쿠팡은 같은 상품번호라도
옵션마다 `?itemId=…`(vendorItemId)를 달아 주는데, `itemFrom()` 이 `…/vp/products/{id}` 로
정규화하면서 쿼리를 지웠습니다. 그래서 앱이 열 수 있는 것은 언제나 기본 옵션 페이지였습니다.

### 수정

| 지점 | 변경 |
|---|---|
| `SEARCH_JS` | `itemIdOf()` 추가 — 카드 `href` 의 `?itemId=`/`?vendorItemId=` 와 `data-item-id`/`data-vendor-item-id` 에서 옵션 번호를 읽고, 결과에 **`item_id`·`vendor_item_id`** 를 넣고 `url` 에도 `?itemId=…&vendorItemId=…` 를 붙입니다. 같은 상품번호 카드가 여러 장이면 옵션 주소가 있는 쪽을 남깁니다 |
| `resolveProductUrl()` | `item_id`/`vendor_item_id` 를 받아 `?itemId=`·`?vendorItemId=` 를 붙입니다(이미 붙어 있으면 그대로) |
| `OPTION_SELECT_JS` (신규) | 옵션 이름("500ml, 24개")으로 ① 상품명·선택된 옵션 줄이 이미 그 옵션이면 그대로 성공 ② `<select>` 면 값 변경+`change`/`input` ③ 목록(`li`/`button`/`a`/`[role=option]`)이면 이름 토큰이 모두 든 **가장 작은 요소**만 클릭 ④ 닫혀 있으면 "옵션 선택"을 한 번 열어 재시도. 옵션 줄의 금액을 `option_price` 로 함께 읽습니다 |
| `applyOption()`·`attachOption()` (신규) | 위 JS를 최대 5회·12초 안에서 돌리고, 결과에 `selected_option`·`option_selected`·`option_via`·`option_price`·`option_reason` 을 남깁니다 |
| `product()`·`cartAdd()` | `item_id`·`vendor_item_id`·`option` 인자 추가. **`option` 을 받았는데 고르지 못하면 담기를 중단**합니다(기본 옵션을 잘못 담는 사고 방지, `needs_option:true` + `option_reason`) |
| `PRODUCT_JS` | ① `window.__cbOption`(선택한 옵션)을 결과에 반영 ② `100ml당 179원`·`(100ml당) 179원` 같은 **단위가격을 판매가로 집던 문제** 수정(앞 12글자에 `당`이 있으면 제외) |
| `may-client/coupang_bridge.py` | `product`·`cart-add`·`cart` 에 `--item-id`·`--vendor-item-id`·`--option` 추가. `cart` 는 검색 카드의 `item_id` 를 그대로 넘깁니다 |
| `JobRunner.kt`·`BridgeForegroundService.kt` | 새 인자를 엔진으로 전달(큐·로컬 API 동일) |

Apps Script는 `params` 를 그대로 전달하므로 **재배포가 필요 없습니다**.

### 검증 (v2.9)

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **65개 시나리오 415검사 통과 / 실패 0**
  (신규 [61] 검색 카드 itemId 보존·`data-item-id`, [62] 이미 선택된 옵션, [63] 목록에서 500ml만 클릭·옵션가 23,700,
   [64] 옵션 열기/없음/itemId 만, [65] 소스·클라이언트 연결)
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과**
- Apps Script: `python3 apps-script/tests/queue_test.py` → 29/29
- APK: `/workspace/downloads/coupang-bridge-v2.9.apk` (2,253,163B, md5 `07494fd97e4e871b8e292be401b36b93`),
  `apksigner verify` → `Verifies`(v2·v3), 인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2`(v1.3~v2.8과 동일 → 덮어쓰기 설치 가능)
- Drive: `coupang-bridge-v2.9.apk` (id (생략)) — 다시 내려받아 md5 일치 확인

> 남은 것: 실제 폰에 v2.9를 덮어 설치한 뒤 `product 6375335592 --option "500ml, 24개"` 와
> `cart-add 6375335592 --option "500ml, 24개"` 로 실기기 확인이 필요합니다.

## v2.8 — 쿠팡 상품 딥링크가 홈으로 튕기는 문제 (2026-12-13)

2026-12-13 21:37~21:43, `JKHam`(@hamjanggeol2)의 비서(아이유)가 v2.7 을 실사용하며 **쿠팡 `product`·`cart_add` 만 실패**한다고 보내온
job 결과를 그대로 확인하고, 같은 기기에서 직접 재현했습니다.

| 관찰 | 실제 결과 |
|---|---|
| `product 6375335592` (`job_20261213_213748_0119`) | `url: https://www.coupang.com/`, `title: 로켓배송으로 빠르게…`, `product_id: null`, `price: 1340`(홈 피드에서 긁은 값), `has_cart_button: false` |
| `cart_add 8327965321` (`job_20261213_214025_0122`), `cart "하이트제로 500ml"` (`0127`) | `no_add_button`, `cart_count_before: null`, `debug.total: 0`, `cart_view_links: 3` |
| 같은 기기 `search "하이트제로 500ml"` | 정상(결과 36개) — 단 **주소가 `https://www.coupang.com/np/search?...`(데스크톱)** 이고 상품 URL 도 `www.coupang.com/vp/products/…` |
| 같은 기기에서 `product` 를 m 주소·www 주소로 각각 실행 | **둘 다 `https://www.coupang.com/` 홈으로 착지**(`0131`) |

**원인은 두 가지입니다.**

1. **(외부) 쿠팡이 상품 딥링크를 홈으로 돌려보냅니다.** `m.coupang.com` 요청까지 데스크톱 `www.coupang.com` 으로 응답하고,
   `/vp/products/{id}` 직접 접근은 상품 페이지 대신 `https://www.coupang.com/` 로 리다이렉트합니다.
   상품번호는 정상 상품(하이트제로 0.00 500ml 24개)임을 검색 결과로 확인했으므로 ID 오류가 아니고,
   `search` 는 같은 조건에서도 정상이므로 쿠키 전체 차단도 아닙니다. v2.4(12-12)까지는 m 모바일 페이지가 정상이었습니다.
2. **(앱) v2.3 의 착지 폴백이 홈 화면을 상품으로 인정했습니다.** `isOnProductPage` 가 라이브 `location.href` 대신
   `onPageFinished` 로 남은 `lastPageUrl`(상품 주소)을 믿어, 홈으로 튕긴 뒤에도 상품으로 판정 →
   `product` 가 홈 피드의 엉뚱한 가격을 `ok: true` 로 돌려주고, `cart_add` 는 홈에서 담기 버튼을 찾다 실패했습니다.
   여기에 더해 앱은 **대상이 www 인데도 `https://m.coupang.com/` 을 Referer 로 붙여** 딥링크를 직접 점프하고 있었습니다.

### 고친 것

1. **착지 판정을 라이브 주소 우선으로** (`isOnProductPage`)
   - 화면의 실제 `location.href` 가 쿠팡 **홈(루트)** 이면, `lastPageUrl` 이 상품 주소였더라도 **상품으로 인정하지 않습니다**(`lastBounceUrl` 기록).
   - 라이브 주소를 읽지 못한 경우에만 v2.3 폴백(`pageSeq` 증가 + `lastPageUrl`)을 그대로 씁니다.
   - `waitForReady(readyJs, deadline, stopOnHomeBounce, sinceSeq)` — 상품 준비 신호를 기다리는 중에 홈으로 튕기면
     (홈에서는 `og:title`+장바구니 링크 때문에 준비 신호가 1로 나옴) 마감까지 기다리지 않고 바로 실패로 돌려줍니다.
2. **호스트에 맞는 Referer** (`refererFor`)
   - `www.coupang.com` → `https://www.coupang.com/`, `m.coupang.com` → `https://m.coupang.com/`.
     (`DESKTOP_HOME_URL`·`DESKTOP_PRODUCT_URL_PREFIX` 추가)
3. **상세 이동을 단계식으로** (`navigateToProduct`)
   - ① 이미 상세 → ② 화면 내 카드 링크 클릭 → ③ **호스트 일치 Referer 로 직접 이동** →
     ④ 튕기면 **상품번호로 검색 → 결과 카드 클릭**(사람이 하는 방식, 카드가 늦게 그려지면 6초까지 재탐색) →
     ⑤ 반대 호스트(m ↔ www)로 1회 더.
   - 각 시도의 `url`·`referer`·`landed`·`bounced`·`on_product` 를 결과의 **`attempts[]`** 에 남깁니다.
4. **정직한 실패 보고** (`notProductError`)
   - 상세로 못 가면 `stage: not_product_page` + `bounce`·`bounce_url`·`final_url`·`attempts[]` 로 돌려줍니다.
     홈 피드의 가격·이름을 상품처럼 돌려주지 않습니다. 성공 결과에도 `final_url`(과 시도가 있으면 `attempts`)을 넣습니다.
5. **클라이언트** (`may-client/coupang_bridge.py`)
   - `cart "검색어"` 가 검색 결과의 상품 URL(있으면 `itemId` 포함)을 `cart_add` 의 `url` 로 함께 넘깁니다.
   - `product` 는 상품 전체 URL 도 받습니다.

### 검증 (v2.8)

- 쿠팡 회귀: `python3 android-app/js-tests/run_tests.py` → **61개 시나리오 372검사 통과**
  (신규 [58] 데스크톱(www) 검색 카드 클릭, [59] 홈 튕김 착지 가드·검색 우회·반대 호스트·`bounce`/`attempts` 소스 검사, [60] 클라이언트 URL 전달)
- 네이버 회귀: `python3 android-app/js-tests/run_naver_tests.py` → **30개 시나리오 206검사 통과** (`NaverWebEngine.kt` 무변경)
- Apps Script: `python3 apps-script/tests/queue_test.py` → **29/29 통과** (서버 변경 없음 — 재배포 불필요)
- APK: `coupang-bridge-v2.8.apk` (2,249,067B, md5 `4ff66e6f608ac1b6fb739fbf4a98fd2e`), `apksigner verify` → `Verifies` (v2·v3 true),
  인증서 SHA-256 `2d32567331866b6d72208178f015add12e05ac7d6a9797517e59cf55ebf13fa2` (v1.3~v2.7과 동일 키 — 덮어쓰기 설치 가능)
- Drive: `coupang-mobile-bridge-v2.8.apk` (id (생략)) — 다시 내려받아 md5 일치 확인, 권한은 소유자 1건(`anyone` 공유 없음, v2.6/v2.7과 동일)
- **실기기 미확인**: 이 빌드 환경 IP 는 쿠팡이 Akamai 403 으로 막아 실제 페이지를 열 수 없습니다. 새 빌드를 폰에 올린 뒤
  `attempts[]`(어느 경로가 통과했는지)와 `bounce` 값을 보면 쿠팡이 어느 경로를 허용하는지 바로 판별할 수 있습니다.

---

## 올인원 쇼핑(`119c6750-111d-46ec-9988-d4757d8f168a`) 연동

'올인원 쇼핑' 미니앱은 이 계정과 다른 계정이 만든 페이지라 이 계정 권한은 `member` — 페이지·버튼을 고칠 수 없습니다. 있는 연동은 이미 동작하는 2단계 핸드오프입니다.

1. 앱 카드의 `🛒 쿠팡 담기` 가 고른 항목을 `coupang:pending`(이름·메타·주소·저장시각)에 저장하고 **정적 `prompt:` 링크**로 담기를 요청합니다.
2. 요청을 받은 쪽이 `mini-app state get 119c6750-111d-46ec-9988-d4757d8f168a coupang:pending` 으로 항목을 읽고, `search` → `cart-add --item-id` 로 담습니다(결제 없음).

- `coupang:pending` 에는 **상품번호가 없습니다**(이름·가격 메타만). 이름으로 검색해 같은 이름·같은 가격의 카드를 고르고, 그 카드의 `item_id` 를 넘겨 옵션(용량·수량)을 고정합니다.
- 2026-12-15 20:09 실측: `coupang:pending` = 하이트제로 0.00 500ml 24캔 23,700원 → `search "하이트제로 0.00 500ml 24개"`(6375335592 / item 19355787097 / 23,700원) → `cart-add` `confirmed: true`. 핸드오프 경로 자체는 정상.
- 페이지에 상품번호나 담기 결과를 남기는 개선은 그 앱의 소유자(다른 계정)에게 요청해야 합니다.
- 이 계정에서는 그 앱의 값을 `mini-app state set` 으로 쓰지 않습니다(소유자 영역).

## 폴더 구성

```
coupang-mobile-bridge/
├── apps-script/
│   ├── Code.gs                # 큐 + 토큰 인증 (Apps Script 웹앱)
│   ├── appsscript.json        # 시간대/웹앱 설정
│   └── tests/queue_test.py    # Code.gs 를 V8 에 올려 돌리는 자체 시험
├── n100-relay/
│   ├── relay_poller.py        # 표준 라이브러리만 쓰는 폴러
│   ├── coupang-relay.service  # systemd --user 유닛
│   ├── .env.example           # 설정 예시 (복사해서 .env)
│   ├── install.sh             # 점검 → 유닛 등록 → 시작
│   └── selftest_local.py      # 가짜 큐+가짜 폰으로 릴레이 계약 시험
├── android-app/               # Gradle Kotlin DSL 프로젝트 (외부 라이브러리 0개)
│   └── app/src/main/java/com/hoeunworks/coupangbridge/
│       ├── MainActivity.kt            # 상태 패널 + 실제 WebView
│       ├── BridgeForegroundService.kt # 백그라운드 유지 + 로컬 서버 구동
│       ├── PushWorkerService.kt       # v2.4 작업 중에만 유지하는 짧은 포그라운드 서비스(shortService)
│       ├── LocalHttpServer.kt         # 순수 ServerSocket HTTP 처리기
│       ├── CoupangWebEngine.kt        # WebView 로딩·대기·JS 파싱·클릭
│       ├── NaverWebEngine.kt          # v2.5 네이버 쇼핑 엔진(검색·상세·담기·로그인 상태) + NaverAuth
│       ├── WebViewProfile.kt          # v2.2 일반 크롬 위장(UA·X-Requested-With) + 공통 WebView 설정
│       ├── BridgeState.kt / Net.kt / Prefs.kt
│       └── res/layout/activity_main.xml
└── may-client/
    ├── coupang_bridge.py      # 메이가 쓰는 명령줄 도구 (쿠팡+네이버 검색/상세/담기/상태)
    └── bridge.env.example
```

---

## 0. 준비물

| 무엇 | 어디서 |
|---|---|
| Google 계정 (Apps Script 배포용) | 이미 쓰는 계정 아무거나 |
| Z폴드8 + Tailscale 앱 | Play 스토어 |
| N100 Ubuntu (systemd --user 사용 가능) | 기존 홈서버 |
| APK 빌드용 PC (Android Studio) | 권장. N100에서 빌드도 가능하지만 JDK+SDK 설치가 무겁습니다 |

---

## 1단계 — Apps Script 큐 배포 (약 10분)

1. <https://script.google.com> → **새 프로젝트**
2. 왼쪽 **프로젝트 설정**에서 *"appsscript.json 매니페스트 파일 표시"* 를 켜고,
   `appsscript.json` 내용을 이 폴더의 파일로 교체 (시간대 `Asia/Seoul`).
3. `Code.gs` 내용 전체를 편집기의 `Code.gs` 에 붙여넣기.
4. 편집기에서 함수 **`setup`** 을 한 번 실행 → 실행 로그에 토큰이 찍힙니다.
   ```
   새 토큰을 만들었습니다: coupang_xxxxxxxxxxxxxxxxxxxxxxxx
   ```
   (또는 프로젝트 설정 → 스크립트 속성에 `BRIDGE_TOKEN` = 원하는 값 을 직접 추가)
5. **배포 → 새 배포 → 유형: 웹 앱**
   - 설명: `coupang bridge`
   - 실행 계정: **나**
   - 액세스 권한: **모든 사용자**
   - → 배포 → **웹 앱 URL** (`.../exec`) 복사
6. 동작 확인:
   ```bash
   curl -sL "https://script.google.com/macros/s/..../exec?token=토큰&action=health"
   # {"ok":true,"service":"coupang-mobile-bridge",...,"queue":{"pending":0,...}}
   ```
   > `-X POST` 를 붙이면 Google 리다이렉트에서 `Page Not Found` 가 납니다. **절대 붙이지 마세요.**
   > POST 는 `curl -sL --data-binary @body.json -H 'Content-Type: application/json'` 형태로.

코드를 고치면 **배포 → 배포 관리 → 수정 → 새 버전** 으로 다시 배포해야 URL에 반영됩니다.

---

## 2단계 — APK 빌드와 폰 설정 (약 20분)

### 빌드 (PC의 Android Studio 권장)

1. Android Studio → **Open** → `coupang-mobile-bridge/android-app` 폴더 선택 → Gradle 동기화
   (JDK 17, Android SDK Platform 35 가 필요합니다. 처음 동기화 때 자동으로 안내됩니다.)
2. Z폴드8을 USB로 연결하고 **Run ▶** → 폰에 설치·실행.

**이 저장소에는 비밀 파일이 없습니다.** 빌드하려면 직접 준비하세요(모두 git 제외 대상).

| 파일 | 내용 |
|---|---|
| `android-app/app/google-services.json` | 내 Firebase 프로젝트의 Android 앱 설정(FCM). 없으면 `google-services` 플러그인이 빌드를 멈춥니다 |
| `android-app/local.properties` | `sdk.dir=...` |
| `android-app/local-script.properties` | `scriptUrl=.../exec`, `scriptToken=...` — 없으면 앱의 `스크립트` 설정 화면에서 입력 |

### 빌드 (명령줄)

```bash
cd coupang-mobile-bridge/android-app
gradle wrapper            # 최초 1회 (gradle-wrapper.jar 생성)
./gradlew assembleDebug   # 결과: app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 폰 설정 (한 번만)

1. **Tailscale** 앱 설치 → 같은 계정으로 로그인 → 연결 ON.
   (N100도 같은 tailnet에 있어야 합니다.)
2. **쿠팡 브리지** 앱 열기 → 알림 허용 → 상단 **브리지 서버 스위치 ON**.
3. 화면에 표시되는 두 값을 적어 둡니다.
   - `Tailscale 100.x.y.z : 8765` → N100 `.env` 의 `FOLD8_URL=http://100.x.y.z:8765`
   - `토큰: cb-...` (길게 누르면 복사) → `.env` 의 `FOLD8_TOKEN`
4. 아래 WebView 에서 **쿠팡에 로그인** (한 번 하면 쿠키가 유지됩니다).
5. **배터리 설정** 버튼 → 이 앱의 배터리 최적화 해제 (삼성은 *절전 예외* + *앱 절전 사용 안 함*).
6. 앱을 **최근 목록에서 밀어 지우지 마세요**. WebView 가 앱 프로세스에 있으므로 지우면 브리지가 멈춥니다.
   (뒤로가기는 앱을 종료하지 않고 백그라운드로 보냅니다.)

---

## 3단계 — N100 릴레이 설치 (약 3분)

```bash
# 폴더를 N100 으로 복사한 뒤
cd ~/coupang-mobile-bridge/n100-relay
cp .env.example .env
nano .env        # BRIDGE_URL / BRIDGE_TOKEN / FOLD8_URL / FOLD8_TOKEN 네 개만 채우면 됩니다
bash install.sh  # 설정·양쪽 연결 점검 → systemd --user 등록 → 시작
```

`install.sh` 가 하는 일: `python3` 확인 → `py_compile` → `.env` 점검(실제로 양쪽에 붙어 봄) →
`~/.config/systemd/user/coupang-relay.service` 등록 → `loginctl enable-linger` → 시작.

> `--check` 는 폰에 실제로 붙어 보기 때문에 **2단계(폰 설정)를 먼저 마친 뒤** 실행해야 합니다.
> 폰 준비 전에 등록만 해두고 싶다면 `bash install.sh --no-start` 후, 폰이 준비되면
> `python3 relay_poller.py --check` → `systemctl --user restart coupang-relay` 순서로 하세요.

```bash
systemctl --user status coupang-relay
journalctl --user -u coupang-relay -f     # 실시간 로그
python3 relay_poller.py --check           # 설정만 다시 점검
python3 relay_poller.py --once            # 대기 작업 1건만 처리하고 종료(테스트)
```

---

## 사용법 — 메이 쪽 호출

작업은 **큐에 넣고 결과를 기다리는** 두 단계입니다. (릴레이가 알아서 가져갑니다.)

### curl

```bash
BRIDGE="https://script.google.com/macros/s/..../exec"
TOKEN="coupang_xxxxxxxx"

# 1) 검색 넣기
curl -sL "$BRIDGE" -H 'Content-Type: application/json' \
  --data-binary "{\"action\":\"enqueue\",\"token\":\"$TOKEN\",\"type\":\"search\",\"params\":{\"query\":\"감자전분\",\"limit\":5}}"
# → {"ok":true,"status":"QUEUED","job_id":"job_20261211_221500_0001",...}

# 2) 결과 기다리기 (최대 25초)
curl -sL "$BRIDGE?token=$TOKEN&action=wait&job_id=job_20261211_221500_0001&timeout=25"

# 장바구니 담기
curl -sL "$BRIDGE" -H 'Content-Type: application/json' \
  --data-binary "{\"action\":\"enqueue\",\"token\":\"$TOKEN\",\"type\":\"cart_add\",\"params\":{\"product_id\":\"7654321\",\"quantity\":1}}"

# 상태 / 최근 결과
curl -sL "$BRIDGE?token=$TOKEN&action=health"
curl -sL "$BRIDGE?token=$TOKEN&action=recent&limit=5"
```

### 파이썬 도구 (권장)

```bash
cp may-client/bridge.env.example may-client/bridge.env   # URL/토큰 채우기

python3 may-client/coupang_bridge.py health
python3 may-client/coupang_bridge.py search "감자전분" --limit 5
python3 may-client/coupang_bridge.py product 7654321
python3 may-client/coupang_bridge.py cart-add 7654321
python3 may-client/coupang_bridge.py cart "감자전분" --index 1   # 검색→1번 상품 담기
python3 may-client/coupang_bridge.py cookies                 # Akamai 차단 쿠키만 초기화(로그인 유지)
python3 may-client/coupang_bridge.py cookies --all           # 전체 쿠키 초기화(다시 로그인 필요)
python3 may-client/coupang_bridge.py cookie-status           # 지금 어떤 차단 쿠키가 있는지
python3 may-client/coupang_bridge.py recent
```

> `--url/--token/--wait/--raw` 는 **하위 명령 앞**에 씁니다 (`--raw` 는 뒤에도 됩니다).
> 기본 대기는 60초입니다. 더 늦으면 `--wait 90` 처럼 늘리세요.

### API 요약

| 동작 | 요청 | 결과(`result`) |
|---|---|---|
| 검색 | `{"type":"search","params":{"query":"...","limit":10}}` | `items[{product_id,item_id,vendor_item_id,name,price,rocket,url,image}], count, blocked` |
| 상세 | `{"type":"product","params":{"product_id":"7654321","item_id":"8546273188","option":"500ml, 24개"}}` | `name, price, list_price, seller, sold_out, options[], rocket, selected_option, option_selected, option_price` |
| 담기 | `{"type":"cart_add","params":{"product_id":"7654321","quantity":1,"item_id":"8546273188","option":"500ml, 24개"}}` | `clicked, confirmed, added, needs_option, login_required, message, signals[], cart_count_before, cart_count_after, second_click, selected_option, option_selected, option_price, option_reason` |
| 화면이동 | `{"type":"open","params":{"url":"https://www.coupang.com/..."}}` | 쿠팡 도메인만 허용 |
| 쿠키 초기화 | `{"type":"clear_block_cookies","params":{"refresh":true}}` / `{"type":"clear_cookies","params":{}}` | `mode, found, removed, remaining, storage_cleared, message` |
| 쿠키 현황 | `{"type":"cookie_status","params":{}}` | `found{host:[이름]}, login_cookie_count, message` |

`GET /health` 에는 위 작업 상태와 함께 `webview_ready`, **`webview_sleeping`**(유휴 절전 중이면 true),
`idle_timeout_ms`(기본 120000) 가 나옵니다. `webview_sleeping:true` 는 서버가 죽은 것이 아니라
WebView 를 얼려 둔 상태이고, 다음 요청이 오면 자동으로 깨어나 처리합니다.

작업 상태: `pending → leased(120초) → done`. 폰이 응답하지 않으면 120초 뒤 자동 재배달됩니다.
단, **장바구니 담기는 재배달되어도 다시 실행하지 않습니다**(N100의 `state/completed_jobs.json` 원장).

---

## 확인 순서 (설치 직후)

1. `python3 relay_poller.py --check` → Apps Script OK, 폰 OK
2. `python3 may-client/coupang_bridge.py health` → `webview_ready: true` (유휴 상태면 `webview_sleeping: true` 도 정상)
3. `search "감자전분"` → 결과 목록
4. `product <id>` → 가격·품절 여부
5. `cart-add <id>` → `confirmed: true`, 폰 화면 장바구니에서 눈으로 확인

---

## 쿠팡 화면 구조가 바뀌면

파싱은 `CoupangWebEngine.kt` 안의 JS 문자열이 담당합니다. 증상별로 고칠 곳:

| 증상 | 고칠 상수 |
|---|---|
| 검색 결과가 0건인데 페이지는 열림 | `SEARCH_JS` 의 상품 링크 셋(`/vp/`, `/vm/`, `/np/products/`) |
| 검색 이름이 비어 있음 | `SEARCH_JS` 의 `nameOf()` 셀렉터 목록(그다음 `img[alt]`, 카드 텍스트 줄) |
| 검색 가격이 비어 있거나 원가로 나옴 | `SEARCH_JS` 의 `priceOf()` 셀렉터 목록과 `chooseMoney()` |
| 상세에서 이름/가격이 비어 있음 | `PRODUCT_JS` 의 이름/가격 셀렉터(그다음 `og:title`, `product:price:amount`, 상단 텍스트). 가격이 이상하면 `price_candidates`·`price_source` 로 어느 후보가 잡혔는지 확인 |
| 담기 버튼을 못 찾음 | `CART_CLICK_JS` 의 셀렉터 목록과 라벨 점수(`장바구니 담기` > `담기`). `장바구니` 하나짜리 보기 링크(`cartView.pang`)는 후보에서 빠집니다. 하단 바 버튼이 `div`/`span` 이어도 라벨이 정확하면 잡습니다 |
| `wrong_navigation: true` | 담기 버튼 대신 장바구니 보기 링크로 이동한 경우. 앱 로그와 `button_label`/`button_href` 로 원인 확인 |
| 담았는지 확인이 안 됨 | `CART_VERIFY_JS` 의 신호 목록(배지·담기 API·토스트·장바구니 페이지) 과 `CART_STATE_JS` 의 배지/문구 스냅샷 |
| 홈에서 검색이 안 되고 직통 URL 폴백만 탐 | `HOME_SEARCH_JS` 의 `INPUT_SEL`(검색창) · 앱 배너 닫기 로직 |
| 검색·상세 진입이 `blocked: true` 로 자주 막힘 | `PRODUCT_LINK_JS` 의 링크 셀렉터(`a[href*="/products/<id>"]`), `HOME_URL`·`SEARCH_URL_PREFIX`·`REFERER_URL` |
| 담았는데 "옵션 선택 필요"로 나옴 | `CART_VERIFY_JS` 의 `OPTION` 문구를 **클릭 전에 없던 문구**로만 판정하는지 확인 |
| 계속 `blocked: true` | 쿠팡이 차단한 상태. 잠시 쉬었다가 다시 (같은 IP로 연속 재시도 금지) |

v1.1 부터는 쿠팡이 클래스명에 해시를 붙여도(`ProductUnit_productUnit__a1b2c` 처럼) 동작하도록
한 셀렉터에 기대지 않고 **셀렉터 → 이미지 alt → 카드 텍스트** 순서로 폴백합니다.

v1.2 의 담기 판정은 **다중 신호**입니다(위에서부터): ① 담기 API(XHR/fetch) 2xx 응답,
② 장바구니 배지 숫자 증가(`cart_count_before` → `cart_count_after`),
③ 클릭 뒤 **새로 뜬** 안내 문구(`장바구니에 담았습니다` / `장바구니로 이동` / `이미 담긴 상품`),
④ 장바구니 페이지로 이동해 그 안에 상품이 보임, ⑤ 옵션 바텀시트의 `장바구니 담기` 2차 클릭 결과.
`옵션 선택 필요(needs_option)` 는 **클릭 전에는 없던** 옵션 안내가 뜨거나, 담기 API 가 옵션 사유로 거절했을 때만 붙습니다
(상품 페이지 본문에 원래 있는 `옵션 선택` 글자로는 붙지 않습니다).

v1.3 부터는 **검색·상세 진입을 직통 URL 점프 대신 사람처럼** 합니다.
- 검색: 지금 쿠팡 화면(홈·검색·상세)에 있지 않으면 먼저 `https://m.coupang.com/` 을 열고,
  `쿠팡앱으로 보기` 배너를 닫은 뒤 홈 검색창에 검색어를 넣고(`nativeInputValueSetter` + `input`/`change` 이벤트)
  폼 제출 → 돋보기 버튼 순서로 자연스럽게 결과 페이지로 이동합니다.
  홈에서 검색창을 끝내 찾지 못하거나 화면 이동이 없을 때만 `Referer: https://m.coupang.com/` 을 붙인 직통 URL 로 폴백합니다.
- 상세·담기: 지금 화면 DOM 에 그 상품 링크(`a[href*="/products/<id>"]`)가 보이면 그 링크를 클릭해 들어가고(Referer 유지),
  없으면 쿠팡 홈을 거쳐 `Referer` 헤더를 붙여 이동합니다.

v1.3 의 **유휴 절전**은 전력 소모를 줄입니다. 마지막 요청이 끝나고 2분 동안 새 요청이 없으면
로그인 쿠키를 디스크에 저장(`CookieManager.flush()`)한 뒤 WebView 를 `about:blank` 로 비우고
`onPause()` + `pauseTimers()` 로 JS·타이머·렌더링을 멈춥니다. 새 요청이나 앱 UI 버튼을 누르면
`onResume()` + `resumeTimers()` 로 즉시 깨워서 처리합니다. WakeLock 도 상시로 잡지 않고
요청을 처리하는 동안만 `acquire(120초)` → `finally` 에서 즉시 놓습니다.

v1.4 는 담기 버튼 선택과 상세 가격을 다시 손봤습니다.
- 담기: `CART_CLICK_JS` 가 라벨을 점수로 매깁니다(`장바구니 담기` > `장바구니에 담기` > `장바구니 추가` > `담기`).
  `href` 에 `cartView`·`cart.pkg`·`cart.coupang.com` 이 들어간 링크, 헤더/GNB·상단 네비게이션 안의 요소,
  `장바구니` 하나짜리 보기 링크는 **클릭 후보에서 제외**합니다. 하단 구매 액션 바(`buy-bar`·`action-bar`·`btn-area` 등)의 버튼은 가점합니다.
  클릭 결과에 `href`·`in_buy_bar`·`cart_view_link` 를 담아 보내고, 그래도 장바구니 보기 화면으로 새면
  `wrong_navigation: true` + `confirmed: false` 로 끝냅니다(성공으로 보고하지 않음).
- 담기 판정: 장바구니 페이지 판정에 `cartView.pang` 을 포함시키고, `품절일 수 있습니다` 는 **이 상품의 구매/담기 버튼**에서만 봅니다
  (장바구니 화면에 있는 다른 상품의 품절 문구를 오인하지 않음). 배지 숫자는 헤더의 `장바구니(1)` 표기도 읽습니다.
- 상세 가격: 판매가 후보를 여러 요소(`wow-price`·`coupon-price`·`salePrice`·`finalPrice`·`totalPrice`·`price-value`·가격 상자)에서
  모아 **가장 낮은 금액**을 씁니다. 취소선(`del`/`s`/`strike`/`line-through`)·원가 클래스는 먼저 걸러내고,
  `price_candidates` 로 후보 목록을 남깁니다. 화면에 할인율 표시가 없으면 정가/판매가로 계산합니다.
- 판매자: `판매자 는 다를 수 있습니다.` 같은 안내 문구는 판매자로 쓰지 않습니다.

v1.7 은 상세/담기 요청이 엉뚱한 `offerList`(다른 판매자 최저가) 화면으로 새던 문제를 고쳤습니다.
- 원인: 이미 상품 상세 화면(`/vp/products/7744520814`)에 있는데도 화면 안에서 상품 링크를 다시 찾아 눌렀고,
  상세 상단의 `새 상품 (9) / 반품 (1) 최저 4,820원 >`(`/vp/products/7744520814/item/20844472117/offerList`)가
  같은 상품 번호를 품고 있어 첫 후보로 잡혔습니다. 그 화면에는 담기 버튼이 없어 `cart_button_not_found` 가 났습니다.
- 수정 1(이동): 현재 주소가 이미 그 상품의 상세 화면이면(`offerList`·`/item/`·리뷰·Q&A·판매자 화면 제외)
  `이미 해당 상품 상세 페이지에 있습니다: PID` 로그만 남기고 링크 클릭 없이 그 화면을 그대로 씁니다.
- 수정 2(링크 선택): `PRODUCT_LINK_JS` 가 `a[href*="/products/PID"]` 를 훑을 때 `offerList`·`review`·`qna`·`vendor`·`/item/`
  링크는 절대 누르지 않고, `/vp/products/PID` 로 끝나거나 뒤에 `?`·`#` 만 붙는 **카드형 상세 링크**를 우선합니다.
- 수정 3(착지 확인): 링크 클릭 후 주소가 그 상품 상세가 아니면 `링크 클릭이 상세 화면이 아닌 곳으로 샜습니다 → URL`
  로그를 남기고 `Referer` 를 붙인 직접 이동으로 폴백합니다(클릭 결과를 성공으로 넘기지 않음).
- 목업 테스트 49개 시나리오(179검사) 통과 — offerList 만 있는 상세 화면에서 클릭 0회, 검색 결과에서 offerList 를 건너뛰고 카드 링크 클릭,
  같은 번호의 깊은 경로보다 카드 링크 우선, `?itemId=`·`vendorItemId=` 가 붙은 카드 링크 정상 클릭, Kotlin 가드 존재 확인,
  같은 화면에서 두 번째 담기 요청 때 이전 담기 API 기록을 재사용하지 않음.

v1.6 은 v1.5 실기기 테스트에서 담기 버튼만 못 찾던(`cart_button_not_found`) 문제를 고쳤습니다.
- 원인: 텍스트가 정확히 `장바구니 담기` 인 요소가 화면에 있는데도, `div`/`span` 은 `구매 바 클래스` 안에 있어야 하고
  조상에 `nav`·`header`·`toolbar` 가 있으면 버려지는 조건 때문에 후보에서 전부 탈락했습니다.
- 수정: `장바구니 담기`/`장바구니에 담기`/`장바구니 추가·넣기` 처럼 **담기 의사가 명확한 텍스트는 조상의 클래스명·nav 태그와 무관하게**
  기본 130점 이상 최우선 후보로 인정합니다(`href` 가 `cartView.pang` 같은 보기 링크인 경우만 제외).
  `DIV`/`SPAN` 도 배제하지 않고 가장 안쪽 요소를 클릭하며, 네비게이션 검사는 `장바구니` 하나짜리 보기 링크에만 적용합니다.
- 클릭: `div`/`span` 버튼이면 `pointerdown`·`mousedown`·`pointerup`·`mouseup` 을 버블링시켜 부모 `button`/`div` 핸들러까지 전달하고
  `click` 은 한 번만 보냅니다(중복 담기 방지). 옵션 바텀시트의 담기 버튼도 `div`/`span` 이면 찾습니다.
- 실패 진단: `cart_button_not_found` 응답에 `debug`(화면의 담기 텍스트 개수·샘플·상위 후보 점수·href)를 남깁니다.

v1.5 는 실기기(Z폴드8) 스크린샷에서 확인된 두 가지를 고쳤습니다.
- 담기 버튼: 하단 고정 구매 바(`장바구니 담기` / `바로구매 >`)가 `div`·`span` 으로 그려져 있고, 상품 설명·추천 링크가 수백 개라
  앞쪽 600개만 훑던 예전 스캔이 하단 바까지 닿지 못했습니다. 이제 담기 버튼 탐색기(`ADD_BUTTON_JS`, `window.__cbCart`)를
  `PRODUCT_JS`·`CART_CLICK_JS` 가 함께 씁니다.
  - `button`·`a`·`[role=button]` 은 **개수 제한 없이** 전부 훑고, `div`·`span` 은 라벨이 정확히 `장바구니 담기`/`장바구니에 담기`/`담기` 인 것만 봅니다.
  - 하단 고정 영역(`buy-bar`·`bottom-bar` 등 클래스, `rect.bottom >= innerHeight*0.7`, `position: fixed/sticky` 조상)을 가점합니다.
  - 여러 자식을 감싸는 컨테이너 대신 **가장 안쪽(버튼 크기) 요소**를 골라 클릭합니다(안쪽 `span` 클릭은 버블링으로 부모 핸들러가 동작).
- 상세 가격: 난독화된 클래스 때문에 셀렉터가 비면 페이지 맨 아래 다른 숫자(17,982원)를 긁어왔습니다.
  이제 **상단 상품 정보 영역만** 봅니다 — `함께 비교하면 좋을 상품`·`오늘의 판매자 특가`·`상품상세정보`·`배송/교환/반품` 같은
  하단 추천/상세 섹션이 시작되는 지점 앞까지.
  - 라벨 기반 추출: `와우할인가`·`즉시할인가`·`쿠폰할인가`·`판매가` 블록 근처의 `N원` 을 읽어
    `와우할인가 4,970원` > `일반판매가 5,030원` 순으로 신뢰도 등급(rank)을 매기고, 가장 높은 등급에서 최저 금액을 씁니다.
  - 제외: 취소선(`del`/`s`/`strike`/`line-through`), `37%` 앞뒤 정가, 단위가격(`100g당`), `적립`·`배송비`·`최저 4,820원` 배너, `10개 47,000원` 같은 다중 수량 옵션 가격.
  - `price_candidates` 에 상단 영역 후보와 출처(`label:wow`, `sale:...`, `top_text`, `meta`)가 함께 담깁니다.

디버깅: 앱은 debug 빌드에서 `chrome://inspect` 로 WebView 를 붙여 볼 수 있습니다.
PC 크롬 → `chrome://inspect` → 기기 선택 → 페이지 inspect → Elements 로 실제 클래스명 확인.

---

## 안전과 보안

- **결제·주문 없음.** 앱이 하는 일은 검색, 상세 조회, 장바구니 담기까지입니다.
- **토큰 2개**: Apps Script `BRIDGE_TOKEN`(메이↔N100), 앱 토큰 `FOLD8_TOKEN`(N100↔폰). 둘 다 다르게 두세요.
  앱 토큰을 바꾸려면 앱 데이터 삭제 후 재실행(새 토큰 발급) → `.env` 갱신.
- **폰 서버는 Tailscale 주소에만 바인딩**됩니다(100.64.0.0/10). 같은 Wi-Fi의 다른 기기에서는 접근 불가.
  Tailscale 주소를 못 찾으면 서버를 시작하지 않고 알림에 경고를 띄웁니다.
- Apps Script 큐에는 검색어·상품 ID·파싱 결과만 잠시(1시간) 저장되고 자동 정리됩니다.

---

## 알려진 한계

- **앱 프로세스가 살아 있어야** 합니다. 최근 목록에서 밀어 지우거나 시스템이 앱을 죽이면
  `webview_ready:false` → 작업이 503으로 거절됩니다. (앱을 다시 열면 복구)
- 응답 지연: 큐 폴링 3초(유휴 15초) + 페이지 로딩 5~15초 → 보통 **10~25초**.
  절전에서 깨어나는 첫 요청은 홈을 다시 여는 시간이 붙어 1~3초 더 걸릴 수 있습니다.
- 유휴 절전 중에는 앱 화면의 WebView 가 `about:blank` 로 비어 있습니다(다음 요청·UI 조작에서 다시 채워집니다).
- Apps Script 쿼터: 폴링이 잦으면 하루 호출량이 늘어납니다. 유휴 시 간격을 자동으로 늘리지만,
  계정에 따라 하루 한도에 걸릴 수 있습니다. 그때는 `IDLE_POLL_INTERVAL` 을 늘리세요.
- 쿠팡이 로그인/캡차를 요구하면 앱 화면에서 직접 처리해야 합니다(`login_required: true`).
- 수량(`quantity`)은 1만 자동 적용됩니다. 그 외 값은 장바구니에서 직접 조절하세요.

---

## 문제 해결

| 증상 | 확인 |
|---|---|
| `--check` 에서 Apps Script 실패 | URL 이 `/exec` 인지, 토큰이 같은지, 배포 액세스가 "모든 사용자"인지 |
| `--check` 에서 폰 실패(연결 거부) | 폰에서 서버 스위치 ON, Tailscale 연결, IP:포트 일치, 앱이 살아 있는지 |
| 폰 401 | `.env` 의 `FOLD8_TOKEN` 과 앱 화면 토큰이 같은지 |
| 작업이 계속 `pending` | N100 릴레이가 도는지 (`systemctl --user status`), 로그 확인 |
| `blocked: true` | 쿠팡 차단. **앱 상단 `쿠키초기화` 버튼**을 누르고(안 풀리면 길게 눌러 전체 초기화) 30분 이상 쉬고 재시도 |
| 전체 초기화 직후에도 `blocked: true` | `GET /health` 의 `webview_profile` 확인 — `user_agent` 에 `wv`/`Version/4.0` 이 없고 `requested_with` 가 `blocked` 인지(v2.2). `unsupported` 면 폰의 Android System WebView 업데이트 필요 |
| 담기 `confirmed:false` | 옵션 선택이 필요한 상품. 폰에서 옵션을 고르고 다시 시도 |
| `webview_not_ready` | 폰에서 앱을 다시 열기 |
| `webview_sleeping: true` | 정상(2분 무요청 절전). 다음 요청이 오면 자동 기상합니다 |

---

## 자체 시험 (개발용)

```bash
# 1) 릴레이 계약: 가짜 큐 + 가짜 폰
python3 n100-relay/selftest_local.py

# 2) Apps Script 큐 로직 (V8 필요: pip3 install py-mini-racer)
python3 apps-script/tests/queue_test.py

# 3) JS 파서·담기 판정·탐색 로직 (목업 DOM 83개 시나리오 555검사, v2.14, py-mini-racer 필요)
python3 android-app/js-tests/run_tests.py

# 4) 네이버 쇼핑 엔진 (목업 DOM 30개 시나리오 206검사, py-mini-racer 필요)
python3 android-app/js-tests/run_naver_tests.py

# 5) 대한항공 엔진 (v2.13, 199검사, py-mini-racer 필요)
python3 android-app/js-tests/run_koreanair_tests.py
```

---

## 변경 이력

| 버전 | 날짜 | 내용 |
|---|---|---|
| v2.14 | 2026-12-23 | **슬림 상단 바·설정/로그 접기·스크롤**: 맨 위 한 줄 상태 요약(`tvHeaderSummary`) + `설정 ▾`/`접기 ▴` 토글(`btnToggleSettings`)과 한 줄 빠른 조작 바(쿠팡·네이버·대한항공·←·↻)만 항상 보이고, 기존 설정 패널 전체는 `MaxHeightScrollView`(화면 높이 50% 제한, 기본 접힘, `settings_collapsed` 저장) 안에서 스크롤됩니다. `쿠팡`·`네이버 로그인`·`대한항공 로그인` 등 페이지를 여는 버튼을 누르면 설정 패널이 자동으로 접힙니다. 하단 로그창도 `로그 ▾`/`로그 숨김`(`btnToggleLog`, 기본 접힘, `log_collapsed` 저장)으로 접고 펼칩니다. 기존 버튼 ID·동작·엔진·JobRunner·FCM·인앱 업데이트는 그대로. 쿠팡 555검사(83시나리오), 네이버 206검사, 대한항공 199검사, Apps Script 39검사 |
| v2.13 | 2026-12-23 | **대한항공 예약·발권 추가**: `KoreanAirWebEngine.kt`(`kal_status`·`kal_search`·`kal_mileage`·`kal_reservations`·`kal_book_prepare`·`kal_issue`·`kal_navigate`·`kal_dom_snapshot`), `KalAuthHandoff.kt`(알림+앱 전면 핸드오프), 앱 UI의 대한항공 로그인/홈/상태 버튼·상태줄, `may-client/koreanair_bridge.py`, `Code.gs` `kal_*` 허용·site 정규화·요약. `kal_issue` 는 `confirm:true` 전에는 결제 버튼을 누르지 않고(`needs_confirm`), 사용자 직접 인증 화면이면 `awaiting_user_auth` 로 핸드오프하며 발권 완료 시 PNR·e-티켓을 반환. 민감값(카드·CVC·비밀번호·PIN)은 파라미터·로그·스냅샷에 남기지 않음. 대한항공 199검사, 쿠팡 535검사, 네이버 206검사, Apps Script 39검사 |
| v2.12 | 2026-12-15 | **구매 바 대기·판매자 진입 탐색 보강**: `CART_READY_JS` 가 상품 제목만 보고 통과하던 것을 고쳐 담기·구매하기·판매자 보기(77)·품절 같은 실제 구매 바 액션이 DOM 에 나타날 때까지 기다리고, `clickAddButton()` 이 후보 0개일 때 8초 안에서 최대 4회 재탐색합니다. `SELLER_ENTRY_JS` 는 구매 바의 `보기(77)`·`판매처 보기`·`다른 판매자`·`77명 보기` 까지 인정하고(구매 바 밖 '보기'는 무시), 실패해도 `entry_candidates`(최대 15개)·`bar_ready`·`bar_text` 를 남깁니다. 옵션 번호를 지정받으면 홈 피드 카드 클릭을 생략해 `vendorItemId` 가 덮어써지지 않게 하고 `item_id_requested`·`item_id_landed`·`item_id_mismatch` 로 대조 결과를 남깁니다. `product` 의 `seller: 보기(77)` 표시 오류 수정. 쿠팡 534검사, 네이버 206검사 |
| v2.11 | 2026-12-15 | **다중 판매자 상품 담기**: 상품 페이지에 담기 버튼 없이 `판매자 보기(77)` 진입 버튼만 있는 상품(몬스터에너지 제로 슈거 355ml 24개)에서 `SELLER_ENTRY_JS` 로 진입 버튼을 찾아 누르고, `SELLER_LIST_JS` 로 판매자 목록(바텀시트·레이어·`offerList` 페이지)에서 품절을 뺀 **첫 행**의 `담기`를 누릅니다. 담기 버튼이 없는 목록은 첫 행을 눌러 판매자 상품 화면으로 넘어간 뒤 담기 버튼을 다시 찾습니다(`SELLER_ROW_READY_MS` 8초). 목록 담기를 누른 경우 2차 시트 클릭을 생략하고 `data-cb-seller-pick` 으로 재클릭을 막아 수량 2개가 되는 것을 방지합니다. 결과에 `seller_flow`·`seller_pick`·`seller_price` 등 판매자 정보를 남깁니다. 쿠팡 489검사, 네이버 206검사 |
| v2.10 | 2026-12-13 | **옵션 오선택·단가 오파싱 수정 + 인앱 업데이트**: `OPTION_SELECT_JS` 에 `product_id` 가드를 넣어 후보를 감싼 링크의 상품번호가 요청 상품과 다르면(`foreign`) 제외하고, 추천·연관·캐러셀 영역을 빼고 옵션 영역 후보를 우선하며, `옵션 영역 클릭 → 옵션 선택 열기 → 전역 클릭` 순으로 바꿨습니다. 수량 토큰은 `24개`/`24캔` 처럼 단위까지 유지합니다. `PRODUCT_JS` 는 금액 뒤 단위가격(`237원 (100ml당)`)을 판매가로 집지 않습니다. **GitHub Releases 인앱 업데이트**: `AppUpdater` 가 `releases/latest` 의 `tag_name` 을 `BuildConfig.VERSION_NAME` 과 비교해 더 새 버전이면 `*.apk` 를 내려받아 `FileProvider` URI 로 설치 화면을 엽니다(`업데이트 확인` 버튼, `REQUEST_INSTALL_PACKAGES`, `res/xml/file_paths.xml`). 배포 URL·스크립트 토큰은 저장소에서 빼고 `local-script.properties`(git 제외)로 주입합니다. 쿠팡 455검사, 네이버 206검사 |
| v2.9 | 2026-12-13 | **옵션(itemId) 보존·선택**: 검색 카드 링크의 `?itemId=`/`vendorItemId=`(또는 `data-item-*`)를 읽어 결과에 `item_id`·`vendor_item_id` 로 남기고 `url` 에도 붙입니다(`itemIdOf`). `product`·`cart_add` 가 `item_id`·`vendor_item_id`·`option`(옵션 이름)을 받아 `OPTION_SELECT_JS` 로 ①이미 선택 ②`<select>` ③목록 항목 클릭 ④옵션 선택 열기 순으로 옵션을 맞추고 `selected_option`·`option_selected`·`option_price`·`option_reason` 을 돌려줍니다. 옵션을 고르지 못하면 **담기를 중단**(기본 옵션 오담기 방지). `PRODUCT_JS` 는 단위가격(`100ml당 179원`)을 판매가로 집지 않습니다. `may-client` 에 `--item-id`/`--vendor-item-id`/`--option`. 쿠팡 415검사, 네이버 206검사 |
| v2.8 | 2026-12-13 | **쿠팡 상품 딥링크 홈 리다이렉트 대응**: 쿠팡이 `/vp/products/{id}` 직접 접근을 `https://www.coupang.com/` 로 돌려보내는 상태에서 ① `isOnProductPage` 가 홈 착지를 상품으로 오판하던 v2.3 폴백을 고쳐(라이브 `location.href` 우선, 홈이면 실패) ② Referer 를 대상 호스트에 맞추고(`refererFor`, `DESKTOP_HOME_URL`) ③ 이동을 `직접 → 상품번호 검색 후 카드 클릭 → 반대 호스트` 순으로 재시도하며(`navigateToProductViaSearch`·`alternateHostUrl`·`canRetryNav`) ④ 실패를 `not_product_page`+`bounce`·`bounce_url`·`final_url`·`attempts[]` 로 정직하게 보고합니다. `waitForReady(stopOnHomeBounce)` 로 홈 튕김 시 즉시 탈출. `may-client` 의 `cart` 가 검색 결과 URL 을 함께 전달. 쿠팡 372검사, 네이버 206검사 유지 |
| v2.7 | 2026-12-13 | **하단 구매바·옵션 필터 수정**: `cart_add` 는 SPA 준비 뒤 버튼이 없으면 `window.scrollBy(0,240)` 으로 지연 마운트를 유도하며 최대 4초 추가 폴링(`ensureCartBar`·`NAVER_CART_BAR_PROBE_JS`). 하단 판정을 `rect.bottom >= innerHeight-180`/`position:fixed` 로 넓혀 `div`/`span` 장바구니·구매하기와 **구매하기 옆 정사각형 아이콘-only(svg/img) 장바구니 버튼**을 인정(찜·좋아요·공유 제외), 아이콘 클릭이 결제 화면으로 이어지면 즉시 중단(`paymentBlocked`). `options` 에서 `.se-viewer`/`[class*=viewer]`/`[class*=editor]` 내부와 `설정`·`글자 크기`·`배경색`·`글꼴`·`나눔고딕` 제외(`options_viewer_skipped`). `diag` 에 `bottom_bar_buttons`(하단 220px·fixed 최대 15개: tag/text/aria/cls/y/h/icon)·`bottom_bar_scrolls`·`bottom_bar_wait_ms`. 네이버 30시나리오 206검사, 쿠팡 342검사 유지 |
| v2.6 | 2026-12-13 | **네이버 SPA 대기·직전 DOM 잔존 수정**: 요청마다 `about:blank` 로 직전 화면을 비우고, `location.href` 에 목표 상품 번호(또는 검색어)가 반영 + `readyState=complete` + SPA 본문(200자 이상·가격/구매 문구, 연속 2회)까지 대기(최대 10초, 늦으면 최소 조건으로 진행하고 `spa_settled=false`). 92ms 만에 직전 상품 페이지를 돌려주던 조기 반환 차단. **모바일 가격·옵션**: `__PRELOADED_STATE__` 다중 경로·상품번호 일치 점수화(`preloaded_path`), JSON-LD → meta → 화면 `원` 글자(취소선 원가는 `list_price`, 100g당 단가·배송비·적립·쿠폰 제외, `price_source: dom_mobile`). **담기**: 헤더·`span.blind` 제외, `aria-label` 아이콘 버튼·하단 바 우선, 없으면 `구매하기` 로 바텀시트를 열어 `장바구니` 재탐색(바로구매·N pay·결제 금지, 결제 화면 감지 시 `payment_page_blocked` 중단). **진단**: `diag` 에 `final_url`·`ready_wait_ms`·`spa_settled`·`has_preloaded_state`·`preloaded_keys`·`body_text_len`·`visible_buttons`, 실패 시 `buy_candidate`·`sheet`. 네이버 24시나리오 161검사, 쿠팡 342검사 유지 |
| v2.5 | 2026-12-13 | **네이버 쇼핑 통합**: `NaverWebEngine.kt`(같은 WebView·쿠팡 WebViewClient 무변경), `naver_search`/`naver_product`/`naver_cart_add`/`naver_login_status` 타입 + 기존 타입 `site:"naver"` 이중 지원(재배포 전 즉시 사용), 앱 화면에 `네이버 로그인`·`네이버 장바구니`·`네이버 상태` 버튼과 로그인/쿠키 상태 줄, `may-client` 에 `naver-*` 명령·`--site naver`·`--naver-type`, `Code.gs` ALLOWED_TYPES·site 정규화·요약·health sites, `/health`·`health` 에 `naver{}`. 네이버 파싱은 `__PRELOADED_STATE__` → JSON-LD → meta → 화면 글자 순. 담기는 `장바구니` 버튼만(바로구매 금지)·4신호 판정. 네이버 회귀 16시나리오 102검사 추가, 쿠팡 342검사 유지 |
| v2.4 | 2026-12-12 | **백그라운드 네트워크 차단 방지**: FCM high priority 푸시에서 `PushWorkerService`(`foregroundServiceType="shortService"`, `IMPORTANCE_LOW` 무음 알림, 5초 내 `startForeground`, 시작 거부/실패 시 `JobRunner.submitPush` 폴백, 150초 워치독)를 작업 중에만 띄우고 `JobRunner` 가 끝나면 즉시 종료(`PushWorkerService.stop()`). **`chrome-error://` 즉시 감지**: `onReceivedError(isForMainFrame)` → `PageError`(`lastMainFrameError`), `waitForMove`/`waitForReady`/`waitForSearchPage` 즉시 탈출, `ERR_ABORTED(-3)` 제외, `resetPageError()`. **즉시 실패/1회 재시도**: `product`/`cart_add`/`search` 가 여유 15초 이상이면 1.5초 뒤 1회 재시도, 아니면 `stage: network_error`(+`error_code`·`error_url`·`network_retry`)로 바로 보고. `/health`·`health` 에 `foreground_worker`·`app_visible` 추가. 소스 테스트 58개 시나리오(342검사) |
| v2.3 | 2026-12-12 | **백그라운드 지연·`leased` 고착 수정**: 헤드리스 WebView 선제 홈 로드 제거, 엔진 전체 마감(`callDeadline`)으로 `loadAndWait`/`evalScript`/담기 판정 폴링 상한, 남은 시간 6초 미만이면 상세 재이동 생략, `runJob` 은 WebView 생성까지 포함한 예산으로 타임아웃 산정, `completeJob` 1.5초×3회 재시도, wake lock 110초, 예산 8초 미만이면 다음 작업 미시작. **`not_product_page` 오판 수정**: `isOnProductPage(pid, sinceSeq)` 가 `pageSeq` 증가 + `readyState !== 'loading'` 이면 `lastPageUrl` 로 통과. **검색 조기 파싱·추천 섞임 수정**: `SEARCH_READY_JS` 는 검색 결과 화면 + 실제 결과 항목(또는 결과 없음/사용권한)에서만 1, `SEARCH_JS` 는 결과 리스트 우선 수집 + 추천·최근 본 위젯 제외(`widget_skipped`). 목업/소스 테스트 56개 시나리오(286검사) |
| v2.2 | 2026-12-12 | **일반 모바일 크롬 위장**: UA 에서 `; wv)`·`Version/4.0 ` 제거, `X-Requested-With` 앱 패키지명 헤더 차단(`androidx.webkit` `WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())`). 화면·헤드리스 WebView 설정을 `WebViewProfile.kt` 한 곳으로 통합(`databaseEnabled` 포함). **WebStorage 초기화**: `clearAllCookies()` 에 `WebStorage.deleteAllData()` + `localStorage/sessionStorage.clear()`, `clearBlockCookies(storage=true)`·API `"storage"` 옵션. `/health`·`health` 작업에 `webview_profile`(UA·wv/Version 제거 여부·X-Requested-With 상태) 추가. JS/소스 테스트 52개 시나리오(241검사) |
| v2.1 | 2026-12-12 | **쿠키 초기화**: 상단 `쿠키초기화` 버튼(한 번=Akamai 차단 쿠키 `_abck`·`bm_sz`·`ak_bmsc`·`bm_sv`·`bm_mi`·`bm_so` 만료, 로그인 유지 / 길게 누르기=전체 쿠키 `removeAllCookies`+`removeSessionCookies`) + `flush()`·`clearCache(true)`·홈 새로고침. 로컬 API `POST /api/clear-cookies`(`mode:block|all`)·`GET /api/cookie-status`, 큐 작업 `clear_block_cookies`/`clear_cookies`/`cookie_status`, `may-client cookies` 추가. 결과(지운 이름·남은 것·쿠키 수)를 앱 로그에 기록, SharedPreferences 는 불변. 목업/소스 테스트 51개 시나리오(214검사) |
| v1.7 | 2026-12-12 | **offerList 오이동 차단**: 이미 그 상품 상세 화면이면 링크를 다시 찾지 않고 그대로 사용(`이미 해당 상품 상세 페이지에 있습니다`), `PRODUCT_LINK_JS` 는 `offerList`·`review`·`qna`·`/vendor`·`/item/` 부가 링크를 건너뛰고 `/vp/products/PID` 카드형 링크만 클릭(우선순위), 클릭 후 착지 주소가 상세가 아니면 `Referer` 직접 이동으로 폴백. 같은 화면에서 두 번째 담기 요청이 오면 이전 담기 API 기록(`window.__cbHook`)을 비워 성공 오판 방지. 목업 테스트 49개 시나리오(179검사) |
| v1.6 | 2026-12-12 | **담기 버튼 선택 조건 정상화**: `장바구니 담기`/`장바구니에 담기` 등 담기 의사가 명확한 텍스트는 조상 클래스·`nav`/`header`/`toolbar` 여부와 무관하게 최우선 후보(기본 130점 이상)로 인정, `DIV`/`SPAN` 배제 제거, 네비게이션 검사는 `장바구니` 보기 링크 전용으로 한정. 클릭 시 `div`/`span` 이면 `pointerdown`/`mousedown`/`pointerup`/`mouseup` 버블링 + `click` 1회(중복 담기 방지), 옵션 시트 `div`/`span` 담기 버튼 탐색, 실패 시 `debug`(담기 텍스트 개수·후보·href) 반환. 목업 테스트 42개 시나리오(152검사) |
| v1.5 | 2026-12-12 | **하단 고정 구매 바 담기 버튼 탐지**: 600개 순회 제한 제거, `div`/`span` 버튼 인식, 하단 고정 영역(클래스·`rect.bottom>=innerHeight*0.7`·`position:fixed`) 가점, 가장 안쪽 요소 클릭. `PRODUCT_JS`/`CART_CLICK_JS` 공용 탐색기(`ADD_BUTTON_JS`). **상세 가격 상단 한정**: 하단 추천/상세 섹션 앞까지만 보고 `와우할인가`/`즉시할인가`/`쿠폰할인가`/`판매가` 라벨 기반으로 rank 를 매겨 4,970원(와우할인가)을 뽑음(17,982원 오추출 수정). 목업 테스트 37개 시나리오 |
| v1.4 | 2026-12-12 | **장바구니 담기 버튼 오클릭 수정**: `장바구니` 보기 링크(`cartView.pang`)·헤더/GNB 이동 링크를 클릭 후보에서 빼고 `장바구니 담기`/`담기` 버튼만 누름. 링크로 새면 `wrong_navigation:true`·`confirmed:false` 로 보고. **할인가 우선 추출**: 판매가 후보 중 가장 낮은 금액(와우할인가·쿠폰적용가 포함)을 쓰고 `price_candidates` 추가, 할인율 자동 계산. 장바구니 화면의 타 상품 품절 문구 오인 제거, `장바구니(1)` 배지 표기 인식, 판매자 안내 문구 필터 |
| v1.3 | 2026-12-12 | **사람처럼 탐색하는 검색·상세 진입**(쿠팡 홈을 거쳐 검색창 입력+폼 제출, 앱 설치 배너 닫기, 화면 내 상품 링크 클릭, 직통 이동 시 `Referer` 헤더)으로 Akamai 차단 위험 줄임. **유휴 절전(Idle Sleep)**: 마지막 요청 2분 뒤 WebView 를 `about:blank` + `pauseTimers()` 로 얼리고 쿠키는 디스크 저장, 새 요청·UI 조작 시 자동 기상. 상시 WakeLock 제거(요청 처리 중에만 `acquire(120초)`/`finally release`). `GET /health` 에 `webview_sleeping`·`idle_timeout_ms` 추가, 앱 상태 패널에 `실행 중 · 절전` 표시 |
| v1.2 | 2026-12-12 | 장바구니 담기 판정을 다중 신호(담기 API 응답·배지 증가·새 문구·장바구니 페이지·시트 2차 클릭)로 바꿔 "실제로는 담겼는데 옵션 선택 필요로 나오던" 오판 수정. 상세 가격에서 취소선 원가(7,990원) 대신 실제 판매가(5,030원)를 뽑도록 `PRODUCT_JS` 가격 선택 재작성(원가 요소·할인율 앞 금액·단위가격 배제, `discount_rate`/`price_source` 추가). 검색·클라이언트의 `검색 ''` 빈 검색어 표시 수정 |
| v1.1 | 2026-12-12 | 검색/상세/장바구니 파싱을 쿠팡 현재 DOM 기준으로 보강. 상품명·가격이 빈칸이던 문제 해결, 중복 상품 ID 제거, 상세는 `og:title`·`product:price:amount`·화면 텍스트까지 폴백, 담기 버튼은 화면에 보이는 텍스트 스캔. 앱 화면·알림·`/health` 에 `1.1` 표시 |
| v1.0 | 2026-12-11 | 최초 배포 (검색 / 상품 / 장바구니 담기) |
