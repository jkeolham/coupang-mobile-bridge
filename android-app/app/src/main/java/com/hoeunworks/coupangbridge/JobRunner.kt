package com.hoeunworks.coupangbridge

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * FCM 푸시 한 번으로 끝까지 처리하는 작업 실행기 (v2.0).
 *
 *   ① PARTIAL_WAKE_LOCK(최대 90초) 획득
 *   ② Apps Script 큐에 poll → 대기 중인 작업(jobs) 수신
 *   ③ 기존 CoupangWebEngine(화면 또는 헤드리스 WebView)으로 순서대로 실행
 *   ④ 작업마다 complete 보고 → ⑤ WakeLock 즉시 해제
 *
 * 모든 작업은 단일 스레드로 직렬화합니다(WebView 하나를 동시에 조작하지 않기 위함).
 * 토큰 등록(register_fcm)도 같은 스레드에서 처리해 스크립트 Lock 충돌을 피합니다.
 *
 * v2.4: 푸시를 받은 CoupangFcmService 가 작업이 도는 동안만 PushWorkerService(짧은 포그라운드 서비스)를
 *   띄워 백그라운드 네트워크 차단(Doze/One UI)을 막습니다. 이 클래스는 그 서비스를 끝날 때 내립니다
 *   (더 처리할 작업이 남아 있으면 유지).
 */
object JobRunner {

    private const val TAG = "JobRunner"
    private const val WAKE_LOCK_TAG = "coupangbridge:push"

    /** 푸시 하나를 처리하는 최대 시간 (WakeLock 타임아웃)
     *  v2.3: 90초 → 110초. 작업 예산(80초) 뒤에 결과 보고 재시도(최대 3회)까지
     *  wake lock 안에서 끝내기 위해서입니다. */
    private const val WAKE_LOCK_MAX_MS = 110_000L

    /** 푸시 하나로 처리할 최대 작업 수 */
    private const val MAX_JOBS_PER_PUSH = 4

    /** 푸시 하나로 쓰는 전체 시간 예산 (WakeLock 90초 안쪽) */
    private const val PUSH_BUDGET_MS = 80_000L

    /** 작업 하나에 보장하는 최소 시간 — 이보다 적게 남았으면 새 작업을 시작하지 않습니다 */
    private const val MIN_JOB_MS = 8_000L

    /** 결과 보고(complete)에 남겨 두는 시간 (재시도 포함) */
    private const val COMPLETE_RESERVE_MS = 12_000L

    /** 결과 보고 재시도 횟수·간격 (v2.3: 일시 네트워크 오류로 `leased` 에 고착되는 일 방지) */
    private const val COMPLETE_ATTEMPTS = 3
    private const val COMPLETE_RETRY_DELAY_MS = 1_500L

