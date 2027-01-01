package com.hoeunworks.coupangbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/**
 * 앱이 화면 뒤로 가도 로컬 HTTP 서버가 살아 있게 하는 포그라운드 서비스.
 * 알림 채널 + 요청 처리 중에만 잡는 짧은 WakeLock.
 *
 * 주의: WebView 는 Activity 가 들고 있습니다. Activity 가 파괴되면(최근 목록에서 앱을 밀어 지운 경우)
 * 엔진이 없어져 /health 가 webview_ready=false 로 나오고 작업은 503 으로 거절됩니다.
 */
class BridgeForegroundService : Service() {

    companion object {
        private const val TAG = "BridgeService"
        const val ACTION_START = "com.hoeunworks.coupangbridge.action.START"
        const val ACTION_STOP = "com.hoeunworks.coupangbridge.action.STOP"
        const val CHANNEL_ID = "bridge_status"
        const val NOTIFICATION_ID = 4101
        private const val WAKE_LOCK_TAG = "coupangbridge:request"

        /** 요청 하나를 처리하는 동안만 잡는 WakeLock 의 최대 유지 시간 */
        private const val WAKE_LOCK_MAX_MS = 120_000L

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var server: LocalHttpServer? = null

    // v2.17 보완: 대한항공 세션 Keep-Alive 핑 예약(메인 핸들러 + 백그라운드 실행)
    private val keepAliveHandler = Handler(Looper.getMainLooper())
    private val keepAliveTask = object : Runnable {
        override fun run() {
            scheduleKalKeepAlive()
            val engine = CoupangWebEngine.current ?: return
            if (BridgeState.kalLogin != true || engine.isWorking || BridgeState.kalPendingAuth != null) return
            Thread {
                try {
                    val out = KoreanAirWebEngine(engine).keepAlivePing()
                    if (!out.optBoolean("skipped")) {
                        BridgeState.kalKeepAliveAt = System.currentTimeMillis()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "대한항공 Keep-Alive 핑 실패: " + e.message)
                }
            }.start()
        }
    }

    private fun scheduleKalKeepAlive() {
        keepAliveHandler.removeCallbacks(keepAliveTask)
        keepAliveHandler.postDelayed(keepAliveTask, KoreanAirWebEngine.KEEP_ALIVE_INTERVAL_MS)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification("브리지 서버 시작 중…"))

        if (server == null) {
            startServer()
        }

        isRunning = true
        scheduleKalKeepAlive()
        BridgeState.serverRunning = true
        BridgeState.notifier = { text -> updateNotification(text) }
        return START_STICKY
    }

