package com.hoeunworks.coupangbridge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * v2.7 — 네이버 쇼핑(스마트스토어·브랜드스토어) 엔진.
 *
 * v2.7 (2026-12-13 실기기 v2.6 테스트):
 *  · 장바구니 담기(`cart_add`)가 `no_buy_button`/`no_add_button` 으로 실패한 원인은 하단 고정 구매바가
 *    SPA 본문보다 늦게 마운트되는 것이었습니다. 그래서 SPA 준비 뒤에도 구매/장바구니 버튼이 없으면
 *    `window.scrollBy(0, 240)` 으로 지연 마운트를 유도하며 **최대 4초** 하단 구매바(`장바구니`/`구매하기`/
 *    `품절`) 출현을 더 폴링합니다(`ensureCartBar`).
 *  · 하단 고정 구매바 탐지를 넓혔습니다. 화면 아래(`rect.bottom >= innerHeight - 180`) 또는
 *    `position: fixed` 조상 안의 `button/a/[role=button]/div/span` 를 보고, `구매하기`/`선물하기` 바로 옆의
 *    **정사각형 아이콘-only 장바구니 버튼**(내부 `svg`/`img`, 텍스트 없음, `찜`/`좋아요`/`공유` 제외)도
 *    후보로 인정합니다. `구매하기`/`옵션 선택` 은 `div`/`span` 까지 포함해 찾습니다(바로구매·N pay 제외).
 *  · 상품 상세 `options` 에 스마트에디터/뷰어 설정 버튼(`설정`·`글자 크기`·`배경색`·`글꼴`·`나눔고딕`)이
 *    섞이던 문제를 고쳤습니다(`.se-viewer`·`[class*=viewer]`·`[class*=editor]` 내부 제외).
 *  · 실패 응답 `diag` 에 `bottom_bar_buttons`(하단 220px·fixed 영역 버튼 최대 15개: 태그·텍스트·aria·
 *    클래스·y/h)와 `bottom_bar_scrolls` 를 더해 다음 조정 때 DOM 구조를 바로 볼 수 있게 했습니다.
 *  · 결제 보호는 그대로입니다. 장바구니 아이콘 클릭이 `pay.naver.com`/주문 화면으로 이어지면 즉시 중단합니다.
 *
 * v2.6 (2026-12-13 실기기 v2.5 테스트): `loadUrl()` 직후 새 페이지가 시작되기 전에 직전 DOM 을 읽어
 * 92~454ms 만에 엉뚱한 상품(직전 농심 페이지)을 돌려주던 문제를 고쳤습니다.
 *  · 요청마다 `about:blank` 로 직전 화면을 비운 뒤 목표 URL 을 열고, `location.href` 에 목표 상품 번호
 *    (또는 검색어)가 반영되고 `document.readyState === 'complete'` 가 될 때까지 기다립니다.
 *  · 상품 상세/담기는 React SPA 본문이 실제로 그려질 때까지(본문 200자 이상 + 가격(`원`) 또는
 *    구매/장바구니/품절/성인인증 문구, 최대 10초) 안정화 폴링을 합니다.
 *  · 모바일(m.brand/m.smartstore) 가격은 `__PRELOADED_STATE__` 의 여러 경로 → JSON-LD → meta →
 *    화면 `원` 글자 순으로 찾고, 취소선 원가·100g당 단가·배송비보다 실제 판매가를 먼저 고릅니다.
 *  · 장바구니 버튼이 없으면 `구매하기` 로 옵션 바텀시트를 열어 그 안의 `장바구니` 를 찾습니다
 *    (`바로구매`·`N pay`·결제는 절대 누르지 않음).
 *  · 실패 응답 `diag` 에 `final_url`·`ready_wait_ms`·`spa_settled`·`has_preloaded_state`·
 *    `preloaded_keys`·`body_text_len`·`visible_buttons` 를 남깁니다.
 *
 * 쿠팡 브리지(Z폴드8 WebView + Apps Script 큐 + FCM)를 그대로 빌려 씁니다.
 *  · 새 WebView 를 만들지 않고, `WebViewHost` 가 준 **같은 WebView**([CoupangWebEngine.view])를 씁니다.
 *    그래야 앱 화면에서 한 번 로그인해 둔 네이버 쿠키(NID_AUT·NID_SES)를 그대로 이어받습니다.
 *  · 화면 상태(이동 완료·오류 페이지)는 이 엔진이 `location.href`·`document.readyState`·`WebView.url`
 *    로 직접 확인합니다. 쿠팡 엔진의 `WebViewClient` 를 덮어쓰지 않아 v2.4 쿠팡 기능에 회귀가 없습니다.
 *  · 결제는 절대 하지 않습니다. 검색 / 상품 상세 / 장바구니 담기까지입니다.
 *
 * 네이버는 쿠팡과 화면 구조가 달라서 **내장 JSON 을 먼저** 읽습니다.
 *  · 상품 상세: `window.__PRELOADED_STATE__.simpleProductForDetailPage`
 *      (dispName / dispDiscountedSalePrice / stockQuantity / benefitsView.discountedRatio …)
 *  · 검색 결과: `script#__NEXT_DATA__` (props.pageProps.compositeList.list[].item)
 *  · 그다음 JSON-LD(schema.org Product) → meta(og:*, product:*) → 화면 글자 순서로 폴백합니다.
 *  · 클래스명이 난독화되어 바뀌어도 위 순서 덕분에 이름·가격은 계속 읽힙니다.
 */
class NaverWebEngine(private val host: CoupangWebEngine) {

