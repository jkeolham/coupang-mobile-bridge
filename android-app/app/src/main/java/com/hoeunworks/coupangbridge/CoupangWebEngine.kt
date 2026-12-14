package com.hoeunworks.coupangbridge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 실제 Android WebView 를 조종해 쿠팡 검색 / 상품 상세 / 장바구니 담기를 수행합니다.
 *
 * · 페이지 로드는 반드시 메인 스레드에서 합니다. 이 클래스의 공개 메서드는 서버 작업 스레드에서
 *   호출되고, 내부에서 메인 스레드에 일을 넘긴 뒤 결과를 기다립니다(블로킹).
 * · 한 번에 한 작업만 돌도록 ReentrantLock 으로 직렬화합니다.
 * · 쿠팡 DOM 은 예고 없이 바뀝니다. 파싱 스크립트는 여러 셀렉터를 순서대로 시도하고,
 *   실패하면 가능한 한 원인(차단/미발견/타임아웃)을 결과에 담아 돌려줍니다.
 */
class CoupangWebEngine(private val webView: WebView) {

    /**
     * v2.4: 메인 프레임 로드 실패 한 건(에러 코드·설명·URL·발생 시각).
     * `onReceivedError(isForMainFrame=true)` 에서 기록하고, 새 페이지 로드를 시작할 때 지웁니다.
     */
    data class PageError(val code: Int, val description: String, val url: String, val at: Long) {
        fun oneLine(): String {
            val desc = description.ifBlank { "알 수 없는 오류" }
            return desc + " (code " + code + (if (url.isNotBlank()) ", " + url else "") + ")"
        }
    }

    companion object {
        private const val TAG = "CoupangWebEngine"

        const val HOME_URL = "https://m.coupang.com/"
        const val CART_URL = "https://cart.coupang.com/cart.pkg.wkrzy"
        const val SEARCH_URL_PREFIX = "https://m.coupang.com/nm/search?q="
        const val PRODUCT_URL_PREFIX = "https://m.coupang.com/vp/products/"

        /**
         * v2.8: 쿠팡이 같은 WebView 에 대해 `m.coupang.com` 요청까지 **데스크톱(www)** 으로 넘기고
         * 상품 딥링크는 홈으로 리다이렉트하는 상태가 실기기에서 확인됐습니다.
         * 그래서 모바일(m)과 데스크톱(www) 두 호스트를 함께 다룹니다.
         */
        const val DESKTOP_HOME_URL = "https://www.coupang.com/"
        const val DESKTOP_PRODUCT_URL_PREFIX = "https://www.coupang.com/vp/products/"

        /** 홈을 거쳐 곧바로 이동할 때 붙이는 Referer (직통 점프로 봇 탐지되는 일을 줄임) */
        const val REFERER_URL = "https://m.coupang.com/"

        const val DEFAULT_TIMEOUT_MS = 45_000L

        /**
         * Akamai 봇 탐지 쿠키 (v2.1).
         * 이것들이 "차단" 상태로 굳으면 홈은 열려도 검색·상세가 차단 페이지(`쿠팡!`)로 넘어갑니다.
         * 쿠키 초기화는 이 이름들만 지우므로 쿠팡 로그인은 유지됩니다.
         */
        val BLOCK_COOKIE_NAMES = listOf("_abck", "bm_sz", "ak_bmsc", "bm_sv", "bm_mi", "bm_so")

        /** 쿠키를 지울 때 대상으로 삼는 쿠팡 호스트 (이 세 곳에 차단 쿠키가 나뉘어 심깁니다) */
        val COOKIE_HOSTS = listOf("coupang.com", "www.coupang.com", "m.coupang.com")

        /** 쿠키 삭제용 만료 지시자 — Max-Age=0 과 과거 Expires 를 함께 써서 확실히 지웁니다 */
        const val COOKIE_EXPIRE = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"

        /** 마지막 요청이 끝난 뒤 이만큼 조용하면 WebView 를 about:blank 로 얼립니다(유휴 절전). */
        const val IDLE_TIMEOUT_MS = 120_000L

        /** v2.9: 옵션을 고르는 데 쓰는 시간·시도 횟수 */
        const val OPTION_SELECT_BUDGET_MS = 12_000L
        const val OPTION_SELECT_TRIES = 5
        const val OPTION_READY_WAIT_MS = 6_000L

        /** v2.11: 다중 판매자 — '판매자 보기'를 누른 뒤 판매자 목록이 뜨기를 기다리는 시간 */
        const val SELLER_LIST_BUDGET_MS = 4_000L

        /** v2.11: 판매자 행을 눌러 그 판매자의 상품 화면으로 넘어간 뒤 담기 버튼을 기다리는 시간 */
        const val SELLER_ROW_READY_MS = 8_000L

        /**
         * v2.12: 담기 버튼을 못 찾았을 때 구매 바가 그려지기를 기다리는 시간
         *   (상품 제목만 먼저 그려지고 하단 구매 바가 늦게 오는 CSR 화면 대응)
         */
        const val BUY_BAR_WAIT_MS = 8_000L

        /** v2.12: 담기 탐색을 다시 해 보는 최대 횟수(첫 시도 제외) */
        const val ADD_RETRY_TRIES = 4

        /**
         * v2.3: 상세 착지를 확인하지 못했을 때 URL 로 한 번 더 여는 최소 잔여 시간.
         * 이보다 시간이 적으면(다음 로드에 25초까지 걸릴 수 있음) 재로드를 걸지 않고 지금까지의
         * 판정대로 돌려줍니다. 재로드가 겹쳐 JobRunner 의 80초 예산을 넘기던 문제를 막습니다.
         */
        const val ENSURE_MIN_MS = 6_000L

        /**
         * v2.4: 메인 프레임 로드가 네트워크 오류로 끊겼을 때.
         *   화면이 꺼진 백그라운드에서 Android 가 네트워크를 차단하면 WebView 는
         *   `chrome-error://chromewebdata/`(제목 "웹페이지를 사용할 수 없음")로 착지합니다.
         *   예전에는 이것을 알지 못해 70초 마감까지 그대로 기다렸습니다.
         */
        const val ERROR_PAGE_PREFIX = "chrome-error://"

        /** ERR_ABORTED(-3) — 리다이렉트·이동 취소로도 흔히 생기므로 치명 오류로 보지 않습니다. */
        const val NET_ERR_ABORTED = -3

        /** 네트워크 오류로 중단됐을 때 1회 재시도 전 짧은 대기 */
        const val NET_RETRY_DELAY_MS = 1_500L

        /** 재시도를 걸 수 있는 최소 잔여 시간 — 이보다 적으면 바로 network_error 로 실패합니다. */
        const val NET_RETRY_MIN_MS = 15_000L

        /**
         * v2.2: 페이지 안 저장소 정리 스크립트.
         * `CookieManager` 를 지워도 WebStorage(localStorage/sessionStorage)에 남은 봇 탐지 흔적은
         * 그대로 살아 있으므로, 화면이 열려 있는 동안 지울 수 있게 둡니다.
         * (about:blank 처럼 접근이 막힌 화면에서는 try/catch 로 조용히 넘어갑니다.)
         */
        const val STORAGE_CLEAR_JS = "try{localStorage.clear();sessionStorage.clear();}catch(e){}"

        /** 현재 화면에 떠 있는 엔진. 없으면 로컬 서버는 503 을 돌려줍니다. */
        @Volatile
        var current: CoupangWebEngine? = null
            private set

        fun attach(engine: CoupangWebEngine?) {
            current = engine
            BridgeState.webViewReady = engine != null
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val gate = ReentrantLock()

    /** 유휴 절전 타이머 (메인 스레드) */
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleTask = Runnable { enterSleep("마지막 요청 후 " + (IDLE_TIMEOUT_MS / 1000) + "초 무요청") }

    /** 지금 WebView 가 얼어 있는지 (about:blank + pauseTimers) */
    @Volatile
    private var sleeping = false

    /** 요청 처리 중인지 (처리 중에는 절전으로 들어가지 않음) */
    @Volatile
    private var working = false

    @Volatile
    private var pageSeq = 0

    @Volatile
    private var lastPageUrl: String = ""

    /**
     * v2.4: 메인 프레임에서 마지막으로 발생한 네트워크 오류.
     * `onReceivedError(isForMainFrame=true)` 가 기록하고 `resetPageError()` 가 지웁니다.
     * 대기 루프가 이 값을 보면 70초 마감까지 기다리지 않고 즉시 빠져나갑니다.
     */
    @Volatile
    private var lastMainFrameError: PageError? = null

    /**
     * v2.8: 상품 딥링크가 쿠팡 홈(`https://www.coupang.com/`)으로 튕긴 마지막 주소.
     * 실패 결과에 남겨 "이동 실패"인지 "쿠팡이 홈으로 돌려보냄"인지 구분합니다.
     */
    @Volatile
    private var lastBounceUrl: String? = null

    /** v2.8: 이번 상세/담기 작업에서 시도한 이동 경로 기록(진단용 attempts[]) */
    private val attempts = ArrayList<JSONObject>()

    @Volatile
    private var destroyed = false

    /**
     * v2.3: 지금 실행 중인 공개 작업(검색/상세/담기)의 전체 마감 시각.
     * `evaluateJavascript` 대기(최대 8초)까지 이 마감 안에서 잘리도록 evalScript 가 참고합니다.
     * 이 상한이 없으면 응답이 멈춘 WebView 에서 8초 대기가 여러 번 겹쳐, 작업 하나가
     * JobRunner 의 PUSH_BUDGET_MS(80초)를 넘기고 wake lock 이 풀린 뒤 `leased` 로 고착됐습니다.
     */
    @Volatile
    private var callDeadline = Long.MAX_VALUE

    /** 이번 작업에 남은 시간(ms). 마감이 없으면 아주 큰 값. */
    private fun deadlineLeft(): Long =
        if (callDeadline == Long.MAX_VALUE) Long.MAX_VALUE / 4 else callDeadline - SystemClock.elapsedRealtime()

    /** 작업 마감을 넘겼는지 */
    private fun timeUp(): Boolean = SystemClock.elapsedRealtime() >= callDeadline

    fun install() {
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                lastPageUrl = url
                pageSeq += 1
                Log.d(TAG, "onPageFinished: $url")
            }

            /**
             * v2.4: 메인 프레임 네트워크 오류를 즉시 기록합니다.
             * 예전에는 `BridgeState.lastError` 에만 남기고, 대기 루프는 70초 마감까지 계속 돌았습니다.
             * 이제 `lastMainFrameError` 를 보고 waitForMove/waitForReady 가 바로 빠져나갑니다.
             */
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    val scheme = request.url?.scheme ?: ""
                    // http/https 메인 문서만 대상입니다(intent://·tel: 같은 외부 스킴 오류는 무시).
                    if (scheme == "http" || scheme == "https") {
                        val code = error.errorCode
                        val description = error.description?.toString() ?: ""
                        Log.w(TAG, "메인 프레임 오류: " + description + " (code " + code + ") / " + request.url)
                        BridgeState.lastError = "메인 프레임 네트워크 오류: " + description + " (code " + code + ")"
                        // ERR_ABORTED(-3) 는 리다이렉트·이동 취소로도 흔히 생기므로 치명 오류로 보지 않습니다.
                        if (code != NET_ERR_ABORTED) {
                            lastMainFrameError = PageError(code, description, request.url.toString(), SystemClock.elapsedRealtime())
                        }
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                // http/https 는 WebView 안에서 계속, intent:// · tel: 같은 외부 스킴은 차단
                return scheme != "http" && scheme != "https"
            }
        }
    }

    fun release() {
        destroyed = true
        idleHandler.removeCallbacks(idleTask)
        sleeping = false
        working = false
        BridgeState.webViewSleeping = false
        if (current === this) attach(null)
    }

    // ------------------------------------------------------------------
    // 유휴 절전 (Idle Sleep) / 기상
    // ------------------------------------------------------------------

    val isSleeping: Boolean
        get() = sleeping

    /** 지금 작업 중인지 (헤드리스 WebView 를 정리해도 되는지 판단용) */
    val isWorking: Boolean
        get() = working

    /** release() 로 끝났는지 */
    val isReleased: Boolean
        get() = destroyed

    /** 새 작업 시작: 절전 중이면 즉시 깨우고, 유휴 타이머를 멈춥니다. */
    fun beginWork(reason: String = "새 요청") {
        working = true
        idleHandler.removeCallbacks(idleTask)
        wakeUp(reason)
    }

    /** 작업 끝: 2분 뒤 절전을 예약합니다. */
    fun endWork() {
        working = false
        idleHandler.removeCallbacks(idleTask)
        if (!destroyed) idleHandler.postDelayed(idleTask, IDLE_TIMEOUT_MS)
    }

    private fun enterSleep(reason: String) {
        if (destroyed || sleeping || working) return
        sleeping = true
        BridgeState.webViewSleeping = true
        BridgeState.log("WebView 절전 진입 (" + reason + ")")
        main.post {
            try {
                // 로그인 쿠키는 디스크에 남겨 둡니다.
                try {
                    CookieManager.getInstance().flush()
                } catch (e: Exception) {
                    Log.w(TAG, "쿠키 저장 실패: " + e.message)
                }
                webView.loadUrl("about:blank")
                webView.onPause()
                webView.pauseTimers()
                lastPageUrl = "about:blank"
            } catch (e: Exception) {
                Log.w(TAG, "절전 전환 실패: " + e.message)
            }
        }
    }

    private fun wakeUp(reason: String) {
        if (!sleeping) return
        sleeping = false
        BridgeState.webViewSleeping = false
        BridgeState.log("WebView 기상 (" + reason + ")")
        main.post {
            try {
                webView.onResume()
                webView.resumeTimers()
            } catch (e: Exception) {
                Log.w(TAG, "기상 실패: " + e.message)
            }
        }
    }

    fun view(): WebView = webView

    // ------------------------------------------------------------------
    // 공개 작업
    // ------------------------------------------------------------------

    fun search(query: String, limit: Int, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val size = limit.coerceIn(1, 36)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return error("search", "bad_request", started, "query 가 비었습니다")

        val url = SEARCH_URL_PREFIX + URLEncoder.encode(trimmed, "UTF-8") +
            "&channel=user&listSize=" + size

        return gate.withLock {
            beginWork("검색 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                resetPageError()
                var ready = navigateToSearch(trimmed, url, deadline)
                // v2.4: 메인 프레임 네트워크 오류(chrome-error://)로 멈췄다면
                //   마감 여유가 있을 때만 1회 재시도하고, 아니면 바로 network_error 로 실패합니다.
                var netRetried = false
                if (onErrorPage()) {
                    val retried = retryOnNetworkError { navigateToSearch(trimmed, url, deadline) }
                    ready = retried.first
                    netRetried = retried.second
                    if (onErrorPage()) return@withLock networkError("search", started, netRetried, trimmed)
                }
                var out = evalJson(SEARCH_JS.replace("__LIMIT__", size.toString()))
                    ?: return@withLock error(
                        "search", if (ready) "parse_failed" else "load_timeout", started,
                        if (ready) "검색 결과를 읽지 못했습니다. 쿠팡 화면 구조가 바뀌었을 수 있습니다."
                        else "페이지 로드가 시간 안에 끝나지 않았습니다."
                    )

                // v2.0: 홈 페이지 로드가 끝난 것을 "검색 화면으로 이동"으로 오인하는 경우가 있어
                //       실제 착지 주소를 확인합니다. 홈에 머물렀다면 URL 로 한 번 더 직접 엽니다.
                // v2.3: 남은 시간이 거의 없으면 재이동("25초 대기")을 걸지 않습니다(예산 초과 방지).
                val canRetry = !timeUp() && deadlineLeft() > ENSURE_MIN_MS
                if (!isSearchUrl(out.optString("url").ifBlank { lastPageUrl }) && canRetry) {
                    BridgeState.log("검색 화면이 아닙니다(" + out.optString("url") + ") → URL 직접 이동으로 다시 엽니다")
                    val direct = loadAndWait(url, SEARCH_READY_JS, remaining(deadline), refererFor(url))
                    if (onErrorPage()) return@withLock networkError("search", started, netRetried, trimmed)
                    val again = evalJson(SEARCH_JS.replace("__LIMIT__", size.toString()))
                    if (again != null) out = again
                    ready = direct || ready
                }
                if (!isSearchUrl(out.optString("url").ifBlank { lastPageUrl })) {
                    out.put("ok", false)
                    out.put("error", "not_search_page")
                    out.put("message", "검색 결과 화면으로 이동하지 못했습니다(홈 화면에 머물렀습니다).")
                    out.put("wrong_page", true)
                }

                out.put("elapsed_ms", elapsed(started))
                out.put("query", trimmed)
                if (!ready) out.put("load_timeout", true)
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                endWork()
            }
        }
    }

    fun product(
        productId: String?,
        url: String?,
        itemId: String? = null,
        vendorItemId: String? = null,
        option: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val optionKey = firstItemId(itemId, vendorItemId)
        val target = resolveProductUrl(productId, url, itemId, vendorItemId)
            ?: return error("product", "bad_request", started, "product_id 또는 url 이 필요합니다")

        return gate.withLock {
            beginWork("상세 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            val startSeq = pageSeq
            try {
                val pid = if (!productId.isNullOrBlank()) productId.trim() else extractProductId(target)
                resetPageError()
                var ready = navigateToProduct(target, pid, PRODUCT_READY_JS, deadline, optionKey)
                // v2.4: chrome-error://(백그라운드 네트워크 차단 등)로 멈췄다면 1회만 재시도하고,
                //   여유가 없거나 재시도도 실패하면 즉시 network_error 로 돌려줘 큐를 막지 않습니다.
                var netRetried = false
                if (onErrorPage()) {
                    val retried = retryOnNetworkError { navigateToProduct(target, pid, PRODUCT_READY_JS, deadline, optionKey) }
                    ready = retried.first
                    netRetried = retried.second
                    if (onErrorPage()) return@withLock networkError("product", started, netRetried, pid)
                }
                // v2.0: 착지 화면이 그 상품의 상세가 아니면(다른 화면에 머물렀다면) URL 로 한 번 더 엽니다.
                // v2.3: 이 재이동은 25초짜리 로드를 하나 더 거는 일이라, 남은 시간이 있을 때만 합니다.
                // v2.4: 네트워크 오류 상태라면 같은 로드를 또 걸지 않습니다.
                if (pid.isNotEmpty() && !onErrorPage() && !isOnProductPage(pid, startSeq)) {
                    if (!timeUp() && deadlineLeft() > ENSURE_MIN_MS) {
                        ready = ensureOnProductPage(pid, target, PRODUCT_READY_JS, deadline) || ready
                        if (onErrorPage()) return@withLock networkError("product", started, netRetried, pid)
                    } else {
                        BridgeState.log("상세 착지 확인 실패 · 남은 시간이 적어 재이동을 건너뜁니다")
                    }
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid, startSeq)) {
                    return@withLock notProductError("product", started, pid)
                }
                // v2.9: 옵션(itemId 또는 옵션명)이 지정되면 그 옵션으로 맞춘 뒤 값을 읽습니다.
                val optionInfo = if (!option.isNullOrBlank() || optionKey.isNotEmpty()) {
                    applyOption(option, optionKey, pid, deadline, PRODUCT_READY_JS)
                } else JSONObject()
                val out = evalJson(ADD_BUTTON_JS + "\n" + PRODUCT_JS)
                    ?: return@withLock error(
                        "product", if (ready) "parse_failed" else "load_timeout", started,
                        "상품 페이지를 읽지 못했습니다."
                    )
                // v2.8: 홈 화면을 상품으로 착각해 엉뚱한 값을 돌려주지 않도록 요청 상품번호를 채워 둡니다.
                if (pid.isNotEmpty() && out.optString("product_id").isBlank()) out.put("product_id", pid)
                if (optionKey.isNotEmpty()) {
                    out.put("item_id", optionKey)
                    // v2.12: 착지한 옵션 번호(요청과 다를 수 있어 함께 남깁니다)
                    out.put("item_id_landed", itemIdsIn(landingUrl()).joinToString(","))
                }
                attachOption(out, optionInfo)
                out.put("final_url", landingUrl())
                if (attempts.isNotEmpty()) out.put("attempts", attemptsJson())
                out.put("elapsed_ms", elapsed(started))
                if (!ready) out.put("load_timeout", true)
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                endWork()
            }
        }
    }

    fun cartAdd(
        productId: String?,
        url: String?,
        quantity: Int,
        itemId: String? = null,
        vendorItemId: String? = null,
        option: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val qty = if (quantity < 1) 1 else quantity
        val optionKey = firstItemId(itemId, vendorItemId)
        val target = resolveProductUrl(productId, url, itemId, vendorItemId)
            ?: return error("cart_add", "bad_request", started, "product_id 또는 url 이 필요합니다")
        val pid = (productId ?: "").trim().ifEmpty { extractProductId(target) }

        return gate.withLock {
            beginWork("장바구니 담기 요청")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            val startSeq = pageSeq
            try {
                resetPageError()
                var ready = navigateToProduct(target, pid, CART_READY_JS, deadline, optionKey)
                // v2.4: chrome-error:// 로 멈췄다면 1회만 재시도하고, 여유가 없으면 바로 실패합니다.
                var netRetried = false
                if (onErrorPage()) {
                    val retried = retryOnNetworkError { navigateToProduct(target, pid, CART_READY_JS, deadline, optionKey) }
                    ready = retried.first
                    netRetried = retried.second
                    if (onErrorPage()) return@withLock networkError("cart_add", started, netRetried, pid)
                }
                // v2.0: 엉뚱한 화면에서 "담기"를 누르면 안 되므로 착지 화면을 먼저 확인합니다.
                // v2.3: 남은 시간이 적으면 25초짜리 재이동을 걸지 않습니다(예산 초과·leased 고착 방지).
                // v2.4: 네트워크 오류 상태라면 같은 로드를 또 걸지 않습니다.
                if (pid.isNotEmpty() && !onErrorPage() && !isOnProductPage(pid, startSeq)) {
                    if (!timeUp() && deadlineLeft() > ENSURE_MIN_MS) {
                        ready = ensureOnProductPage(pid, target, CART_READY_JS, deadline) || ready
                        if (onErrorPage()) return@withLock networkError("cart_add", started, netRetried, pid)
                    } else {
                        BridgeState.log("상세 착지 확인 실패 · 남은 시간이 적어 재이동을 건너뜁니다")
                    }
                }
                if (pid.isNotEmpty() && !isOnProductPage(pid, startSeq)) {
                    return@withLock notProductError("cart_add", started, pid)
                }

                // v2.12: 요청한 옵션 번호(itemId/vendorItemId)와 착지 주소가 어긋났는지 기록합니다.
                //   (실기기 job_20261215_064256_0160 은 홈 피드 카드를 눌러 다른 판매자(91961118273)로 열렸습니다)
                val requestedItem = optionKey
                if (requestedItem.isNotEmpty()) {
                    val landedIds = itemIdsIn(landingUrl())
                    if (itemKeyDiffers(landingUrl(), requestedItem)) {
                        BridgeState.log(
                            "요청 옵션과 착지 주소가 다릅니다 → 요청 " + requestedItem +
                                " · 착지 " + landedIds.joinToString(",")
                        )
                    }
                }

                // v2.9: 옵션을 먼저 맞춥니다. 옵션명을 받았는데 그 옵션을 고르지 못했다면
                //   기본 옵션(다른 용량)을 담아 버리는 사고를 막기 위해 클릭하지 않고 돌려보냅니다.
                var optionInfo = if (!option.isNullOrBlank() || optionKey.isNotEmpty()) {
                    applyOption(option, optionKey, pid, deadline, CART_READY_JS)
                } else JSONObject()
                val optionRequested = !option.isNullOrBlank()
                if (optionRequested && !optionInfo.optBoolean("selected")) {
                    val out = JSONObject()
                    out.put("ok", true)
                    out.put("type", "cart_add")
                    out.put("product_id", pid)
                    out.put("clicked", false)
                    out.put("confirmed", false)
                    out.put("added", false)
                    out.put("needs_option", true)
                    out.put("option_requested", option)
                    out.put("option_selected", false)
                    out.put("option_reason", optionInfo.optString("reason"))
                    out.put("message", "요청한 옵션(" + option + ")을 고르지 못해 담지 않았습니다.")
                    out.put("cart_count_before", JSONObject.NULL)
                    out.put("cart_count_after", JSONObject.NULL)
                    out.put("final_url", landingUrl())
                    if (attempts.isNotEmpty()) out.put("attempts", attemptsJson())
                    out.put("elapsed_ms", elapsed(started))
                    BridgeState.log("옵션 미선택으로 담기 중단: " + option)
                    return@withLock out
                }

                // 1) 클릭 전: 담기 요청 훅 설치 + 장바구니 배지·문구 스냅샷
                val pre = evalJson(CART_STATE_JS) ?: JSONObject()
                val beforeCount =
                    if (pre.has("cart_count") && !pre.isNull("cart_count")) pre.optInt("cart_count") else -1

                // 2) 상품 페이지의 장바구니 버튼 클릭
                // v2.12: 구매 바가 늦게 그려지는 SPA 화면을 위해, 후보가 0개이면 짧게 다시 찾습니다(_clickAddButton).
                var click = clickAddButton(deadline)
                    ?: return@withLock error(
                        "cart_add", if (ready) "cart_button_not_found" else "load_timeout", started,
                        "장바구니 버튼을 찾지 못했습니다(로그인 필요 또는 품절일 수 있습니다)."
                    )

                // 2-a) v2.11: 담기 버튼이 없고 '판매자 보기(77)' 같은 버튼만 있으면(다중 판매자 상품),
                //   판매자 목록을 열어 그 안에서 담습니다. 목록의 담기를 직접 누르면 그 클릭을 담기 클릭으로 보고,
                //   판매자 행을 눌러 상품 화면으로 넘어갔으면(또는 그 판매자가 선택됐으면) 담기 버튼을 다시 찾습니다.
                var sellerInfo = JSONObject()
                var sellerCartClicked = false
                if (!click.optBoolean("clicked")) {
                    sellerInfo = sellerCartFlow(pid, deadline)
                    if (sellerInfo.optBoolean("used")) {
                        if (sellerInfo.optBoolean("cart_clicked")) {
                            sellerCartClicked = true
                            click = JSONObject()
                            click.put("ok", true)
                            click.put("clicked", true)
                            click.put("selector", "text:seller_cart")
                            click.put("label", sellerInfo.optString("label"))
                            click.put("href", "")
                            click.put("in_buy_bar", false)
                            click.put("cart_view_link", false)
                            click.put("seller_flow", true)
                        } else if (sellerInfo.optBoolean("row_clicked")) {
                            BridgeState.log("판매자 선택 → 상품 화면 준비 대기: " + sellerInfo.optString("seller"))
                            val rowDeadline = minOf(deadline, SystemClock.elapsedRealtime() + SELLER_ROW_READY_MS)
                            waitForReady(CART_READY_JS, rowDeadline)
                            // 판매자 상품으로 화면이 바뀌었으면 옵션을 다시 맞춥니다.
                            if (optionRequested && !onErrorPage()) {
                                val again = applyOption(option, optionKey, pid, deadline, CART_READY_JS)
                                if (again.optBoolean("selected")) optionInfo = again
                            }
                            click = clickAddButton(minOf(deadline, rowDeadline + 2_000L)) ?: JSONObject()
                        }
                    }
                }
                if (!click.optBoolean("clicked")) {
                    click.put("type", "cart_add")
                    click.put("product_id", pid)
                    click.put("needs_option", false)
                    if (optionKey.isNotEmpty()) {
                        click.put("item_id_requested", optionKey)
                        click.put("item_id_landed", itemIdsIn(landingUrl()).joinToString(","))
                        click.put("item_id_mismatch", itemKeyDiffers(landingUrl(), optionKey))
                    }
                    click.put("cart_count_before", if (beforeCount >= 0) beforeCount else JSONObject.NULL)
                    click.put("final_url", landingUrl())
                    if (attempts.isNotEmpty()) click.put("attempts", attemptsJson())
                    click.put("elapsed_ms", elapsed(started))
                    if (sellerInfo.length() > 0) click.put("seller_flow", sellerInfo)
                    click.put("message", "장바구니 버튼을 찾지 못했습니다.")
                    return@withLock click
                }

                // 2-b) 담기 버튼이 아니라 장바구니 보기 링크(cartView.pang)를 눌렀다면 성공으로 보지 않습니다.
                val clickedLabel = click.optString("label")
                val clickedHref = click.optString("href")
                val addVerb = clickedLabel.contains("담기") || clickedLabel.contains("추가") ||
                    clickedLabel.contains("넣기")
                if (click.optBoolean("cart_view_link") || isCartViewUrl(clickedHref) ||
                    (isCartViewUrl(lastPageUrl) && !addVerb)
                ) {
                    BridgeState.log("담기 클릭이 장바구니 보기 링크로 샜습니다: " + clickedLabel + " → " + clickedHref)
                    return@withLock wrongNavigation(click, pid, beforeCount, started)
                }

                var verify = pollCartVerdict(pid, verdictBudget(3_000L))

                // 2-c) 클릭 직후 화면이 장바구니 보기(cartView.pang)로 넘어갔는지 다시 확인
                if (!verify.optBoolean("confirmed") && !addVerb) {
                    val hrefNow = evalJson(PAGE_STATE_JS)?.optString("href") ?: lastPageUrl
                    if (isCartViewUrl(hrefNow)) {
                        BridgeState.log("담기 후 장바구니 화면으로만 이동했습니다: " + hrefNow)
                        return@withLock wrongNavigation(click, pid, beforeCount, started)
                    }
                }

                // 3) 옵션/확인 바텀시트가 떠서 아직 담기지 않았다면, 시트의 '장바구니 담기'를 한 번 더
                var secondClick = JSONObject()
                if (!verify.optBoolean("confirmed") && !verify.optBoolean("login_required") && !sellerCartClicked) {
                    secondClick = evalJson(CART_CONFIRM_CLICK_JS) ?: JSONObject()
                    if (secondClick.optBoolean("clicked")) {
                        verify = pollCartVerdict(pid, verdictBudget(4_500L))
                    }
                }

                val confirmed = verify.optBoolean("confirmed")
                val needsOption = !confirmed && verify.optBoolean("needs_option")
                val afterCount =
                    if (verify.has("cart_count") && !verify.isNull("cart_count")) verify.optInt("cart_count") else -1

                val out = JSONObject()
                out.put("ok", true)
                out.put("type", "cart_add")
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
                out.put("confirmed_text", verify.optString("confirm_text"))
                out.put("quantity_requested", qty)
                if (optionKey.isNotEmpty()) out.put("item_id", optionKey)
                attachOption(out, optionInfo)
                out.put("quantity_applied", qty == 1)
                // v2.12: 요청한 옵션 번호와 실제 착지 주소의 옵션 번호를 함께 남깁니다.
                if (optionKey.isNotEmpty()) {
                    out.put("item_id_requested", optionKey)
                    out.put("item_id_landed", itemIdsIn(landingUrl()).joinToString(","))
                    out.put("item_id_mismatch", itemKeyDiffers(landingUrl(), optionKey))
                }
                // v2.11: 다중 판매자 흐름으로 담았는지(어느 판매자를 골랐는지) 함께 남깁니다.
                if (sellerInfo.length() > 0) {
                    out.put("seller_flow", true)
                    out.put("seller_entry", sellerInfo.optString("entry_label"))
                    out.put("seller_rows", sellerInfo.optInt("rows"))
                    out.put("seller_mode", sellerInfo.optString("mode"))
                    out.put("seller_pick", sellerInfo.optString("seller"))
                    out.put("seller_price", sellerInfo.optInt("price"))
                    out.put("seller_rocket", sellerInfo.optBoolean("rocket"))
                }
                if (qty > 1) out.put("quantity_note", "수량은 장바구니 화면에서 조절됩니다(상세페이지 스테퍼는 자동화하지 않음).")
                out.put("url", lastPageUrl)
                out.put("final_url", landingUrl())
                if (attempts.isNotEmpty()) out.put("attempts", attemptsJson())
                out.put("elapsed_ms", elapsed(started))
                out
            } finally {
                callDeadline = Long.MAX_VALUE
                endWork()
            }
        }
    }