    override fun onDestroy() {
        keepAliveHandler.removeCallbacks(keepAliveTask)
        BridgeState.notifier = null
        isRunning = false
        BridgeState.serverRunning = false
        BridgeState.boundAddress = null
        server?.stop()
        server = null
        BridgeState.webViewSleeping = false
        BridgeState.log("서버 중지")
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // 서버
    // ------------------------------------------------------------------

    private fun startServer() {
        val token = Prefs.ensureToken(this)
        val port = Prefs.port(this)
        val tailscale = Net.primaryTailscale()
        if (tailscale == null && !Prefs.forceBindAll(this)) {
            val message = "Tailscale 주소를 찾지 못했습니다. Tailscale 앱이 켜져 있는지 확인하세요."
            BridgeState.lastError = message
            BridgeState.log(message)
            updateNotification(message)
            return
        }
        val bind = tailscale ?: "0.0.0.0"

        val created = LocalHttpServer(port, bind, token, object : LocalHttpServer.Router {
            override fun handle(method: String, path: String, body: String): JSONObject = route(method, path, body)
        })

        try {
            created.start()
            server = created
            BridgeState.boundAddress = bind + ":" + port
            BridgeState.lastError = null
            BridgeState.log("서버 시작 " + bind + ":" + port)
            updateNotification("실행 중 · " + bind + ":" + port)
        } catch (e: Exception) {
            Log.e(TAG, "서버 시작 실패", e)
            val message = "서버 시작 실패: " + (e.message ?: e.javaClass.simpleName)
            BridgeState.lastError = message
            BridgeState.log(message)
            updateNotification(message)
        }
    }

    private fun route(method: String, path: String, body: String): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val clean = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path

        if (method == "GET" && (clean == "/health" || clean == "/")) {
            return health()
        }
        // v2.1: 쿠키 현황은 GET 으로도 볼 수 있게 합니다(값은 노출하지 않고 이름만).
        if (method == "GET" && (clean == "/api/cookie-status" || clean == "/api/cookies")) {
            val current = CoupangWebEngine.current ?: return fail("webview_not_ready")
            val status = current.cookieStatus()
            BridgeState.lastRequest = "쿠키 상태: " + status.optString("message")
            BridgeState.log(BridgeState.lastRequest)
            return status
        }
        if (method != "POST") {
            return fail("method_not_allowed")
        }

        val params = try {
            if (body.isBlank()) JSONObject() else JSONObject(body)
        } catch (e: Exception) {
            return fail("bad_json")
        }

        val engine = CoupangWebEngine.current
        if (engine == null) {
            val out = fail("webview_not_ready")
            out.put("hint", "Z폴드8에서 브리지 앱을 한 번 열어 주세요(WebView 가 살아 있어야 합니다).")
            return out
        }

        val timeout = timeoutOf(params)
        // 상시 WakeLock 은 쓰지 않습니다. 실제 요청을 처리하는 동안만 잡고 finally 에서 바로 놓습니다.
        val wakeLock = acquireRequestWakeLock()
        val out: JSONObject = try {
            when (clean) {
                "/api/search" -> engine.search(params.optString("query", ""), params.optInt("limit", 10), timeout)
                "/api/product" -> engine.product(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optString("item_id", "").ifBlank { params.optString("vendor_item_id", "") },
                    params.optString("vendor_item_id", ""),
                    params.optString("option", ""),
                    timeout
                )
                "/api/cart/add" -> engine.cartAdd(
                    params.optString("product_id", ""),
                    params.optString("url", ""),
                    params.optInt("quantity", 1),
                    params.optString("item_id", "").ifBlank { params.optString("vendor_item_id", "") },
                    params.optString("vendor_item_id", ""),
                    params.optString("option", ""),
                    timeout
                )
                "/api/open" -> engine.open(params.optString("url", ""))
                // v2.1 쿠키 초기화: POST /api/clear-cookies {"mode":"block"|"all"}
                //   기본값은 차단 쿠키만(로그인 유지). mode=all 이면 전체 초기화.
                "/api/clear-cookies", "/api/cookies/clear" -> {
                    val all = params.optBoolean("all", false) ||
                        params.optString("mode", "block").equals("all", true)
                    val storage = params.optBoolean("storage", all)
                    if (all) engine.clearAllCookies(params.optBoolean("refresh", true), storage)
                    else engine.clearBlockCookies(params.optBoolean("refresh", true), storage)
                }
                "/api/clear-cookies/block" -> engine.clearBlockCookies(
                    params.optBoolean("refresh", true),
                    params.optBoolean("storage", false)
                )
                "/api/clear-cookies/all" -> engine.clearAllCookies(
                    params.optBoolean("refresh", true),
                    params.optBoolean("storage", true)
                )
                "/api/cookie-status" -> engine.cookieStatus()
                else -> return fail("not_found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "작업 실패", e)
            val err = fail("engine_error")
            err.put("message", e.message ?: e.javaClass.simpleName)
            err
        } finally {
            releaseRequestWakeLock(wakeLock)
        }

        out.put("device_ms", (SystemClock.elapsedRealtime() - started).toInt())
        val summary = summarize(clean, out)
        BridgeState.lastRequest = summary
        BridgeState.log(summary)
        return out
    }

    private fun health(): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("app", "coupang-mobile-bridge")
        out.put("version", BuildConfig.VERSION_NAME)
        out.put("server", server?.isRunning == true)
        out.put("webview_ready", CoupangWebEngine.current != null)
        out.put("webview_sleeping", BridgeState.webViewSleeping)
        out.put("webview_profile", BridgeState.webViewProfile ?: JSONObject.NULL)
        out.put("idle_timeout_ms", CoupangWebEngine.IDLE_TIMEOUT_MS)
        out.put("tailscale_ip", Net.primaryTailscale() ?: JSONObject.NULL)
        out.put("bound", BridgeState.boundAddress ?: JSONObject.NULL)
        out.put("tailscale_addresses", Net.tailscaleAddresses().joinToString(","))
        out.put("port", Prefs.port(this))
        out.put("last_request", BridgeState.lastRequest)
        out.put("last_error", BridgeState.lastError ?: JSONObject.NULL)
        out.put("state", BridgeState.snapshot())
        return out
    }

    private fun timeoutOf(params: JSONObject): Long {
        val requested = params.optLong("timeout_ms", CoupangWebEngine.DEFAULT_TIMEOUT_MS)
        return requested.coerceIn(5_000L, 85_000L)
    }

    private fun fail(error: String): JSONObject {
        val out = JSONObject()
        out.put("ok", false)
        out.put("error", error)
        return out
    }

    private fun badgeChange(out: JSONObject): String {
        if (out.isNull("cart_count_before") || out.isNull("cart_count_after")) return ""
        val before = out.optInt("cart_count_before", -1)
        val after = out.optInt("cart_count_after", -1)
        if (before < 0 || after < 0) return ""
        return " (배지 " + before + "→" + after + ")"
    }

    private fun summarize(path: String, out: JSONObject): String {
        if (!out.optBoolean("ok")) {
            return path.substringAfterLast('/') + " 실패: " + out.optString("error")
        }
        return when (path) {
            "/api/search" -> "검색 '" + out.optString("query") + "' → " + out.optInt("count") + "건"
            "/api/product" -> "상세 " + out.optString("product_id") + " → " +
                (if (out.optInt("price", 0) > 0) out.optInt("price").toString() + "원" else "가격 미확인")
            "/api/cart/add" -> "장바구니 " + out.optString("product_id") + " → " + when {
                out.optBoolean("confirmed") -> "담김" + badgeChange(out)
                out.optBoolean("needs_option") -> "옵션 선택 필요"
                out.optBoolean("login_required") -> "로그인 필요"
                else -> "확인 필요: " + out.optString("message")
            }
            "/api/open" -> "화면 이동 " + out.optString("url")
            "/api/clear-cookies", "/api/cookies/clear", "/api/clear-cookies/block",
            "/api/clear-cookies/all", "/api/cookie-status" ->
                "쿠키 초기화(" + out.optString("mode") + "): " + out.optString("message").ifBlank { "완료" }
            else -> path
        }
    }

    // ------------------------------------------------------------------
    // 알림 / 요청 WakeLock
    // ------------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
                channel.description = getString(R.string.channel_description)
                channel.setShowBadge(false)
                manager.createNotificationChannel(channel)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun newBuilder(): Notification.Builder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return newBuilder()
            .setContentTitle(getString(R.string.app_name) + " v" + BuildConfig.VERSION_NAME)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_bridge)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(text.take(120)))
        } catch (e: Exception) {
            Log.w(TAG, "알림 갱신 실패: " + e.message)
        }
    }

    private fun acquireRequestWakeLock(): PowerManager.WakeLock? {
        if (!Prefs.keepAwake(this)) return null
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MAX_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "요청 WakeLock 획득 실패: " + e.message)
            null
        }
    }

    private fun releaseRequestWakeLock(lock: PowerManager.WakeLock?) {
        if (lock == null) return
        try {
            if (lock.isHeld) lock.release()
        } catch (e: Exception) {
            Log.w(TAG, "요청 WakeLock 해제 실패: " + e.message)
        }
    }
}