    companion object {
        private const val TAG = "NaverWebEngine"

        /** 결과 JSON 의 site 값(메이가 쿠팡/네이버를 구분하는 표식) */
        const val SITE = "naver"

        const val HOME_URL = "https://shopping.naver.com/"

        /** 네이버 쇼핑 검색(Next.js). 모바일 UA 로 열리면 msearch 로 넘어가도 DOM 폴백이 받습니다. */
        const val SEARCH_URL_PREFIX = "https://search.shopping.naver.com/search/all?query="

        /** 카탈로그(가격비교) 상품 — 스토어 상품이 아니라 담기 대상이 아닙니다. */
        const val CATALOG_URL_PREFIX = "https://search.shopping.naver.com/catalog/"

        /** 네이버 장바구니(로그인 필요). 로그인 안 되어 있으면 nid.naver.com 으로 넘어갑니다. */
        const val CART_URL = "https://shopping.naver.com/cart"

        /** 네이버 1회 수동 로그인 진입점. 로그인 뒤 쇼핑 홈으로 돌아옵니다. */
        const val LOGIN_URL =
            "https://nid.naver.com/nidlogin.login?mode=form&url=https%3A%2F%2Fshopping.naver.com%2F"

        /** 직통 이동 시 붙이는 Referer (검색 결과 → 상품 상세 흐름을 자연스럽게) */
        const val REFERER_URL = "https://shopping.naver.com/"

        const val DEFAULT_TIMEOUT_MS = 45_000L

        /** 상세/담기에서 착지 확인 실패 시 URL 로 한 번 더 열 최소 잔여 시간 */
        const val ENSURE_MIN_MS = 6_000L

        /** 메인 프레임 네트워크 오류(chrome-error://) 1회 재시도 조건·간격 */
        const val NET_RETRY_MIN_MS = 15_000L
        const val NET_RETRY_DELAY_MS = 1_500L
        const val ERROR_PAGE_PREFIX = "chrome-error://"

        /** v2.6: 새 페이지를 열기 전에 `about:blank` 로 직전 화면을 비우고 기다리는 최대 시간 */
        const val NAV_CLEAR_TIMEOUT_MS = 1_500L

        /** v2.6: React SPA 본문이 그려지기를 기다리는 최대 시간(이 뒤에는 최소 조건만 보고 진행) */
        const val SPA_RENDER_WAIT_MS = 10_000L

        /** v2.6: SPA 준비 신호가 연속으로 참이어야 하는 횟수(화면 교체 중에 읽지 않도록) */
        const val SPA_STABLE_POLLS = 2

        /** v2.6: 상품 상세 SPA 본문 최소 글자 수(모바일 React 가 그려졌는지 판단) */
        const val SPA_MIN_BODY_CHARS = 200

        /** v2.6: `구매하기` 로 바텀시트를 열고 그 안의 담기 버튼을 찾는 시간 */
        const val SHEET_OPEN_WAIT_MS = 3_500L

        /** v2.7: 하단 고정 구매바가 늦게 마운트될 때 스크롤로 유도하며 기다리는 최대 시간 */
        const val BOTTOM_BAR_WAIT_MS = 4_000L

        /** v2.7: 하단 구매바 폴링 간격(스크롤 1회 + 확인) */
        const val BOTTOM_BAR_POLL_MS = 400L

        /** v2.7: 스크롤 1회 이동량(px) */
        const val BOTTOM_BAR_SCROLL_PX = 240

        /** 네이버 로그인 상태를 판단할 쿠키 (값은 읽지 않고 이름만 봅니다) */
        val LOGIN_COOKIE_NAMES = listOf("NID_AUT", "NID_SES")

        /** 앱 화면·헬스에서 보여 줄 네이버 호스트 */
        val COOKIE_HOSTS = listOf("naver.com", "nid.naver.com", "shopping.naver.com",
            "smartstore.naver.com", "brand.naver.com")

        private val PRODUCT_PATH_RE = Regex("""^/([^/?#]+)/(?:products|catalog)/(\d+)""")
        private val CATALOG_PATH_RE = Regex("""/catalog/(\d+)""")

        /** 스토어 슬러그 + 상품 번호로 상품 URL 을 만듭니다. */
        fun buildProductUrl(store: String?, productId: String?, mall: String?): String? {
            val slug = (store ?: "").trim()
            val id = (productId ?: "").trim()
            if (slug.isEmpty() || id.isEmpty() || !id.all { it.isDigit() }) return null
            val hostName = if (mall != null && mall.equals("brand", true)) "brand.naver.com"
            else "smartstore.naver.com"
            return "https://" + hostName + "/" + slug + "/products/" + id
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val gate = ReentrantLock()

    @Volatile
    private var callDeadline = Long.MAX_VALUE

    /** v2.6 진단: 마지막 페이지 이동·SPA 대기에서 실제로 기다린 시간(ms) */
    @Volatile
    private var lastReadyWaitMs = 0L

    /** v2.6 진단: SPA 안정화 신호까지 확인했는지(시간 초과로 최소 조건만 본 경우 false) */
    @Volatile
    private var lastSpaSettled = false

    /** v2.6 진단: 마지막 이동에서 목표로 한 상품·검색어 */
    @Volatile
    private var lastTargetLabel = ""

    /** v2.7 진단: 하단 구매바를 찾기 위해 스크롤한 횟수(0 이면 첫 확인에서 이미 있었음) */
    @Volatile
    private var lastBottomBarScrolls = 0

    /** v2.7 진단: 하단 구매바 대기에 쓴 시간(ms) */
    @Volatile
    private var lastBottomBarWaitMs = 0L

    private fun webView(): WebView = host.view()

    private fun deadlineLeft(): Long =
        if (callDeadline == Long.MAX_VALUE) Long.MAX_VALUE / 4
        else callDeadline - SystemClock.elapsedRealtime()

    private fun timeUp(): Boolean = SystemClock.elapsedRealtime() >= callDeadline

    // ------------------------------------------------------------------
    // 공개 작업 (JobRunner 가 부릅니다)
    // ------------------------------------------------------------------

    fun search(query: String, limit: Int, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val size = limit.coerceIn(1, 40)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return error("naver_search", "bad_request", started, "query 가 비었습니다")

        val url = SEARCH_URL_PREFIX + URLEncoder.encode(trimmed, "UTF-8")

        return gate.withLock {
            if (host.isReleased) return@withLock error("naver_search", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("네이버 검색 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                // v2.6: 목표 검색어가 주소에 반영될 때까지 기다립니다(직전 검색 결과 DOM 잔존 방지).
                val readyJs = searchReadyJs(trimmed)
                val gateJs = navGateJs("search", "", trimmed)
                lastTargetLabel = trimmed
                var ready = loadAndWait(url, readyJs, gateJs, remaining(deadline))
                if (isErrorPage()) {
                    val retried = retryOnNetworkError { loadAndWait(url, readyJs, gateJs, remaining(deadline)) }
                    ready = retried.first
                    if (isErrorPage()) return@withLock networkError("naver_search", started, retried.second, trimmed)
                }
                var out = evalJson(NAVER_SEARCH_JS.replace("__LIMIT__", size.toString()))
                    ?: return@withLock error(
                        "naver_search", if (ready) "parse_failed" else "load_timeout", started,
                        if (ready) "네이버 검색 결과를 읽지 못했습니다(화면 구조 변경 가능)."
                        else "네이버 검색 페이지 로드가 시간 안에 끝나지 않았습니다."
                    )
                // 홈/오류 화면에 머문 경우 URL 로 한 번 더 열어 봅니다(남은 시간이 있을 때만).
                if (!isSearchUrl(out.optString("url")) && !timeUp() && deadlineLeft() > ENSURE_MIN_MS) {
                    BridgeState.log("네이버 검색 화면이 아닙니다(" + out.optString("url") + ") → URL 직접 이동")
                    val direct = loadAndWait(url, readyJs, gateJs, remaining(deadline))
                    if (isErrorPage()) return@withLock networkError("naver_search", started, false, trimmed)
                    val again = evalJson(NAVER_SEARCH_JS.replace("__LIMIT__", size.toString()))
                    if (again != null) out = again
                    ready = direct || ready
                }
                out.put("elapsed_ms", elapsed(started))
                out.put("query", trimmed)
                out.put("site", SITE)
                out.put("ready_wait_ms", lastReadyWaitMs)
                out.put("nav_diag", navDiag(trimmed, "search", started))
                if (!ready) out.put("load_timeout", true)
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    fun product(
        productId: String?,
        url: String?,
        store: String?,
        mall: String?,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val target = resolveProductUrl(productId, url, store, mall)
            ?: return error(
                "naver_product", "bad_request", started,
                "네이버 상품은 url(전체 주소) 또는 product_id+store(스토어 슬러그) 가 필요합니다. " +
                    "예: {\"url\":\"https://brand.naver.com/nongshim/products/9747895127\"}"
            )
        val pid = productIdOf(target)

        return gate.withLock {
            if (host.isReleased) return@withLock error("naver_product", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("네이버 상세 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                // v2.6: 목표 상품 번호가 주소에 반영되고 SPA 본문이 그려질 때까지 기다립니다.
                val readyJs = productReadyJs(pid)
                val gateJs = navGateJs("product", pid, "")
                lastTargetLabel = pid
                var ready = loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true)
                if (isLoginUrl(currentUrl())) return@withLock loginRequired("naver_product", started, pid)
                if (isErrorPage()) {
                    val retried = retryOnNetworkError { loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true) }
                    ready = retried.first
                    if (isErrorPage()) return@withLock networkError("naver_product", started, retried.second, pid)
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid) && !timeUp() && deadlineLeft() > ENSURE_MIN_MS) {
                    BridgeState.log("네이버 상품 상세가 아닙니다(" + currentUrl() + ") → URL 직접 이동: " + pid)
                    ready = loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true) || ready
                    if (isLoginUrl(currentUrl())) return@withLock loginRequired("naver_product", started, pid)
                    if (isErrorPage()) return@withLock networkError("naver_product", started, false, pid)
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid)) {
                    return@withLock error(
                        "naver_product", "not_product_page", started,
                        "상품 상세로 이동하지 못했습니다(현재: " + currentUrl() + ")"
                    )
                }
                val out = evalJson(NAVER_ADD_BUTTON_JS + "\n" + NAVER_PRODUCT_JS)
                    ?: return@withLock error(
                        "naver_product", if (ready) "parse_failed" else "load_timeout", started,
                        "네이버 상품 페이지를 읽지 못했습니다."
                    )
                out.put("elapsed_ms", elapsed(started))
                out.put("site", SITE)
                out.put("ready_wait_ms", lastReadyWaitMs)
                out.put("diag", navDiag(pid, "product", started))
                if (pid.isNotEmpty()) out.put("product_id", pid)
                if (!ready) out.put("load_timeout", true)
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    fun cartAdd(
        productId: String?,
        url: String?,
        store: String?,
        mall: String?,
        quantity: Int,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val qty = if (quantity < 1) 1 else quantity
        val target = resolveProductUrl(productId, url, store, mall)
            ?: return error(
                "naver_cart_add", "bad_request", started,
                "네이버 장바구니 담기는 url(전체 주소) 또는 product_id+store 가 필요합니다."
            )
        val pid = productIdOf(target)
        if (target.contains("/catalog/")) {
            return error(
                "naver_cart_add", "unsupported_catalog", started,
                "가격비교(카탈로그) 주소에는 바로 담을 수 없습니다. 스마트스토어/브랜드스토어 상품 주소(/products/숫자)를 주세요."
            )
        }

        return gate.withLock {
            if (host.isReleased) return@withLock error("naver_cart_add", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("네이버 장바구니 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                // v2.6: 목표 상품 번호가 주소에 반영되고 SPA 본문이 그려질 때까지 기다립니다.
                val readyJs = cartReadyJs(pid)
                val gateJs = navGateJs("product", pid, "")
                lastTargetLabel = pid
                var ready = loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true)
                if (isLoginUrl(currentUrl())) return@withLock loginRequired("naver_cart_add", started, pid)
                if (isErrorPage()) {
                    val retried = retryOnNetworkError { loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true) }
                    ready = retried.first
                    if (isErrorPage()) return@withLock networkError("naver_cart_add", started, retried.second, pid)
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid) && !timeUp() && deadlineLeft() > ENSURE_MIN_MS) {
                    BridgeState.log("네이버 상품 상세가 아닙니다(" + currentUrl() + ") → URL 직접 이동: " + pid)
                    ready = loadAndWait(target, readyJs, gateJs, remaining(deadline), spa = true) || ready
                    if (isLoginUrl(currentUrl())) return@withLock loginRequired("naver_cart_add", started, pid)
                    if (isErrorPage()) return@withLock networkError("naver_cart_add", started, false, pid)
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid)) {
                    return@withLock error(
                        "naver_cart_add", "not_product_page", started,
                        "상품 상세로 이동하지 못해 담기를 중단했습니다(현재: " + currentUrl() + ")"
                    )
                }

                // 0-b) v2.7: 하단 고정 구매바는 SPA 본문보다 늦게 마운트됩니다. 아직 구매/장바구니 버튼이
                //      없으면 스크롤로 지연 마운트를 유도하며 최대 4초 더 기다립니다(품절·없는 상품은 바로 통과).
                ensureCartBar(deadline)

                // 1) 클릭 전: 담기 요청 훅 설치 + 장바구니 배지·문구 스냅샷
                val pre = evalJson(NAVER_CART_STATE_JS) ?: JSONObject()
                val beforeCount = if (pre.has("cart_count") && !pre.isNull("cart_count")) pre.optInt("cart_count") else -1

                // 2) 상품 페이지의 장바구니 버튼 클릭
                var click = evalJson(NAVER_ADD_BUTTON_JS + "\n" + NAVER_CART_CLICK_JS)
                    ?: return@withLock error(
                        "naver_cart_add", if (ready) "cart_button_not_found" else "load_timeout", started,
                        "네이버 장바구니 버튼을 찾지 못했습니다(로그인 필요 또는 품절일 수 있습니다)."
                    )

                // 2-b) v2.6: 하단 바에 담기 버튼이 없으면 `구매하기` 로 옵션 바텀시트를 열어
                //      그 안의 `장바구니` 버튼을 찾습니다. (`바로구매`·`N pay`·결제는 절대 누르지 않음)
                var sheet = JSONObject()
                if (!click.optBoolean("clicked") && click.optString("reason") == "no_add_button") {
                    sheet = evalJson(NAVER_ADD_BUTTON_JS + "\n" + NAVER_BUY_SHEET_JS) ?: JSONObject()
                    if (sheet.optBoolean("opened")) {
                        BridgeState.log("네이버 옵션 바텀시트 열기: " + sheet.optString("buy_label"))
                        val waitUntil = SystemClock.elapsedRealtime() + sheetBudget()
                        while (SystemClock.elapsedRealtime() < waitUntil) {
                            if (isPaymentPage(currentUrl())) {
                                BridgeState.log("네이버 담기 중단 · 결제 화면으로 넘어갔습니다")
                                return@withLock sheetPaymentBlocked(pid, sheet, beforeCount, started)
                            }
                            val again = evalJson(NAVER_ADD_BUTTON_JS + "\n" + NAVER_CART_CLICK_JS) ?: JSONObject()
                            if (again.optBoolean("clicked")) {
                                click = again
                                break
                            }
                            sleepQuietly(400)
                        }
                        if (!click.optBoolean("clicked") && isPaymentPage(currentUrl())) {
                            return@withLock sheetPaymentBlocked(pid, sheet, beforeCount, started)
                        }
                    }
                }

                if (!click.optBoolean("clicked")) {
                    click.put("type", "naver_cart_add")
                    click.put("site", SITE)
                    click.put("product_id", pid)
                    click.put("needs_option", false)
                    click.put("cart_count_before", if (beforeCount >= 0) beforeCount else JSONObject.NULL)
                    click.put("elapsed_ms", elapsed(started))
                    click.put("ready_wait_ms", lastReadyWaitMs)
                    if (sheet.length() > 0) click.put("sheet", sheet)
                    click.put("diag", navDiag(pid, "cart_add", started))
                    click.put("message", "장바구니 버튼을 찾지 못했습니다.")
                    return@withLock click
                }
                if (click.optBoolean("cart_view_link") || isCartViewUrl(click.optString("href"))) {
                    BridgeState.log("네이버 담기 클릭이 장바구니 보기 링크로 샜습니다: " + click.optString("label"))
                    return@withLock wrongNavigation(click, pid, beforeCount, started)
                }
                // v2.7: 아이콘-only 버튼 등 어떤 클릭이든 결제 화면으로 이어지면 즉시 중단합니다.
                if (isPaymentPage(currentUrl())) {
                    BridgeState.log("네이버 담기 클릭이 결제 화면으로 넘어갔습니다: " + click.optString("label"))
                    return@withLock paymentBlocked(pid, click.optString("label"), beforeCount, started, sheet)
                }

                var verify = pollCartVerdict(pid, beforeCount, verdictBudget(3_000L))

                // 3) 옵션/확인 레이어가 떠서 아직 담기지 않았다면 레이어의 담기 버튼을 한 번 더
                var secondClick = JSONObject()
                if (!verify.optBoolean("confirmed") && !verify.optBoolean("login_required")) {
                    secondClick = evalJson(NAVER_CART_CONFIRM_CLICK_JS) ?: JSONObject()
                    if (secondClick.optBoolean("clicked")) {
                        verify = pollCartVerdict(pid, beforeCount, verdictBudget(4_500L))
                    }
                }

                val confirmed = verify.optBoolean("confirmed")
                val needsOption = !confirmed && verify.optBoolean("needs_option")
                val afterCount = if (verify.has("cart_count") && !verify.isNull("cart_count")) verify.optInt("cart_count") else -1

                val out = JSONObject()
                out.put("ok", true)
                out.put("type", "naver_cart_add")
                out.put("site", SITE)
                out.put("product_id", pid)
                out.put("clicked", true)
                out.put("selector", click.optString("selector"))
                out.put("button_label", click.optString("label"))
                out.put("confirmed", confirmed)
                out.put("added", confirmed)
                out.put("needs_option", needsOption)
                out.put("wrong_navigation", false)
                out.put("login_required", verify.optBoolean("login_required"))
                out.put("message", verify.optString("message"))
                out.put("signals", verify.optJSONArray("added_signals") ?: JSONArray())
                out.put("cart_count", if (afterCount >= 0) afterCount else JSONObject.NULL)
                out.put("cart_count_before", if (beforeCount >= 0) beforeCount else JSONObject.NULL)
                out.put("cart_count_after", if (afterCount >= 0) afterCount else JSONObject.NULL)
                out.put("second_click", secondClick.optBoolean("clicked"))
                if (secondClick.optBoolean("clicked")) out.put("second_click_label", secondClick.optString("label"))
                if (sheet.length() > 0) {
                    out.put("sheet_used", sheet.optBoolean("opened"))
                    out.put("sheet_buy_label", sheet.optString("buy_label"))
                }
                out.put("confirmed_text", verify.optString("confirm_text"))
                out.put("ready_wait_ms", lastReadyWaitMs)
                out.put("quantity_requested", qty)
                out.put("quantity_applied", qty == 1)
                if (qty > 1) out.put("quantity_note", "수량은 네이버 장바구니 화면에서 조절됩니다(상세 스테퍼는 자동화하지 않음).")
                out.put("diag", navDiag(pid, "cart_add", started))
                out.put("url", currentUrl())
                out.put("elapsed_ms", elapsed(started))
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** 관리/디버그용: 폰 화면을 네이버 URL 로 이동(네이버 도메인만 허용). */
    fun open(url: String?): JSONObject {
        val started = SystemClock.elapsedRealtime()
        if (url.isNullOrBlank()) return error("naver_open", "bad_request", started, "url 이 필요합니다")
        val hostName = hostOf(url)
        if (hostName == null || !(hostName == "naver.com" || hostName.endsWith(".naver.com"))) {
            return error("naver_open", "bad_host", started, "네이버 도메인만 열 수 있습니다: " + url)
        }
        gate.withLock {
            host.beginWork("네이버 화면 이동")
            try {
                main.post {
                    try {
                        webView().loadUrl(url)
                    } catch (e: Exception) {
                        Log.w(TAG, "loadUrl 실패: " + e.message)
                    }
                }
            } finally {
                host.endWork()
            }
        }
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "naver_open")
        out.put("site", SITE)
        out.put("url", url)
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    /** 앱 UI: 네이버 로그인 화면을 엽니다(사용자가 한 번 직접 로그인). */
    fun loadLogin() = loadUi(LOGIN_URL, "네이버 로그인")

    /** 앱 UI: 네이버 쇼핑 홈 */
    fun loadHome() = loadUi(HOME_URL, "네이버 쇼핑")

    /** 앱 UI: 네이버 장바구니 */
    fun loadCart() = loadUi(CART_URL, "네이버 장바구니")

    private fun loadUi(url: String, reason: String) {
        host.beginWork("앱 UI: " + reason)
        host.endWork()
        main.post {
            try {
                webView().loadUrl(url)
            } catch (e: Exception) {
                Log.w(TAG, reason + " 로드 실패: " + e.message)
            }
        }
    }

    /** 네이버 로그인·쿠키 상태(쿠키 이름만 확인, 값은 읽지 않음). */
    fun loginStatus(): JSONObject = NaverAuth.status()

    // ------------------------------------------------------------------
    // 내부: 결과 만들기
    // ------------------------------------------------------------------

    private fun error(type: String, stage: String, started: Long, message: String): JSONObject {
        val o = JSONObject()
        o.put("ok", false)
        o.put("type", type)
        o.put("site", SITE)
        o.put("stage", stage)
        o.put("error", message)
        o.put("url", currentUrl())
        o.put("elapsed_ms", elapsed(started))
        return o
    }

    /** 네이버 로그인 화면으로 넘어간 상태 — 사용자가 폰에서 한 번 로그인해야 합니다. */
    private fun loginRequired(type: String, started: Long, pid: String): JSONObject {
        val o = error(type, "login_required", started,
            "네이버 로그인이 필요합니다. 앱 화면의 '네이버 로그인'을 눌러 한 번 로그인해 주세요.")
        o.put("login_required", true)
        o.put("product_id", pid)
        o.put("ok", false)
        BridgeState.log("네이버 로그인 필요 (앱 화면에서 로그인)")
        return o
    }

    private fun networkError(type: String, started: Long, retried: Boolean, subject: String = ""): JSONObject {
        val message = "네트워크 오류로 네이버 페이지를 열지 못했습니다" +
            (if (retried) "(1회 재시도 후에도 같음)" else "") + " · 현재: " + currentUrl()
        val o = error(type, "network_error", started, message)
        o.put("network_error", true)
        o.put("network_retry", retried)
        if (subject.isNotBlank()) o.put("product_id", subject)
        BridgeState.log(type + " 중단 · " + message)
        return o
    }

    private fun wrongNavigation(click: JSONObject, pid: String, beforeCount: Int, started: Long): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "naver_cart_add")
        out.put("site", SITE)
        out.put("product_id", pid)
        out.put("clicked", true)
        out.put("wrong_navigation", true)
        out.put("selector", click.optString("selector"))
        out.put("button_label", click.optString("label"))
        out.put("button_href", click.optString("href"))
        out.put("confirmed", false)
        out.put("added", false)
        out.put("needs_option", false)
        out.put("login_required", false)
        out.put("message", "장바구니 보기 링크로 이동했습니다. 담기 버튼을 찾지 못했습니다.")
        out.put("signals", JSONArray())
        out.put("cart_count", JSONObject.NULL)
        out.put("cart_count_before", if (beforeCount >= 0) beforeCount else JSONObject.NULL)
        out.put("cart_count_after", JSONObject.NULL)
        out.put("second_click", false)
        out.put("url", currentUrl())
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    // ------------------------------------------------------------------
    // 내부: 페이지 이동·대기·JS 실행
    // ------------------------------------------------------------------

    /** 메인 스레드에서 WebView.url 을 읽습니다(오류 페이지 판정에 사용). */
    private fun currentUrl(): String {
        val holder = AtomicReference("")
        val latch = CountDownLatch(1)
        main.post {
            try {
                holder.set(webView().url ?: "")
            } catch (t: Throwable) {
                Log.w(TAG, "url 읽기 실패: " + t.message)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return holder.get()
    }

    private fun isErrorPage(): Boolean {
        val u = currentUrl()
        return u.startsWith(ERROR_PAGE_PREFIX)
    }

    private fun isLoginUrl(u: String?): Boolean {
        val s = (u ?: "").lowercase()
        return s.contains("nid.naver.com") && (s.contains("nidlogin") || s.contains("/login"))
    }

    private fun isSearchUrl(u: String?): Boolean {
        val s = (u ?: "").lowercase()
        if (s.isEmpty() || s == "about:blank") return false
        if (!s.contains("naver.com")) return false
        return s.contains("/search")
    }

    /** 지금 화면이 그 상품(pid)의 상세인지 */
    private fun isOnProductPage(pid: String): Boolean {
        if (pid.isEmpty()) return true
        val urls = listOf(currentUrl(), evalJson(NAVER_PAGE_STATE_JS)?.optString("href").orEmpty())
        for (u in urls) {
            val s = u.lowercase()
            if (s.isEmpty() || !s.contains("naver.com")) continue
            if (s.contains("nid.naver.com")) continue
            if (Regex("/(?:products|catalog)/" + pid + "(?![0-9])").containsMatchIn(s)) return true
        }
        return false
    }

    private fun isCartViewUrl(url: String?): Boolean {
        val u = (url ?: "").lowercase()
        if (u.isEmpty()) return false
        if (u.contains("cart/add") || u.contains("addcart") || u.contains("carts")) return false
        if (u.contains("/cart") && (u.contains("shopping.naver.com") || u.contains("pay.naver.com"))) return true
        return false
    }

    private fun resolveProductUrl(productId: String?, url: String?, store: String?, mall: String?): String? {
        if (!url.isNullOrBlank()) {
            val u = url.trim()
            if (!u.startsWith("http")) return null
            if (hostOf(u)?.endsWith("naver.com") != true) return null
            return u
        }
        val id = (productId ?: "").trim()
        if (id.isEmpty()) return null
        return buildProductUrl(store, id, mall)
    }

    private fun productIdOf(url: String): String {
        val m = CATALOG_PATH_RE.find(url)
        if (m != null) return m.groupValues[1]
        return try {
            Regex("""/products/(\d+)""").find(url)?.groupValues?.get(1) ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    private fun hostOf(url: String): String? = try {
        java.net.URI(url).host?.lowercase()
    } catch (e: Exception) {
        null
    }

    private fun remaining(deadline: Long): Long =
        (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(2_000L)

    private fun elapsed(started: Long): Int = (SystemClock.elapsedRealtime() - started).toInt()

    // ------------------------------------------------------------------
    // v2.6: 확실한 네비게이션 + SPA 렌더 대기
    // ------------------------------------------------------------------

    /** JS 문자열 리터럴로 안전하게 넣기(상품 번호·검색어에 따옴표가 들어와도 깨지지 않게) */
    private fun jsLiteral(value: String): String {
        val b = StringBuilder("\"")
        for (ch in value) {
            when {
                ch == '\\' -> b.append("\\\\")
                ch == '"' -> b.append("\\\"")
                ch == '\n' -> b.append("\\n")
                ch == '\r' -> b.append("\\r")
                ch == '\t' -> b.append("\\t")
                ch == '<' -> b.append("\\u003c")
                ch.code < 0x20 -> b.append("\\u" + ch.code.toString(16).padStart(4, '0'))
                else -> b.append(ch)
            }
        }
        b.append('"')
        return b.toString()
    }

    /** 상품 상세 준비 신호: 목표 상품 번호가 주소에 반영 + React SPA 본문 안정화 */
    private fun productReadyJs(pid: String): String = NAVER_PRODUCT_READY_JS
        .replace("__PID__", if (pid.isEmpty()) "\"\"" else jsLiteral(pid))
        .replace("__SPA_MIN__", SPA_MIN_BODY_CHARS.toString())

    /** 장바구니 담기 준비 신호: 상품 상세와 같은 조건(구매 바 버튼은 따로 찾습니다) */
    private fun cartReadyJs(pid: String): String = NAVER_CART_READY_JS
        .replace("__PID__", if (pid.isEmpty()) "\"\"" else jsLiteral(pid))
        .replace("__SPA_MIN__", SPA_MIN_BODY_CHARS.toString())

    /** 검색 준비 신호: 주소의 검색어가 요청과 같아야 합니다(직전 검색 결과 잔존 방지) */
    private fun searchReadyJs(query: String): String =
        NAVER_SEARCH_READY_JS.replace("__QUERY__", jsLiteral(query))

    /** 최소 이동 판정: 목표 URL + readyState complete (SPA 안정화가 늦을 때의 안전장치) */
    private fun navGateJs(kind: String, pid: String, query: String): String = NAVER_NAV_GATE_JS
        .replace("__KIND__", jsLiteral(kind))
        .replace("__PID__", if (pid.isEmpty()) "\"\"" else jsLiteral(pid))
        .replace("__QUERY__", if (query.isEmpty()) "\"\"" else jsLiteral(query))

    /** v2.6 진단 블록: 어느 주소에 얼마나 기다려 무엇이 보였는지 */
    private fun navDiag(pid: String, kind: String, started: Long): JSONObject {
        val js = evalJson(NAVER_DIAG_JS) ?: JSONObject()
        val out = JSONObject()
        out.put("kind", kind)
        out.put("requested", lastTargetLabel)
        out.put("product_id", pid)
        out.put("final_url", js.optString("final_url").ifBlank { currentUrl() })
        out.put("ready_state", js.optString("ready_state"))
        out.put("ready_wait_ms", lastReadyWaitMs)
        out.put("spa_settled", lastSpaSettled)
        out.put("has_preloaded_state", js.optBoolean("has_preloaded_state"))
        out.put("preloaded_keys", js.optJSONArray("preloaded_keys") ?: JSONArray())
        out.put("body_text_len", js.optInt("body_text_len"))
        out.put("visible_buttons", js.optJSONArray("visible_buttons") ?: JSONArray())
        out.put("bottom_bar_buttons", js.optJSONArray("bottom_bar_buttons") ?: JSONArray())
        out.put("bottom_bar_scrolls", lastBottomBarScrolls)
        out.put("bottom_bar_wait_ms", lastBottomBarWaitMs)
        out.put("title", js.optString("title"))
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    /**
     * 페이지를 열고 준비 신호(readyJs)가 나올 때까지 기다립니다.
     *
     * v2.5 까지는 `WebView.url` 이 바뀌지 않아도(=새 페이지가 시작되기 전이라도) 직전 페이지에서
     * 준비 신호가 이미 참이면 곧바로 DOM 을 읽었습니다. 그래서 상품 상세가 92ms 만에 **직전 상품 페이지**를
     * 돌려주고 가격·장바구니 버튼이 비어 나왔습니다(2026-12-13 실기기).
     *
     * v2.6 흐름:
     *   ① `about:blank` 로 먼저 이동해 직전 페이지 글자를 비웁니다.
     *   ② 목표 URL 을 로드합니다.
     *   ③ `location.href` 에 목표 상품 번호(또는 검색어)가 반영되고 `document.readyState === 'complete'`
     *      이며 준비 신호가 참이 될 때까지 기다립니다(spa=true 면 SPA 안정화 연속 2회).
     *   ④ SPA 안정화가 SPA_RENDER_WAIT_MS 안에 끝나지 않으면 최소 이동 조건(목표 URL + complete)만
     *      보고 진행하되 `spa_settled=false` 로 진단에 남깁니다.
     *  · chrome-error:// 로 떨어지면 즉시 false
     */
    private fun loadAndWait(
        url: String,
        readyJs: String,
        gateJs: String,
        timeoutMs: Long,
        spa: Boolean = false
    ): Boolean {
        if (host.isReleased) return false
        val started = SystemClock.elapsedRealtime()
        lastReadyWaitMs = 0L
        lastSpaSettled = false

        // ① 직전 화면 비우기(about:blank). 여기서 실패해도 아래 목표 URL 로드와 대기 조건이 직전 DOM 을 걸러 줍니다.
        clearBeforeLoad()

        val budget = minOf(timeoutMs, deadlineLeft()).coerceAtLeast(3_000L)
        val deadline = SystemClock.elapsedRealtime() + budget
        val spaDeadline = minOf(deadline, SystemClock.elapsedRealtime() + SPA_RENDER_WAIT_MS)
        main.post {
            try {
                webView().loadUrl(url, mapOf("Referer" to REFERER_URL))
            } catch (e: Exception) {
                Log.w(TAG, "loadUrl 실패: " + e.message)
            }
        }

        val settled = waitForReady(readyJs, spaDeadline, spa)
        lastSpaSettled = settled
        val gateOk = if (settled) true else waitForGate(gateJs, deadline)
        lastReadyWaitMs = SystemClock.elapsedRealtime() - started
        if (!settled) {
            BridgeState.log(
                "네이버 SPA 안정화 시간 초과(" + lastReadyWaitMs + "ms) · " +
                    (if (gateOk) "최소 조건으로 진행" else "준비되지 않음")
            )
        }
        return settled || gateOk
    }

    /** 직전 페이지 DOM 을 비웁니다. `location.href` 가 about:blank 가 될 때까지만 짧게 기다립니다. */
    private fun clearBeforeLoad() {
        if (host.isReleased) return
        main.post {
            try {
                webView().loadUrl("about:blank")
            } catch (e: Exception) {
                Log.w(TAG, "about:blank 로드 실패: " + e.message)
            }
        }
        val until = SystemClock.elapsedRealtime() + NAV_CLEAR_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < until) {
            val href = evalJson(NAVER_NAV_STATE_JS)?.optString("href").orEmpty()
            if (href.isBlank() || href.startsWith("about:") || !href.contains("naver.com")) return
            sleepQuietly(120)
        }
        BridgeState.log("네이버 직전 화면 비우기 시간 초과(계속 진행)")
    }

    private fun waitForReady(readyJs: String, deadline: Long, spa: Boolean): Boolean {
        val need = if (spa) SPA_STABLE_POLLS else 1
        val poll = if (spa) 300L else 350L
        var stable = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isErrorPage()) {
                BridgeState.log("네이버 페이지 준비 대기 중단 · chrome-error 오류 페이지")
                return false
            }
            if (isReadyNow(readyJs)) {
                stable++
                if (stable >= need) return true
            } else {
                stable = 0
            }
            sleepQuietly(poll)
        }
        return false
    }

    private fun waitForGate(gateJs: String, deadline: Long): Boolean {
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isErrorPage()) return false
            if (isReadyNow(gateJs)) return true
            sleepQuietly(300)
        }
        return false
    }

    /** `구매하기` 로 시트를 연 뒤 담기 버튼을 찾는 시간(남은 시간 안쪽) */
    private fun sheetBudget(): Long =
        minOf(SHEET_OPEN_WAIT_MS, deadlineLeft() - 2_500L).coerceAtLeast(800L)

    /** 결제·주문 화면으로 넘어갔는지(이 화면에서는 아무것도 누르지 않습니다) */
    private fun isPaymentPage(url: String?): Boolean {
        val u = (url ?: "").lowercase()
        if (u.isEmpty()) return false
        if (u.contains("pay.naver.com")) return true
        if (u.contains("/order") || u.contains("order.pay")) return true
        return false
    }

    /** `구매하기` 클릭이 결제 화면으로 이어졌을 때: 더 누르지 않고 중단합니다. */
    private fun paymentBlocked(
        pid: String,
        trigger: String,
        beforeCount: Int,
        started: Long,
        sheet: JSONObject
    ): JSONObject {
        val what = if (trigger.isBlank()) "클릭" else "«" + trigger + "» 클릭"
        val out = JSONObject()
        out.put("ok", false)
        out.put("type", "naver_cart_add")
        out.put("site", SITE)
        out.put("product_id", pid)
        out.put("stage", "payment_page_blocked")
        out.put("error", what + "이 결제/주문 화면으로 넘어가 담기를 중단했습니다(결제는 하지 않습니다).")
        out.put("clicked", false)
        out.put("confirmed", false)
        out.put("added", false)
        out.put("needs_option", false)
        out.put("login_required", false)
        out.put("cart_count_before", if (beforeCount >= 0) beforeCount else JSONObject.NULL)
        if (sheet.length() > 0) out.put("sheet", sheet)
        out.put("diag", navDiag(pid, "cart_add", started))
        out.put("url", currentUrl())
        out.put("elapsed_ms", elapsed(started))
        BridgeState.log("네이버 담기 중단 · 결제 화면 감지(" + currentUrl() + ")")
        return out
    }

    /** `구매하기` 로 연 시트 조작이 결제 화면으로 이어졌을 때(호환용 — `paymentBlocked` 로 넘깁니다). */
    private fun sheetPaymentBlocked(
        pid: String,
        sheet: JSONObject,
        beforeCount: Int,
        started: Long
    ): JSONObject = paymentBlocked(pid, "구매하기", beforeCount, started, sheet)

    /**
     * v2.7: 하단 고정 구매바가 나올 때까지 기다립니다(이미 있으면 즉시 통과).
     *
     * 실기기 v2.6 테스트에서 농심 상세의 `cart_add` 가 `ready_wait_ms: 1269` 로 SPA 준비는 끝났는데도
     * `no_buy_button` 으로 실패했습니다. 본문(6,012자)은 그려졌지만 하단 구매바는 그보다 늦게 마운트되는
     * 경우가 있어, 스크롤로 지연 마운트를 유도하면서 최대 [BOTTOM_BAR_WAIT_MS] 동안 다시 확인합니다.
     *  · 매 폴링마다 `window.scrollBy(0, 240)` (바닥이면 위로 되돌려 다시 내려갑니다)
     *  · 품절·판매중지·없는 상품 문구도 "더 기다릴 것이 없음"으로 봅니다.
     *  · 결제/주문 화면으로 넘어갔으면 즉시 멈춥니다(결제는 하지 않습니다).
     */
    private fun ensureCartBar(deadline: Long): Boolean {
        lastBottomBarScrolls = 0
        lastBottomBarWaitMs = 0L
        val probe = NAVER_ADD_BUTTON_JS + "\n" + NAVER_CART_BAR_PROBE_JS
        if (isReadyNow(probe)) return true

        val started = SystemClock.elapsedRealtime()
        val left = (deadline - started).coerceAtMost(deadlineLeft())
        val budget = minOf(BOTTOM_BAR_WAIT_MS, (left - 8_000L).coerceAtLeast(0L))
        if (budget < BOTTOM_BAR_POLL_MS) return false
        BridgeState.log("네이버 하단 구매바 대기: 스크롤로 지연 마운트 유도(최대 " + budget + "ms)")
        val until = started + budget
        var scrolls = 0
        while (SystemClock.elapsedRealtime() < until) {
            if (isPaymentPage(currentUrl())) break
            evalScript(NAVER_CART_SCROLL_JS.replace("__SCROLL_PX__", BOTTOM_BAR_SCROLL_PX.toString()))
            scrolls++
            lastBottomBarScrolls = scrolls
            sleepQuietly(BOTTOM_BAR_POLL_MS)
            if (isReadyNow(probe)) {
                lastBottomBarWaitMs = SystemClock.elapsedRealtime() - started
                BridgeState.log("네이버 하단 구매바 발견 · 스크롤 " + scrolls + "회")
                return true
            }
        }
        lastBottomBarWaitMs = SystemClock.elapsedRealtime() - started
        BridgeState.log("네이버 하단 구매바 시간 초과(스크롤 " + scrolls + "회)")
        return false
    }

    private fun isReadyNow(readyJs: String): Boolean {
        val value = evalScript(readyJs)
        return value == "1" || value == "true" || value == "yes"
    }

    private inline fun retryOnNetworkError(block: () -> Boolean): Pair<Boolean, Boolean> {
        if (!isErrorPage()) return block() to false
        if (deadlineLeft() <= NET_RETRY_MIN_MS) return false to false
        BridgeState.log("네이버 네트워크 오류 · 1.5초 후 1회 재시도")
        sleepQuietly(NET_RETRY_DELAY_MS)
        return block() to true
    }

    private fun verdictBudget(requestedMs: Long): Long =
        minOf(requestedMs, deadlineLeft() - 1_500L).coerceAtLeast(600L)

    private fun pollCartVerdict(pid: String, beforeCount: Int, budgetMs: Long): JSONObject {
        val js = NAVER_CART_VERIFY_JS
            .replace("__PID__", if (pid.isEmpty()) "__NO_PID__" else pid)
            .replace("__BEFORE__", beforeCount.toString())
        val deadline = SystemClock.elapsedRealtime() + budgetMs
        var last = JSONObject()
        while (true) {
            val verdict = evalJson(js)
            if (verdict != null) {
                last = verdict
                if (verdict.optBoolean("confirmed") || verdict.optBoolean("login_required")) return verdict
            }
            if (SystemClock.elapsedRealtime() >= deadline) return last
            sleepQuietly(350)
        }
    }

    /** 메인 스레드에 evaluateJavascript 를 던지고 결과를 기다립니다. */
    private fun evalScript(js: String): String? {
        if (host.isReleased) return null
        val holder = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        main.post {
            try {
                webView().evaluateJavascript(js) { value ->
                    holder.set(unquote(value))
                    latch.countDown()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "evaluateJavascript 실패: " + e.message)
                latch.countDown()
            }
        }
        val waitMs = if (callDeadline == Long.MAX_VALUE) 8_000L
        else deadlineLeft().coerceIn(300L, 8_000L)
        return if (latch.await(waitMs, TimeUnit.MILLISECONDS)) holder.get() else null
    }

    private fun evalJson(js: String): JSONObject? {
        val text = evalScript(js) ?: return null
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "JSON 해석 실패: " + text.take(200))
            null
        }
    }

    private fun unquote(value: String?): String? {
        if (value == null || value == "null" || value == "undefined") return null
        if (!value.startsWith("\"")) return value
        return try {
            JSONObject("{\"v\":" + value + "}").optString("v")
        } catch (e: Exception) {
            null
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ==================================================================
    // 페이지 안에서 실행되는 JS (네이버)
    // ==================================================================

    /** 지금 화면이 어디인지(네이버 쇼핑/상품/검색/로그인/장바구니, 제한 페이지 여부) */
    private val NAVER_PAGE_STATE_JS = """
        (function () {
          try {
            var href = String(location.href || '');
            var out = { ok: true, href: href, host: '', path: '', on_naver: false, is_product: false,
                        is_search: false, is_login: false, is_cart: false, blocked: false,
                        ready: String(document.readyState || ''), title: String(document.title || '') };
            var m = href.match(/^https?:\/\/([^\/:?#]+)/i);
            out.host = m ? String(m[1] || '').toLowerCase() : '';
            out.path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0];
            out.on_naver = /(^|\.)naver\.com/.test(out.host);
            out.is_product = /(smartstore|brand)\.naver\.com/.test(out.host) && /^\/[^\/]+\/(products|catalog)\/\d+/.test(out.path);
            out.is_search = out.path.indexOf('/search') === 0;
            out.is_login = out.host.indexOf('nid.naver.com') >= 0;
            out.is_cart = out.path.indexOf('/cart') === 0 && /(shopping|pay)\.naver\.com/.test(out.host);
            if (document.body) {
              var t = document.body.textContent || '';
              if (t.indexOf('일시적으로 접속이 제한') >= 0 || t.indexOf('비정상적인 접근') >= 0) out.blocked = true;
            }
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** v2.6: 직전 화면 비우기 확인·진단용 최소 상태(about:blank 에서도 안전하게 돌아갑니다) */
    private val NAVER_NAV_STATE_JS = """
        (function () {
          try {
            return JSON.stringify({ href: String(location.href || ''),
              ready_state: String(document.readyState || ''),
              body_len: document.body ? String(document.body.textContent || '').length : 0 });
          } catch (e) {
            return JSON.stringify({ href: '', ready_state: '', body_len: 0 });
          }
        })()
    """.trimIndent()

    /**
     * v2.6: 최소 이동 판정. SPA 안정화가 늦어도 "목표 URL 로 실제로 넘어갔는가"만은 확실히 봅니다.
     *  · `__KIND__` = "product" | "search" | "any", `__PID__` = 상품 번호, `__QUERY__` = 검색어
     *  · 직전 페이지(다른 상품/다른 검색어)에서는 0 이므로 잔존 DOM 을 읽지 않습니다.
     */
    private val NAVER_NAV_GATE_JS = """
        (function () {
          try {
            var href = String(location.href || '');
            if (!href) return 0;
            if (href.indexOf('nid.naver.com') >= 0) return 1;
            if (document.readyState === 'loading') return 0;
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0];
            var kind = __KIND__;
            var wantPid = __PID__;
            var wantQuery = __QUERY__;
            if (kind === 'product') {
              if (!/\/products\/\d+/.test(path) && !/\/catalog\/\d+/.test(path)) return 0;
              if (wantPid) {
                var re = new RegExp('/(?:products|catalog)/' + wantPid + '(?![0-9])');
                if (!re.test(path)) return 0;
              }
            }
            if (kind === 'search') {
              if (!/^\/search(\/|\?|$)/.test(path) && href.indexOf('/search') < 0) return 0;
              if (wantQuery) {
                var m = href.match(/[?&](?:query|q)=([^&#]*)/);
                if (m) {
                  var got = '';
                  try { got = decodeURIComponent(String(m[1]).replace(/\+/g, ' ')); } catch (e) { got = String(m[1]); }
                  var a = got.replace(/\s+/g, ' ').trim();
                  var b = String(wantQuery).replace(/\s+/g, ' ').trim();
                  if (a !== b) return 0;
                }
              }
            }
            return 1;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * v2.6: 실기기 진단. 실패 응답의 `diag` 에 그대로 실립니다.
     *  · final_url / ready_state / has_preloaded_state / preloaded_keys / body_text_len /
     *    visible_buttons(화면에 보이는 버튼·링크 상위 15개: 태그·글자·클래스·aria-label)
     *  · v2.7: bottom_bar_buttons — 화면 하단 220px 또는 `position: fixed` 영역의 버튼/클릭 요소 최대 15개
     *    (태그·텍스트·aria-label·클래스·y/h·아이콘 유무). 상단 15개에서 잘려 보이지 않던 하단 구매바를 봅니다.
     */
    private val NAVER_DIAG_JS = """
        (function () {
          try {
            var out = { final_url: String(location.href || ''),
              ready_state: String(document.readyState || ''),
              title: String(document.title || '').slice(0, 120),
              has_preloaded_state: false, preloaded_keys: [], body_text_len: 0,
              visible_buttons: [], bottom_bar_buttons: [] };
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function vpH() { return window.innerHeight || (document.documentElement && document.documentElement.clientHeight) || 0; }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) return false;
                var st = window.getComputedStyle(el);
                if (!st) return true;
                if (st.visibility === 'hidden' || st.display === 'none') return false;
                if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                return true;
              } catch (e) { return true; }
            }
            // 하단 220px 안이거나 자기/조상이 position: fixed 면 하단 바 후보
            function barRect(el) {
              var r = null;
              try { r = el.getBoundingClientRect(); } catch (e) {}
              var h = vpH();
              if (r && h > 0) {
                var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
                if (bottom >= h - 220 && r.width >= 8 && r.height >= 8) {
                  return { y: Math.round(r.top || 0), h: Math.round(r.height || 0) };
                }
              }
              var p = el;
              for (var i = 0; i < 6 && p; i++) {
                try {
                  var st = window.getComputedStyle(p);
                  if (st && st.position === 'fixed') {
                    var rr = r || { top: 0, height: 0 };
                    return { y: Math.round(rr.top || 0), h: Math.round(rr.height || 0) };
                  }
                } catch (e) {}
                p = p.parentElement;
              }
              return null;
            }
            function describe(el, box) {
              var label = norm(el.innerText || el.textContent || '');
              var aria = '';
              try { aria = norm((el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || ''); } catch (e) {}
              var icon = false;
              try { icon = !!(el.querySelector && (el.querySelector('svg') || el.querySelector('img'))); } catch (e) {}
              var tag = String(el.tagName || '').toUpperCase();
              if (tag === 'SVG' || tag === 'IMG') icon = true;
              return { tag: tag, text: label.slice(0, 24), aria: aria.slice(0, 24),
                cls: String((el.className || '')).slice(0, 48), y: box.y, h: box.h, icon: icon };
            }
            try {
              var ps = window.__PRELOADED_STATE__;
              if (ps && typeof ps === 'object') {
                out.has_preloaded_state = true;
                for (var k in ps) {
                  if (!Object.prototype.hasOwnProperty.call(ps, k)) continue;
                  if (out.preloaded_keys.length >= 10) break;
                  out.preloaded_keys.push(String(k));
                }
              }
            } catch (e) {}
            if (document.body) {
              out.body_text_len = String(document.body.innerText || document.body.textContent || '').length;
            }
            var all = document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"]');
            for (var i = 0; i < all.length && out.visible_buttons.length < 15; i++) {
              var el = all[i];
              if (!visible(el)) continue;
              var label = norm(el.innerText || el.textContent || '');
              var aria = '';
              try { aria = norm((el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || ''); } catch (e) {}
              if (!label) label = aria;
              if (!label) continue;
              out.visible_buttons.push({
                tag: String(el.tagName || '').toUpperCase(),
                text: label.slice(0, 24),
                cls: String((el.className || '')).slice(0, 40),
                aria: aria.slice(0, 24)
              });
            }
            // v2.7: 화면 하단(fixed) 영역만 따로 — 상단 15개 제한에 잘리지 않게
            try {
              var barAll = document.querySelectorAll('button, a, [role="button"], div, span, svg, img');
              var limitBar = barAll.length < 8000 ? barAll.length : 8000;
              for (var bi = 0; bi < limitBar && out.bottom_bar_buttons.length < 15; bi++) {
                var bel = barAll[bi];
                var btag = String(bel.tagName || '').toUpperCase();
                if (btag === 'DIV' || btag === 'SPAN') {
                  if (!bel.innerText && !bel.querySelector) continue;
                }
                if (!visible(bel)) continue;
                var bbox = barRect(bel);
                if (!bbox) continue;
                var info = describe(bel, bbox);
                if (!info.text && !info.aria && !info.icon) continue;
                out.bottom_bar_buttons.push(info);
              }
            } catch (e) {}
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ error: String(e), visible_buttons: [], bottom_bar_buttons: [], preloaded_keys: [] });
          }
        })()
    """.trimIndent()

    /**
     * 네이버 검색 결과 준비 신호.
     *  · 주소가 /search 로 시작하고
     *  · v2.6: 주소의 검색어(`quest`)가 요청과 같아야 합니다(직전 검색 결과 잔존 방지)
     *  · 결과 항목(상품 카드)이나 "결과 없음"·"접속 제한" 문구가 떠야 1.
     */
    private val NAVER_SEARCH_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var href = String(location.href || '');
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0];
            var onSearch = path.indexOf('/search') === 0 || href.indexOf('/search?') >= 0 || href.indexOf('/search/all') >= 0;
            if (!onSearch) return 0;
            var wantQuery = __QUERY__;
            if (wantQuery) {
              var qm = href.match(/[?&](?:query|q)=([^&#]*)/);
              if (qm) {
                var got = '';
                try { got = decodeURIComponent(String(qm[1]).replace(/\+/g, ' ')); } catch (e) { got = String(qm[1]); }
                if (got.replace(/\s+/g, ' ').trim() !== String(wantQuery).replace(/\s+/g, ' ').trim()) return 0;
              }
            }
            if (document.querySelector('li[class*="product"]')) return 1;
            if (document.querySelector('div[class*="product_item"]')) return 1;
            if (document.querySelector('div[class*="productItem"]')) return 1;
            if (document.querySelector('div[class*="item"] a[href*="/products/"]')) return 1;
            var links = document.querySelectorAll('a[href*="/products/"]');
            for (var i = 0; i < links.length && i < 40; i++) {
              if (links[i].closest('li')) return 1;
              if (links[i].closest('div[class*="item"]')) return 1;
              if (links[i].closest('div[class*="product"]')) return 1;
            }
            var body = document.body ? (document.body.textContent || '') : '';
            if (body.indexOf('검색결과가 없습니다') >= 0) return 1;
            if (body.indexOf('상품이 없습니다') >= 0) return 1;
            if (body.indexOf('조회된 상품이 없습니다') >= 0) return 1;
            if (body.indexOf('일시적으로 접속이 제한') >= 0) return 1;
            if (body.indexOf('비정상적인 접근') >= 0) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * 네이버 쇼핑 검색 결과 파싱.
     *   1) 결과 카드(상품 링크를 품은 li / 상품 클래스 div) 우선
     *   2) 카드가 아니면 문서 전체 상품 링크(추천·광고 위젯이 뒤로 밀림)
     *   3) 결과가 없으면 __NEXT_DATA__(search.shopping.naver.com) JSON 폴백
     * 스마트스토어/브랜드스토어/카탈로그 링크를 모두 상품으로 인식합니다.
     */
    private val NAVER_SEARCH_JS = """
        (function () {
          try {
            var out = { ok: true, type: 'naver_search', site: 'naver', url: String(location.href || ''),
                        title: String(document.title || ''), items: [], count: 0, blocked: false, diag: {} };
            if (!document.body) { out.ok = false; out.error = 'empty_page'; return JSON.stringify(out); }
            var bodyText = String(document.body.textContent || '');
            if (bodyText.indexOf('일시적으로 접속이 제한') >= 0 || bodyText.indexOf('비정상적인 접근') >= 0) {
              out.blocked = true;
              out.block_reason = 'naver_restricted';
            }
            out.query = (function () {
              var mm = String(location.href || '').match(/[?&]query=([^&]*)/);
              if (!mm) return '';
              try { return decodeURIComponent(String(mm[1]).replace(/\+/g, ' ')); } catch (e) { return String(mm[1]); }
            })();

            var limit = __LIMIT__;

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function hasAny(s, arr) { for (var i = 0; i < arr.length; i++) { if (s.indexOf(arr[i]) >= 0) return true; } return false; }
            function abs(h) {
              if (!h) return '';
              if (h.indexOf('//') === 0) return 'https:' + h;
              if (h.indexOf('http') === 0) return h;
              if (h.charAt(0) === '/') return 'https://' + String(location.host || 'search.shopping.naver.com') + h;
              return '';
            }
            function productOf(h) {
              var u = abs(h);
              if (!u) return null;
              var m = u.match(/(smartstore|brand)\.naver\.com\/([^\/?#]+)\/products\/(\d+)/i);
              if (m) {
                var mall = String(m[1] || '').toLowerCase() === 'brand' ? 'brand' : 'smartstore';
                return { mall: mall, store: String(m[2] || ''), product_id: String(m[3] || ''),
                         url: 'https://' + mall + '.naver.com/' + m[2] + '/products/' + m[3] };
              }
              var c = u.match(/catalog\/(\d+)/i);
              if (c) return { mall: 'catalog', store: '', product_id: String(c[1] || ''), url: u.split('?')[0] };
              return null;
            }
            function cardOf(a) {
              var c = null;
              try { c = a.closest('li'); } catch (e) {}
              if (c) return c;
              try { c = a.closest('div[class*="item"]'); } catch (e) {}
              if (c) return c;
              try { c = a.closest('div[class*="product"]'); } catch (e) {}
              if (c) return c;
              return a.parentElement || a;
            }
            function moneyList(text) {
              var t = String(text == null ? '' : text);
              var res = [];
              var re = /([0-9][0-9,]*)\s*원/g;
              var mm;
              while ((mm = re.exec(t)) !== null) {
                res.push({ value: parseInt(mm[1].replace(/,/g, ''), 10), index: mm.index, end: mm.index + mm[0].length });
              }
              return res;
            }
            function originSet(card) {
              var set = {};
              var nodes = card.querySelectorAll('del, s, [class*="origin"], [class*="Origin"], [class*="before"], [class*="strike"], [style*="line-through"]');
              for (var i = 0; i < nodes.length && i < 16; i++) {
                var list = moneyList(nodes[i].textContent || '');
                for (var j = 0; j < list.length; j++) { if (list[j].value) set[String(list[j].value)] = true; }
              }
              return set;
            }
            function chooseMoney(text, exclude) {
              var t = String(text == null ? '' : text);
              var list = moneyList(t);
              var prevEnd = -1;
              for (var i = 0; i < list.length; i++) {
                var a = list[i];
                if (!a.value) continue;
                var lineStart = t.lastIndexOf('\n', a.index) + 1;
                if (lineStart <= prevEnd) lineStart = prevEnd;
                var lead = norm(t.substring(lineStart, a.index));
                var after = t.substr(a.end, 12);
                prevEnd = a.end;
                if (exclude && exclude[String(a.value)]) continue;
                if (/^\s*[0-9]{1,3}\s*%/.test(after)) continue;
                if (/(당|개당)\s*$/.test(lead)) continue;
                if (/[0-9]\s*(g|kg|ml|l|개|매|입|장|팩)\s*당\s*$/.test(lead)) continue;
                if (hasAny(lead, ['배송비', '적립', '포인트', '쿠폰', '무료배송', '원가', '정가', '소비자가', '정상가'])) continue;
                return a.value;
              }
              return null;
            }
            function priceOf(card) {
              var exclude = originSet(card);
              var cardAmounts = moneyList(card.innerText || '');
              var seen = {};
              var distinct = 0;
              for (var d = 0; d < cardAmounts.length; d++) {
                if (cardAmounts[d].value && !seen[String(cardAmounts[d].value)]) { seen[String(cardAmounts[d].value)] = true; distinct++; }
              }
              if (distinct <= 1) exclude = null;
              var sels = ['strong[class*="price"]', '[class*="salePrice"]', '[class*="sale_price"]',
                          '[class*="lowPrice"]', '[class*="price"]'];
              for (var i = 0; i < sels.length; i++) {
                var els = card.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 8; j++) {
                  var cls = String(els[j].className || '');
                  if (/origin|before|strike|discount|rate|delivery|shipping|installment|point|coupon|reward|unit|benefit/i.test(cls)) continue;
                  var v = chooseMoney(els[j].innerText || els[j].textContent || '', exclude);
                  if (v) return v;
                }
              }
              return chooseMoney(card.innerText || '', exclude);
            }
            function nameOf(a, card) {
              var sels = ['strong[class*="name"]', '[class*="productName"]', '[class*="product_name"]',
                          '[class*="title"]', '[class*="name"]', 'strong'];
              for (var i = 0; i < sels.length; i++) {
                var el = card.querySelector(sels[i]);
                if (!el) continue;
                var t = norm(el.textContent);
                if (t.length >= 2 && !/^[0-9,]+\s*원$/.test(t)) return t;
              }
              try {
                var at = norm(a.getAttribute('title') || a.getAttribute('aria-label') || '');
                if (at.length >= 4) return at;
              } catch (e) {}
              var imgs = card.querySelectorAll('img[alt]');
              for (var j = 0; j < imgs.length && j < 5; j++) {
                var alt = norm(imgs[j].getAttribute('alt'));
                if (alt.length >= 4) return alt;
              }
              var lines = String(card.innerText || '').split(/\n+/);
              for (var k = 0; k < lines.length && k < 12; k++) {
                var s = norm(lines[k]);
                if (s.length < 5) continue;
                if (/[0-9][0-9,]*\s*원/.test(s)) continue;
                if (/^[0-9%,\s]+$/.test(s)) continue;
                if (/^(광고|무료배송|배송비|네이버페이|찜|리뷰|별점|스토어|브랜드|구매|혜택)/.test(s)) continue;
                return s;
              }
              return '';
            }
            function imgOf(a, card) {
              var img = a.querySelector('img') || card.querySelector('img');
              if (!img) return '';
              var src = img.getAttribute('src') || img.getAttribute('data-src') || '';
              if (src.indexOf('//') === 0) src = 'https:' + src;
              return src;
            }
            function shippingOf(card) {
              var t = norm(card.innerText || card.textContent || '');
              var m = t.match(/배송비\s*([0-9][0-9,]*)\s*원/);
              if (m) return { text: '배송비 ' + m[1] + '원', fee: parseInt(m[1].replace(/,/g, ''), 10) };
              if (t.indexOf('무료배송') >= 0) return { text: '무료배송', fee: 0 };
              return { text: '', fee: null };
            }
            function rankOf(a, card) {
              if (String(card.tagName || '').toUpperCase() === 'LI') return 0;
              var cls = String(card.className || '');
              if (/item|product|card/i.test(cls)) return 0;
              return 1;
            }

            var seen = {};
            function pushItem(a, card) {
              if (out.items.length >= limit) return;
              var href = String((a.getAttribute && a.getAttribute('href')) || '');
              var p = productOf(href);
              if (!p) return;
              if (seen[p.product_id]) return;
              seen[p.product_id] = true;
              var ship = shippingOf(card);
              var txt = norm(card.innerText || '');
              out.items.push({
                product_id: p.product_id, name: nameOf(a, card), price: priceOf(card),
                mall: p.mall, store: p.store, url: p.url, image: imgOf(a, card),
                shipping: ship.text, shipping_fee: ship.fee,
                ad: txt.indexOf('광고') >= 0, source: 'dom'
              });
            }

            var links = document.querySelectorAll('a[href*="/products/"], a[href*="/catalog/"]');
            out.diag.links = links.length;
            for (var pass = 0; pass < 2 && out.items.length < limit; pass++) {
              for (var i = 0; i < links.length && out.items.length < limit; i++) {
                var a = links[i];
                var href = String((a.getAttribute && a.getAttribute('href')) || '');
                if (!href) continue;
                var card = cardOf(a);
                if (!card) continue;
                if (rankOf(a, card) !== pass) continue;
                pushItem(a, card);
              }
            }

            // __NEXT_DATA__ 폴백 (결과 DOM 을 못 읽었을 때만)
            if (!out.items.length) {
              var nd = fromNextData(limit);
              for (var n = 0; n < nd.length; n++) {
                if (seen[nd[n].product_id]) continue;
                seen[nd[n].product_id] = true;
                out.items.push(nd[n]);
              }
              out.diag.next_data_used = nd.length > 0;
            }

            function fromNextData(lmt) {
              var el = document.querySelector('script#__NEXT_DATA__');
              if (!el) return [];
              var data = null;
              try { data = JSON.parse(el.textContent || ''); } catch (e) { return []; }
              var found = [];
              function fromItem(o) {
                var link = '';
                var lk = ['link', 'linkUrl', 'productUrl', 'url', 'mallProductUrl', 'mobileUrl'];
                for (var i = 0; i < lk.length; i++) {
                  var v = o[lk[i]];
                  if (typeof v === 'string' && /\/(smartstore|brand)\.naver\.com\/[^\/]+\/products\/\d+|\/catalog\/\d+/.test(v)) { link = v; break; }
                }
                if (!link) return null;
                var p = productOf(link);
                if (!p) return null;
                var name = '';
                var nk = ['productTitle', 'title', 'name', 'mallProductName', 'dispName'];
                for (var j = 0; j < nk.length; j++) {
                  var nv = o[nk[j]];
                  if (typeof nv === 'string' && nv.length >= 2) { name = norm(nv); break; }
                }
                var price = null;
                var pk = ['discountedSalePrice', 'lowPrice', 'salePrice', 'price'];
                for (var k = 0; k < pk.length; k++) {
                  var pv = o[pk[k]];
                  var num = (typeof pv === 'number') ? pv : parseInt(String(pv == null ? '' : pv).replace(/[^0-9]/g, ''), 10);
                  if (num > 0) { price = num; break; }
                }
                if (!name && !price) return null;
                return { product_id: p.product_id, name: name, price: price, mall: p.mall, store: p.store,
                         url: p.url, image: '', shipping: '', shipping_fee: null, ad: false, source: 'next_data' };
              }
              function walk(node, depth) {
                if (!node || typeof node !== 'object' || depth > 7 || found.length >= lmt) return;
                for (var key in node) {
                  if (!Object.prototype.hasOwnProperty.call(node, key)) continue;
                  walk(node[key], depth + 1);
                }
                var it = fromItem(node);
                if (it && found.length < lmt) found.push(it);
              }
              walk(data, 0);
              return found;
            }

            out.count = out.items.length;
            out.diag.result_nodes = out.count;
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, type: 'naver_search', site: 'naver', error: String(e), items: [], count: 0 });
          }
        })()
    """.trimIndent()

    /**
     * 네이버 상품 상세 준비 신호.
     * v2.6:
     *  · 주소에 **목표 상품 번호**(`__PID__`)가 있을 때만 참 → 직전 상품 DOM 잔존 방지
     *  · React SPA 본문이 실제로 그려졌는지(본문 `__SPA_MIN__`자 이상 + 가격(`원`) 또는 구매/장바구니/품절/성인인증 문구)
     *  · 그다음 내장 상태 JSON → JSON-LD → meta → 가격 요소 순으로 확인
     */
    private val NAVER_PRODUCT_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var href = String(location.href || '');
            if (href.indexOf('nid.naver.com') >= 0) return 1;
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0];
            var isProduct = /\/products\/\d+/.test(path) || /\/catalog\/\d+/.test(path);
            if (!isProduct) return 0;
            var wantPid = __PID__;
            if (wantPid) {
              var rePid = new RegExp('/(?:products|catalog)/' + wantPid + '(?![0-9])');
              if (!rePid.test(path)) return 0;
            }
            var body = document.body ? String(document.body.innerText || document.body.textContent || '') : '';
            if (body.length < __SPA_MIN__) return 0;
            var hasPrice = /[0-9][0-9,]*\s*원/.test(body);
            var hasBuy = /(장바구니|구매하기|바로구매|품절|판매\s*중지|성인\s*인증|본인\s*확인|연령\s*확인)/.test(body);
            if (!hasPrice && !hasBuy) return 0;
            if (window.__PRELOADED_STATE__ && window.__PRELOADED_STATE__.simpleProductForDetailPage) return 1;
            if (document.querySelector('script[type="application/ld+json"]')) return 1;
            if (document.querySelector('meta[property="product:price:amount"]')) return 1;
            if (document.querySelector('meta[property="og:title"]')) return 1;
            if (document.querySelector('[class*="price"]')) return 1;
            if (document.querySelector('h2')) return 1;
            if (body.indexOf('상품이 존재하지 않습니다') >= 0) return 1;
            if (body.indexOf('품절') >= 0) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /** 네이버 장바구니 담기 준비 신호(구매 바 버튼 또는 품절/없는 상품 문구) — v2.6 은 상품 상세와 같은 조건 */
    private val NAVER_CART_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var href = String(location.href || '');
            if (href.indexOf('nid.naver.com') >= 0) return 1;
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0];
            if (!(/\/products\/\d+/.test(path) || /\/catalog\/\d+/.test(path))) return 0;
            var wantPid = __PID__;
            if (wantPid) {
              var rePid = new RegExp('/(?:products|catalog)/' + wantPid + '(?![0-9])');
              if (!rePid.test(path)) return 0;
            }
            var body = document.body ? String(document.body.innerText || document.body.textContent || '') : '';
            if (body.length < __SPA_MIN__) return 0;
            var hasPrice = /[0-9][0-9,]*\s*원/.test(body);
            var hasBuy = /(장바구니|구매하기|바로구매|품절|판매\s*중지|성인\s*인증|본인\s*확인|연령\s*확인)/.test(body);
            if (!hasPrice && !hasBuy) return 0;
            var H = window.__nbCart;
            if (H) { try { if (H.find()) return 1; } catch (e) {} }
            var all = document.querySelectorAll('a, button, [role="button"], span, div');
            for (var i = 0; i < all.length && i < 3000; i++) {
              var t = String((all[i].innerText || all[i].textContent || '')).replace(/\s+/g, ' ').trim();
              if (!t || t.length > 12) continue;
              if (t === '장바구니' || t === '장바구니 담기' || t === '장바구니에 담기') return 1;
            }
            if (body.indexOf('품절') >= 0) return 1;
            if (body.indexOf('판매중지') >= 0) return 1;
            if (body.indexOf('상품이 존재하지 않습니다') >= 0) return 1;
            if (body.indexOf('구매하기') >= 0) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * v2.7: 하단 구매바가 화면에 나왔는지(1/0) — `cart_add` 의 추가 폴링 신호.
     *  · 장바구니 버튼(텍스트·aria·아이콘-only) 또는 `구매하기`/`옵션 선택` 이 있으면 1
     *  · 품절·판매중지·없는 상품 문구도 "더 기다릴 것이 없음"으로 1
     */
    private val NAVER_CART_BAR_PROBE_JS = """
        (function () {
          try {
            var H = window.__nbCart;
            if (H) {
              try { if (H.find()) return 1; } catch (e) {}
              try { if (H.findBuyButton && H.findBuyButton()) return 1; } catch (e) {}
            }
            var body = document.body ? String(document.body.innerText || document.body.textContent || '') : '';
            if (/일시\s*품절|판매\s*중지|판매\s*종료|상품이\s*존재하지\s*않습니다/.test(body)) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * v2.7: 하단 고정 구매바의 지연 마운트를 유도하는 스크롤.
     *  · 한 번에 `__SCROLL_PX__`(기본 240)px 내리고, 바닥이면 위로 되돌려 다시 내려갑니다.
     *  · 아무것도 누르지 않는 순수 스크롤입니다(결제·구매 요소 제외).
     */
    private val NAVER_CART_SCROLL_JS = """
        (function () {
          try {
            var doc = document.documentElement;
            var body = document.body;
            var max = Math.max(body ? body.scrollHeight : 0, doc ? doc.scrollHeight : 0);
            var vp = window.innerHeight || (doc ? doc.clientHeight : 0) || 0;
            var y = window.pageYOffset || (doc && doc.scrollTop) || (body && body.scrollTop) || 0;
            var next = y + __SCROLL_PX__;
            if (max > 0 && vp > 0 && next + vp >= max - 4) {
              try { if (window.scrollTo) window.scrollTo(0, 0); } catch (e) {}
              return 'reset';
            }
            try { if (window.scrollBy) window.scrollBy(0, __SCROLL_PX__); } catch (e) {}
            return 'down';
          } catch (e) { return ''; }
        })()
    """.trimIndent()


    /**
     * 네이버 장바구니 버튼 탐색기.
     *  · 네이버 구매 바의 버튼 라벨은 `장바구니` 하나입니다("담기"가 붙지 않음).
     *  · 그래서 "담기/추가/넣기"가 붙은 라벨을 가장 높게, 그냥 `장바구니`는 보기 링크가 아닐 때만 인정합니다.
     *  · `바로구매`/`구매하기`/`N pay` 는 절대 누르지 않습니다(결제 금지).
     *  · 여러 자식을 감싼 컨테이너 대신 가장 안쪽 요소를 클릭합니다.
     */
    private val NAVER_ADD_BUTTON_JS = """
        (function () {
          try {
            var H = window.__nbCart || {};
            H.norm = function (s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); };
            H.classOf = function (el) { return String((el && el.className) || ''); };
            H.kids = function (el) {
              var out = [];
              try {
                var cn = (el && el.childNodes) ? el.childNodes : [];
                for (var i = 0; i < cn.length; i++) { if (cn[i] && cn[i].nodeType === 1) out.push(cn[i]); }
              } catch (e) {}
              return out;
            };
            H.visible = function (el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) return false;
                var st = window.getComputedStyle(el);
                if (!st) return true;
                if (st.visibility === 'hidden' || st.display === 'none') return false;
                if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                return true;
              } catch (e) { return true; }
            };
            H.hrefOf = function (el) {
              try {
                var h = '';
                if (el && el.getAttribute) h = String(el.getAttribute('href') || '');
                if (!h && el && String(el.tagName || '').toUpperCase() === 'A' && el.href) h = String(el.href);
                return h;
              } catch (e) { return ''; }
            };
            // 네이버 장바구니 "보기"로 가는 링크 (담기 API 는 /cart/add, /carts 등)
            H.isCartViewHref = function (h) {
              var s = String(h || '').toLowerCase();
              if (!s || s === '#') return false;
              if (s.indexOf('javascript:') === 0) return false;
              if (s.indexOf('/cart/add') >= 0 || s.indexOf('addcart') >= 0 || s.indexOf('/carts') >= 0) return false;
              if (s.indexOf('shopping.naver.com/cart') >= 0) return true;
              if (s.indexOf('pay.naver.com') >= 0 && s.indexOf('cart') >= 0) return true;
              if (/\/cart(\?|$|\/)/.test(s)) return true;
              return false;
            };
            H.ancestry = function (el) {
              var parts = [];
              var p = el;
              for (var i = 0; i < 12 && p; i++) {
                parts.push(String(p.tagName || '').toUpperCase() + '|' + H.classOf(p) + '|' + String(p.id || ''));
                p = p.parentElement;
              }
              return parts.join(' ');
            };
            H.inBuyBar = function (el) {
              return /buy|purchase|action|bottom|fixed|floating|btn_area|btnarea|order_btn|orderbtn|cart|purchase_bar/i.test(H.ancestry(el));
            };
            H.rect = function (el) { try { return el.getBoundingClientRect(); } catch (e) { return null; } };
            H.vpH = function () { return window.innerHeight || (document.documentElement && document.documentElement.clientHeight) || 0; };
            // v2.7: 화면 하단(innerHeight - 180) 또는 position: fixed/sticky 조상 안이면 하단 바
            H.inBottomFixed = function (el) {
              var r = H.rect(el);
              var h = H.vpH();
              if (r && h > 0) {
                var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
                if (bottom >= h - 180) return true;
              }
              var p = el;
              for (var i = 0; i < 6 && p; i++) {
                try {
                  var st = window.getComputedStyle(p);
                  if (st && (st.position === 'fixed' || st.position === 'sticky')) return true;
                } catch (e) {}
                p = p.parentElement;
              }
              return false;
            };
            /** v2.7: 빠른 하단 바 판정 — rect 만 먼저 보고(화면 밖 아래 포함), 안 되면 자기 position 만 확인 */
            H.isBarish = function (el) {
              var r = H.rect(el);
              var h = H.vpH();
              if (r && h > 0) {
                var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
                if (bottom >= h - 260) return true;
              }
              try {
                var st = window.getComputedStyle(el);
                if (st && (st.position === 'fixed' || st.position === 'sticky')) return true;
              } catch (e) {}
              return false;
            };
            /** v2.7: 하단 바 후보 판정 — 하단 220px 안이거나 조상이 fixed(구매바 컨테이너가 fixed 인 경우) */
            H.inBottomBar = function (el) {
              var r = H.rect(el);
              var h = H.vpH();
              if (r && h > 0) {
                var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
                if (bottom >= h - 220 && r.width >= 8 && r.height >= 8) return true;
              }
              var p = el;
              for (var i = 0; i < 7 && p; i++) {
                try {
                  var st = window.getComputedStyle(p);
                  if (st && (st.position === 'fixed' || st.position === 'sticky')) return true;
                } catch (e) {}
                p = p.parentElement;
              }
              return false;
            };
            H.inBuyArea = function (el) { return H.inBuyBar(el) || H.inBottomFixed(el); };
            // v2.6: 상단 헤더/내비의 장바구니 아이콘은 '보기' 링크라 담기 대상이 아닙니다.
            H.inHeader = function (el) {
              var p = el;
              for (var i = 0; i < 8 && p; i++) {
                var tag = String(p.tagName || '').toUpperCase();
                var role = '';
                try { role = p.getAttribute ? (p.getAttribute('role') || '') : ''; } catch (e) {}
                if (tag === 'HEADER' || tag === 'NAV') return true;
                if (role === 'navigation') return true;
                if (/header|Header|HEADER|gnb|Gnb|GNB|top_?bar|TopBar|topbar|nav_?bar|NavBar|masthead|utility|breadcrumb/i.test(H.classOf(p))) return true;
                p = p.parentElement;
              }
              return false;
            };
            // 화면 밖 안내문(span.blind / sr-only)은 혼자서는 누를 수 없습니다.
            H.isBlind = function (el) {
              var cls = H.classOf(el);
              return /(^|\s)blind(\s|$)|sr-only|screen[_-]?out|ir_?pm/i.test(cls);
            };
            H.depth = function (el) { var d = 0, p = el; while (p && d < 40) { d++; p = p.parentElement; } return d; };
            H.labelScore = function (t) {
              if (/^장바구니\s*담기$/.test(t)) return 132;
              if (/^장바구니에\s*담기$/.test(t)) return 130;
              if (/^장바구니\s*(에\s*)?(추가|넣기)$/.test(t)) return 128;
              if (/^장바구니$/.test(t)) return 112;
              if (/^장바구니\s*\(?\s*[0-9]{0,3}\s*\)?$/.test(t)) return 104;
              return -1;
            };
            H.labelOf = function (el) {
              var t = H.norm(el && (el.innerText || el.textContent || ''));
              if (!t) {
                try { t = H.norm((el && el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || ''); } catch (e) {}
              }
              return t;
            };
            /**
             * v2.7: 아이콘-only 장바구니 버튼.
             *  · 하단 고정 바에서 `구매하기`/`선물하기` 바로 옆에 붙은 정사각형 버튼 (내부 svg/img, 텍스트 없음/짧음)
             *  · `찜`/`좋아요`/`공유`/`알림`/`구매`/`결제` 는 제외합니다.
             */
            H.iconTarget = function (node) {
              var p = node;
              for (var i = 0; i < 5 && p; i++) {
                var tag = String(p.tagName || '').toUpperCase();
                var role = '';
                try { role = p.getAttribute ? (p.getAttribute('role') || '') : ''; } catch (e) {}
                if (tag === 'BUTTON' || tag === 'A' || role === 'button') return p;
                p = p.parentElement;
              }
              return null;
            };
            /** 같은 부모 안에서 `구매하기`/`선물하기`/`옵션 선택` 을 찾습니다(아이콘 버튼의 바로 옆). */
            H.nearBuyLabel = function (el) {
              var p = (el && el.parentElement) || null;
              if (!p) return '';
              var kids = H.kids(p);
              if (kids.length > 8 && el.parentElement) { p = el.parentElement; kids = H.kids(p); }
              for (var i = 0; i < kids.length; i++) {
                if (kids[i] === el) continue;
                var t = H.norm(kids[i].innerText || kids[i].textContent || '');
                if (t && t.length <= 10 && /^(구매하기|선물하기|옵션\s*선택)$/.test(t)) return t;
                var inner = [];
                try { inner = kids[i].querySelectorAll ? kids[i].querySelectorAll('button, a, [role="button"], div, span') : []; } catch (e) {}
                for (var j = 0; j < inner.length && j < 6; j++) {
                  var it = H.norm(inner[j].innerText || inner[j].textContent || '');
                  if (it && it.length <= 10 && /^(구매하기|선물하기|옵션\s*선택)$/.test(it)) return it;
                }
              }
              return '';
            };
            H.iconCartScore = function (el) {
              if (!el) return -1;
              var tag = String(el.tagName || '').toUpperCase();
              if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return -1;
              if (!H.visible(el)) return -1;
              if (el.disabled === true) return -1;
              try {
                if (el.getAttribute && (el.getAttribute('aria-disabled') === 'true' || el.getAttribute('disabled') !== null)) return -1;
              } catch (e) {}
              var cls = H.classOf(el);
              if (/disabled|soldout|sold-out|SoldOut/i.test(cls)) return -1;
              if (H.isBlind(el)) return -1;
              if (H.inHeader(el)) return -1;
              if (!H.inBottomBar(el)) return -1;
              var t = H.labelOf(el);
              if (t && t.length > 4) return -1;
              if (t && /찜|좋아요|공유|알림|문의|구매|결제|페이|pay|선물|옵션|더보기|메뉴|닫기/i.test(t)) return -1;
              if (H.isCartViewHref(H.hrefOf(el))) return -1;
              var hasIcon = false;
              try { hasIcon = !!(el.querySelector && (el.querySelector('svg') || el.querySelector('img'))); } catch (e) {}
              if (!hasIcon) {
                if (tag !== 'SVG' && tag !== 'IMG' && tag !== 'svg') return -1;
              }
              var r = H.rect(el);
              if (!r) return -1;
              if (r.width < 18 || r.height < 18) return -1;
              if (Math.abs(r.width - r.height) > 14) return -1;
              if (r.width > 96 || r.height > 96) return -1;
              var near = H.nearBuyLabel(el);
              if (!near) return -1;
              var s = 90 + Math.min(H.depth(el), 20) + (H.kids(el).length === 0 ? 4 : 0);
              if (/cart|Cart|basket|Basket|장바구니/i.test(cls)) s += 14;
              return s;
            };
            H.score = function (el) {
              if (!el) return -1;
              var tag = String(el.tagName || '').toUpperCase();
              if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return -1;
              if (!H.visible(el)) return -1;
              if (el.disabled === true) return -1;
              try {
                if (el.getAttribute && (el.getAttribute('aria-disabled') === 'true' || el.getAttribute('disabled') !== null)) return -1;
              } catch (e) {}
              var cls = H.classOf(el);
              if (/disabled|soldout|sold-out|SoldOut/i.test(cls)) return -1;
              if (H.isBlind(el)) return -1;
              if (H.inHeader(el)) return -1;
              var t = H.labelOf(el);
              if (!t) {
                var iconScore = H.iconCartScore(el);
                return iconScore > 0 ? iconScore : -1;
              }
              if (t.length > 24) return -1;
              if (/바로|구매|결제|페이|pay|찜|공유|알림|문의/i.test(t)) return -1;
              var base = H.labelScore(t);
              if (base < 0) return -1;
              var h = H.hrefOf(el);
              var addsToCart = /담기|추가|넣기/.test(t);
              if (H.isCartViewHref(h) && !addsToCart) return -1;
              var buyArea = H.inBuyArea(el);
              if (tag === 'DIV' || tag === 'SPAN') {
                if (!buyArea && !/cart|Cart/.test(cls)) return -1;
              }
              var s = base;
              if (buyArea) s += 30;
              if (tag === 'BUTTON' || String((el.getAttribute && el.getAttribute('role')) || '') === 'button') s += 18;
              if (tag === 'A') s -= 26;
              if (tag === 'DIV' || tag === 'SPAN') s += 10;
              if (/count|Count|badge|Badge/i.test(cls)) s -= 60;
              if (/cart|Cart/i.test(cls)) s += 14;
              s += Math.min(H.depth(el), 20);
              var kids = H.kids(el);
              if (kids.length === 0) s += 4;
              var r = H.rect(el);
              if (r && r.height > 140) s -= 10;
              return s;
            };
            H.scan = function () {
              var cands = [];
              function offer(el) {
                var sc = H.score(el);
                if (sc <= 0) return;
                for (var i = 0; i < cands.length; i++) { if (cands[i].el === el) return; }
                cands.push({ el: el, score: sc, label: H.labelOf(el), tag: String(el.tagName || '').toUpperCase() });
              }
              var classSels = ['[class*="btn_cart"]', '[class*="btnCart"]', '[class*="cart_btn"]', '[class*="cartBtn"]',
                '[class*="add_cart"]', '[class*="addCart"]', '[class*="cart"] button', '[class*="buy"] button',
                '[aria-label*="장바구니"]', '[class*="cart"] a', '[class*="Cart"] a'];
              for (var i = 0; i < classSels.length; i++) {
                var els = document.querySelectorAll(classSels[i]);
                for (var j = 0; j < els.length && j < 8; j++) offer(els[j]);
              }
              var all = document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]');
              for (var k = 0; k < all.length; k++) offer(all[k]);
              var loose = document.querySelectorAll('div, span');
              var seenN = 0;
              for (var m = 0; m < loose.length && seenN < 30000; m++) {
                var el = loose[m];
                var t = H.norm(el.innerText || el.textContent);
                if (!t || t.length > 12) continue;
                if (t !== '장바구니' && !/^장바구니\s*(담기|추가|넣기)$/.test(t)) continue;
                seenN++;
                offer(el);
              }
              // v2.7: 아이콘-only 장바구니 버튼(svg/img) — 하단 바에서 구매하기/선물하기 옆의 정사각형 버튼
              try {
                var icons = document.querySelectorAll('svg, img');
                var seenIcons = 0;
                for (var n = 0; n < icons.length && n < 2000; n++) {
                  var tgt = H.iconTarget(icons[n]);
                  if (!tgt) continue;
                  seenIcons++;
                  if (!H.isBarish(tgt)) continue;
                  offer(tgt);
                }
              } catch (e) {}
              cands.sort(function (a, b) { return b.score - a.score; });
              var brief = [];
              for (var c = 0; c < cands.length && c < 5; c++) {
                brief.push({ tag: cands[c].tag, label: cands[c].label, score: cands[c].score,
                  href: H.hrefOf(cands[c].el), cls: H.classOf(cands[c].el).slice(0, 60) });
              }
              return { best: cands.length ? cands[0] : null, candidates: brief, total: cands.length };
            };
            H.find = function () {
              var r = H.scan();
              if (!r.best) return null;
              return { el: r.best.el, score: r.best.score, label: r.best.label, tag: r.best.tag, candidates: r.candidates };
            };
            // v2.6: 담기 버튼이 없을 때 옵션 바텀시트를 여는 `구매하기` 버튼(오직 이것만).
            //   `바로구매`·`N pay`·`결제` 는 절대 대상이 아닙니다.
            //   v2.7: 옵션 선택이 필요한 상품은 `옵션 선택` 도 같은 시트를 엽니다.
            H.isBuyOpenLabel = function (t) {
              if (!t || t.length > 16) return false;
              if (/바로|페이|결제|N\s*pay|pay/i.test(t)) return false;
              return /^구매하기$/.test(t) || /^구매$/.test(t) || /^구매하기\s*[\(\[]/.test(t) || /^구매하기\s*하기$/.test(t) ||
                /^옵션\s*선택$/.test(t) || /^옵션\s*선택하기$/.test(t);
            };
            H.buyScore = function (el) {
              if (!el) return -1;
              var tag = String(el.tagName || '').toUpperCase();
              if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return -1;
              if (!H.visible(el)) return -1;
              if (H.isBlind(el)) return -1;
              if (H.inHeader(el)) return -1;
              if (el.disabled === true) return -1;
              try {
                if (el.getAttribute && (el.getAttribute('aria-disabled') === 'true' || el.getAttribute('disabled') !== null)) return -1;
              } catch (e) {}
              var cls = H.classOf(el);
              if (/disabled|soldout|sold-out|SoldOut/i.test(cls)) return -1;
              var t = H.labelOf(el);
              if (!H.isBuyOpenLabel(t)) return -1;
              var s = 100;
              if (tag === 'BUTTON' || String((el.getAttribute && el.getAttribute('role')) || '') === 'button') s += 20;
              if (H.inBuyArea(el)) s += 30;
              if (H.kids(el).length === 0) s += 4;
              s += Math.min(H.depth(el), 20);
              return s;
            };
            H.findBuyButton = function () {
              var best = null;
              // v2.7: 하단 바는 `button/a/[role=button]` 뿐 아니라 `div/span` 으로 그려지는 경우가 있어 포함합니다.
              var all = document.querySelectorAll('button, a, [role="button"], div, span');
              for (var i = 0; i < all.length && i < 8000; i++) {
                var el = all[i];
                var tag = String(el.tagName || '').toUpperCase();
                if (tag === 'DIV' || tag === 'SPAN') {
                  if (!H.isBarish(el)) continue;
                  var lt = H.labelOf(el);
                  var deeper = false;
                  var kids = H.kids(el);
                  for (var k = 0; k < kids.length; k++) {
                    if (H.norm(kids[k].innerText || kids[k].textContent || '') === lt) { deeper = true; break; }
                  }
                  if (deeper) continue;
                }
                var sc = H.buyScore(el);
                if (sc <= 0) continue;
                if (!best || sc > best.score) {
                  best = { el: el, score: sc, label: H.labelOf(el), tag: tag };
                }
              }
              return best;
            };
            H.diag = function () {
              var out = { cart_text: 0, samples: [], candidates: [], total: 0, bottom: [] };
              try {
                var all = document.querySelectorAll('*');
                for (var i = 0; i < all.length && i < 12000; i++) {
                  var t = H.norm(all[i].textContent || '');
                  if (t !== '장바구니' && !/^장바구니\s*(담기|추가|하기)$/.test(t)) continue;
                  out.cart_text++;
                  if (out.samples.length < 5) {
                    out.samples.push({ tag: String(all[i].tagName || '').toUpperCase(), cls: H.classOf(all[i]).slice(0, 60),
                      href: H.hrefOf(all[i]), score: H.score(all[i]), text: t.slice(0, 30) });
                  }
                }
              } catch (e) {}
              try { var r = H.scan(); out.candidates = r.candidates; out.total = r.total; } catch (e) {}
              try {
                var bb = H.findBuyButton ? H.findBuyButton() : null;
                out.buy_button = bb ? { tag: bb.tag, label: bb.label, score: bb.score } : null;
              } catch (e) {}
              // v2.7: 하단 바에 실제로 무엇이 있는지(아이콘-only 포함) — 다음 조정용
              try {
                var bas = document.querySelectorAll('button, a, [role="button"], div, span, svg, img');
                for (var bi = 0; bi < bas.length && out.bottom.length < 8; bi++) {
                  var be = bas[bi];
                  if (!H.isBarish(be)) continue;
                  if (!H.visible(be)) continue;
                  var bt = String(be.tagName || '').toUpperCase();
                  var bl = H.norm(be.innerText || be.textContent || '');
                  var ba = '';
                  try { ba = H.norm((be.getAttribute && (be.getAttribute('aria-label') || be.getAttribute('title'))) || ''); } catch (e2) {}
                  var hasIcon = false;
                  try { hasIcon = !!(be.querySelector && (be.querySelector('svg') || be.querySelector('img'))); } catch (e3) {}
                  if (bt === 'SVG' || bt === 'IMG') hasIcon = true;
                  if (!bl && !ba && !hasIcon) continue;
                  out.bottom.push({ tag: bt, text: bl.slice(0, 20), aria: ba.slice(0, 20),
                    cls: H.classOf(be).slice(0, 40), icon: hasIcon });
                }
              } catch (e) {}
              return out;
            };
            window.__nbCart = H;
          } catch (e) {}
        })();
    """.trimIndent()

    /** 네이버 상품 상세 파싱 (내장 상태 → JSON-LD → meta → 화면 글자) */
    private val NAVER_PRODUCT_JS = """
        (function () {
          try {
            var href = String(location.href || '');
            var out = { ok: true, type: 'naver_product', site: 'naver', url: href, title: String(document.title || '') };
            if (!document.body) { out.ok = false; out.stage = 'empty_page'; out.error = '빈 페이지'; return JSON.stringify(out); }

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function num(v) {
              if (v == null) return null;
              if (typeof v === 'number') return v > 0 ? Math.round(v) : null;
              var n = parseInt(String(v).replace(/[^0-9]/g, ''), 10);
              return (n > 0) ? n : null;
            }
            function moneyList(text) {
              var t = String(text == null ? '' : text);
              var res = [];
              var re = /([0-9][0-9,]*)\s*원/g;
              var mm;
              while ((mm = re.exec(t)) !== null) {
                res.push({ value: parseInt(mm[1].replace(/,/g, ''), 10), index: mm.index, end: mm.index + mm[0].length });
              }
              return res;
            }
            function meta(prop) {
              var el = document.querySelector('meta[property="' + prop + '"]') || document.querySelector('meta[name="' + prop + '"]');
              return el ? norm(el.getAttribute('content')) : '';
            }
            function pathOf(u) { return String(u || '').replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0]; }
            function hostOf(u) { var m = String(u || '').match(/^https?:\/\/([^\/:?#]+)/i); return m ? String(m[1] || '').toLowerCase() : ''; }

            var host = hostOf(href);
            var path = pathOf(href);
            var pm = path.match(/^\/([^\/]+)\/products\/(\d+)/);
            var cm = path.match(/\/catalog\/(\d+)/);
            out.mall = /brand\.naver\.com/.test(host) ? 'brand'
              : (/smartstore\.naver\.com/.test(host) ? 'smartstore'
                : (/shopping\.naver\.com/.test(host) ? 'catalog' : 'unknown'));
            out.store = pm ? String(pm[1] || '') : '';
            out.product_id = pm ? String(pm[2] || '') : (cm ? String(cm[1] || '') : null);

            var name = '', price = null, listPrice = null, rate = '', image = '', seller = '';
            var soldOut = null, stock = null, source = '', shipping = '', shippingFee = null;

            // 1) 내장 상태 JSON — 모바일 SPA 는 `__PRELOADED_STATE__` 모양이 페이지마다 다릅니다.
            //    simpleProductForDetailPage / product / productDetail / page.product / channel.product 등과
            //    가격 키를 가진 하위 객체를 모은 뒤, 알려진 경로이거나 상품 번호가 일치하는 후보만 씁니다.
            var PRICE_KEYS = ['dispDiscountedSalePrice', 'discountedSalePrice', 'dispSalePrice', 'salePrice',
                              'dispLowPrice', 'lowPrice', 'dispPrice', 'price', 'saleAmount', 'finalPrice'];
            var LIST_PRICE_KEYS = ['dispNormalPrice', 'normalPrice', 'consumerPrice', 'originalPrice',
                                   'marketPrice', 'dispSalePrice', 'salePrice'];
            var ps = null;
            var preCands = [];
            try {
              var state = window.__PRELOADED_STATE__ || window.__PRELOADED_STATE_V2__ || null;
              if (state && typeof state === 'object') {
                var addCand = function (o, tag) {
                  if (!o || typeof o !== 'object' || preCands.length >= 30) return;
                  preCands.push({ o: o, tag: tag });
                };
                addCand(state.simpleProductForDetailPage, 'simpleProductForDetailPage');
                addCand(state.product, 'product');
                addCand(state.productDetail, 'productDetail');
                addCand(state.productDetailPage, 'productDetailPage');
                addCand(state.simpleProduct, 'simpleProduct');
                addCand(state.page && state.page.product, 'page.product');
                addCand(state.channel && state.channel.product, 'channel.product');
                addCand(state.channel && state.channel.productInfo, 'channel.productInfo');
                var hasPriceKey = function (o) {
                  for (var pki = 0; pki < PRICE_KEYS.length; pki++) {
                    var pv = o[PRICE_KEYS[pki]];
                    if (typeof pv === 'number') return true;
                    if (typeof pv === 'string' && /[0-9]/.test(pv)) return true;
                  }
                  return false;
                };
                // 깊은 탐색은 가격 키를 가진 객체만 모읍니다(추천 상품 오인은 아래 상품 번호 조건이 걸러 냅니다).
                var walkState = function (node, depth, tag) {
                  if (!node || typeof node !== 'object' || depth > 4 || preCands.length >= 30) return;
                  if (Object.prototype.toString.call(node) === '[object Array]') {
                    for (var ai = 0; ai < node.length && ai < 5; ai++) walkState(node[ai], depth + 1, tag + '[' + ai + ']');
                    return;
                  }
                  if (hasPriceKey(node)) addCand(node, tag);
                  for (var k in node) {
                    if (!Object.prototype.hasOwnProperty.call(node, k)) continue;
                    walkState(node[k], depth + 1, tag + '.' + k);
                  }
                };
                walkState(state, 0, 'state');
              }
            } catch (e) {}
            function idMatches(o) {
              var want = String(out.product_id || '');
              if (!want) return false;
              var keys = ['id', 'productId', 'productNo', 'channelProductNo', 'shopProductNo'];
              for (var ii = 0; ii < keys.length; ii++) {
                var v = o[keys[ii]];
                if (v != null && String(v) === want) return true;
              }
              return false;
            }
            var bestPs = null;
            for (var ci = 0; ci < preCands.length; ci++) {
              var cand = preCands[ci].o;
              var knownRoot = /^(simpleProductForDetailPage|product|productDetail|productDetailPage|simpleProduct|page\.product|channel\.product)/.test(preCands[ci].tag);
              var sameId = idMatches(cand);
              if (!knownRoot && !sameId) continue;
              var cprice = null;
              for (var cpi = 0; cpi < PRICE_KEYS.length && cprice === null; cpi++) cprice = num(cand[PRICE_KEYS[cpi]]);
              if (cprice === null) continue;
              var cname = norm(cand.dispName || cand.productName || cand.name || '');
              var cscore = 0;
              if (preCands[ci].tag.indexOf('simpleProductForDetailPage') === 0) cscore += 50;
              if (cand.dispDiscountedSalePrice != null) cscore += 30;
              if (sameId) cscore += 60;
              if (cname) cscore += 10;
              if (typeof cand.stockQuantity === 'number') cscore += 5;
              if (!bestPs || cscore > bestPs.score) bestPs = { o: cand, tag: preCands[ci].tag, price: cprice, score: cscore };
            }
            if (bestPs) {
              ps = bestPs.o;
              name = norm(ps.dispName || ps.name || ps.productName || '');
              price = bestPs.price;
              listPrice = null;
              for (var lpi = 0; lpi < LIST_PRICE_KEYS.length && listPrice === null; lpi++) listPrice = num(ps[LIST_PRICE_KEYS[lpi]]);
              if (ps.benefitsView && ps.benefitsView.discountedRatio) rate = String(ps.benefitsView.discountedRatio) + '%';
              if (typeof ps.stockQuantity === 'number') stock = ps.stockQuantity;
              try {
                if (ps.representImage && ps.representImage.url) image = String(ps.representImage.url);
              } catch (e) {}
              seller = norm(ps.channelName || ps.sellerName || '');
              try { if (!seller && ps.channel && ps.channel.name) seller = norm(ps.channel.name); } catch (e) {}
              if (ps.dispSoldOut === true || ps.soldOut === true) soldOut = true;
              if (typeof ps.dispStockQuantity === 'number' && ps.dispStockQuantity === 0) stock = 0;
              if (name || price) source = 'preloaded_state';
              out.preloaded_path = bestPs.tag;
            }

            // 2) JSON-LD (schema.org Product)
            function findProduct(node, depth) {
              if (!node || typeof node !== 'object' || depth > 6) return null;
              if (Object.prototype.toString.call(node) === '[object Array]') {
                for (var i = 0; i < node.length; i++) {
                  var r = findProduct(node[i], depth + 1);
                  if (r) return r;
                }
                return null;
              }
              var types = node['@type'];
              var isProduct = (typeof types === 'string' && types === 'Product');
              if (Object.prototype.toString.call(types) === '[object Array]') {
                for (var t = 0; t < types.length; t++) { if (types[t] === 'Product') isProduct = true; }
              }
              if (!isProduct) {
                if (node['@graph']) return findProduct(node['@graph'], depth + 1);
                return null;
              }
              var offer = node.offers;
              if (Object.prototype.toString.call(offer) === '[object Array]') offer = offer.length ? offer[0] : null;
              var pv = null, avail = null, sv = '';
              if (offer) {
                pv = num(offer.price) || num(offer.lowPrice) || num(offer.highPrice);
                avail = offer.availability ? String(offer.availability) : null;
                if (offer.seller) sv = (typeof offer.seller === 'string') ? offer.seller : norm(offer.seller.name || '');
              }
              if (!pv) pv = num(node.price);
              var img = node.image;
              if (Object.prototype.toString.call(img) === '[object Array]') img = img[0];
              if (img && typeof img === 'object') img = img.url || '';
              return { name: node.name || '', price: pv, availability: avail, seller: sv, image: img ? String(img) : '' };
            }
            if (!name || !price || soldOut === null || !seller) {
              var blocks = document.querySelectorAll('script[type="application/ld+json"]');
              for (var bi = 0; bi < blocks.length && bi < 6; bi++) {
                var data = null;
                try { data = JSON.parse(blocks[bi].textContent || ''); } catch (e) { continue; }
                var found = findProduct(data, 0);
                if (!found) continue;
                if (!name && found.name) name = norm(found.name);
                if (!price && found.price) price = found.price;
                if (soldOut === null && found.availability) soldOut = /OutOfStock|SoldOut|Discontinued/i.test(found.availability);
                if (!seller && found.seller) seller = norm(found.seller);
                if (!image && found.image) image = found.image;
                if (!source) source = 'json_ld';
              }
            }

            // 3) meta 태그
            if (!name) {
              name = meta('og:title');
              if (!name) name = norm(document.title).replace(/\s*:\s*[^:]*$/, '');
            }
            if (!price) price = num(meta('product:price:amount')) || num(meta('og:price:amount'));
            if (!image) image = meta('og:image');
            if (!seller) seller = meta('product:brand') || meta('og:brand');
            if (soldOut === null) {
              var av = meta('product:availability') || meta('og:availability');
              if (av) soldOut = /out\s*of\s*stock|sold\s*out|discontinu/i.test(av);
            }

            // 4) 화면 글자 폴백 — 모바일 React 는 클래스명이 난독화되어 있어 '원' 글자 기준으로 찾습니다.
            //    취소선·del·origin 클래스는 "할인 전 원가"로만 쓰고, 100g당 단가·배송비·적립은 버립니다.
            var bodyText = String(document.body.innerText || document.body.textContent || '');
            var headText = bodyText.substring(0, 3000);
            var inStrike = function (el) {
              var p = el;
              for (var i = 0; i < 7 && p; i++) {
                var tg = String(p.tagName || '').toUpperCase();
                if (tg === 'DEL' || tg === 'S') return true;
                var scls = String(p.className || '');
                if (/origin|Origin|before|Before|strike|Strike|line[-_]?through|crossed|normalPrice|consumer/i.test(scls)) return true;
                var st = '';
                try { st = String((p.getAttribute && p.getAttribute('style')) || ''); } catch (e) {}
                if (/line-through/i.test(st)) return true;
                p = p.parentElement;
              }
              return false;
            };
            var leadOk = function (lead) {
              var l = String(lead || '');
              if (/(당|개당)\s*$/.test(l)) return false;
              if (/[0-9]\s*(g|kg|ml|l|개|매|입|장|팩|봉)\s*당\s*$/.test(l)) return false;
              if (/(배송비|적립|포인트|쿠폰|할부|개월|무이자|리뷰|사은품|원가|정가|소비자가|정상가)/.test(l)) return false;
              return true;
            };
            var priceFrom = function (el) {
              var own = norm(el.innerText || el.textContent || '');
              var src = own;
              var list = moneyList(own);
              if (!list.length) {
                var p = el.parentElement;
                if (!p) return null;
                src = norm(p.innerText || p.textContent || '');
                if (!src || src.length > 60) return null;
                list = moneyList(src);
                if (list.length !== 1) return null;
              }
              if (!list.length) return null;
              for (var i = 0; i < list.length; i++) {
                var a = list[i];
                if (!a.value) continue;
                var lead = src.substring(Math.max(0, a.index - 18), a.index);
                if (!leadOk(lead)) continue;
                return a.value;
              }
              return null;
            };
            var domPrice = function () {
              var origin = null;
              var strikeEls = document.querySelectorAll('del, s, [class*="origin"], [class*="Origin"], [class*="before"], [class*="Before"], [class*="strike"], [style*="line-through"]');
              for (var si = 0; si < strikeEls.length && si < 24; si++) {
                var sl = moneyList(strikeEls[si].textContent || '');
                for (var sj = 0; sj < sl.length; sj++) {
                  if (sl[sj].value) { if (origin === null) origin = sl[sj].value; break; }
                }
              }
              var found = [];
              var els = document.querySelectorAll('[class*="price"], [class*="Price"], [class*="amount"], [class*="Amount"], strong, em, b, span');
              var limit = els.length < 4000 ? els.length : 4000;
              for (var i = 0; i < limit; i++) {
                var el = els[i];
                if (!el || !el.tagName) continue;
                var t = norm(el.innerText || el.textContent || '');
                if (!t || t.length > 40) continue;
                if (!/[0-9]/.test(t)) continue;
                var cls = String(el.className || '');
                if (/(origin|Origin|before|Before|strike|Strike|normal|consumer|delivery|shipping|installment|point|coupon|reward|unit|benefit|review)/.test(cls)) continue;
                var v = priceFrom(el);
                if (!v) continue;
                if (inStrike(el)) { if (origin === null) origin = v; continue; }
                var pt = String(el.tagName || '').toUpperCase();
                var sc = 0;
                if (/sale|Sale|discount|Discount|final|Final|lowest|Lowest|price|Price/.test(cls)) sc += 30;
                if (pt === 'STRONG' || pt === 'EM' || pt === 'B') sc += 16;
                var pcls = String((el.parentElement && el.parentElement.className) || '');
                if (/price|Price|amount|Amount/.test(pcls)) sc += 10;
                sc -= Math.min(i, 60) / 10;
                found.push({ value: v, score: sc, text: t.slice(0, 28), tag: pt, cls: cls.slice(0, 36) });
              }
              if (!found.length) return null;
              found.sort(function (a, b) { return b.score - a.score; });
              var best = found[0];
              var trace = [];
              for (var fi = 0; fi < found.length && fi < 3; fi++) trace.push(found[fi]);
              return { price: best.value, list_price: (origin !== null && origin > best.value ? origin : null), trace: trace };
            };
            if (price === null) {
              var domFound = domPrice();
              if (domFound) {
                price = domFound.price;
                if (listPrice === null && domFound.list_price) listPrice = domFound.list_price;
                source = 'dom_mobile';
                out.price_dom = domFound.trace;
              }
            }
            if (!name) {
              var h1 = document.querySelector('h2') || document.querySelector('h3');
              if (h1) name = norm(h1.textContent);
            }
            if (!rate) {
              var rm = headText.match(/([0-9]{1,3})\s*%/);
              if (rm) rate = rm[1] + '%';
            }
            if (stock === null) {
              var stM = headText.match(/재고\s*([0-9,]+)\s*개/);
              if (stM) stock = parseInt(stM[1].replace(/,/g, ''), 10);
            }
            if (soldOut === null) {
              var buyEls = document.querySelectorAll('[class*="soldout"], [class*="sold_out"], [class*="btn_buy"], [class*="buy_btn"]');
              for (var si = 0; si < buyEls.length && si < 10; si++) {
                var bt = norm(buyEls[si].textContent || '');
                if (/품절|판매\s*중지|판매\s*종료|구매\s*불가/.test(bt)) { soldOut = true; break; }
              }
            }
            if (soldOut === null) {
              var noSoldSoon = headText.replace(/품절\s*임박/g, '');
              if (/일시\s*품절|판매\s*중지|판매\s*종료|품절된\s*상품|현재\s*품절/.test(noSoldSoon)) soldOut = true;
            }
            if (soldOut === null && stock !== null) soldOut = (stock <= 0);
            if (soldOut === null) soldOut = false;

            // 배송비
            var shipM = bodyText.match(/배송비\s*([0-9][0-9,]*)\s*원/);
            if (shipM) { shipping = '배송비 ' + shipM[1] + '원'; shippingFee = parseInt(shipM[1].replace(/,/g, ''), 10); }
            else if (bodyText.indexOf('무료배송') >= 0) { shipping = '무료배송'; shippingFee = 0; }

            // 옵션 (셀렉트/목록/role=option) — 모바일은 클래스명이 난독화되어 select/role 까지 넓게 봅니다.
            // v2.7: `[class*=option]` 안에 스마트에디터/뷰어 설정 버튼(설정·글자 크기·배경색·글꼴·나눔고딕)이
            //       섞이던 문제를 고쳤습니다. 뷰어/에디터 영역 안의 요소와 뷰어 제어 텍스트는 옵션이 아닙니다.
            var VIEWER_TEXT = /^(설정|글자\s*크기|배경\s*색|배경색|글\s*꼴|글꼴|나눔\s*고딕|나눔고딕|화면\s*크기|확대|축소|원래\s*크기|다크\s*모드|밝게|어둡게)$/;
            var viewerSkipped = 0;
            function inViewer(el) {
              var p = el;
              for (var vi = 0; vi < 8 && p; vi++) {
                var vcls = String(p.className || '');
                var vid = String(p.id || '');
                if (/se-viewer|se_component|smart_?editor|smarteditor|viewer|editor/i.test(vcls + ' ' + vid)) return true;
                p = p.parentElement;
              }
              return false;
            }
            var opts = [];
            var optEls = document.querySelectorAll('select option, [role="option"], li[class*="option"] a, li[class*="option"] button, a[class*="option"], button[class*="option"], [class*="option"] button, [class*="Option"] button, [class*="option"] li, [class*="Option"] li');
            for (var oi = 0; oi < optEls.length && oi < 40; oi++) {
              var ot = norm(optEls[oi].textContent || '');
              if (!ot || ot.length > 60) continue;
              if (VIEWER_TEXT.test(ot)) { viewerSkipped++; continue; }
              if (inViewer(optEls[oi])) { viewerSkipped++; continue; }
              if (/^(선택|옵션\s*선택|옵션을\s*선택|옵션\s*추가)/.test(ot)) continue;
              if (/^[0-9][0-9,]*\s*원$/.test(ot)) continue;
              var ocls = String(optEls[oi].className || '');
              var dup = false;
              for (var od = 0; od < opts.length; od++) { if (opts[od].name === ot) dup = true; }
              if (dup) continue;
              opts.push({ name: ot, sold_out: (optEls[oi].disabled === true || /disabled|soldout|품절/i.test(ocls)) });
            }
            out.options = opts;
            out.options_viewer_skipped = viewerSkipped;

            // 장바구니 버튼 존재 여부 (NAVER_ADD_BUTTON_JS 가 만든 탐색기)
            var foundBtn = null;
            try { foundBtn = window.__nbCart ? window.__nbCart.find() : null; } catch (e) {}
            out.has_cart_button = !!foundBtn;
            out.cart_button_text = foundBtn ? foundBtn.label : '';
            out.login_required = (href.indexOf('nid.naver.com') >= 0);
            out.blocked = /일시적으로 접속이 제한|비정상적인 접근/.test(bodyText);

            if (listPrice != null && price != null && listPrice <= price) listPrice = null;
            if (!rate && listPrice != null && price != null && listPrice > price) {
              rate = Math.round((listPrice - price) * 100 / listPrice) + '%';
            }

            out.name = name;
            out.price = price;
            out.list_price = listPrice;
            out.discount_rate = rate;
            out.sold_out = soldOut;
            out.stock = stock;
            out.image = image;
            out.seller = seller;
            out.store_name = out.store;
            out.shipping = shipping;
            out.shipping_fee = shippingFee;
            out.price_source = source;
            // 성인(연령) 확인 화면 — 주류 같은 상품은 네이버가 본인확인을 먼저 요구합니다.
            // 가격을 하나도 읽지 못했는데 본인확인/성인인증 문구가 있으면 그 화면으로 판정합니다.
            out.adult_check = /(본인\s*확인|성인\s*인증|연령\s*확인)/.test(headText);
            if (out.adult_check && price === null) {
              out.ok = false;
              out.stage = 'adult_verification_required';
              out.name = '';
              out.error = '네이버 성인(연령) 확인 화면입니다. 앱 화면에서 한 번 확인한 뒤 다시 시도해 주세요.';
            } else if (!name && !price) {
              out.ok = false;
              out.stage = 'parse_failed';
              out.error = '네이버 상품 정보를 읽지 못했습니다(상품이 삭제되었거나 화면 구조가 바뀌었을 수 있습니다).';
            }
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, type: 'naver_product', site: 'naver', error: String(e) });
          }
        })()
    """.trimIndent()

    /** 클릭 전 스냅샷: 담기 요청 훅(XHR/fetch) 설치 + 장바구니 배지·문구 기록 */
    private val NAVER_CART_STATE_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            try {
              if (!window.__nbHook) {
                var rec = { adds: [], last: null };
                window.__nbHook = rec;
                var note = function (method, url, status, body) {
                  try {
                    var u = String(url || '');
                    if (u.toLowerCase().indexOf('cart') < 0) return;
                    var m = String(method || 'GET').toUpperCase();
                    if (m === 'GET' || m === 'HEAD') return;
                    var b = String(body || '').slice(0, 600);
                    var failed = /"(rCode|resultCode|code|status)"\s*:\s*"?-/.test(b) ||
                      /"success"\s*:\s*false|"ok"\s*:\s*false|품절|옵션을?\s*선택/i.test(b);
                    var item = { method: m, url: u.slice(0, 180), status: parseInt(status, 10) || 0,
                                 ok: (status >= 200 && status < 400 && !failed), msg: b.slice(0, 200), at: Date.now() };
                    rec.adds.push(item);
                    rec.last = item;
                    if (rec.adds.length > 8) rec.adds.shift();
                  } catch (e) {}
                };
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
                  var XO = window.XMLHttpRequest.prototype.open;
                  var XS = window.XMLHttpRequest.prototype.send;
                  window.XMLHttpRequest.prototype.open = function (mth, url) {
                    try { this.__nbUrl = url; this.__nbMethod = mth; } catch (e) {}
                    return XO.apply(this, arguments);
                  };
                  window.XMLHttpRequest.prototype.send = function () {
                    var xhr = this;
                    try {
                      xhr.addEventListener('loadend', function () {
                        try {
                          var txt = '';
                          try { txt = xhr.responseText || ''; } catch (e) {}
                          note(xhr.__nbMethod, xhr.__nbUrl, xhr.status, txt);
                        } catch (e) {}
                      });
                    } catch (e) {}
                    return XS.apply(this, arguments);
                  };
                }
                if (window.fetch) {
                  var of = window.fetch;
                  window.fetch = function (input, init) {
                    var u = '', mth = 'GET';
                    try {
                      u = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                      mth = (init && init.method) ? init.method : ((input && input.method) ? input.method : 'GET');
                    } catch (e) {}
                    return of.apply(this, arguments).then(function (res) {
                      try {
                        if (String(u).toLowerCase().indexOf('cart') >= 0) {
                          var clone = res.clone();
                          clone.text().then(function (t) { note(mth, u, res.status, t); }).catch(function () {});
                        }
                      } catch (e) {}
                      return res;
                    });
                  };
                }
              } else {
                try { window.__nbHook.adds = []; window.__nbHook.last = null; } catch (e2) {}
              }
            } catch (e) {}

            function digits(s) {
              var m = String(s == null ? '' : s).replace(/[^0-9]/g, '');
              if (!m) return null;
              var v = parseInt(m, 10);
              return (v >= 0 && v <= 999) ? v : null;
            }
            function readCartCount() {
              var sels = ['[class*="cart-count"]', '[class*="cartCount"]', '[class*="CartCount"]', '[class*="cart_count"]'];
              for (var i = 0; i < sels.length; i++) {
                var els = document.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 6; j++) {
                  var v = digits(els[j].textContent);
                  if (v !== null) return { count: v, source: sels[i] };
                }
              }
              var links = document.querySelectorAll('a[href*="cart"], a[aria-label*="장바구니"]');
              for (var k = 0; k < links.length && k < 12; k++) {
                var t = norm(links[k].textContent);
                var mm = t.match(/([0-9]{1,3})\s*$/);
                if (mm) return { count: parseInt(mm[1], 10), source: 'link_text' };
                var av = links[k].getAttribute ? links[k].getAttribute('data-count') : null;
                if (av && /[0-9]/.test(av)) return { count: parseInt(av.replace(/[^0-9]/g, ''), 10), source: 'attr' };
              }
              return { count: null, source: '' };
            }
            function bodyText() {
              if (!document.body) return '';
              return String(document.body.innerText || document.body.textContent || '');
            }
            var CONFIRM = ['장바구니에 담았습니다', '장바구니에 상품을 담았습니다', '장바구니에 담겼습니다',
              '장바구니에 추가되었습니다', '장바구니에 추가했습니다', '이미 담긴 상품', '이미 장바구니에 담은 상품', '장바구니로 이동'];
            var OPTION = ['옵션을 선택', '옵션 선택', '필수 옵션', '옵션을 먼저 선택', '구매 옵션'];
            var text = bodyText();
            var flags = { confirm: {}, option: {} };
            for (var c = 0; c < CONFIRM.length; c++) flags.confirm[CONFIRM[c]] = text.indexOf(CONFIRM[c]) >= 0;
            for (var o = 0; o < OPTION.length; o++) flags.option[OPTION[o]] = text.indexOf(OPTION[o]) >= 0;

            var cart = readCartCount();
            window.__nbPre = { at: Date.now(), url: location.href, cart: cart, flags: flags };
            return JSON.stringify({ ok: true, cart_count: cart.count, cart_count_source: cart.source,
              flags: flags, hooked: !!window.__nbHook });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** 장바구니 버튼 클릭 (v2.6: 실패할 때 `구매하기` 후보·헤더/블라인드 제외 근거를 같이 반환) */
    private val NAVER_CART_CLICK_JS = """
        (function () {
          try {
            var H = window.__nbCart;
            if (!H) return JSON.stringify({ ok: false, clicked: false, error: 'cart_helper_missing' });
            var found = H.find();
            if (!found) {
              var debug = null;
              try { debug = H.diag(); } catch (e) {}
              var buy = null;
              try { buy = H.findBuyButton ? H.findBuyButton() : null; } catch (e) {}
              return JSON.stringify({ ok: true, clicked: false, error: 'cart_button_not_found',
                reason: 'no_add_button', debug: debug,
                buy_candidate: buy ? { tag: buy.tag, label: buy.label, score: buy.score } : null,
                from_url: String(location.href || ''),
                note: '바로구매·N pay·결제 버튼은 절대 누르지 않습니다.' });
            }
            var best = found.el;
            var label = found.label;
            var href = H.hrefOf(best);
            try { if (best.setAttribute) best.setAttribute('data-nb-main', '1'); } catch (e) {}
            try { if (best.scrollIntoView) best.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = false;
            var dispatched = [];
            function fire(el, type) {
              try {
                el.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window }));
                dispatched.push(type);
              } catch (e) {}
            }
            var tag = String(best.tagName || '').toUpperCase();
            if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
              fire(best, 'pointerdown'); fire(best, 'mousedown');
              fire(best, 'pointerup'); fire(best, 'mouseup');
            }
            try { best.click(); clicked = true; } catch (e) {}
            if (!clicked) {
              fire(best, 'click');
              clicked = dispatched.indexOf('click') >= 0;
            }
            return JSON.stringify({ ok: true, clicked: clicked, selector: H.inBuyBar(best) ? 'text:buy_bar' : 'text:cart',
              label: label, href: href, score: found.score, tag: tag,
              in_buy_bar: H.inBuyBar(best), in_header: H.inHeader(best), cart_view_link: H.isCartViewHref(href),
              dispatched: dispatched, candidates: found.candidates || [], from_url: String(location.href || '') });
          } catch (e) {
            return JSON.stringify({ ok: false, clicked: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * v2.6: 담기 버튼이 없을 때 `구매하기` 를 눌러 옵션/수량 바텀시트를 엽니다.
     *  · `바로구매`·`N pay`·`결제` 는 절대 누르지 않습니다(결제 금지). 구매하기만 눌러 시트를 여는 단계입니다.
     *  · 시트 안의 `장바구니` 는 이어서 Kotlin 이 `NAVER_CART_CLICK_JS` 로 다시 찾습니다.
     */
    private val NAVER_BUY_SHEET_JS = """
        (function () {
          try {
            var H = window.__nbCart;
            if (!H) return JSON.stringify({ ok: false, opened: false, error: 'cart_helper_missing' });
            if (H.find()) return JSON.stringify({ ok: true, opened: false, cart_ready: true });
            var buy = H.findBuyButton ? H.findBuyButton() : null;
            if (!buy) {
              var debug = null;
              try { debug = H.diag(); } catch (e) {}
              return JSON.stringify({ ok: true, opened: false, error: 'no_buy_button', debug: debug });
            }
            var el = buy.el;
            try { if (el.setAttribute) el.setAttribute('data-nb-buy', '1'); } catch (e) {}
            try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center' }); } catch (e) {}
            var tag = String(el.tagName || '').toUpperCase();
            function fire(t) {
              try { el.dispatchEvent(new MouseEvent(t, { bubbles: true, cancelable: true, view: window })); } catch (e) {}
            }
            if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
              fire('pointerdown'); fire('mousedown'); fire('pointerup'); fire('mouseup');
            }
            var opened = false;
            try { el.click(); opened = true; } catch (e) {}
            if (!opened) { fire('click'); opened = true; }
            return JSON.stringify({ ok: true, opened: opened, buy_label: buy.label, buy_tag: buy.tag,
              buy_score: buy.score, from_url: String(location.href || '') });
          } catch (e) {
            return JSON.stringify({ ok: false, opened: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** 옵션/확인 레이어의 담기 버튼 한 번 더 (주 버튼은 data-nb-main 으로 제외) */
    private val NAVER_CART_CONFIRM_CLICK_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) return false;
                var st = window.getComputedStyle(el);
                if (!st) return true;
                if (st.visibility === 'hidden' || st.display === 'none') return false;
                if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                return true;
              } catch (e) { return true; }
            }
            function inLayer(el) {
              var p = el;
              for (var i = 0; i < 8 && p; i++) {
                var cls = String(p.className || '');
                var role = '';
                try { role = p.getAttribute ? (p.getAttribute('role') || '') : ''; } catch (e) {}
                if (/dialog|modal|layer|popup|sheet|drawer|bottom/i.test(cls + ' ' + role)) return true;
                p = p.parentElement;
              }
              return false;
            }
            var all = document.querySelectorAll('button, a, [role="button"], div, span');
            var target = null, label = '';
            for (var i = 0; i < all.length && i < 4000; i++) {
              var el = all[i];
              if (!visible(el)) continue;
              if (el.disabled === true) continue;
              try { if (el.getAttribute && el.getAttribute('data-nb-main') === '1') continue; } catch (e) {}
              var t = norm(el.innerText || el.textContent || '');
              if (!t || t.length > 16) continue;
              if (!/^장바구니\s*(담기|추가|넣기)$/.test(t) && !/^장바구니에\s*담기$/.test(t)) continue;
              if (t.indexOf('바로') >= 0) continue;
              if (!inLayer(el)) continue;
              var h = '';
              try { h = String((el.getAttribute && el.getAttribute('href')) || ''); } catch (e) {}
              if (/\/cart(\?|$|\/)/.test(h) && h.indexOf('/cart/add') < 0) continue;
              var kids = 0;
              try {
                for (var q = 0; q < el.childNodes.length; q++) { if (el.childNodes[q] && el.childNodes[q].nodeType === 1) kids++; }
              } catch (e) {}
              if (kids === 0) { target = el; label = t; break; }
              if (!target) { target = el; label = t; }
            }
            if (!target) return JSON.stringify({ ok: true, clicked: false });
            try { target.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = false;
            var tag = String(target.tagName || '').toUpperCase();
            function fire(el, type) {
              try { el.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window })); return true; } catch (e) { return false; }
            }
            if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
              fire(target, 'pointerdown'); fire(target, 'mousedown'); fire(target, 'pointerup'); fire(target, 'mouseup');
            }
            try { target.click(); clicked = true; } catch (e) {}
            if (!clicked) clicked = fire(target, 'click');
            return JSON.stringify({ ok: true, clicked: clicked, label: label });
          } catch (e) {
            return JSON.stringify({ ok: false, clicked: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** 담기 판정: 담기 API 응답 · 배지 증가 · 새로 뜬 확인 문구 · 장바구니 페이지 · 옵션 필요 · 로그인 필요 */
    private val NAVER_CART_VERIFY_JS = """
        (function () {
          try {
            var before = __BEFORE__;
            var out = { confirmed: false, added_signals: [], needs_option: false, option_evidence: '',
                        login_required: false, message: '', cart_count: null,
                        cart_count_before: (before >= 0 ? before : null),
                        hook_adds: 0, hook_add_ok: false, confirm_text: '', on_cart_page: false };
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function digits(s) {
              var m = String(s == null ? '' : s).replace(/[^0-9]/g, '');
              if (!m) return null;
              var v = parseInt(m, 10);
              return (v >= 0 && v <= 999) ? v : null;
            }
            function readCartCount() {
              var sels = ['[class*="cart-count"]', '[class*="cartCount"]', '[class*="CartCount"]', '[class*="cart_count"]'];
              for (var i = 0; i < sels.length; i++) {
                var els = document.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 6; j++) {
                  var v = digits(els[j].textContent);
                  if (v !== null) return v;
                }
              }
              var links = document.querySelectorAll('a[href*="cart"]');
              for (var k = 0; k < links.length && k < 12; k++) {
                var t = norm(links[k].textContent);
                var mm = t.match(/([0-9]{1,3})\s*$/);
                if (mm) return parseInt(mm[1], 10);
              }
              return null;
            }
            var href = String(location.href || '');
            var text = document.body ? String(document.body.innerText || document.body.textContent || '') : '';

            // 1) 담기 API 응답
            var hook = window.__nbHook;
            if (hook && hook.adds) {
              out.hook_adds = hook.adds.length;
              for (var i = 0; i < hook.adds.length; i++) {
                if (hook.adds[i] && hook.adds[i].ok) { out.hook_add_ok = true; out.added_signals.push('cart_api_ok'); break; }
              }
            }
            // 2) 배지 숫자 증가
            var now = readCartCount();
            out.cart_count = now;
            if (now !== null && before >= 0 && now > before) { out.confirmed = true; out.added_signals.push('badge_up'); }
            // 3) 클릭 전에는 없던 확인 문구
            var pre = window.__nbPre || null;
            var CONFIRM = ['장바구니에 담았습니다', '장바구니에 상품을 담았습니다', '장바구니에 담겼습니다',
              '장바구니에 추가되었습니다', '장바구니에 추가했습니다', '이미 담긴 상품', '이미 장바구니에 담은 상품', '장바구니로 이동'];
            for (var c = 0; c < CONFIRM.length; c++) {
              var phrase = CONFIRM[c];
              if (text.indexOf(phrase) < 0) continue;
              var had = pre && pre.flags && pre.flags.confirm && pre.flags.confirm[phrase];
              if (had) continue;
              out.confirm_text = phrase;
              out.confirmed = true;
              out.added_signals.push('confirm_text');
              break;
            }
            // 4) 장바구니 페이지로 이동
            if (/\/cart/.test(href) && /(shopping|pay)\.naver\.com/.test(href)) {
              out.on_cart_page = true;
              out.added_signals.push('cart_page');
            }
            // 5) 옵션 선택 필요 (클릭 전에는 없던 안내)
            var OPTION = ['옵션을 선택', '옵션 선택', '필수 옵션', '옵션을 먼저 선택', '구매 옵션'];
            for (var o = 0; o < OPTION.length; o++) {
              var op = OPTION[o];
              if (text.indexOf(op) < 0) continue;
              var opHad = pre && pre.flags && pre.flags.option && pre.flags.option[op];
              if (opHad) continue;
              out.needs_option = true;
              out.option_evidence = op;
              break;
            }
            // 6) 로그인 필요
            if (href.indexOf('nid.naver.com') >= 0 && href.indexOf('login') >= 0) out.login_required = true;
            if (!out.confirmed && text.indexOf('네이버 로그인이 필요') >= 0) out.login_required = true;

            // 7) API 성공은 옵션 안내가 없을 때만 담김으로 인정
            if (out.hook_add_ok && !out.needs_option && !out.login_required) {
              out.confirmed = true;
              if (out.added_signals.indexOf('cart_api_ok') < 0) out.added_signals.push('cart_api_ok');
            }

            if (out.confirmed) out.message = out.confirm_text || '장바구니에 담았습니다';
            else if (out.needs_option) out.message = '옵션을 선택해야 담을 수 있습니다.';
            else if (out.login_required) out.message = '네이버 로그인이 필요합니다.';
            else out.message = '담김을 확인하지 못했습니다.';
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ confirmed: false, login_required: false, message: String(e), error: String(e) });
          }
        })()
    """.trimIndent()
}

/**
 * v2.5 — 네이버 로그인/쿠키 상태.
 *
 * 쿠키 **이름만** 확인합니다(값은 읽지 않음). 네이버 로그인은 앱 화면에서 사용자가 한 번 직접 합니다.
 * 결과는 `BridgeState` 에도 남겨 앱 화면 상단에 표시합니다.
 */
object NaverAuth {

    private const val TAG = "NaverAuth"

    /** 로그인 판단에 쓰는 쿠키 이름 */
    val LOGIN_COOKIE_NAMES = NaverWebEngine.LOGIN_COOKIE_NAMES

    val COOKIE_HOSTS = NaverWebEngine.COOKIE_HOSTS

    private fun cookieNames(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').mapNotNull { part ->
            val name = part.substringBefore('=').trim()
            if (name.isEmpty()) null else name
        }
    }

    /** 호스트별로 발견된 로그인 쿠키 이름 (NID_AUT / NID_SES) */
    fun loginCookies(): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        val cm = CookieManager.getInstance()
        for (host in COOKIE_HOSTS) {
            try {
                val names = cookieNames(cm.getCookie("https://" + host + "/"))
                val hit = LOGIN_COOKIE_NAMES.filter { names.contains(it) }
                if (hit.isNotEmpty()) out[host] = hit
            } catch (t: Throwable) {
                Log.w(TAG, "쿠키 읽기 실패(" + host + "): " + t.message)
            }
        }
        return out
    }

    /** 네이버 관련 호스트의 쿠키 개수(이름은 노출하지 않음) */
    fun cookieCount(): Int {
        val cm = CookieManager.getInstance()
        var total = 0
        for (host in COOKIE_HOSTS) {
            total += try {
                cookieNames(cm.getCookie("https://" + host + "/")).size
            } catch (t: Throwable) {
                0
            }
        }
        return total
    }

    /** 로그인 판정: NID_AUT·NID_SES 가 하나라도 있으면 로그인 상태로 봅니다. */
    fun loggedIn(): Boolean = loginCookies().values.flatten().isNotEmpty()

    /**
     * 로그인·쿠키 상태 JSON. UI·큐(`naver_login_status`)·`/health` 가 같은 모양을 씁니다.
     */
    fun status(): JSONObject {
        val found = loginCookies()
        val count = cookieCount()
        val logged = found.values.flatten().isNotEmpty()
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "naver_login_status")
        out.put("site", NaverWebEngine.SITE)
        out.put("mode", "status")
        out.put("logged_in", logged)
        out.put("cookie_names", JSONArray(LOGIN_COOKIE_NAMES))
        out.put("hosts", JSONArray(COOKIE_HOSTS))
        val foundJson = JSONObject()
        for ((host, names) in found) foundJson.put(host, JSONArray(names))
        out.put("found", foundJson)
        out.put("cookie_count", count)
        out.put("login_url", NaverWebEngine.LOGIN_URL)
        out.put("cart_url", NaverWebEngine.CART_URL)
        out.put("checked_at", System.currentTimeMillis())
        out.put("message", if (logged) {
            "네이버 로그인됨 · 쿠키 " + count + "개 (" + found.keys.joinToString(", ") + ")"
        } else {
            "네이버 로그인 안 됨 · 앱 화면의 '네이버 로그인'을 눌러 한 번 로그인해 주세요"
        })

        BridgeState.naverLogin = logged
        BridgeState.naverCookieCount = count
        BridgeState.naverLoginCheckedAt = System.currentTimeMillis()
        BridgeState.log("네이버 상태: " + out.optString("message"))
        return out
    }
}
