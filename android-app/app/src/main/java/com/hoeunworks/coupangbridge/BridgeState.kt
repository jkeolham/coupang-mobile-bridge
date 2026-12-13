package com.hoeunworks.coupangbridge

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 화면과 서비스가 함께 보는 상태 저장소.
 * 서버 스레드, 메인 스레드 어디서든 읽고 쓰므로 필드는 @Volatile, 로그는 동기화합니다.
 */
object BridgeState {

    @Volatile
    var serverRunning: Boolean = false

    @Volatile
    var boundAddress: String? = null

    @Volatile
    var webViewReady: Boolean = false

    /** WebView 가 유휴 절전(about:blank + pauseTimers) 상태인지 */
    @Volatile
    var webViewSleeping: Boolean = false

    @Volatile
    var lastRequest: String = "아직 요청 없음"

    @Volatile
    var lastError: String? = null

    // --- v2.0 FCM 푸시 대기 상태 -------------------------------------

    /** FirebaseMessaging 이 준 이 기기의 FCM 토큰 */
    @Volatile
    var fcmToken: String? = null

    /** Apps Script 큐에 register_fcm 이 성공했는지 */
    @Volatile
    var fcmRegistered: Boolean = false

    /** 마지막 register_fcm 성공 시각 (epoch ms) */
    @Volatile
    var fcmRegisteredAt: Long = 0L

    /** register_fcm / 토큰 조회 실패 사유 */
    @Volatile
    var fcmError: String? = null

    /** 마지막 FCM 푸시를 받은 시각 (epoch ms). 0 이면 아직 없음 */
    @Volatile
    var lastPushAt: Long = 0L

    /** 마지막 푸시 처리 결과 한 줄 요약 */
    @Volatile
    var lastPushSummary: String = ""

    /** 백그라운드(헤드리스) WebView 가 떠 있는지 */
    @Volatile
    var headlessWebView: Boolean = false

    /**
     * v2.2: 마지막으로 적용한 WebView 위장 정보
     * (user_agent, wv_stripped, version_stripped, requested_with, where …).
     * 폰을 직접 보지 않고 `/health`·`health` 작업으로 위장이 걸렸는지 확인하는 데 쒭니다.
     */
    @Volatile
    var webViewProfile: JSONObject? = null

    // --- v2.4 작업용 짧은 포그라운드 서비스 -------------------------

    /** 푸시 작업이 도는 동안 PushWorkerService(shortService)가 떠 있는지 */
    @Volatile
    var foregroundWorker: Boolean = false

    /** 화면(Activity)이 보이는 상태인지 — 백그라운드 FGS 시작 가능 여부 판단에 참고 */
    @Volatile
    var appVisible: Boolean = false

    // --- v2.5 네이버 쇼핑 ---

    /** 네이버 로그인 상태(마지막 확인값). null 이면 아직 확인하지 않음 */
    @Volatile
    var naverLogin: Boolean? = null

    /** 네이버 관련 호스트의 쿠키 개수(이름은 노출하지 않음) */
    @Volatile
    var naverCookieCount: Int = 0

    /** 마지막 네이버 상태 확인 시각 (epoch ms) */
    @Volatile
    var naverLoginCheckedAt: Long = 0L

    /** 서비스가 알림 문구를 갱신할 때 꽂아 두는 콜백 */
    @Volatile
    var notifier: ((String) -> Unit)? = null

    private const val MAX_LINES = 60
    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    fun log(line: String) {
        val text = stamp.format(Date()) + "  " + line
        synchronized(lines) {
            lines.addLast(text)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        notifier?.invoke(line.take(120))
    }

    fun clearLog() {
        synchronized(lines) { lines.clear() }
        lastRequest = "아직 요청 없음"
    }

    fun logText(): String = synchronized(lines) {
        if (lines.isEmpty()) "요청 기록 없음" else lines.joinToString("\n")
    }

    fun snapshot(): JSONObject {
        val o = JSONObject()
        o.put("server", serverRunning)
        o.put("bound", boundAddress ?: JSONObject.NULL)
        o.put("webview_ready", webViewReady)
        o.put("webview_sleeping", webViewSleeping)
        o.put("last_request", lastRequest)
        o.put("last_error", lastError ?: JSONObject.NULL)
        o.put("fcm_registered", fcmRegistered)
        o.put("fcm_token_tail", fcmToken?.takeLast(8) ?: JSONObject.NULL)
        o.put("fcm_error", fcmError ?: JSONObject.NULL)
        o.put("last_push_at", if (lastPushAt > 0) lastPushAt else JSONObject.NULL)
        o.put("last_push_summary", lastPushSummary)
        o.put("headless_webview", headlessWebView)
        o.put("webview_profile", webViewProfile ?: JSONObject.NULL)
        o.put("foreground_worker", foregroundWorker)
        o.put("app_visible", appVisible)
        o.put("naver", naverSnapshot())
        return o
    }

    /** v2.5: 네이버 로그인·쿠키 상태 한 덩어리(앱 화면·/health·health 작업 공통) */
    fun naverSnapshot(): JSONObject {
        val n = JSONObject()
        n.put("logged_in", naverLogin ?: JSONObject.NULL)
        n.put("cookie_count", naverCookieCount)
        n.put("checked_at", if (naverLoginCheckedAt > 0) naverLoginCheckedAt else JSONObject.NULL)
        n.put("login_url", NaverWebEngine.LOGIN_URL)
        n.put("cart_url", NaverWebEngine.CART_URL)
        return n
    }
}