    /** 페이지 주소가 장바구니 "보기" 화면(cartView.pang / cart.pkg / cart.coupang.com)인지 */
    private fun isCartViewUrl(url: String?): Boolean {
        val u = (url ?: "").lowercase()
        if (u.isEmpty()) return false
        if (u.contains("cartview")) return true
        if (u.contains("cart.pkg")) return true
        if (u.contains("cart.coupang.com")) return true
        if (u.contains("/nm/cart")) return true
        return false
    }

    /**
     * 담기 클릭이 장바구니 "보기" 링크 이동으로 새었을 때의 결과입니다.
     * ok 는 true(요청은 처리됨)지만 confirmed=false, wrong_navigation=true 로 담김이 아님을 알립니다.
     */
    private fun wrongNavigation(
        click: JSONObject,
        pid: String,
        beforeCount: Int,
        started: Long
    ): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "cart_add")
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
        out.put("url", lastPageUrl)
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    /**
     * 담기 직후 판정 폴링에 쓸 시간. 작업 마감을 넘지 않도록 자릅니다(v2.3).
     * 남은 시간이 없어도 최소 600ms 는 돌려 결과 JSON 을 만들어 돌려줍니다.
     */
    private fun verdictBudget(requestedMs: Long): Long =
        minOf(requestedMs, deadlineLeft() - 1_500L).coerceAtLeast(600L)

    /**
     * 담기 직후 판정을 몇 초간 폴링합니다.
     * 확정(담김/로그인 필요)이 나오면 바로 끝내고, 아니면 마지막 판정을 돌려줍니다.
     */
    private fun pollCartVerdict(pid: String, budgetMs: Long): JSONObject {
        val js = CART_VERIFY_JS.replace("__PID__", if (pid.isEmpty()) "__NO_PID__" else pid)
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

    /**
     * v2.12: 담기 버튼 탐색·클릭. 구매 바가 아직 그려지지 않아 후보가 0개이면
     *   `BUY_BAR_WAIT_MS` 안에서 다시 찾습니다(구매 바가 그려진 뒤에도 한 번은 더).
     *   실기기 job_20261215_064256_0160 처럼 1.8초 만에 포기해 `debug.total: 0` 으로 끝나는 일을 막습니다.
     */
    private fun clickAddButton(deadline: Long, waitBarMs: Long = BUY_BAR_WAIT_MS): JSONObject? {
        var last = evalJson(ADD_BUTTON_JS + "\n" + CART_CLICK_JS) ?: return null
        if (last.optBoolean("clicked")) return last
        val end = minOf(deadline, SystemClock.elapsedRealtime() + waitBarMs)
        var tries = 0
        while (tries < ADD_RETRY_TRIES && SystemClock.elapsedRealtime() < end && !onErrorPage()) {
            val dbg = last.optJSONObject("debug")
            val exact = dbg?.optInt("exact_text") ?: 0
            val barReady = dbg?.optBoolean("bar_ready") ?: false
            // 담기 글자가 화면에 있는데 누르지 못한 경우는 기다려도 같습니다.
            if (exact > 0) break
            // 구매 바가 그려진 뒤에 이미 한 번 더 찾아봤다면 그만 기다립니다(진짜 다중 판매자 상품 등).
            if (barReady && tries >= 1) break
            tries++
            sleepQuietly(if (tries == 1) 650L else 800L)
            val again = evalJson(ADD_BUTTON_JS + "\n" + CART_CLICK_JS) ?: continue
            last = again
            if (again.optBoolean("clicked")) return again
        }
        if (!last.optBoolean("clicked")) {
            BridgeState.log("담기 버튼 탐색 실패 · 구매 바 " + (last.optJSONObject("debug")?.optBoolean("bar_ready")?.let { if (it) "그려짐" else "없음" } ?: "?") + " · 재시도 " + tries + "회")
        }
        return last
    }

    /**
     * v2.11: 다중 판매자 상품(예: '몬스터에너지 제로 슈거 355ml 24개 · 판매자 보기(77)')에서 담기.
     *   상품 페이지에 담기 버튼이 없고 '판매자 보기' 진입 버튼만 있을 때:
     *   ① 진입 버튼을 눌러 판매자 목록(바텀시트·레이어·페이지)이 뜨기를 기다리고
     *   ② 목록의 첫 행(쿠팡 기본 정렬, 품절 제외)에서 담기를 누르거나 그 행을 눌러 판매자의 상품 화면으로 넘어갑니다.
     *   돌려주는 값: used(진입 버튼을 찾았는지) · entry_label · opened(목록 열림) · mode(cart_button|row) ·
     *               clicked · cart_clicked · row_clicked · label · price · seller · rocket · rows
     *   실제 담김 여부는 호출부의 pollCartVerdict 가 확인합니다.
     */
    private fun sellerCartFlow(pid: String, deadline: Long): JSONObject {
        val info = JSONObject()
        info.put("used", false)
        val entry = evalJson(SELLER_ENTRY_JS) ?: return info
        info.put("entry_found", entry.optBoolean("found"))
        info.put("entry_label", entry.optString("label"))
        // v2.12: 진입 버튼을 못 찾았어도 구매 바에 있던 글자 샘플을 남깁니다(다음 진단이 바로 되게).
        info.put(
            "entry_candidates",
            entry.optJSONArray("entry_candidates") ?: entry.optJSONArray("candidates") ?: JSONArray()
        )
        info.put("bar_ready", entry.optBoolean("bar_ready"))
        if (entry.optString("bar_text").isNotEmpty()) info.put("bar_text", entry.optString("bar_text"))
        if (!entry.optBoolean("found")) {
            val seen = entry.optJSONArray("entry_candidates")
            BridgeState.log(
                "담기 버튼도 '판매자 보기' 진입 버튼도 없습니다 → " + pid +
                    " · 구매 바 " + (if (entry.optBoolean("bar_ready")) "그려짐" else "없음") +
                    " · 화면 버튼 " + (seen?.length() ?: 0) + "개"
            )
            return info
        }
        info.put("used", true)
        val entryClick = evalJson(SELLER_ENTRY_CLICK_JS) ?: JSONObject()
        info.put("entry_clicked", entryClick.optBoolean("clicked"))
        if (!entryClick.optBoolean("clicked")) {
            info.put("opened", false)
            return info
        }
        BridgeState.log(
            "다중 판매자: '" + entry.optString("label") + "' 클릭 → 판매자 목록 대기"
        )

        val limit = minOf(deadline, SystemClock.elapsedRealtime() + SELLER_LIST_BUDGET_MS)
        var last = JSONObject()
        while (SystemClock.elapsedRealtime() < limit) {
            val one = evalJson(SELLER_LIST_JS)
            if (one != null) {
                last = one
                if (one.optBoolean("open") && one.optBoolean("clicked")) break
            }
            sleepQuietly(500)
        }
        info.put("opened", last.optBoolean("open"))
        info.put("mode", last.optString("mode"))
        info.put("rows", last.optInt("rows"))
        info.put("clicked", last.optBoolean("clicked"))
        info.put("cart_clicked", last.optBoolean("cart_clicked"))
        info.put("row_clicked", last.optBoolean("row_clicked"))
        info.put("label", last.optString("label"))
        info.put("price", last.optInt("price"))
        info.put("seller", last.optString("seller"))
        info.put("rocket", last.optBoolean("rocket"))
        if (last.optString("layer_text").isNotEmpty()) info.put("layer_text", last.optString("layer_text"))
        if (last.optString("error").isNotEmpty()) info.put("error", last.optString("error"))
        if (last.optBoolean("clicked")) {
            BridgeState.log(
                "판매자 목록 " + last.optInt("rows") + "행 · " + last.optString("mode") +
                    " 클릭 · " + last.optString("seller").take(40)
            )
        } else if (last.optBoolean("open")) {
            BridgeState.log("판매자 목록은 열렸지만 담을 행을 누르지 못했습니다(행 " + last.optInt("rows") + "개)")
        } else {
            BridgeState.log("'판매자 보기'를 눌렀지만 판매자 목록이 열리지 않았습니다 → " + pid)
        }
        return info
    }

    /** 사용자가 화면에서 보는 페이지를 갱신합니다(서버 요청 없이). */
    fun open(url: String?): JSONObject {
        val started = SystemClock.elapsedRealtime()
        if (url.isNullOrBlank()) return error("open", "bad_request", started, "url 이 필요합니다")
        val host = hostOf(url)
        if (host == null || !(host == "coupang.com" || host.endsWith(".coupang.com"))) {
            return error("open", "bad_host", started, "쿠팡 도메인만 열 수 있습니다: " + url)
        }
        gate.withLock {
            beginWork("화면 이동 요청")
            try {
                main.post {
                    try {
                        webView.loadUrl(url)
                    } catch (e: Exception) {
                        Log.w(TAG, "loadUrl 실패: " + e.message)
                    }
                }
            } finally {
                endWork()
            }
        }
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "open")
        out.put("url", url)
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    fun loadHome() {
        beginWork("앱 UI: 쿠팡")
        endWork()
        main.post {
            try {
                webView.loadUrl(HOME_URL)
            } catch (e: Exception) {
                Log.w(TAG, "홈 로드 실패: " + e.message)
            }
        }
    }

    fun loadCart() {
        beginWork("앱 UI: 장바구니")
        endWork()
        main.post {
            try {
                webView.loadUrl(CART_URL)
            } catch (e: Exception) {
                Log.w(TAG, "장바구니 로드 실패: " + e.message)
            }
        }
    }

    fun goBack() {
        beginWork("앱 UI: 뒤로")
        endWork()
        main.post {
            try {
                if (webView.canGoBack()) webView.goBack()
            } catch (e: Exception) {
                Log.w(TAG, "뒤로가기 실패: " + e.message)
            }
        }
    }

    fun reload() {
        beginWork("앱 UI: 새로고침")
        endWork()
        main.post { webView.reload() }
    }

    // ------------------------------------------------------------------
    // 쿠키 초기화 (v2.1)
    // ------------------------------------------------------------------

    /**
     * Akamai 봇 탐지 쿠키만 만료(Max-Age=0)시킵니다.
     *
     * 쿠팡이 `_abck` 같은 봇 탐지 쿠키를 한 번 "차단" 상태로 심어 두면, 그 쿠키가 풀릴 때까지
     * 홈은 열려도 검색·상세가 차단 페이지(`쿠팡!`)로 넘어갑니다. 로그인 쿠키는 그대로 두고
     * 차단 쿠키만 지우는 것이 목적이므로, 쿠키를 만료시킨 뒤 디스크에 저장(flush)하고
     * 캐시를 비우고 쿠팡 홈을 다시 엽니다.
     *
     * SharedPreferences(앱 토큰·디바이스 설정)는 절대 건드리지 않습니다.
     *
     * @param clearStorage true 면 쿠키와 함께 WebStorage(localStorage/sessionStorage)도 정리합니다.
     *   기본값은 false — 로그인 쿠키만 살리고 스토리지까지 지우면 사이트가 로그아웃될 수 있어
     *   앱의 짧게 누르기는 쿠키만 지우고, 전체 초기화(길게 누르기)에서만 스토리지까지 지웁니다.
     */
    fun clearBlockCookies(refreshHome: Boolean = true, clearStorage: Boolean = false): JSONObject {
        val started = SystemClock.elapsedRealtime()
        if (destroyed) return error("clear_block_cookies", "engine_released", started, "WebView 가 이미 정리되었습니다")

        beginWork("쿠키 초기화(차단 쿠키)")
        try {
            val before = blockCookiesByHost()
            runOnMainAndWait("차단 쿠키 삭제") {
                deleteBlockCookies(listOf("/"))
                flushAndRefresh(refreshHome)
            }
            sleepQuietly(350)
            var after = blockCookiesByHost()
            // 경로가 `/` 가 아닌 곳에 심어진 쿠키가 남아 있으면 흔한 경로로 한 번 더 지웁니다.
            if (after.isNotEmpty()) {
                runOnMainAndWait("차단 쿠키 삭제(2차)") {
                    deleteBlockCookies(listOf("/nm", "/vp", "/np", "/sr"))
                    flushAndRefresh(refreshHome)
                }
                sleepQuietly(350)
                after = blockCookiesByHost()
            }

            // v2.2: 쿠키를 지워도 남는 localStorage/sessionStorage 잔여 데이터 정리(요청할 때만).
            var storageCleared = false
            if (clearStorage) {
                storageCleared = wipeWebStorage()
                sleepQuietly(150)
            }

            val found = before.values.flatten().toSortedSet().toList()
            val remaining = after.values.flatten().toSortedSet().toList()
            val removed = found.filter { !remaining.contains(it) }

            val out = JSONObject()
            out.put("ok", true)
            out.put("type", "clear_block_cookies")
            out.put("mode", "block")
            out.put("cookie_names", JSONArray(BLOCK_COOKIE_NAMES))
            out.put("hosts", JSONArray(COOKIE_HOSTS))
            out.put("found", hostMapJson(before))
            out.put("removed", JSONArray(removed))
            out.put("remaining", hostMapJson(after))
            out.put("refreshed", refreshHome)
            out.put("storage_cleared", storageCleared)
            out.put("login_cookie_count", loginCookieCount())
            out.put("message", blockMessage(found, removed, remaining, refreshHome) +
                (if (storageCleared) " · 스토리지 정리" else ""))
            out.put("elapsed_ms", elapsed(started))
            BridgeState.log("쿠키 초기화(차단): " + out.optString("message"))
            return out
        } finally {
            endWork()
        }
    }

    /**
     * 전체 쿠키 초기화 — `removeAllCookies` + `removeSessionCookies` + `flush` + `clearCache(true)`,
     * 그리고 v2.2 부터는 **WebStorage(localStorage·sessionStorage·WebSQL·AppCache) 까지 삭제**합니다.
     * 쿠팡 로그인도 풀리므로(다시 로그인해야 함) 화면에서는 길게 누르기로만 실행합니다.
     * 앱 토큰·디바이스 설정(SharedPreferences)은 그대로 둡니다.
     */
    fun clearAllCookies(refreshHome: Boolean = true, clearStorage: Boolean = true): JSONObject {
        val started = SystemClock.elapsedRealtime()
        if (destroyed) return error("clear_cookies", "engine_released", started, "WebView 가 이미 정리되었습니다")

        beginWork("쿠키 초기화(전체)")
        try {
            val before = blockCookiesByHost()
            val countBefore = loginCookieCount()
            val removedAll = AtomicReference<Boolean?>(null)
            val removedSession = AtomicReference<Boolean?>(null)
            val storageOk = AtomicReference<Boolean?>(null)
            val latch = CountDownLatch(1)
            main.post {
                val cm = CookieManager.getInstance()
                try {
                    cm.removeAllCookies { ok ->
                        removedAll.set(ok)
                        try {
                            cm.removeSessionCookies { session ->
                                removedSession.set(session)
                                // v2.2: 쿠키만 지우면 살아남는 WebStorage 잔여 데이터까지 같이 지움
                                if (clearStorage) storageOk.set(wipeWebStorageNow())
                                try {
                                    cm.flush()
                                } catch (e: Exception) {
                                    Log.w(TAG, "쿠키 저장 실패: " + e.message)
                                }
                                try {
                                    webView.clearCache(true)
                                } catch (e: Exception) {
                                    Log.w(TAG, "캐시 비우기 실패: " + e.message)
                                }
                                if (refreshHome) {
                                    try {
                                        webView.loadUrl(HOME_URL)
                                    } catch (e: Exception) {
                                        Log.w(TAG, "홈 새로고침 실패: " + e.message)
                                    }
                                }
                                latch.countDown()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "세션 쿠키 삭제 실패: " + t.message)
                            latch.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "전체 쿠키 삭제 실패: " + t.message)
                    latch.countDown()
                }
            }
            val done = latch.await(15, TimeUnit.SECONDS)
            sleepQuietly(350)
            val after = blockCookiesByHost()
            val countAfter = loginCookieCount()
            val remaining = after.values.flatten().toSortedSet().toList()

            val out = JSONObject()
            out.put("ok", done)
            out.put("type", "clear_cookies")
            out.put("mode", "all")
            out.put("remove_all_ok", removedAll.get() ?: JSONObject.NULL)
            out.put("remove_session_ok", removedSession.get() ?: JSONObject.NULL)
            out.put("storage_cleared", storageOk.get() ?: JSONObject.NULL)
            out.put("found", hostMapJson(before))
            out.put("remaining", hostMapJson(after))
            out.put("cookie_count_before", countBefore)
            out.put("cookie_count_after", countAfter)
            out.put("refreshed", refreshHome)
            out.put("message", if (!done) {
                "전체 쿠키 삭제 응답 없음(제한 시간 초과)"
            } else {
                "전체 쿠키 삭제 완료 · 쿠키 " + countBefore + "개 → " + countAfter + "개" +
                    (if (storageOk.get() == true) " · 스토리지 정리" else "") +
                    (if (remaining.isEmpty()) "" else " · 차단 쿠키 일부 남음") +
                    (if (refreshHome) " · 쿠팡 홈 새로고침" else "")
            })
            out.put("elapsed_ms", elapsed(started))
            BridgeState.log("쿠키 초기화(전체): " + out.optString("message"))
            return out
        } finally {
            endWork()
        }
    }

    /**
     * 지금 쿠키 저장소에 남아 있는 Akamai 봇 탐지 쿠키 현황.
     * 쿠키 값을 빼고 이름만 보고하므로 차단 진단에 안전하게 쓸 수 있습니다.
     */
    fun cookieStatus(): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "cookie_status")
        out.put("mode", "status")
        out.put("cookie_names", JSONArray(BLOCK_COOKIE_NAMES))
        out.put("hosts", JSONArray(COOKIE_HOSTS))
        out.put("found", hostMapJson(blockCookiesByHost()))
        out.put("login_cookie_count", loginCookieCount())
        out.put("message", blockCookieStatusMessage())
        return out
    }

    // --- 쿠키 초기화 내부 ------------------------------------------------

    /** 호스트별로 지금 있는 Akamai 봇 탐지 쿠키 이름 목록 (값은 읽지 않음) */
    private fun blockCookiesByHost(): Map<String, List<String>> {
        val found = LinkedHashMap<String, List<String>>()
        val cm = CookieManager.getInstance()
        for (host in COOKIE_HOSTS) {
            val names = cookieNames(cm.getCookie("https://" + host + "/"))
            val hit = BLOCK_COOKIE_NAMES.filter { names.contains(it) }
            if (hit.isNotEmpty()) found[host] = hit
        }
        return found
    }

    /** `a=1; b=2` 형태의 쿠키 문자열에서 이름만 뽑습니다. */
    private fun cookieNames(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').mapNotNull { part ->
            val name = part.substringBefore('=').trim()
            if (name.isEmpty()) null else name
        }
    }

    /** 호스트별 쿠키 개수(이름은 노출하지 않음) — 로그인 쿠키가 살아 있는지 가늠하는 용도 */
    private fun loginCookieCount(): Int {
        val cm = CookieManager.getInstance()
        var total = 0
        for (host in COOKIE_HOSTS) {
            total += cookieNames(cm.getCookie("https://" + host + "/")).size
        }
        return total
    }

    /**
     * 차단 쿠키를 만료시킵니다. 메인 스레드에서 호출하세요.
     * 호스트별로 host-only · Domain=<host> · Domain=.coupang.com 세 범위를 모두 지워야
     * Akamai 가 도메인 쿠키로 심어 둔 것까지 확실히 사라집니다.
     */
    private fun deleteBlockCookies(paths: List<String>) {
        val cm = CookieManager.getInstance()
        for (host in COOKIE_HOSTS) {
            val url = "https://" + host + "/"
            for (name in BLOCK_COOKIE_NAMES) {
                for (path in paths) {
                    for (scope in cookieScopes(host)) {
                        try {
                            cm.setCookie(url, name + "=; " + COOKIE_EXPIRE + "; Path=" + path +
                                (if (scope.isEmpty()) "" else "; " + scope))
                        } catch (t: Throwable) {
                            Log.w(TAG, "쿠키 만료 실패(" + host + " " + name + " " + path + "): " + t.message)
                        }
                    }
                }
            }
        }
    }

    /** 한 호스트에 대해 지워야 할 쿠키 범위(host-only / 자기 도메인 / 상위 도메인) */
    private fun cookieScopes(host: String): List<String> {
        val scopes = ArrayList<String>(3)
        scopes.add("")
        scopes.add("Domain=" + host)
        if (host != "coupang.com") scopes.add("Domain=.coupang.com")
        return scopes
    }

    /** 쿠키를 디스크로 내리고(flush) 캐시를 비운 뒤 쿠팡 홈을 다시 엽니다. 메인 스레드 전용. */
    private fun flushAndRefresh(refreshHome: Boolean) {
        try {
            CookieManager.getInstance().flush()
        } catch (e: Exception) {
            Log.w(TAG, "쿠키 저장 실패: " + e.message)
        }
        try {
            webView.clearCache(true)
        } catch (e: Exception) {
            Log.w(TAG, "캐시 비우기 실패: " + e.message)
        }
        if (!refreshHome) return
        try {
            webView.loadUrl(HOME_URL)
        } catch (e: Exception) {
            Log.w(TAG, "홈 새로고침 실패: " + e.message)
        }
    }

    /** 메인 스레드에서 WebStorage 와 현재 페이지의 localStorage/sessionStorage 를 지웁니다. */
    private fun wipeWebStorageNow(): Boolean {
        var ok = true
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (t: Throwable) {
            Log.w(TAG, "WebStorage 삭제 실패: " + t.message)
            ok = false
        }
        try {
            webView.evaluateJavascript(STORAGE_CLEAR_JS, null)
        } catch (t: Throwable) {
            Log.w(TAG, "페이지 스토리지 정리 실패: " + t.message)
        }
        return ok
    }

    /** 서버 스레드에서 호출: 메인 스레드로 넘겨 WebStorage 를 지우고 끝날 때까지 기다립니다. */
    private fun wipeWebStorage(): Boolean {
        val result = AtomicReference(false)
        runOnMainAndWait("WebStorage 삭제") { result.set(wipeWebStorageNow()) }
        return result.get()
    }

    /** 메인 스레드에서 block 을 실행하고 끝날 때까지(최대 15초) 기다립니다. */
    private fun runOnMainAndWait(reason: String, block: () -> Unit): Boolean {
        val latch = CountDownLatch(1)
        main.post {
            try {
                block()
            } catch (t: Throwable) {
                Log.w(TAG, reason + " 실패: " + t.message)
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(15, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun hostMapJson(map: Map<String, List<String>>): JSONObject {
        val out = JSONObject()
        for ((host, names) in map) out.put(host, JSONArray(names))
        return out
    }

    private fun blockMessage(found: List<String>, removed: List<String>, remaining: List<String>, refreshed: Boolean): String {
        val tail = if (refreshed) " · 쿠팡 홈 새로고침" else ""
        if (found.isEmpty() && remaining.isEmpty()) return "차단 쿠키가 없었습니다" + tail
        if (remaining.isNotEmpty()) {
            return "차단 쿠키 " + removed.size + "개 삭제 · 남음 " + remaining.joinToString(",") +
                " (길게 누르면 전체 초기화)" + tail
        }
        return "차단 쿠키 " + removed.size + "개 삭제(" + removed.joinToString(",") + ")" + tail
    }

    private fun blockCookieStatusMessage(): String {
        val found = blockCookiesByHost()
        if (found.isEmpty()) return "차단 쿠키 없음(로그인 쿠키 " + loginCookieCount() + "개)"
        val parts = found.entries.map { it.key + ": " + it.value.joinToString(",") }
        return "차단 쿠키 있음 — " + parts.joinToString(" / ")
    }

    // ------------------------------------------------------------------
    // 내부
    // ------------------------------------------------------------------

    /**
     * 페이지를 로드하고(+선택적으로 Referer 헤더), 셀렉터 준비 JS 가 1 을 돌려줄 때까지 기다립니다.
     * onPageFinished 는 리다이렉트 때문에 여러 번 올 수 있어 호출 시점의 카운터만 비교합니다.
     */
    private fun loadAndWait(
        url: String,
        readyJs: String,
        timeoutMs: Long,
        referer: String? = null,
        stopOnHomeBounce: Boolean = false
    ): Boolean {
        if (destroyed) return false
        // v2.3: 이번 작업의 마감(callDeadline)을 넘기지 않게 예산을 자릅니다.
        val budget = minOf(timeoutMs, deadlineLeft()).coerceAtLeast(2_000L)
        // v2.4: 새 로드를 시작하므로 이전 페이지의 오류 기록을 지웁니다.
        resetPageError()
        val startedSeq = pageSeq
        main.post {
            try {
                if (referer != null) {
                    webView.loadUrl(url, mapOf("Referer" to referer))
                } else {
                    webView.loadUrl(url)
                }
            } catch (e: Exception) {
                Log.w(TAG, "loadUrl 실패: " + e.message)
            }
        }
        val deadline = SystemClock.elapsedRealtime() + budget.coerceAtLeast(3_000L)
        if (!waitForMove(startedSeq, "", minOf(25_000L, budget))) return false
        return waitForReady(readyJs, deadline, stopOnHomeBounce, startedSeq)
    }

    /**
     * 화면이 실제로 움직였는지(새 페이지 로드 또는 주소 변경) 기다립니다.
     * SPA 처럼 onPageFinished 없이 pushState 만 하는 경우까지 잡으려고 location.href 도 봅니다.
     */
    private fun waitForMove(startedSeq: Int, beforeHref: String, budgetMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + budgetMs.coerceAtLeast(1_000L)
        while (SystemClock.elapsedRealtime() < deadline) {
            // v2.4: 메인 프레임이 네트워크 오류(chrome-error://)로 끝났으면 더 기다리지 않습니다.
            if (onErrorPage()) {
                BridgeState.log("화면 이동 대기 중단 · " + pageErrorLine())
                return false
            }
            if (pageSeq != startedSeq) return true
            if (beforeHref.isNotEmpty()) {
                val href = evalJson(PAGE_STATE_JS)?.optString("href") ?: ""
                if (href.isNotEmpty() && href != beforeHref) return true
            }
            sleepQuietly(400)
        }
        return false
    }

    /** 준비 JS 가 1/true/yes 를 돌려줄 때까지 기다립니다. */
    private fun waitForReady(
        readyJs: String,
        deadline: Long,
        stopOnHomeBounce: Boolean = false,
        sinceSeq: Int = -1
    ): Boolean {
        while (SystemClock.elapsedRealtime() < deadline) {
            // v2.4: 네트워크 오류 페이지에서는 준비 신호가 나올 수 없으므로 즉시 탈출합니다.
            if (onErrorPage()) {
                BridgeState.log("페이지 준비 대기 중단 · " + pageErrorLine())
                return false
            }
            // v2.8: 상품 딥링크가 홈으로 튕겼으면 준비 신호(홈에서는 og:title+cart 링크로 1 이 나옴)를
            //   기다리지 않고 바로 실패로 돌려줍니다. 단, 이전 화면(홈)을 그대로 읽는 순간을 피하려고
            //   이번 로드로 페이지가 실제로 바뀐 뒤(sinceSeq 초과)에만 판단합니다.
            if (stopOnHomeBounce && (sinceSeq < 0 || pageSeq > sinceSeq)) {
                val href = landingUrl()
                if (isCoupangHomeUrl(href)) {
                    lastBounceUrl = href
                    BridgeState.log("상품 딥링크가 홈으로 튕겼습니다 → " + href)
                    return false
                }
            }
            val value = evalScript(readyJs)
            if (value == "1" || value == "true" || value == "yes") return true
            sleepQuietly(500)
        }
        return false
    }

    private fun remaining(deadline: Long): Long =
        (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(2_000L)

    /**
     * 지금 WebView 가 쿠팡 홈/일반 페이지에 있지 않으면(차단 페이지·about:blank 포함) 먼저 홈을 연다.
     * 홈이 준비되면 true.
     */
    private fun openHomeIfNeeded(deadline: Long): Boolean {
        val state = evalJson(PAGE_STATE_JS)
        if (state != null && state.optBoolean("on_coupang") && !state.optBoolean("blocked")) return true

        BridgeState.log("쿠팡 홈으로 이동")
        val seq = pageSeq
        main.post {
            try {
                webView.loadUrl(HOME_URL)
            } catch (e: Exception) {
                Log.w(TAG, "홈 로드 실패: " + e.message)
            }
        }
        if (!waitForMove(seq, "", minOf(15_000L, remaining(deadline)))) return false
        return waitForReady(HOME_READY_JS, deadline)
    }

    /**
     * 검색: 홈(또는 지금 쿠팡 화면)의 검색창에 검색어를 넣어 자연스럽게 결과 페이지로 이동한다.
     * 검색창을 끝내 찾지 못하거나 이동이 없을 때만 직통 URL 로 폴백한다(Referer 는 홈).
     */
    private fun navigateToSearch(query: String, directUrl: String, deadline: Long): Boolean {
        openHomeIfNeeded(deadline)

        val js = HOME_SEARCH_JS
            .replace("__QUERY__", JSONObject.quote(query))
            .replace("__SEARCH_URL__", JSONObject.quote(directUrl))

        var seq = pageSeq
        var beforeHref = evalJson(PAGE_STATE_JS)?.optString("href") ?: ""
        var openedSearch = false

        for (attempt in 0 until 2) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            val res = evalJson(js)
            if (res != null && res.optBoolean("submitted")) {
                val via = res.optString("via")
                val closed = res.optInt("closed_modal")
                BridgeState.log(
                    "홈 검색창 입력 → '" + query + "' (" + via +
                        (if (closed > 0) ", 앱 배너 " + closed + "개 닫음" else "") + ")"
                )
                // v2.0: 홈 페이지 로드가 끝난 것만으로 "이동했다"고 보지 않고,
                //       실제 주소가 검색 화면으로 바뀔 때까지 기다립니다.
                if (waitForSearchPage(deadline)) return true
                break
            }
            if (res != null && res.optBoolean("opened_search") && !openedSearch) {
                openedSearch = true
                BridgeState.log("홈 검색 버튼 클릭 → 검색 화면")
                waitForMove(seq, beforeHref, minOf(12_000L, remaining(deadline)))
                seq = pageSeq
                beforeHref = evalJson(PAGE_STATE_JS)?.optString("href") ?: ""
                continue
            }
            sleepQuietly(900)
        }

        BridgeState.log("홈 검색 실패 → 직통 URL 폴백")
        return loadAndWait(directUrl, SEARCH_READY_JS, remaining(deadline), refererFor(directUrl))
    }

    /** 주소가 쿠팡 검색 결과 화면인지 */
    private fun isSearchUrl(url: String?): Boolean {
        val u = (url ?: "").trim().lowercase()
        if (u.isEmpty() || u == "about:blank") return false
        if (!u.contains("coupang.com")) return false
        return u.contains("/search") || u.contains("searchresult") ||
            u.contains("search?") || u.contains("?q=") || u.contains("&q=")
    }

    /**
     * 주소가 실제로 검색 화면이 될 때까지 기다린 뒤, 검색 결과 준비 신호까지 확인합니다.
     * (홈의 onPageFinished 만으로 성공으로 판단하던 v1.7 의 경쟁 상태를 막습니다)
     */
    private fun waitForSearchPage(deadline: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + minOf(25_000L, remaining(deadline))
        while (SystemClock.elapsedRealtime() < end) {
            // v2.4: 메인 프레임 네트워크 오류면 검색 화면 주소를 기다리지 않고 바로 실패로 돌립니다.
            if (onErrorPage()) {
                BridgeState.log("검색 화면 대기 중단 · " + pageErrorLine())
                return false
            }
            val state = evalJson(PAGE_STATE_JS)
            val href = state?.optString("href").orEmpty()
            if (isSearchUrl(href)) {
                return waitForReady(SEARCH_READY_JS, deadline)
            }
            sleepQuietly(400)
        }
        return false
    }

    /**
     * 지금 화면이 그 상품(pid)의 상세 화면인지 판단합니다.
     *
     * v2.3: 실기기(0064/0065)에서 `lastPageUrl` 은 이미 그 상품 상세인데,
     *   방금 던진 PAGE_STATE_JS 가 아직 이전 페이지 DOM 문맥에서 실행되어 href 가 이전 주소로
     *   나오는 바람에 정상 착지를 `not_product_page` 로 오판했습니다.
     *   → 호출 전에 잡아 둔 pageSeq(sinceSeq) 이후 onPageFinished 로 그 상품 URL 에 착지했고
     *     문서 로딩(readyState)이 끝났다면 정상으로 인정합니다.
     *     (sinceSeq 를 주지 않으면 pageSeq 조건 없이 lastPageUrl 만 확인합니다.)
     */
    private fun isOnProductPage(pid: String, sinceSeq: Int = -1): Boolean {
        if (pid.isEmpty()) return true
        val state = evalJson(PAGE_STATE_JS)
        val liveHref = state?.optString("href").orEmpty()
        if (isProductDetailUrl(liveHref, pid)) return true

        // v2.8: 화면이 이미 쿠팡 홈으로 튕겼다면, onPageFinished 로 남은 lastPageUrl(상품 주소)을 근거로
        //   상세라고 인정하지 않습니다. 예전에는 이것 때문에 홈 화면을 상품으로 착각해
        //   ok:true + 홈 피드의 엉뚱한 가격을 돌려줬습니다(실기기 job_20261213_213748_0119).
        if (liveHref.isNotEmpty() && isCoupangHomeUrl(liveHref)) {
            lastBounceUrl = liveHref
            BridgeState.log("상품 딥링크가 홈으로 튕겼습니다 → " + liveHref)
            return false
        }

        // 이전 페이지 DOM 의 href 를 읽은 경우: onPageFinished 로 확정된 마지막 주소를 확인합니다.
        if (sinceSeq >= 0 && pageSeq <= sinceSeq) return false
        if (!isProductDetailUrl(lastPageUrl, pid)) return false

        // 문서 전환이 끝났는지(readyState != loading) 잠깐 기다립니다.
        val end = SystemClock.elapsedRealtime() + minOf(3_000L, deadlineLeft().coerceAtLeast(1_000L))
        while (SystemClock.elapsedRealtime() < end) {
            val s = evalJson(PAGE_STATE_JS)
            val href = s?.optString("href").orEmpty()
            if (isProductDetailUrl(href, pid)) return true
            // v2.8: 기다리는 사이에도 홈으로 튕기면 바로 실패로 확정합니다.
            if (isCoupangHomeUrl(href)) {
                lastBounceUrl = href
                return false
            }
            val ready = s?.optString("ready").orEmpty()
            if (ready.isNotEmpty() && ready != "loading") {
                // 이번 작업에서 홈으로 튕긴 적이 있거나, 화면이 검색 결과라면 상품으로 보지 않습니다.
                if (lastBounceUrl != null) return false
                if (isSearchUrl(href)) return false
                return true
            }
            sleepQuietly(250)
        }
        // 끝내 readyState 를 읽지 못했더라도, 착지 주소가 그 상품 상세로 확정됐으면 통과시킵니다.
        return lastBounceUrl == null && isProductDetailUrl(lastPageUrl, pid)
    }

    /** 상품 상세가 아니면 URL 로 직접 한 번 더 열어 봅니다. */
    private fun ensureOnProductPage(pid: String, targetUrl: String, readyJs: String, deadline: Long): Boolean {
        BridgeState.log("상품 상세가 아닙니다(" + lastPageUrl + ") → URL 직접 이동: " + pid)
        val referer = refererFor(targetUrl)
        val ok = loadAndWait(targetUrl, readyJs, remaining(deadline), referer, stopOnHomeBounce = true)
        val onProduct = ok && isOnProductPage(pid)
        noteAttempt("ensure", targetUrl, referer, onProduct)
        return onProduct
    }

    /**
     * 상세/담기: 지금 화면에 그 상품 링크가 있으면 클릭해서 들어가고(Referer 유지),
     * 없으면 홈을 거쳐 Referer 헤더를 붙여 이동한다.
     *
     * v1.7: 이미 그 상품 상세 화면이면 링크를 다시 찾아 누르지 않고 그대로 씁니다.
     *   상세 화면 안에는 "새 상품 (9) / 반품 (1) 최저 4,820원 >" 처럼 같은 상품 번호를 품은
     *   부가 링크(/vp/products/PID/item/{itemId}/offerList)가 늘 있어, 예전에는 그것을 눌러
     *   다른 판매자 목록(offerList)으로 새고 거기서 담기 버튼을 찾다 실패했습니다.
     */
    private fun navigateToProduct(
        targetUrl: String,
        productId: String,
        readyJs: String,
        deadline: Long,
        itemKey: String = ""
    ): Boolean {
        // v2.8: 이번 작업의 이동 시도 기록을 새로 시작합니다.
        attempts.clear()
        lastBounceUrl = null
        val state = evalJson(PAGE_STATE_JS)
        val onCoupang = state != null && state.optBoolean("on_coupang") && !state.optBoolean("blocked")
        val currentHref = state?.optString("href").orEmpty().ifEmpty { lastPageUrl }

        // 1) 이미 그 상품 상세 화면이면 추가 링크 클릭 없이 그대로 진행합니다.
        if (onCoupang && isProductDetailUrl(currentHref, productId)) {
            BridgeState.log("이미 해당 상품 상세 페이지에 있습니다: " + productId)
            // 이미 열린 화면이라 준비 신호는 바로 나와야 합니다. 10초 안에 안 나오면 그 화면을 믿지 않고 새로 엽니다.
            // (v2.3: 15초 → 10초. 이 대기 + 재로드(25초)가 겹치면 한 작업이 40초를 넘겼습니다)
            val quick = SystemClock.elapsedRealtime() + minOf(10_000L, remaining(deadline))
            if (waitForReady(readyJs, quick)) return true
            BridgeState.log("이미 상세 화면이지만 준비 신호가 없습니다 → URL 직접 이동으로 다시 엽니다: " + productId)
            return loadAndWait(targetUrl, readyJs, remaining(deadline), refererFor(targetUrl), stopOnHomeBounce = true)
        }

        // 2) 지금 화면(검색 결과 등)에 이 상품의 "카드형 상세 링크"가 있으면 그것만 클릭합니다.
        //   v2.12: 옵션 번호(itemId/vendorItemId)를 지정받았다면 카드 클릭을 건너뜁니다.
        //     홈 피드 카드는 자기 vendorItemId 를 달고 있어(예: HOME_PERSONALIZED_ADS 카드 → vendorItemId=91961118273)
        //     클릭 한 번에 요청한 옵션이 다른 판매자 것으로 덮어쓰입니다(실기기 job_20261215_064256_0160).
        if (itemKey.isNotEmpty() && onCoupang) {
            BridgeState.log("옵션 번호 지정 → 화면 내 카드 클릭 생략(직접 이동): " + itemKey)
        } else if (onCoupang && productId.isNotEmpty()) {
            val seq = pageSeq
            val beforeHref = state!!.optString("href")
            val linkJs = PRODUCT_LINK_JS
                .replace("__PID__", productId)
                .replace("__ITEM_KEY__", if (itemKey.isEmpty()) "__NO_KEY__" else itemKey)
            val click = evalJson(linkJs)
            if (click != null && click.optBoolean("clicked")) {
                BridgeState.log("화면 내 상품 링크 클릭 → " + productId)
                if (waitForMove(seq, beforeHref, minOf(20_000L, remaining(deadline)))) {
                    val landed = evalJson(PAGE_STATE_JS)?.optString("href").orEmpty()
                        .ifEmpty { lastPageUrl }
                    if (isProductDetailUrl(landed, productId)) {
                        // v2.8: 카드 클릭도 홈으로 튕길 수 있으므로 홈 착지는 바로 실패로 봅니다.
                        val readyNow = waitForReady(readyJs, deadline, stopOnHomeBounce = true)
                        if (readyNow && isOnProductPage(productId)) return true
                        BridgeState.log("화면 내 링크 클릭 후 상세 확인 실패 → " + landingUrl())
                    } else {
                        BridgeState.log("링크 클릭이 상세 화면이 아닌 곳으로 샜습니다 → " + landed)
                    }
                } else {
                    BridgeState.log("링크 클릭 이동 실패 → URL 직접 이동")
                }
            } else if (click != null) {
                BridgeState.log(
                    "화면 내 상품 링크 없음(" + click.optString("reason") +
                        ", offerList 등 부가 링크 " + click.optInt("skipped") + "개 제외) → URL 직접 이동"
                )
            }
        }

        openHomeIfNeeded(deadline)

        // 3) v2.8: 직접 이동 — Referer 는 **대상과 같은 호스트**여야 합니다.
        //   예전에는 호스트가 www 로 바뀌었는데도 m.coupang.com 을 Referer 로 붙여 딥링크를 직접 점프했고,
        //   쿠팡이 그 요청을 홈(`https://www.coupang.com/`)으로 돌려보냈습니다.
        val directReferer = refererFor(targetUrl)
        BridgeState.log("상품 페이지 이동(direct) → " + productId + " · Referer " + directReferer)
        var ok = loadAndWait(targetUrl, readyJs, remaining(deadline), directReferer, stopOnHomeBounce = true)
        var onProduct = ok && isOnProductPage(productId)
        noteAttempt("direct", targetUrl, directReferer, onProduct)
        if (onProduct) return true

        // 4) v2.8: 홈/검색으로 튕겼다면 "상품번호로 검색 → 결과 카드 클릭"(사람이 하는 방식)으로 우회합니다.
        //   검색 결과 화면은 같은 조건에서도 정상적으로 열렸기 때문에 유일하게 통과하는 경로입니다.
        if (productId.isNotEmpty() && canRetryNav(deadline)) {
            if (navigateToProductViaSearch(productId, readyJs, deadline)) return true
        }

        // 5) 그래도 상세가 아니라면 반대 호스트(m ↔ www)로 한 번 더 시도합니다.
        val alt = alternateHostUrl(targetUrl)
        if (alt != null && canRetryNav(deadline)) {
            val altReferer = refererFor(alt)
            BridgeState.log("상품 페이지 이동(alt_host) → " + alt)
            ok = loadAndWait(alt, readyJs, remaining(deadline), altReferer, stopOnHomeBounce = true)
            onProduct = ok && isOnProductPage(productId)
            noteAttempt("alt_host", alt, altReferer, onProduct)
            if (onProduct) return true
        }
        return false
    }

    /** 남은 시간이 아직 쓸 만한지(재시도 판단) */
    private fun canRetryNav(deadline: Long): Boolean =
        !timeUp() && SystemClock.elapsedRealtime() < deadline && deadlineLeft() > ENSURE_MIN_MS

    /**
     * v2.8: 상품번호로 검색한 뒤 결과 카드의 상품 링크를 클릭해 상세로 들어갑니다.
     *
     * 쿠팡이 상품 딥링크(`/vp/products/{id}`) 직접 점프를 홈으로 리다이렉트할 때,
     * 검색 결과 화면과 그 안의 카드 링크 클릭은 계속 동작하므로 그 경로를 그대로 씁니다.
     * (Referer 도 검색 화면과 같은 호스트로 맞춥니다.)
     */
    private fun navigateToProductViaSearch(productId: String, readyJs: String, deadline: Long): Boolean {
        val searchUrl = SEARCH_URL_PREFIX + URLEncoder.encode(productId, "UTF-8") + "&channel=user&listSize=20"
        val referer = refererFor(searchUrl)
        BridgeState.log("상세 딥링크가 튕겨 검색 결과에서 카드 클릭으로 우회 → " + productId)
        val opened = loadAndWait(searchUrl, SEARCH_READY_JS, remaining(deadline), referer)
        val landed = landingUrl()
        if (!opened && !isSearchUrl(landed)) {
            noteAttempt("search", searchUrl, referer, false)
            return false
        }
        val seq = pageSeq
        val before = landed
        // 검색 결과 카드는 SPA 로 늦게 그려질 수 있어 6초까지 다시 찾아 봅니다.
        val clickDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 6_000L)
        var click: JSONObject? = null
        while (SystemClock.elapsedRealtime() < clickDeadline) {
            // v2.12: 이 경로는 직접 이동이 막혔을 때의 구조 경로라, 카드 링크의 옵션 번호로는 제한하지 않습니다.
            //   대신 착지한 옵션 번호를 attempts 에 남깁니다(noteAttempt).
            click = evalJson(
                PRODUCT_LINK_JS
                    .replace("__PID__", productId)
                    .replace("__ITEM_KEY__", "__NO_KEY__")
            )
            if (click != null && click.optBoolean("clicked")) break
            sleepQuietly(600)
        }
        if (click == null || !click.optBoolean("clicked")) {
            BridgeState.log("검색 결과에 그 상품 카드가 없습니다(" + (click?.optString("reason") ?: "no_result") + ") → " + productId)
            noteAttempt("search_click", searchUrl, referer, false)
            return false
        }
        BridgeState.log("검색 결과 카드 클릭 → " + productId)
        val moved = waitForMove(seq, before, minOf(15_000L, remaining(deadline)).coerceAtLeast(3_000L))
        var onProduct = false
        if (moved) {
            val productDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 12_000L)
            waitForReady(readyJs, productDeadline, stopOnHomeBounce = true, sinceSeq = seq)
            onProduct = isOnProductPage(productId, seq)
        }
        noteAttempt("search_click", searchUrl, referer, onProduct)
        return onProduct
    }

    /** 대상 URL 과 같은 호스트의 Referer. www/coupang.com → 데스크톱 홈, 그 외 → 모바일 홈. */
    private fun refererFor(url: String): String {
        val host = hostOf(url) ?: return REFERER_URL
        return if (host == "www.coupang.com" || host == "coupang.com") DESKTOP_HOME_URL else REFERER_URL
    }

    /** 같은 상품의 반대 호스트 주소(m ↔ www) */
    private fun alternateHostUrl(url: String): String? {
        val host = hostOf(url) ?: return null
        return when (host) {
            "m.coupang.com" -> url.replaceFirst("https://m.coupang.com", "https://www.coupang.com")
            "www.coupang.com" -> url.replaceFirst("https://www.coupang.com", "https://m.coupang.com")
            "coupang.com" -> url.replaceFirst("https://coupang.com", "https://www.coupang.com")
            else -> null
        }
    }

    /**
     * v2.8: 쿠팡 **홈(루트)** 주소인지. 상품 딥링크가 홈으로 튕겼는지 판단하는 기준입니다.
     * (검색 결과 `/np/search`, 상세 `/vp/products/{id}` 는 홈이 아닙니다.)
     */
    private fun isCoupangHomeUrl(url: String?): Boolean {
        val u = (url ?: "").trim()
        if (u.isEmpty() || u == "about:blank") return false
        val host = hostOf(u) ?: return false
        if (host != "coupang.com" && !host.endsWith(".coupang.com")) return false
        val path = try {
            java.net.URI(u).path ?: ""
        } catch (e: Exception) {
            ""
        }
        return path.isEmpty() || path == "/"
    }

    /** 지금 화면의 실제 주소(라이브 location.href, 읽지 못하면 onPageFinished 로 남은 주소) */
    private fun landingUrl(): String {
        val href = evalJson(PAGE_STATE_JS)?.optString("href").orEmpty()
        return href.ifEmpty { lastPageUrl }
    }

    /** 이동 시도 한 건을 attempts[] 에 남깁니다(다음 진단에 그대로 쓰입니다). */
    private fun noteAttempt(how: String, url: String, referer: String?, onProduct: Boolean) {
        val landed = landingUrl()
        val bounced = isCoupangHomeUrl(landed)
        if (bounced) lastBounceUrl = landed
        try {
            val a = JSONObject()
            a.put("how", how)
            a.put("url", url)
            a.put("referer", referer ?: JSONObject.NULL)
            a.put("landed", landed)
            // v2.12: 착지 주소의 itemId/vendorItemId (요청 옵션과 비교용)
            a.put("item_ids", itemIdsIn(landed).joinToString(","))
            a.put("bounced", bounced)
            a.put("on_product", onProduct)
            if (attempts.size < 8) attempts.add(a)
        } catch (e: Exception) {
            Log.w(TAG, "attempts 기록 실패: " + e.message)
        }
    }

    private fun attemptsJson(): JSONArray {
        val arr = JSONArray()
        for (a in attempts) arr.put(a)
        return arr
    }

    /**
     * v2.8: 상세로 가지 못한 결과. "이동 실패"와 "쿠팡이 홈으로 돌려보냄(bounce)"을 구분하고
     * 시도한 경로(attempts)를 함께 담아 다음 진단이 바로 되게 합니다.
     */
    private fun notProductError(type: String, started: Long, pid: String): JSONObject {
        val landed = landingUrl()
        val bounceUrl = lastBounceUrl
        val bounced = isCoupangHomeUrl(landed) || bounceUrl != null
        val message = if (bounced) {
            "상품 상세로 이동하지 못했습니다. 쿠팡이 상세 주소를 홈으로 리다이렉트했습니다(현재: " +
                landed + "). 직접 이동·상품번호 검색 후 카드 클릭·다른 호스트 재시도를 모두 시도했습니다."
        } else {
            "상품 상세 화면으로 이동하지 못했습니다(현재: " + landed + ")"
        }
        val o = error(type, "not_product_page", started, message)
        o.put("product_id", pid)
        o.put("final_url", landed)
        o.put("bounce", bounced)
        o.put("bounce_url", bounceUrl ?: JSONObject.NULL)
        o.put("attempts", attemptsJson())
        BridgeState.log(type + " 실패 · " + message)
        return o
    }

    /**
     * 지금 화면이 "그 상품"의 상세 화면인지 판단합니다(v1.7).
     * 같은 상품 번호를 품고 있어도 /item/…/offerList(다른 판매자), 리뷰, Q&A, 판매자 화면은 상세로 보지 않습니다.
     */
    private fun isProductDetailUrl(url: String?, productId: String): Boolean {
        val u = (url ?: "").trim().lowercase()
        val pid = productId.trim().lowercase()
        if (u.isEmpty() || pid.isEmpty()) return false
        if (!pid.all { it in '0'..'9' }) return false
        if (!u.contains("coupang.com")) return false
        if (u.contains("offerlist") || u.contains("/item/") || u.contains("/review") ||
            u.contains("/qna") || u.contains("/vendor")
        ) return false
        return Regex("/(?:vp|vm|vq|np)/products/" + pid + "(?![0-9])").containsMatchIn(u)
    }

    private fun resolveProductUrl(
        productId: String?,
        url: String?,
        itemId: String? = null,
        vendorItemId: String? = null
    ): String? {
        val key = firstItemId(itemId, vendorItemId)
        val base = if (!url.isNullOrBlank()) {
            if (!url.startsWith("http")) return null
            url
        } else {
            val id = productId?.trim() ?: return null
            if (id.isEmpty() || !id.all { it.isDigit() }) return null
            PRODUCT_URL_PREFIX + id
        }
        if (key.isEmpty()) return base
        if (Regex("[?&](?:itemId|vendorItemId|item_id|vendor_item_id)=").containsMatchIn(base)) return base
        return base + (if (base.contains("?")) "&" else "?") + "itemId=" + key + "&vendorItemId=" + key
    }

    /**
     * v2.12: 주소에 붙은 itemId / vendorItemId 값들.
     *   요청한 옵션 번호가 그대로 쓰였는지 비교하는 데 씁니다.
     */
    private fun itemIdsIn(url: String?): List<String> {
        val u = url ?: return emptyList()
        return Regex("[?&](?:vendorItemId|itemId)=([0-9]+)", RegexOption.IGNORE_CASE)
            .findAll(u).map { it.groupValues[1] }.toList()
    }

    /**
     * v2.12: 요청한 옵션 번호와 착지 주소가 어긋났는지.
     *   주소에 옵션 번호가 없으면(쿠팡이 기본 옵션으로 정리한 경우) 어긋남으로 보지 않습니다.
     */
    private fun itemKeyDiffers(url: String?, key: String): Boolean {
        if (key.isEmpty()) return false
        val ids = itemIdsIn(url)
        if (ids.isEmpty()) return false
        return ids.none { it == key }
    }

    /** 옵션 번호(itemId / vendorItemId) 중 쓸 수 있는 하나를 고릅니다. */
    private fun firstItemId(itemId: String?, vendorItemId: String?): String {
        val v = (vendorItemId ?: "").trim()
        if (v.isNotEmpty() && v.all { it.isDigit() }) return v
        val i = (itemId ?: "").trim()
        if (i.isNotEmpty() && i.all { it.isDigit() }) return i
        return ""
    }

    /**
     * v2.9: 요청한 옵션("500ml, 24개" 같은 이름)으로 화면을 맞춥니다.
     *
     * 이미 그 옵션이 선택돼 있으면 그대로 성공, `<select>` 목록이면 값을 바꾸고,
     * 목록 항목(`li`/`button`/`a`/`[role=option]`)이면 그 항목을 클립합니다.
     * 목록이 닫혀 있어 "옵션 선택" 버튼만 보이면 한 번 열어 다시 찾아봅니다.
     */
    private fun applyOption(
        option: String?,
        itemId: String?,
        productId: String?,
        deadline: Long,
        readyJs: String
    ): JSONObject {
        val want = (option ?: "").trim()
        val info = JSONObject()
        info.put("requested", want)
        if (itemId != null && itemId.isNotEmpty()) info.put("item_id", itemId)
        if (want.isEmpty()) {
            // 옵션 번호만 받은 경우: 주소(?itemId=)로 이미 그 옵션 페이지를 열었으므로 따로 누를 것이 없습니다.
            info.put("selected", false)
            info.put("reason", "item_id_only")
            return info
        }

        val js = OPTION_SELECT_JS
            .replace("__OPTION__", JSONObject.quote(want))
            .replace("__ITEM_ID__", JSONObject.quote(itemId ?: ""))
            .replace("__PRODUCT_ID__", JSONObject.quote(productId ?: ""))
        val limit = minOf(deadline, SystemClock.elapsedRealtime() + OPTION_SELECT_BUDGET_MS)
        var attempts = 0
        var last: JSONObject? = null
        while (SystemClock.elapsedRealtime() < limit && attempts < OPTION_SELECT_TRIES) {
            attempts++
            val res = evalJson(js)
            if (res != null) {
                last = res
                if (res.optBoolean("selected")) {
                    info.put("selected", true)
                    info.put("label", res.optString("label"))
                    info.put("via", res.optString("via"))
                    if (res.has("price") && !res.isNull("price")) info.put("price", res.optInt("price"))
                    info.put("attempts", attempts)
                    info.put("reflected", true)
                    BridgeState.log("옵션 선택 → " + res.optString("label") + " (" + res.optString("via") + ")")
                    // 옵션을 고르면 화면이 다시 그려지거나 주소가 ?itemId= 로 바뀔 수 있어 짧게 기다립니다.
                    sleepQuietly(900)
                    val readyDeadline = minOf(deadline, SystemClock.elapsedRealtime() + OPTION_READY_WAIT_MS)
                    waitForReady(readyJs, readyDeadline)
                    return info
                }
            }
            sleepQuietly(700)
        }
        info.put("selected", false)
        info.put("attempts", attempts)
        if (last != null) {
            info.put("reason", last.optString("reason"))
            if (last.optString("label").isNotEmpty()) info.put("label", last.optString("label"))
        }
        BridgeState.log("옵션을 고르지 못했습니다: " + want + " (" + info.optString("reason") + ")")
        return info
    }

    /** 옵션 결과를 product/cart_add 결과 JSON 에 붙입니다. */
    private fun attachOption(out: JSONObject, info: JSONObject) {
        if (info.length() == 0) return
        out.put("option_requested", info.optString("requested"))
        out.put("option_selected", info.optBoolean("selected"))
        out.put("selected_option", info.optString("label"))
        if (info.optString("via").isNotEmpty()) out.put("option_via", info.optString("via"))
        if (info.has("attempts")) out.put("option_attempts", info.optInt("attempts"))
        if (info.has("price") && !info.isNull("price")) out.put("option_price", info.optInt("price"))
        if (info.optString("reason").isNotEmpty()) out.put("option_reason", info.optString("reason"))
    }

    private fun extractProductId(url: String): String {
        val marker = "/vp/products/"
        val idx = url.indexOf(marker)
        if (idx < 0) return ""
        val rest = url.substring(idx + marker.length)
        return rest.takeWhile { it.isDigit() }
    }

    private fun hostOf(url: String): String? {
        return try {
            java.net.URI(url).host?.lowercase()
        } catch (e: Exception) {
            null
        }
    }

    private fun elapsed(started: Long): Int = (SystemClock.elapsedRealtime() - started).toInt()

    // ------------------------------------------------------------------
    // v2.4: 메인 프레임 네트워크 오류 (chrome-error://)
    // ------------------------------------------------------------------

    /** 새 페이지 로드를 시작할 때 이전 오류 기록을 지웁니다. */
    private fun resetPageError() {
        lastMainFrameError = null
        // 이전 오류 페이지 주소가 남아 있으면 다음 판정을 잘못 오염시키므로 함께 비웁니다.
        if (lastPageUrl.startsWith(ERROR_PAGE_PREFIX)) lastPageUrl = ""
    }

    /** 지금 화면이 메인 프레임 네트워크 오류(오류 페이지)인지 */
    private fun onErrorPage(): Boolean =
        lastMainFrameError != null || lastPageUrl.startsWith(ERROR_PAGE_PREFIX)

    /** 로그·결과에 실을 오류 한 줄 */
    private fun pageErrorLine(): String {
        val e = lastMainFrameError
        if (e != null) return e.oneLine()
        return "chrome-error 오류 페이지로 떨어졌습니다(네트워크 사용 불가)"
    }

    /**
     * v2.4: 네트워크 오류로 중단됐을 때의 결과.
     * `stage=network_error` 이고 `error` 필드에 원인(설명·코드·URL)을 담아, 큐가 70초를 기다리지 않고
     * 바로 실패로 처리하고 다음 작업으로 넘어갈 수 있게 합니다.
     */
    private fun networkError(type: String, started: Long, retried: Boolean, subject: String = ""): JSONObject {
        val e = lastMainFrameError
        val message = "네트워크 오류로 페이지를 열지 못했습니다: " + pageErrorLine() +
            (if (retried) " · 1회 재시도 후에도 같음" else " · 남은 시간이 적어 재시도 없음")
        val o = error(type, "network_error", started, message)
        o.put("network_error", true)
        o.put("error_code", if (e != null) e.code else JSONObject.NULL)
        o.put("error_description", e?.description ?: "")
        o.put("error_url", e?.url ?: lastPageUrl)
        o.put("network_retry", retried)
        if (subject.isNotBlank()) o.put("subject", subject)
        BridgeState.log(type + " 중단 · " + message)
        return o
    }

    /**
     * v2.4: 네트워크 오류로 멈췄을 때 한 번만 다시 시도합니다.
     *  · 마감 여유가 NET_RETRY_MIN_MS 보다 적으면 재시도 없이 바로 실패로 되돌립니다(큐 정체 방지).
     *  · 재시도는 1.5초만 쉬었다가 같은 이동을 한 번 더 거는 것으로 끝냅니다.
     */
    private inline fun retryOnNetworkError(block: () -> Boolean): Pair<Boolean, Boolean> {
        if (!onErrorPage()) return block() to false
        BridgeState.log("메인 프레임 네트워크 오류 → " + pageErrorLine())
        if (deadlineLeft() <= NET_RETRY_MIN_MS) return false to false
        BridgeState.log("네트워크 오류 · 1.5초 후 1회 재시도")
        sleepQuietly(NET_RETRY_DELAY_MS)
        resetPageError()
        val ok = block()
        return ok to true
    }

    private fun error(type: String, stage: String, started: Long, message: String): JSONObject {
        val o = JSONObject()
        o.put("ok", false)
        o.put("type", type)
        o.put("stage", stage)
        o.put("error", message)
        o.put("url", lastPageUrl)
        o.put("elapsed_ms", elapsed(started))
        return o
    }

    /** 메인 스레드에 evaluateJavascript 를 던지고 결과를 기다립니다. */
    private fun evalScript(js: String): String? {
        if (destroyed) return null
        val holder = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        main.post {
            try {
                webView.evaluateJavascript(js) { value ->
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

    /** evaluateJavascript 는 문자열을 JSON 인용부호로 감싸서 돌려줍니다. */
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

    // ------------------------------------------------------------------
    // 페이지 안에서 실행되는 JS
    // ------------------------------------------------------------------

    /**
     * v2.3: 검색 결과 화면 준비 신호.
     *   예전에는 `a[href*="/vp/products/"]` 하나만 있어도 1 을 돌려줘서, 검색 결과로 이동하는
     *   35~42ms 짜리 첫 순간에 홈(또는 이전 화면)의 추천 캐러셀 링크를 읽고 결과로 확정해 버렸습니다.
     *   → 1) 주소가 실제 검색 결과 화면(/np/search · /nm/search)이고
     *      2) 검색 결과 항목(li.search-product / ProductUnit …)이나
     *         "상품이 없습니다"·"사용권한" 같은 종결 문구가 뜬 뒤에만 1 을 돌려줍니다.
     *   범용 `a[href*="/vp/products/"]` 검사는 뺐습니다.
     */
    private val SEARCH_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var href = String(location.href || '');
            var path = String(location.pathname || '');
            if (!path) {
              var pm = href.match(/^https?:\/\/[^\/]+(\/[^?#]*)/i);
              path = pm ? String(pm[1] || '') : '';
            }
            var onSearch = path.indexOf('/np/search') >= 0 || path.indexOf('/nm/search') >= 0 ||
              path.indexOf('/searchResult') >= 0 || href.indexOf('searchResult') >= 0 ||
              /\/search(\/|\?|$)/.test(href);
            if (!onSearch) return 0;
            if (document.querySelector('li.search-product')) return 1;
            if (document.querySelector('li[class*="ProductUnit"], li[class*="productUnit"], li[class*="ProductCard"], li[class*="product-card"], li[class*="search-product"]')) return 1;
            var lists = document.querySelectorAll('#productList, ul[class*="productList"], ul[class*="product-list"], ul[class*="searchList"], ul[class*="search-list"]');
            for (var i = 0; i < lists.length && i < 4; i++) {
              if (lists[i].querySelector('a[href*="/vp/products/"], a[href*="/vm/products/"], a[href*="/np/products/"]')) return 1;
            }
            var body = document.body ? document.body.textContent : '';
            var title = document.title || '';
            if (title.indexOf('사용권한') >= 0) return 1;
            if (body.indexOf('사용권한이 없습니다') >= 0) return 1;
            if (body.indexOf('Access Denied') >= 0) return 1;
            if (body.indexOf('상품이 없습니다') >= 0) return 1;
            if (body.indexOf('검색결과가 없습니다') >= 0) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    private val SEARCH_JS = """
        (function () {
          try {
            var out = { ok: true, type: 'search', url: location.href, title: document.title, items: [] };
            if (!document.body) { out.blocked = true; out.block_reason = 'empty_page'; return JSON.stringify(out); }
            var bodyText = document.body.textContent || '';
            if (bodyText.indexOf('사용권한이 없습니다') >= 0 || bodyText.indexOf('Access Denied') >= 0 || bodyText.indexOf('비정상적인') >= 0) {
              out.blocked = true;
              out.block_reason = 'akamai';
            }

            var limit = __LIMIT__;
            var PCT_RE = /[0-9]+\s*%/;

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function hasAny(s, arr) { for (var i = 0; i < arr.length; i++) { if (s.indexOf(arr[i]) >= 0) return true; } return false; }
            function abs(href) {
              if (!href) return '';
              if (href.indexOf('http') === 0) return href;
              if (href.charAt(0) === '/') return 'https://www.coupang.com' + href;
              return '';
            }
            function isIconAlt(alt) {
              var t = norm(alt);
              if (t.length < 4) return true;
              var low = t.toLowerCase();
              if (/(^|[^a-z])ad([^a-z]|$)/i.test(low)) return true;
              return hasAny(t, ['로켓', '배송', '뱃지', '배지', 'badge', '추천', '광고', '아이콘', 'icon', '별점', '리뷰', '찜', '쿠팡', '이미지', '무료', '할인', '쿠폰', '판매자', '브랜드']);
            }

            // 상품 링크에서 가장 가까운 카드 컨테이너
            function cardOf(a) {
              return a.closest('li, article, [data-product-id], [class*="ProductUnit"], [class*="productUnit"], [class*="ProductCard"], [class*="product"]') || a.parentElement || a;
            }

            function amountsIn(text) {
              var res = [];
              var re = new RegExp('([0-9][0-9,]*)\\s*원', 'g');
              var mm;
              while ((mm = re.exec(text)) !== null) {
                res.push({ value: parseInt(mm[1].replace(/,/g, ''), 10), index: mm.index, end: mm.index + mm[0].length });
              }
              return res;
            }

            // 취소선 원가/정가 금액 수집
            function originAmounts(card) {
              var set = {};
              var nodes = card.querySelectorAll('del, s, [class*="origin"], [class*="Origin"], [class*="basePrice"], [class*="strike"], [class*="beforePrice"], [class*="originalPrice"], [class*="listPrice"], [class*="normalPrice"], [class*="consumerPrice"], [class*="oldPrice"], [style*="line-through"]');
              for (var i = 0; i < nodes.length && i < 16; i++) {
                var list = amountsIn(nodes[i].textContent || '');
                for (var j = 0; j < list.length; j++) { if (list[j].value) set[list[j].value] = true; }
              }
              return set;
            }

            function chooseMoney(text, exclude) {
              var t = String(text == null ? '' : text);
              var list = amountsIn(t);
              var prevEnd = -1;
              for (var i = 0; i < list.length; i++) {
                var a = list[i];
                if (!a.value) continue;
                var lineStart = t.lastIndexOf('\n', a.index) + 1;
                if (lineStart <= prevEnd) lineStart = prevEnd;
                var lead = norm(t.substring(lineStart, a.index));
                var after = t.substr(a.end, 12);
                prevEnd = a.end;
                if (exclude && exclude[a.value]) continue;
                // 금액 뒤에 할인율이 붙으면 그 금액은 정가입니다: "7,990원 37% 5,030원"
                if (/^\s*[0-9]{1,3}\s*%/.test(after)) continue;
                if (/^\s*%/.test(after)) continue;
                if (/(당|개당)\s*$/.test(lead)) continue;
                if (/[0-9]\s*(g|kg|ml|l|개|매|입|장|팩)\s*당\s*$/.test(lead)) continue;
                if (hasAny(lead, ['적립', '쿠폰', '배송비', '무료배송', '원가', '정가', '소비자가', '정상가', '최초가'])) continue;
                return a.value;
              }
              return null;
            }

            function nameOf(card, link) {
              var sels = [
                '.name', '[class*="productName"]', '[class*="ProductName"]', '[class*="product-name"]',
                '[class*="name"]', 'h2', 'h3', 'dt', '[class*="title"]'
              ];
              for (var i = 0; i < sels.length; i++) {
                var el = card.querySelector(sels[i]);
                if (!el) continue;
                var t = norm(el.textContent);
                if (t.length >= 2 && !/^[0-9,]+원?$/.test(t)) return t;
              }
              var imgs = card.querySelectorAll('img[alt]');
              for (var j = 0; j < imgs.length && j < 6; j++) {
                var alt = norm(imgs[j].getAttribute('alt'));
                if (alt && !isIconAlt(alt)) return alt;
              }
              if (link) {
                var la = norm(link.getAttribute('title') || link.getAttribute('aria-label') || '');
                if (la.length >= 4 && !isIconAlt(la)) return la;
              }
              // 카드 텍스트 줄 중 의미 있는 첫 긴 줄
              var lines = String(card.innerText || '').split(/\n+/);
              var firstAny = '';
              for (var k = 0; k < lines.length && k < 14; k++) {
                var s = norm(lines[k]);
                if (s.length < 5) continue;
                if (/[0-9][0-9,]*\s*원/.test(s) || PCT_RE.test(s)) continue;
                if (/^[\d,.\s]+$/.test(s)) continue;
                if (/^(무료배송|로켓배송|로켓프레시|내일도착|오늘도착|새벽도착|판매자|광고|적립|쿠폰|옵션|리뷰|별점)/.test(s)) continue;
                if (/(배송|도착 보장|별점|리뷰|판매자|적립|쿠폰)/.test(s)) continue;
                if (!firstAny) firstAny = s;
                if (s.length >= 8) return s;
              }
              return firstAny;
            }

            function priceOf(card) {
              var exclude = originAmounts(card);
              var cardAmounts = amountsIn(card.innerText || '');
              var distinct = {};
              var distinctCount = 0;
              for (var d = 0; d < cardAmounts.length; d++) {
                if (cardAmounts[d].value && !distinct[cardAmounts[d].value]) { distinct[cardAmounts[d].value] = true; distinctCount++; }
              }
              if (distinctCount <= 1) exclude = null;

              var sels = [
                'strong.price-value', '.price-value', '[class*="salePrice"]', '[class*="finalPrice"]',
                '[class*="priceValue"]', '[class*="Price"]', '[class*="price"]'
              ];
              for (var i = 0; i < sels.length; i++) {
                var els = card.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 8; j++) {
                  var cls = String(els[j].className || '');
                  if (/origin|base|strike|old|before|discount|rate|review|delivery|shipping|coupon|reward/i.test(cls)) continue;
                  var v = chooseMoney(els[j].innerText || els[j].textContent || '', exclude);
                  if (v) return v;
                }
              }
              var v = chooseMoney(card.innerText || '', exclude);
              if (v) return v;
              return chooseMoney(card.innerText || '', null);
            }

            function isRocket(card) {
              var t = card.innerText || '';
              if (t.indexOf('로켓') >= 0) return true;
              var cls = String(card.className || '');
              if (/rocket/i.test(cls)) return true;
              var imgs = card.querySelectorAll('img');
              for (var i = 0; i < imgs.length && i < 8; i++) {
                var s = norm((imgs[i].getAttribute('alt') || '') + ' ' + (imgs[i].getAttribute('src') || ''));
                if (/로켓|rocket/i.test(s)) return true;
              }
              return card.querySelector('[class*="rocket"], [class*="Rocket"]') !== null;
            }

            function imgOf(a, card) {
              var img = a.querySelector('img') || card.querySelector('img');
              if (!img) return '';
              var src = img.getAttribute('src') || img.getAttribute('data-img-src') || '';
              if (src.indexOf('//') === 0) src = 'https:' + src;
              return src;
            }

            // v2.9: 카드 링크의 옵션 번호(itemId/vendorItemId)를 버리지 않습니다.
            //   검색 카드는 같은 상품번호라도 "그 옵션"의 주소(?itemId=…)를 달고 있고,
            //   이걸 잃으면 상세를 열었을 때 기본 옵션(예: 350ml 24개)으로 떨어집니다.
            function itemIdOf(href, node, a) {
              var t = String(href || '');
              var mm = t.match(/[?&](?:itemId|vendorItemId|item_id|vendor_item_id)=(\d+)/i);
              if (mm) return mm[1];
              var holders = [node, a];
              for (var i = 0; i < holders.length; i++) {
                var el = holders[i];
                if (!el || !el.getAttribute) continue;
                var keys = ['data-item-id', 'data-vendor-item-id', 'data-itemid', 'data-vendoritemid'];
                for (var k = 0; k < keys.length; k++) {
                  var v = el.getAttribute(keys[k]);
                  if (v && /^[0-9]+$/.test(String(v))) return String(v);
                }
              }
              return '';
            }

            function itemFrom(a, node) {
              var href = a ? (a.getAttribute('href') || '') : '';
              var pm = href.match(/\/(?:v[mqp]|np)\/products\/(\d+)/);
              var pid = pm ? pm[1] : '';
              if (!pid && a) pid = a.getAttribute('data-product-id') || '';
              if (!pid && node) pid = node.getAttribute('data-product-id') || node.getAttribute('data-id') || '';
              if (!pid && !href) return null;
              var card = node || cardOf(a);
              var id = norm(pid);
              if (id && !/^[0-9]+$/.test(id)) id = '';
              var itemId = itemIdOf(href, node, a);
              var itemUrl = id ? ('https://www.coupang.com/vp/products/' + id) : abs(href);
              if (itemId && id) itemUrl += '?itemId=' + itemId + '&vendorItemId=' + itemId;
              return {
                product_id: id,
                item_id: itemId,
                vendor_item_id: itemId,
                name: nameOf(card, a),
                price: priceOf(card),
                rocket: isRocket(card),
                url: itemUrl,
                image: a ? imgOf(a, card) : imgOf(card, card)
              };
            }

            // ------------------------------------------------------------------
            // v2.3: 검색 결과 수집
            //   최근 본 상품·추천 캐러셀(120x120ex 위젯 등)은 검색 결과가 아닙니다.
            //   예전에는 문서 전체의 /vp/products/ 링크를 순서대로 긁어, 결과 목록이 그려지기 전에
            //   맨 위 추천 위젯의 상품(35~42ms)을 결과로 돌려줬습니다.
            //   → 1) 실제 결과 목록(li.search-product / ProductUnit …) - 위젯 제외
            //     2) 못 찾으면 결과 리스트 컨테이너(#productList / ul[class*=productList] …)
            //     3) 그래도 없으면 문서 전체 링크 중 추천·최근본 위젯 밖의 것
            // ------------------------------------------------------------------
            function widgetZone(el) {
              var p = el;
              for (var i = 0; i < 8 && p; i++) {
                var tag = String(p.tagName || '').toUpperCase();
                if (tag === 'BODY' || tag === 'HTML') break;
                var c = String(p.className || '') + ' ' + String(p.id || '');
                if (/recommend|recent|carousel|swiper|slick|banner|sponsor|related|also-?viewed|기획전|최근\s*본|추천/i.test(c)) return true;
                if (tag === 'UL' || tag === 'OL') break;
                p = p.parentElement;
              }
              return false;
            }
            function anchorsIn(node) {
              if (!node || !node.querySelectorAll) return [];
              return node.querySelectorAll('a[href*="/vp/products/"], a[href*="/vm/products/"], a[href*="/np/products/"]');
            }
            function pushItem(a, node) {
              if (out.items.length >= limit) return;
              var item = itemFrom(a, node);
              if (!item) return;
              var key = item.product_id || item.url;
              if (!key) return;
              if (seen[key] !== undefined) {
                var prev = out.items[seen[key]];
                if ((!prev.name || prev.name.length < 2) && item.name) prev.name = item.name;
                if (!prev.price && item.price) prev.price = item.price;
                if (prev.rocket !== true && item.rocket === true) prev.rocket = true;
                if (!prev.image && item.image) prev.image = item.image;
                // v2.9: 같은 상품번호의 카드가 여러 장이면 옵션 주소(?itemId=)가 있는 쪽을 남깁니다.
                if (!prev.item_id && item.item_id) {
                  prev.item_id = item.item_id;
                  prev.vendor_item_id = item.vendor_item_id;
                  prev.url = item.url;
                }
                return;
              }
              seen[key] = out.items.length;
              out.items.push(item);
            }

            var seen = {};
            var skippedWidgets = 0;
            var LIM_SEL = 'li.search-product, li[class*="ProductUnit"], li[class*="productUnit"], li[class*="ProductCard"], li[class*="product-card"], li[class*="search-product"]';

            // 1) 실제 검색 결과 목록
            var lis = document.querySelectorAll(LIM_SEL);
            out.result_nodes = lis.length;
            for (var i = 0; i < lis.length && out.items.length < limit; i++) {
              if (widgetZone(lis[i])) { skippedWidgets++; continue; }
              var a1 = anchorsIn(lis[i])[0] || lis[i].querySelector('a[href*="/products/"]');
              pushItem(a1, lis[i]);
            }

            // 2) 클래스명이 낯설어 li 를 못 찾았을 때: 결과 리스트 컨테이너 안의 링크
            if (out.items.length === 0) {
              var lists = document.querySelectorAll('#productList, ul[class*="productList"], ul[class*="product-list"], div[class*="productList"], div[class*="product-list"], ul[class*="searchList"], ul[class*="search-list"], [class*="searchResult"], [class*="search-result"]');
              for (var li2 = 0; li2 < lists.length && out.items.length < limit; li2++) {
                if (widgetZone(lists[li2])) { skippedWidgets++; continue; }
                var as2 = anchorsIn(lists[li2]);
                for (var ai = 0; ai < as2.length && out.items.length < limit; ai++) {
                  if (widgetZone(as2[ai])) { skippedWidgets++; continue; }
                  pushItem(as2[ai], null);
                }
              }
            }

            // 3) 그래도 없으면: 문서 전체 링크 중 추천·최근본 위젯 밖의 것
            if (out.items.length === 0) {
              var anchors = document.querySelectorAll('a[href*="/vp/products/"], a[href*="/vm/products/"], a[href*="/np/products/"]');
              out.scanned = anchors.length;
              for (var k = 0; k < anchors.length && out.items.length < limit; k++) {
                if (widgetZone(anchors[k])) { skippedWidgets++; continue; }
                pushItem(anchors[k], null);
              }
            }
            out.widget_skipped = skippedWidgets;

            out.count = out.items.length;
            out.is_search = /\/search|searchresult/i.test(String(location.href || '')) ||
              document.querySelector('li.search-product') !== null;
            if (out.count === 0 && !out.blocked) {
              out.note = '검색 결과 요소를 찾지 못했습니다(쿠팡 DOM 변경 또는 차단 페이지).';
            }
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, type: 'search', error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * 담기 버튼 탐색기 (v1.6)
     *   실기기(모바일 쿠팡) 하단 고정 구매 바의 "장바구니 담기" 는 button/a 가 아니라 div/span 일 수 있고,
     *   상품 설명·추천 링크가 수백 개라 앞쪽 600개만 훑던 예전 방식은 하단 바까지 닿지 못했습니다.
     *   - 버튼/링크는 개수 제한 없이 전부 훑고, div/span 은 라벨이 정확히 "장바구니 담기" 계열인 것만 봅니다.
     *   - "장바구니 담기" / "장바구니에 담기" 처럼 담기 의사가 명확한 라벨은 조상의 클래스명·nav 태그와
     *     무관하게 최우선 후보(기본 130점 이상)로 인정합니다(v1.5 실기기 cart_button_not_found 대응).
     *   - 네비게이션(header/nav/toolbar) 검사는 "장바구니" 하나짜리 보기 링크에만 적용합니다.
     *     하단 고정 바가 <nav> 로 감싸이거나 toolbar 클래스를 가져도 담기 버튼은 살립니다.
     *   - 하단 고정 영역(inBuyBar 클래스 / rect.bottom >= innerHeight*0.7 / position:fixed)은 가산점만 줍니다.
     *   - 여러 자식을 감싸는 컨테이너 대신 가장 안쪽(버튼 크기) 요소를 골라 클릭합니다.
     *   PRODUCT_JS 와 CART_CLICK_JS 가 같은 기준을 쓰도록 이 블록을 먼저 실행합니다(window.__cbCart).
     */
    private val ADD_BUTTON_JS = """
        (function () {
          try {
            var H = window.__cbCart || {};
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
            // 장바구니 "보기"로 가는 링크인지 (cartView.pang / cart.pkg / cart.coupang.com / /nm/cart)
            // 실제 담기 API 는 /cart/add 처럼 add 가 들어가므로 여기서 걸리지 않습니다.
            H.isCartViewHref = function (h) {
              var s = String(h || '').toLowerCase();
              if (!s || s === '#') return false;
              if (s.indexOf('javascript:') === 0) return false;
              if (s.indexOf('cartview') >= 0) return true;
              if (s.indexOf('cart.pkg') >= 0) return true;
              if (s.indexOf('cart.coupang.com') >= 0) return true;
              if (s.indexOf('/nm/cart') >= 0) return true;
              if (/\/cart(\?|$|\/)/.test(s) && s.indexOf('/cart/add') < 0) return true;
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
            // 상단 헤더·전역 네비게이션(장바구니 "보기" 아이콘이 사는 곳)
            H.inGlobalNav = function (el) {
              var a = H.ancestry(el);
              if (/(^|\s)(HEADER|NAV)\|/.test(a)) return true;
              return /gnb|global-?nav|topbar|top-bar|appbar|app-bar|navbar|nav-bar|navigation|toolbar|quickmenu|quick-menu|category-?nav/i.test(a);
            };
            // 구매 액션 바(하단 고정 담기 버튼 영역)
            H.inBuyBar = function (el) {
              return /buybar|buy-bar|buy_bar|actionbar|action-bar|prod-buy-btn|btn-area|btnarea|bottom-bar|bottombar|fixed-bar|fixedbar|cartbtn|cart-btn|cart-button|addcart|cartadd|purchase-?bar|buy-?area/i.test(H.ancestry(el));
            };
            H.rect = function (el) { try { return el.getBoundingClientRect(); } catch (e) { return null; } };
            H.vpH = function () {
              return window.innerHeight || (document.documentElement && document.documentElement.clientHeight) || 0;
            };
            H.vpW = function () {
              return window.innerWidth || (document.documentElement && document.documentElement.clientWidth) || 0;
            };
            // 화면 하단 고정 영역인지: 1) 뷰포트 아래쪽 30% 안 2) 고정(position: fixed/sticky) 조상 안
            H.inBottomFixed = function (el) {
              var r = H.rect(el);
              var h = H.vpH();
              if (r && h > 0) {
                var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
                if (bottom >= h * 0.7) return true;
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
            H.inBuyArea = function (el) { return H.inBuyBar(el) || H.inBottomFixed(el); };
            H.depth = function (el) {
              var d = 0, p = el;
              while (p && d < 40) { d++; p = p.parentElement; }
              return d;
            };
            // 담기 의사가 명확한 라벨(장바구니 담기 / 장바구니에 담기 / 장바구니 추가·넣기)
            H.exactAddLabel = function (t) {
              return /^(장바구니\s*담기|장바구니에\s*담기|장바구니\s*(에\s*)?(추가|넣기))$/.test(t);
            };
            // 담기 버튼 라벨만 인정합니다. "장바구니" 하나짜리(보기 링크)는 후보가 아닙니다.
            // v1.6: 정확한 담기 라벨은 기본 점수를 130점 이상으로 올려, 조상 클래스·nav 여부 같은
            //       주변 조건 때문에 다른 후보에게 밀리지 않게 합니다.
            H.labelScore = function (t) {
              if (/^장바구니\s*담기$/.test(t)) return 140;
              if (/^장바구니에\s*담기$/.test(t)) return 136;
              if (/^장바구니\s*(에\s*)?(추가|넣기)$/.test(t)) return 132;
              if (/^장바구니\s*(담기|추가)\s*\(?\s*[0-9]{0,3}\s*\)?$/.test(t)) return 120;
              if (/^담기$/.test(t)) return 60;
              return -1;
            };
            // 버튼 라벨: 화면 글자 -> 없으면 aria-label/title (아이콘 담기 버튼 대비)
            H.labelOf = function (el) {
              var t = H.norm(el && (el.innerText || el.textContent || ''));
              if (!t) {
                try {
                  t = H.norm((el && el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || '');
                } catch (e) {}
              }
              return t;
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
              var t = H.labelOf(el);
              if (!t || t.length > 24) return -1;
              if (t.indexOf('바로') >= 0) return -1;
              if (t.indexOf('구매하기') >= 0) return -1;
              var base = H.labelScore(t);
              if (base < 0) return -1;
              var h = H.hrefOf(el);
              if (H.isCartViewHref(h)) return -1;
              var exact = H.exactAddLabel(t);
              // "담기/추가/넣기" 가 들어간 라벨과 그냥 "장바구니"(보기 링크)를 구분합니다.
              var addsToCart = /담기|추가|넣기/.test(t);
              var buyArea = H.inBuyArea(el);
              var role = '';
              try { role = String((el.getAttribute && el.getAttribute('role')) || ''); } catch (e) {}
              // v1.6: div/span 이어도 정확한 담기 라벨이면 조상 클래스와 무관하게 인정합니다.
              //       (하단 고정 바가 <div><span>장바구니 담기</span></div> 인 경우)
              //       정확한 라벨이 아닌 div/span 은 예전처럼 구매 바/담기 클래스 안일 때만 봅니다.
              if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
                if (!exact && !buyArea && !/cart|Cart/.test(cls)) return -1;
              }
              // v1.6: 네비게이션 검사는 "장바구니" 보기 링크에만 적용합니다.
              //       하단 고정 바가 <nav>/toolbar 로 감싸여도 담기 버튼은 살립니다.
              if (!addsToCart && H.inGlobalNav(el)) return -1;
              var s = base;
              if (buyArea) s += 30;
              else if (exact) s += 8;
              if (tag === 'BUTTON' || role === 'button') s += 20;
              if (tag === 'A') s -= 30;
              if (tag === 'DIV' || tag === 'SPAN') s += 10;
              if (/count|Count|badge|Badge/i.test(cls)) s -= 60;
              if (/cart|Cart/i.test(cls)) s += 15;
              // 여러 자식을 감싸는 큰 컨테이너 대신 가장 안쪽(버튼 크기) 요소를 고릅니다.
              // 안쪽 span 을 눌러도 버블링으로 부모 핸들러가 동작합니다.
              s += Math.min(H.depth(el), 20);
              var kids = H.kids(el);
              if (kids.length === 0) {
                s += 4;
              } else {
                for (var i = 0; i < kids.length; i++) {
                  if (H.norm(kids[i].innerText || kids[i].textContent) === t) { s -= 25; break; }
                }
              }
              var r = H.rect(el);
              if (r) {
                var vw = H.vpW();
                var vh = H.vpH();
                if (vw > 0 && r.width && r.width <= vw * 0.65 && r.height <= 90) s += 8;
                if (r.height > 140) s -= 10;
                // 화면 아래쪽에 있는 담기 버튼(구매 바)을 살짝 우대합니다.
                if (vh > 0 && typeof r.top === 'number' && r.top >= vh * 0.5) s += 6;
              }
              return s;
            };
            H.countCartViewLinks = function () {
              var n = 0;
              var as = document.querySelectorAll('a[href]');
              for (var i = 0; i < as.length && i < 400; i++) {
                if (H.isCartViewHref(H.hrefOf(as[i]))) n++;
              }
              return n;
            };
            // v2.12: 화면에 보이는(스크롤 아래로 잘리지 않은) 아래쪽 절반 영역인지
            H.viewBottom = function (el) {
              var r = H.rect(el);
              var h = H.vpH();
              if (!r || h <= 0) return false;
              if (r.width < 8 || r.height < 8) return false;
              if (typeof r.top === 'number' && r.top > h - 4) return false;
              var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
              return bottom >= h * 0.5;
            };
            // v2.12: 진단용 주요 버튼/구매 바 글자 샘플 (최대 limit 개).
            //   담기 탐색이 실패해도 화면에 있던 글자를 그대로 남겨 다음 진단이 바로 되게 합니다.
            H.sampleButtons = function (limit) {
              var list = [];
              var indexOf = {};
              var max = limit || 15;
              var all = document.querySelectorAll('button, a, [role="button"], div, span');
              for (var i = 0; i < all.length && i < 8000 && list.length < max; i++) {
                var el = all[i];
                var tag = String(el.tagName || '').toUpperCase();
                if (tag === 'DIV' || tag === 'SPAN') { if (H.kids(el).length > 2) continue; }
                if (!H.visible(el)) continue;
                var t = H.norm(el.innerText || el.textContent);
                if (!t || t.length > 24) continue;
                var buy = H.inBuyArea(el);
                var bottom = H.viewBottom(el);
                // 구매 바·화면 아래쪽·버튼/링크 위주로 모읍니다(상품 설명 글자는 빼고).
                if (tag !== 'BUTTON' && tag !== 'A' && !buy && !bottom) continue;
                if (indexOf.hasOwnProperty(t)) {
                  // 같은 글자면 더 안쪽(실제 버튼) 요소를 남깁니다.
                  var at = indexOf[t];
                  if (H.depth(el) > H.depth(list[at].el)) list[at] = { el: el, tag: tag, label: t, buy: buy, bottom: bottom };
                  continue;
                }
                indexOf[t] = list.length;
                list.push({ el: el, tag: tag, label: t, buy: buy, bottom: bottom });
              }
              var out = [];
              for (var k = 0; k < list.length; k++) {
                var it = list[k];
                out.push({ tag: it.tag, label: it.label, cls: H.classOf(it.el).slice(0, 60),
                  href: H.hrefOf(it.el).slice(0, 80), in_buy_bar: it.buy, bottom: it.bottom });
              }
              return out;
            };
            // v2.12: 구매 바가 실제로 그려졌는지 + 그 안의 글자/버튼
            H.barInfo = function () {
              var res = { ready: false, text: '', buttons: [] };
              var BAR = '[class*="buy"], [class*="Buy"], [class*="purchase"], [class*="Purchase"], ' +
                '[class*="btn-area"], [class*="btnArea"], [class*="actionbar"], [class*="action-bar"], ' +
                '[class*="bottom-bar"], [class*="bottomBar"], [class*="fixed-bar"], [class*="fixedBar"], ' +
                '[class*="prod-btn"], [class*="prodBtn"], [class*="cartBtn"], [class*="cart-btn"]';
              try {
                var bars = document.querySelectorAll(BAR);
                for (var i = 0; i < bars.length && i < 40; i++) {
                  var t = H.norm(bars[i].innerText || bars[i].textContent);
                  if (t.length < 2) continue;
                  if (!(H.inBottomFixed(bars[i]) || H.viewBottom(bars[i]))) continue;
                  res.ready = true;
                  if (!res.text) res.text = t.slice(0, 120);
                }
              } catch (e) {}
              try { res.buttons = H.sampleButtons(15); } catch (e) {}
              if (!res.ready) {
                for (var b = 0; b < res.buttons.length; b++) {
                  if (res.buttons[b].in_buy_bar || res.buttons[b].bottom) { res.ready = true; break; }
                }
              }
              return res;
            };
            // 담기 버튼 찾기: 전용 셀렉터 -> 화면의 모든 버튼/링크(개수 제한 없음) -> div/span 담기 버튼
            // 후보를 모아 점수 순으로 고릅니다. 실패 시 진단을 남기기 위해 상위 후보도 함께 돌려줍니다.
            H.scan = function () {
              var cands = [];
              function offer(el) {
                var sc = H.score(el);
                if (sc <= 0) return;
                for (var i = 0; i < cands.length; i++) { if (cands[i].el === el) return; }
                cands.push({ el: el, score: sc, label: H.labelOf(el), tag: String(el.tagName || '').toUpperCase() });
              }
              var classSels = ['button.prod-cart-btn', '.prod-cart-btn', 'button[class*="cartBtn"]', '[class*="cartBtn"]',
                '[class*="cart-btn"]', '[class*="CartButton"]', '[class*="cart-button"]', '[class*="addCart"]',
                '[class*="add-cart"]', '[class*="cartAdd"]', '[class*="cart-add"]', 'button[class*="cart"]'];
              for (var i = 0; i < classSels.length; i++) {
                var els = document.querySelectorAll(classSels[i]);
                for (var j = 0; j < els.length && j < 8; j++) offer(els[j]);
              }
              var all = document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]');
              for (var k = 0; k < all.length; k++) offer(all[k]);
              var loose = document.querySelectorAll('div, span');
              var seen = 0;
              for (var m = 0; m < loose.length && seen < 30000; m++) {
                var el = loose[m];
                if (H.kids(el).length > 4) continue;
                var t = H.norm(el.innerText || el.textContent);
                if (!t || t.length > 14) continue;
                if (!H.exactAddLabel(t) && t !== '담기') continue;
                seen++;
                offer(el);
              }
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
            // 담기 실패 때 남길 진단: 화면에 정확한 담기 라벨을 가진 요소가 몇 개인지, 왜 후보가 안 됐는지
            H.diag = function () {
              var out = { exact_text: 0, samples: [], candidates: [], total: 0,
                bar_ready: false, bar_text: '', buttons: [] };
              try {
                var all = document.querySelectorAll('*');
                for (var i = 0; i < all.length && i < 12000; i++) {
                  var el = all[i];
                  var t = H.norm(el.textContent || '');
                  if (!H.exactAddLabel(t)) continue;
                  out.exact_text++;
                  if (out.samples.length < 5) {
                    out.samples.push({ tag: String(el.tagName || '').toUpperCase(), cls: H.classOf(el).slice(0, 60),
                      href: H.hrefOf(el), score: H.score(el), text: t.slice(0, 30) });
                  }
                }
              } catch (e) {}
              try {
                var r = H.scan();
                out.candidates = r.candidates;
                out.total = r.total;
              } catch (e) {}
              // v2.12: 구매 바 상태와 화면 버튼 글자(최대 15개)를 남깁니다.
              try {
                var bar = H.barInfo();
                if (bar) {
                  out.bar_ready = !!bar.ready;
                  out.bar_text = bar.text || '';
                  out.buttons = bar.buttons || [];
                }
              } catch (e) {}
              return out;
            };
            window.__cbCart = H;
          } catch (e) {}
        })();
    """.trimIndent()
    private val PRODUCT_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            if (document.querySelector('.prod-buy-header__title')) return 1;
            if (document.querySelector('button.prod-cart-btn, .prod-cart-btn')) return 1;
            if (document.querySelector('[class*="cartBtn"], [class*="CartButton"]')) return 1;
            if (document.querySelector('meta[property="og:title"]') && document.querySelector('[class*="buyBtn"], [class*="BuyButton"], a[href*="cart"]')) return 1;
            var body = document.body ? document.body.textContent : '';
            if (body.indexOf('사용권한이 없습니다') >= 0) return 1;
            if (body.indexOf('Access Denied') >= 0) return 1;
            if (body.indexOf('장바구니') >= 0 && body.indexOf('판매가') >= 0) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    private val PRODUCT_JS = """
        (function () {
          try {
            var out = { ok: true, type: 'product', url: location.href, title: document.title };
            if (!document.body) { out.blocked = true; return JSON.stringify(out); }
            var bodyText = document.body.textContent || '';
            if (bodyText.indexOf('사용권한이 없습니다') >= 0 || bodyText.indexOf('Access Denied') >= 0) {
              out.blocked = true;
              out.block_reason = 'akamai';
            }

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function moneyOf(s) {
              var m = String(s == null ? '' : s).match(/([0-9][0-9,]*)\s*원/);
              if (!m) return null;
              var v = parseInt(m[1].replace(/,/g, ''), 10);
              return v > 0 ? v : null;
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
            function textOf(sels) {
              for (var i = 0; i < sels.length; i++) {
                var el = document.querySelector(sels[i]);
                if (!el) continue;
                var t = norm(el.textContent);
                if (t.length >= 2) return t;
              }
              return '';
            }
            function fullText() { return String(document.body.innerText || document.body.textContent || ''); }

            // -------------------------------------------------------------
            // 원가(취소선) 금액 구분
            //   쿠팡은 정가 7,990원(취소선) + 37% + 판매가 5,030원을 한 상자에 넣습니다.
            //   상자 텍스트의 첫 금액을 그대로 쓰면 정가가 잡히므로,
            //   1) 취소선/원가 요소 안의 금액은 후보에서 빼고
            //   2) 금액 뒤에 %가 붙은 금액(정가)과 단위가격(100g당 ...)을 빼고
            //   3) 그 줄 앞머리에 원가/정가/배송비/적립 같은 말이 붙은 금액을 뺍니다.
            // -------------------------------------------------------------
            var ORIGIN_SEL = 'del, s, [class*="origin"], [class*="Origin"], [class*="basePrice"], [class*="BasePrice"], ' +
              '[class*="strike"], [class*="Strike"], [class*="beforePrice"], [class*="BeforePrice"], ' +
              '[class*="originalPrice"], [class*="OriginalPrice"], [class*="listPrice"], [class*="ListPrice"], ' +
              '[class*="normalPrice"], [class*="NormalPrice"], [class*="consumerPrice"], [class*="ConsumerPrice"], ' +
              '[class*="oldPrice"], [class*="OldPrice"]';

            function originValues() {
              var set = {};
              var nodes = document.querySelectorAll(ORIGIN_SEL);
              for (var i = 0; i < nodes.length && i < 40; i++) {
                var list = moneyList(nodes[i].textContent || '');
                for (var j = 0; j < list.length; j++) { if (list[j].value) set[String(list[j].value)] = true; }
              }
              var struck = document.querySelectorAll('[style*="line-through"]');
              for (var k = 0; k < struck.length && k < 20; k++) {
                var sl = moneyList(struck[k].textContent || '');
                for (var l = 0; l < sl.length; l++) { if (sl[l].value) set[String(sl[l].value)] = true; }
              }
              return set;
            }
            function inOrigin(el) {
              try { return !!(el && el.closest && el.closest(ORIGIN_SEL)); } catch (e) { return false; }
            }
            var originSet = originValues();

            function amountsIn(text, ignoreOrigin) {
              var t = String(text == null ? '' : text);
              var list = moneyList(t);
              var res = [];
              var prevEnd = -1;
              for (var i = 0; i < list.length; i++) {
                var a = list[i];
                if (!a.value) continue;
                var lineStart = t.lastIndexOf('\n', a.index) + 1;
                var lineLead = norm(t.slice(lineStart, a.index));
                var lead = norm(t.slice(lineStart <= prevEnd ? prevEnd : lineStart, a.index));
                var after = t.slice(a.end, a.end + 14);
                prevEnd = a.end;
                // 1) 취소선·원가 요소 안의 금액
                if (!ignoreOrigin && originSet[String(a.value)]) continue;
                // 2) 금액 뒤에 할인율이 붙은 금액은 정가입니다: "7,990원 37% 5,030원"
                if (/^\s*[0-9]{1,3}\s*%/.test(after)) continue;
                if (/^\s*%/.test(after)) continue;
                // 3) 금액 앞에 할인율만 붙은 정가: "37% 7,990원"
                //    (앞에 다른 금액이 있으면 "7,990원 37% 5,030원" 처럼 판매가이므로 통과)
                if (/[0-9]{1,3}\s*%\s*$/.test(lineLead) && !/[0-9][0-9,]*\s*원\s+[0-9]{1,3}\s*%\s*$/.test(lineLead)) continue;
                // 4) 단위가격(100g당 1,437원)
                if (/(당|개당|g당|ml당)\s*$/.test(lead)) continue;
                if (/[0-9]\s*(g|kg|ml|l|개|매|입|장|팩)\s*당\s*$/.test(lead)) continue;
                // v2.9: "100ml당 179원"·"(100ml당) 179원" 처럼 괄호·줄바꿈에 걸친 단위가격도 판매가가 아닙니다.
                //   (예전에는 179원을 판매가로 집어 상품 가격이 엉뚝하게 나오는 경우가 있었습니다)
                if (/당\s*\)?\s*$/.test(t.slice(Math.max(0, a.index - 12), a.index))) continue;
                // v2.10: 금액 뒤에 단위가격이 붙는 표기: "237원 (100ml당)"·"1,200원 (10g당)"·"990원 (1개당)"
                //   v2.9 까지는 앞쪽 표기("100ml당 179원")만 걸러서 이 표기의 237원을 판매가로 집었습니다(price: 237).
                //   괄호가 바로 닫히는 형태만 봅니다 — "23,700원 (100ml당 237원)" 의 23,700원은 판매가이므로 통과.
                if (/^\s*\(\s*[0-9]*\s*(?:g|kg|ml|l|개|매|입|장|팩|정)\s*당\s*\)/.test(after)) continue;
                if (/^\s*[0-9]*\s*(?:g|kg|ml|l|개|매|입|장|팩|정)\s*당(?![0-9a-z])/.test(after)) continue;
                // 5) 비용·혜택·최저가 배너 라벨이 앞에 붙은 금액
                if (/배송비|적립|무료배송|반품|교환|원가|정가|소비자가|정상가|최초가|원래가|판매자|혜택|카드|포인트|캐시|쿠폰\s*(할인|적립|금액)|최저|배송\s*예정|무료\s*픽업/.test(lineLead)) continue;
                // 6) 다중 수량 옵션(2개 이상) 금액: "10개 47,000원"
                if (/(?:[2-9]|[1-9][0-9]+)\s*개\s*$/.test(lineLead)) continue;
                // 7) 뒤에 "할인"·"적립"이 붙은 금액은 가격이 아닙니다.
                if (/^\s*(할인|적립|쿠폰|캐시|포인트|마일리지)/.test(after)) continue;
                if (res.indexOf(a.value) < 0) res.push(a.value);
              }
              return res;
            }
            function struckLike(el) {
              try {
                if (!el) return false;
                var tag = String(el.tagName || '').toUpperCase();
                if (tag === 'DEL' || tag === 'S' || tag === 'STRIKE') return true;
                var cls = String(el.className || '');
                if (/origin|Origin|basePrice|BasePrice|strike|Strike|beforePrice|originalPrice|OriginalPrice|listPrice|ListPrice|normalPrice|consumerPrice|oldPrice|OldPrice|line-through/i.test(cls)) return true;
                var st = window.getComputedStyle(el);
                if (st && st.textDecorationLine && String(st.textDecorationLine).indexOf('line-through') >= 0) return true;
                if (st && st.textDecoration && String(st.textDecoration).indexOf('line-through') >= 0) return true;
                if (inOrigin(el)) return true;
              } catch (e) {}
              return false;
            }

            var m = location.href.match(/\/(?:v[mqp]|np)\/products\/(\d+)/);
            out.product_id = m ? m[1] : null;

            // 상품명: 전용 셀렉터 -> og:title -> document.title
            var name = textOf([
              '.prod-buy-header__title',
              '[class*="prod-buy-header__title"]',
              '[class*="productTitle"]', '[class*="ProductTitle"]',
              '[class*="product-title"]',
              '[class*="prodTitle"]',
              'h1[class*="title"]', 'h1'
            ]);
            if (!name) name = meta('og:title');
            if (!name) {
              name = norm(document.title)
                .replace(/\s*[-|]\s*쿠팡!?\s*$/, '')
                .replace(/\s*[-|]\s*Coupang\s*$/i, '')
                .trim();
            }
            out.name = name;

            // -------------------------------------------------------------
            // 상단 상품 정보 영역: 하단 추천/상세 섹션이 시작되면 그 앞까지만 봅니다.
            //   (난독화된 클래스 때문에 셀렉터가 비어도 화면 글자에서 가격을 찾기 위함)
            // -------------------------------------------------------------
            var LOWER_MARKERS = ['함께 비교하면', '함께 보면 좋은', '이 상품과 비슷한 상품', '비슷한 상품',
              '오늘의 판매자 특가', '판매자 특가', '상품상세정보', '상품 상세정보', '상품 정보 고시',
              '배송/교환/반품', '판매자 다른 상품', 'MD의 추천', 'MD 추천'];
            var LABELS = [
              { re: /와우\s*할인가/, kind: 'wow', rank: 0 },
              { re: /와우\s*회원가/, kind: 'wow_member', rank: 0 },
              { re: /즉시\s*할인가/, kind: 'instant', rank: 0 },
              { re: /쿠폰\s*(?:할인가|적용가|적용\s*가격)/, kind: 'coupon', rank: 0 },
              { re: /특가\s*할인가/, kind: 'special', rank: 0 },
              { re: /판매가/, kind: 'sale', rank: 1 },
              { re: /상품\s*가격/, kind: 'price', rank: 2 }
            ];

            var whole = fullText();
            var labelAt = -1;
            for (var lb = 0; lb < LABELS.length; lb++) {
              var lx = whole.substring(0, 4000).search(LABELS[lb].re);
              if (lx >= 0 && (labelAt < 0 || lx < labelAt)) labelAt = lx;
            }
            var from = labelAt >= 0 ? labelAt : 0;
            var cut = Math.min(whole.length, 3500);
            for (var mk = 0; mk < LOWER_MARKERS.length; mk++) {
              var mi = whole.indexOf(LOWER_MARKERS[mk], from);
              if (mi >= 0 && mi < cut) cut = mi;
            }
            var topText = whole.substring(0, cut);

            var priceCandidates = [];
            function addCand(value, source, rank) {
              if (!value || value < 100) return;
              for (var i = 0; i < priceCandidates.length; i++) {
                if (priceCandidates[i].value === value) return;
              }
              priceCandidates.push({ value: value, source: source, rank: rank });
            }

            // 1) 라벨 기반 추출: "와우할인가" / "즉시할인가" / "쿠폰할인가" / "판매가" 블록 근처 금액
            function labelPriceCandidates(text) {
              var t = String(text || '');
              for (var li = 0; li < LABELS.length; li++) {
                var re = new RegExp(LABELS[li].re.source, 'g');
                var mm;
                var guard = 0;
                var found = false;
                while ((mm = re.exec(t)) !== null && guard++ < 6) {
                  var start = mm.index + mm[0].length;
                  var win = t.substring(start, start + 160);
                  var nextCut = win.length;
                  for (var lj = 0; lj < LABELS.length; lj++) {
                    var nx = LABELS[lj].re.exec(win);
                    if (nx && nx.index > 0 && nx.index < nextCut) nextCut = nx.index;
                  }
                  if (nextCut > 0) win = win.substring(0, nextCut);
                  var vals = amountsIn(win, false);
                  for (var vi = 0; vi < vals.length; vi++) {
                    addCand(vals[vi], 'label:' + LABELS[li].kind, LABELS[li].rank);
                    found = true;
                  }
                  if (found) break;
                }
              }
            }
            labelPriceCandidates(topText);

            // 2) 판매가 전용 셀렉터 (할인가·최종가 계열을 우선)
            var saleFirst = [
              '[class*="wowPrice"]', '[class*="wow-price"]', '[class*="wowDiscount"]', '[class*="instantDiscount"]', '[class*="InstantDiscount"]',
              '[class*="couponPrice"]', '[class*="coupon-price"]', '[class*="CouponPrice"]',
              '[class*="salePrice"]', '[class*="SalePrice"]', '[class*="salesPrice"]', '[class*="SalesPrice"]',
              '[class*="prodSalePrice"]', '[class*="prod-sale-price"]', '[class*="finalPrice"]', '[class*="FinalPrice"]',
              '[class*="totalPrice"]', '[class*="TotalPrice"]', '.total-price',
              'strong.price-value', '.price-value', '[class*="priceValue"]', '[class*="PriceValue"]',
              '.prod-buy-header__price', '[class*="prod-buy-header__price"]', '[class*="ProductPrice"]', '[class*="prod-price"]',
              '[class*="priceArea"]', '[class*="PriceArea"]'
            ];
            function consider(el, src) {
              if (!el) return;
              if (struckLike(el)) return;
              var vals = amountsIn(el.textContent, true);
              for (var vi = 0; vi < vals.length; vi++) addCand(vals[vi], src, 3);
            }
            for (var si = 0; si < saleFirst.length; si++) {
              var sels = document.querySelectorAll(saleFirst[si]);
              for (var sj = 0; sj < sels.length && sj < 6; sj++) consider(sels[sj], 'sale:' + saleFirst[si]);
            }

            // 3) 상단 영역 글자에서 찾은 금액
            var topAmounts = amountsIn(topText, false);
            for (var ta = 0; ta < topAmounts.length; ta++) addCand(topAmounts[ta], 'top_text', 4);

            // 4) 메타 태그
            var pm = meta('product:price:amount');
            if (!pm) pm = meta('og:price:amount');
            if (pm) {
              var pv = parseInt(String(pm).replace(/[^0-9]/g, ''), 10);
              if (pv > 0) addCand(pv, 'meta', 5);
            }

            // 5) 그래도 없으면 페이지 어딘가의 첫 금액(최후 폴백)
            if (!priceCandidates.length) {
              var anyMoney = moneyList(whole);
              if (anyMoney.length) addCand(anyMoney[0].value, 'text', 6);
            }

            // 신뢰도가 가장 높은 그룹(rank)에서 최저 금액을 씁니다.
            var price = null;
            var priceSource = '';
            for (var rk = 0; rk <= 6 && price === null; rk++) {
              var bestForRank = null;
              for (var ci = 0; ci < priceCandidates.length; ci++) {
                var c = priceCandidates[ci];
                if (c.rank !== rk) continue;
                if (bestForRank === null || c.value < bestForRank.value) bestForRank = c;
              }
              if (bestForRank) { price = bestForRank.value; priceSource = bestForRank.source; }
            }
            out.price = price;
            out.price_source = priceSource;
            priceCandidates.sort(function (a, b) { return a.value - b.value; });
            out.price_candidates = priceCandidates.slice(0, 8);

            // v2.9: 옵션을 골랐다면 그 옵션 이름·가격을 결과에 남깁니다(담기 전 옵션 확인용).
            var selOpt = null;
            try { selOpt = window.__cbOption || null; } catch (e) { selOpt = null; }
            if (selOpt && norm(selOpt.label)) {
              out.selected_option = norm(selOpt.label);
              out.option_selected = true;
              out.option_via = String(selOpt.via || '');
              if (selOpt.price) {
                out.option_price = selOpt.price;
                out.price = selOpt.price;
                out.price_source = 'option:' + (selOpt.via || 'click');
              }
            }

            // 정가: 취소선 요소 -> 없으면 판매가보다 큰 원가 후보
            var list = null;
            var originText = textOf(['.prod-origin-price .origin-price', '.origin-price', '[class*="originPrice"]',
              '[class*="OriginPrice"]', '[class*="basePrice"]', 'del', 's[class*="price"]']);
            if (originText) list = moneyOf(originText);
            if (list && price && list <= price) list = null;
            if (!list && price) {
              var bestOrigin = null;
              for (var ok in originSet) {
                if (!originSet.hasOwnProperty(ok)) continue;
                var ov = parseInt(ok, 10);
                if (ov > price && (bestOrigin === null || ov < bestOrigin)) bestOrigin = ov;
              }
              if (bestOrigin) list = bestOrigin;
            }
            out.list_price = list;

            // 할인율: 화면 표시(%) -> 상단 글자 -> 정가/판매가로 계산
            var rate = '';
            var rateEl = document.querySelector('[class*="discount"][class*="rate"], [class*="discountRate"], [class*="DiscountRate"], [class*="saleRate"]');
            if (rateEl) {
              var rm = norm(rateEl.textContent).match(/([0-9]{1,3})\s*%/);
              if (rm) rate = rm[1] + '%';
            }
            if (!rate) {
              var rateBox = document.querySelector('.prod-buy-header__price, [class*="ProductPrice"], [class*="prod-price"]');
              var rm2 = norm(rateBox ? rateBox.textContent : '').match(/([0-9]{1,3})\s*%/);
              if (rm2) rate = rm2[1] + '%';
            }
            if (!rate) {
              var rm3 = topText.match(/([0-9]{1,3})\s*%/);
              if (rm3) rate = rm3[1] + '%';
            }
            if (!rate && list && price && list > price) {
              rate = Math.round((list - price) * 100 / list) + '%';
            }
            out.discount_rate = rate;

            // 판매자 ("판매자 는 다를 수 있습니다." 같은 안내 문구는 버립니다)
            function cleanSeller(s) {
              var t = norm(s);
              if (!t) return '';
              t = t.replace(/^(는|은|이|가)\s+/, '');
              t = t.replace(/\s*(는|은|이|가)?\s*다를\s*수\s*있.*$/, '').trim();
              if (!t || t.length < 2 || t.length > 30) return '';
              if (/다를\s*수|있습니다|안내|문의|정보|확인해|쿠팡\s*판매|판매\s*중지/.test(t)) return '';
              // v2.12: 판매자 영역의 버튼 글자('판매자 보기(77)' → '보기(77)', '보기', '77명')는 판매자 이름이 아닙니다.
              //   v2.11 까지는 이것을 seller 로 돌려줬습니다(`seller: "보기(77)"`).
              if (/^(보기|선택|변경|바꾸기)\s*[\(\[]?\s*[0-9]{0,4}\s*[명개곳]?\s*[\)\]]?$/.test(t)) return '';
              if (/^[0-9]{1,4}\s*(명|개|곳)?$/.test(t)) return '';
              return t;
            }
            var seller = '';
            var sellerSels = ['.prod-seller__vendor-name', '.prod-sale-vendor-name', '.seller-name',
              '.vendor-name', '[class*="vendorName"]', '[class*="vendor-name"]', '[class*="sellerName"]',
              '[class*="seller-name"]', '.prod-seller__name', '.prod-seller'];
            for (var vi2 = 0; vi2 < sellerSels.length && !seller; vi2++) {
              var sEl = document.querySelector(sellerSels[vi2]);
              if (sEl) seller = cleanSeller(sEl.textContent);
            }
            if (!seller) {
              var lines = whole.split('\n');
              for (var li2 = 0; li2 < lines.length && li2 < 400; li2++) {
                var ln = norm(lines[li2]);
                if (ln.indexOf('판매자') < 0) continue;
                var tail = norm(ln.replace(/^.*?판매자\s*[:：]?\s*/, ''));
                var cleaned = cleanSeller(tail);
                if (cleaned) { seller = cleaned; break; }
              }
            }
            out.seller = seller;

            // 품절
            var buy = document.querySelector('button.prod-buy-btn, .prod-buy-btn, [class*="buyBtn"], [class*="buy-btn"]');
            var buyText = buy ? norm(buy.textContent) : '';
            var head = whole.substring(0, 2500);
            out.sold_out = /품절|판매\s*중지|구매\s*불가/.test(buyText) ||
              /일시품절|품절\s*상품/.test(head) ||
              (buy ? buy.disabled === true : false);

            // 장바구니 버튼 (CART_CLICK_JS 와 같은 기준으로 찾습니다)
            var foundBtn = null;
            try { foundBtn = window.__cbCart ? window.__cbCart.find() : null; } catch (e) {}
            out.has_cart_button = !!foundBtn;
            out.cart_button_text = foundBtn ? foundBtn.label : '';

            // 옵션
            var opts = document.querySelectorAll('select.prod-option-select option, li.prod-option__item, [role="option"]');
            out.options = [];
            for (var k = 0; k < opts.length && k < 30; k++) {
              var t2 = norm(opts[k].textContent);
              if (!t2 || t2.indexOf('선택') === 0) continue;
              var ocls = String(opts[k].className || '');
              out.options.push({ name: t2, sold_out: ocls.indexOf('disabled') >= 0 || opts[k].disabled === true });
            }

            // 로켓
            var rocket = /로켓배송|로켓프레시|로켓직구/.test(whole);
            if (!rocket) {
              var imgs = document.querySelectorAll('img');
              for (var n = 0; n < imgs.length && n < 20; n++) {
                var s2 = norm((imgs[n].getAttribute('alt') || '') + ' ' + (imgs[n].getAttribute('src') || ''));
                if (/로켓|rocket/i.test(s2)) { rocket = true; break; }
              }
            }
            out.rocket = rocket;

            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, type: 'product', error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * v2.12: 구매 바 대기 보강.
     *   v2.11 실기기(job_20261215_064256_0160)는 `1793ms` 만에 `no_add_button`(debug.total 0,
     *   entry_candidates []) 으로 끝났습니다. 상품 제목(`.prod-buy-header__title`)만 보고 ready 로
     *   통과해, 하단 구매 바(`판매자 보기(77)`·`장바구니 담기`)가 CSR 로 그려지기 전에 담기 탐색이 돈 것입니다.
     *   이제는 **실제 구매 바 액션**(담기·구매하기·판매자 보기·품절)이 DOM 에 나타나야 통과합니다.
     *   · 1) 알려진 담기 버튼/클래스  2) 구매 바 액션 글자  3) 구매 바 컨테이너(하단·고정)  4) 화면 아래쪽 버튼
     *   · 6초가 지나도 신호가 없으면 제목만 있어도 통과시킵니다(마감까지 붙잡지 않고, 이후 단계가 진단을 남김).
     */
    private val CART_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var body = document.body ? document.body.textContent : '';
            if (body.indexOf('사용권한이 없습니다') >= 0) return 1;
            if (body.indexOf('Access Denied') >= 0) return 1;
            if (location.href.indexOf('login.coupang.com') >= 0) return 1;

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function vh() {
              return window.innerHeight || (document.documentElement && document.documentElement.clientHeight) || 0;
            }
            function rect(el) { try { return el.getBoundingClientRect(); } catch (e) { return null; } }
            // 화면에 보이는(스크롤 아래로 잘리지 않은) 아래쪽 절반 영역인지
            function inBottom(r) {
              var h = vh();
              if (!r || h <= 0) return false;
              if (r.width < 8 || r.height < 8) return false;
              if (typeof r.top === 'number' && r.top > h - 4) return false;
              var bottom = (typeof r.bottom === 'number') ? r.bottom : (r.top + r.height);
              return bottom >= h * 0.5;
            }
            function fixedAncestor(el) {
              var p = el;
              for (var i = 0; i < 6 && p; i++) {
                try {
                  var st = window.getComputedStyle(p);
                  if (st && (st.position === 'fixed' || st.position === 'sticky')) return true;
                } catch (e) {}
                p = p.parentElement;
              }
              return false;
            }

            // 1) 알려진 담기 버튼/클래스
            if (document.querySelector('button.prod-cart-btn, .prod-cart-btn')) return 1;
            if (document.querySelector('[class*="cartBtn"], [class*="CartButton"], [class*="cart-btn"], [class*="addCart"]')) return 1;

            // 2) 구매 바 액션 글자 — 담기·구매·판매자 보기(77)·품절
            var ACT = /장바구니\s*담기|장바구니에\s*담기|장바구니\s*(추가|넣기)|바로\s*구매|구매하기|판매자\s*보기|판매처\s*보기|다른\s*판매자|판매자\s*(선택|목록|변경|바꾸기)|품절|재고\s*없음|판매\s*(불가|종료|중지)|알림\s*신청|보기\s*[\(\[]\s*[0-9]{1,4}/;
            if (body && ACT.test(body)) return 1;

            // 3) 구매 바 컨테이너(하단·고정)가 글자와 함께 그려졌는지
            var BAR = '[class*="buy"], [class*="Buy"], [class*="purchase"], [class*="Purchase"], ' +
              '[class*="btn-area"], [class*="btnArea"], [class*="actionbar"], [class*="action-bar"], ' +
              '[class*="bottom-bar"], [class*="bottomBar"], [class*="fixed-bar"], [class*="fixedBar"], ' +
              '[class*="prod-btn"], [class*="prodBtn"], [class*="order-btn"], [class*="orderBtn"]';
            var bars = document.querySelectorAll(BAR);
            for (var i = 0; i < bars.length && i < 40; i++) {
              var t = norm(bars[i].innerText || bars[i].textContent);
              if (t.length < 2 || t.length > 40) continue;
              if (inBottom(rect(bars[i])) || fixedAncestor(bars[i])) return 1;
            }

            // 4) 하단 고정 영역(position:fixed/sticky)의 짧은 버튼 — 클래스 이름을 몰라도 구매 바가 그려졌음을 인정
            //    (화면 아래쪽에 있을 뿐인 본문 버튼은 구매 바가 아니므로 인정하지 않습니다 — 조기 통과 방지)
            var btns = document.querySelectorAll('button, [role="button"], a[class]');
            for (var k = 0; k < btns.length && k < 600; k++) {
              var bt = norm(btns[k].innerText || btns[k].textContent);
              if (bt.length < 2 || bt.length > 24) continue;
              if (!inBottom(rect(btns[k]))) continue;
              if (!fixedAncestor(btns[k])) continue;
              return 1;
            }

            // 5) 안전장치: 6초가 지나도 구매 바 신호가 없으면 제목만으로 통과
            var now = Date.now();
            if (window.__cbCartReadyHref !== location.href || !window.__cbCartReadyAt) {
              window.__cbCartReadyHref = location.href;
              window.__cbCartReadyAt = now;
            }
            if (now - window.__cbCartReadyAt >= 6000 && document.querySelector('.prod-buy-header__title')) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    private val CART_CLICK_JS = """
        (function () {
          try {
            var H = window.__cbCart;
            if (!H) {
              return JSON.stringify({ ok: false, clicked: false, error: 'cart_helper_missing' });
            }
            var found = H.find();
            if (!found) {
              var debug = null;
              try { debug = H.diag(); } catch (e) {}
              return JSON.stringify({
                ok: true, clicked: false, error: 'cart_button_not_found', reason: 'no_add_button',
                cart_view_links: H.countCartViewLinks(), debug: debug,
                note: '장바구니 보기 링크(cartView.pang)는 누르지 않습니다.'
              });
            }

            var best = found.el;
            var bestLabel = found.label;
            var bestScore = found.score;
            var href = H.hrefOf(best);
            var selector = H.inBuyBar(best) ? 'text:add_bar' : 'text:add';
            try { if (best.setAttribute) best.setAttribute('data-cb-main', '1'); } catch (e) {}
            try { if (best.scrollIntoView) best.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = false;
            var dispatched = [];
            function fire(el, type) {
              try {
                el.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window }));
                dispatched.push(type);
              } catch (e) {}
            }
            var tagName = String(best.tagName || '').toUpperCase();
            var nativeButton = (tagName === 'BUTTON' || tagName === 'A' || tagName === 'INPUT');
            if (!nativeButton) {
              // v1.6: div/span 으로 만든 담기 버튼은 포인터/마우스 이벤트를 버블링시켜
              //       부모 button/div 의 핸들러까지 확실히 전달한 뒤 click 을 한 번만 보냅니다.
              fire(best, 'pointerdown');
              fire(best, 'mousedown');
              fire(best, 'pointerup');
              fire(best, 'mouseup');
            }
            try { best.click(); clicked = true; } catch (e) {}
            if (!clicked) {
              fire(best, 'click');
              clicked = dispatched.indexOf('click') >= 0;
            }
            return JSON.stringify({
              ok: true, clicked: clicked, selector: selector, label: bestLabel,
              href: href, score: bestScore, tag: String(best.tagName || ''),
              in_buy_bar: H.inBuyBar(best), cart_view_link: H.isCartViewHref(href),
              dispatched: dispatched, candidates: found.candidates || [],
              from_url: String(location.href || '')
            });
          } catch (e) {
            return JSON.stringify({ ok: false, clicked: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * v2.11: 다중 판매자 상품의 진입 버튼 탐색기.
     *   쿠팡 다중 판매자 상품(예: '몬스터에너지 제로 슈거 355ml 24개', 판매자 보기(77))은
     *   하단 구매 바에 '장바구니 담기' 대신 **'판매자 보기(77)'** 만 두고, 담기 버튼은
     *   그 버튼을 눌러 열리는 판매자 목록 안에 있습니다. 그래서 담기 버튼을 못 찾았을 때는
     *   ① 이 진입 버튼을 찾아 누르고 ② 목록(바텀시트/레이어/페이지)의 행에서 담기를 누릅니다.
     *   - 인정하는 글자: '판매자 보기', '다른/전체 판매자 보기', '판매자 전체 보기', '판매자 선택/목록', '판매자 77'
     *     (괄호·'명' 안의 숫자는 걷어내고 비교합니다)
     *   - 제외: '판매자 다른 상품'(다른 상품 목록), '판매자 특가'(기획전), '판매자 정보/문의/평점'
     *   - 고른 요소는 data-cb-seller="1" 로 표시해 두고 [_SELLER_ENTRY_CLICK_JS] 가 누릅니다.
     *
     * v2.12 보강:
     *   · 구매 바의 글자가 `보기(77)` 처럼 '판매자'를 빼고 숫자만 붙은 형태도 잡습니다
     *     (구매 바 안에 있을 때만 — 페이지의 다른 '보기' 링크를 오인하지 않도록).
     *   · `판매처 보기/변경`, `다른 판매자`, `77명 보기`, `판매자 보기 77` 까지 인정합니다.
     *   · 글자로 못 찾으면 구매 바 안의 seller/vendor/offer 클래스·offerList 링크를 마지막 후보로 씁니다.
     *   · 찾지 못해도 **구매 바에 있던 글자 샘플 15개(entry_candidates)** 와 bar_ready/bar_text 를 돌려줍니다.
     */
    private val SELLER_ENTRY_JS = """
        (function () {
          try {
            var H = window.__cbCart;
            if (!H) return JSON.stringify({ ok: false, found: false, error: 'cart_helper_missing' });

            function entryBase(t, el) {
              var s = String(t == null ? '' : t).replace(/\s+/g, ' ').trim();
              if (!s || s.length > 34) return '';
              if (/상품|특가|정보|문의|평점|리뷰|후기|에게|스토어|샵|브랜드|배송|쿠폰|반춘|교환/.test(s)) return '';
              // "판매자 보기(77)" / "판매자 보기 (77명)" / "판매자 77" → 숫자·괄호를 걷어냅니다.
              var base = s.replace(/[\(\[\{]\s*[0-9]{1,4}\s*[명]?\s*[\)\]\}]/g, ' ')
                          .replace(/[0-9]{1,4}\s*명/g, ' ')
                          .replace(/\s+/g, ' ').trim();
              if (/^판매자\s*보기$/.test(base)) return base;
              if (/^(다른|전체)\s*판매자\s*보기$/.test(base)) return base;
              if (/^판매자\s*(전체\s*보기|모두\s*보기|목록\s*보기|더\s*보기)$/.test(base)) return base;
              if (/^판매자\s*(선택|목록|고르기|바꾸기|변경)$/.test(base)) return base;
              if (/^판매자\s*[0-9]{1,4}\s*(명|개)?$/.test(s)) return s;
              if (/^판매자\s*보기\s*[0-9]{1,4}\s*(명|개)?$/.test(s)) return s;
              if (/^[0-9]{1,4}\s*명\s*보기$/.test(s)) return s;
              // v2.12: 판매처(다른 구매처) 표현
              if (/^(다른\s*)?판매처\s*(보기|선택|변경|바꾸기)$/.test(base)) return base;
              if (/^판매처\s*[0-9]{1,4}\s*(곳|개|명)?$/.test(s)) return s;
              // v2.12: 구매 바 안의 "보기(77)"·"보기" — 판매자 목록 진입 버튼이 숫자만 단 형태
              if (/^보기$/.test(base) || /^보기\s*[0-9]{1,4}$/.test(s)) {
                if (el && (H.inBuyArea(el) || H.viewBottom(el))) return s;
              }
              return '';
            }
            function score(el) {
              if (!el) return -1;
              var tag = String(el.tagName || '').toUpperCase();
              if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return -1;
              if (!H.visible(el)) return -1;
              if (el.disabled === true) return -1;
              var t = H.labelOf(el);
              var base = '';
              try { base = entryBase(t, el); } catch (e) { base = ''; }
              if (!base) return -1;
              var s = 60;
              if (H.inBuyArea(el)) s += 30;
              if (H.viewBottom(el)) s += 10;
              if (tag === 'BUTTON' || tag === 'A') s += 16;
              var role = '';
              try { role = String((el.getAttribute && el.getAttribute('role')) || ''); } catch (e) {}
              if (role === 'button') s += 12;
              if (/vendor|seller|offer/i.test(H.classOf(el))) s += 14;
              var href = H.hrefOf(el);
              if (/offerList|vendorItem|vendors?/i.test(href)) s += 10;
              s += Math.min(H.depth(el), 12);
              return s;
            }
            var cands = [];
            var seen = [];
            function offer(el) {
              if (!el) return;
              for (var i = 0; i < seen.length; i++) { if (seen[i] === el) return; }
              var sc = score(el);
              if (sc <= 0) return;
              seen.push(el);
              cands.push({ el: el, score: sc, label: H.labelOf(el), tag: String(el.tagName || '').toUpperCase() });
            }
            var all = document.querySelectorAll('button, a, [role="button"]');
            for (var k = 0; k < all.length; k++) offer(all[k]);
            var loose = document.querySelectorAll('div, span');
            for (var m = 0; m < loose.length && m < 30000; m++) {
              var el = loose[m];
              if (H.kids(el).length > 3) continue;
              var t = H.norm(el.innerText || el.textContent);
              if (!t || t.length > 34) continue;
              var base = '';
              try { base = entryBase(t, el); } catch (e) { base = ''; }
              if (!base) continue;
              offer(el);
            }
            cands.sort(function (a, b) { return b.score - a.score; });

            // v2.12: 글자로 못 찾았을 때 — 구매 바 안의 seller/vendor/offer 흔적을 마지막 후보로
            var fallback = null;
            if (!cands.length) {
              var fb = document.querySelectorAll('button, a, [role="button"], div, span');
              for (var f = 0; f < fb.length && f < 8000; f++) {
                var fe = fb[f];
                if (!H.visible(fe)) continue;
                var ft = H.norm(fe.innerText || fe.textContent);
                if (!ft || ft.length > 20) continue;
                if (/장바구니|구매|바로|찜|공유|알림|문의|리뷰|후기|옵션/.test(ft)) continue;
                var fh = H.hrefOf(fe);
                var fc = H.classOf(fe);
                if (!/vendor|seller|offer/i.test(fc + ' ' + fh)) continue;
                if (!(H.inBuyArea(fe) || H.viewBottom(fe))) continue;
                if (!fallback || H.depth(fe) > H.depth(fallback)) fallback = fe;
              }
              if (fallback) {
                cands.push({ el: fallback, score: 45, label: H.labelOf(fallback),
                  tag: String(fallback.tagName || '').toUpperCase() });
              }
            }

            var brief = [];
            for (var c = 0; c < cands.length && c < 5; c++) {
              brief.push({ tag: cands[c].tag, label: cands[c].label, score: cands[c].score,
                href: H.hrefOf(cands[c].el), cls: H.classOf(cands[c].el).slice(0, 60) });
            }
            // v2.12: 실패해도 다음 진단이 되도록 구매 바 상태·글자 샘플을 항상 남깁니다.
            var bar = { ready: false, text: '', buttons: [] };
            try { bar = H.barInfo() || bar; } catch (e) {}
            var best = cands.length ? cands[0] : null;
            if (best) { try { best.el.setAttribute('data-cb-seller', '1'); } catch (e) {} }
            return JSON.stringify({ ok: true, found: !!best, label: best ? best.label : '',
              score: best ? best.score : 0, candidates: brief, total: cands.length,
              fallback: !!fallback, bar_ready: !!bar.ready, bar_text: bar.text || '',
              entry_candidates: bar.buttons || [] });
          } catch (e) {
            return JSON.stringify({ ok: false, found: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** v2.11: [_SELLER_ENTRY_JS] 가 data-cb-seller 로 표시한 '판매자 보기' 버튼을 누릅니다. */
    private val SELLER_ENTRY_CLICK_JS = """
        (function () {
          try {
            var el = null;
            try { el = document.querySelector('[data-cb-seller="1"]'); } catch (e) {}
            if (!el) return JSON.stringify({ ok: true, clicked: false, reason: 'entry_missing' });
            try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
            function fire(target, type) {
              try { target.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window })); return true; } catch (e) { return false; }
            }
            var tag = String(el.tagName || '').toUpperCase();
            var clicked = false;
            if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
              fire(el, 'pointerdown'); fire(el, 'mousedown'); fire(el, 'pointerup'); fire(el, 'mouseup');
            }
            try { el.click(); clicked = true; } catch (e) {}
            if (!clicked) clicked = fire(el, 'click');
            var label = '';
            try { label = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 40); } catch (e) {}
            var href = '';
            try { href = String((el.getAttribute && el.getAttribute('href')) || ''); } catch (e) {}
            try {
              if (el.removeAttribute) el.removeAttribute('data-cb-seller');
              else el.setAttribute('data-cb-seller', '0');
            } catch (e) {
              try { el.setAttribute('data-cb-seller', '0'); } catch (e2) {}
            }
            return JSON.stringify({ ok: true, clicked: clicked, label: label, href: href,
              tag: String(el.tagName || '').toUpperCase() });
          } catch (e) {
            return JSON.stringify({ ok: false, clicked: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * v2.11: 열린 판매자 목록을 읽고 그 안에서 담을 판매자를 골라 클릭합니다.
     *   - 목록이 뜬 곳: ① 화면에 뜬 레이어/바텀시트(금액·'판매자'·'담기' 글자로 판별) ② 판매자 목록 페이지(offerList)
     *   - 행: '장바구니 담기'/'담기' 버튼을 품고 금액('N,NNN원')이 있는 요소. 담기 버튼이 없는 목록은
     *     금액이 있는 판매자 링크/행을 행으로 봅니다.
     *   - 고르는 순서: 품절·판매불가 행을 빼고 **화면 맨 위 첫 행**(쿠팡 기본 정렬 → 사용자가 목록을 열었을 때 첫 줄)
     *   - 담기 버튼이 있으면 그것을, 없으면 행을 눌러 그 판매자의 상품 화면으로 넘어가게 합니다.
     *   결과의 clicked/cart_clicked/row_clicked 로 다음 단계(Kotlin)를 정합니다.
     */
    private val SELLER_LIST_JS = """
        (function () {
          try {
            var H = window.__cbCart;
            if (!H) return JSON.stringify({ ok: false, open: false, error: 'cart_helper_missing' });

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function textOf(el) { try { return norm(el.innerText || el.textContent || ''); } catch (e) { return ''; } }
            function moneyOf(s) {
              var m = norm(s).match(/([0-9][0-9,]{2,})\s*원/);
              return m ? parseInt(m[1].replace(/,/g, ''), 10) : null;
            }
            function moneyCount(s) { return (String(s || '').match(/[0-9][0-9,]{2,}\s*원/g) || []).length; }
            function isSoldOut(t) { return /품절|판매\s*불가|판매\s*종료|일시\s*품절/.test(String(t || '')); }
            function isAddLabel(t) {
              var s = norm(t);
              if (!s || s.length > 14) return false;
              return /^(장바구니\s*담기|장바구니에\s*담기|장바구니\s*추가|장바구니\s*넣기|담기)$/.test(s);
            }
            function clickEl(el) {
              if (!el) return false;
              function fire(target, type) {
                try { target.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window })); return true; } catch (e) { return false; }
              }
              var tag = String(el.tagName || '').toUpperCase();
              var clicked = false;
              if (tag !== 'BUTTON' && tag !== 'A' && tag !== 'INPUT') {
                fire(el, 'pointerdown'); fire(el, 'mousedown'); fire(el, 'pointerup'); fire(el, 'mouseup');
              }
              try { el.click(); clicked = true; } catch (e) {}
              if (!clicked) clicked = fire(el, 'click');
              return clicked;
            }

            // 1) 목록이 뜬 곳 — 레이어/바텀시트 중 금액·'판매자'·'담기' 가 많은 곳
            var LAYER = '[role="dialog"], [aria-modal="true"], [class*="layer"], [class*="Layer"], [class*="modal"], [class*="Modal"], [class*="sheet"], [class*="Sheet"], [class*="popup"], [class*="Popup"], [class*="vendor"], [class*="Vendor"], [class*="seller"], [class*="Seller"], [class*="offer"], [class*="Offer"]';
            var onOfferPage = /offerList|vendors?|vendorItemList/i.test(String(location.href || ''));
            var layers = document.querySelectorAll(LAYER);
            var scope = null;
            var bestKey = 0;
            var layerCount = 0;
            for (var i = 0; i < layers.length && i < 80; i++) {
              var el = layers[i];
              if (!H.visible(el)) continue;
              var t = textOf(el);
              if (t.length < 6 || t.length > 6000) continue;
              var mc = moneyCount(t);
              if (mc < 1) continue;
              layerCount++;
              var sc = Math.min(mc, 5);
              if (/판매자/.test(t)) sc += 3;
              if (/장바구니\s*담기|담기/.test(t)) sc += 3;
              if (sc < 3) continue;
              // 점수가 높은 것 우선, 같은 점수면 넓은 영역(목록 컨테이너) 우선 — 행 하나를 목록으로 오인하지 않도록.
              var r = H.rect(el);
              var area = r ? (r.width * r.height) : 0;
              var key = sc * 1000000000 + Math.min(area, 900000000);
              if (key > bestKey) {
                bestKey = key;
                scope = el;
              }
            }
            if (!scope && onOfferPage && document.body) scope = document.body;
            if (!scope) return JSON.stringify({ ok: true, open: false, rows: 0, layers: layerCount,
              on_offer_page: onOfferPage });

            // 2) 행 — '담기' 버튼을 품고 금액이 있는 요소
            var btns = scope.querySelectorAll('button, a, [role="button"], div, span');
            var rows = [];
            for (var b = 0; b < btns.length && b < 8000; b++) {
              var btn = btns[b];
              var label = textOf(btn);
              if (!isAddLabel(label)) continue;
              if (!H.visible(btn)) continue;
              if (btn.disabled === true) continue;
              var row = btn;
              for (var up = 0; up < 5 && row && row !== scope; up++) {
                if (/[0-9][0-9,]{2,}\s*원/.test(textOf(row))) break;
                row = row.parentElement;
              }
              if (!row) row = btn;
              var rt = textOf(row);
              var rec = H.rect(row);
              rows.push({ row: row, btn: btn, label: '담기', price: moneyOf(rt), text: rt.slice(0, 90),
                rocket: /로켓/.test(rt), top: rec ? rec.top : 0, left: rec ? rec.left : 0 });
            }
            var mode = 'cart_button';
            if (!rows.length) {
              // 담기 버튼이 없이 행을 누르면 그 판매자의 상품으로 넘어가는 목록
              mode = 'row';
              var cands = scope.querySelectorAll('a[href*="vendorItemId"], a[href*="offerList"], [class*="vendor"], [class*="seller"], [class*="offer"], li');
              for (var c = 0; c < cands.length && c < 600; c++) {
                var cand = cands[c];
                if (!H.visible(cand)) continue;
                var ct = textOf(cand);
                if (!/[0-9][0-9,]{2,}\s*원/.test(ct)) continue;
                if (ct.length > 200) continue;
                var link = null;
                try { link = cand.querySelector('a[href]'); } catch (e) {}
                // 목록 전체를 감싼 컨테이너(링크가 여러 개)는 행이 아니라 목록입니다.
                try { if (cand.querySelectorAll && cand.querySelectorAll('a[href]').length > 1) continue; } catch (e) {}
                var cr = H.rect(cand);
                rows.push({ row: cand, btn: link || cand, label: '', price: moneyOf(ct), text: ct.slice(0, 90),
                  rocket: /로켓/.test(ct), top: cr ? cr.top : 0, left: cr ? cr.left : 0 });
              }
            }
            // 같은 행(조상·자손 중복) 정리 — 바깥 행만 남깁니다
            var uniq = [];
            for (var u = 0; u < rows.length; u++) {
              var dup = false;
              for (var v = 0; v < uniq.length; v++) {
                var keep = uniq[v].row, cand2 = rows[u].row, p = cand2, related = false;
                for (var d = 0; d < 10 && p; d++) { if (p === keep) { related = true; break; } p = p.parentElement; }
                p = keep;
                for (var d2 = 0; d2 < 10 && p; d2++) { if (p === cand2) { related = true; break; } p = p.parentElement; }
                if (related) { dup = true; break; }
              }
              if (!dup) uniq.push(rows[u]);
            }
            rows = uniq;
            // 품절·판매불가 행 제외
            var live = [];
            for (var q = 0; q < rows.length; q++) { if (!isSoldOut(rows[q].text)) live.push(rows[q]); }
            if (!live.length) live = rows;
            if (!live.length) {
              return JSON.stringify({ ok: true, open: true, mode: mode, rows: 0, clicked: false,
                layer_text: textOf(scope).slice(0, 240) });
            }
            // 화면 위쪽 순서(쿠팡 기본 정렬)로 정렬
            live.sort(function (a, b2) { return (a.top - b2.top) || (a.left - b2.left); });

            // 3) 고르기 — 품절을 뺀 뒤 **화면 맨 위 행**(쿠팡 기본 정렬 = 사람이 목록을 열었을 때 첫 줄)
            var pick = live[0];
            try { if (pick.btn.scrollIntoView) pick.btn.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = clickEl(pick.btn);
            if (clicked && pick.btn.setAttribute) {
              try { pick.btn.setAttribute('data-cb-seller-pick', '1'); } catch (e) {}
            }
            return JSON.stringify({ ok: true, open: true, mode: mode, clicked: clicked, rows: live.length,
              label: pick.label || 'row', price: pick.price, seller: pick.text, rocket: !!pick.rocket,
              cart_clicked: !!(clicked && mode === 'cart_button'), row_clicked: !!(clicked && mode === 'row'),
              tag: String(pick.btn.tagName || '').toUpperCase() });
          } catch (e) {
            return JSON.stringify({ ok: false, open: false, error: String(e) });
          }
        })()
    """.trimIndent()

    private val CART_CONFIRM_CLICK_JS = """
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
                if (/dialog|modal|layer|popup|sheet|drawer/i.test(cls + ' ' + role)) return true;
                p = p.parentElement;
              }
              return false;
            }

            var all = document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]');
            var target = null;
            var label = '';
            for (var i = 0; i < all.length && i < 400; i++) {
              var el = all[i];
              if (!visible(el)) continue;
              if (el.disabled === true) continue;
              try { if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue; } catch (e) {}
              try { if (el.getAttribute && el.getAttribute('data-cb-main') === '1') continue; } catch (e) {}
              // v2.11: 판매자 목록에서 이미 누른 행의 담기 버튼은 다시 누르지 않습니다(수량 2개로 늘어나는 것을 막음).
              try { if (el.getAttribute && el.getAttribute('data-cb-seller-pick') === '1') continue; } catch (e) {}
              var lh = '';
              try { lh = String((el.getAttribute && el.getAttribute('href')) || ''); } catch (e) {}
              if (/cartview|cart\.pkg|cart\.coupang\.com|\/nm\/cart/i.test(lh)) continue;
              var t = norm(el.innerText || el.textContent || el.value);
              if (!t || t.length > 20) continue;
              if (!/장바구니\s*(에)?\s*(담기|추가)/.test(t)) continue;
              if (t.indexOf('바로') >= 0) continue;
              if (!inLayer(el)) continue;
              target = el;
              label = t;
              break;
            }

            // v1.6: 바텀시트의 담기 버튼이 button/a 가 아니라 div/span 인 경우를 함께 찾습니다.
            if (!target) {
              var loose = document.querySelectorAll('div, span');
              var fallback = null;
              for (var d = 0; d < loose.length; d++) {
                var cand = loose[d];
                var ct = norm(cand.innerText || cand.textContent || '');
                if (!ct || ct.length > 14) continue;
                if (!/^(장바구니\s*담기|장바구니에\s*담기|장바구니\s*(에\s*)?(추가|넣기))$/.test(ct)) continue;
                if (!visible(cand)) continue;
                if (!inLayer(cand)) continue;
                try { if (cand.getAttribute && cand.getAttribute('data-cb-main') === '1') continue; } catch (e) {}
                try { if (cand.getAttribute && cand.getAttribute('data-cb-seller-pick') === '1') continue; } catch (e) {}
                var ch = '';
                try { ch = String((cand.getAttribute && cand.getAttribute('href')) || ''); } catch (e) {}
                if (/cartview|cart\.pkg|cart\.coupang\.com|\/nm\/cart/i.test(ch)) continue;
                var hasElKids = false;
                for (var q = 0; q < cand.childNodes.length; q++) {
                  if (cand.childNodes[q] && cand.childNodes[q].nodeType === 1) { hasElKids = true; break; }
                }
                if (!hasElKids) { fallback = cand; break; }
                if (!fallback) fallback = cand;
              }
              target = fallback;
              label = fallback ? norm(fallback.innerText || fallback.textContent || '') : '';
            }

            if (!target) return JSON.stringify({ ok: true, clicked: false });
            try { target.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = false;
            var tagName = String(target.tagName || '').toUpperCase();
            function fire(el, type) {
              try { el.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window })); return true; } catch (e) { return false; }
            }
            if (tagName !== 'BUTTON' && tagName !== 'A' && tagName !== 'INPUT') {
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

    private val CART_STATE_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function digits(s) {
              var m = String(s == null ? '' : s).replace(/[^0-9]/g, '');
              if (!m) return null;
              var v = parseInt(m, 10);
              return (v >= 0 && v <= 999) ? v : null;
            }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 1 || r.height < 1) return false;
                var st = window.getComputedStyle(el);
                if (!st) return true;
                if (st.visibility === 'hidden' || st.display === 'none') return false;
                if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                return true;
              } catch (e) { return true; }
            }
            function bodyText() {
              try {
                if (!document.body) return '';
                return String(document.body.innerText || document.body.textContent || '');
              } catch (e) { return ''; }
            }

            // ------------------------------------------------------------
            // 1) 장바구니 담기 요청 훅 (XHR + fetch). 실제 담기 API 응답을 봅니다.
            // ------------------------------------------------------------
            try {
              if (!window.__cbHook) {
                var rec = { adds: [], last: null };
                window.__cbHook = rec;
                var note = function (method, url, status, body) {
                  try {
                    var u = String(url || '');
                    if (!/cart/i.test(u)) return;
                    var m = String(method || 'GET').toUpperCase();
                    if (m === 'GET' || m === 'HEAD') return;
                    var b = String(body || '').slice(0, 600);
                    var failed = /"(rCode|resultCode|code|status)"\s*:\s*"?-/.test(b) ||
                      /"success"\s*:\s*false|"ok"\s*:\s*false|이미\s*품절|옵션이\s*필요|옵션을\s*선택/i.test(b);
                    var item = {
                      method: m, url: u.slice(0, 180), status: parseInt(status, 10) || 0,
                      ok: (status >= 200 && status < 400 && !failed), msg: b.slice(0, 200), at: Date.now()
                    };
                    rec.adds.push(item);
                    rec.last = item;
                    if (rec.adds.length > 8) rec.adds.shift();
                  } catch (e) {}
                };
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
                  var XO = window.XMLHttpRequest.prototype.open;
                  var XS = window.XMLHttpRequest.prototype.send;
                  window.XMLHttpRequest.prototype.open = function (mth, url) {
                    try { this.__cbUrl = url; this.__cbMethod = mth; } catch (e) {}
                    return XO.apply(this, arguments);
                  };
                  window.XMLHttpRequest.prototype.send = function () {
                    var xhr = this;
                    try {
                      xhr.addEventListener('loadend', function () {
                        try {
                          var txt = '';
                          try { txt = xhr.responseText || ''; } catch (e) {}
                          note(xhr.__cbMethod, xhr.__cbUrl, xhr.status, txt);
                        } catch (e) {}
                      });
                    } catch (e) {}
                    return XS.apply(this, arguments);
                  };
                }
                if (window.fetch) {
                  var of = window.fetch;
                  window.fetch = function (input, init) {
                    var u = '';
                    var mth = 'GET';
                    try {
                      u = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                      mth = (init && init.method) ? init.method : ((input && input.method) ? input.method : 'GET');
                    } catch (e) {}
                    return of.apply(this, arguments).then(function (res) {
                      try {
                        if (/cart/i.test(String(u))) {
                          var clone = res.clone();
                          clone.text().then(function (t) { note(mth, u, res.status, t); }).catch(function () {});
                        }
                      } catch (e) {}
                      return res;
                    });
                  };
                }
              } else {
                // v1.7: 이미 상세 화면에 머문 채 두 번째 담기 요청이 올 수 있습니다.
                //       이전 요청의 담기 API 기록은 이번 클릭의 성공 근거가 아니므로 비웁니다.
                try { window.__cbHook.adds = []; window.__cbHook.last = null; } catch (e2) {}
              }
            } catch (e) {}

            // ------------------------------------------------------------
            // 2) 장바구니 배지 숫자
            // ------------------------------------------------------------
            function readCartCount() {
              var sels = ['#cartCount', '.cart-count', '[class*="cart-count"]', '[class*="cartCount"]',
                '[class*="CartCount"]', '[class*="cart_count"]'];
              for (var i = 0; i < sels.length; i++) {
                var els = document.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 6; j++) {
                  var v = digits(els[j].textContent);
                  if (v !== null) return { count: v, source: sels[i] };
                }
              }
              var links = document.querySelectorAll('a[href*="cart"], a[href*="Cart"], button[aria-label*="장바구니"], a[aria-label*="장바구니"]');
              var attrs = ['data-count', 'data-cart-count', 'data-cartcount', 'aria-label', 'title'];
              for (var k = 0; k < links.length && k < 12; k++) {
                var el = links[k];
                for (var a = 0; a < attrs.length; a++) {
                  var av = el.getAttribute ? el.getAttribute(attrs[a]) : null;
                  if (!av || !/[0-9]/.test(av)) continue;
                  var av2 = digits(av);
                  if (av2 !== null && av2 <= 99) return { count: av2, source: 'attr:' + attrs[a] };
                }
                var t = norm(el.textContent);
                var mm = t.match(/([0-9]{1,3})\s*$/);
                if (!mm && t.indexOf('장바구니') >= 0) {
                  mm = t.match(/장바구니\s*[\(\[]?\s*([0-9]{1,3})\s*[\)\]]?\s*$/);
                }
                if (mm) return { count: parseInt(mm[1], 10), source: 'link_text' };
              }
              var tm = norm(document.title || '').match(/장바구니\s*[\(\[]?\s*([0-9]{1,3})/);
              if (tm) return { count: parseInt(tm[1], 10), source: 'title' };
              return { count: null, source: '' };
            }

            // ------------------------------------------------------------
            // 3) 클릭 전 문구 스냅샷 (페이지에 원래 있던 문구를 성공으로 오판하지 않기)
            // ------------------------------------------------------------
            var CONFIRM = ['장바구니에 담았습니다', '장바구니에 상품이 담겼습니다', '장바구니에 담겼습니다',
              '장바구니에 추가되었습니다', '장바구니에 추가했습니다', '장바구니로 이동',
              '이미 담긴 상품', '이미 장바구니에 담긴'];
            var OPTION = ['옵션을 선택', '옵션 선택', '필수옵션', '옵션을 먼저'];
            function flags() {
              var text = bodyText();
              var o = { confirm: {}, option: {} };
              for (var i = 0; i < CONFIRM.length; i++) o.confirm[CONFIRM[i]] = text.indexOf(CONFIRM[i]) >= 0;
              for (var j = 0; j < OPTION.length; j++) o.option[OPTION[j]] = text.indexOf(OPTION[j]) >= 0;
              return o;
            }

            var cart = readCartCount();
            var snap = { at: Date.now(), url: location.href, cart: cart, flags: flags() };
            window.__cbPre = snap;
            return JSON.stringify({
              ok: true,
              cart_count: cart.count,
              cart_count_source: cart.source,
              flags: snap.flags,
              hooked: !!window.__cbHook
            });
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e) });
          }
        })()
    """.trimIndent()

    private val CART_VERIFY_JS = """
        (function () {
          try {
            var out = {
              confirmed: false, added_signals: [], needs_option: false, option_evidence: '',
              login_required: false, message: '', cart_count: null, cart_count_before: null,
              hook_adds: 0, hook_add_ok: false, confirm_text: '', on_cart_page: false, cart_page_match: false,
              dialog: false, badge_appeared: false
            };

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function digits(s) {
              var m = String(s == null ? '' : s).replace(/[^0-9]/g, '');
              if (!m) return null;
              var v = parseInt(m, 10);
              return (v >= 0 && v <= 999) ? v : null;
            }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 1 || r.height < 1) return false;
                var st = window.getComputedStyle(el);
                if (!st) return true;
                if (st.visibility === 'hidden' || st.display === 'none') return false;
                if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                return true;
              } catch (e) { return true; }
            }
            function bodyText() {
              try {
                if (!document.body) return '';
                return String(document.body.innerText || document.body.textContent || '');
              } catch (e) { return ''; }
            }
            function readCartCount() {
              var sels = ['#cartCount', '.cart-count', '[class*="cart-count"]', '[class*="cartCount"]',
                '[class*="CartCount"]', '[class*="cart_count"]'];
              for (var i = 0; i < sels.length; i++) {
                var els = document.querySelectorAll(sels[i]);
                for (var j = 0; j < els.length && j < 6; j++) {
                  var v = digits(els[j].textContent);
                  if (v !== null) return { count: v, source: sels[i] };
                }
              }
              var links = document.querySelectorAll('a[href*="cart"], a[href*="Cart"], button[aria-label*="장바구니"], a[aria-label*="장바구니"]');
              var attrs = ['data-count', 'data-cart-count', 'data-cartcount', 'aria-label', 'title'];
              for (var k = 0; k < links.length && k < 12; k++) {
                var el = links[k];
                for (var a = 0; a < attrs.length; a++) {
                  var av = el.getAttribute ? el.getAttribute(attrs[a]) : null;
                  if (!av || !/[0-9]/.test(av)) continue;
                  var av2 = digits(av);
                  if (av2 !== null && av2 <= 99) return { count: av2, source: 'attr:' + attrs[a] };
                }
                var t = norm(el.textContent);
                var mm = t.match(/([0-9]{1,3})\s*$/);
                if (!mm && t.indexOf('장바구니') >= 0) {
                  mm = t.match(/장바구니\s*[\(\[]?\s*([0-9]{1,3})\s*[\)\]]?\s*$/);
                }
                if (mm) return { count: parseInt(mm[1], 10), source: 'link_text' };
              }
              var tm = norm(document.title || '').match(/장바구니\s*[\(\[]?\s*([0-9]{1,3})/);
              if (tm) return { count: parseInt(tm[1], 10), source: 'title' };
              return { count: null, source: '' };
            }

            var CONFIRM = ['장바구니에 담았습니다', '장바구니에 상품이 담겼습니다', '장바구니에 담겼습니다',
              '장바구니에 추가되었습니다', '장바구니에 추가했습니다', '장바구니로 이동',
              '이미 담긴 상품', '이미 장바구니에 담긴'];
            var OPTION = ['옵션을 선택', '옵션 선택', '필수옵션', '옵션을 먼저'];
            var text = bodyText();

            var pre = window.__cbPre || null;
            out.cart_count_before = (pre && pre.cart) ? pre.cart.count : null;

            var href = String(location.href || '');
            if (href.indexOf('login.coupang.com') >= 0 || href.indexOf('/member/login') >= 0) {
              out.login_required = true;
              out.message = '로그인이 필요합니다';
              return JSON.stringify(out);
            }

            // 1) 장바구니 배지
            var now = readCartCount();
            out.cart_count = now.count;
            var beforeCount = out.cart_count_before;
            if (beforeCount !== null && now.count !== null && now.count > beforeCount) out.added_signals.push('badge_increase');
            if (beforeCount === null && now.count !== null && now.count >= 1) out.badge_appeared = true;

            // 2) 담기 API 응답 훅
            if (window.__cbHook && window.__cbHook.adds) {
              var adds = window.__cbHook.adds;
              out.hook_adds = adds.length;
              out.hook_fail_msg = '';
              for (var i = 0; i < adds.length; i++) {
                if (adds[i] && adds[i].ok) { out.hook_add_ok = true; break; }
              }
              if (!out.hook_add_ok) {
                for (var i2 = adds.length - 1; i2 >= 0; i2--) {
                  if (adds[i2] && adds[i2].msg) { out.hook_fail_msg = adds[i2].msg; break; }
                }
              }
              if (out.hook_add_ok) out.added_signals.push('cart_api_ok');
            }

            // 3) 클릭 전에 없던 안내 문구
            var newConfirm = '';
            var newOption = '';
            for (var ci = 0; ci < CONFIRM.length; ci++) {
              var phrase = CONFIRM[ci];
              if (text.indexOf(phrase) < 0) continue;
              if (pre && pre.flags && pre.flags.confirm && pre.flags.confirm[phrase]) continue;
              newConfirm = phrase;
              break;
            }
            for (var oi = 0; oi < OPTION.length; oi++) {
              var ophrase = OPTION[oi];
              if (text.indexOf(ophrase) < 0) continue;
              if (pre && pre.flags && pre.flags.option && pre.flags.option[ophrase]) continue;
              newOption = ophrase;
              break;
            }
            out.confirm_text = newConfirm;
            out.option_evidence = newOption;

            // 4) 장바구니 페이지로 넘어갔는지 (그 페이지에 이 상품이 있는지)
            if (/cart\.pkg|cartview|\/nm\/cart|(^|\.|\/\/)cart\.coupang|\/cart(\?|$|\/)/.test(href)) {
              out.on_cart_page = true;
              try {
                if (document.querySelector('a[href*="/vp/products/__PID__"]') ||
                    document.querySelector('[data-product-id="__PID__"]')) {
                  out.cart_page_match = true;
                  out.added_signals.push('cart_page_match');
                }
              } catch (e) {}
            }

            // 5) 뜬 창(모달/바텀시트)이 있는지
            try {
              var layerSel = '[role="dialog"], [aria-modal="true"], [class*="modal"], [class*="Modal"], [class*="layer"], [class*="Layer"], [class*="popup"], [class*="Popup"], [class*="bottomSheet"], [class*="bottom-sheet"], [class*="BottomSheet"], [class*="toast"], [class*="Toast"]';
              var layers = document.querySelectorAll(layerSel);
              for (var li = 0; li < layers.length && li < 10; li++) {
                var lt = norm(layers[li].innerText || layers[li].textContent || '');
                if (!lt) continue;
                if (!visible(layers[li])) continue;
                out.dialog = true;
                if (lt.length < 400 && lt.indexOf('옵션') >= 0 && lt.indexOf('선택') >= 0) {
                  if (!out.option_evidence) out.option_evidence = 'layer';
                  out.needs_option = true;
                }
                break;
              }
            } catch (e) {}

            if (newConfirm) out.added_signals.push('confirm_text');
            if (newConfirm) out.confirmed = true;
            if (!out.confirmed && out.added_signals.length > 0) out.confirmed = true;
            if (!out.confirmed && out.badge_appeared && (out.hook_adds > 0 || out.dialog)) out.confirmed = true;
            // 담기 API 가 돌려준 실패 사유도 근거로 썼습니다
            if (!out.confirmed && out.hook_fail_msg) {
              if (/옵션|option/i.test(out.hook_fail_msg)) {
                out.needs_option = true;
                out.option_evidence = 'api';
              } else if (/이미/.test(out.hook_fail_msg)) {
                out.confirmed = true;
                out.added_signals.push('already_in_cart');
                out.message = '이미 장바구니에 담긴 상품입니다';
              }
            }

            // 품절은 "이 페이지의 구매/담기 버튼"에서만 봅니다.
            // 장바구니 화면에 있는 다른 상품의 "품절일 수 있습니다" 문구를 오인하지 않기 위함입니다.
            var soldOut = false;
            try {
              var buyEl = document.querySelector('button.prod-buy-btn, .prod-buy-btn, [class*="buyBtn"], [class*="buy-btn"], button.prod-cart-btn, .prod-cart-btn');
              if (buyEl) {
                var bt = norm(buyEl.innerText || buyEl.textContent || buyEl.value || '');
                soldOut = /품절/.test(bt) || buyEl.disabled === true ||
                  /soldout|sold-out/i.test(String(buyEl.className || ''));
              }
            } catch (e) {}
            out.sold_out_signal = soldOut;

            if (out.confirmed) {
              out.needs_option = false;
              if (out.message) { /* 이미 정한 메시지 유지 */ }
              else if (newConfirm) out.message = newConfirm;
              else if (out.hook_add_ok) out.message = '장바구니에 담았습니다';
              else if (out.cart_page_match) out.message = '장바구니에 담겼습니다(장바구니 화면 확인)';
              else if (now.count !== null && beforeCount !== null) out.message = '장바구니에 담았습니다(배지 ' + beforeCount + ' → ' + now.count + ')';
              else out.message = '장바구니에 담았습니다';
            } else if (out.needs_option || newOption) {
              if (newOption && !out.needs_option) out.needs_option = true;
              out.message = '옵션 선택이 필요합니다';
            } else if (soldOut && !out.on_cart_page) {
              out.message = '품절일 수 있습니다';
            } else {
              out.message = '담김 여부를 확인하지 못했습니다';
            }

            // 장바구니 화면으로 넘어갔는데 이 상품이 안 보이면 "담김"이 아니라 이동만 된 것으로 봅니다.
            if (!out.confirmed && out.on_cart_page && !out.cart_page_match) {
              out.wrong_navigation = true;
              out.message = '장바구니 화면으로만 이동했습니다(담김 미확인)';
            }

            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ confirmed: false, login_required: false, message: String(e), error: String(e) });
          }
        })()
    """.trimIndent()

    // ------------------------------------------------------------------
    // v1.3: 사람처럼 탐색하기 위한 페이지 상태 · 홈 검색 · 링크 클릭
    // ------------------------------------------------------------------

    /** 지금 화면이 어디인지(쿠팡인지, 차단 페이지인지) 알려줍니다. */
    private val PAGE_STATE_JS = """
        (function () {
          try {
            var out = {
              ok: true, href: String(location.href || ''), host: '',
              on_coupang: false, blocked: false, ready: String(document.readyState || '')
            };
            var m = out.href.match(/^https?:\/\/([^\/:?#]+)/i);
            out.host = m ? String(m[1] || '').toLowerCase() : '';
            if (out.host === 'coupang.com' || /(^|\.)coupang\.com$/.test(out.host)) out.on_coupang = true;
            if (document.body) {
              var text = document.body.textContent || '';
              if (text.indexOf('사용권한이 없습니다') >= 0 || text.indexOf('Access Denied') >= 0) out.blocked = true;
            }
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /** 모바일 쿠팡 홈이 열렸는지 (주소가 쿠팡이고 본문이나 검색창이 보이면 1) */
    private val HOME_READY_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var href = String(location.href || '');
            if (!/^https?:\/\/([a-z0-9-]+\.)*coupang\.com(\/|$)/i.test(href)) return 0;
            var body = document.body ? (document.body.innerText || document.body.textContent || '') : '';
            if (body.length > 30) return 1;
            if (document.querySelector('input[name="q"], input[type="search"], input[placeholder*="검색"]')) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * 홈에서 사람처럼 검색한다.
     *   1) '쿠팡앱으로 보기' 같은 앱 설치 유도 모달/배너를 닫고
     *   2) 홈 검색창에 검색어를 넣은 뒤(React 호환 setter + input/change 이벤트)
     *   3) 폼 제출 → 돋보기 버튼 → 주소 이동 순서로 결과 페이지를 연다.
     * 검색창이 없으면 상단 검색 버튼을 눌러 검색 화면을 여는 것까지만 하고 알려준다(opened_search).
     */
    private val HOME_SEARCH_JS = """
        (function () {
          try {
            var out = {
              ok: true, href: String(location.href || ''), input_found: false, value_set: false,
              submitted: false, via: '', closed_modal: 0, opened_search: false, reason: ''
            };

            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) return false;
                var st = window.getComputedStyle(el);
                if (st) {
                  if (st.visibility === 'hidden' || st.display === 'none') return false;
                  if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                }
                return true;
              } catch (e) { return true; }
            }
            function fire(el, name) {
              try { el.dispatchEvent(new Event(name, { bubbles: true })); return true; } catch (e) {}
              try {
                el.dispatchEvent(new MouseEvent(name, { bubbles: true, cancelable: true, view: window }));
                return true;
              } catch (e) {}
              return false;
            }
            // React/네이티브 입력이 모두 알아듣도록 프로토타입 setter 로 값을 넣고 이벤트를 띄운다.
            function setValue(el, value) {
              try {
                var proto = null;
                if (String(el.tagName).toUpperCase() === 'TEXTAREA' && window.HTMLTextAreaElement) {
                  proto = window.HTMLTextAreaElement.prototype;
                } else if (window.HTMLInputElement) {
                  proto = window.HTMLInputElement.prototype;
                }
                if (proto) {
                  var d = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (d && d.set) d.set.call(el, value);
                }
              } catch (e) {}
              if (String(el.value == null ? '' : el.value) !== value) {
                try { el.value = value; } catch (e) {}
              }
              if (String(el.value == null ? '' : el.value) !== value) {
                try { el.setAttribute('value', value); } catch (e) {}
              }
              return String(el.value == null ? '' : el.value) === value;
            }

            // 1) 앱 설치 유도 모달/배너 닫기
            try {
              var boxes = document.querySelectorAll('[role="dialog"], [class*="modal"], [class*="Modal"], ' +
                '[class*="layer"], [class*="Layer"], [class*="popup"], [class*="Popup"], ' +
                '[class*="banner"], [class*="Banner"], [class*="sheet"], [class*="Sheet"]');
              for (var bi = 0; bi < boxes.length && bi < 16; bi++) {
                var box = boxes[bi];
                if (!visible(box)) continue;
                var bt = norm(box.innerText || box.textContent || '');
                if (!bt || bt.length > 300) continue;
                if (!/쿠팡앱|쿠팡\s*앱|앱으로\s*보기|앱에서\s*보기|앱\s*설치|앱\s*다운로드/.test(bt)) continue;
                var closeBtn = null;
                var cand = box.querySelectorAll('button, a, [role="button"], span, i');
                for (var ci = 0; ci < cand.length && ci < 40; ci++) {
                  var el = cand[ci];
                  var t = norm(el.innerText || el.textContent || '');
                  var aria = String((el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || '');
                  var cls = String(el.className || '');
                  var looksClose = /닫기|close/i.test(t + ' ' + aria) || /close|Close|btn-close|btnClose/.test(cls);
                  if (!looksClose) continue;
                  if (t.length > 12 && !/^[×xX✕✖]$/.test(t)) continue;
                  if (!visible(el)) continue;
                  closeBtn = el;
                  break;
                }
                if (closeBtn) {
                  try { closeBtn.click(); out.closed_modal = out.closed_modal + 1; } catch (e) {}
                }
              }
            } catch (e) {}

            // 2) 검색창 찾기
            var INPUT_SEL = 'input[name="q"], input#q, input[type="search"], input[placeholder*="검색"], ' +
              'input[class*="search-input"], input[class*="searchInput"], input[class*="SearchInput"], ' +
              'form[action*="search"] input[type="text"], input[class*="search"]';
            var input = null;
            var nodes = document.querySelectorAll(INPUT_SEL);
            for (var ni = 0; ni < nodes.length && ni < 10; ni++) {
              var n = nodes[ni];
              if (!visible(n)) continue;
              if (n.disabled === true || n.readOnly === true) continue;
              input = n;
              break;
            }

            // 2-b) 검색창이 없으면 상단 검색 버튼/링크로 검색 화면을 연다
            if (!input) {
              var triggers = document.querySelectorAll('a[href*="/nm/search"], a[href*="/np/search"], ' +
                'button[aria-label*="검색"], a[aria-label*="검색"], ' +
                '[class*="searchBtn"], [class*="btn-search"], [class*="search-btn"]');
              for (var ti = 0; ti < triggers.length && ti < 12; ti++) {
                var tr = triggers[ti];
                if (!visible(tr)) continue;
                var thref = String((tr.getAttribute && tr.getAttribute('href')) || '');
                if (thref && thref.indexOf('q=') >= 0) continue;
                try { tr.click(); out.opened_search = true; } catch (e) {}
                if (out.opened_search) break;
              }
              out.reason = out.opened_search ? 'opened_search' : 'no_input';
              return JSON.stringify(out);
            }

            out.input_found = true;
            out.value_set = setValue(input, __QUERY__);
            try { if (input.focus) input.focus(); } catch (e) {}
            fire(input, 'input');
            fire(input, 'change');
            try { if (input._valueTracker && input._valueTracker.setValue) input._valueTracker.setValue(''); } catch (e) {}

            // 3) 폼 제출 → 돋보기 버튼 → 주소 이동
            var form = null;
            try { form = input.form || (input.closest ? input.closest('form') : null); } catch (e) {}
            if (form) {
              try {
                if (typeof form.requestSubmit === 'function') {
                  form.requestSubmit();
                  out.submitted = true;
                  out.via = 'form.requestSubmit';
                }
              } catch (e) {}
              if (!out.submitted) {
                try {
                  if (typeof form.submit === 'function') {
                    form.submit();
                    out.submitted = true;
                    out.via = 'form.submit';
                  }
                } catch (e) {}
              }
            }
            if (!out.submitted) {
              var btns = document.querySelectorAll('button[type="submit"], [class*="search"] button, ' +
                'button[aria-label*="검색"], [class*="searchBtn"], [class*="btn-search"], [class*="btnSearch"]');
              for (var bj = 0; bj < btns.length && bj < 12; bj++) {
                var b = btns[bj];
                if (!visible(b)) continue;
                if (b.disabled === true) continue;
                try { b.click(); out.submitted = true; out.via = 'button'; } catch (e) {}
                if (out.submitted) break;
              }
            }
            if (!out.submitted && out.value_set) {
              try {
                location.href = __SEARCH_URL__;
                out.submitted = true;
                out.via = 'location';
              } catch (e) {}
            }

            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e) });
          }
        })()
    """.trimIndent()

    /**
     * 지금 화면에 이 상품 링크가 보이면 그 링크를 눌러 들어간다(Referer 유지). (v1.7 보강)
     *   상세 화면 상단의 "새 상품 (9) / 반품 (1) 최저 4,820원 >" 는 /vp/products/PID/item/{itemId}/offerList
     *   로 가는 부가 링크인데, 같은 상품 번호를 품고 있어 예전 셀렉터에 첫 번째로 걸렸습니다.
     *   → offerList·리뷰·Q&A·판매자·/item/ 링크는 절대 누르지 않고,
     *     "/vp/products/PID" 로 끝나거나 뒤에 ?·# 만 붙은 "카드형 상세 링크"만 고릅니다.
     */
    /**
     * v2.10: 옵션 선택기.
     *   want 는 옵션 이름(예: "500ml, 24개"), itemId 는 옵션 번호(?itemId=), productId 는 상품 번호.
     *   돌려주는 값: {ok, selected, via, label, price, tokens, reason, scanned}
     *
     * 쿠팡 모바일 상세는 상품에 따라 ① 셀렉트 박스 ② 목록(li/button/a)
     * ③ "옵션 선택" 버튼으로 여는 바텀시트 로 옵션이 달라서 세 길을 모두 봅니다.
     * 이름 토큰이 모두 들어 있는 가장 작은 요소를 고르기 때문에, 옵션 목록 전체를 감싼
     * 큰 컨테이너를 누르는 일이 없습니다.
     *
     * v2.10 에서 고친 것 (v2.9 실기기: "500ml, 24개" 를 고르려다 하단 추천 카드를 눌러 다른
     *   상품으로 이탈하고도 option_selected:true 로 보고):
     *   1) 후보를 감싼 링크의 상품번호가 요청 상품과 다르면 무조건 제외합니다(foreign).
     *   2) 추천·연관·캐러셀 영역은 제외하고, 옵션 영역 안의 후보를 먼저 고릅니다.
     *   3) "옵션 선택" 드롭다운 열기를 전역 목록 클릭보다 먼저 시도합니다.
     *   4) 수량은 "24개"·"24캔" 처럼 단위까지 한 토큰으로 유지합니다(숫자 "24" 만으로 맞추지 않음).
     */
    private val OPTION_SELECT_JS = """
        (function () {
          try {
            var want = __OPTION__;
            var itemId = __ITEM_ID__;
            var productId = __PRODUCT_ID__;
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 1 || r.height < 1) return false;
                var st = window.getComputedStyle(el);
                if (st) {
                  if (st.visibility === 'hidden' || st.display === 'none') return false;
                  if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                }
                return true;
              } catch (e) { return true; }
            }
            function escapeRe(s) {
              var out = '';
              var special = '.^{}()[]*+?|';
              var bs = String.fromCharCode(92);
              for (var ei = 0; ei < String(s).length; ei++) {
                var ch = String(s).charAt(ei);
                if (special.indexOf(ch) >= 0) out += bs;
                out += ch;
              }
              return out;
            }
            // v2.10: 수량 토큰은 단위까지 남깁니다("24개"/"24캔"). 예전에는 접미사를 떼어 "24" 로만
            //   맞추는 바람에 어떤 24개 상품(추천 카드)에도 걸렸습니다.
            var UNITS = '개|캔|입|매|팩|병|봉|박스|세트';
            var QTY_RE = null;
            try { QTY_RE = new RegExp('^([0-9][0-9,]*)\\s*(' + UNITS + ')$'); } catch (e) { QTY_RE = null; }
            function isQty(t) { try { return !!(QTY_RE && QTY_RE.test(t)); } catch (e) { return false; } }
            function pushToken(out, t) {
              t = norm(t);
              if (!t || t.length < 2) return;
              if (out.indexOf(t) < 0) out.push(t);
            }
            function tokensOf(s) {
              var parts = String(s == null ? '' : s).toLowerCase().split(/[,\/()\[\]]+/);
              var out = [];
              for (var i = 0; i < parts.length; i++) {
                var p = norm(parts[i]);
                if (!p) continue;
                if (isQty(p)) { pushToken(out, p); continue; }
                var words = p.split(' ');
                for (var w = 0; w < words.length; w++) {
                  var q = norm(words[w]);
                  if (!q) continue;
                  pushToken(out, q);
                }
              }
              return out;
            }
            // "24개" 토큰은 같은 수량의 다른 단위 표기(개/캔/입…)를 허용하되, 숫자만으로는 맞추지 않습니다.
            function tokenRe(tok) {
              var m = String(tok).toLowerCase().match(QTY_RE);
              if (m) return '(^|[^0-9a-z])' + escapeRe(m[1]) + '\\s*(?:' + UNITS + ')([^0-9a-z]|$)';
              return '(^|[^0-9a-z])' + escapeRe(String(tok).toLowerCase()) + '([^0-9a-z]|$)';
            }
            function matchesText(text, tokens) {
              var t = ' ' + norm(text).toLowerCase() + ' ';
              if (t.length > 90) return false;
              for (var i = 0; i < tokens.length; i++) {
                var re = null;
                try { re = new RegExp(tokenRe(tokens[i])); } catch (e) { re = null; }
                if (!re || !re.test(t)) return false;
              }
              return true;
            }
            function moneyIn(text) {
              var m = norm(text).match(/([0-9][0-9,]*)\s*원/);
              if (!m) return null;
              var v = parseInt(m[1].replace(/,/g, ''), 10);
              return v > 0 ? v : null;
            }
            function moneyNear(el) {
              try {
                var own = moneyIn(el.innerText || el.textContent || '');
                if (own) return own;
                var p = el.parentElement;
                for (var i = 0; p && i < 2; i++) {
                  var pt = norm(p.innerText || p.textContent || '');
                  if (pt.length <= 140) {
                    var v = moneyIn(pt);
                    if (v) return v;
                  }
                  p = p.parentElement;
                }
              } catch (e) {}
              return null;
            }
            // ---- 상품번호·영역 가드 (v2.10) ----
            function pidOfHref(href) {
              var m = String(href || '').match(/\/(?:vp|vm|vq|np)\/products\/([0-9]+)/i);
              return m ? m[1] : '';
            }
            function idsInHref(href) {
              var out = [];
              var re = /[?&](?:itemId|vendorItemId|item_id|vendor_item_id)=([0-9]+)/g;
              var m;
              while ((m = re.exec(String(href || ''))) !== null) {
                if (out.indexOf(m[1]) < 0) out.push(m[1]);
              }
              return out;
            }
            function linkOf(el) {
              try { return (el && el.closest) ? el.closest('a') : null; } catch (e) { return null; }
            }
            function hrefOf(a) {
              try { return String(a.getAttribute('href') || a.href || ''); } catch (e) { return ''; }
            }
            // 요청 상품과 다른 상품으로 가는 링크(추천 카드·다른 판매자·offerList)인지.
            function foreignHref(href) {
              if (!href) return false;
              if (/offerlist|\/review|\/qna|\/vendor/i.test(href)) return true;
              var pid = pidOfHref(href);
              if (pid && pid !== String(productId)) return true;
              var ids = idsInHref(href);
              if (ids.length && itemId) {
                for (var i = 0; i < ids.length; i++) {
                  if (ids[i] === String(itemId)) return false;
                }
                return true;
              }
              return false;
            }
            // 요소 자신이나 그 안쪽 링크가 다른 상품·다른 옵션으로 가면 후보에서 뺍니다.
            function foreign(el) {
              if (!productId) return false;
              var a = linkOf(el);
              if (a && foreignHref(hrefOf(a))) return true;
              var inner = null;
              try { inner = (el && el.querySelector) ? el.querySelector('a') : null; } catch (e) { inner = null; }
              if (inner && foreignHref(hrefOf(inner))) return true;
              return false;
            }
            var REC_SELS = ['[class*="recommend"]', '[class*="Recommend"]', '[class*="recommendation"]',
              '[class*="Recommendation"]', '[class*="carousel"]', '[class*="Carousel"]',
              '[class*="related"]', '[class*="Related"]', '[class*="sibling"]', '[class*="Sibling"]',
              '[class*="similar"]', '[class*="Similar"]', '[class*="otherProduct"]',
              '[class*="OtherProduct"]', '[class*="other-item"]', '[role="complementary"]'];
            var OPTION_SELS = ['[class*="option"]', '[class*="Option"]', '[class*="prod-buy"]',
              '[class*="buy-header"]', '[class*="selection"]', '[class*="Selection"]',
              '[class*="dropdown"]', '[class*="Dropdown"]', '[class*="select-box"]',
              '[role="listbox"]', '[role="dialog"]', '[role="menu"]', '[class*="sheet"]', '[class*="Sheet"]'];
            function inAny(el, sels) {
              if (!el) return false;
              for (var i = 0; i < sels.length; i++) {
                try { if (el.closest && el.closest(sels[i])) return true; } catch (e) {}
              }
              return false;
            }
            function inRecZone(el) { return inAny(el, REC_SELS); }
            function inOptionZone(el) { return inAny(el, OPTION_SELS); }
            function stamp(via, label, el) {
              var price = el ? moneyNear(el) : null;
              window.__cbOption = {
                label: norm(label), via: via, price: price, at: Date.now(),
                item_id: itemId || '', product_id: productId || ''
              };
              return JSON.stringify({
                ok: true, selected: true, via: via, label: norm(label), price: price,
                item_id: itemId || '', product_id: productId || ''
              });
            }
            function clickEl(el) {
              try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
              var clicked = false;
              try { el.click(); clicked = true; } catch (e) {}
              if (!clicked) {
                try {
                  el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                  clicked = true;
                } catch (e) {}
              }
              return clicked;
            }

            var tokens = tokensOf(want);
            if (tokens.length === 0) {
              return JSON.stringify({
                ok: false, selected: false, reason: 'no_option_text',
                item_id: itemId || '', product_id: productId || ''
              });
            }

            // 1) 화면이 이미 그 옵션을 보여 주고 있으면(상품명·선택된 옵션 줄) 그대로 성공
            //    추천 영역이나 다른 상품 링크 안의 글자는 보지 않습니다(v2.10).
            var display = document.querySelectorAll(
              '.prod-buy-header__title, [class*="prod-buy-header__title"], [class*="selectedOption"], ' +
              '[class*="SelectedOption"], [class*="selected-option"], [class*="optionName"], ' +
              '[class*="option-name"], .prod-option-select, [class*="prod-option__selected"], ' +
              '[class*="selectedItem"], [class*="SelectedItem"], [class*="selected-item"], ' +
              '[class*="selectedValue"], [class*="SelectedValue"]');
            for (var d = 0; d < display.length && d < 12; d++) {
              var de = display[d];
              var dt = norm(de.innerText || de.textContent || '');
              if (!dt || dt.indexOf('옵션 선택') === 0) continue;
              if (!matchesText(dt, tokens)) continue;
              if (!visible(de)) continue;
              if (inRecZone(de) || foreign(de)) continue;
              return stamp('already', dt, de);
            }

            // 2) 셀렉트 박스
            var scanned = 0;
            var selects = document.querySelectorAll('select');
            for (var si = 0; si < selects.length && si < 5; si++) {
              var sel = selects[si];
              var opts = null;
              try { opts = sel.options; } catch (e) { opts = null; }
              if (!opts || !opts.length) continue;
              for (var oi = 0; oi < opts.length; oi++) {
                scanned++;
                var ot = norm(opts[oi].text || opts[oi].textContent || '');
                if (!matchesText(ot, tokens)) continue;
                try { sel.selectedIndex = oi; } catch (e) {}
                try { sel.value = opts[oi].value; } catch (e) {}
                try { sel.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {}
                try { sel.dispatchEvent(new Event('input', { bubbles: true })); } catch (e) {}
                return stamp('select', ot, null);
              }
            }

            // 3) 옵션 영역 안의 목록 항목 (가장 작은 요소 = 목록의 한 줄)
            //    추천·연관·캐러셀 영역과 다른 상품으로 가는 링크는 후보에서 뺍니다(v2.10).
            var CAND_SEL = 'li, button, a, label, [role="option"], [role="radio"], [role="menuitem"], [role="listitem"]';
            var cands = document.querySelectorAll(CAND_SEL);
            function pick(optionZoneOnly) {
              var best = null;
              var bestText = '';
              var bestScore = 1e9;
              for (var ci = 0; ci < cands.length && ci < 800; ci++) {
                var el = cands[ci];
                scanned++;
                var txt = norm(el.innerText || el.textContent || '');
                if (!txt || txt.length < 2) continue;
                if (!matchesText(txt, tokens)) continue;
                if (!visible(el)) continue;
                if (inRecZone(el)) continue;
                if (foreign(el)) continue;
                var optZone = inOptionZone(el);
                if (optionZoneOnly && !optZone) continue;
                var tag = String(el.tagName || '').toUpperCase();
                var role = '';
                try { role = String(el.getAttribute('role') || ''); } catch (e) {}
                var tagRank = (tag === 'LI' || tag === 'BUTTON' || tag === 'A' || tag === 'LABEL' ||
                  role === 'option' || role === 'radio') ? 0 : 1;
                var score = (optZone ? 0 : 10) + tagRank;
                if (best && (score > bestScore || (score === bestScore && txt.length >= bestText.length))) continue;
                best = el;
                bestText = txt;
                bestScore = score;
              }
              return best ? { el: best, text: bestText } : null;
            }
            var hit = pick(true);
            if (hit) {
              if (clickEl(hit.el)) return stamp('click', hit.text, hit.el);
              return JSON.stringify({
                ok: false, selected: false, reason: 'click_failed', label: hit.text, scanned: scanned,
                item_id: itemId || '', product_id: productId || ''
              });
            }

            // 4) 목록이 닫혀 있으면 "옵션 선택" 드롭다운을 먼저 열어 봅니다(전역 목록 클릭보다 우선).
            var openers = document.querySelectorAll('button, a, div, span, [role="button"], [role="combobox"]');
            for (var pi = 0; pi < openers.length && pi < 600; pi++) {
              var pe = openers[pi];
              var ptxt = norm(pe.innerText || pe.textContent || '');
              var exp = '';
              try { exp = String(pe.getAttribute('aria-expanded') || ''); } catch (e) {}
              var isLabel = ptxt.length > 0 && ptxt.length <= 24 &&
                /^(옵션\s*선택|옵션을\s*선택|옵션\s*고르기|다른\s*옵션|옵션\s*보기)/.test(ptxt);
              var isCombo = exp === 'false' && inOptionZone(pe) &&
                (String(pe.getAttribute('role') || '') === 'combobox' || pe.getAttribute('aria-haspopup') !== null);
              if (!isLabel && !isCombo) continue;
              if (!visible(pe)) continue;
              if (inRecZone(pe) || foreign(pe)) continue;
              if (clickEl(pe)) {
                return JSON.stringify({
                  ok: false, selected: false, opened: true, reason: 'selector_opened', label: ptxt,
                  tokens: tokens, scanned: scanned, item_id: itemId || '', product_id: productId || ''
                });
              }
            }

            // 5) 마지막 수단: 옵션 영역 밖의 목록 항목 — 그래도 추천·연관 영역과 다른 상품은 제외합니다.
            var loose = pick(false);
            if (loose) {
              if (clickEl(loose.el)) return stamp('click', loose.text, loose.el);
              return JSON.stringify({
                ok: false, selected: false, reason: 'click_failed', label: loose.text, scanned: scanned,
                item_id: itemId || '', product_id: productId || ''
              });
            }
            return JSON.stringify({
              ok: false, selected: false, reason: 'option_not_found',
              tokens: tokens, scanned: scanned, item_id: itemId || '', product_id: productId || ''
            });
          } catch (e) {
            return JSON.stringify({ ok: false, selected: false, error: String(e) });
          }
        })()
    """.trimIndent()

    private val PRODUCT_LINK_JS = """
        (function () {
          try {
            var pid = '__PID__';
            // v2.12: 요청한 옵션 번호. 비어 있거나 치환되지 않았으면(__...) 모든 카드 링크를 허용하던 예전 동작 그대로입니다.
            var itemKey = '__ITEM_KEY__';
            if (itemKey === '__NO_KEY__' || itemKey.indexOf('__') === 0) itemKey = '';
            function visible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) return false;
                var st = window.getComputedStyle(el);
                if (st) {
                  if (st.visibility === 'hidden' || st.display === 'none') return false;
                  if (st.opacity && parseFloat(st.opacity) < 0.05) return false;
                }
                return true;
              } catch (e) { return true; }
            }
            if (!pid || pid === '__NO_PID__') return JSON.stringify({ ok: true, clicked: false, reason: 'no_pid' });
            // 상품 번호가 경로의 한 조각으로 들어 있는지(더 긴 번호의 앞부분만 같은 경우 제외)
            var pathRe = new RegExp('/(?:vp|vm|vq|np)/products/' + pid + '(?![0-9])', 'i');
            var blockedRe = /offerlist|review|qna|\/vendor/i;
            // 카드형 상세 링크인지: /vp/products/PID 뒤에 경로가 더 없고 ?·# 만 붙는 형태
            function isCardHref(href) {
              var mark = '/products/' + pid;
              var at = href.indexOf(mark);
              if (at < 0) return false;
              var rest = href.slice(at + mark.length);
              return rest === '' || rest.charAt(0) === '?' || rest.charAt(0) === '#';
            }
            var links = document.querySelectorAll('a[href*="/products/"]');
            var target = null;
            var targetHref = '';
            var targetRank = 99;
            var skipped = 0;
            var itemSkipped = 0;
            var scanned = 0;
            for (var i = 0; i < links.length && i < 400; i++) {
              var href = String((links[i].getAttribute && links[i].getAttribute('href')) || '');
              if (!href) { try { href = String(links[i].href || ''); } catch (e) {} }
              if (href.indexOf(pid) < 0) continue;
              scanned++;
              // 같은 상품을 가리키는 부가 링크(다른 판매자·리뷰·Q&A·판매자 상품·옵션 아이템)는 누르지 않습니다.
              if (blockedRe.test(href) || href.indexOf('/item/') >= 0) { skipped++; continue; }
              if (!pathRe.test(href)) continue;
              // v2.12: 옵션 번호를 지정받았다면 그 옵션이 달린 링크만 누릅니다.
              //   홈 피드 카드(vendorItemId=91961118273 등)를 누르면 요청한 옵션이 덮어써집니다.
              if (itemKey) {
                var vm = href.match(/[?&](?:vendorItemId|itemId)=([0-9]+)/i);
                if (!vm || vm[1] !== itemKey) { skipped++; itemSkipped++; continue; }
              }
              if (!visible(links[i])) continue;
              var rank = isCardHref(href) ? 0 : 1;
              if (target && rank >= targetRank) continue;
              target = links[i];
              targetHref = href;
              targetRank = rank;
              if (rank === 0) break;
            }
            if (!target) {
              return JSON.stringify({
                ok: true, clicked: false, skipped: skipped, scanned: scanned, item_skipped: itemSkipped,
                item_key: itemKey || null,
                reason: itemSkipped > 0 ? 'item_key_mismatch' : (skipped > 0 ? 'only_offer_links' : 'no_link')
              });
            }
            try { target.scrollIntoView({ block: 'center' }); } catch (e) {}
            var clicked = false;
            try { target.click(); clicked = true; } catch (e) {}
            if (!clicked) {
              try {
                target.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                clicked = true;
              } catch (e) {}
            }
            var h = '';
            try { h = String(target.getAttribute('href') || ''); } catch (e) {}
            return JSON.stringify({
              ok: true, clicked: clicked, href: h || targetHref, skipped: skipped,
              scanned: scanned, card_link: targetRank === 0
            });
          } catch (e) {
            return JSON.stringify({ ok: false, clicked: false, error: String(e) });
          }
        })()
    """.trimIndent()
}