    private val exec = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bridge-fcm-job").apply { isDaemon = false }
    }

    /** 지금 푸시 작업을 처리 중인지 (헤드리스 WebView 정리 판단에 사용) */
    @Volatile
    var busy: Boolean = false
        private set

    /** 처리 중에 또 푸시가 왔는지 — 끝나고 큐를 한 번 더 확인합니다 */
    @Volatile
    private var wakeAgain: Boolean = false

    // ------------------------------------------------------------------
    // 공개 API
    // ------------------------------------------------------------------

    /** FCM 알림으로 깨어났을 때: 큐를 확인하고 작업까지 처리합니다. */
    fun submitPush(context: Context, source: String) {
        val app = context.applicationContext
        exec.execute { handlePush(app, source) }
    }

    /** FCM 토큰을 큐에 등록합니다(실패해도 UI 에 사유를 남깁니다). */
    fun submitFcmRegister(context: Context, fcmToken: String) {
        val app = context.applicationContext
        exec.execute {
            try {
                registerFcm(app, fcmToken)
            } catch (t: Throwable) {
                Log.e(TAG, "register_fcm 오류", t)
            }
        }
    }

    /** 단순 상태 점검(디버그 버튼 등)용. */
    fun submit(app: Context, task: () -> Unit) {
        exec.execute(task)
    }

    // ------------------------------------------------------------------
    // 푸시 처리
    // ------------------------------------------------------------------

    private fun handlePush(app: Context, source: String) {
        if (busy) {
            // 앞선 푸시가 처리 중이면 지금 큐를 두 번 건드리지 않고, 끝난 뒤 한 번 더 확인합니다.
            wakeAgain = true
            BridgeState.log("FCM 푸시(" + source + ") — 이전 작업 처리 중이라 끝난 뒤 이어서 확인합니다")
            return
        }
        busy = true
        wakeAgain = false
        val started = SystemClock.elapsedRealtime()
        BridgeState.lastPushAt = System.currentTimeMillis()
        BridgeState.lastPushSummary = "푸시 수신 → 큐 확인 중"
        BridgeState.log("FCM 푸시 수신 (" + source + ")")

        val lock = acquireWakeLock(app)
        var done = 0
        var failed = 0
        try {
            val client = Prefs.queueClient(app)

            // 토큰이 아직 등록되지 않았으면 이 기회에 다시 등록합니다.
            val token = BridgeState.fcmToken ?: Prefs.fcmToken(app)
            if (!BridgeState.fcmRegistered && !token.isNullOrBlank()) {
                registerFcm(app, token)
            }

            var round = 0
            while (round < MAX_JOBS_PER_PUSH) {
                round++
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= PUSH_BUDGET_MS) {
                    BridgeState.log("푸시 처리 시간 예산 초과 — 남은 작업은 다음 푸시에서")
                    break
                }

                val resp = client.pollJobs()
                if (resp == null) {
                    BridgeState.lastPushSummary = "큐 확인 실패(응답 없음)"
                    BridgeState.log("poll 응답을 받지 못했습니다")
                    break
                }
                if (!resp.optBoolean("ok")) {
                    val error = resp.optString("error")
                    BridgeState.lastPushSummary = "큐 확인 실패: " + error
                    BridgeState.log("poll 실패: " + resp.toString().take(160))
                    if (error == "busy") {
                        sleep(1200)
                        continue
                    }
                    break
                }

                val jobs = jobsOf(resp)
                if (jobs.length() == 0) break

                for (i in 0 until jobs.length()) {
                    val job = jobs.optJSONObject(i) ?: continue
                    val elapsedNow = SystemClock.elapsedRealtime() - started
                    if (elapsedNow >= PUSH_BUDGET_MS) break
                    val remaining = PUSH_BUDGET_MS - elapsedNow
                    // v2.3: 남은 시간이 너무 적으면 시작하지 않습니다(중간에 끊긴 작업이 leased 로 남는 원인).
                    if (remaining < MIN_JOB_MS) {
                        BridgeState.log("푸시 예산이 얼마 남지 않아 다음 작업은 다음 푸시에서")
                        break
                    }
                    val id = job.optString("id")
                    val type = job.optString("type")
                    val params = job.optJSONObject("params") ?: JSONObject()

                    val out = runJob(app, type, params, started + PUSH_BUDGET_MS - COMPLETE_RESERVE_MS)
                    var ok = out.optBoolean("ok")
                    var error: String? = if (ok) null else
                        out.optString("error").ifBlank { out.optString("message") }.ifBlank { "unknown" }
                    // 결과 자체는 받았지만 담기가 확인되지 않은 경우도 실패로 표시합니다.
                    if (ok && (type == "cart_add" || type == "naver_cart_add" ||
                            out.optString("type") == "naver_cart_add") && !out.optBoolean("confirmed") &&
                        !out.optBoolean("needs_option") && !out.optBoolean("login_required")
                    ) {
                        // ok=true 이지만 담김 미확인 — 큐에는 성공으로 보내지 않습니다(메이가 재시도 판단).
                        ok = false
                        error = out.optString("message").ifBlank { "cart_not_confirmed" }
                        out.put("ok", false)
                        out.put("error", error)
                    }
                    if (ok) done++ else failed++

                    val summary = summarize(type, out)
                    val tookMs = out.optInt("elapsed_ms", 0)
                    val tookText = if (tookMs > 0) " (" + tookMs + "ms)" else ""
                    BridgeState.lastPushSummary = summary
                    BridgeState.lastRequest = summary
                    BridgeState.log("작업 " + typeLabel(type) + " " + (if (ok) "완료" else "실패") +
                        ": " + summary + tookText)

                    if (id.isBlank()) continue
                    // v2.3: 결과 보고는 실패하면 1.5초 간격으로 최대 3회 다시 시도합니다.
                    //   한 번 실패한 채로 두면 작업이 `leased` 에 남아 다음 푸시(또는 lease 만료)까지 멈춥니다.
                    val sent = completeWithRetry(client, id, ok, out, error)
                    if (sent == null) {
                        BridgeState.log("결과 전송 실패 " + id + " (응답 없음, " + COMPLETE_ATTEMPTS + "회 시도)")
                    } else if (!sent.optBoolean("ok")) {
                        BridgeState.log("결과 전송 실패 " + id + ": " + sent.optString("error") +
                            " (" + COMPLETE_ATTEMPTS + "회 시도)")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "푸시 처리 오류", t)
            BridgeState.lastPushSummary = "푸시 처리 오류: " + (t.message ?: t.javaClass.simpleName)
            BridgeState.log("푸시 처리 오류: " + (t.message ?: t.javaClass.simpleName))
        } finally {
            releaseWakeLock(lock)
            val sec = ((SystemClock.elapsedRealtime() - started) / 1000L)
            BridgeState.log("푸시 처리 끝 (성공 " + done + " / 실패 " + failed + ", " + sec + "초)")
            busy = false
            // 무전력: 작업이 끝나면 백그라운드 WebView 를 바로 내립니다.
            WebViewHost.destroyHeadless()
            if (wakeAgain) {
                wakeAgain = false
                BridgeState.log("대기 중이던 푸시가 있어 큐를 한 번 더 확인합니다")
                exec.execute { handlePush(app, "deferred") }
            } else {
                // v2.4: 더 처리할 작업이 없으면 작업용 포그라운드 서비스를 즉시 내립니다(무전력 대기 유지).
                PushWorkerService.stop(app)
            }
        }
    }

    /** poll 응답에서 작업 배열을 꺼냅니다(v2 `jobs` 배열 / v1 `job` 1건 모두 지원). */
    private fun jobsOf(resp: JSONObject): JSONArray {
        val many = resp.optJSONArray("jobs")
        if (many != null) return many
        val one = resp.optJSONObject("job")
        if (one != null) return JSONArray().put(one)
        return JSONArray()
    }

    /**
     * v2.3: 작업 결과 보고(complete)를 최대 3회까지 다시 시도합니다.
     *
     * 예전에는 `client.completeJob()` 을 한 번만 호출하고 끝내서, 그 한 번이 일시적인 네트워크
     * 오류(응답 없음 · 5xx · `busy`)로 실패하면 그 작업은 큐에서 `leased` 상태로 남았습니다.
     * lease 가 120초라 그동안 다음 작업이 밀렸고, 메이는 결과를 받지 못했습니다.
     * 큐의 complete 는 같은 job_id 중복 보고를 멱등하게 무시하므로 재시도가 안전합니다.
     */
    private fun completeWithRetry(
        client: AppsScriptQueueClient,
        id: String,
        ok: Boolean,
        out: JSONObject,
        error: String?
    ): JSONObject? {
        var last: JSONObject? = null
        for (attempt in 1..COMPLETE_ATTEMPTS) {
            last = client.completeJob(id, ok, out, error)
            if (last != null && last.optBoolean("ok")) {
                if (attempt > 1) BridgeState.log("결과 전송 성공(" + attempt + "회째) " + id)
                return last
            }
            val reason = when {
                last == null -> "응답 없음"
                else -> last.optString("error").ifBlank { "실패" }
            }
            BridgeState.log("결과 전송 실패 " + id + " (" + attempt + "/" + COMPLETE_ATTEMPTS + ": " + reason + ")")
            if (attempt < COMPLETE_ATTEMPTS) sleep(COMPLETE_RETRY_DELAY_MS)
        }
        return last
    }

    // ------------------------------------------------------------------
    // 작업 실행
    // ------------------------------------------------------------------

    /**
     * 작업 하나를 실행합니다.
     *
     * @param deadline 이번 푸시에서 이 작업에 줄 수 있는 마지막 시각(elapsedRealtime).
     *   결과 보고 몫을 빼 둔 값이고, WebView 생성에 걸린 시간도 이 마감 안에서 계산됩니다.
     *   v2.3: 예전에는 남은 시간을 작업 시작 시점에만 재서, WebView 생성(최대 25초) + 엔진 타임아웃이
     *   겹쳐 151초짜리 작업이 나왔습니다(0064/0065, leased 고착).
     */
    private fun runJob(app: Context, type: String, params: JSONObject, deadline: Long): JSONObject {
        if (type == "health") return health(app)
        // v2.13: 대한항공 작업은 별도 엔진으로(kal_* type 또는 기존 type + params.site="koreanair").
        if (isKalJob(type, params)) return runKalJob(app, type, params, deadline)
        // v2.5: 네이버 쇼핑 작업은 별도 엔진으로. 두 가지 방식을 모두 받습니다.
        //   ① type = naver_search / naver_product / naver_cart_add (Apps Script 재배포 후)
        //   ② 기존 type(search/product/cart_add) + params.site = "naver" (재배포 전에도 즉시 동작)
        if (isNaverJob(type, params)) return runNaverJob(app, type, params, deadline)

        val engine = WebViewHost.ensureEngine(app)
            ?: return fail(type, "webview_unavailable", "백그라운드 WebView 를 만들지 못했습니다")

        val requested = params.optLong("timeout_ms", CoupangWebEngine.DEFAULT_TIMEOUT_MS)
        val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(MIN_JOB_MS)
        val timeout = requested.coerceIn(MIN_JOB_MS, 85_000L).coerceAtMost(left)

        return try {
            when (type) {
                "search" -> engine.search(
                    params.optString("query", ""),
                    params.optInt("limit", 10),
                    timeout
                )
                "product" -> engine.product(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optString("item_id", "").ifBlank { params.optString("vendor_item_id", "") },
                    params.optString("vendor_item_id", ""),
                    params.optString("option", ""),
                    timeout
                )
                "cart_add" -> engine.cartAdd(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optInt("quantity", 1),
                    params.optString("item_id", "").ifBlank { params.optString("vendor_item_id", "") },
                    params.optString("vendor_item_id", ""),
                    params.optString("option", ""),
                    timeout
                )
                "open" -> engine.open(params.optString("url", ""))
                // v2.1: 원격에서도 쿠키를 되돌릴 수 있게(FCM 작업 type clear_cookies / clear_block_cookies)
                // v2.2: params.storage=true 면 localStorage/sessionStorage 까지 정리(기본은 전체 초기화만)
                "clear_cookies" -> engine.clearAllCookies(
                    params.optBoolean("refresh", true),
                    params.optBoolean("storage", true)
                )
                "clear_block_cookies" -> engine.clearBlockCookies(
                    params.optBoolean("refresh", true),
                    params.optBoolean("storage", false)
                )
                "cookie_status" -> engine.cookieStatus()
                else -> fail(type, "bad_type", "알 수 없는 작업 종류: " + type)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "작업 실행 오류(" + type + ")", t)
            fail(type, "engine_error", t.message ?: t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // v2.5: 네이버 쇼핑
    // ------------------------------------------------------------------

    /** 네이버 대상인지: type 이 naver_* 이거나 params.site/target 이 naver */
    private fun isNaverJob(type: String, params: JSONObject): Boolean {
        if (type.startsWith("naver_")) return true
        val site = params.optString("site").ifBlank { params.optString("target") }.trim()
        return site.equals("naver", true) || site.equals("naver_shopping", true)
    }

    /** 네이버 작업 실행. 검색/상세/담기 외에 로그인 상태 확인을 처리합니다. */
    private fun runNaverJob(app: Context, type: String, params: JSONObject, deadline: Long): JSONObject {
        val kind = when (type) {
            "naver_search", "search" -> "search"
            "naver_product", "product" -> "product"
            "naver_cart_add", "cart_add" -> "cart_add"
            "naver_login_status", "login_status", "naver_status" -> "login_status"
            "naver_open", "open" -> "open"
            else -> return fail(type, "bad_type", "알 수 없는 네이버 작업 종류: " + type)
        }
        if (kind == "login_status") return NaverAuth.status()

        val host = WebViewHost.ensureEngine(app)
            ?: return fail(type, "webview_unavailable", "백그라운드 WebView 를 만들지 못했습니다")
        val naver = NaverWebEngine(host)

        val requested = params.optLong("timeout_ms", NaverWebEngine.DEFAULT_TIMEOUT_MS)
        val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(MIN_JOB_MS)
        val timeout = requested.coerceIn(MIN_JOB_MS, 85_000L).coerceAtMost(left)

        return try {
            when (kind) {
                "search" -> naver.search(params.optString("query", ""), params.optInt("limit", 10), timeout)
                "product" -> naver.product(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optString("store", ""),
                    params.optString("mall", ""),
                    timeout
                )
                "cart_add" -> naver.cartAdd(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optString("store", ""),
                    params.optString("mall", ""),
                    params.optInt("quantity", 1),
                    timeout
                )
                else -> naver.open(params.optString("url", ""))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "네이버 작업 실행 오류(" + type + ")", t)
            fail(type, "engine_error", t.message ?: t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // v2.13: 대한항공(예약·발권)
    // ------------------------------------------------------------------

    /** 대한항공 대상인지: type 이 kal_* 이거나 params.site/target 이 koreanair·kal */
    private fun isKalJob(type: String, params: JSONObject): Boolean {
        if (type.startsWith("kal_")) return true
        val site = params.optString("site").ifBlank { params.optString("target") }.trim().lowercase()
        return site == "koreanair" || site == "kal" || site == "korean_air"
    }

    /** 대한항공 작업 실행. awaiting_user_auth 면 알림+앱 전면 핸드오프, ticketed 면 알림 해제. */
    private fun runKalJob(app: Context, type: String, params: JSONObject, deadline: Long): JSONObject {
        val kind = when (type) {
            "kal_status", "login_status", "status" -> "status"
            "kal_search", "search" -> "search"
            "kal_mileage", "mileage" -> "mileage"
            "kal_reservations", "reservations" -> "reservations"
            "kal_book_prepare", "book_prepare" -> "book_prepare"
            "kal_issue", "issue" -> "issue"
            "kal_navigate", "open" -> "navigate"
            "kal_dom_snapshot", "dom_snapshot" -> "dom_snapshot"
            else -> return fail(type, "bad_type", "알 수 없는 대한항공 작업 종류: " + type)
        }
        val host = WebViewHost.ensureEngine(app)
            ?: return fail(type, "webview_unavailable", "백그라운드 WebView 를 만들지 못했습니다")
        val kal = KoreanAirWebEngine(host)

        val defaultTimeout = if (kind == "book_prepare" || kind == "issue") KoreanAirWebEngine.FLOW_TIMEOUT_MS
        else if (kind == "status") 60_000L
        else KoreanAirWebEngine.DEFAULT_TIMEOUT_MS
        val requested = params.optLong("timeout_ms", defaultTimeout)
        val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(MIN_JOB_MS)
        val timeout = requested.coerceIn(MIN_JOB_MS, 85_000L).coerceAtMost(left)

        val out = try {
            when (kind) {
                // v2.19: 모바일은 마일리지 화면으로 로그인을 확인하므로 status 에 최대 60초를 줍니다.
                "status" -> kal.status(timeout.coerceAtMost(60_000L))
                "search" -> kal.search(params, timeout)
                "mileage" -> kal.mileage(timeout)
                "reservations" -> kal.reservations(params, timeout)
                "book_prepare" -> kal.bookPrepare(params, timeout)
                "issue" -> kal.issue(params, timeout)
                "navigate" -> kal.navigate(params, timeout.coerceAtMost(15_000L))
                else -> kal.domSnapshot(params, timeout)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "대한항공 작업 실행 오류(" + type + ")", t)
            fail(type, "engine_error", t.message ?: t.javaClass.simpleName)
        }

        // v2.13: 사용자 직접 인증이 필요하면 앱을 전면으로 열고 알림을 띄웁니다. 발권 완료면 알림을 지웁니다.
        try {
            val status = out.optString("status")
            if (out.optBoolean("ok") && status == "awaiting_user_auth") {
                KalAuthHandoff.request(app, out)
            } else if (out.optBoolean("ok") && status == "ticketed") {
                KalAuthHandoff.clear(app)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "대한항공 핸드오프 처리 실패: " + t.message)
        }
        return out
    }

    private fun health(app: Context): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "health")
        out.put("app", "coupang-mobile-bridge")
        out.put("version", BuildConfig.VERSION_NAME)
        out.put("mode", "fcm")
        out.put("fcm_registered", BridgeState.fcmRegistered)
        out.put("fcm_token_tail", BridgeState.fcmToken?.takeLast(8) ?: JSONObject.NULL)
        out.put("last_push_at", if (BridgeState.lastPushAt > 0) BridgeState.lastPushAt else JSONObject.NULL)
        out.put("webview_ready", CoupangWebEngine.current != null)
        out.put("headless_webview", BridgeState.headlessWebView)
        out.put("foreground_worker", BridgeState.foregroundWorker)
        out.put("webview_profile", BridgeState.webViewProfile ?: JSONObject.NULL)
        // v2.5: 네이버 로그인·쿠키 상태(쿠키 이름만 확인)
        out.put("naver", NaverAuth.status())
        // v2.13: 대한항공 로그인·쿠키 상태(마지막 확인값 + 쿠키 이름만)
        out.put("koreanair", KalAuth.status())
        out.put("server", BridgeState.serverRunning)
        out.put("device", AppsScriptQueueClient.DEVICE_NAME)
        return out
    }

    private fun fail(type: String, stage: String, message: String): JSONObject {
        val out = JSONObject()
        out.put("ok", false)
        out.put("type", type)
        out.put("stage", stage)
        out.put("error", message)
        return out
    }

    // ------------------------------------------------------------------
    // 토큰 등록
    // ------------------------------------------------------------------

    private fun registerFcm(app: Context, fcmToken: String) {
        val resp = Prefs.queueClient(app).registerFcm(fcmToken)
        if (resp == null) {
            BridgeState.fcmRegistered = false
            BridgeState.fcmError = "register_fcm 응답 없음(네트워크/스크립트 확인)"
            BridgeState.log("FCM 토큰 등록 실패: 응답 없음")
            return
        }
        if (resp.optBoolean("ok")) {
            BridgeState.fcmRegistered = true
            BridgeState.fcmRegisteredAt = System.currentTimeMillis()
            BridgeState.fcmError = null
            BridgeState.log("FCM 토큰 등록 완료 (" + fcmToken.takeLast(8) + ")")
        } else {
            BridgeState.fcmRegistered = false
            val error = resp.optString("error").ifBlank { "unknown" }
            BridgeState.fcmError = when (error) {
                "unknown_action" -> "스크립트가 register_fcm 미지원 (웹앱 업데이트 필요)"
                "unauthorized" -> "토큰 불일치 (스크립트 토큰 확인)"
                else -> "register_fcm 실패: " + error
            }
            BridgeState.log("FCM 토큰 등록 실패: " + BridgeState.fcmError)
        }
    }

    // ------------------------------------------------------------------
    // 요약 / 유틸
    // ------------------------------------------------------------------

    fun typeLabel(type: String): String = when (type) {
        "search" -> "검색"
        "product" -> "상세"
        "cart_add" -> "장바구니"
        "open" -> "화면 이동"
        "health" -> "상태"
        "clear_cookies" -> "쿠키 초기화(전체)"
        "clear_block_cookies" -> "쿠키 초기화(차단)"
        "cookie_status" -> "쿠키 상태"
        "naver_search" -> "네이버 검색"
        "naver_product" -> "네이버 상세"
        "naver_cart_add" -> "네이버 장바구니"
        "naver_login_status" -> "네이버 로그인 상태"
        "naver_open" -> "네이버 화면 이동"
        "kal_status" -> "대한항공 상태"
        "kal_search" -> "대한항공 항공권 검색"
        "kal_mileage" -> "대한항공 마일리지"
        "kal_reservations" -> "대한항공 예약 조회"
        "kal_book_prepare" -> "대한항공 예약 준비"
        "kal_issue" -> "대한항공 예약·발권"
        "kal_navigate" -> "대한항공 화면 이동"
        "kal_dom_snapshot" -> "대한항공 화면 스냅샷"
        else -> type
    }

    fun summarize(type: String, out: JSONObject): String {
        val kal = out.optString("site") == "koreanair" || type.startsWith("kal_")
        val naver = out.optString("site") == "naver" || type.startsWith("naver_")
        val label = if (naver && !typeLabel(type).startsWith("네이버")) "네이버 " + typeLabel(type) else typeLabel(type)
        if (kal) return summarizeKal(type, out)
        if (!out.optBoolean("ok")) {
            val reason = out.optString("error").ifBlank { out.optString("stage") }.ifBlank { "실패" }
            return label + " 실패: " + reason
        }
        val kind = out.optString("type").ifBlank { type }
        return when (kind) {
            "search", "naver_search" -> (if (naver) "네이버 " else "") + "검색 '" + out.optString("query") + "' → " + out.optInt("count") + "건"
            "product", "naver_product" -> (if (naver) "네이버 " else "") + "상세 " + out.optString("product_id") + " → " +
                (if (out.optInt("price", 0) > 0) out.optInt("price").toString() + "원" else "가격 미확인")
            "cart_add", "naver_cart_add" -> {
                val badge = if (!out.isNull("cart_count_before") && !out.isNull("cart_count_after")) {
                    " (배지 " + out.optInt("cart_count_before") + "→" + out.optInt("cart_count_after") + ")"
                } else ""
                (if (naver) "네이버 " else "") + "장바구니 " + out.optString("product_id") + " → " + when {
                    out.optBoolean("confirmed") -> "담김" + badge
                    out.optBoolean("needs_option") -> "옵션 선택 필요"
                    out.optBoolean("login_required") -> "로그인 필요"
                    else -> "확인 필요: " + out.optString("message")
                }
            }
            "open", "naver_open" -> (if (naver) "네이버 " else "") + "화면 이동 " + out.optString("url")
            "health" -> "상태 확인 (" + out.optString("version") + ")"
            "naver_login_status" -> "네이버 상태: " + out.optString("message").ifBlank { "완료" }
            "clear_cookies", "clear_block_cookies", "cookie_status" ->
                typeLabel(type) + ": " + out.optString("message").ifBlank { "완료" }
            else -> label
        }
    }

    /** v2.13 대한항공 결과 요약 한 줄 */
    private fun summarizeKal(type: String, out: JSONObject): String {
        if (!out.optBoolean("ok")) {
            val reason = out.optString("error").ifBlank { out.optString("stage") }.ifBlank { "실패" }
            return typeLabel(type) + " 실패: " + reason
        }
        val kind = out.optString("type").ifBlank { type }
        return when (kind) {
            "kal_status" -> "대한항공 상태: " + when {
                out.optBoolean("logged_in") -> "로그인됨"
                out.isNull("logged_in") -> "미확인"
                else -> "로그인 안 됨"
            } + (if (out.optString("member_name_masked").isNotBlank()) " · " + out.optString("member_name_masked") else "")
            "kal_search" -> "대한항공 검색 " + out.optString("origin") + "→" + out.optString("destination") +
                " " + out.optString("depart_date") + " → " + out.optInt("count") + "편"
            "kal_mileage" -> "대한항공 마일리지 " +
                (if (out.isNull("total_mileage")) "미확인" else (out.opt("total_mileage") ?: "?").toString() + "마일")
            "kal_reservations" -> "대한항공 예약 " + out.optInt("count") + "건"
            "kal_book_prepare" -> "대한항공 결제 직전" +
                (if (out.isNull("final_amount")) "" else " · " + (out.opt("final_amount") ?: "?").toString() + out.optString("currency", "KRW")) +
                " (confirm 필요)"
            "kal_issue" -> when (out.optString("status")) {
                "needs_confirm" -> "대한항공 발권 확인 필요(confirm:true) · " +
                    (if (out.isNull("final_amount")) "금액 미확인" else (out.opt("final_amount") ?: "?").toString() + out.optString("currency", "KRW"))
                "awaiting_user_auth" -> "대한항공 사용자 인증 대기(앱 전면 화면에서 직접 인증)"
                "ticketed" -> "대한항공 발권 완료 PNR " + out.optString("pnr") + " · e-티켓 " + out.optString("e_ticket")
                "unconfirmed" -> "대한항공 발권 미확정(결제 클릭됨, 앱 화면에서 확인 필요)"
                else -> "대한항공 발권: " + out.optString("status")
            }
            else -> typeLabel(type)
        }
    }

    // ------------------------------------------------------------------
    // WakeLock
    // ------------------------------------------------------------------

    private fun acquireWakeLock(app: Context): PowerManager.WakeLock? {
        return try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MAX_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock 획득 실패: " + t.message)
            null
        }
    }

    private fun releaseWakeLock(lock: PowerManager.WakeLock?) {
        if (lock == null) return
        try {
            if (lock.isHeld) lock.release()
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock 해제 실패: " + t.message)
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
