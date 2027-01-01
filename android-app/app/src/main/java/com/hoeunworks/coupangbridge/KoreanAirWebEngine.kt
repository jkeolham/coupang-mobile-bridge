package com.hoeunworks.coupangbridge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * v2.13 — 대한항공(www.koreanair.com) 예약·발권 엔진.
 *
 * 쿠팡/네이버 엔진과 같은 WebView([CoupangWebEngine.view]) 와 쿠키 저장소를 그대로 씁니다.
 * 앱 화면의 '대한항공 로그인' 으로 사용자가 한 번 직접 로그인하면 세션(쿠키·스토리지)이 유지됩니다.
 *
 * 지원 작업(JobRunner 의 kal_* 분기):
 *   kal_status        로그인 여부·회원명/스카이패스 번호(마스킹)·현재 URL
 *   kal_search        편도/왕복 검색(일반 유상 / 보너스 마일리지) → 편명·시각·운임/마일리지·잔여석
 *   kal_mileage       마일리지 잔액·등급·소멸 예정
 *   kal_reservations  내 예약 목록(PNR·구간·일시·상태·발권 여부)
 *   kal_book_prepare  항공편·운임 선택 → 탑승객 입력 → 좌석/부가서비스 → 결제 직전 스냅샷
 *   kal_issue         예약·발권. confirm:true 전에는 결제 버튼을 누르지 않는다(needs_confirm).
 *                     카드사 3DS·앱카드·간편인증·보안키패드 등 사용자 직접 인증 화면이면
 *                     awaiting_user_auth 로 핸드오프(앱 전면 + 알림)한다. 발권 완료면 PNR·e-티켓 반환.
 *   kal_navigate      대한항공 도메인 화면 이동(뒤로/새로고침 포함)
 *   kal_dom_snapshot  실기기 DOM 튜닝용 안전 스냅샷(민감 입력칸 value 는 항상 *** 마스킹)
 *
 * 안전 원칙:
 *  · 카드번호·CVC·결제 비밀번호·간편인증 PIN 같은 민감값은 파라미터로 받지도, 로그·큐·코드에 남기지도 않습니다.
 *    그런 키가 들어오면 작업을 거부합니다(sensitive_input_rejected).
 *  · 결제·발권 버튼은 kal_issue + confirm:true 일 때만, 그리고 사용자 직접 인증이 필요 없는 화면일 때만 누릅니다.
 *    사용자 인증이 필요한 화면이면 앱을 전면으로 열고 알림을 띄운 뒤 사용자가 직접 마치게 합니다.
 *  · 로그인·결제 화면의 입력값(value)은 응답·로그에 싣지 않습니다(스냅샷은 *** 마스킹).
 *
 * ⚠ 실제 대한항공 DOM(입력칸 name/id, 버튼 문구, 목록 카드 구조)은 실기기에서 아직 실측하지 않았습니다.
 *   그래서 모든 파서는 여러 선택자·문구 패턴을 함께 보고, 실패하면 `diag`(버튼·입력칸 목록)를 돌려줍니다.
 *   실기기 첫 튜닝은 `kal_dom_snapshot` 으로 실제 화면 구조를 읽어 맞추는 것을 전제로 합니다.
 */
class KoreanAirWebEngine(private val host: CoupangWebEngine) {

    companion object {
        private const val TAG = "KoreanAirWebEngine"

        const val SITE = "koreanair"

        const val HOME_URL = "https://www.koreanair.com/"
        const val LOGIN_URL = "https://www.koreanair.com/login"
        const val BOOKING_SEARCH_URL = "https://www.koreanair.com/booking/search"
        const val BOOK_AND_MANAGE_URL = "https://www.koreanair.com/booking/book-and-manage"
        const val RESERVATION_SEARCH_URL = "https://www.koreanair.com/reservation/search"
        const val MILEAGE_URL = "https://www.koreanair.com/my-mileage/overview"
        const val REFERER_URL = "https://www.koreanair.com/"

        const val DEFAULT_TIMEOUT_MS = 50_000L
        /** kal_book_prepare / kal_issue 는 여러 화면을 지나므로 더 긴 예산을 씁니다(푸시 예산 안에서 잘림) */
        const val FLOW_TIMEOUT_MS = 60_000L

        const val ENSURE_MIN_MS = 6_000L
        const val NET_RETRY_MIN_MS = 15_000L
        const val NET_RETRY_DELAY_MS = 1_500L
        const val ERROR_PAGE_PREFIX = "chrome-error://"

        const val NAV_CLEAR_TIMEOUT_MS = 1_500L
        const val WAIT_POLL_MS = 350L

        /** v2.21: kal_search 한정 데스크톱 Chrome UA 템플릿(현재 WebView 의 Chrome 버전을 그대로 씀) */
        const val DESKTOP_UA_CHROME_FALLBACK = "130.0.0.0"
        const val DESKTOP_UA_TEMPLATE = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/__VER__ Safari/537.36"
        /** v2.21: 데스크톱 UA 예매 화면의 KDS 웹컴포넌트 hydrate 대기 최대 시간 */
        const val HYDRATE_WAIT_MS = 10_000L
        /** v2.21: 콜드 스타트에서 홈이 about:blank 에 머물 때 1회 재로드 대기 최대 시간 */
        const val COLD_RETRY_WAIT_MS = 10_000L
        /** v2.17 보완: 로그인 세션 Keep-Alive 핑 간격(서비스가 예약) */
        const val KEEP_ALIVE_INTERVAL_MS = 10 * 60 * 1000L
        const val KEEP_ALIVE_TIMEOUT_MS = 25_000L
        /** KAL 작업은 엔진 인스턴스가 달라도 같은 WebView 를 쓰므로 게이트를 공유합니다. */
        val SHARED_GATE = ReentrantLock()

        /** 검색 폼이 그려지기를 기다리는 최대 시간 */
        const val FORM_WAIT_MS = 10_000L
        /** 검색을 누른 뒤 항공편 목록으로 넘어가기를 기다리는 최대 시간 */
        const val FLIGHT_LIST_WAIT_MS = 15_000L
        /** 항공편 선택 뒤 탑승객 화면을 기다리는 최대 시간 */
        const val PASSENGER_PAGE_WAIT_MS = 14_000L
        /** 단계 전환(다음 클릭) 뒤 화면이 바뀌기를 기다리는 시간 */
        const val STEP_WAIT_MS = 2_200L
        /** 결제 버튼을 누른 뒤 완료/인증 화면을 지켜보는 최대 시간 */
        const val PAY_RESULT_WAIT_MS = 12_000L
        /** 결제 직전까지 넘길 수 있는 최대 단계 수 */
        const val MAX_FLOW_STEPS = 6

        /** 대한항공 로그인 쿠키 이름 후보(이름만 확인, 값은 읽지 않음) */
        val LOGIN_COOKIE_HINTS = listOf("JSESSIONID", "SESSION", "LOGIN", "AUTH", "SKYPASS", "SSO")

        val COOKIE_HOSTS = listOf(
            "koreanair.com", "www.koreanair.com", "m.koreanair.com", "skypass.koreanair.com"
        )

        /** 결제 버튼으로만 누르는 문구 */
        val PAY_LABELS = listOf(
            "^결제하기\$", "결제\\s*하기", "^결제\$", "^결제\\s*완료\$",
            "^Pay(\\s*now)?\$", "^발권\\s*하기\$", "^발권\$"
        )

        val PAY_AVOID_LABELS = listOf(
            "취소", "Cancel", "로그인", "Login", "이전", "Back", "뒤로", "약관"
        )

        /** 다음 단계로 넘어가는 버튼 문구 */
        val NEXT_LABELS = listOf(
            "^다음\$", "^다음\\s*단계\$", "^계속\$", "^Next\$", "^Continue\$",
            "^좌석\\s*선택\\s*건너뛰기\$", "^건너뛰기\$", "^Skip\$", "운임\\s*선택\\s*계속"
        )

        val NEXT_AVOID_LABELS = PAY_LABELS + listOf(
            "취소", "Cancel", "로그인", "Login", "이전", "Back", "뒤로"
        )

        val MY_TRIPS_LABELS = listOf(
            "나의\\s*여행", "My\\s*Trips", "예약\\s*조회", "예약\\s*확인",
            "Find\\s*(a|my)?\\s*trip", "예약\\s*내역"
        )

        val MY_TRIPS_AVOID_LABELS = listOf("로그인", "Login", "취소", "Cancel")

        val RESERVATION_SUBMIT_LABELS = listOf(
            "예약\\s*조회", "^조회\$", "Search", "Find\\s*(my\\s*)?trip", "^확인\$"
        )

        val RESERVATION_AVOID_LABELS = listOf("로그인", "Login", "취소", "Cancel", "회원가입")

        /** 민감값 키 — 이 이름의 파라미터가 하나라도 오면 작업을 거부합니다. */
        val SENSITIVE_KEY_TOKENS = setOf(
            "cvc", "cvv", "csc", "pin", "password", "passwd", "cardnumber", "cardno",
            "cardnum", "cardpw", "securitycode", "paypin", "authpin", "residentnumber", "ssn"
        )

        /**
         * v2.21: 현재 모바일 크롬 UA 의 `Chrome/<버전>` 을 그대로 써서 데스크톱(Windows) Chrome UA 를 만듭니다.
         * 예) `... Chrome/130.0.0.0 Mobile Safari/537.36`
         *  → `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36`
         * WebView 버전과 Chrome 버전이 어긋나지 않게 하고, 버전을 못 찾으면 [DESKTOP_UA_CHROME_FALLBACK] 을 씁니다.
         */
        fun desktopUserAgent(currentUa: String): String {
            val m = Regex("Chrome/([0-9]+(?:\\.[0-9]+)+)").find(currentUa)
            val ver = m?.groupValues?.getOrNull(1)?.ifBlank { null } ?: DESKTOP_UA_CHROME_FALLBACK
            return DESKTOP_UA_TEMPLATE.replace("__VER__", ver)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val gate = SHARED_GATE

    @Volatile
    private var callDeadline = Long.MAX_VALUE

    @Volatile
    private var lastReadyWaitMs = 0L

    @Volatile
    private var lastTargetLabel = ""

    // v2.17 보완: 자동 재로그인 결과(자격증명 값은 담지 않음)
    @Volatile private var autoReloginAttempted = false
    @Volatile private var autoReloginSucceeded = false
    @Volatile private var autoReloginReason = ""
    @Volatile private var originalRetried = false

    // v2.21: kal_search 동안만 켰다가 finally 에서 되돌리는 데스크톱 UA 상태(진단용, 비밀값 없음)
    @Volatile private var desktopUaActive = false
    @Volatile private var desktopUaPreview = ""
    @Volatile private var desktopUaSnapshot: WebSettingsSnapshot? = null
    /** v2.21: kal-status 콜드 스타트에서 about:blank 1회 재로드를 했는지 */
    @Volatile private var coldHomeRetry = false

    /** v2.21: kal_search 동안 바꾼 WebSettings 원래 값(원복용) */
    private data class WebSettingsSnapshot(
        val userAgent: String,
        val useWideViewPort: Boolean,
        val loadWithOverviewMode: Boolean
    )

    private fun webView(): WebView = host.view()

    private fun deadlineLeft(): Long =
        if (callDeadline == Long.MAX_VALUE) Long.MAX_VALUE / 4
        else callDeadline - SystemClock.elapsedRealtime()

    private fun timeoutLeft(deadline: Long): Long =
        (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(2_000L)

    private fun remaining(deadline: Long): Long =
        (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(2_000L)

    private fun elapsed(started: Long): Int = (SystemClock.elapsedRealtime() - started).toInt()

    // ------------------------------------------------------------------
    // 공개 작업 (JobRunner 가 부릅니다)
    // ------------------------------------------------------------------

    /** kal_status — 로그인 여부, 회원명·스카이패스 번호(마스킹), 현재 URL */
    // v2.19: 모바일 레이아웃은 헤더가 없어 마일리지 화면으로 로그인을 확인하므로 시간이 더 걸립니다(기본 60초).
    fun status(timeoutMs: Long = 60_000L): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_status", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 상태 확인")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                coldHomeRetry = false
                // v2.15: about:blank/타 사이트면 홈을 먼저 열어 KAL 페이지임을 보장합니다.
                // v2.21: 콜드 스타트에서 첫 로드가 about:blank 에 머물면 홈을 1회 다시 로드해 최대 10초 기다립니다(ensureKalPage).
                if (!ensureKalPage(deadline)) {
                    return@withLock error("kal_status", "page_not_loaded", started,
                        "대한항공 홈을 열지 못했습니다(현재: " + currentUrl() + ").")
                }
                if (isBlockedPage()) return@withLock blockedError("kal_status", started)
                val state = evalJson(KAL_PAGE_STATE_JS) ?: JSONObject()
                val info = evalJson(KAL_STATUS_JS) ?: JSONObject()
                // v2.18: 로그인돼 있으면 마이페이지 패널(shadow DOM)을 열어 회원명·회원 번호·회원 등급을 읽습니다.
                //   실측: button#my-panel-btn[aria-expanded] → .mygroup__name-link / .mygroup__group-info.-member
                if (info.optBoolean("logged_in") && !isLoginUrl(currentUrl()) &&
                    (info.optString("member_name").isBlank() || info.optString("skypass_no").isBlank() || info.optString("tier").isBlank())) {
                    val pinfo = readMyPanel(deadline)
                    if (pinfo != null) {
                        if (info.optString("member_name").isBlank() && pinfo.optString("member_name").isNotBlank()) {
                            jsonPut(info, "member_name", pinfo.optString("member_name"))
                            info.put("member_name_source", "mygroup_name")
                        }
                        if (info.optString("skypass_no").isBlank() && pinfo.optString("skypass_no").isNotBlank()) {
                            jsonPut(info, "skypass_no", pinfo.optString("skypass_no"))
                            info.put("skypass_source", "mygroup")
                        }
                        if (info.optString("tier").isBlank() && pinfo.optString("tier").isNotBlank()) {
                            info.put("tier", pinfo.optString("tier"))
                            info.put("tier_source", "mygroup")
                        }
                    }
                }
                val cookies = KalAuth.cookieSummary()
                var href = currentUrl().ifBlank { state.optString("href") }
                val loginUrl = isLoginUrl(href)

                var logged: Boolean? = null
                var evidence = info.optString("login_evidence")
                if (info.has("logged_in") && !info.isNull("logged_in")) {
                    logged = info.optBoolean("logged_in")
                } else if (evidence.isBlank() &&
                    state.has("logged_in") && !state.isNull("logged_in") &&
                    state.optString("login_hint") != "logout_text") {
                    // v2.17 보완 2(kal-status 폴백 오탐): KAL_STATUS_JS 가 근거를 갖고
                    // 미확인(null)으로 둔 경우(예: conflicting_login_logout_buttons)에는
                    // 페이지 상태 폴백으로 뒤집지 않습니다. 폴백은 근거가 전혀 없을 때만,
                    // 그리고 본문 글자 기반 logout_text 힌트는 로그인 근거로 쓰지 않습니다.
                    logged = state.optBoolean("logged_in")
                }
                if (evidence.isBlank()) evidence = state.optString("login_hint")
                if (loginUrl) {
                    logged = false
                    evidence = "login_page"
                }
                // v2.17 보완(kal-status 오탐): JSESSIONID 같은 일반 쿠키 이름만으로
                // 로그인됨으로 판정하지 않습니다. 화면의 명시 근거가 없으면 null(미확인)입니다.
                if (logged == null && cookies.optInt("hint_count") > 0 && evidence.isBlank()) {
                    evidence = "cookie_hint_only"
                }

                // v2.19 실측(모바일 레이아웃 Z폴드8): 모바일 화면에는 헤더의 로그인/로그아웃 표시·마이페이지 패널이
                //   없습니다(kc-global-header shadow 가 비어 있음). 화면 근거가 없으면 마일리지 화면으로 로그인을 확인합니다.
                //   로그인돼 있으면 마일리지 카드(.mileage-my__point)가 보이고, 아니면 로그인 화면/안내 문구가 나옵니다.
                if (logged == null && !loginUrl && info.has("header_rendered") && !info.optBoolean("header_rendered", true)) {
                    val mobileCheck = verifyMobileLogin(deadline)
                    if (mobileCheck.first != null) {
                        logged = mobileCheck.first
                        evidence = mobileCheck.second
                        href = currentUrl().ifBlank { href }
                    }
                }

                val memberMasked = maskName(info.optString("member_name"))
                val skypassMasked = maskSkypass(info.optString("skypass_no"))
                val tier = info.optString("tier").trim()

                BridgeState.kalLogin = logged
                BridgeState.kalCookieCount = cookies.optInt("cookie_count")
                BridgeState.kalLoginCheckedAt = System.currentTimeMillis()
                if (memberMasked.isNotBlank()) BridgeState.kalMemberNameMasked = memberMasked
                if (skypassMasked.isNotBlank()) BridgeState.kalSkypassMasked = skypassMasked
                if (tier.isNotBlank()) BridgeState.kalTier = tier
                if (href.isNotBlank()) BridgeState.kalPageUrl = href
                BridgeState.log("대한항공 상태: " + (if (logged == true) "로그인됨" else if (logged == false) "로그인 안 됨" else "알 수 없음") +
                    (if (memberMasked.isNotBlank()) " · " + memberMasked else "") +
                    (if (skypassMasked.isNotBlank()) " · " + skypassMasked else ""))

                val out = JSONObject()
                out.put("ok", true)
                out.put("type", "kal_status")
                out.put("site", SITE)
                out.put("mode", "status")
                out.put("logged_in", logged ?: JSONObject.NULL)
                out.put("login_required", logged == false)
                out.put("login_required_manual", logged == false)
                out.put("status", if (logged == false) "login_required_manual" else if (logged == true) "logged_in" else "unknown")
                out.put("auto_relogin_attempted", autoReloginAttempted)
                out.put("auto_relogin_succeeded", autoReloginSucceeded)
                out.put("member_name_masked", if (memberMasked.isBlank()) JSONObject.NULL else memberMasked)
                out.put("skypass_no_masked", if (skypassMasked.isBlank()) JSONObject.NULL else skypassMasked)
                out.put("tier", if (tier.isBlank()) JSONObject.NULL else tier)
                out.put("current_url", href)
                out.put("title", info.optString("title").ifBlank { state.optString("title") })
                out.put("login_evidence", evidence)
                out.put("parse_warning", if (logged == true &&
                    (memberMasked.isBlank() || skypassMasked.isBlank() || tier.isBlank()))
                    "member_not_parsed" else "")
                out.put("cookie_count", cookies.optInt("cookie_count"))
                out.put("cookie_hint_count", cookies.optInt("hint_count"))
                out.put("cold_retry", coldHomeRetry)
                out.put("cookie_hosts", cookies.optJSONArray("host_names") ?: JSONArray())
                out.put("login_url", LOGIN_URL)
                out.put("checked_at", System.currentTimeMillis())
                out.put("elapsed_ms", elapsed(started))
                out.put("diag", pageStateSummary(state))
                out.put("message", if (logged == true) {
                    "대한항공 로그인됨" + (if (memberMasked.isNotBlank()) " · " + memberMasked else "") +
                        (if (skypassMasked.isNotBlank()) " · " + skypassMasked else "")
                } else if (logged == false) {
                    "대한항공 로그인 안 됨 · 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요"
                } else {
                    "대한항공 로그인 상태를 확인하지 못했습니다(화면에 로그인 표시가 없음)"
                })
                out
            } catch (t: Throwable) {
                Log.e(TAG, "kal_status 오류", t)
                error("kal_status", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /**
     * v2.17 보완 Keep-Alive 핑: 로그인된 세션이 유휴 만료되지 않게 주기적으로 홈을 확인합니다.
     * 작업 중·인증 핸드오프 중에는 건드리지 않고, 로그인 화면이면 자동 재로그인 후 홈을 다시 엽니다.
     */
    fun keepAlivePing(timeoutMs: Long = KEEP_ALIVE_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        if (host.isReleased || host.isWorking || BridgeState.kalPendingAuth != null) {
            return JSONObject().put("ok", true).put("type", "kal_keep_alive")
                .put("skipped", true).put("reason", "busy_or_handoff")
        }
        if (BridgeState.kalLogin != true) {
            return JSONObject().put("ok", true).put("type", "kal_keep_alive")
                .put("skipped", true).put("reason", "not_logged_in")
        }
        return gate.withLock {
            if (host.isWorking) return@withLock JSONObject().put("ok", true)
                .put("type", "kal_keep_alive").put("skipped", true).put("reason", "busy")
            host.beginWork("대한항공 세션 Keep-Alive")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                autoReloginAttempted = false; autoReloginSucceeded = false; autoReloginReason = ""
                loadAndWait(HOME_URL, kalGateJs("any"), kalGateJs("any"), minOf(12_000L, remaining(deadline)))
                val info = evalJson(KAL_STATUS_JS) ?: JSONObject()
                val logged = when {
                    isLoginUrl(currentUrl()) -> false
                    info.has("logged_in") && !info.isNull("logged_in") -> info.optBoolean("logged_in")
                    else -> null
                }
                if (logged != null) {
                    BridgeState.kalLogin = logged
                    BridgeState.kalLoginCheckedAt = System.currentTimeMillis()
                }
                flushCookies()
                BridgeState.log("대한항공 Keep-Alive 핑: " + when (logged) {
                    true -> "로그인 유지"; false -> "로그인 필요(수동)"; null -> "상태 미확인"
                })
                JSONObject().put("ok", true).put("type", "kal_keep_alive")
                    .put("skipped", false).put("logged_in", logged ?: JSONObject.NULL)
                    .put("login_required_manual", logged == false)
                    .put("auto_relogin_attempted", autoReloginAttempted)
                    .put("auto_relogin_succeeded", autoReloginSucceeded)
                    .put("url", currentUrl()).put("elapsed_ms", elapsed(started))
            } catch (t: Throwable) {
                Log.w(TAG, "Keep-Alive 핑 실패: " + t.message)
                JSONObject().put("ok", false).put("type", "kal_keep_alive")
                    .put("error", t.message ?: t.javaClass.simpleName)
                    .put("elapsed_ms", elapsed(started))
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** kal_search — 편도/왕복 항공편 검색(일반 유상 / 보너스 마일리지) */
    fun search(params: JSONObject, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_search", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 항공권 검색")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                // v2.21: kal_search 동안만 데스크톱 UA·PC 뷰포트로 예매 화면을 엽니다
                //   (모바일 레이아웃에서 KDS 웹컴포넌트가 hydrate 되지 않아 모달을 열지 못하던 문제).
                applyDesktopUserAgent(deadline)
                searchLocked(params, started, deadline)
            } catch (t: Throwable) {
                Log.e(TAG, "kal_search 오류", t)
                error("kal_search", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                // v2.21: 무슨 일이 있어도 원래 모바일 UA·WebSettings 로 되돌립니다(kal-status·kal-mileage·쿠팡·네이버 영향 없음).
                restoreDesktopUserAgent()
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** kal_mileage — 마일리지 잔액·등급·소멸 예정 */
    fun mileage(timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_mileage", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 마일리지 조회")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                lastTargetLabel = "my-mileage"
                loadAndWait(MILEAGE_URL, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
                if (isBlockedPage()) return@withLock blockedError("kal_mileage", started)
                if (isLoginUrl(currentUrl())) return@withLock loginRequired("kal_mileage", started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
                if (isErrorPage()) {
                    val (ok2, retried) = retryOnNetworkError {
                        loadAndWait(MILEAGE_URL, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
                    }
                    if (isErrorPage()) return@withLock networkError("kal_mileage", started, retried)
                    if (!ok2) {
                        // 계속 진행해 DOM 이 비면 아래 파싱에서 null 로 보고됩니다.
                    }
                }
                // v2.18 실측: 마일리지 화면은 SPA 가 늦게 그립니다(실기기에서 8초 뒤에도 25자, 10~20초대에 값 표시).
                //   보유 마일리지 숫자(.mileage-my__point)가 보일 때까지 최대 25초까지 기다립니다.
                val until = SystemClock.elapsedRealtime() + minOf(25_000L, timeoutLeft(deadline))
                var probed = false
                while (SystemClock.elapsedRealtime() < until) {
                    if (isLoginUrl(currentUrl())) return@withLock loginRequired("kal_mileage", started, "대한항공 로그인이 필요합니다.")
                    val probe = evalScript(KAL_MILEAGE_PROBE_JS)
                    if (probe == "1") { probed = true; break }
                    sleepQuietly(WAIT_POLL_MS)
                }
                val js = evalJson(KAL_MILEAGE_JS) ?: return@withLock error(
                    "kal_mileage", "parse_failed", started, "대한항공 마일리지 화면을 읽지 못했습니다."
                )
                // v2.18: 마일리지 화면에는 등급이 없어, 비어 있으면 마이페이지 패널에서 읽어 보탭니다.
                var tier = js.optString("tier").trim()
                if (tier.isBlank()) {
                    val pinfo = readMyPanel(deadline)
                    if (pinfo != null && pinfo.optString("tier").isNotBlank()) tier = pinfo.optString("tier").trim()
                }
                val out = JSONObject()
                out.put("ok", true)
                out.put("type", "kal_mileage")
                out.put("site", SITE)
                out.put("total_mileage", js.opt("total_mileage") ?: JSONObject.NULL)
                out.put("available_mileage", js.opt("available_mileage") ?: JSONObject.NULL)
                out.put("available_source", js.optString("available_source"))
                out.put("tier", tier)
                out.put("expiring", js.optJSONArray("expiring") ?: JSONArray())
                out.put("candidates", js.optJSONArray("candidates") ?: JSONArray())
                out.put("boxes", js.optJSONArray("boxes") ?: JSONArray())
                out.put("parse_warning", if (js.isNull("total_mileage") && js.isNull("available_mileage")) "mileage_not_parsed" else "")
                out.put("url", currentUrl())
                out.put("title", js.optString("title"))
                out.put("elapsed_ms", elapsed(started))
                out.put("diag", diagJson("mileage", started))
                out
            } catch (t: Throwable) {
                Log.e(TAG, "kal_mileage 오류", t)
                error("kal_mileage", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** kal_reservations — 내 예약 목록(회원: 나의 여행 / 비회원: PNR+출발일+이름 조회) */
    fun reservations(params: JSONObject, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_reservations", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 예약 조회")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                val pnr = params.optString("pnr").trim().uppercase()
                val depDate = normDate(params.optString("depart_date"))
                val name = params.optString("passenger_name").ifBlank { params.optString("name") }.trim()
                lastTargetLabel = if (pnr.isNotBlank()) pnr else "my-trips"

                if (pnr.isNotBlank()) {
                    // 비회원 예약 조회: 예약번호 + 출발일 + 탑승객 이름
                    loadAndWait(RESERVATION_SEARCH_URL, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
                    if (isBlockedPage()) return@withLock blockedError("kal_reservations", started)
                    if (isErrorPage()) return@withLock networkError("kal_reservations", started, false, pnr)
                    val until = SystemClock.elapsedRealtime() + minOf(FORM_WAIT_MS, timeoutLeft(deadline))
                    while (SystemClock.elapsedRealtime() < until) {
                        if (isReadyNow(KAL_SEARCH_FORM_PROBE_JS)) break
                        sleepQuietly(WAIT_POLL_MS)
                    }
                    val fillJs = KAL_RESERVATION_LOOKUP_JS
                        .replace("__PNR__", jsLiteral(pnr))
                        .replace("__NAME__", jsLiteral(name))
                        .replace("__DEPDATE__", jsLiteral(depDate))
                    val fill = evalJson(fillJs) ?: JSONObject()
                    val submit = evalJson(clickTextJs(RESERVATION_SUBMIT_LABELS, RESERVATION_AVOID_LABELS))
                    if (submit == null || !submit.optBoolean("clicked")) {
                        val o = error(
                            "kal_reservations", "lookup_form_not_submitted", started,
                            "비회원 예약 조회 폼을 채우거나 조회 버튼을 누르지 못했습니다(대한항공 화면 구조 확인 필요)."
                        )
                        o.put("fill", fill)
                        o.put("submit", submit ?: JSONObject.NULL)
                        o.put("diag", diagJson("reservation_lookup", started))
                        return@withLock o
                    }
                    sleepQuietly(1_800L)
                } else {
                    // 회원: 예약 및 관리 → 나의 여행
                    loadAndWait(BOOK_AND_MANAGE_URL, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
                    if (isBlockedPage()) return@withLock blockedError("kal_reservations", started)
                    if (isLoginUrl(currentUrl())) return@withLock loginRequired("kal_reservations", started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
                    if (isErrorPage()) return@withLock networkError("kal_reservations", started, false)
                    sleepQuietly(900L)
                    if (isReadyNow(kalGateJs("reservation"))) {
                        // 이미 예약 목록 화면
                    } else {
                        val enter = evalJson(clickTextJs(MY_TRIPS_LABELS, MY_TRIPS_AVOID_LABELS))
                        if (enter != null && enter.optBoolean("clicked")) {
                            sleepQuietly(2_000L)
                        }
                    }
                    if (isLoginUrl(currentUrl())) return@withLock loginRequired("kal_reservations", started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
                    // 목록이 그려질 때까지 잠깐
                    val until = SystemClock.elapsedRealtime() + minOf(6_000L, timeoutLeft(deadline))
                    while (SystemClock.elapsedRealtime() < until) {
                        if (isReadyNow(KAL_RESERVATIONS_PROBE_JS)) break
                        sleepQuietly(WAIT_POLL_MS)
                    }
                }

                val js = evalJson(KAL_RESERVATIONS_JS) ?: return@withLock error(
                    "kal_reservations", "parse_failed", started, "대한항공 예약 목록을 읽지 못했습니다."
                )
                val list = js.optJSONArray("reservations") ?: JSONArray()
                val masked = JSONArray()
                for (i in 0 until list.length()) {
                    val r = list.optJSONObject(i) ?: continue
                    masked.put(maskReservation(r, i))
                }
                val out = JSONObject()
                out.put("ok", true)
                out.put("type", "kal_reservations")
                out.put("site", SITE)
                out.put("count", masked.length())
                out.put("reservations", masked)
                out.put("pnrs_found", js.optJSONArray("pnrs_found") ?: JSONArray())
                out.put("etickets_found", js.optJSONArray("etickets_found") ?: JSONArray())
                out.put("empty_state", js.optBoolean("empty_state"))
                out.put("parse_warning", when {
                    masked.length() > 0 -> ""
                    js.optBoolean("empty_state") -> "no_reservations"
                    else -> "reservations_not_parsed"
                })
                out.put("url", currentUrl())
                out.put("elapsed_ms", elapsed(started))
                out.put("diag", diagJson("reservations", started))
                out
            } catch (t: Throwable) {
                Log.e(TAG, "kal_reservations 오류", t)
                error("kal_reservations", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** kal_book_prepare — 결제 직전 화면까지 진행하고 최종 금액·규정 스냅샷을 돌려줍니다. */
    fun bookPrepare(params: JSONObject, timeoutMs: Long = FLOW_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_book_prepare", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 예약 준비")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                prepareLocked(params, started, deadline, "kal_book_prepare")
            } catch (t: Throwable) {
                Log.e(TAG, "kal_book_prepare 오류", t)
                error("kal_book_prepare", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /**
     * kal_issue — 예약·발권 단계.
     *  · confirm:true 가 없으면 결제/발권 버튼을 누르지 않고 needs_confirm + 최종 금액/구간 요약을 돌려줍니다.
     *  · confirm:true 이고 사용자 직접 인증(3DS·앱카드·간편인증·보안키패드·카드 입력) 화면이면
     *    awaiting_user_auth 로 핸드오프합니다(JobRunner 가 알림 + 앱 전면 이동을 실행).
     *  · 발권 완료 화면이면 PNR·전자항공권 번호·구간·상태를 구조화해 돌려줍니다.
     */
    fun issue(params: JSONObject, timeoutMs: Long = FLOW_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_issue", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 예약·발권")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                sensitiveKeyIn(params)?.let { key ->
                    val o = error("kal_issue", "sensitive_input_rejected", started,
                        "카드번호·CVC·비밀번호·PIN 같은 민감값은 브리지로 보낼 수 없습니다(거부한 키: " + key + "). 결제·인증 화면에서 직접 입력해 주세요.")
                    o.put("rejected_key", key)
                    return@withLock o
                }
                val confirm = params.optBoolean("confirm", false)
                val pending = BridgeState.kalPendingAuth

                // 1) 이미 발권 완료 화면인가
                val ticket0 = evalJson(KAL_TICKET_JS)
                if (ticket0 != null && ticket0.optBoolean("done")) return@withLock ticketed(ticket0, started)

                // 2) 이미 핸드오프된 사용자 인증 대기 화면인가 — 다시 누르지 않고 기다립니다.
                var auth = evalJson(KAL_AUTH_REQUIRED_JS) ?: JSONObject()
                val here = currentUrl()
                if (pending != null && here.lowercase().contains("koreanair.com") && !isLoginUrl(here) && auth.optBoolean("required")) {
                    return@withLock awaitingAuth(auth, evalJson(KAL_PAYMENT_SNAPSHOT_JS), started, false,
                        "사용자 인증을 기다리는 중입니다. 앱 전면의 대한항공 화면에서 인증을 마친 뒤 다시 확인해 주세요.")
                }

                // 3) 결제 화면이 아니면 준비 단계(검색→항공편→탑승객→결제 직전)를 실행
                val state = evalJson(KAL_PAGE_STATE_JS) ?: JSONObject()
                var snap: JSONObject? = evalJson(KAL_PAYMENT_SNAPSHOT_JS)
                val atPayment = state.optBoolean("is_payment") || isReadyNow(kalGateJs("payment")) ||
                    (snap != null && !snap.isNull("final_amount"))
                if (!atPayment) {
                    val prep = prepareLocked(params, started, deadline, "kal_issue")
                    if (!prep.optBoolean("ok")) return@withLock prep
                    snap = prep.optJSONObject("payment") ?: evalJson(KAL_PAYMENT_SNAPSHOT_JS)
                    auth = evalJson(KAL_AUTH_REQUIRED_JS) ?: JSONObject()
                }

                // 4) confirm:true 가 없으면 결제 버튼을 절대 누르지 않습니다.
                if (!confirm) return@withLock needsConfirm(snap ?: JSONObject(), auth, started)

                // 5) 발권이 이미 끝났는지 한 번 더
                val ticket1 = evalJson(KAL_TICKET_JS)
                if (ticket1 != null && ticket1.optBoolean("done")) return@withLock ticketed(ticket1, started)

                // 6) 사용자 직접 인증이 필요한 화면이면 결제 클릭 없이 핸드오프
                if (auth.optBoolean("required")) {
                    rememberPending(auth)
                    return@withLock awaitingAuth(auth, snap ?: JSONObject(), started, false,
                        "결제 화면에서 사용자 직접 인증(카드 입력·3DS·간편인증·보안키패드)이 필요합니다. 앱 전면의 대한항공 화면에서 인증을 마쳐 주세요.")
                }

                // 7) 동의 체크 후 결제 버튼 클릭
                evalJson(KAL_AGREE_JS)
                sleepQuietly(300L)
                val pay = evalJson(clickTextJs(PAY_LABELS, PAY_AVOID_LABELS))
                if (pay == null || !pay.optBoolean("clicked")) {
                    val o = error("kal_issue", "pay_button_not_found", started, "결제 버튼을 찾지 못했습니다(결제는 누르지 않았습니다).")
                    o.put("status", "pay_button_not_found")
                    o.put("payment_clicked", false)
                    o.put("payment", snap ?: JSONObject())
                    o.put("click", pay ?: JSONObject())
                    o.put("diag", diagJson("pay_button_not_found", started))
                    return@withLock o
                }

                // 8) 결과 지켜보기: 발권 완료 / 사용자 인증 화면
                val payDeadline = SystemClock.elapsedRealtime() +
                    minOf(PAY_RESULT_WAIT_MS, timeoutLeft(deadline).coerceAtLeast(2_500L))
                while (SystemClock.elapsedRealtime() < payDeadline) {
                    sleepQuietly(600L)
                    val t2 = evalJson(KAL_TICKET_JS)
                    if (t2 != null && t2.optBoolean("done")) return@withLock ticketed(t2, started)
                    val a2 = evalJson(KAL_AUTH_REQUIRED_JS) ?: JSONObject()
                    if (a2.optBoolean("required")) {
                        rememberPending(a2)
                        return@withLock awaitingAuth(a2, snap ?: JSONObject(), started, true,
                            "결제 버튼을 누른 뒤 인증 화면이 열렸습니다. 앱 전면의 대한항공 화면에서 인증을 마쳐 주세요.")
                    }
                }

                val o = error("kal_issue", "ticketing_unconfirmed", started,
                    "결제 버튼을 눌렀지만 완료 화면을 확인하지 못했습니다. 중복 결제를 피하려고 자동으로 다시 누르지 않습니다. " +
                        "폰 화면에서 상태를 확인한 뒤 필요하면 kal_issue 를 다시 보내 주세요.")
                o.put("status", "unconfirmed")
                o.put("payment_clicked", true)
                o.put("pay", pay)
                o.put("payment", snap ?: JSONObject())
                o.put("url", currentUrl())
                o.put("diag", diagJson("ticketing_unconfirmed", started))
                o.put("elapsed_ms", elapsed(started))
                o
            } catch (t: Throwable) {
                Log.e(TAG, "kal_issue 오류", t)
                error("kal_issue", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** kal_navigate — 대한항공 도메인 화면 이동(뒤로/새로고침 포함). 안전 조회용. */
    fun navigate(params: JSONObject, timeoutMs: Long = 10_000L): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val action = params.optString("action").trim().lowercase()
        val url = params.optString("url").trim().ifBlank {
            when (action) {
                "login" -> LOGIN_URL
                "mileage" -> MILEAGE_URL
                "reservations" -> RESERVATION_SEARCH_URL
                "booking" -> BOOKING_SEARCH_URL
                else -> HOME_URL
            }
        }
        if (action == "back" || action == "reload") {
            gate.withLock {
                host.beginWork("대한항공 화면 " + action)
                try {
                    main.post {
                        try {
                            if (action == "back") webView().goBack() else webView().reload()
                        } catch (e: Exception) {
                            Log.w(TAG, "대한항공 화면 $action 실패: " + e.message)
                        }
                    }
                    // v2.15: 착지를 기다려 실제 URL 로 보고합니다(고정 대기 후 무조건 ok 금지).
                    val until = SystemClock.elapsedRealtime() + minOf(4_000L, timeoutMs)
                    while (SystemClock.elapsedRealtime() < until) {
                        if (isOnKalPage() && isReadyNow(kalGateJs("any"))) break
                        sleepQuietly(WAIT_POLL_MS)
                    }
                } finally {
                    host.endWork()
                }
            }
            if (isBlockedPage()) return blockedError("kal_navigate", started)
            val landed = currentUrl()
            val out = JSONObject()
            out.put("ok", isOnKalPage())
            out.put("type", "kal_navigate")
            out.put("site", SITE)
            out.put("action", action)
            out.put("url", landed)
            out.put("current_url", landed)
            if (!isOnKalPage()) out.put("stage", "navigation_failed")
            out.put("elapsed_ms", elapsed(started))
            return out
        }
        val hostName = hostOf(url)
        if (hostName == null || !(hostName == "koreanair.com" || hostName.endsWith(".koreanair.com"))) {
            return error("kal_navigate", "bad_host", started, "대한항공 도메인만 열 수 있습니다: " + url)
        }
        gate.withLock {
            host.beginWork("대한항공 화면 이동")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                // v2.15: 고정 900ms 대기가 아니라 착지(KAL 페이지+준비)까지 기다립니다.
                loadAndWait(url, kalGateJs("any"), kalGateJs("any"), minOf(12_000L, remaining(deadline)))
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
        if (isBlockedPage()) return blockedError("kal_navigate", started)
        val landed = currentUrl()
        val out = JSONObject()
        out.put("ok", isOnKalPage())
        out.put("type", "kal_navigate")
        out.put("site", SITE)
        out.put("url", url)
        out.put("current_url", landed)
        if (!isOnKalPage()) {
            out.put("stage", "navigation_failed")
            out.put("message", "대한항공 화면으로 이동하지 못했습니다(현재: " + landed + ").")
        }
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    /** kal_dom_snapshot — 실기기 튜닝용 안전 스냅샷(민감 입력칸 value 는 항상 ***). */
    fun domSnapshot(params: JSONObject, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val selector = params.optString("selector").trim()
        val limit = params.optInt("limit", 1500).coerceIn(200, 6000)
        return gate.withLock {
            if (host.isReleased) return@withLock error("kal_dom_snapshot", "engine_released", started, "WebView 가 이미 정리되었습니다")
            host.beginWork("대한항공 화면 스냅샷")
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            callDeadline = deadline
            try {
                val url = params.optString("url").trim()
                if (url.isNotBlank()) {
                    val h = hostOf(url)
                    if (h == null || !(h == "koreanair.com" || h.endsWith(".koreanair.com"))) {
                        return@withLock error("kal_dom_snapshot", "bad_host", started, "대한항공 도메인만 열 수 있습니다: " + url)
                    }
                    loadAndWait(url, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
                } else if (!ensureKalPage(deadline)) {
                    // v2.15: url 이 없으면 about:blank 를 ok 로 돌려주지 않습니다.
                    return@withLock error("kal_dom_snapshot", "page_not_loaded", started,
                        "대한항공 페이지가 열려 있지 않아 스냅샷을 찍을 수 없습니다(현재: " + currentUrl() + "). url 을 지정하거나 kal_navigate 로 먼저 이동해 주세요.")
                }
                if (isBlockedPage()) return@withLock blockedError("kal_dom_snapshot", started)
                val js = KAL_DOM_SNAPSHOT_JS
                    .replace("__SELECTOR__", if (selector.isBlank()) "\"\"" else jsLiteral(selector))
                    .replace("__LIMIT__", limit.toString())
                val snap = evalJson(js)
                    ?: return@withLock error("kal_dom_snapshot", "parse_failed", started, "화면 스냅샷을 읽지 못했습니다.")
                val snapUrl = snap.optString("url")
                if (snapUrl.isBlank() || snapUrl.startsWith("about:") || snap.optInt("body_text_len") == 0) {
                    val o = error("kal_dom_snapshot", "empty_page", started,
                        "빈 화면이라 스냅샷 내용이 없습니다(현재: " + snapUrl + ").")
                    o.put("diag", diagJson("empty_page", started))
                    return@withLock o
                }
                snap.put("ok", true)
                snap.put("type", "kal_dom_snapshot")
                snap.put("site", SITE)
                snap.put("current_url", currentUrl())
                snap.put("masked", true)
                snap.put("elapsed_ms", elapsed(started))
                snap
            } catch (t: Throwable) {
                Log.e(TAG, "kal_dom_snapshot 오류", t)
                error("kal_dom_snapshot", "engine_error", started, t.message ?: t.javaClass.simpleName)
            } finally {
                callDeadline = Long.MAX_VALUE
                host.endWork()
            }
        }
    }

    /** 앱 UI: 대한항공 로그인 화면 */
    fun loadLogin() = loadUi(LOGIN_URL, "대한항공 로그인")

    /** 앱 UI: 대한항공 홈 */
    fun loadHome() = loadUi(HOME_URL, "대한항공 홈")

    /** 앱 UI: 결제·인증 핸드오프 — 사용자가 이어서 직접 마칠 화면을 엽니다(작업 중 상태 유지). */
    fun loadHandoff(url: String) {
        host.beginWork("앱 UI: 대한항공 결제·인증")
        main.post {
            try {
                webView().loadUrl(url.ifBlank { HOME_URL })
            } catch (e: Exception) {
                Log.w(TAG, "대한항공 핸드오프 화면 로드 실패: " + e.message)
            }
        }
    }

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

    fun loginStatus(): JSONObject = KalAuth.status()

    // ------------------------------------------------------------------
    // 내부: 검색·준비 흐름
    // ------------------------------------------------------------------

    private fun isAward(params: JSONObject): Boolean {
        val mode = params.optString("mode").trim().lowercase()
        if (params.optBoolean("award", false)) return true
        return mode == "award" || mode == "mileage" || mode == "bonus" || mode == "보너스"
    }

    private fun normDate(raw: String): String {
        val d = raw.trim().replace(".", "-").replace("/", "-")
        if (Regex("^\\d{8}$").matches(d)) return d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8)
        val m = Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$").find(d)
        if (m != null) {
            return m.groupValues[1] + "-" + m.groupValues[2].padStart(2, '0') + "-" + m.groupValues[3].padStart(2, '0')
        }
        return d
    }

    private fun normCabin(raw: String): String {
        val c = raw.trim().lowercase()
        return when {
            c.startsWith("f") || c.contains("first") || c.contains("일등") -> "FIRST"
            c.startsWith("c") || c.startsWith("p") || c.contains("prestige") || c.contains("business") ||
                c.contains("프레스티지") || c.contains("비즈니스") -> "PRESTIGE"
            else -> "ECONOMY"
        }
    }


    /** 공항 코드 → 화면에 보이는 도시명 후보(모달 목록 클릭용) */
    private fun kalCityNames(code: String): List<String> = when (code.uppercase()) {
        "GMP" -> listOf("김포", "서울")
        "ICN" -> listOf("인천", "서울")
        "CJU" -> listOf("제주")
        "PUS" -> listOf("부산", "김해")
        "TAE" -> listOf("대구")
        "KWJ" -> listOf("광주")
        "RSU" -> listOf("여수")
        "USN" -> listOf("울산")
        "KPO" -> listOf("포항")
        "HIN" -> listOf("진주", "사천")
        "WJU" -> listOf("원주")
        "YNY" -> listOf("양양")
        "MWX" -> listOf("무안")
        "CJJ" -> listOf("청주")
        "KUV" -> listOf("군산")
        "NRT" -> listOf("나리타", "도쿄")
        "HND" -> listOf("하네다", "도쿄")
        "KIX" -> listOf("간사이", "오사카")
        "FUK" -> listOf("후쿠오카")
        "NGO" -> listOf("나고야")
        "CTS" -> listOf("삿포로")
        "OKA" -> listOf("오키나와")
        "PEK" -> listOf("베이징")
        "PVG" -> listOf("상하이")
        "HKG" -> listOf("홍콩")
        "TPE" -> listOf("타이베이", "대만")
        "BKK" -> listOf("방콕")
        "SIN" -> listOf("싱가포르")
        "HAN" -> listOf("하노이")
        "SGN" -> listOf("호치민")
        "DAD" -> listOf("다낭")
        "MNL" -> listOf("마닐라")
        "CEB" -> listOf("세부")
        "KUL" -> listOf("쿠알라룸푸르")
        "DPS" -> listOf("발리", "덴파사르")
        "LAX" -> listOf("로스앤젤레스")
        "SFO" -> listOf("샌프란시스코")
        "JFK" -> listOf("뉴욕")
        "ORD" -> listOf("시카고")
        "ATL" -> listOf("애틀랜타")
        "SEA" -> listOf("시애틀")
        "HNL" -> listOf("호놀룰루")
        "YVR" -> listOf("밴쿠버")
        "YYZ" -> listOf("토론토")
        "LHR" -> listOf("런던")
        "CDG" -> listOf("파리")
        "FRA" -> listOf("프랑크푸르트")
        "SYD" -> listOf("시드니")
        "AKL" -> listOf("오클랜드")
        "GUM" -> listOf("괌")
        "SPN" -> listOf("사이판")
        else -> emptyList()
    }

    /** v2.20: 필드의 모달 열림·준비 상태(모바일 지연 hydrate 포함) */
    private fun modalOpenState(field: String): JSONObject? =
        evalJson(KAL_MODAL_OPEN_JS.replace("__FIELD__", jsLiteral(field)))

    /**
     * v2.20: 필드 열기 — 후보(그림자 버튼 → 모바일 컴포넌트 행 → 호스트 행 → 글자 폴백)를
     *   KAL_OPEN_FIELD_JS 의 '__TRY__' 인덱스로 하나씩 눌러 보며 모달이 열릴 때까지 시도합니다.
     *   모바일 실측(2027-01-01 Z폴드8): kds-fromto_1 이 hydrate 되기 전에는 빈 요소라
     *   한 번 누른 것으로는 아무 일도 일어나지 않았습니다. 열림은 kds-dialog_1[is-open=true]·
     *   대화상자 크기·모달 안 자동완성 입력칸으로 판정합니다.
     */
    private fun openFieldWithRetry(field: String, deadline: Long, steps: JSONArray, maxTries: Int): Boolean {
        var opened = false
        for (tryIdx in 0 until maxTries) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            val open = evalJson(
                KAL_OPEN_FIELD_JS.replace("__FIELD__", jsLiteral(field))
                    .replace("'__TRY__'", "'" + tryIdx + "'")
            )
            steps.put(JSONObject()
                .put("step", if (tryIdx == 0) "open_" + field else "open_" + field + "_" + tryIdx)
                .put("result", open ?: JSONObject.NULL))
            if (open == null || !open.optBoolean("clicked")) break
            if (open.optString("via") == "mobile_dialog_open") { opened = true; break }
            sleepQuietly(450L)
            val st = modalOpenState(field)
            if (st != null) {
                steps.put(JSONObject().put("step", "open_" + field + "_state_" + tryIdx).put("result", st))
                if (st.optBoolean("open")) { opened = true; break }
            }
        }
        return opened
    }

    /** v2.20: 공항 목록에서 코드/도시명 항목이 뜰 때까지 몇 번 더 확인하며 클릭합니다. */
    private fun pickAirportLoop(field: String, code: String, cities: JSONArray, deadline: Long, steps: JSONArray,
                                tries: Int, tag: String): JSONObject? {
        var last: JSONObject? = null
        for (attempt in 0 until tries) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            val pick = evalJson(
                KAL_PICK_AIRPORT_JS.replace("__CODE__", jsLiteral(code))
                    .replace("__CITIES__", cities.toString())
                    .replace("__MODE__", jsLiteral("pick"))
            )
            last = pick
            if (attempt == 0 || (pick != null && pick.optBoolean("clicked"))) {
                steps.put(JSONObject().put("step", tag + "_" + field + "_" + attempt).put("result", pick ?: JSONObject.NULL))
            }
            if (pick != null && pick.optBoolean("clicked")) return pick
            sleepQuietly(400L)
        }
        return last
    }

    /** v2.20: 자동완성 목록에 항목이 없을 때 '모든 지역 보기' → 지역/도시 이름으로 고르는 폴백 */
    private fun pickAirportFromTotal(field: String, code: String, cities: JSONArray, deadline: Long, steps: JSONArray): JSONObject? {
        if (SystemClock.elapsedRealtime() >= deadline) return null
        val openTotal = evalJson(
            KAL_AIRPORT_TOTAL_JS.replace("__MODE__", jsLiteral("open")).replace("__NAMES__", "[]")
        )
        steps.put(JSONObject().put("step", "total_open_" + field).put("result", openTotal ?: JSONObject.NULL))
        sleepQuietly(500L)
        val region = JSONArray().put("대한민국").put("국내").put("한국")
        val clickRegion = evalJson(
            KAL_AIRPORT_TOTAL_JS.replace("__MODE__", jsLiteral("pick")).replace("__NAMES__", region.toString())
        )
        steps.put(JSONObject().put("step", "total_region_" + field).put("result", clickRegion ?: JSONObject.NULL))
        sleepQuietly(450L)
        val cityClick = evalJson(
            KAL_AIRPORT_TOTAL_JS.replace("__MODE__", jsLiteral("pick")).replace("__NAMES__", cities.toString())
        )
        steps.put(JSONObject().put("step", "total_city_" + field).put("result", cityClick ?: JSONObject.NULL))
        sleepQuietly(450L)
        return pickAirportLoop(field, code, cities, deadline, steps, 3, "pick_total")
    }

    /** 출발지/도착지 버튼 → 검색 모달에서 코드·도시명으로 골라 클릭 */
    private fun pickAirportModal(field: String, code: String, deadline: Long, steps: JSONArray): Boolean {
        val opened = openFieldWithRetry(field, deadline, steps, 4)
        // v2.20(모바일): 모달이 열리면서 KDS 컴포넌트(kds-autocomplete)가 지연 hydrate 됩니다.
        //   자동완성 입력칸이 나타날 때까지 잠깐 기다립니다(최대 2.2초).
        var ready = false
        if (opened) {
            val waitUntil = SystemClock.elapsedRealtime() + minOf(2200L, timeoutLeft(deadline))
            while (SystemClock.elapsedRealtime() < waitUntil) {
                val st = modalOpenState(field)
                if (st != null && st.optBoolean("content_ready")) { ready = true; break }
                sleepQuietly(300L)
            }
            steps.put(JSONObject().put("step", "airport_ready_" + field).put("ready", ready))
        }
        val cities = JSONArray(kalCityNames(code))
        // 1차: 모달 검색칸에 공항 코드 입력(입력칸이 없으면 몇 번 더 확인)
        var typed = false
        for (attempt in 0 until 3) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            val typedRes = evalJson(
                KAL_PICK_AIRPORT_JS.replace("__CODE__", jsLiteral(code))
                    .replace("__CITIES__", cities.toString())
                    .replace("__MODE__", jsLiteral("type"))
            )
            steps.put(JSONObject().put("step", (if (attempt == 0) "type_" else "type_retry_") + field)
                .put("result", typedRes ?: JSONObject.NULL))
            if (typedRes != null && typedRes.optBoolean("typed")) { typed = true; break }
            sleepQuietly(350L)
        }
        var pick: JSONObject? = null
        // 검색칸이 없거나 입력하지 못했으면 목록 클릭 반복을 건너뛰고 바로 전체목록 폴백으로 갑니다(시간 절약).
        if (typed || ready) {
            // 2차: 목록에서 코드/도시명 항목 클릭(목록이 늦게 뜨는 경우를 대비해 몇 번 더 확인)
            pick = pickAirportLoop(field, code, cities, deadline, steps, 5, "pick")
            if (pick == null || !pick.optBoolean("clicked")) {
                // 도시명으로 다시 입력한 뒤 재시도
                val city = kalCityNames(code).firstOrNull()
                if (city != null && SystemClock.elapsedRealtime() < deadline) {
                    val typedCity = evalJson(
                        KAL_PICK_AIRPORT_JS.replace("__CODE__", jsLiteral(city))
                            .replace("__CITIES__", cities.toString())
                            .replace("__MODE__", jsLiteral("type"))
                    )
                    steps.put(JSONObject().put("step", "type2_" + field).put("result", typedCity ?: JSONObject.NULL))
                    sleepQuietly(450L)
                    pick = pickAirportLoop(field, code, cities, deadline, steps, 4, "pick2")
                }
            }
        }
        // 3차: 전체 공항 목록(모든 지역 보기 → 지역 → 도시) 폴백
        if (pick == null || !pick.optBoolean("clicked")) {
            pick = pickAirportFromTotal(field, code, cities, deadline, steps)
        }
        sleepQuietly(400L)
        return pick?.optBoolean("clicked") == true
    }

    /** 가는 날/오는 날 버튼 → 달력 모달(ui-datepicker__td)에서 날짜 셀 클릭
     *  v2.18: openField=false 면 이미 열린 달력에서 바로 고릅니다(왕복: 출발일 뒤 달력이 열린 채 남음).
     *  confirmAfter=false 면 날짜 선택 뒤 확인(선택) 버튼을 누르지 않고 달력을 열린 채 둡니다. */
    private fun pickDateModal(field: String, date: String, deadline: Long, steps: JSONArray,
                              openField: Boolean = true, confirmAfter: Boolean = true): Boolean {
        if (openField) {
            val open = evalJson(KAL_OPEN_FIELD_JS.replace("__FIELD__", jsLiteral(field)))
            steps.put(JSONObject().put("step", "open_" + field).put("result", open ?: JSONObject.NULL))
            if (open == null || !open.optBoolean("clicked")) return false
            sleepQuietly(700L)
        }
        // 달력은 두 달씩 보이므로, 목표 월이 보일 때까지 다음/이전 달을 눌러 이동합니다(최대 14회).
        for (attempt in 0 until 14) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            val r = evalJson(KAL_PICK_DATE_JS.replace("__DATE__", jsLiteral(date)))
            steps.put(JSONObject().put("step", "date_" + field + "_" + attempt).put("result", r ?: JSONObject.NULL))
            if (r != null && r.optBoolean("clicked")) {
                sleepQuietly(500L)
                if (confirmAfter) {
                    evalJson(KAL_CONFIRM_MODAL_JS)
                    sleepQuietly(400L)
                }
                return true
            }
            val months = r?.optJSONArray("months")
            if (r != null && r.optString("via") == "kds_calendar" && (months == null || months.length() == 0)) {
                // 달력이 열려 있지 않습니다(왕복 출발일 뒤 닫히는 레이아웃 등).
                break
            }
            val nav = r?.optString("need_nav").orEmpty()
            if (nav != "next" && nav != "prev") break
            val moved = evalJson(KAL_DATE_NAV_JS.replace("__NAV__", jsLiteral(nav)))
            if (moved == null || !moved.optBoolean("clicked")) break
            sleepQuietly(500L)
        }
        return false
    }

    /** 좌석 등급 버튼 → 모달/목록에서 등급 선택(데스크톱 라디오 라벨·모바일 kds-radio-group·'선택' 버튼) */
    private fun pickCabinModal(cabin: String, deadline: Long, steps: JSONArray): Boolean {
        openFieldWithRetry("cabin", deadline, steps, 3)
        sleepQuietly(300L)
        var pick: JSONObject? = null
        // v2.20: 모바일은 모달을 연 뒤 라디오 그룹이 hydrate 될 때까지 조금 걸릴 수 있어 몇 번 더 시도합니다.
        for (attempt in 0 until 4) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            pick = evalJson(KAL_PICK_CABIN_JS.replace("__CABIN__", jsLiteral(cabin)))
            steps.put(JSONObject().put("step", if (attempt == 0) "pick_cabin" else "pick_cabin_" + attempt)
                .put("result", pick ?: JSONObject.NULL))
            if (pick != null && pick.optBoolean("clicked")) break
            sleepQuietly(400L)
        }
        if (pick == null || !pick.optBoolean("clicked")) return false
        if (!pick.optBoolean("saved")) {
            // 구형 모달: 확인 버튼이 따로 있는 경우
            evalJson(KAL_CONFIRM_MODAL_JS)
        }
        sleepQuietly(400L)
        return true
    }

    /** v2.18: 탑승객 모달(#passengerModal)에서 성인·소아·유아 수를 맞추고 닫습니다(기본 성인 1). */
    private fun pickPassengerModal(adults: Int, children: Int, infants: Int, deadline: Long, steps: JSONArray): Boolean {
        val open = evalJson(KAL_OPEN_FIELD_JS.replace("__FIELD__", jsLiteral("passenger")))
        steps.put(JSONObject().put("step", "open_passenger").put("result", open ?: JSONObject.NULL))
        if (open == null || !open.optBoolean("clicked")) return false
        sleepQuietly(700L)
        val pick = evalJson(KAL_PICK_PASSENGER_JS
            .replace("__ADULTS__", adults.toString())
            .replace("__CHILDREN__", children.toString())
            .replace("__INFANTS__", infants.toString()))
        steps.put(JSONObject().put("step", "pick_passenger").put("result", pick ?: JSONObject.NULL))
        sleepQuietly(400L)
        return pick != null && pick.optBoolean("saved")
    }

    private fun buildBookingUrl(award: Boolean): String =
        BOOKING_SEARCH_URL + "?bookingType=" + (if (award) "A" else "R") + "&gnb=true"

    private fun searchLocked(params: JSONObject, started: Long, deadline: Long): JSONObject {
        val origin = params.optString("origin").trim().uppercase()
        val destination = params.optString("destination").trim().uppercase()
        val depart = normDate(params.optString("depart_date").ifBlank { params.optString("depart") })
        val ret = normDate(params.optString("return_date"))
        val tripRaw = params.optString("trip_type").ifBlank { params.optString("trip") }
            .ifBlank { if (ret.isNotBlank()) "RT" else "OW" }
        val trip = if (tripRaw.trim().lowercase().startsWith("r")) "RT" else "OW"
        val award = isAward(params)
        val mode = if (award) "award" else "paid"
        if (origin.isBlank() || destination.isBlank() || depart.isBlank()) {
            return error("kal_search", "bad_request", started,
                "origin·destination·depart_date 가 필요합니다(예: ICN, NRT, 2026-12-30).")
        }
        if (origin == destination) {
            return error("kal_search", "bad_request", started, "출발지와 도착지가 같습니다: " + origin)
        }
        if (trip == "RT" && ret.isBlank()) {
            return error("kal_search", "bad_request", started, "왕복 검색에는 return_date 가 필요합니다.")
        }
        val cabin = normCabin(params.optString("cabin").ifBlank { "ECONOMY" })
        val adults = params.optInt("adults", params.optInt("passengers", 1)).coerceIn(1, 9)
        val children = params.optInt("children", 0).coerceIn(0, 9)
        val infants = params.optInt("infants", 0).coerceIn(0, adults)
        val limit = params.optInt("limit", 20).coerceIn(1, 40)

        val bookingUrl = buildBookingUrl(award)
        lastTargetLabel = origin + "-" + destination
        // v2.15: /booking/search 딥링크를 곧장 때리지 않고 홈을 먼저 경유합니다.
        // about:blank/타 사이트/차단 화면이면 홈부터 열어 세션·센서를 데운 뒤 이동합니다.
        if (!isOnKalPage() || isBlockedPage()) {
            loadAndWait(HOME_URL, kalGateJs("any"), kalGateJs("any"), minOf(12_000L, remaining(deadline)))
            if (isBlockedPage()) return blockedError("kal_search", started)
            if (!isOnKalPage()) {
                return error("kal_search", "page_not_loaded", started,
                    "대한항공 홈을 열지 못해 검색을 시작할 수 없습니다(현재: " + currentUrl() + ").")
            }
        }
        loadAndWait(bookingUrl, kalGateJs("booking"), kalGateJs("booking"), minOf(12_000L, remaining(deadline)))
        if (isBlockedPage()) return blockedError("kal_search", started)
        if (isLoginUrl(currentUrl())) {
            return loginRequired("kal_search", started, "대한항공 로그인이 필요합니다(보너스 항공권 검색은 로그인이 필요합니다).")
        }
        if (isErrorPage()) {
            // 실서버 직접 반복 호출 금지: 딥링크 재시도 없이 네트워크 오류로 보고합니다.
            return networkError("kal_search", started, false, origin + "-" + destination)
        }
        if (isLoginUrl(currentUrl())) {
            return loginRequired("kal_search", started, "대한항공 로그인이 필요합니다(보너스 항공권 검색은 로그인이 필요합니다).")
        }

        // 검색 폼이 그려질 때까지 짧게 기다립니다.
        val formUntil = SystemClock.elapsedRealtime() + minOf(FORM_WAIT_MS, timeoutLeft(deadline))
        while (SystemClock.elapsedRealtime() < formUntil) {
            if (isBlockedPage()) return blockedError("kal_search", started)
            if (isReadyNow(kalGateJs("booking_form"))) break
            sleepQuietly(WAIT_POLL_MS)
        }
        if (isBlockedPage()) return blockedError("kal_search", started)

        // v2.21(데스크톱 UA): 예매 화면의 KDS 웹컴포넌트가 hydrate 될 때까지 기다립니다(최대 10초).
        //   hydrated 클래스 5개 초과 또는 kds-fromto_1 shadow 버튼(ui-fromto__button) 존재를 기준으로 봅니다.
        val hydrated = waitForDesktopHydration(deadline)
        val steps = JSONArray()
        val uaStep = JSONObject()
        uaStep.put("step", "desktop_ua")
        uaStep.put("desktop_ua_active", desktopUaActive)
        uaStep.put("ua_preview", desktopUaPreview)
        uaStep.put("hydrated_after_load", hydrated.optInt("hydrated", 0))
        uaStep.put("hydrated_deep", hydrated.optInt("hydrated_deep", 0))
        uaStep.put("fromto_button", hydrated.optInt("fromto_button", 0))
        uaStep.put("autocomplete_input", hydrated.optInt("autocomplete_input", 0))
        uaStep.put("mobile_layout", hydrated.optBoolean("mobile"))
        uaStep.put("page_desktop_ua", hydrated.optBoolean("desktop_ua"))
        uaStep.put("page_ua_preview", hydrated.optString("ua_preview"))
        uaStep.put("ready", hydrated.optBoolean("ready"))
        uaStep.put("waited_ms", hydrated.optLong("waited_ms"))
        steps.put(uaStep)

        // v2.20(모바일 실측): KDS 웹컴포넌트(kds-fromto_1·kds-dialog_1·kds-autocomplete_1)가
        //   hydrate 되지 않은 채로 그려져 클릭·입력이 먹지 않는 경우가 있습니다.
        //   정의가 있으면 업그레이드를 한 번 시도하고 준비 상태를 modal_steps 에 남깁니다.
        try {
            val kick = evalJson(KAL_HYDRATE_KICK_JS)
            if (kick != null) steps.put(JSONObject().put("step", "hydrate_kick").put("result", kick))
        } catch (t: Throwable) { Log.w(TAG, "hydrate_kick 실패: " + t.message) }

        // v2.16: 버튼·모달·달력 구조를 단계별로 조작합니다(실측 스냅샷 2026-12-24).
        // 기존 input 직접 채우기를 먼저 시도하고, 못 채운 항목만 모달 단계로 보완합니다.
        val fillJs = KAL_SEARCH_FORM_JS
            .replace("__ORIGIN__", jsLiteral(origin))
            .replace("__DEST__", jsLiteral(destination))
            .replace("__TRIP__", jsLiteral(trip))
            .replace("__DEPDATE__", jsLiteral(depart))
            .replace("__RETDATE__", jsLiteral(ret))
            .replace("__ADULTS__", adults.toString())
            .replace("__CHILDREN__", children.toString())
            .replace("__INFANTS__", infants.toString())
            .replace("__CABIN__", jsLiteral(cabin))
        val fill = evalJson(fillJs) ?: JSONObject()
        // 편도/왕복 라디오(id 실측: rdo-bookingType-ow/rt/mt)
        evalJson(KAL_TRIP_JS.replace("__TRIP__", jsLiteral(trip)))?.let { steps.put(it) }
        sleepQuietly(400L)
        if (!fill.optBoolean("origin_input")) {
            val ok = pickAirportModal("origin", origin, deadline, steps)
            if (ok) fill.put("origin_input", true)
        }
        if (!fill.optBoolean("destination_input")) {
            val ok = pickAirportModal("destination", destination, deadline, steps)
            if (ok) fill.put("destination_input", true)
        }
        if (!fill.optBoolean("depart_input")) {
            val keepOpen = (trip == "RT" && ret.isNotBlank())
            val ok = pickDateModal("depart", depart, deadline, steps, true, !keepOpen)
            if (ok) fill.put("depart_input", true)
        }
        if (trip == "RT" && ret.isNotBlank() && !fill.optBoolean("return_input")) {
            // v2.18 실측(왕복): 출발일을 고른 뒤에도 달력이 열린 채 남아 있어 바로 오는 날을 고릅니다.
            var ok = pickDateModal("return", ret, deadline, steps, false, true)
            if (!ok) ok = pickDateModal("return", ret, deadline, steps, true, true)
            if (ok) fill.put("return_input", true)
        }
        if (!fill.optBoolean("cabin")) {
            val ok = pickCabinModal(cabin, deadline, steps)
            if (ok) fill.put("cabin", true)
        }
        if (!fill.optBoolean("passengers") && (adults > 1 || children > 0 || infants > 0)) {
            val ok = pickPassengerModal(adults, children, infants, deadline, steps)
            if (ok) fill.put("passengers", true)
        }
        fill.put("modal_steps", steps)
        if (!fill.optBoolean("origin_input") || !fill.optBoolean("destination_input") || !fill.optBoolean("depart_input")) {
            val o = error("kal_search", "search_form_not_filled", started,
                "대한항공 검색 폼(출발지·도착지·출발일)을 채우지 못했습니다. kal_dom_snapshot 으로 화면 구조를 확인해 튜닝이 필요합니다.")
            o.put("desktop_ua_active", desktopUaActive)
            o.put("ua_preview", desktopUaPreview)
            o.put("fill", fill)
            o.put("diag", diagJson("search_form_not_filled", started))
            return o
        }

        val submit = evalJson(clickTextJs(
            listOf("항공편\\s*조회", "항공편\\s*검색", "항공권\\s*검색", "조회하기", "^조회\$", "^검색\$", "Search\\s*flights", "^Search\$"),
            listOf("로그인", "Login", "예약\\s*조회", "취소", "Cancel")
        ))
        if (submit == null || !submit.optBoolean("clicked")) {
            val o = error("kal_search", "search_button_not_found", started, "항공편 검색 버튼을 찾지 못했습니다.")
            o.put("desktop_ua_active", desktopUaActive)
            o.put("ua_preview", desktopUaPreview)
            o.put("fill", fill)
            o.put("submit", submit ?: JSONObject.NULL)
            o.put("diag", diagJson("search_button_not_found", started))
            return o
        }

        val listDeadline = SystemClock.elapsedRealtime() + minOf(FLIGHT_LIST_WAIT_MS, timeoutLeft(deadline))
        var onList = false
        while (SystemClock.elapsedRealtime() < listDeadline) {
            if (isLoginUrl(currentUrl())) {
                return loginRequired("kal_search", started, "대한항공 로그인이 필요합니다(보너스 항공권 검색은 로그인이 필요합니다).")
            }
            if (isReadyNow(kalGateJs("flight"))) { onList = true; break }
            sleepQuietly(WAIT_POLL_MS)
        }
        if (!onList) {
            val o = error("kal_search", "search_not_submitted", started,
                "항공편 검색을 누른 뒤 결과 목록으로 넘어가지 않았습니다(현재: " + currentUrl() + ").")
            o.put("desktop_ua_active", desktopUaActive)
            o.put("ua_preview", desktopUaPreview)
            o.put("fill", fill)
            o.put("submit", submit)
            o.put("diag", diagJson("search_not_submitted", started))
            return o
        }
        sleepQuietly(900L)
        val parsed = evalJson(KAL_FLIGHT_LIST_JS.replace("__LIMIT__", limit.toString()))
            ?: return error("kal_search", "parse_failed", started, "대한항공 항공편 목록을 읽지 못했습니다.")

        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "kal_search")
        out.put("site", SITE)
        out.put("mode", mode)
        out.put("origin", origin)
        out.put("destination", destination)
        out.put("trip_type", trip)
        out.put("depart_date", depart)
        out.put("return_date", ret)
        out.put("cabin", cabin)
        out.put("adults", adults)
        out.put("children", children)
        out.put("infants", infants)
        out.put("count", parsed.optInt("count", 0))
        out.put("flights", parsed.optJSONArray("flights") ?: JSONArray())
        val warn = parsed.optString("warning")
        out.put("parse_warning", if (warn.isNotBlank()) warn else if (parsed.optInt("count", 0) == 0) "list_empty_or_unparsed" else "")
        out.put("url", currentUrl())
        out.put("title", parsed.optString("title"))
        out.put("ready_wait_ms", lastReadyWaitMs)
        out.put("desktop_ua_active", desktopUaActive)
        out.put("ua_preview", desktopUaPreview)
        out.put("elapsed_ms", elapsed(started))
        out.put("diag", diagJson("search", started))
        return out
    }

    private fun passengersOf(params: JSONObject): JSONArray {
        val arr = params.optJSONArray("passengers")
        if (arr != null) return arr
        val single = params.optJSONObject("passenger")
        if (single != null) return JSONArray().put(single)
        val o = JSONObject()
        o.put("type", params.optString("passenger_type").ifBlank { "ADT" })
        o.put("first_name", params.optString("first_name").ifBlank { params.optString("given_name") })
        o.put("last_name", params.optString("last_name").ifBlank { params.optString("family_name") })
        o.put("english_name", params.optString("english_name"))
        o.put("korean_name", params.optString("korean_name"))
        o.put("birth_date", params.optString("birth_date").ifBlank { params.optString("birthday") })
        o.put("gender", params.optString("gender").ifBlank { params.optString("sex") })
        o.put("phone", params.optString("phone"))
        o.put("email", params.optString("email"))
        if (o.optString("first_name").isNotBlank() || o.optString("english_name").isNotBlank() || o.optString("birth_date").isNotBlank()) {
            return JSONArray().put(o)
        }
        return JSONArray()
    }

    private fun contactOf(params: JSONObject, first: JSONObject?): JSONObject {
        val c = JSONObject()
        val src = params.optJSONObject("contact") ?: JSONObject()
        c.put("phone", src.optString("phone").ifBlank { params.optString("phone").ifBlank { first?.optString("phone").orEmpty() } })
        c.put("email", src.optString("email").ifBlank { params.optString("email").ifBlank { first?.optString("email").orEmpty() } })
        return c
    }

    private fun passengerMissing(passengers: JSONArray, contact: JSONObject): List<String> {
        val missing = ArrayList<String>()
        for (i in 0 until passengers.length()) {
            val p = passengers.optJSONObject(i) ?: continue
            val tag = "p" + (i + 1)
            val hasLast = p.optString("last_name").ifBlank { p.optString("family_name") }.isNotBlank() ||
                p.optString("english_name").isNotBlank()
            val hasFirst = p.optString("first_name").ifBlank { p.optString("given_name") }.isNotBlank() ||
                p.optString("english_name").isNotBlank()
            if (!hasLast) missing.add(tag + ".last_name")
            if (!hasFirst) missing.add(tag + ".first_name")
            if (p.optString("birth_date").ifBlank { p.optString("birthday") }.isBlank()) missing.add(tag + ".birth_date")
            if (p.optString("gender").ifBlank { p.optString("sex") }.isBlank()) missing.add(tag + ".gender")
        }
        if (contact.optString("phone").isBlank()) missing.add("contact.phone")
        if (contact.optString("email").isBlank()) missing.add("contact.email")
        return missing
    }

    private fun maskedPassengers(passengers: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until passengers.length()) {
            val p = passengers.optJSONObject(i) ?: continue
            val m = JSONObject()
            m.put("index", i)
            m.put("type", p.optString("type").ifBlank { "ADT" })
            val eng = p.optString("english_name").ifBlank {
                listOf(p.optString("last_name").ifBlank { p.optString("family_name") },
                    p.optString("first_name").ifBlank { p.optString("given_name") })
                    .filter { it.isNotBlank() }.joinToString(" ")
            }
            m.put("english_name_masked", maskName(eng))
            m.put("korean_name_masked", maskName(p.optString("korean_name")))
            out.put(m)
        }
        return out
    }

    private fun isOnFlightList(): Boolean {
        val st = evalJson(KAL_PAGE_STATE_JS) ?: return false
        return st.optBoolean("is_flight_list")
    }

    /** 검색→항공편 선택→탑승객 입력→좌석/약관→결제 직전까지. kal_book_prepare 와 kal_issue 가 함께 씁니다. */
    private fun prepareLocked(params: JSONObject, started: Long, deadline: Long, opType: String): JSONObject {
        sensitiveKeyIn(params)?.let { key ->
            val o = error(opType, "sensitive_input_rejected", started,
                "카드번호·CVC·비밀번호·PIN 같은 민감값은 브리지로 보낼 수 없습니다(거부한 키: " + key + "). 결제·인증 화면에서 직접 입력해 주세요.")
            o.put("rejected_key", key)
            return o
        }
        val passengers = passengersOf(params)
        if (passengers.length() == 0) {
            return error(opType, "bad_request", started,
                "passengers 가 필요합니다(성명·생년월일·성별·연락처). 예: {\"passengers\":[{\"last_name\":\"HAM\",\"first_name\":\"GILDONG\",\"birth_date\":\"1981-11-13\",\"gender\":\"M\"}],\"contact\":{\"phone\":\"010...\",\"email\":\"a@b.com\"}}")
        }
        val contact = contactOf(params, passengers.optJSONObject(0))
        val missing = passengerMissing(passengers, contact)
        if (missing.isNotEmpty()) {
            return error(opType, "bad_request", started, "탑승객·연락처 필수 항목이 빠졌습니다: " + missing.joinToString(", "))
        }
        val hasSearch = params.optString("origin").isNotBlank() &&
            params.optString("destination").isNotBlank() &&
            params.optString("depart_date").isNotBlank()

        // 1) 항공편 목록 화면이 아니면 검색부터 (또는 현재 화면에 항공편 카드가 있는지 확인)
        if (!isOnFlightList()) {
            if (hasSearch) {
                val s = searchLocked(params, started, deadline)
                if (!s.optBoolean("ok")) {
                    s.put("parent_type", "kal_search")
                    s.put("type", opType)
                    return s
                }
            } else if (!isReadyNow(KAL_FLIGHT_CARDS_PROBE_JS)) {
                return error(opType, "not_on_flight_list", started,
                    "항공편 목록 화면이 아닙니다. origin·destination·depart_date 를 함께 보내거나 먼저 kal_search 를 실행해 주세요. 현재: " + currentUrl())
            }
        }
        if (!isOnFlightList() && !isReadyNow(KAL_FLIGHT_CARDS_PROBE_JS)) {
            return error(opType, "not_on_flight_list", started,
                "항공편 목록 화면이 아닙니다. 현재: " + currentUrl())
        }

        // 2) 선택한 항공편(편명) 카드·운임 버튼 클릭
        val flightNo = params.optString("flight_no").trim().uppercase().replace(" ", "")
        if (flightNo.isBlank()) return error(opType, "bad_request", started, "flight_no 가 필요합니다(예: KE703).")
        val depTime = params.optString("depart_time").ifBlank { params.optString("dep_time") }.trim()
        val fare = params.optString("fare").ifBlank { params.optString("fare_family") }.trim()
        val selectJs = KAL_SELECT_FLIGHT_JS
            .replace("__FLIGHT_NO__", jsLiteral(flightNo))
            .replace("__DEP_TIME__", jsLiteral(depTime))
            .replace("__FARE__", jsLiteral(fare))
            .replace("__INDEX__", params.optInt("index", 0).toString())
        val sel = evalJson(selectJs) ?: return error(opType, "select_eval_failed", started, "항공편 선택 스크립트를 실행하지 못했습니다.")
        if (!sel.optBoolean("clicked")) {
            val o = error(opType, "flight_not_selected", started,
                "선택한 항공편(" + flightNo + ") 카드나 선택 버튼을 찾지 못했습니다.")
            o.put("select", sel)
            o.put("diag", diagJson("select_flight", started))
            return o
        }
        BridgeState.log("대한항공 항공편 선택: " + flightNo + (if (fare.isNotBlank()) " / " + fare else ""))

        // 3) 탑승객 화면(또는 왕복 귀국편 선택) 기다리기
        val returnFlight = params.optString("return_flight_no").trim().uppercase().replace(" ", "")
        val passDeadline = SystemClock.elapsedRealtime() + minOf(PASSENGER_PAGE_WAIT_MS, timeoutLeft(deadline))
        var onPassenger = false
        while (SystemClock.elapsedRealtime() < passDeadline) {
            if (isLoginUrl(currentUrl())) return loginRequired(opType, started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
            if (isErrorPage()) return networkError(opType, started, false)
            if (isReadyNow(kalGateJs("passenger"))) { onPassenger = true; break }
            if (isReadyNow(kalGateJs("payment"))) break
            if (returnFlight.isNotBlank() && isReadyNow(kalGateJs("flight"))) {
                val rsel = evalJson(KAL_SELECT_FLIGHT_JS
                    .replace("__FLIGHT_NO__", jsLiteral(returnFlight))
                    .replace("__DEP_TIME__", jsLiteral(params.optString("return_depart_time").trim()))
                    .replace("__FARE__", jsLiteral(params.optString("return_fare").ifBlank { fare }))
                    .replace("__INDEX__", "0"))
                if (rsel != null && rsel.optBoolean("clicked")) {
                    BridgeState.log("대한항공 귀국편 선택: " + returnFlight)
                    sleepQuietly(1_500L)
                    continue
                }
            }
            sleepQuietly(WAIT_POLL_MS)
        }
        if (isLoginUrl(currentUrl())) return loginRequired(opType, started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
        if (!onPassenger && !isReadyNow(kalGateJs("payment"))) {
            val o = error(opType, "passenger_page_not_reached", started,
                "항공편을 선택한 뒤 탑승객 정보 화면으로 넘어가지 않았습니다(현재: " + currentUrl() + ").")
            o.put("select", sel)
            o.put("diag", diagJson("passenger_page", started))
            return o
        }

        // 4) 탑승객 입력
        var fill = JSONObject()
        if (onPassenger) {
            val fillJs = KAL_FILL_PASSENGER_JS
                .replace("__PASSENGERS__", passengers.toString())
                .replace("__CONTACT__", contact.toString())
            fill = evalJson(fillJs) ?: return error(opType, "passenger_fill_eval_failed", started, "탑승객 입력 스크립트를 실행하지 못했습니다.")
            val miss = fill.optJSONArray("missing") ?: JSONArray()
            val essential = ArrayList<String>()
            for (i in 0 until miss.length()) {
                val m = miss.optString(i)
                if (m.endsWith("first_name") || m.endsWith("last_name") || m.endsWith("birth_date")) essential.add(m)
            }
            if (essential.isNotEmpty()) {
                val o = error(opType, "passenger_form_incomplete", started,
                    "탑승객 입력칸을 채우지 못했습니다: " + essential.joinToString(", ") + " · kal_dom_snapshot 으로 입력칸 구조 확인 필요")
                o.put("fill", fill)
                o.put("diag", diagJson("passenger_form", started))
                return o
            }
        }

        // 5) 약관 동의 → 좌석(선택) → 다음 단계 반복 → 결제 화면까지
        val seat = params.optString("seat").trim()
        var agree = JSONObject()
        var lastClick = JSONObject()
        val steps = ArrayList<JSONObject>()
        var atPayment = isReadyNow(kalGateJs("payment"))
        var guard = 0
        while (!atPayment && guard < MAX_FLOW_STEPS) {
            guard++
            if (isLoginUrl(currentUrl())) return loginRequired(opType, started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
            if (timeoutLeft(deadline) < 2_500L) break
            val ag = evalJson(KAL_AGREE_JS)
            if (ag != null && ag.optInt("checked", 0) > 0) {
                agree = ag
                sleepQuietly(300L)
            }
            if (seat.isNotBlank() && isReadyNow(KAL_SEAT_PAGE_PROBE_JS)) {
                val sj = evalJson(KAL_SEAT_JS.replace("__SEAT__", jsLiteral(seat)))
                if (sj != null) {
                    steps.add(JSONObject().put("seat", sj))
                    if (sj.optBoolean("clicked")) sleepQuietly(700L)
                }
            }
            val next = evalJson(clickTextJs(NEXT_LABELS, NEXT_AVOID_LABELS))
            lastClick = next ?: JSONObject()
            if (next == null || !next.optBoolean("clicked")) break
            steps.add(JSONObject().put("clicked", next.optString("label")).put("url", currentUrl()))
            sleepQuietly(STEP_WAIT_MS)
            atPayment = isReadyNow(kalGateJs("payment"))
        }
        if (isLoginUrl(currentUrl())) return loginRequired(opType, started, "대한항공 로그인이 필요합니다. 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요.")
        if (!atPayment && !isReadyNow(kalGateJs("payment"))) {
            val o = error(opType, "payment_not_reached", started,
                "결제 직전 화면까지 진행하지 못했습니다. 현재: " + currentUrl())
            o.put("fill", fill)
            o.put("steps", JSONArray(steps))
            o.put("last_click", lastClick)
            o.put("agree", agree)
            o.put("diag", diagJson("payment_not_reached", started))
            return o
        }

        sleepQuietly(900L)
        val snap = evalJson(KAL_PAYMENT_SNAPSHOT_JS) ?: JSONObject()
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", opType)
        out.put("site", SITE)
        out.put("status", "payment_ready")
        out.put("stage", "payment_ready")
        out.put("awaiting_confirm", true)
        out.put("payment", snap)
        out.put("final_amount", snap.opt("final_amount") ?: JSONObject.NULL)
        out.put("final_amount_text", snap.optString("final_amount_text"))
        out.put("currency", snap.optString("currency", "KRW"))
        out.put("mileage_used", snap.opt("mileage_used") ?: JSONObject.NULL)
        out.put("taxes", snap.optJSONObject("breakdown")?.opt("taxes") ?: JSONObject.NULL)
        out.put("breakdown", snap.optJSONObject("breakdown") ?: JSONObject())
        out.put("rules", snap.optJSONArray("rules") ?: JSONArray())
        out.put("itinerary", snap.optJSONObject("itinerary") ?: JSONObject())
        out.put("passengers_masked", maskedPassengers(passengers))
        out.put("fill", fill)
        out.put("steps", JSONArray(steps))
        out.put("select", sel)
        out.put("url", currentUrl())
        out.put("ready_wait_ms", lastReadyWaitMs)
        out.put("elapsed_ms", elapsed(started))
        out.put("diag", diagJson("payment_ready", started))
        return out
    }

    private fun needsConfirm(snap: JSONObject, auth: JSONObject, started: Long): JSONObject {
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "kal_issue")
        out.put("site", SITE)
        out.put("status", "needs_confirm")
        out.put("stage", "needs_confirm")
        out.put("needs_confirm", true)
        out.put("confirm_required", true)
        out.put("clicked_pay", false)
        out.put("payment_clicked", false)
        out.put("payment", snap)
        out.put("final_amount", snap.opt("final_amount") ?: JSONObject.NULL)
        out.put("final_amount_text", snap.optString("final_amount_text"))
        out.put("currency", snap.optString("currency", "KRW"))
        out.put("mileage_used", snap.opt("mileage_used") ?: JSONObject.NULL)
        out.put("breakdown", snap.optJSONObject("breakdown") ?: JSONObject())
        out.put("rules", snap.optJSONArray("rules") ?: JSONArray())
        out.put("itinerary", snap.optJSONObject("itinerary") ?: JSONObject())
        out.put("auth", auth)
        out.put("url", currentUrl())
        out.put("message", "결제/발권하려면 confirm:true 로 다시 보내 주세요. 지금은 결제 버튼을 누르지 않았습니다.")
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    private fun rememberPending(auth: JSONObject) {
        val p = JSONObject()
        p.put("url", currentUrl())
        p.put("requested_at", System.currentTimeMillis())
        p.put("reasons", auth.optJSONArray("reasons") ?: JSONArray())
        p.put("status", "awaiting_user_auth")
        BridgeState.kalPendingAuth = p
        BridgeState.log("대한항공 사용자 인증 대기 — 앱 전면 화면으로 핸드오프합니다")
    }

    private fun awaitingAuth(
        auth: JSONObject,
        snap: JSONObject?,
        started: Long,
        clickedPay: Boolean,
        message: String
    ): JSONObject {
        val s = snap ?: JSONObject()
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "kal_issue")
        out.put("site", SITE)
        out.put("status", "awaiting_user_auth")
        out.put("stage", "awaiting_user_auth")
        out.put("awaiting_user_auth", true)
        out.put("needs_user_auth", true)
        out.put("handoff", true)
        out.put("notification_channel", KalAuthHandoff.CHANNEL_ID)
        out.put("url", currentUrl())
        out.put("auth", auth)
        out.put("payment_clicked", clickedPay)
        out.put("payment", s)
        out.put("final_amount", s.opt("final_amount") ?: JSONObject.NULL)
        out.put("final_amount_text", s.optString("final_amount_text"))
        out.put("currency", s.optString("currency", "KRW"))
        out.put("itinerary", s.optJSONObject("itinerary") ?: JSONObject())
        out.put("message", message)
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    private fun ticketed(ticket: JSONObject, started: Long): JSONObject {
        BridgeState.kalPendingAuth = null
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "kal_issue")
        out.put("site", SITE)
        out.put("status", "ticketed")
        out.put("stage", "ticketed")
        out.put("ticketed", true)
        out.put("pnr", ticket.optString("pnr"))
        out.put("e_ticket", ticket.optString("e_ticket"))
        out.put("e_tickets", ticket.optJSONArray("e_tickets") ?: JSONArray())
        out.put("status_text", ticket.optString("status"))
        out.put("segments", ticket.optJSONArray("segments") ?: JSONArray())
        out.put("url", ticket.optString("url").ifBlank { currentUrl() })
        out.put("message", "발권 완료: PNR " + ticket.optString("pnr").ifBlank { "?" } +
            " · 전자항공권 " + ticket.optString("e_ticket").ifBlank { "?" })
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    // ------------------------------------------------------------------
    // 내부: 결과 만들기 · 마스킹 · 민감키 검사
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

    private fun loginRequired(type: String, started: Long, message: String): JSONObject {
        // v2.17 보완: 자동 재로그인으로 풀리지 않아 사람이 직접 로그인해야 함을 명시합니다.
        val o = error(type, "login_required_manual", started, message)
        o.put("status", "login_required_manual")
        o.put("login_required", true)
        o.put("login_required_manual", true)
        o.put("manual_login_required", true)
        o.put("auto_relogin_attempted", autoReloginAttempted)
        o.put("auto_relogin_succeeded", autoReloginSucceeded)
        o.put("auto_relogin_reason", autoReloginReason)
        o.put("original_retried", originalRetried)
        o.put("login_url", LOGIN_URL)
        BridgeState.kalLogin = false
        BridgeState.kalLoginCheckedAt = System.currentTimeMillis()
        BridgeState.log("대한항공 수동 로그인 필요 (자동 재로그인 " +
            if (autoReloginAttempted) "시도 후 실패" else "미시도" + ")")
        return o
    }

    private fun networkError(type: String, started: Long, retried: Boolean, subject: String = ""): JSONObject {
        val message = "네트워크 오류로 대한항공 페이지를 열지 못했습니다" +
            (if (retried) "(1회 재시도 후에도 같음)" else "") + " · 현재: " + currentUrl()
        val o = error(type, "network_error", started, message)
        o.put("network_error", true)
        o.put("network_retry", retried)
        if (subject.isNotBlank()) o.put("subject", subject)
        BridgeState.log(type + " 중단 · " + message)
        return o
    }

    /**
     * v2.18: 로그인된 홈의 마이페이지 패널(shadow DOM)을 열어 회원명·회원 번호·회원 등급을 읽습니다.
     *   실측: kc-my-panel → kc-button.my-btn → shadow 의 button#my-panel-btn[aria-expanded]
     *   패널 값: a.mygroup__name-link(회원명), .mygroup__group-info.-member(member, 로딩 중이면 -loading)
     *   값이 없으면 null. 읽은 뒤 패널은 다시 닫아 둡니다(실패해도 무시).
     */
    private fun jsonPut(obj: JSONObject, key: String, value: String) {
        obj.put(key, value)
    }

    private fun readMyPanel(deadline: Long): JSONObject? {
        return try {
            val open = evalJson(KAL_OPEN_MY_JS.replace("__MODE__", jsLiteral("open")))
            if (open == null || !open.optBoolean("found")) return null
            val until = SystemClock.elapsedRealtime() + minOf(7_000L, timeoutLeft(deadline))
            var last: JSONObject? = null
            while (SystemClock.elapsedRealtime() < until) {
                val r = evalJson(KAL_MYGROUP_JS)
                if (r != null) {
                    last = r
                    if (r.optBoolean("ready")) break
                }
                sleepQuietly(300L)
            }
            evalJson(KAL_OPEN_MY_JS.replace("__MODE__", jsLiteral("close")))
            if (last != null && last.optBoolean("ready")) last else null
        } catch (t: Throwable) {
            Log.w(TAG, "마이페이지 패널 읽기 실패: " + t.message)
            null
        }
    }

    /**
     * v2.19: 모바일 레이아웃은 헤더가 없어 화면 표시만으로 로그인 여부를 알 수 없습니다.
     * 로그인이 필요한 마일리지 화면(/my-mileage/overview)을 열어
     *   - 마일리지 카드(.mileage-my__point)에 숫자가 보이면 로그인됨
     *   - 로그인 화면으로 넘어가거나 '로그인이 필요' 문구만 보이면 로그인 안 됨
     * 으로 판정합니다. 판정하지 못하면 null 을 돌려줍니다(기존과 같이 미확인).
     */
    private fun verifyMobileLogin(deadline: Long): Pair<Boolean?, String> {
        return try {
            loadAndWait(MILEAGE_URL, kalGateJs("any"), kalGateJs("any"), minOf(15_000L, remaining(deadline)))
            if (isBlockedPage()) return null to ""
            if (isLoginUrl(currentUrl())) return false to "mobile_login_redirect"
            val until = SystemClock.elapsedRealtime() + minOf(20_000L, timeoutLeft(deadline))
            while (SystemClock.elapsedRealtime() < until) {
                if (isLoginUrl(currentUrl())) return false to "mobile_login_redirect"
                val r = evalJson(KAL_MOBILE_LOGIN_JS)
                val st = r?.optString("state").orEmpty()
                if (st == "logged_in") return true to r?.optString("evidence").orEmpty().ifBlank { "mobile_mileage_page" }
                if (st == "logged_out") return false to r?.optString("evidence").orEmpty().ifBlank { "mobile_login_required" }
                sleepQuietly(WAIT_POLL_MS)
            }
            null to ""
        } catch (t: Throwable) {
            Log.w(TAG, "모바일 로그인 확인 실패: " + t.message)
            null to ""
        }
    }

    private fun maskSkypass(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        if (digits.length <= 4) return "*".repeat(digits.length)
        return digits.take(2) + "*".repeat((digits.length - 4).coerceAtLeast(0)) + digits.takeLast(2)
    }

    private fun maskName(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return t.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ") { tok ->
            if (tok.length <= 1) tok else tok.first() + "*".repeat(tok.length - 1)
        }
    }

    private fun maskReservation(r: JSONObject, index: Int): JSONObject {
        val m = JSONObject()
        m.put("index", index)
        m.put("pnr", r.optString("pnr"))
        m.put("e_ticket", r.optString("e_ticket"))
        m.put("e_tickets", r.optJSONArray("e_tickets") ?: JSONArray())
        m.put("status", r.optString("status"))
        m.put("status_text", r.optString("status_text"))
        m.put("ticketed", r.optBoolean("ticketed"))
        m.put("passenger_masked", maskName(r.optString("passenger")))
        m.put("segments", r.optJSONArray("segments") ?: JSONArray())
        return m
    }

    private fun pageStateSummary(state: JSONObject): JSONObject {
        val o = JSONObject()
        o.put("href", state.optString("href"))
        o.put("path", state.optString("path"))
        o.put("title", state.optString("title"))
        o.put("is_login", state.optBoolean("is_login"))
        o.put("is_booking_search", state.optBoolean("is_booking_search"))
        o.put("is_flight_list", state.optBoolean("is_flight_list"))
        o.put("is_passenger", state.optBoolean("is_passenger"))
        o.put("is_payment", state.optBoolean("is_payment"))
        o.put("is_reservation", state.optBoolean("is_reservation"))
        o.put("is_mileage", state.optBoolean("is_mileage"))
        return o
    }

    /** 민감값 키(카드번호·CVC·비밀번호·PIN 등)가 파라미터에 있는지 깊이 검사합니다. */
    private fun sensitiveKeyIn(obj: Any?): String? {
        when (obj) {
            is JSONObject -> {
                val it = obj.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    if (isSensitiveKey(key)) return key
                    val nested = obj.opt(key)
                    if (nested is JSONObject || nested is JSONArray) {
                        val deep = sensitiveKeyIn(nested)
                        if (deep != null) return key + "." + deep
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    val deep = sensitiveKeyIn(obj.opt(i))
                    if (deep != null) return "[" + i + "]." + deep
                }
            }
        }
        return null
    }

    private fun isSensitiveKey(key: String): Boolean {
        val k = key.lowercase()
        val tokens = k.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        if (tokens.any { it in SENSITIVE_KEY_TOKENS }) return true
        val joined = tokens.joinToString("")
        return joined.contains("cardnumber") || joined.contains("cardno") || joined.contains("cardpw") ||
            joined.contains("cardpassword") || joined.contains("cvc") || joined.contains("cvv") ||
            joined.contains("csc") || joined.contains("password") || joined.contains("passwd") ||
            joined.contains("securitycode") || joined.contains("paypin") || joined.contains("authpin") ||
            joined.contains("residentnumber") || joined.contains("ssn")
    }

    // ------------------------------------------------------------------
    // 내부: 페이지 이동·대기·JS 실행
    // ------------------------------------------------------------------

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

    private fun isErrorPage(): Boolean = currentUrl().startsWith(ERROR_PAGE_PREFIX)

    /** 지금 WebView 가 대한항공 페이지인가(about:blank·타 사이트·오류 페이지 제외) */
    private fun isOnKalPage(): Boolean {
        val h = hostOf(currentUrl()) ?: return false
        return h == "koreanair.com" || h.endsWith(".koreanair.com")
    }

    /** Akamai 등 차단(403 Access Denied) 화면인가 */
    private fun isBlockedPage(): Boolean {
        if (!isOnKalPage()) return false
        return evalJson(KAL_BLOCKED_JS)?.optBoolean("blocked") == true
    }

    private fun blockedError(type: String, started: Long): JSONObject {
        val o = error(type, "access_denied_403", started,
            "대한항공이 접속을 차단했습니다(HTTP 403 Access Denied 추정). 잠시 뒤 홈 화면에서 다시 시도해 주세요.")
        o.put("blocked", true)
        o.put("diag", diagJson("access_denied_403", started))
        return o
    }

    /**
     * KAL 페이지 보장 가드(v2.15): about:blank/타 사이트면 홈을 열어 착지를 확인합니다.
     * 이미 KAL 페이지면 그대로 둡니다(불필요한 재로드·실서버 호출 방지).
     *
     * v2.21: 콜드 스타트(Z폴드8 v2.20 실측: 첫 kal-status 가 about:blank 로 page_not_loaded, 재호출은 통과)에서
     *   홈이 about:blank 에 머물면 홈을 **1회만** 다시 로드해 최대 10초까지 기다립니다.
     */
    private fun ensureKalPage(deadline: Long): Boolean {
        if (isOnKalPage()) return true
        loadAndWait(HOME_URL, kalGateJs("any"), kalGateJs("any"), minOf(12_000L, remaining(deadline)))
        if (isOnKalPage()) return true
        val cur = currentUrl()
        if (cur.isBlank() || cur.startsWith("about:")) {
            coldHomeRetry = true
            BridgeState.log("대한항공 홈 about:blank · 1회 재로드 대기")
            clearBeforeLoad()
            main.post {
                try {
                    webView().loadUrl(HOME_URL, mapOf("Referer" to REFERER_URL))
                } catch (e: Exception) {
                    Log.w(TAG, "대한항공 홈 재로드 실패: " + e.message)
                }
            }
            val until = SystemClock.elapsedRealtime() + minOf(COLD_RETRY_WAIT_MS, timeoutLeft(deadline))
            waitForReady(kalGateJs("any"), until)
            flushCookies()
        }
        return isOnKalPage()
    }

    // ------------------------------------------------------------------
    // v2.21: kal_search 한정 데스크톱 UA·PC 뷰포트 전환/원복
    // ------------------------------------------------------------------

    /**
     * v2.21: kal_search 동안만 데스크톱(Windows) Chrome UA 와 PC 뷰포트 설정을 적용합니다.
     *
     * v2.20 Z폴드8 실측에서 모바일 예매 화면은 KDS 웹컴포넌트(kds-fromto_1 등)가 hydrate 되지 않아
     * 공항·좌석 등급 모달을 열 수 없었습니다(hydrated 3개 고정). 데스크톱 UA 로 열면 v2.18 에서 실측해 둔
     * 데스크톱 shadow DOM 경로를 그대로 탈 수 있습니다.
     * 바꾼 원래 UA·설정은 [desktopUaSnapshot] 에 보관하고 [restoreDesktopUserAgent] 로 반드시 되돌립니다.
     * WebSettings 는 메인 스레드에서만 읽고 씁니다.
     */
    private fun applyDesktopUserAgent(deadline: Long) {
        desktopUaActive = false
        desktopUaPreview = ""
        desktopUaSnapshot = null
        if (host.isReleased) return
        val snapRef = AtomicReference<WebSettingsSnapshot?>(null)
        val uaRef = AtomicReference("")
        val latch = CountDownLatch(1)
        main.post {
            try {
                val settings = webView().settings
                val prevUa = settings.userAgentString ?: ""
                val snap = WebSettingsSnapshot(prevUa, settings.useWideViewPort, settings.loadWithOverviewMode)
                val desktopUa = desktopUserAgent(prevUa)
                settings.userAgentString = desktopUa
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                snapRef.set(snap)
                uaRef.set(desktopUa)
            } catch (t: Throwable) {
                Log.w(TAG, "데스크톱 UA 적용 실패: " + t.message)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(minOf(4_000L, timeoutLeft(deadline)), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val snap = snapRef.get()
        if (snap != null) {
            desktopUaSnapshot = snap
            desktopUaActive = true
            desktopUaPreview = uaRef.get().take(120)
            BridgeState.log("대한항공 검색: 데스크톱 UA 로 전환 · " + desktopUaPreview.take(72))
        } else {
            BridgeState.log("대한항공 검색: 데스크톱 UA 전환 실패 · 모바일 UA 유지")
        }
    }

    /** v2.21: kal_search 가 끝나면(성공·실패·예외 모두 finally) 원래 모바일 UA·WebSettings 로 되돌립니다. */
    private fun restoreDesktopUserAgent() {
        val snap = desktopUaSnapshot
        desktopUaSnapshot = null
        if (snap == null || host.isReleased) {
            desktopUaActive = false
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                val settings = webView().settings
                settings.userAgentString = snap.userAgent
                settings.useWideViewPort = snap.useWideViewPort
                settings.loadWithOverviewMode = snap.loadWithOverviewMode
            } catch (t: Throwable) {
                Log.w(TAG, "데스크톱 UA 원복 실패: " + t.message)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(4_000L, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        desktopUaActive = false
        BridgeState.log("대한항공 검색: 모바일 UA 로 원복")
    }

    /** v2.21: hydrate 준비 판정 — hydrated 클래스 5개 초과 또는 kds-fromto_1 shadow 버튼 존재 */
    private fun hydratedReady(p: JSONObject?): Boolean {
        if (p == null) return false
        return p.optInt("hydrated", 0) > 5 || p.optInt("hydrated_deep", 0) > 5 || p.optInt("fromto_button", 0) > 0
    }

    /**
     * v2.21: 데스크톱 UA 로 연 예매 화면의 KDS 웹컴포넌트가 hydrate 될 때까지 최대 10초 기다립니다.
     * 데스크톱 UA 로 열지 못했으면(모바일 레이아웃) 기다려도 hydrate 되지 않으므로 한 번만 확인하고 끝냅니다.
     */
    private fun waitForDesktopHydration(deadline: Long): JSONObject {
        val startedH = SystemClock.elapsedRealtime()
        val until = SystemClock.elapsedRealtime() + minOf(HYDRATE_WAIT_MS, timeoutLeft(deadline))
        var last: JSONObject? = null
        while (true) {
            last = evalJson(KAL_DESKTOP_HYDRATE_JS)
            if (hydratedReady(last) || !desktopUaActive) break
            if (SystemClock.elapsedRealtime() >= until) break
            sleepQuietly(WAIT_POLL_MS)
        }
        val out = last ?: JSONObject()
        out.put("ready", hydratedReady(last))
        out.put("waited_ms", elapsed(startedH))
        return out
    }

    private fun isLoginUrl(u: String?): Boolean {
        val s = (u ?: "").lowercase()
        if (s.isEmpty()) return false
        if (s.contains("accounts.koreanair.com") || s.contains("login.koreanair.com")) return true
        if (s.contains("koreanair.com") && (s.contains("/login") || s.contains("/signin") || s.contains("/oauth"))) return true
        return false
    }

    private fun hostOf(url: String): String? = try {
        java.net.URI(url).host?.lowercase()
    } catch (e: Exception) {
        null
    }

    /** JS 문자열 리터럴로 안전하게 넣기(따옴표·역슬래시·제어문자 이스케이프). */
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

    private fun kalGateJs(kind: String): String = KAL_NAV_GATE_JS.replace("__KIND__", jsLiteral(kind))

    private fun clickTextJs(want: List<String>, avoid: List<String>): String =
        KAL_CLICK_TEXT_JS
            .replace("__WANT__", JSONArray(want.toList()).toString())
            .replace("__AVOID__", JSONArray(avoid.toList()).toString())

    private fun diagJson(kind: String, started: Long): JSONObject {
        val js = evalJson(KAL_DIAG_JS) ?: JSONObject()
        val out = JSONObject()
        out.put("kind", kind)
        out.put("requested", lastTargetLabel)
        out.put("final_url", js.optString("final_url").ifBlank { currentUrl() })
        out.put("title", js.optString("title"))
        out.put("ready_state", js.optString("ready_state"))
        out.put("body_text_len", js.optInt("body_text_len"))
        out.put("visible_buttons", js.optJSONArray("visible_buttons") ?: JSONArray())
        out.put("inputs", js.optJSONArray("inputs") ?: JSONArray())
        out.put("has_password", js.optBoolean("has_password"))
        out.put("blocked", js.optBoolean("blocked"))
        out.put("iframes", js.optJSONArray("iframes") ?: JSONArray())
        out.put("ready_wait_ms", lastReadyWaitMs)
        out.put("elapsed_ms", elapsed(started))
        return out
    }

    private fun loadAndWait(url: String, readyJs: String, gateJs: String, timeoutMs: Long): Boolean {
        if (host.isReleased) return false
        val started = SystemClock.elapsedRealtime()
        lastReadyWaitMs = 0L
        clearBeforeLoad()
        val budget = minOf(timeoutMs, maxOf(deadlineLeft(), 3_000L)).coerceAtLeast(3_000L)
        val deadline = SystemClock.elapsedRealtime() + budget
        main.post {
            try {
                webView().loadUrl(url, mapOf("Referer" to REFERER_URL))
            } catch (e: Exception) {
                Log.w(TAG, "대한항공 loadUrl 실패: " + e.message)
            }
        }
        var settled = waitForReady(readyJs, deadline)
        var gateOk = if (settled) true else waitForGate(gateJs, deadline)
        // v2.17 세션 유지: 로드 직후 쿠키를 디스크로 내려 앱 재시작 뒤에도 세션이 남게 합니다.
        flushCookies()
        // v2.17 자동 재로그인: 로그인 화면으로 떨어졌고 저장된 자격증명이 있으면 1회만 시도합니다.
        if (isLoginUrl(currentUrl())) {
            autoReloginAttempted = false; autoReloginSucceeded = false; autoReloginReason = ""
            originalRetried = false
            if (tryAutoRelogin(deadline)) {
                // v2.17 보완(원래 작업 재시도): 로그인 리다이렉트로 잃은 원래 목표 URL 을 다시 엽니다.
                if (!isLoginUrl(url)) {
                    originalRetried = true
                    clearBeforeLoad()
                    main.post {
                        try { webView().loadUrl(url, mapOf("Referer" to REFERER_URL)) }
                        catch (e: Exception) { Log.w(TAG, "대한항공 원래 작업 재시도 실패: " + e.message) }
                    }
                }
                settled = waitForReady(readyJs, deadline)
                gateOk = if (settled) true else waitForGate(gateJs, deadline)
                flushCookies()
            }
        }
        lastReadyWaitMs = SystemClock.elapsedRealtime() - started
        if (!settled) BridgeState.log("대한항공 화면 준비 대기 " + lastReadyWaitMs + "ms · " + (if (gateOk) "최소 조건으로 진행" else "준비되지 않음"))
        return settled || gateOk
    }

    /** v2.17 세션 유지: 쿠키 저장소를 디스크로 내립니다(메인 스레드). */
    private fun flushCookies() {
        main.post {
            try {
                android.webkit.CookieManager.getInstance().flush()
            } catch (e: Exception) {
                Log.w(TAG, "대한항공 쿠키 flush 실패: " + e.message)
            }
        }
    }

    /**
     * v2.17 Keystore 자동 재로그인. 로그인 화면에서만, 저장된 자격증명으로 1회 시도합니다.
     * 보안문자·추가 인증이 보이면 우회하지 않고 중단해 기존 login_required 흐름으로 돌립니다.
     * 자격증명 값은 로그·응답에 싣지 않습니다.
     */
    private fun tryAutoRelogin(deadline: Long): Boolean {
        autoReloginAttempted = true
        val ctx = try { webView().context } catch (t: Throwable) {
            autoReloginReason = "no_context"; return false
        }
        if (!KalCredentialStore.autoReloginEnabled(ctx)) {
            autoReloginReason = "auto_relogin_disabled"; return false
        }
        val cred = KalCredentialStore.load(ctx) ?: run {
            autoReloginReason = "no_saved_credentials"; return false
        }
        val js = KAL_AUTO_LOGIN_JS
            .replace("__ID__", jsLiteral(cred.first))
            .replace("__PW__", jsLiteral(cred.second))
        val r = evalJson(js)
        val submitted = r?.optBoolean("submitted") == true
        BridgeState.log("대한항공 자동 재로그인 " + if (submitted) "제출" else "중단(" + (r?.optString("reason") ?: "no_form") + ")")
        if (!submitted) {
            autoReloginReason = r?.optString("reason")?.ifBlank { "no_form" } ?: "no_form"
            return false
        }
        val until = minOf(deadline, SystemClock.elapsedRealtime() + 12_000L)
        while (SystemClock.elapsedRealtime() < until) {
            if (!isLoginUrl(currentUrl())) {
                autoReloginSucceeded = true; autoReloginReason = ""
                BridgeState.kalLogin = true
                BridgeState.kalLoginCheckedAt = System.currentTimeMillis()
                return true
            }
            sleepQuietly(WAIT_POLL_MS)
        }
        val ok = !isLoginUrl(currentUrl())
        autoReloginSucceeded = ok
        if (!ok) autoReloginReason = "still_on_login_page"
        return ok
    }

    private fun clearBeforeLoad() {
        if (host.isReleased) return
        main.post {
            try {
                webView().loadUrl("about:blank")
            } catch (e: Exception) {
                Log.w(TAG, "대한항공 about:blank 로드 실패: " + e.message)
            }
        }
        val until = SystemClock.elapsedRealtime() + NAV_CLEAR_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < until) {
            val href = evalJson(KAL_NAV_STATE_JS)?.optString("href").orEmpty()
            if (href.isBlank() || href.startsWith("about:") || !href.contains("koreanair.com")) return
            sleepQuietly(120L)
        }
    }

    private fun waitForReady(readyJs: String, deadline: Long): Boolean {
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isErrorPage()) return false
            if (isReadyNow(readyJs)) return true
            sleepQuietly(WAIT_POLL_MS)
        }
        return false
    }

    private fun waitForGate(gateJs: String, deadline: Long): Boolean {
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isErrorPage()) return false
            if (isReadyNow(gateJs)) return true
            sleepQuietly(300L)
        }
        return false
    }

    private fun isReadyNow(readyJs: String): Boolean {
        val value = evalScript(readyJs)
        return value == "1" || value == "true" || value == "yes"
    }

    private inline fun retryOnNetworkError(block: () -> Boolean): Pair<Boolean, Boolean> {
        if (!isErrorPage()) return block() to false
        if (deadlineLeft() <= NET_RETRY_MIN_MS) return false to false
        BridgeState.log("대한항공 네트워크 오류 · 1.5초 후 1회 재시도")
        sleepQuietly(NET_RETRY_DELAY_MS)
        return block() to true
    }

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
    // 페이지 안에서 실행되는 JS (대한항공)
    // ==================================================================

    /** 지금 화면이 어디인지(대한항공 홈/로그인/예매/항공편 목록/탑승객/결제/예약/마일리지) */
    private val KAL_PAGE_STATE_JS = """
        (function () {
          try {
            var href = String(location.href || '');
            var host = (href.match(/^https?:\/\/([^\/:?#]+)/i) || ['', ''])[1].toLowerCase();
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0].toLowerCase();
            var body = (document.body && (document.body.innerText || document.body.textContent)) || '';
            var head = body.slice(0, 5000);
            var out = { ok: true, href: href, host: host, path: path, title: String(document.title || ''),
              ready: String(document.readyState || ''), body_len: body.length,
              on_kal: host.indexOf('koreanair.com') >= 0,
              is_home: path === '' || path === '/',
              is_login: path.indexOf('/login') >= 0 || path.indexOf('/signin') >= 0 || host.indexOf('accounts.koreanair.com') >= 0,
              is_booking_search: path.indexOf('/booking/search') >= 0,
              is_flight_list: path.indexOf('/booking/select-flight') >= 0 || path.indexOf('/booking/select-award-flight') >= 0,
              is_passenger: path.indexOf('passenger') >= 0 || /탑승객\s*정보|탑승자\s*정보|Passenger/i.test(head),
              is_payment: path.indexOf('/payment') >= 0 || /결제\s*(정보|수단|하기|금액)|카드\s*번호|Payment/i.test(head),
              is_reservation: path.indexOf('reservation') >= 0 || path.indexOf('my-trip') >= 0 || /예약\s*(내역|조회|목록)/.test(head),
              is_mileage: path.indexOf('my-mileage') >= 0 || path.indexOf('mileage') >= 0,
              logged_in: null, login_hint: '' };
            // v2.17 보완 2(kal-status 폴백 오탐): 본문 어딘가의 '로그아웃' 글자만으로
            // 로그인됨(true)으로 판정하지 않습니다. 이 폴백이 KAL_STATUS_JS 의
            // 미확인(null, 예: 로그인·로그아웃 동시 표시)을 true 로 뒤집던 경로입니다.
            // 로그인됨 판정은 보이는 로그아웃 버튼 같은 명시 근거(KAL_STATUS_JS)만 씁니다.
            if (/세션이\s*만료|로그인이\s*필요합니다|다시\s*로그인/.test(body)) { out.logged_in = false; out.login_hint = 'session_expired_text'; }
            else if (out.is_login) { out.logged_in = false; out.login_hint = 'login_page'; }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 직전 화면 비우기 확인용 최소 상태(about:blank 에서도 안전) */
    private val KAL_NAV_STATE_JS = """
        (function () {
          try {
            return JSON.stringify({ href: String(location.href || ''),
              ready_state: String(document.readyState || ''),
              body_len: document.body ? String(document.body.textContent || '').length : 0 });
          } catch (e) { return JSON.stringify({ href: '', ready_state: '', body_len: 0 }); }
        })()
    """.trimIndent()

    /**
     * 최소 이동 판정. `__KIND__` =
     *   any | login | booking | booking_form | flight | passenger | payment | reservation
     */
    private val KAL_NAV_GATE_JS = """
        (function () {
          try {
            var href = String(location.href || '');
            if (!href) return 0;
            if (href.indexOf('chrome-error://') === 0) return 0;
            if (document.readyState === 'loading') return 0;
            var path = href.replace(/^https?:\/\/[^\/]+/i, '').split('?')[0].split('#')[0].toLowerCase();
            var host = (href.match(/^https?:\/\/([^\/:?#]+)/i) || ['', ''])[1].toLowerCase();
            var onKal = host.indexOf('koreanair.com') >= 0;
            var kind = __KIND__;
            // v2.15: about:blank/타 사이트는 어떤 kind 에서도 준비 완료가 아닙니다.
            // (기존 any 게이트가 빈 화면을 즉시 통과시켜 스냅샷·상태가 빈 값으로 나갔습니다.)
            if (!onKal) return 0;
            var btext = (document.body && (document.body.innerText || document.body.textContent)) || '';
            var blocked = /access denied|you don't have permission|akamai|reference\s*#\s*[0-9a-f.]+/i.test(
              String(document.title || '') + ' ' + btext.slice(0, 2000));
            if (blocked) return 1;
            if (kind === 'any') return 1;
            if (kind === 'login') return (path.indexOf('/login') >= 0 || path.indexOf('/signin') >= 0) ? 1 : 0;
            if (kind === 'booking') return path.indexOf('/booking/search') === 0 ? 1 : 0;
            if (kind === 'booking_form') {
              if (path.indexOf('/login') >= 0) return 1;
              // v2.16 실측: 출발지·도착지·날짜는 input 이 아니라 버튼·모달·달력 구조입니다.
              // 편도/왕복 라디오(rdo-bookingType-*)나 출발지 버튼 글자가 보이면 폼 준비로 봅니다.
              try {
                if (document.querySelector('#rdo-bookingType-ow, #rdo-bookingType-rt')) return 1;
                if (document.querySelector('[class*="ui-datepicker"]')) return 1;
                if (/출발지|가는\s*날/.test(btext.slice(0, 6000))) return 1;
                return document.querySelectorAll('input').length > 0 ? 1 : 0;
              } catch (e) { return 0; }
            }
            if (kind === 'flight') {
              return (path.indexOf('/booking/select-flight') === 0 || path.indexOf('/booking/select-award-flight') === 0) ? 1 : 0;
            }
            if (kind === 'passenger') {
              if (path.indexOf('/login') >= 0) return 1;
              if (path.indexOf('passenger') >= 0) return 1;
              var pt = (document.body && (document.body.innerText || document.body.textContent)) || '';
              return /탑승객\s*정보|탑승자\s*정보|Passenger/i.test(pt.slice(0, 4000)) ? 1 : 0;
            }
            if (kind === 'payment') {
              if (path.indexOf('/payment') >= 0) return 1;
              var bt = (document.body && (document.body.innerText || document.body.textContent)) || '';
              return /결제\s*(정보|수단|하기|금액)|카드\s*번호|Payment/i.test(bt.slice(0, 5000)) ? 1 : 0;
            }
            if (kind === 'reservation') {
              return (path.indexOf('reservation') >= 0 || path.indexOf('my-trip') >= 0) ? 1 : 0;
            }
            return 1;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /** 차단(403 Access Denied/Akamai) 화면 판정 */
    private val KAL_BLOCKED_JS = """
        (function () {
          try {
            var body = (document.body ? (document.body.innerText || document.body.textContent) : '') || '';
            var head = String(document.title || '') + ' ' + body.slice(0, 3000);
            var blocked = /access denied|you don't have permission|akamai|reference\s*#\s*[0-9a-f.]+|접근이\s*차단|비정상적인\s*접근/i.test(head);
            return JSON.stringify({ blocked: blocked, href: String(location.href || ''),
              title: String(document.title || '').slice(0, 120), body_len: body.length });
          } catch (e) { return JSON.stringify({ blocked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 실패·진단용 요약: 주소·버튼 글자·입력칸 메타(값 없음)·비밀번호칸·iframe */
    private val KAL_DIAG_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var out = { final_url: String(location.href || ''), title: String(document.title || '').slice(0, 120),
              ready_state: String(document.readyState || ''), body_text_len: 0,
              visible_buttons: [], inputs: [], has_password: false, iframes: [], blocked: false };
            var body = (document.body ? (document.body.innerText || document.body.textContent) : '');
            out.body_text_len = body.length;
            out.blocked = /access denied|you don't have permission|akamai|reference\s*#\s*[0-9a-f.]+/i.test(
              String(document.title || '') + ' ' + body.slice(0, 3000));
            var bs = [];
            try { bs = document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]'); } catch (e) {}
            for (var i = 0; i < bs.length && out.visible_buttons.length < 25; i++) {
              var el = bs[i];
              var t = norm(el.innerText || el.textContent || '');
              if (!t && el.getAttribute) t = norm(el.getAttribute('value') || el.getAttribute('aria-label') || '');
              if (!t) continue;
              out.visible_buttons.push({ tag: String(el.tagName || ''), text: t.slice(0, 30),
                cls: String((el.className || '')).slice(0, 40) });
            }
            var ins = [];
            try { ins = document.querySelectorAll('input'); } catch (e2) {}
            for (var k = 0; k < ins.length && out.inputs.length < 20; k++) {
              var ie = ins[k];
              out.inputs.push({ type: String((ie.getAttribute && ie.getAttribute('type')) || 'text'),
                name: String((ie.getAttribute && ie.getAttribute('name')) || '').slice(0, 30),
                id: String((ie.getAttribute && ie.getAttribute('id')) || '').slice(0, 30),
                ph: String((ie.getAttribute && ie.getAttribute('placeholder')) || '').slice(0, 30),
                aria: String((ie.getAttribute && ie.getAttribute('aria-label')) || '').slice(0, 30) });
            }
            try { out.has_password = document.querySelectorAll('input[type="password"]').length > 0; } catch (e3) {}
            var fr = [];
            try { fr = document.querySelectorAll('iframe'); } catch (e4) {}
            for (var f = 0; f < fr.length && out.iframes.length < 8; f++) {
              out.iframes.push(String((fr[f].getAttribute && fr[f].getAttribute('src')) || '').slice(0, 100));
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ error: String(e), visible_buttons: [], inputs: [] }); }
        })()
    """.trimIndent()

    /** kal_status — 페이지에서 회원명·스카이패스 번호·등급·로그인 표시를 읽습니다(마스킹은 Kotlin 에서). */
    private val KAL_STATUS_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측: 대한항공은 Stencil(KDS·ke-*) 웹컴포넌트의 shadow DOM 안에 실제 버튼·라벨이 있습니다.
            //   (로그아웃 버튼·마이페이지 패널·회원 등급/회원 번호·로딩 표시가 모두 shadow 경계 안쪽)
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            // 화면에 읽히는 글자만(시각적으로 숨긴 _hidden·aria-hidden 제외 — '복사하기'·'SKYTEAM' 같은 보조문구 제거)
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                if (n.getAttribute && (n.getAttribute('aria-hidden') === 'true' || (n.hasAttribute && n.hasAttribute('hidden')))) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function visible(el) {
              try {
                if (!el || el.hidden) return false;
                if (el.getAttribute && el.getAttribute('aria-hidden') === 'true') return false;
                var st = el.style || {};
                if (st.display === 'none' || st.visibility === 'hidden') return false;
                var sattr = (el.getAttribute && el.getAttribute('style')) || '';
                if (/display\s*:\s*none|visibility\s*:\s*hidden/i.test(sattr)) return false;
                if (typeof getComputedStyle === 'function') {
                  var cs = getComputedStyle(el);
                  if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return false;
                }
                return true;
              } catch (e) { return true; }
            }
            function upNode(el) {
              var p = (el && (el.parentElement || el.parentNode)) || null;
              if (p && p.nodeType === 11 && p.host) return p.host;
              return p;
            }
            function upHas(el, re) {
              var p = el, n = 0;
              while (p && n < 16) {
                var hay = String(p.tagName || '') + ' ' + String(p.className || '') + ' ' + String(p.id || '');
                if (re.test(hay)) return true;
                p = upNode(p); n++;
              }
              return false;
            }
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var body = norm(bodyRaw);
            var out = { ok: true, href: String(location.href || ''), title: String(document.title || ''),
              body_len: body.length, logged_in: null, login_evidence: '',
              logout_text: false, login_text: false, header_login_button: false, logout_button: false,
              member_name: '', member_name_source: '', skypass_no: '', skypass_source: '', tier: '', tier_source: '',
              mygroup_ready: false };
            var btns = dq('a, button, [role="button"], kc-button');
            for (var i = 0; i < btns.length; i++) {
              var b = btns[i];
              if (!visible(b)) continue;
              var t = norm(vtext(b) || (b.getAttribute ? (b.getAttribute('aria-label') || '') : ''));
              if (/^(로그아웃|Log\s*out|Sign\s*out)$/i.test(t)) { out.logout_text = true; out.logout_button = true; }
              if (/^(로그인|Sign\s*in|Log\s*in)$/i.test(t)) {
                out.login_text = true;
                if (upHas(b, /header|gnb|util/i)) out.header_login_button = true;
              }
            }
            // v2.17 보완(kal-status 오탐): 본문 어딘가의 '로그인/로그아웃' 글자만으로 판정하지 않습니다.
            // 실제 보이는 버튼·헤더 버튼·세션 만료 문구 같은 명시 근거만 씁니다.
            if (/세션이\s*만료|로그인이\s*필요합니다|다시\s*로그인/.test(body)) {
              out.logged_in = false; out.login_evidence = 'session_expired_text';
            } else if (out.header_login_button && out.logout_button) {
              out.logged_in = null; out.login_evidence = 'conflicting_login_logout_buttons';
            } else if (out.header_login_button) {
              out.logged_in = false; out.login_evidence = 'header_login_button';
            } else if (out.logout_button) { out.logged_in = true; out.login_evidence = 'logout_button'; }
            else if (String(location.href || '').toLowerCase().indexOf('/login') >= 0) { out.logged_in = false; out.login_evidence = 'login_page'; }
            else if (out.login_text) { out.logged_in = false; out.login_evidence = 'login_text'; }

            // v2.18 실측(회원 정보): 마이페이지 패널(ringbox) 안
            //   회원명  a.mygroup__name-link  (예: 홍길동)
            //   회원 등급  .mygroup__group-info.-member → .mygroup__seperate → .mygroup__label '회원 등급' + strong.mygroup__bold '스카이패스 클럽'
            //   회원 번호  같은 줄 .mygroup__label '회원 번호' + span.mygroup__value '1234 5678 9012'
            //   로딩 중이면 클래스에 -loading 이 붙고 값이 비어 있습니다.
            var groups = dq('.mygroup__group-info');
            for (var gi = 0; gi < groups.length; gi++) {
              var g = groups[gi];
              var gcls = ' ' + String(g.className || '') + ' ';
              if (gcls.indexOf(' -loading ') >= 0) continue;
              var seps = [];
              try { seps = g.querySelectorAll('.mygroup__seperate'); } catch (e) {}
              for (var si = 0; si < seps.length; si++) {
                var sep = seps[si];
                var labEl = sep.querySelector ? sep.querySelector('.mygroup__label') : null;
                var valEl = sep.querySelector ? (sep.querySelector('.mygroup__bold') || sep.querySelector('.mygroup__value')) : null;
                var lab = norm(labEl ? vtext(labEl) : '');
                var val = norm(valEl ? vtext(valEl) : '');
                if (!val) continue;
                if (/등급/.test(lab) && !out.tier) { out.tier = val; out.tier_source = 'mygroup'; }
                if (/회원\s*번호|회원번호|스카이패스|SKYPASS|Member/i.test(lab) && !out.skypass_no) {
                  out.skypass_no = val; out.skypass_source = 'mygroup';
                }
              }
            }
            var nameL = dq('.mygroup__name-link');
            for (var ni = 0; ni < nameL.length; ni++) {
              var nt = norm(vtext(nameL[ni]));
              if (nt && nt.length <= 24 && !/로그인|로그아웃|마이페이지/.test(nt)) { out.member_name = nt; out.member_name_source = 'mygroup_name'; break; }
            }
            if (!out.member_name) {
              var nameBox = dq('.mygroup__name');
              for (var nb = 0; nb < nameBox.length; nb++) {
                var nt2 = norm(vtext(nameBox[nb]));
                if (nt2 && nt2.length <= 24 && !/로그인|로그아웃|마이페이지/.test(nt2)) { out.member_name = nt2; out.member_name_source = 'mygroup_name'; break; }
              }
            }
            out.mygroup_ready = !!(out.member_name || out.skypass_no || out.tier);

            // 폴백(패널을 못 읽었을 때): 본문 인사말·일반 셀렉터·정규식
            if (!out.member_name) {
              var m = body.match(/([가-힣A-Za-z]{1,12})\s*(?:님|고객님)\s*(?:환영|반갑|안녕)/) ||
                      body.match(/(?:환영합니다|반갑습니다),?\s*([가-힣A-Za-z]{1,12})\s*님/);
              if (m) { out.member_name = norm(m[1]); out.member_name_source = 'welcome_text'; }
            }
            if (!out.member_name) {
              var sels = ['[class*="member"]', '[class*="userName"]', '[class*="user-name"]', '[class*="user_name"]',
                '[class*="loginName"]', '[class*="login-name"]', '[class*="memberName"]', '[class*="member_name"]',
                '[id*="memberName"]', '[id*="userName"]', '[id*="user_name"]'];
              for (var s = 0; s < sels.length && !out.member_name; s++) {
                var els = [];
                try { els = document.querySelectorAll(sels[s]); } catch (e2) {}
                for (var k = 0; k < els.length && k < 30; k++) {
                  var cand = norm(els[k].innerText || els[k].textContent || '');
                  if (!cand || cand.length > 24) continue;
                  if (/로그인|로그아웃|마일리지|예약|SKYPASS|스카이패스|장바구니|회원가입|Sign|Log|대한항공|고객센터|항공권|예매|조회|안내|서비스/i.test(cand)) continue;
                  if (!/^[가-힣A-Za-z][가-힣A-Za-z\s.'-]{0,23}$/.test(cand)) continue;
                  out.member_name = cand; out.member_name_source = sels[s]; break;
                }
              }
            }
            if (!out.skypass_no) {
              var sk = body.match(/(?:스카이패스|SKYPASS|회원\s*번호|회원번호|Member\s*No\.?)\D{0,12}(\d{2,4}[-\s]?\d{3,4}[-\s]?\d{2,4}|\d{8,16})/i) ||
                       body.match(/\b(\d{4}[-\s]\d{4}[-\s]\d{4})\b/);
              if (sk) { out.skypass_no = norm(sk[1]); out.skypass_source = 'regex'; }
            }
            if (!out.tier) {
              var tm = body.match(/(?:회원\s*등급|등급|Tier|Membership)\s*[:：]?\s*(Million\s*Miler|Morning\s*Calm\s*Premium|Morning\s*Calm|Elite\s*Plus|Elite|스카이패스\s*클럽|프레스티지\s*플러스|프레스티지|일등석|클럽\s*회원|일반\s*회원)/i) ||
                       body.match(/(Million\s*Miler|Morning\s*Calm\s*Premium|Morning\s*Calm|Elite\s*Plus|Elite|클럽\s*회원|일반\s*회원)/i);
              if (tm) out.tier = norm(tm[1]);
            }
            // v2.19 실측(모바일 레이아웃): 모바일 화면에는 헤더(kc-global-header)의 shadow 가 비어 있고
            //   로그인/로그아웃 버튼·마이페이지 패널(#my-panel-btn)이 아예 그려지지 않습니다.
            //   → 헤더가 그려졌는지(header_rendered)와 모바일 레이아웃인지(mobile_layout)를 함께 돌려주고,
            //     헤더가 없는 모바일이면 Kotlin 이 마일리지 화면(.mileage-my__point)으로 로그인을 확인합니다.
            try {
              var hdrRendered = !!(out.header_login_button || out.logout_button || out.login_text);
              var hdrHosts = dq('kc-global-header');
              for (var hi = 0; hi < hdrHosts.length; hi++) {
                var hsr = hdrHosts[hi].shadowRoot;
                if (hsr && hsr.children && hsr.children.length > 0) hdrRendered = true;
              }
              if (dq('#my-panel-btn').length > 0) hdrRendered = true;
              out.header_rendered = hdrRendered;
              out.mobile_layout = dq('._mo-hidden').length > 0 || dq('kds-navigation-bar-item').length > 0 ||
                dq('.booking-gate__tool-basic').length > 0;
            } catch (eH) { out.header_rendered = true; out.mobile_layout = false; }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 검색 폼 준비 신호(입력칸이 하나라도 보이면 1) */
    private val KAL_SEARCH_FORM_PROBE_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var ins = document.querySelectorAll('input');
            for (var i = 0; i < ins.length; i++) {
              var t = String((ins[i].getAttribute && ins[i].getAttribute('type')) || 'text').toLowerCase();
              if (t === 'hidden' || t === 'checkbox' || t === 'radio') continue;
              return 1;
            }
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * 검색 폼 채우기: 출발지/도착지/출발일/귀국일/탑승인원/좌석등급/편도·왕복.
     * 입력칸을 찾지 못하면 filled 목록에 남기지 않습니다(Kotlin 이 search_form_not_filled 로 보고).
     */
    private val KAL_SEARCH_FORM_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function low(s) { return String(s == null ? '' : s).toLowerCase(); }
            function setVal(el, v) {
              if (!el || v === undefined || v === null) return false;
              var s = String(v);
              try {
                var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(el, s); else el.value = s;
              } catch (e) { try { el.value = s; } catch (e2) {} }
              try { if (String(el.value) !== s && el.setAttribute) el.setAttribute('value', s); } catch (e3) {}
              try {
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                el.dispatchEvent(new Event('blur', { bubbles: true }));
              } catch (e4) {}
              return true;
            }
            function metaOf(el) {
              return low([
                el.getAttribute ? (el.getAttribute('name') || '') : '',
                el.getAttribute ? (el.getAttribute('id') || '') : '',
                el.getAttribute ? (el.getAttribute('placeholder') || '') : '',
                el.getAttribute ? (el.getAttribute('aria-label') || '') : '',
                el.getAttribute ? (el.getAttribute('title') || '') : '',
                el.getAttribute ? (el.getAttribute('autocomplete') || '') : '',
                el.getAttribute ? (el.getAttribute('data-name') || '') : ''
              ].join(' '));
            }
            var origin = __ORIGIN__, dest = __DEST__, trip = __TRIP__, dep = __DEPDATE__, ret = __RETDATE__, cabin = __CABIN__;
            var adults = __ADULTS__, children = __CHILDREN__, infants = __INFANTS__;
            var out = { ok: true, origin_input: false, destination_input: false, depart_input: false, return_input: false,
              cabin: false, passengers: false, filled: [], missing: [], trips: {}, readonly_depart: false, fields: [] };
            var inputs = [];
            try { inputs = document.querySelectorAll('input'); } catch (e) {}
            for (var fi = 0; fi < inputs.length && out.fields.length < 20; fi++) {
              out.fields.push({ type: low(inputs[fi].getAttribute ? inputs[fi].getAttribute('type') : ''),
                name: inputs[fi].getAttribute ? (inputs[fi].getAttribute('name') || '') : '',
                id: inputs[fi].getAttribute ? (inputs[fi].getAttribute('id') || '') : '',
                ph: inputs[fi].getAttribute ? (inputs[fi].getAttribute('placeholder') || '') : '',
                aria: inputs[fi].getAttribute ? (inputs[fi].getAttribute('aria-label') || '') : '' });
            }
            var used = [];
            function pick(re) {
              for (var i = 0; i < inputs.length; i++) {
                if (used.indexOf(i) >= 0) continue;
                var el = inputs[i];
                var type = low(el.getAttribute ? el.getAttribute('type') : '');
                if (type === 'hidden' || type === 'checkbox' || type === 'radio' || type === 'password' || type === 'submit' || type === 'button') continue;
                var m = metaOf(el);
                if (re.test(m)) { used.push(i); return el; }
              }
              return null;
            }
            var oEl = pick(/출발지|출발\s*공항|origin|departure|from|출발/);
            if (oEl && setVal(oEl, origin)) { out.origin_input = true; out.filled.push('origin'); } else out.missing.push('origin');
            var dEl = pick(/도착지|도착\s*공항|destination|arrival|^to\b|to\s|도착/);
            if (dEl && setVal(dEl, dest)) { out.destination_input = true; out.filled.push('destination'); } else out.missing.push('destination');
            var isDateType = function (el) { return el && low(el.getAttribute ? el.getAttribute('type') : '') === 'date'; };
            var depEl = pick(/가는\s*날|출발일|depart\s*date|departure\s*date|start\s*date|여행\s*시작|departDate/);
            if (depEl && setVal(depEl, dep)) {
              out.depart_input = true; out.filled.push('depart_date');
              out.readonly_depart = !!(depEl.getAttribute && depEl.getAttribute('readonly') !== null);
            } else out.missing.push('depart_date');
            if (ret) {
              var retEl = pick(/오는\s*날|귀국일|return\s*date|end\s*date|returnDate/);
              if (retEl && setVal(retEl, ret)) { out.return_input = true; out.filled.push('return_date'); } else out.missing.push('return_date');
            }
            // 좌석 등급: 버튼/라디오/탭 글자로 고르기
            var cabinWant = cabin === 'FIRST' ? /^(일등석|일등|First)(\s*클래스)?$/i : (cabin === 'PRESTIGE' ? /^(프레스티지|비즈니스|Prestige|Business)(\s*클래스)?$/i : /^(이코노미|일반석|Economy)(\s*클래스)?$/i);
            var clickables = [];
            try { clickables = document.querySelectorAll('button, a, [role="button"], [role="radio"], li, label, span'); } catch (e2) {}
            var lim = clickables.length < 4000 ? clickables.length : 4000;
            for (var c = 0; c < lim && !out.cabin; c++) {
              var ce = clickables[c];
              var ct = norm(ce.innerText || ce.textContent || '');
              if (!ct || ct.length > 16) continue;
              // v2.18: 숨은 좌석등급 모달(#seatModal) 안의 라디오 라벨을 '등급 선택'으로 오인해 누르지 않도록,
              //   실제 버튼 계열(BUTTON/A/role=button/role=radio)만 누릅니다. 실페이지 등급은 모달 단계에서 고릅니다.
              var ctag = String(ce.tagName || '').toUpperCase();
              var crole = ce.getAttribute ? String(ce.getAttribute('role') || '') : '';
              if (!(ctag === 'BUTTON' || ctag === 'A' || crole === 'button' || crole === 'radio')) continue;
              if (cabinWant.test(ct)) { try { ce.click(); out.cabin = true; out.filled.push('cabin:' + ct); } catch (e3) {} }
            }
            if (!out.cabin) out.missing.push('cabin');
            // 편도/왕복
            var tripWant = trip === 'RT' ? /^(왕복|Round\s*trip|Round-trip)$/i : /^(편도|One\s*way|One-way)$/i;
            for (var t2 = 0; t2 < lim; t2++) {
              var te = clickables[t2];
              var tt = norm(te.innerText || te.textContent || '');
              if (tt && tt.length <= 14 && tripWant.test(tt)) { try { te.click(); out.trips.clicked = tt; break; } catch (e4) {} }
            }
            // 탑승 인원(어른) 입력/선택
            var selects = [];
            try { selects = document.querySelectorAll('select'); } catch (e5) {}
            for (var s = 0; s < selects.length && !out.passengers; s++) {
              var sm = metaOf(selects[s]);
              if (/adult|어른|성인|인원|passenger/.test(sm)) { try { out.passengers = true; out.filled.push('adults_select'); } catch (e6) {} }
            }
            if (!out.passengers) {
              var pEl = pick(/adult|어른|성인|인원|passenger|탑승자/);
              if (pEl && setVal(pEl, adults)) { out.passengers = true; out.filled.push('adults'); }
            }
            out.values = { origin: origin, destination: dest, depart: dep, return: ret, trip: trip, cabin: cabin, adults: adults, children: children, infants: infants };
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), origin_input: false, destination_input: false, depart_input: false, missing: ['eval_error'] }); }
        })()
    """.trimIndent()


    /** v2.17 자동 재로그인 폼 채우기·제출(보안문자·추가 인증 시 중단) */
    private val KAL_AUTO_LOGIN_JS = """
        (function () {
          try {
            var id = __ID__, pw = __PW__;
            var out = { ok: true, step: 'auto_login', submitted: false, reason: '' };
            var body = String(document.body ? (document.body.innerText || '') : '');
            if (/보안문자|자동입력\s*방지|captcha|추가\s*인증|본인\s*인증/i.test(body)) {
              out.reason = 'extra_auth'; return JSON.stringify(out);
            }
            function setVal(el, v) {
              try {
                var proto = (typeof HTMLInputElement !== 'undefined') ? HTMLInputElement.prototype : null;
                var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(el, v); else el.value = v;
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                return true;
              } catch (e) { return false; }
            }
            var ins = document.querySelectorAll('input');
            var idEl = null, pwEl = null;
            for (var i = 0; i < ins.length; i++) {
              var el = ins[i];
              var type = String((el.getAttribute && el.getAttribute('type')) || 'text').toLowerCase();
              var meta = String([el.getAttribute ? (el.getAttribute('id') || '') : '',
                el.getAttribute ? (el.getAttribute('name') || '') : '',
                el.getAttribute ? (el.getAttribute('placeholder') || '') : '',
                el.getAttribute ? (el.getAttribute('aria-label') || '') : '',
                el.getAttribute ? (el.getAttribute('autocomplete') || '') : ''].join(' ')).toLowerCase();
              if (type === 'password') { if (!pwEl) pwEl = el; continue; }
              if (type === 'hidden' || type === 'checkbox' || type === 'radio' || type === 'submit' || type === 'button') continue;
              if (!idEl && /id|user|member|skypass|회원|아이디|이메일|email/.test(meta)) idEl = el;
            }
            if (!idEl || !pwEl) { out.reason = 'no_form'; return JSON.stringify(out); }
            if (!setVal(idEl, id) || !setVal(pwEl, pw)) { out.reason = 'fill_failed'; return JSON.stringify(out); }
            var els = document.querySelectorAll('button, a, [role="button"], input[type="submit"]');
            for (var k = 0; k < els.length; k++) {
              var t = String(els[k].innerText || els[k].textContent || els[k].value || '').replace(/\s+/g, ' ').trim();
              if (/^(로그인|Login|Sign\s*in)$/i.test(t)) {
                try { els[k].click(); out.submitted = true; } catch (e2) { out.reason = 'click_failed'; }
                break;
              }
            }
            if (!out.submitted && pwEl.form) {
              try { pwEl.form.requestSubmit ? pwEl.form.requestSubmit() : pwEl.form.submit(); out.submitted = true; }
              catch (e3) { out.reason = 'submit_failed'; }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'auto_login', submitted: false, reason: 'eval_error' }); }
        })()
    """.trimIndent()

    /** v2.16 편도/왕복 라디오 클릭(실측 id: rdo-bookingType-ow/rt/mt) */
    private val KAL_TRIP_JS = """
        (function () {
          try {
            var trip = __TRIP__;
            var id = trip === 'RT' ? 'rdo-bookingType-rt' : 'rdo-bookingType-ow';
            var el = null;
            try { el = document.getElementById ? document.getElementById(id) : null; } catch (e0) {}
            if (!el) { try { el = document.querySelector('#' + id); } catch (e0b) {} }
            var out = { ok: true, step: 'trip', trip: trip, clicked: false, id: id };
            if (el) {
              var lab = null;
              try { lab = document.querySelector('label[for="' + id + '"]'); } catch (e) {}
              try { (lab || el).click(); out.clicked = true; } catch (e2) {}
              out.checked = !!el.checked;
              return JSON.stringify(out);
            }
            var want = trip === 'RT' ? /^(왕복|Round\s*trip)$/i : /^(편도|One\s*way)$/i;
            var all = document.querySelectorAll('button, a, [role="button"], label, span');
            for (var i = 0; i < all.length; i++) {
              var t = String(all[i].innerText || all[i].textContent || '').replace(/\s+/g, ' ').trim();
              if (t && t.length <= 14 && want.test(t)) { try { all[i].click(); out.clicked = true; } catch (e3) {} break; }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'trip', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 출발지/도착지/가는 날/오는 날/좌석 등급 버튼 열기 */
    private val KAL_OPEN_FIELD_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function dq(sel) { return dqIn(document.body || document.documentElement || document, sel); }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function hostText(el) {
              var r = null;
              try { r = el.getRootNode ? el.getRootNode() : null; } catch (e) {}
              var h = r && r.host ? r.host : null;
              if (!h) return '';
              var t = '';
              try { t = norm(h.innerText || h.textContent || ''); } catch (e2) {}
              return t;
            }
            function usable(el) {
              if (!el) return false;
              if (el.disabled) return false;
              var a = el.getAttribute ? el.getAttribute('aria-disabled') : null;
              if (a === 'true') return false;
              return true;
            }
            // v2.20: 사람이 누르는 것과 같은 순서(포인터·마우스·click)로 이벤트를 보냅니다.
            //   모바일 Angular 래퍼(ke-kds-*)가 pointerdown/mousedown 에 반응하는 경우를 위해 함께 보냅니다.
            function fire(el, type) {
              try {
                var Ctor = null;
                if (type.indexOf('pointer') === 0 && typeof PointerEvent !== 'undefined') Ctor = PointerEvent;
                else if (typeof MouseEvent !== 'undefined') Ctor = MouseEvent;
                if (Ctor) el.dispatchEvent(new Ctor(type, { bubbles: true, cancelable: true, composed: true }));
                else el.dispatchEvent(new Event(type, { bubbles: true, cancelable: true }));
              } catch (e) { try { el.dispatchEvent(new Event(type, { bubbles: true, cancelable: true })); } catch (e2) {} }
            }
            function humanClick(el) {
              try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center' }); } catch (eS) {}
              try { if (el.focus) el.focus(); } catch (eF) {}
              fire(el, 'pointerdown'); fire(el, 'mousedown');
              try { el.click(); } catch (eC) {}
              fire(el, 'pointerup'); fire(el, 'mouseup');
            }
            // v2.18 실측: 대한항공 예매 검색 폼(booking/search)은 KDS 웹컴포넌트 + shadow DOM 구조입니다.
            //   출발지  kds-fromto → kds-fromto_1(shadow) → button.ui-fromto__button.-order1  "출발지 SEL 서울/모든 공항"
            //   도착지  같은 shadow 안 두 번째 button.ui-fromto__button.-order3  "To 도착지"
            //   가는 날  kds-dateinput → kds-dateinput_1(shadow) → button.ui-booking-tool__button "출발일 가는 날"
            //   오는 날  같은 shadow 안 return 버튼
            //   탑승객  kds-passenger → shadow → button.ui-booking-tool__button "성인 1 명 소아 0 명 유아 0 명"
            //   좌석 등급 kds-class → shadow → button.ui-booking-tool__button.-selected
            // v2.20: 모바일 실측(2027-01-01 Z폴드8)에서는 kds-fromto_1 등이 hydrate 되기 전이라 그림자 버튼이 없습니다.
            //   그래서 후보를 순서대로(그림자 버튼 → 모바일 컴포넌트 행 → 호스트 행 → 글자 폴백) 하나씩 눌러 보고
            //   Kotlin 이 '__TRY__' 인덱스를 올려가며 모달이 열릴 때까지 시도합니다.
            var field = __FIELD__;
            var tryIdx = parseInt('__TRY__', 10);
            if (isNaN(tryIdx) || tryIdx < 0) tryIdx = 0;
            var out = { ok: true, step: 'open_field', field: field, clicked: false, label: '', via: '', try_index: tryIdx, total: 0 };
            var cands = [];
            function addCand(el, label, via) {
              if (!el) return;
              for (var d = 0; d < cands.length; d++) { if (cands[d].el === el) return; }
              cands.push({ el: el, label: label || '', via: via });
            }
            var i;
            if (field === 'origin' || field === 'destination') {
              var ft = dq('button.ui-fromto__button');
              for (i = 0; i < ft.length; i++) {
                if (!usable(ft[i])) continue;
                var tx = norm(vtext(ft[i]) || hostText(ft[i]));
                var cls = ' ' + String(ft[i].className || '') + ' ';
                if (field === 'origin' && (/^출발지/.test(tx) || cls.indexOf(' -order1 ') >= 0) && !/^To\b/.test(tx)) {
                  addCand(ft[i], tx, 'kds_fromto');
                }
                if (field === 'destination' && (/^To\b/.test(tx) || /도착지/.test(tx) || cls.indexOf(' -order3 ') >= 0)) {
                  addCand(ft[i], tx, 'kds_fromto');
                }
              }
            } else if (field === 'depart' || field === 'return') {
              var btns = dq('button.ui-booking-tool__button');
              for (i = 0; i < btns.length; i++) {
                if (!usable(btns[i])) continue;
                var ht = hostText(btns[i]);
                var bt = norm(vtext(btns[i]));
                var inDate = /출발일|가는\s*날|오는\s*날/.test(ht) && !/탑승객|성인\s*\d|좌석\s*등급/.test(ht);
                if (!inDate) continue;
                if (field === 'depart' && (/출발일/.test(bt) || /가는\s*날/.test(bt))) addCand(btns[i], bt, 'kds_dateinput');
                if (field === 'return' && (/오는\s*날|귀국/.test(bt)) && !/출발일|가는\s*날/.test(bt)) addCand(btns[i], bt, 'kds_dateinput');
              }
              if (!cands.length && field === 'depart') {
                var dis = dq('kds-dateinput');
                for (i = 0; i < dis.length; i++) {
                  var db = dqIn(dis[i], 'button.ui-booking-tool__button');
                  if (db.length && usable(db[0])) { addCand(db[0], norm(vtext(db[0])) || '가는 날', 'kds_dateinput'); break; }
                }
              }
              if (!cands.length && field === 'return') {
                var dis2 = dq('kds-dateinput');
                for (i = 0; i < dis2.length; i++) {
                  var rb = dqIn(dis2[i], 'button.ui-booking-tool__button');
                  if (rb.length > 1 && usable(rb[1])) { addCand(rb[1], norm(vtext(rb[1])) || '오는 날', 'kds_dateinput'); break; }
                }
              }
            } else if (field === 'cabin') {
              var ch = dq('kds-class');
              for (i = 0; i < ch.length; i++) {
                var cb = dqIn(ch[i], 'button.ui-booking-tool__button');
                if (cb.length && usable(cb[0])) {
                  var cl = norm(vtext(cb[0])) || hostText(cb[0]) || '좌석 등급';
                  addCand(cb[0], cl.slice(0, 40), 'kds_class');
                  break;
                }
              }
            } else if (field === 'passenger') {
              var ph = dq('kds-passenger');
              for (i = 0; i < ph.length; i++) {
                var pb = dqIn(ph[i], 'button.ui-booking-tool__button');
                if (pb.length && usable(pb[0])) {
                  addCand(pb[0], norm(vtext(pb[0])).slice(0, 40), 'kds_passenger');
                  break;
                }
              }
            }
            // v2.19 실측(모바일 레이아웃 Z폴드8): 모바일 예매 폼은
            //   <div class="booking-gate__tool-basic -date / -passenger / -class"> 와
            //   <ke-kds-airport-selector class="booking-gate__tool-basic -fromto"> 로 그려지고,
            //   안쪽 kds-*_1 컴포넌트가 아직 hydrate 되지 않아 그림자 버튼(ui-fromto__button·
            //   ui-booking-tool__button)이 아예 없는 상태가 있습니다(실측 스냅샷: kds-fromto_1 등 cls 없음).
            //   → 그림자 버튼이 없으면 필드 행(컨테이너)을 직접 누릅니다. 이벤트가 버블링돼
            //     상위(ke-kds-airport-selector·kds-dateinput·.booking-gate__tool-basic)의 클릭 처리기가 받습니다.
            //   이미 모달(kds-dialog_1[is-open=true] 또는 크기가 있는 대화상자)이 열려 있으면 그대로 씁니다.
            if (field === 'origin' || field === 'destination' || field === 'depart' || field === 'return' ||
                field === 'cabin' || field === 'passenger') {
              function hasCls(el, c) { return (' ' + String((el && el.className) || '') + ' ').indexOf(' ' + c + ' ') >= 0; }
              function withCls(list, c) {
                var r = [];
                for (var w = 0; w < list.length; w++) { if (hasCls(list[w], c)) r.push(list[w]); }
                return r;
              }
              function scopeOf(f) {
                var id = (f === 'origin' || f === 'destination') ? 'airportModal'
                  : (f === 'cabin' ? 'seatModal' : (f === 'passenger' ? 'passengerModal' : 'quickCalendarModal'));
                var sc = null;
                try { sc = document.getElementById ? document.getElementById(id) : null; } catch (eS1) {}
                if (!sc) { try { sc = document.querySelector('#' + id); } catch (eS2) {} }
                return sc;
              }
              function dialogOpenIn(scopeEl) {
                var ds = scopeEl ? dqIn(scopeEl, 'kds-dialog_1') : dq('kds-dialog_1');
                for (var d = 0; d < ds.length; d++) {
                  var de = ds[d];
                  try {
                    var io = de.getAttribute ? String(de.getAttribute('is-open')) : '';
                    if (io === 'true') return true;
                    var rr = de.getBoundingClientRect ? de.getBoundingClientRect() : null;
                    if (rr && rr.width > 40 && rr.height > 40) return true;
                  } catch (e2) {}
                }
                return false;
              }
              var scopeEl = scopeOf(field);
              // v2.20: 날짜 달력은 모바일에서 -is-visible 로 늘 배치되어 있어 열림 판정에서 뺍니다(그냥 달력 셀을 누릅니다).
              if (field !== 'depart' && field !== 'return' && dialogOpenIn(scopeEl)) {
                out.clicked = true; out.via = 'mobile_dialog_open'; out.label = 'open'; out.total = cands.length;
                return JSON.stringify(out);
              }
              var mFromto = dq('kds-fromto_1').concat(dq('kds-fromto'), withCls(dq('.booking-gate__tool-basic'), '-fromto'), dq('ke-kds-airport-selector'));
              var mDate = dq('kds-dateinput_1').concat(dq('kds-dateinput'), withCls(dq('.booking-gate__tool-basic'), '-date'));
              var mClass = dq('kds-class_1').concat(dq('kds-class'), withCls(dq('.booking-gate__tool-basic'), '-class'));
              var mPass = dq('kds-passenger_1').concat(dq('kds-passenger'), withCls(dq('.booking-gate__tool-basic'), '-passenger'));
              var mPicks = [];
              if (field === 'origin' || field === 'destination') mPicks = mFromto;
              else if (field === 'depart' || field === 'return') mPicks = mDate;
              else if (field === 'cabin') mPicks = mClass;
              else if (field === 'passenger') mPicks = mPass;
              for (var mp = 0; mp < mPicks.length; mp++) {
                var mel = mPicks[mp];
                var mlabel = '';
                try { mlabel = norm(vtext(mel)); } catch (e4) {}
                if (!mlabel && mel.getAttribute) { try { mlabel = norm(mel.getAttribute('aria-label') || ''); } catch (e5) {} }
                if (!mlabel && mel.textContent) mlabel = norm(mel.textContent);
                addCand(mel, (mlabel || '').slice(0, 60), 'mobile_' + field);
              }
            }
            // 폴백(구조가 다를 때): 글자·title·aria 로 버튼 찾기
            var pats = {
              origin: [/^출발지/, /출발지\s*선택/, /출발\s*공항/, /출발\s*도시/, /From/i],
              destination: [/^도착지/, /도착지\s*선택/, /도착\s*공항/, /도착지\s*도시/, /To/i],
              depart: [/가는\s*날/, /출발일/, /Depart/i],
              return: [/오는\s*날/, /귀국일/, /Return/i],
              cabin: [/좌석\s*등급/, /모든\s*클래스/, /클래스\s*선택/, /Cabin/i]
            };
            var list = pats[field] || [];
            var els = document.querySelectorAll('button, a, [role="button"], [tabindex]');
            var best = null; var bestLen = 9999; var bestHay = '';
            for (var i2 = 0; i2 < els.length; i2++) {
              var el = els[i2];
              var t = norm(el.innerText || el.textContent || '');
              if (el.getAttribute && (el.getAttribute('aria-hidden') === 'true' || el.getAttribute('aria-disabled') === 'true' || el.disabled)) continue;
              var aria = norm(el.getAttribute ? (el.getAttribute('aria-label') || '') : '');
              var title = norm(el.getAttribute ? (el.getAttribute('title') || '') : '');
              var hay = t + ' ' + aria + ' ' + title;
              if (!hay || hay.length > 80) continue;
              for (var p = 0; p < list.length; p++) {
                if (list[p].test(hay) && hay.length < bestLen) { best = el; bestLen = hay.length; bestHay = hay; break; }
              }
            }
            if (best) addCand(best, bestHay.slice(0, 60), 'legacy');
            out.total = cands.length;
            if (!cands.length || tryIdx >= cands.length) return JSON.stringify(out);
            var pick = cands[tryIdx];
            out.via = pick.via;
            out.label = (pick.label || field).slice(0, 60);
            try { humanClick(pick.el); out.clicked = true; } catch (e) {}
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'open_field', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 공항 모달: type=검색칸 입력, pick=목록에서 코드/도시명 클릭 */
    private val KAL_PICK_AIRPORT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측(공항 검색 모달 #airportModal):
            //   kds-autocomplete → kds-autocomplete_1(shadow) → input.ui-form-field__item-element(role=combobox, placeholder="도시, 공항")
            //   결과: 같은 shadow 안 ul.ui-autocomplete__list > li.ui-autocomplete__list-item[role="option"]  "서울/김포, 대한민국 GMP"
            // v2.20 실측(모바일 Z폴드8): 모달을 열어도 kds-autocomplete_1 이 아직 hydrate 되지 않으면 입력칸이 없습니다.
            //   → 모달(#airportModal) 안쪽을 shadow 경계까지 훑어 입력칸을 찾고, 없으면 문서 전체(깊은 탐색)에서 찾습니다.
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function setInput(el, s) {
              try {
                var proto = (typeof HTMLInputElement !== 'undefined') ? HTMLInputElement.prototype : null;
                var desc = proto && Object.getOwnPropertyDescriptor ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
                if (desc && desc.set) desc.set.call(el, s); else el.value = s;
              } catch (e) { try { el.value = s; } catch (e2) {} }
              try { if (String(el.value) !== s && el.setAttribute) el.setAttribute('value', s); } catch (e5) {}
              try {
                var Ev = (typeof InputEvent !== 'undefined') ? InputEvent : Event;
                el.dispatchEvent(new Ev('input', { bubbles: true, composed: true, data: s, inputType: 'insertText' }));
              } catch (eI) { try { el.dispatchEvent(new Event('input', { bubbles: true })); } catch (eI2) {} }
              try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e3) {}
              try { el.dispatchEvent(new Event('keyup', { bubbles: true })); } catch (e4) {}
              return true;
            }
            function typeInto(el, s) {
              try { if (el.focus) el.focus(); } catch (e0) {}
              try { el.dispatchEvent(new Event('focusin', { bubbles: true })); } catch (e1) {}
              try { if (String(el.value || '') !== '') setInput(el, ''); } catch (e2) {}
              setInput(el, s);
              try {
                var last = String(s).slice(-1);
                if (typeof KeyboardEvent !== 'undefined') {
                  el.dispatchEvent(new KeyboardEvent('keydown', { key: last, bubbles: true, cancelable: true }));
                  el.dispatchEvent(new KeyboardEvent('keyup', { key: last, bubbles: true, cancelable: true }));
                }
              } catch (e3) {}
              return true;
            }
            function humanClick(el) {
              try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center' }); } catch (eS) {}
              try { if (el.focus) el.focus(); } catch (eF) {}
              try {
                var PC = (typeof PointerEvent !== 'undefined') ? PointerEvent : null;
                if (PC) el.dispatchEvent(new PC('pointerdown', { bubbles: true, cancelable: true, composed: true }));
                else if (typeof MouseEvent !== 'undefined') el.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
              } catch (eP) {}
              try { el.click(); } catch (eC) {}
              try {
                if (typeof MouseEvent !== 'undefined') el.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
              } catch (eU) {}
            }
            function isTextInput(el) {
              var t = String((el.getAttribute && el.getAttribute('type')) || 'text').toLowerCase();
              if (t === 'hidden' || t === 'radio' || t === 'checkbox' || t === 'password' || t === 'button' || t === 'submit') return false;
              return true;
            }
            function looksVisible(el) {
              try {
                var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                if (r && r.width < 2 && r.height < 2) return false;
                var st = window.getComputedStyle ? window.getComputedStyle(el) : null;
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
              } catch (e) {}
              return true;
            }
            var code = __CODE__, cities = __CITIES__, mode = __MODE__;
            var out = { ok: true, step: 'pick_airport', mode: mode, code: code, clicked: false, typed: false, label: '', via: '', scope: '' };
            var root = document.documentElement || document.body || document;
            var modal = null;
            try { modal = document.querySelector('#airportModal'); } catch (e0) {}
            if (!modal) { try { modal = document.querySelector('ke-kds-common-airport-layer'); } catch (e0b) {} }
            if (modal) out.scope = 'airportModal';
            if (mode === 'type') {
              var target = null;
              var scopes = [];
              if (modal) scopes.push(modal);
              scopes.push(root);
              for (var si = 0; si < scopes.length && !target; si++) {
                var ins = dqIn(scopes[si], 'input');
                var fallback = null;
                for (var i = 0; i < ins.length; i++) {
                  var el = ins[i];
                  if (!isTextInput(el)) continue;
                  var role = String((el.getAttribute && el.getAttribute('role')) || '').toLowerCase();
                  var meta = norm([(el.getAttribute && el.getAttribute('placeholder')) || '', (el.getAttribute && el.getAttribute('aria-label')) || '',
                    (el.getAttribute && el.getAttribute('class')) || '', role].join(' '));
                  var nameHit = (role === 'combobox') || /ui-form-field__item-element|도시|공항|검색|Search/i.test(meta);
                  if (nameHit) {
                    if (looksVisible(el)) { target = el; out.via = (si === 0) ? 'kds_autocomplete' : 'doc_autocomplete'; out.label = meta.slice(0, 60); break; }
                  } else if (!fallback && looksVisible(el)) {
                    fallback = el;
                  }
                }
                if (!target && fallback) { target = fallback; out.via = (si === 0) ? 'modal_input' : 'doc_input'; out.label = 'input'; }
              }
              if (target) {
                try { typeInto(target, code); } catch (eT) { return JSON.stringify({ ok: false, step: 'pick_airport', mode: mode, typed: false, clicked: false, error: String(eT) }); }
                out.typed = true;
                return JSON.stringify(out);
              }
              // 아주 오래된 폴백: light DOM 의 검색 input (모달 id 가 없을 때)
              var light = document.querySelectorAll('input');
              for (var j = 0; j < light.length; j++) {
                var le = light[j];
                if (!isTextInput(le)) continue;
                var lmeta = norm([(le.getAttribute && le.getAttribute('placeholder')) || '', (le.getAttribute && le.getAttribute('aria-label')) || '',
                  (le.getAttribute && le.getAttribute('title')) || ''].join(' '));
                if (!/검색|출발지|도착지|도시|공항|Search/i.test(lmeta) && light.length > 3) continue;
                typeInto(le, code);
                out.typed = true; out.label = lmeta.slice(0, 60); out.via = 'light_input';
                return JSON.stringify(out);
              }
              return JSON.stringify(out);
            }
            var codeRe = new RegExp('(^|[^A-Z])' + String(code).toUpperCase() + '([^A-Z]|$)');
            function scoreOf(t) {
              if (!t || t.length > 90) return -1;
              if (codeRe.test(String(t).toUpperCase())) return 2;
              for (var c = 0; c < cities.length; c++) { if (cities[c] && t.indexOf(cities[c]) >= 0) return 1; }
              return -1;
            }
            var scopes2 = [];
            if (modal) scopes2.push(modal);
            scopes2.push(root);
            var best = null; var bestScore = -1; var bestLen = 9999; var bestVia = '';
            // 1) 자동완성 목록 항목([role=option]·ui-autocomplete__list-item)
            for (var s2 = 0; s2 < scopes2.length && !best; s2++) {
              var pool = dqIn(scopes2[s2], '[role="option"], .ui-autocomplete__list-item, li.ui-autocomplete__list-item');
              for (var k = 0; k < pool.length; k++) {
                var t = norm(pool[k].innerText || pool[k].textContent || vtext(pool[k]));
                var sc = scoreOf(t);
                if (sc < 0) continue;
                if (sc > bestScore || (sc === bestScore && t.length < bestLen)) { best = pool[k]; bestScore = sc; bestLen = t.length; bestVia = 'kds_autocomplete'; out.label = t.slice(0, 60); }
              }
            }
            // 2) 폴백: 모달 안의 버튼·링크·li 글자에서 코드/도시명 찾기
            if (!best) {
              for (var s3 = 0; s3 < scopes2.length && !best; s3++) {
                var els2 = dqIn(scopes2[s3], 'button, a, [role="button"], [role="option"], li');
                bestScore = -1;
                for (var k2 = 0; k2 < els2.length; k2++) {
                  var t2 = norm(els2[k2].innerText || els2[k2].textContent || '');
                  var sc2 = scoreOf(t2);
                  if (sc2 < 0) continue;
                  if (sc2 > bestScore || (sc2 === bestScore && best && t2.length < bestLen)) {
                    best = els2[k2]; bestScore = sc2; bestLen = t2.length; bestVia = 'option_text'; out.label = t2.slice(0, 60);
                  }
                }
                if (best) break;
              }
            }
            if (best) {
              try { humanClick(best); out.clicked = true; out.via = bestVia; } catch (e2) {}
              return JSON.stringify(out);
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'pick_airport', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 달력 모달에서 목표 날짜 셀 클릭(ui-datepicker__td -available) */
    private val KAL_PICK_DATE_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측(달력 #quickCalendarModal): 두 달씩 렌더링됩니다.
            //   div.ui-datepicker__calendar (월 블록) > span.ui-datepicker__calendar-month-text "2027년 1월"
            //   td.ui-datepicker__td.-available > span.ui-datepicker__td-date "14"  (셀 자체가 role=button, tabindex=0)
            //   이전/다음은 shadow 버튼 "지난 2달" / "다음 2달" (KAL_DATE_NAV_JS)
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                if (n.getAttribute && (n.getAttribute('aria-hidden') === 'true' || (n.hasAttribute && n.hasAttribute('hidden')))) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            var date = __DATE__;
            var parts = String(date).split('-');
            var y = parseInt(parts[0], 10), m = parseInt(parts[1], 10), d = parseInt(parts[2], 10);
            var out = { ok: true, step: 'pick_date', date: date, clicked: false, need_nav: '', months: [], label: '', via: '' };
            var cal = null;
            try { cal = document.querySelector('#quickCalendarModal'); } catch (e0) {}
            if (!cal) { try { cal = document.querySelector('.ui-datepicker__dialog'); } catch (e0b) {} }
            if (cal) {
              var blocks = [];
              try { blocks = cal.querySelectorAll('div.ui-datepicker__calendar'); } catch (e) {}
              var mon = [];
              for (var b = 0; b < blocks.length; b++) {
                var blk = blocks[b];
                var tds = [];
                try { tds = blk.querySelectorAll('td.ui-datepicker__td'); } catch (e2) {}
                if (!tds.length) continue;
                var mt = blk.querySelector ? blk.querySelector('.ui-datepicker__calendar-month-text') : null;
                var mtxt = norm(mt ? vtext(mt) : (blk.innerText || ''));
                var mm = mtxt.match(/(20\d{2})년\s*(\d{1,2})월/);
                if (!mm) continue;
                mon.push({ blk: blk, y: parseInt(mm[1], 10), m: parseInt(mm[2], 10) });
              }
              if (mon.length) {
                out.via = 'kds_calendar';
                for (var k = 0; k < mon.length; k++) out.months.push(mon[k].y + '-' + mon[k].m);
                var target = null;
                for (var k2 = 0; k2 < mon.length; k2++) { if (mon[k2].y === y && mon[k2].m === m) target = mon[k2]; }
                if (!target) {
                  var firstVal = mon[0].y * 12 + mon[0].m, lastVal = mon[mon.length - 1].y * 12 + mon[mon.length - 1].m, wantVal = y * 12 + m;
                  out.need_nav = wantVal > lastVal ? 'next' : (wantVal < firstVal ? 'prev' : '');
                  return JSON.stringify(out);
                }
                var cells = target.blk.querySelectorAll('td.ui-datepicker__td');
                for (var c = 0; c < cells.length; c++) {
                  var td = cells[c];
                  var numEl = td.querySelector ? td.querySelector('.ui-datepicker__td-date') : null;
                  var dayTxt = norm(numEl ? vtext(numEl) : (td.innerText || td.textContent || ''));
                  var dm = dayTxt.match(/^(\d{1,2})/);
                  if (!dm || parseInt(dm[1], 10) !== d) continue;
                  var cls = ' ' + String(td.className || '') + ' ';
                  if (/disabled|unavailable|-off/i.test(cls) || (td.getAttribute && td.getAttribute('aria-disabled') === 'true')) {
                    out.label = 'unavailable';
                    return JSON.stringify(out);
                  }
                  try { td.click(); out.clicked = true; out.label = norm(td.innerText || td.textContent || '').slice(0, 40); } catch (e3) {}
                  return JSON.stringify(out);
                }
                out.label = 'day_not_found';
                return JSON.stringify(out);
              }
            }
            // 폴백(구조가 다를 때): 본문의 'YYYY년 M월' 글월과 td 셀 글자로 찾기
            var bodyText = norm(document.body ? (document.body.innerText || document.body.textContent) : '');
            var monthRe = /(20\d{2})년\s*(\d{1,2})월/g; var mm2; var seen = {};
            while ((mm2 = monthRe.exec(bodyText)) !== null) {
              var key = mm2[1] + '-' + mm2[2];
              if (!seen[key]) { seen[key] = 1; out.months.push(key); }
            }
            var targetKey = y + '-' + m;
            if (out.months.length > 0 && out.months.indexOf(targetKey) < 0) {
              var first = out.months[0].split('-');
              var firstVal2 = parseInt(first[0], 10) * 12 + parseInt(first[1], 10);
              out.need_nav = (y * 12 + m) > firstVal2 ? 'next' : 'prev';
              return JSON.stringify(out);
            }
            var cells2 = document.querySelectorAll('[class*="ui-datepicker__td"], td, [role="gridcell"], button');
            for (var i = 0; i < cells2.length; i++) {
              var el = cells2[i];
              var cls2 = String(el.className || '');
              if (/disabled|unavailable|-off|past/i.test(cls2)) continue;
              if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue;
              var aria = norm(el.getAttribute ? (el.getAttribute('aria-label') || '') : '');
              var t = norm(el.innerText || el.textContent || '');
              var dayMatch = aria.match(/(\d{1,2})일/) || t.match(/^(\d{1,2})(\s|$)/);
              if (!dayMatch || parseInt(dayMatch[1], 10) !== d) continue;
              if (/선택\s*불가능|unavailable/i.test(aria + ' ' + cls2)) continue;
              if (cls2.indexOf('ui-datepicker') < 0 && !/\d{1,2}일/.test(aria)) continue;
              try { el.click(); out.clicked = true; out.label = (aria || t).slice(0, 60); } catch (e4) {}
              break;
            }
            if (!out.clicked && out.months.length === 0) out.need_nav = '';
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'pick_date', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 달력 다음/이전 달 버튼 */
    private val KAL_DATE_NAV_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측: 달력은 두 달씩 보이고, 이동 버튼은 shadow 안 button.ui-button (글자 "지난 2달" / "다음 2달") 입니다.
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var nav = __NAV__;
            var out = { ok: true, step: 'date_nav', nav: nav, clicked: false, label: '', via: '' };
            var pats = nav === 'next'
              ? [/다음\s*2달/, /다음\s*달/, /다음/, /Next/i]
              : [/지난\s*2달/, /이전\s*달/, /이전/, /Prev/i];
            var cal = null;
            try { cal = document.querySelector('#quickCalendarModal'); } catch (e0) {}
            if (!cal) { try { cal = document.querySelector('.ui-datepicker__dialog'); } catch (e0b) {} }
            if (cal) {
              var pool = dqIn(cal, 'button, [role="button"]');
              for (var i = 0; i < pool.length && !out.clicked; i++) {
                var hay = norm(pool[i].innerText || pool[i].textContent || '') + ' ' +
                  norm(pool[i].getAttribute ? (pool[i].getAttribute('aria-label') || '') : '');
                if (/닫기|키보드|상세\s*안내|가까운\s*날짜|조회/i.test(hay)) continue;
                for (var p = 0; p < pats.length; p++) {
                  if (pats[p].test(hay)) {
                    try { pool[i].click(); out.clicked = true; out.label = hay.slice(0, 40); out.via = 'kds_calendar'; } catch (e) {}
                    break;
                  }
                }
              }
            }
            if (out.clicked) return JSON.stringify(out);
            var els = document.querySelectorAll('button, a, [role="button"]');
            for (var j = 0; j < els.length && !out.clicked; j++) {
              var hay2 = norm((els[j].innerText || els[j].textContent || '') + ' ' +
                (els[j].getAttribute ? (els[j].getAttribute('aria-label') || '') : ''));
              if (!hay2 || hay2.length > 40) continue;
              for (var p2 = 0; p2 < pats.length; p2++) {
                if (pats[p2].test(hay2)) {
                  try { els[j].click(); out.clicked = true; out.label = hay2.slice(0, 40); } catch (e2) {}
                  break;
                }
              }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'date_nav', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 좌석 등급 모달에서 등급 옵션 클릭 */
    private val KAL_PICK_CABIN_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측(좌석 등급 모달 #seatModal): 라디오 input.ui-radio__input + label.ui-radio__label '일반석'/'프레스티지석'/'일등석',
            //   저장 버튼은 button.ui-dialog__button-close "저장 및 닫기".
            // v2.20(모바일): 모바일 모달은 kds-radio-group·kds-switch·kds-button '선택' 구조일 수 있고,
            //   hydrate 전에는 라벨이 없을 수 있어 모달을 shadow 경계까지 훑어(깊은 탐색) 찾습니다.
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function humanClick(el) {
              try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center' }); } catch (eS) {}
              try { if (el.focus) el.focus(); } catch (eF) {}
              try { el.click(); } catch (eC) {}
            }
            var cabin = __CABIN__;
            var want = cabin === 'FIRST' ? /^(일등석|일등|First)(\s*클래스)?$/i
              : (cabin === 'PRESTIGE' ? /^(프레스티지석?|비즈니스|Prestige|Business)(\s*클래스)?$/i
              : /^(일반석|이코노미|Economy|모든\s*클래스)(\s*클래스)?$/i);
            var out = { ok: true, step: 'pick_cabin', cabin: cabin, clicked: false, label: '', saved: false, via: '' };
            var root = document.documentElement || document.body || document;
            var modal = null;
            try { modal = document.querySelector('#seatModal'); } catch (e0) {}
            if (!modal) { try { modal = document.querySelector('#bookingSeatModal'); } catch (e0b) {} }
            if (!modal) {
              try {
                var deepM = dqIn(root, '#seatModal, #bookingSeatModal, .ui-class__dialog');
                if (deepM.length) modal = deepM[0];
              } catch (e0c) {}
            }
            if (modal) {
              var labels = dqIn(modal, 'label.ui-radio__label, label, [role="radio"], li, button, span, kds-radio-group_1');
              for (var i = 0; i < labels.length; i++) {
                var t = norm(vtext(labels[i]) || labels[i].textContent || '');
                if (!t || t.length > 20) continue;
                if (want.test(t)) {
                  try { humanClick(labels[i]); out.clicked = true; out.label = t; out.via = 'kds_seat_modal'; } catch (e) {}
                  break;
                }
              }
              if (!out.clicked) {
                var radios = dqIn(modal, 'input[type="radio"]');
                for (var r = 0; r < radios.length; r++) {
                  var rv = String((radios[r].getAttribute && radios[r].getAttribute('value')) || '');
                  if (/^(ECONOMY|PRESTIGE|FIRST)$/i.test(rv) && rv.toUpperCase() === cabin) {
                    try { humanClick(radios[r]); out.clicked = true; out.label = rv; out.via = 'kds_seat_radio'; } catch (e2) {}
                    break;
                  }
                }
              }
              if (out.clicked) {
                // 등급을 고른 뒤 '저장 및 닫기' / '선택' / '확인' 으로 모달을 닫습니다.
                var saveBtns = dqIn(modal, 'button, [role="button"], kds-button_1 button');
                for (var s = 0; s < saveBtns.length; s++) {
                  var st = norm(vtext(saveBtns[s]) || saveBtns[s].textContent || '') + ' ' +
                    norm(saveBtns[s].getAttribute ? (saveBtns[s].getAttribute('aria-label') || '') : '');
                  if (/저장\s*및\s*닫기|저장|적용|선택\s*완료|선택|확인|Apply|Save|Done/i.test(st) && st.length <= 30) {
                    try { humanClick(saveBtns[s]); out.saved = true; break; } catch (e3) {}
                  }
                }
              }
              return JSON.stringify(out);
            }
            var els = dqIn(root, 'button, a, [role="button"], [role="radio"], li, label, span, div');
            for (var k = 0; k < els.length; k++) {
              var t2 = norm(vtext(els[k]) || els[k].textContent || '');
              if (!t2 || t2.length > 20) continue;
              if (want.test(t2)) {
                try { humanClick(els[k]); out.clicked = true; out.label = t2; } catch (e4) {}
                break;
              }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'pick_cabin', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.16 모달 확인 버튼(있으면) 클릭 */
    private val KAL_CONFIRM_MODAL_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18: 달력 확인 등 모달 안의 확인 버튼. #quickCalendarModal 이 있으면 그 안만 봅니다
            //   (다른 숨은 안내 팝업의 '확인'을 누르지 않게).
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var re = /^(확인|적용|선택\s*완료|선택|완료|OK|Apply|Done|Confirm)$/i;
            var out = { ok: true, step: 'confirm_modal', clicked: false, label: '', via: '' };
            var cal = null;
            try { cal = document.querySelector('#quickCalendarModal'); } catch (e0) {}
            if (cal) {
              // 달력이 닫혀 있으면(-is-visible 없음) 숨은 확인 버튼을 누르지 않습니다.
              var cdlg = cal.querySelector ? cal.querySelector('kds-dialog') : null;
              if (cdlg && !/-is-visible/.test(String(cdlg.className || ''))) return JSON.stringify(out);
            }
            var pool = cal ? dqIn(cal, 'button, a, [role="button"]') : document.querySelectorAll('button, a, [role="button"]');
            for (var i = 0; i < pool.length; i++) {
              var t = norm(pool[i].innerText || pool[i].textContent || '');
              if (!t && pool[i].getAttribute) t = norm(pool[i].getAttribute('aria-label') || '');
              if (!re.test(t)) continue;
              try { pool[i].click(); out.clicked = true; out.label = t; out.via = cal ? 'kds_calendar' : ''; } catch (e) {}
              break;
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'confirm_modal', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** v2.20 모달 열림·준비 상태 확인(모바일 지연 hydrate 포함) */
    private val KAL_MODAL_OPEN_JS = """
        (function () {
          try {
            // v2.20: 모달이 실제로 열렸는지 확인합니다(모바일 kds-dialog_1 이 hydrate 되기 전에도 is-open·크기로 판정).
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var field = __FIELD__;
            var scopeId = (field === 'origin' || field === 'destination') ? 'airportModal'
              : (field === 'cabin' ? 'seatModal' : (field === 'passenger' ? 'passengerModal' : 'quickCalendarModal'));
            var scope = null;
            try { scope = document.getElementById ? document.getElementById(scopeId) : null; } catch (e0) {}
            if (!scope) { try { scope = document.querySelector('#' + scopeId); } catch (e0b) {} }
            var out = { ok: true, step: 'modal_open', field: field, scope: scopeId, found_scope: !!scope,
              open: false, via: '', content_ready: false, hydrated: 0 };
            if (!scope) scope = document.documentElement || document.body || document;
            var d1 = dqIn(scope, 'kds-dialog_1');
            for (var i = 0; i < d1.length; i++) {
              var e = d1[i];
              try {
                var io = e.getAttribute ? String(e.getAttribute('is-open')) : '';
                if (io === 'true') { out.open = true; if (!out.via) out.via = 'is_open_true'; }
              } catch (e1) {}
              try {
                var r = e.getBoundingClientRect ? e.getBoundingClientRect() : null;
                if (r && r.width > 40 && r.height > 40) { out.open = true; if (!out.via) out.via = 'dialog_rect'; }
              } catch (e2) {}
              try { if ((' ' + String(e.className || '') + ' ').indexOf(' hydrated ') >= 0) out.hydrated++; } catch (e3) {}
            }
            if (!out.open) {
              var panels = dqIn(scope, '.ui-dialog__panel, .ui-dialog');
              for (var p = 0; p < panels.length; p++) {
                try {
                  var pr = panels[p].getBoundingClientRect ? panels[p].getBoundingClientRect() : null;
                  if (pr && pr.width > 100 && pr.height > 100) { out.open = true; out.via = 'panel_rect'; break; }
                } catch (e4) {}
              }
            }
            if (field === 'origin' || field === 'destination') {
              var ins = dqIn(scope, 'input');
              for (var k = 0; k < ins.length; k++) {
                var t = String((ins[k].getAttribute && ins[k].getAttribute('type')) || 'text').toLowerCase();
                if (t === 'hidden' || t === 'radio' || t === 'checkbox' || t === 'password' || t === 'button' || t === 'submit') continue;
                out.content_ready = true; break;
              }
            } else if (field === 'cabin') {
              var opts = dqIn(scope, 'label, input[type="radio"], [role="radio"], kds-radio-group_1');
              out.content_ready = opts.length > 0;
            } else if (field === 'depart' || field === 'return') {
              out.content_ready = dqIn(scope, 'td.ui-datepicker__td').length > 0;
            } else {
              out.content_ready = out.open;
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'modal_open', error: String(e), open: false, content_ready: false }); }
        })()
    """.trimIndent()

    /** v2.20 KDS 웹컴포넌트 업그레이드 시도·준비 상태 */
    private val KAL_HYDRATE_KICK_JS = """
        (function () {
          try {
            // v2.20: 모바일 예매 화면의 KDS 웹컴포넌트(kds-fromto_1·kds-dialog_1·kds-autocomplete_1 등)가
            //   hydrate 되지 않은 채로 그려질 때가 있습니다(2027-01-01 Z폴드8 실측: hydrated 요소 3개뿐).
            //   정의가 이미 등록돼 있으면 customElements.upgrade 로 업그레이드를 한 번 시도하고,
            //   준비 상태(그림자 버튼·자동완성 입력칸·hydrated 수)를 돌려줍니다.
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var out = { ok: true, defined: [], upgraded: 0, hydrated: 0, fromto_button: 0, autocomplete_input: 0, mobile: false };
            var ce = null;
            try { if (typeof customElements !== 'undefined') ce = customElements; } catch (e0) {}
            if (!ce) { try { if (window && window.customElements) ce = window.customElements; } catch (e0b) {} }
            var tags = ['kds-fromto_1', 'kds-dialog_1', 'kds-autocomplete_1', 'kds-class_1', 'kds-dateinput_1',
              'kds-passenger_1', 'kds-radio-group_1', 'kds-spin-button_1', 'kds-link_1', 'kds-button_1'];
            if (ce && ce.get) {
              for (var i = 0; i < tags.length; i++) {
                try { if (ce.get(tags[i])) out.defined.push(tags[i]); } catch (e1) {}
              }
            }
            if (ce && ce.upgrade) {
              var roots = [];
              try { roots.push(document.body || document.documentElement); } catch (e2) {}
              var ids = ['airportModal', 'quickCalendarModal', 'seatModal', 'passengerModal'];
              for (var r = 0; r < ids.length; r++) {
                try {
                  var el = document.getElementById ? document.getElementById(ids[r]) : null;
                  if (!el) { try { el = document.querySelector('#' + ids[r]); } catch (eQ) {} }
                  if (el) roots.push(el);
                } catch (e3) {}
              }
              for (var q = 0; q < roots.length; q++) {
                try { ce.upgrade(roots[q]); out.upgraded++; } catch (e4) {}
              }
            }
            var root = document.documentElement || document.body || document;
            out.hydrated = dqIn(root, '.hydrated').length;
            out.fromto_button = dqIn(root, 'button.ui-fromto__button').length;
            out.autocomplete_input = dqIn(root, 'input[role="combobox"], input.ui-form-field__item-element').length;
            out.mobile = dqIn(root, '.booking-gate__tool-basic').length > 0 || dqIn(root, '._mo-hidden').length > 0;
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e) }); }
        })()
    """.trimIndent()

    /**
     * v2.21 데스크톱 UA 예매 화면 hydrate 상태(카운트만, 비밀값 없음).
     *   hydrated           = document.querySelectorAll('[class*="hydrated"]').length (문서 기준)
     *   hydrated_deep      = shadow 경계까지 센 .hydrated 수
     *   fromto_button      = shadow 안 button.ui-fromto__button 수(kds-fromto_1 이 hydrate 되면 2개)
     *   autocomplete_input = input[role="combobox"]·input.ui-form-field__item-element 수
     *   mobile             = .booking-gate__tool-basic·._mo-hidden 존재(모바일 레이아웃 여부)
     *   desktop_ua         = 페이지 navigator.userAgent 가 데스크톱(Windows/X11, Android 아님)인지
     */
    private val KAL_DESKTOP_HYDRATE_JS = """
        (function () {
          try {
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var root = document.documentElement || document.body || document;
            var hydrated = 0;
            try { hydrated = document.querySelectorAll('[class*="hydrated"]').length; } catch (e0) { hydrated = dqIn(root, '.hydrated').length; }
            var ua = '';
            try { if (typeof navigator !== 'undefined' && navigator && navigator.userAgent) ua = String(navigator.userAgent); } catch (e1) {}
            var out = {
              ok: true,
              hydrated: hydrated,
              hydrated_deep: dqIn(root, '.hydrated').length,
              fromto_button: dqIn(root, 'button.ui-fromto__button').length,
              autocomplete_input: dqIn(root, 'input[role="combobox"], input.ui-form-field__item-element').length,
              mobile: dqIn(root, '.booking-gate__tool-basic').length > 0 || dqIn(root, '._mo-hidden').length > 0,
              desktop_ua: ua.indexOf('Windows NT') >= 0 || (ua.indexOf('X11') >= 0 && ua.indexOf('Android') < 0),
              ua_preview: ua.slice(0, 90)
            };
            return JSON.stringify(out);
          } catch (e) {
            return JSON.stringify({ ok: false, error: String(e), hydrated: 0, hydrated_deep: 0, fromto_button: 0,
              autocomplete_input: 0, mobile: false, desktop_ua: false, ua_preview: '' });
          }
        })()
    """.trimIndent()

    /** v2.20 공항 전체 목록(모든 지역 보기) 폴백 */
    private val KAL_AIRPORT_TOTAL_JS = """
        (function () {
          try {
            // v2.20: 공항 자동완성 목록에서 못 골랐을 때의 폴백 — 모달 아래 "모든 지역 보기" → 지역/도시 이름 클릭.
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function humanClick(el) {
              try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center' }); } catch (eS) {}
              try { if (el.focus) el.focus(); } catch (eF) {}
              try { el.click(); } catch (eC) {}
            }
            var mode = __MODE__;
            var names = __NAMES__;
            var out = { ok: true, step: 'airport_total', mode: mode, clicked: false, label: '', via: 'total_airport' };
            var scope = null;
            try { scope = document.querySelector('#airportModal'); } catch (e0) {}
            if (!scope) { try { scope = document.querySelector('ke-kds-common-airport-layer'); } catch (e0b) {} }
            if (!scope) scope = document.documentElement || document.body || document;
            if (mode === 'open') {
              var els = dqIn(scope, 'button, a, [role="button"], span, div');
              var best = null; var bestLen = 9999; var bestT = '';
              for (var i = 0; i < els.length; i++) {
                var t = norm(vtext(els[i]));
                if (!t || t.length > 30) continue;
                if (/^(모든\s*지역\s*보기|대한항공\s*취항지\s*보기|지역과\s*도시\s*선택)$/.test(t) && t.length < bestLen) { best = els[i]; bestLen = t.length; bestT = t; }
              }
              if (best) { humanClick(best); out.clicked = true; out.label = bestT; }
              return JSON.stringify(out);
            }
            var els2 = dqIn(scope, 'button, a, [role="button"], li, span, div, label');
            var pick = null; var pickLen = 9999; var pickT = ''; var pickScore = -1;
            for (var k = 0; k < els2.length; k++) {
              var t2 = norm(vtext(els2[k]));
              if (!t2 || t2.length > 24) continue;
              var sc = -1;
              for (var n = 0; n < names.length; n++) {
                var nm = String(names[n] || '');
                if (!nm) continue;
                if (t2 === nm) { sc = Math.max(sc, 2); }
                else if (t2.indexOf(nm) >= 0) { sc = Math.max(sc, 1); }
              }
              if (sc < 0) continue;
              if (sc > pickScore || (sc === pickScore && t2.length < pickLen)) { pick = els2[k]; pickLen = t2.length; pickT = t2; pickScore = sc; }
            }
            if (pick) { humanClick(pick); out.clicked = true; out.label = pickT; }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'airport_total', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 항공편 목록 카드가 하나라도 있는지 */
    private val KAL_FLIGHT_CARDS_PROBE_JS = """
        (function () {
          try {
            var all = document.querySelectorAll('li, article, tr, div, section');
            var n = all.length < 4000 ? all.length : 4000;
            for (var i = 0; i < n; i++) {
              var t = String(all[i].innerText || all[i].textContent || '');
              if (t.length > 15 && t.length < 2500 && /\bKE\s?\d{2,4}\b/i.test(t) && /([01]?\d|2[0-3]):[0-5]\d/.test(t)) return 1;
            }
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /** 항공편 목록 카드 파싱: 편명·시각·공항·운임·마일리지·잔여석 */
    private val KAL_FLIGHT_LIST_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function toInt(s) { var n = String(s == null ? '' : s).replace(/[^0-9]/g, ''); if (!n) return null; var v = parseInt(n, 10); return isNaN(v) ? null : v; }
            var limit = __LIMIT__;
            var out = { ok: true, count: 0, flights: [], href: String(location.href || ''),
              title: String(document.title || ''), warning: '' };
            var all = [];
            try { all = document.querySelectorAll('li, article, tr, div, section'); } catch (e) {}
            var cards = [];
            for (var i = 0; i < all.length; i++) {
              var el = all[i];
              var t = norm(el.innerText || el.textContent || '');
              if (t.length < 20 || t.length > 2500) continue;
              if (!/\bKE\s?\d{2,4}\b/i.test(t)) continue;
              if (!/([01]?\d|2[0-3]):[0-5]\d/.test(t)) continue;
              cards.push({ el: el, text: t, len: t.length });
            }
            // DOM 순서를 지키면서, 다른 후보에 포함되는 바깥 블록은 버리고 가장 안쪽 카드만 남깁니다.
            var kept = [];
            for (var c = 0; c < cards.length; c++) {
              var entry = cards[c];
              var skip = false; var replaced = false;
              for (var p = 0; p < kept.length; p++) {
                if (kept[p].text.indexOf(entry.text) >= 0) { kept[p] = entry; replaced = true; break; }
                if (entry.text.indexOf(kept[p].text) >= 0) { skip = true; break; }
              }
              if (skip) continue;
              if (!replaced) kept.push(entry);
            }
            var texts = [];
            for (var c2 = 0; c2 < kept.length; c2++) {
              if (texts.indexOf(kept[c2].text) < 0) texts.push(kept[c2].text);
            }
            var EXCLUDE = { KE: 1, KRW: 1, USD: 1, PNR: 1, TAX: 1, VAT: 1, ADT: 1, CHD: 1, INF: 1, ICN: 0 };
            function airportsIn(text) {
              var aps = text.match(/\b[A-Z]{3}\b/g) || [];
              var res = [];
              for (var a = 0; a < aps.length; a++) {
                if (EXCLUDE[aps[a]] === 1) continue;
                if (res.indexOf(aps[a]) < 0) res.push(aps[a]);
              }
              if (res.length < 2) {
                // 공백 없이 붙어 쓰인 화면(예: 09:00ICN11:20NRT) 대비: 3글자 대문자 토큰을 다시 훑습니다.
                var re3 = /[A-Z]{3}/g; var m3;
                while ((m3 = re3.exec(text)) !== null) {
                  var tok = m3[0];
                  if (EXCLUDE[tok] === 1) continue;
                  if (/^(AND|THE|FOR|AIR|FLY|FAR|WAY|ALL|DAY|ONE|TWO|TAX|FEE|TV|APP|REF|NUM|CODE|NO|OK|PDF|BAG|SEAT)$/.test(tok)) continue;
                  if (res.indexOf(tok) < 0) res.push(tok);
                }
              }
              return res;
            }
            function moneyIn(text) {
              var amounts = [];
              var re = /([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,6})\s*원/g;
              var m;
              while ((m = re.exec(text)) !== null && amounts.length < 12) {
                var v = toInt(m[1]);
                if (v !== null && amounts.indexOf(v) < 0) amounts.push(v);
              }
              var re2 = /(?:KRW|₩)\s*([0-9][0-9,]{2,})/g;
              while ((m = re2.exec(text)) !== null && amounts.length < 12) {
                var v2 = toInt(m[1]);
                if (v2 !== null && amounts.indexOf(v2) < 0) amounts.push(v2);
              }
              return amounts;
            }
            function mileageIn(text) {
              var m = text.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,6})\s*(?:마일|Miles?|MILE)/i);
              return m ? toInt(m[1]) : null;
            }
            function afterLabel(text, re) {
              var m = text.match(re);
              if (!m) return null;
              var tail = text.slice(m.index + m[0].length, m.index + m[0].length + 40);
              var n = tail.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,8})\s*원?/);
              return n ? toInt(n[1]) : null;
            }
            var seen = {};
            for (var k = 0; k < texts.length && out.flights.length < limit; k++) {
              var t2 = texts[k];
              var fm = t2.match(/\bKE\s?\d{2,4}\b/i);
              if (!fm) continue;
              var flightNo = fm[0].replace(/\s+/g, '').toUpperCase();
              var times = t2.match(/(?:^|[^0-9])([01]?\d|2[0-3]):[0-5]\d(?!\d)/g) || [];
              for (var ti = 0; ti < times.length; ti++) { var tm2 = times[ti].match(/([01]?\d|2[0-3]):[0-5]\d/); times[ti] = tm2 ? tm2[0] : times[ti]; }
              var aps = airportsIn(t2);
              var amounts = moneyIn(t2);
              var mileage = mileageIn(t2);
              var fare = afterLabel(t2, /(?:총\s*운임|운임\s*합계|총\s*액|Total\s*fare|Fare\s*total)[\s:：]*/i);
              if (fare === null) {
                for (var a = 0; a < amounts.length; a++) {
                  if (amounts[a] >= 10000) { fare = amounts[a]; break; }
                }
              }
              if (fare === null && amounts.length > 0) fare = amounts[0];
              var taxes = afterLabel(t2, /(?:유류\s*할증료|세금|공항세|Tax(?:es)?)[\s:：]*/i);
              var sm = t2.match(/(?:잔여\s*)?(\d{1,2})\s*석\s*(?:남(?:음|아)|있음)?/);
              var soldOut = /매진|만석|잔여석\s*없음|좌석\s*없음|Sold\s*out/i.test(t2);
              var seatsLeft = sm ? toInt(sm[1]) : null;
              if (soldOut) seatsLeft = 0;
              var cm = t2.match(/(이코노미|프레스티지|일등석|비즈니스|Economy|Prestige|First)/i);
              var key = flightNo + '|' + (times[0] || '') + '|' + (fare === null ? '' : fare);
              if (seen[key]) continue;
              seen[key] = 1;
              var item = {
                index: out.flights.length,
                flight_no: flightNo,
                dep_time: times.length > 0 ? times[0] : '',
                arr_time: times.length > 1 ? times[1] : '',
                day_offset: /\+1|다음날/.test(t2) ? 1 : 0,
                origin: aps.length > 0 ? aps[0] : '',
                destination: aps.length > 1 ? aps[1] : '',
                cabin: cm ? cm[1] : '',
                fare: fare === null ? null : fare,
                currency: 'KRW',
                amounts: amounts,
                mileage: mileage === null ? null : mileage,
                taxes: taxes === null ? null : taxes,
                seats_left: seatsLeft === null ? null : seatsLeft,
                sold_out: soldOut,
                seats_text: sm ? norm(sm[0]) : (soldOut ? '매진' : ''),
                snippet: t2.slice(0, 200)
              };
              out.flights.push(item);
            }
            out.count = out.flights.length;
            if (out.count === 0) out.warning = 'list_empty_or_unparsed';
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), count: 0, flights: [], warning: 'eval_error' }); }
        })()
    """.trimIndent()

    /** 항공편 카드 선택: 편명(+출발시각) 이 들어간 가장 작은 카드의 운임/선택 버튼 클릭 */
    private val KAL_SELECT_FLIGHT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var wantFlight = String(__FLIGHT_NO__ || '').replace(/\s+/g, '').toUpperCase();
            var wantTime = String(__DEP_TIME__ || '');
            var wantFare = String(__FARE__ || '');
            var out = { ok: true, clicked: false, label: '', tag: '', found: false,
              flight_no: wantFlight, candidates: [] };
            var all = [];
            try { all = document.querySelectorAll('li, article, tr, div, section'); } catch (e) {}
            var flsSeen = [];
            var best = null;
            for (var i = 0; i < all.length; i++) {
              var el = all[i];
              var t = norm(el.innerText || el.textContent || '');
              if (!t || t.length > 4000) continue;
              var ms = t.match(/\bKE\s?\d{2,4}\b/gi) || [];
              for (var k = 0; k < ms.length; k++) {
                var fn = ms[k].replace(/\s+/g, '').toUpperCase();
                if (flsSeen.indexOf(fn) < 0 && flsSeen.length < 30) flsSeen.push(fn);
              }
              if (!wantFlight) continue;
              if (t.toUpperCase().indexOf(wantFlight) < 0) continue;
              if (wantTime && t.indexOf(wantTime) < 0) continue;
              if (!best || t.length < best.len) best = { el: el, text: t, len: t.length };
            }
            out.candidates = flsSeen;
            if (!best) return JSON.stringify(out);
            out.found = true;
            var btns = [];
            try { btns = best.el.querySelectorAll('button, a, [role="button"], [role="radio"], label, div, span'); } catch (e2) {}
            var avoidRe = /취소|Cancel|로그인|Login|이전|Back|뒤로|약관/;
            var fallbackRe = /선택|Select|예약|운임|Fare|클래스|Class|계속|Continue/;
            var chosen = null;
            var chosenScore = -9999;
            var lim = btns.length < 4000 ? btns.length : 4000;
            for (var b = 0; b < lim; b++) {
              var be = btns[b];
              var bt = norm(be.innerText || be.textContent || '');
              if (!bt || bt.length > 60) continue;
              if (avoidRe.test(bt)) continue;
              var tag = String(be.tagName || '').toUpperCase();
              var score = 0;
              if (wantFare) {
                var wf = wantFare.toUpperCase();
                var up = bt.toUpperCase();
                if (up.indexOf(wf) >= 0) score += 60; else continue;
              } else if (!fallbackRe.test(bt)) continue;
              if (tag === 'BUTTON' || tag === 'A' || tag === 'LABEL') score += 20;
              if (tag === 'DIV' || tag === 'SPAN') score -= 10;
              try { if (be.querySelectorAll && be.querySelectorAll('button, a').length > 0) score -= 15; } catch (e3) {}
              if (bt.length <= 24) score += 5;
              if (score > chosenScore) { chosenScore = score; chosen = { el: be, label: bt, tag: tag }; }
            }
            if (!chosen) return JSON.stringify(out);
            try { chosen.el.scrollIntoView && chosen.el.scrollIntoView({ block: 'center' }); } catch (e4) {}
            try { chosen.el.click(); } catch (e5) {}
            out.clicked = true;
            out.label = chosen.label.slice(0, 40);
            out.tag = chosen.tag;
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), clicked: false }); }
        })()
    """.trimIndent()

    /** 탑승객 입력칸 채우기(성명·생년월일·성별·연락처). 비밀번호·카드 입력칸은 건드리지 않습니다. */
    private val KAL_FILL_PASSENGER_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function low(s) { return String(s == null ? '' : s).toLowerCase(); }
            function setVal(el, v) {
              if (!el || v === undefined || v === null) return false;
              var s = String(v);
              try {
                var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(el, s); else el.value = s;
              } catch (e) { try { el.value = s; } catch (e2) {} }
              try { if (String(el.value) !== s && el.setAttribute) el.setAttribute('value', s); } catch (e3) {}
              try {
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                el.dispatchEvent(new Event('blur', { bubbles: true }));
              } catch (e4) {}
              return true;
            }
            function metaOf(el) {
              var parts = [];
              try {
                parts.push(el.getAttribute('name') || '', el.getAttribute('id') || '',
                  el.getAttribute('placeholder') || '', el.getAttribute('aria-label') || '',
                  el.getAttribute('autocomplete') || '');
                var lbl = el.getAttribute('data-label') || '';
                parts.push(lbl);
              } catch (e) {}
              return low(parts.join(' '));
            }
            var inputs = [];
            try { inputs = document.querySelectorAll('input'); } catch (e) {}
            var radios = [];
            try { radios = document.querySelectorAll('input[type="radio"]'); } catch (e2) {}
            var used = [];
            function pickInput(re) {
              for (var i = 0; i < inputs.length; i++) {
                if (used.indexOf(i) >= 0) continue;
                var el = inputs[i];
                var type = low(el.getAttribute ? el.getAttribute('type') : '');
                if (type === 'hidden' || type === 'checkbox' || type === 'radio' || type === 'password' || type === 'submit' || type === 'button') continue;
                var m = metaOf(el);
                if (re.test(m)) { used.push(i); return el; }
              }
              return null;
            }
            var passengers = __PASSENGERS__;
            var contact = __CONTACT__ || {};
            var out = { ok: true, filled: [], missing: [], passengers: passengers.length };
            for (var pi = 0; pi < passengers.length; pi++) {
              var p = passengers[pi] || {};
              var first = p.first_name || p.given_name || p.givenName || '';
              var last = p.last_name || p.family_name || p.familyName || p.surname || '';
              if (!last && p.english_name) {
                var bits = String(p.english_name).replace(/\s+/g, ' ').trim().split(' ');
                if (bits.length > 1) { last = bits[0]; first = bits.slice(1).join(' '); } else { first = bits[0]; }
              }
              var birth = p.birth_date || p.birthday || p.dob || '';
              var gender = low(p.gender || p.sex || '');
              var phone = p.phone || contact.phone || '';
              var email = p.email || contact.email || '';
              var tag = 'p' + (pi + 1);
              if (last) {
                var e1 = pickInput(/성\s*\(영문\)|영문\s*성|family|surname|last[\s_-]?name|lastname/);
                if (e1 && setVal(e1, last)) out.filled.push(tag + '.last_name'); else out.missing.push(tag + '.last_name');
              } else out.missing.push(tag + '.last_name');
              if (first) {
                var e2 = pickInput(/이름\s*\(영문\)|영문\s*이름|given|first[\s_-]?name|firstname/);
                if (e2 && setVal(e2, first)) out.filled.push(tag + '.first_name'); else out.missing.push(tag + '.first_name');
              } else out.missing.push(tag + '.first_name');
              if (birth) {
                var e3 = pickInput(/생년|birth|dob/);
                if (e3 && setVal(e3, birth)) out.filled.push(tag + '.birth_date'); else out.missing.push(tag + '.birth_date');
              } else out.missing.push(tag + '.birth_date');
              if (gender) {
                var wantM = /(^|\b)m($|\b)|male|남|^1$/.test(gender) && !/female|여/.test(gender);
                var hit = null;
                for (var ri = 0; ri < radios.length; ri++) {
                  var rd = radios[ri];
                  var rv = low(rd.getAttribute ? (rd.getAttribute('value') || '') : '');
                  var rl = low(norm(rd.innerText || rd.textContent || '') + ' ' +
                    (rd.getAttribute ? ((rd.getAttribute('aria-label') || '') + ' ' + (rd.getAttribute('id') || '')) : ''));
                  try { if (rd.parentElement) rl += ' ' + low(norm(rd.parentElement.innerText || rd.parentElement.textContent || '')); } catch (ep) {}
                  var male = rv === 'm' || rv === 'male' || rv === '1' || /남성|남자/.test(rl) || /(^|\s)남($|\s)/.test(rl);
                  var female = rv === 'f' || rv === 'female' || rv === '2' || /여성|여자/.test(rl) || /(^|\s)여($|\s)/.test(rl);
                  if (rv === '1' && !/남|male/.test(rl) && /여|female/.test(rl)) male = false;
                  if ((wantM && male) || (!wantM && female)) { hit = rd; break; }
                }
                if (hit) { try { hit.click(); } catch (e5) {} out.filled.push(tag + '.gender'); }
                else out.missing.push(tag + '.gender');
              }
              if (pi === 0) {
                if (phone) {
                  var e4 = pickInput(/휴대|전화|연락처|phone|mobile|tel|cell/);
                  if (e4 && setVal(e4, phone)) out.filled.push(tag + '.phone'); else out.missing.push(tag + '.phone');
                }
                if (email) {
                  var e5 = pickInput(/이메일|email|e-mail/);
                  if (e5 && setVal(e5, email)) out.filled.push(tag + '.email'); else out.missing.push(tag + '.email');
                }
              }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), filled: [], missing: [] }); }
        })()
    """.trimIndent()

    /** 비회원 예약 조회 폼(예약번호·출발일·탑승객 이름) */
    private val KAL_RESERVATION_LOOKUP_JS = """
        (function () {
          try {
            function low(s) { return String(s == null ? '' : s).toLowerCase(); }
            function setVal(el, v) {
              if (!el || v === undefined || v === null) return false;
              var s = String(v);
              try {
                var proto = window.HTMLInputElement.prototype;
                var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(el, s); else el.value = s;
              } catch (e) { try { el.value = s; } catch (e2) {} }
              try { if (String(el.value) !== s && el.setAttribute) el.setAttribute('value', s); } catch (e3) {}
              try {
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              } catch (e4) {}
              return true;
            }
            function metaOf(el) {
              return low([
                el.getAttribute ? (el.getAttribute('name') || '') : '',
                el.getAttribute ? (el.getAttribute('id') || '') : '',
                el.getAttribute ? (el.getAttribute('placeholder') || '') : '',
                el.getAttribute ? (el.getAttribute('aria-label') || '') : ''
              ].join(' '));
            }
            var pnr = __PNR__, nm = __NAME__, dep = __DEPDATE__;
            var out = { ok: true, filled: [], missing: [] };
            var inputs = [];
            try { inputs = document.querySelectorAll('input'); } catch (e) {}
            var used = [];
            function pick(re) {
              for (var i = 0; i < inputs.length; i++) {
                if (used.indexOf(i) >= 0) continue;
                var el = inputs[i];
                var type = low(el.getAttribute ? el.getAttribute('type') : '');
                if (type === 'hidden' || type === 'checkbox' || type === 'radio' || type === 'password') continue;
                if (re.test(metaOf(el))) { used.push(i); return el; }
              }
              return null;
            }
            if (pnr) { var e1 = pick(/예약\s*(번호|코드)|booking\s*(reference|number|ref)|pnr|reservation/); if (e1 && setVal(e1, pnr)) out.filled.push('pnr'); else out.missing.push('pnr'); }
            if (dep) { var e2 = pick(/출발일|depart|date|날짜/); if (e2 && setVal(e2, dep)) out.filled.push('depart_date'); else out.missing.push('depart_date'); }
            if (nm) { var e3 = pick(/이름|성명|name|passenger/); if (e3 && setVal(e3, nm)) out.filled.push('name'); else out.missing.push('name'); }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), filled: [], missing: [] }); }
        })()
    """.trimIndent()

    /** 마일리지 화면 준비 신호(마일리지 숫자나 등급 문구가 보이면 1) */
    private val KAL_MILEAGE_PROBE_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            // v2.18 실측: 마일리지 카드(span.mileage-my__point)에 숫자가 그려졌는지 먼저 봅니다.
            var pts = dq('.mileage-my__point');
            for (var i = 0; i < pts.length; i++) {
              if (/[0-9]/.test(norm(pts[i].innerText || pts[i].textContent || ''))) return 1;
            }
            var body = String((document.body && (document.body.innerText || document.body.textContent)) || '');
            if (/보유\s*마일리지|사용\s*가능|Total\s*(Miles|Mileage)|Available\s*(Miles|Mileage)|마일리지\s*잔액/i.test(body)) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /**
     * v2.19 모바일 로그인 판정: 마일리지 화면에 숫자 카드(.mileage-my__point)가 그려졌으면 로그인됨,
     * 로그인 화면으로 넘어갔거나 '로그인이 필요' 안내만 보이면 로그인 안 됨, 그 밖에는 unknown.
     */
    private val KAL_MOBILE_LOGIN_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var out = { ok: true, state: 'unknown', evidence: '' };
            var href = String(location.href || '');
            if (/\/login/i.test(href)) { out.state = 'logged_out'; out.evidence = 'login_url'; return JSON.stringify(out); }
            var pts = dq('.mileage-my__point');
            for (var i = 0; i < pts.length; i++) {
              if (/[0-9]/.test(norm(pts[i].innerText || pts[i].textContent || ''))) {
                out.state = 'logged_in'; out.evidence = 'mobile_mileage_page'; return JSON.stringify(out);
              }
            }
            var body = norm(document.body ? (document.body.innerText || document.body.textContent) : '');
            if (/로그인이\s*필요|로그인\s*후\s*(이용|확인|조회)|로그인\s*해\s*주세요|세션이\s*만료|다시\s*로그인/.test(body)) {
              out.state = 'logged_out'; out.evidence = 'login_required_text'; return JSON.stringify(out);
            }
            if (/보유\s*마일리지/.test(body)) { out.state = 'logged_in'; out.evidence = 'mileage_text'; return JSON.stringify(out); }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, state: 'unknown', error: String(e) }); }
        })()
    """.trimIndent()

    /** 마일리지 잔액·등급·소멸 예정 */
    private val KAL_MILEAGE_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function toInt(s) { var n = String(s == null ? '' : s).replace(/[^0-9]/g, ''); if (!n) return null; var v = parseInt(n, 10); return isNaN(v) ? null : v; }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                if (n.getAttribute && (n.getAttribute('aria-hidden') === 'true' || (n.hasAttribute && n.hasAttribute('hidden')))) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var body = norm(bodyRaw);
            var out = { ok: true, href: String(location.href || ''), title: String(document.title || ''),
              total_mileage: null, available_mileage: null, tier: '', expiring: [], candidates: [], boxes: [],
              available_source: '', body_len: body.length };
            // v2.18 실측(my-mileage/overview): div.mileage-my__box 카드마다
            //   div.mileage-my__key > span.mileage-my__tit '보유 마일리지' / '올해 만료 예정 마일리지'
            //   div.mileage-my__value > span.mileage-my__point '4,511'
            var boxEls = dq('.mileage-my__box');
            for (var bi = 0; bi < boxEls.length; bi++) {
              var bx = boxEls[bi];
              var titEl = bx.querySelector ? bx.querySelector('.mileage-my__tit') : null;
              var ptEl = bx.querySelector ? bx.querySelector('.mileage-my__point') : null;
              var lab = norm(titEl ? vtext(titEl) : '');
              if (!lab) lab = norm(vtext(bx)).slice(0, 40);
              var valTxt = norm(ptEl ? vtext(ptEl) : '');
              var num = toInt(valTxt);
              out.boxes.push({ label: lab.slice(0, 40), value: num });
              if (num === null) continue;
              if (/보유\s*마일리지|총\s*마일리지|잔여\s*마일리지/.test(lab)) {
                if (out.total_mileage === null) out.total_mileage = num;
              } else if (/사용\s*가능|가용/.test(lab)) {
                if (out.available_mileage === null) out.available_mileage = num;
              } else if (/만료\s*예정|소멸\s*예정/.test(lab)) {
                if (num > 0 && out.expiring.length < 10) out.expiring.push({ amount: num, date: '', text: lab });
              }
            }
            if (out.total_mileage === null && out.available_mileage === null) {
              // 폴백: 본문 글자 기반(구 페이지·다른 레이아웃)
              function afterLabel(re) {
                var m = body.match(re);
                if (!m) return null;
                var tail = body.slice(m.index + m[0].length, m.index + m[0].length + 40);
                var n = tail.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})/);
                return n ? toInt(n[1]) : null;
              }
              out.total_mileage = afterLabel(/(?:보유|총|적립)\s*마일리지|Total\s*(?:Miles|Mileage)|마일리지\s*잔액/i);
              out.available_mileage = afterLabel(/(?:사용\s*가능|가용)\s*(?:마일리지|마일)|Available\s*(?:Miles|Mileage)/i);
              var candRe = /(?:보유|사용\s*가능|적립|소멸|누적)\s*(?:예정\s*)?(?:마일리지|마일)[^0-9]{0,12}([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})/g;
              var cm;
              while ((cm = candRe.exec(body)) !== null && out.candidates.length < 10) {
                var cv = toInt(cm[1]);
                if (cv !== null && out.candidates.indexOf(cv) < 0) out.candidates.push(cv);
              }
              var lines = bodyRaw.split(/\n+/);
              for (var li = 0; li < lines.length && out.expiring.length < 10; li++) {
                var line = norm(lines[li]);
                if (!line || line.length > 200) continue;
                if (!/소멸|만료|expir/i.test(line)) continue;
                var dm = line.match(/(20\d{2}[.\-\/]\d{1,2}[.\-\/]\d{1,2}|\d{4}년\s*\d{1,2}월\s*\d{1,2}일)/);
                var am = line.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})\s*(?:마일|Miles?|MILE)/i) || line.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})/);
                var amt = am ? toInt(am[1]) : null;
                if (amt !== null) out.expiring.push({ amount: amt, date: dm ? dm[1] : '', text: line.slice(0, 120) });
              }
            }
            if (out.total_mileage === null && out.available_mileage !== null) out.total_mileage = out.available_mileage;
            if (out.available_mileage === null && out.total_mileage !== null) {
              // 실측 페이지에는 '사용 가능' 항목이 따로 없습니다(보유 마일리지 하나). 보유를 사용 가능으로 안내합니다.
              out.available_mileage = out.total_mileage;
              out.available_source = 'inferred_from_total';
            }
            // 등급: 마이페이지 패널에 로드된 값(mygroup) 우선, 없으면 본문 표기
            var groups = dq('.mygroup__group-info');
            for (var gi = 0; gi < groups.length && !out.tier; gi++) {
              var g = groups[gi];
              var gcls = ' ' + String(g.className || '') + ' ';
              if (gcls.indexOf(' -member ') < 0 || gcls.indexOf(' -loading ') >= 0) continue;
              var seps = [];
              try { seps = g.querySelectorAll('.mygroup__seperate'); } catch (e) {}
              for (var si = 0; si < seps.length; si++) {
                var sep = seps[si];
                var labEl = sep.querySelector ? sep.querySelector('.mygroup__label') : null;
                var valEl = sep.querySelector ? (sep.querySelector('.mygroup__bold') || sep.querySelector('.mygroup__value')) : null;
                var lab2 = norm(labEl ? vtext(labEl) : '');
                var val2 = norm(valEl ? vtext(valEl) : '');
                if (/등급/.test(lab2) && val2) { out.tier = val2; break; }
              }
            }
            if (!out.tier) {
              var tm = body.match(/(?:회원\s*등급|등급|Tier|Membership)\s*[:：]?\s*(Million\s*Miler|Morning\s*Calm\s*Premium|Morning\s*Calm|Elite\s*Plus|Elite|프레스티지|일반\s*회원)/i) ||
                       body.match(/(Million\s*Miler|Morning\s*Calm\s*Premium|Morning\s*Calm|Elite\s*Plus|Elite|프레스티지|일반\s*회원)/i);
              if (tm) out.tier = norm(tm[1]);
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), expiring: [], candidates: [] }); }
        })()
    """.trimIndent()

    /** 예약 목록 준비 신호 */
    private val KAL_RESERVATIONS_PROBE_JS = """
        (function () {
          try {
            if (document.readyState === 'loading') return 0;
            var body = String((document.body && (document.body.innerText || document.body.textContent)) || '');
            if (/(?:예약\s*(?:번호|코드)|Booking\s*(?:reference|number)|PNR)[\s:：#]*[A-Z0-9]{6}/i.test(body)) return 1;
            if (/180[-\s]?\d{4}[-\s]?\d{6}/.test(body)) return 1;
            if (/예약\s*(내역|목록)|나의\s*여행|My\s*Trips/i.test(body) && /예약\s*번호|PNR|Booking/i.test(body)) return 1;
            return 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /** 예약 목록 파싱: PNR·전자항공권·상태·발권여부·구간 */
    private val KAL_RESERVATIONS_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var body = norm(bodyRaw);
            var out = { ok: true, href: String(location.href || ''), title: String(document.title || ''),
              reservations: [], count: 0, pnrs_found: [], etickets_found: [], body_len: body.length,
              empty_state: /예약\s*(내역|하신\s*내역)?\s*(이|가)?\s*없|조회된\s*예약이\s*없|예정된\s*(여행|예약)이\s*없|no\s+(upcoming\s+)?(trips|reservations|bookings)/i.test(body) };
            var cards = [];
            try {
              var all = document.querySelectorAll('li, article, tr, div, section');
              for (var i = 0; i < all.length; i++) {
                var t = norm(all[i].innerText || all[i].textContent || '');
                if (t.length < 12 || t.length > 2500) continue;
                var hasPnr = /(?:예약\s?(?:번호|코드)|Booking\s?(?:reference|number|ref)|PNR|Reservation\s*(?:number|code|no))[\s:：#]*([A-Z0-9]{6})(?![A-Z0-9])/i.test(t);
                var hasEt = /180[-\s]?\d{4}[-\s]?\d{6}/.test(t) || /(?:전자\s?항공권|e-?티켓|e-?ticket)/i.test(t);
                if (hasPnr || hasEt) cards.push({ text: t, len: t.length });
              }
            } catch (e) {}
            // DOM 순서를 지키면서 가장 안쪽 카드만 남깁니다.
            var keptCards = [];
            for (var c = 0; c < cards.length; c++) {
              var entry = cards[c];
              var skip = false; var replaced = false;
              for (var p = 0; p < keptCards.length; p++) {
                if (keptCards[p].indexOf(entry.text) >= 0) { keptCards[p] = entry.text; replaced = true; break; }
                if (entry.text.indexOf(keptCards[p]) >= 0) { skip = true; break; }
              }
              if (skip) continue;
              if (!replaced) keptCards.push(entry.text);
            }
            var picked = [];
            for (var c2 = 0; c2 < keptCards.length && picked.length < 20; c2++) {
              if (picked.indexOf(keptCards[c2]) < 0) picked.push(keptCards[c2]);
            }
            if (picked.length === 0 && body.length > 0 && /예약|booking|reservation/i.test(body)) {
              var pm0 = body.match(/(?:예약\s?(?:번호|코드)|Booking\s?(?:reference|number|ref)|PNR)[\s:：#]*([A-Z0-9]{6})(?![A-Z0-9])/i);
              if (pm0 || /180[-\s]?\d{4}[-\s]?\d{6}/.test(body)) picked.push(body.slice(0, 2500));
            }
            function etOf(raw) {
              var d = String(raw).replace(/[^0-9]/g, '');
              if (d.length === 13) return d.slice(0, 3) + '-' + d.slice(3);
              return String(raw).replace(/\s+/g, '-');
            }
            function parseCard(text) {
              var r = { pnr: '', e_ticket: '', e_tickets: [], ticketed: false, status: '', status_text: '', segments: [], passenger: '' };
              var pm = text.match(/(?:예약\s?(?:번호|코드)|Booking\s?(?:reference|number|ref)|PNR|Reservation\s*(?:number|code|no))[\s:：#]*([A-Z0-9]{6})(?![A-Z0-9])/i);
              if (pm) r.pnr = pm[1].toUpperCase();
              var ets = text.match(/180[-\s]?\d{4}[-\s]?\d{6}/g) || [];
              for (var e = 0; e < ets.length && r.e_tickets.length < 4; e++) {
                var et = etOf(ets[e]);
                if (r.e_tickets.indexOf(et) < 0) r.e_tickets.push(et);
              }
              if (r.e_tickets.length > 0) r.e_ticket = r.e_tickets[0];
              var sm = text.match(/(발권\s?완료|발권\s?됨|Ticketed|Issued|전자\s?항공권\s?발행|결제\s?완료|예약\s?완료|Confirmed|결제\s?대기|발권\s?대기|Pending|미결제|취소\s?완료|Cancelled|Canceled|환불\s?완료|취소|Refunded)/i);
              if (sm) { r.status_text = norm(sm[1]); r.status = r.status_text; }
              r.ticketed = /발권\s?완료|발권\s?됨|Ticketed|Issued|e-?티켓\s?발급/i.test(text) ||
                (r.e_tickets.length > 0 && !/발권\s?대기|미발권|Pending|결제\s?대기/i.test(text));
              if (/취소\s?완료|Cancelled|Canceled|환불\s?완료/i.test(text)) r.ticketed = false;
              var nm = text.match(/(?:탑승객|승객|Passenger|Name)[\s:：]*([A-Za-z]{2,20}(?:\s+[A-Za-z]{1,20}){0,3})/i);
              if (nm) r.passenger = norm(nm[1]).replace(/\s+KE\b.*$/i, '');
              var fls = text.match(/KE\s?\d{2,4}/g) || [];
              var seenFn = {};
              for (var f = 0; f < fls.length && r.segments.length < 6; f++) {
                var fn = fls[f].replace(/\s+/g, ' ').toUpperCase();
                if (seenFn[fn]) continue;
                seenFn[fn] = 1;
                var idx = text.indexOf(fls[f]);
                var seg = { flight_no: fn, origin: '', destination: '', date: '', dep_time: '', arr_time: '', cabin: '' };
                var ctx = text.slice(Math.max(0, idx - 80), idx + 160);
                var aps = ctx.match(/\b[A-Z]{3}\b/g) || [];
                var aps2 = [];
                for (var a = 0; a < aps.length; a++) {
                  if (aps[a] !== 'KE' && aps2.indexOf(aps[a]) < 0) aps2.push(aps[a]);
                }
                if (aps2.length < 2) {
                  var ap3 = ctx.match(/[A-Z]{3}/g) || [];
                  for (var a3 = 0; a3 < ap3.length; a3++) {
                    var t3 = ap3[a3];
                    if (/^(KE|KRW|USD|PNR|TAX|VAT|ADT|CHD|INF|AND|THE|FOR|AIR|FLY|WAY|ALL|DAY|ONE|TWO|FEE|APP|REF|NUM|CODE|PDF|BAG|SEAT)$/.test(t3)) continue;
                    if (aps2.indexOf(t3) < 0) aps2.push(t3);
                  }
                }
                if (aps2.length > 0) seg.origin = aps2[0];
                if (aps2.length > 1) seg.destination = aps2[1];
                var dm = text.slice(Math.max(0, idx - 120), idx + 200).match(/(20\d{2}[.\-\/]\d{1,2}[.\-\/]\d{1,2}|\d{1,2}월\s*\d{1,2}일)/);
                if (dm) seg.date = dm[1];
                var ts = ctx.match(/\b([01]?\d|2[0-3]):[0-5]\d\b/g) || [];
                if (ts.length > 0) seg.dep_time = ts[0];
                if (ts.length > 1) seg.arr_time = ts[1];
                var cb = ctx.match(/(이코노미|프레스티지|일등석|비즈니스|Economy|Prestige|First)/i);
                if (cb) seg.cabin = cb[1];
                r.segments.push(seg);
              }
              return r;
            }
            for (var k = 0; k < picked.length; k++) {
              var rr = parseCard(picked[k]);
              if (!rr.pnr && !rr.e_ticket && rr.segments.length === 0) continue;
              out.reservations.push(rr);
              if (rr.pnr && out.pnrs_found.indexOf(rr.pnr) < 0) out.pnrs_found.push(rr.pnr);
              for (var q = 0; q < rr.e_tickets.length; q++) {
                if (out.etickets_found.indexOf(rr.e_tickets[q]) < 0) out.etickets_found.push(rr.e_tickets[q]);
              }
            }
            out.count = out.reservations.length;
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), reservations: [], pnrs_found: [], etickets_found: [] }); }
        })()
    """.trimIndent()

    /** 좌석 선택 화면 준비 신호 */
    private val KAL_SEAT_PAGE_PROBE_JS = """
        (function () {
          try {
            var body = String((document.body && (document.body.innerText || document.body.textContent)) || '');
            return /좌석\s*(선택|지정)|Seat\s*(selection|map|assign)/i.test(body.slice(0, 4000)) ? 1 : 0;
          } catch (e) { return 0; }
        })()
    """.trimIndent()

    /** 선호 좌석 번호(예: 12A) 클릭 */
    private val KAL_SEAT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var want = String(__SEAT__ || '').toUpperCase().replace(/\s+/g, '');
            var out = { ok: true, clicked: false, label: '', found: false };
            if (!want) return JSON.stringify(out);
            var els = [];
            try { els = document.querySelectorAll('button, a, [role="button"], label, span, div'); } catch (e) {}
            var lim = els.length < 8000 ? els.length : 8000;
            for (var i = 0; i < lim; i++) {
              var el = els[i];
              var t = norm(el.innerText || el.textContent || '');
              var aria = el.getAttribute ? norm(el.getAttribute('aria-label') || '') : '';
              var key = (t + ' ' + aria).toUpperCase().replace(/\s+/g, '');
              if (key !== want && key.indexOf(want) !== 0 && key.indexOf(' ' + want) < 0) continue;
              if (t.length > 14 || aria.length > 24) continue;
              out.found = true;
              try { el.click(); } catch (e2) {}
              out.clicked = true;
              out.label = (t || aria).slice(0, 20);
              break;
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), clicked: false }); }
        })()
    """.trimIndent()

    /** 약관/동의 체크박스 선택(선택 동의·마케팅은 건드리지 않음) */
    private val KAL_AGREE_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var out = { ok: true, checked: 0, already: 0, labels: [] };
            var cbs = [];
            try { cbs = document.querySelectorAll('input[type="checkbox"]'); } catch (e) {}
            for (var i = 0; i < cbs.length; i++) {
              var cb = cbs[i];
              var ctx = '';
              try {
                var par = cb.parentElement;
                if (par) {
                  ctx = norm(par.innerText || par.textContent || '');
                  if (String(par.tagName || '').toUpperCase() !== 'LABEL' && par.parentElement &&
                      String(par.parentElement.tagName || '').toUpperCase() === 'LABEL') {
                    ctx = norm(par.parentElement.innerText || par.parentElement.textContent || '') + ' ' + ctx;
                  }
                }
              } catch (e2) {}
              try {
                ctx += ' ' + (cb.getAttribute('aria-label') || '') + ' ' + (cb.getAttribute('name') || '') + ' ' + (cb.getAttribute('id') || '');
              } catch (e3) {}
              if (!/동의|agree|약관|terms|privacy|개인정보/i.test(ctx)) continue;
              if (/선택\s*동의|마케팅|광고|프로모션|선택\s*정보/i.test(ctx) && !/필수|required/i.test(ctx)) continue;
              out.labels.push(norm(ctx).slice(-30));
              var isChecked = cb.checked === true || !!(cb.getAttribute && cb.getAttribute('checked') !== null);
              if (isChecked) { out.already++; continue; }
              try { cb.click(); } catch (e4) {}
              out.checked++;
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), checked: 0 }); }
        })()
    """.trimIndent()

    /** 결제 직전 스냅샷: 최종 금액·내역(운임/유류할증료/세금)·마일리지 사용·환불·변경 규정·여정 */
    private val KAL_PAYMENT_SNAPSHOT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function toInt(s) { var n = String(s == null ? '' : s).replace(/[^0-9]/g, ''); if (!n) return null; var v = parseInt(n, 10); return isNaN(v) ? null : v; }
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var body = norm(bodyRaw);
            var out = { ok: true, href: String(location.href || ''), title: String(document.title || ''),
              currency: 'KRW', final_amount: null, final_amount_text: '', amounts: [], breakdown: {},
              mileage_used: null, rules: [], itinerary: { flights: [], dates: [], airports: [] },
              sensitive_present: false, body_len: body.length };
            function moneyAfter(re, span) {
              var m = body.match(re);
              if (!m) return null;
              var tail = body.slice(m.index + m[0].length, m.index + m[0].length + (span || 60));
              var n = tail.match(/(?:KRW|₩|\$|USD)?\s*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})(?:\.[0-9]{2})?\s*(원|KRW|USD|달러)?/i);
              if (!n) return null;
              return { amount: toInt(n[1]), text: norm(n[0]), cur: n[2] || '' };
            }
            var fin = moneyAfter(/(?:최종\s*결제\s*금액|총\s*결제\s*금액|결제\s*총액|총\s*금액|최종\s*금액|Total\s*(?:amount|payment|price)|Amount\s*due|Grand\s*total)/i, 80);
            if (fin) { out.final_amount = fin.amount; out.final_amount_text = fin.text; if (fin.cur) out.currency = fin.cur === 'USD' ? 'USD' : 'KRW'; }
            var labels = [
              ['fare', /(?:항공\s*운임|운임|Fare)/i],
              ['fuel_surcharge', /(?:유류\s*할증료|유류\s*부가금|Fuel\s*surcharge|YQ)/i],
              ['taxes', /(?:공항\s*세|공항\s*이용료|제세\s*공과금|세금|Tax(?:es)?)/i],
              ['seat_fee', /(?:좌석\s*선택|좌석\s*지정|Seat\s*fee|Seat\s*selection)/i],
              ['baggage_fee', /(?:수하물|초과\s*수하물|Baggage)/i],
              ['discount', /(?:할인|Discount|Coupon|쿠폰)/i]
            ];
            for (var i = 0; i < labels.length; i++) {
              var r = moneyAfter(labels[i][1], 60);
              if (r && r.amount !== null) out.breakdown[labels[i][0]] = r.amount;
            }
            var mil = body.match(/(?:마일리지\s*(?:사용|차감)|Mileage\s*(?:used|deduction))[\s:：]*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})/i) ||
                      body.match(/([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{3,9})\s*(?:마일|Miles?|MILE)\s*(?:사용|차감)/i);
            if (mil) out.mileage_used = toInt(mil[1]);
            var am = body.match(/(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{4,})\s*원/g) || [];
            for (var a = 0; a < am.length && out.amounts.length < 15; a++) {
              var v = toInt(am[a]);
              if (v !== null && out.amounts.indexOf(v) < 0) out.amounts.push(v);
            }
            try {
              var els = document.querySelectorAll('p, li, dd, td, div, span');
              for (var e = 0; e < els.length && out.rules.length < 3; e++) {
                var t = norm(els[e].innerText || els[e].textContent || '');
                if (t.length < 10 || t.length > 260) continue;
                if (/(환불|취소\s*수수료|변경\s*수수료|변경\s*및\s*환불|환불\s*규정|Refund|Change\s*fee|취소\s*및\s*환불)/i.test(t)) {
                  if (out.rules.indexOf(t) < 0) out.rules.push(t);
                }
              }
            } catch (e2) {}
            var fls = body.match(/KE\s?\d{2,4}/g) || [];
            for (var f = 0; f < fls.length && out.itinerary.flights.length < 6; f++) {
              var n2 = fls[f].replace(/\s+/g, ' ').toUpperCase();
              if (out.itinerary.flights.indexOf(n2) < 0) out.itinerary.flights.push(n2);
            }
            var dt = body.match(/20\d{2}[.\-\/]\d{1,2}[.\-\/]\d{1,2}/g) || [];
            for (var d = 0; d < dt.length && out.itinerary.dates.length < 6; d++) {
              if (out.itinerary.dates.indexOf(dt[d]) < 0) out.itinerary.dates.push(dt[d]);
            }
            var aps = body.match(/\b[A-Z]{3}\b/g) || [];
            for (var ap = 0; ap < aps.length && out.itinerary.airports.length < 6; ap++) {
              if (aps[ap] !== 'KE' && aps[ap] !== 'KRW' && aps[ap] !== 'USD' && aps[ap] !== 'PNR' && out.itinerary.airports.indexOf(aps[ap]) < 0) {
                out.itinerary.airports.push(aps[ap]);
              }
            }
            try { out.sensitive_present = document.querySelectorAll('input[type="password"]').length > 0; } catch (e3) {}
            if (out.final_amount === null && out.amounts.length > 0) out.final_amount = out.amounts[0];
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 사용자 직접 인증(3DS·앱카드·간편인증·보안키패드·카드 입력) 필요 여부 */
    private val KAL_AUTH_REQUIRED_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var out = { ok: true, required: false, reasons: [], has_password: false, keypad: false,
              iframes: [], keywords: [], card_fields: 0 };
            try { if (document.querySelectorAll('input[type="password"]').length > 0) { out.has_password = true; out.reasons.push('password_input'); } } catch (e) {}
            try {
              var kp = document.querySelectorAll('[class*="keypad"], [id*="keypad"], [class*="security"], [class*="secure"], [class*="pinpad"], [class*="keyPad"], [id*="keyPad"]');
              if (kp.length > 0) { out.keypad = true; out.reasons.push('keypad_element'); }
            } catch (e2) {}
            try {
              var fr = document.querySelectorAll('iframe');
              for (var i = 0; i < fr.length && out.iframes.length < 8; i++) {
                var src = String(fr[i].getAttribute ? (fr[i].getAttribute('src') || '') : '');
                if (!src) continue;
                var host = (src.match(/^https?:\/\/([^\/:?#]+)/i) || ['', ''])[1].toLowerCase();
                if (host) out.iframes.push(host);
                if (/card|3ds|auth|pay|kb|shinhan|samsung|hyundai|lotte|hana|woori|bc|nh|kakao|naver|toss|danal|inicis|kcp|nice/i.test(src)) {
                  out.reasons.push('auth_iframe:' + host);
                }
              }
            } catch (e3) {}
            var body = norm(document.body ? (document.body.innerText || document.body.textContent) : '');
            var kws = ['본인인증', '간편인증', '3D Secure', '3Dsecure', '안심클릭', '보안키패드', '보안 키패드',
              '결제 비밀번호', '결제비밀번호', '카드 비밀번호', '카드비밀번호', 'ISP', '페이북', '카카오페이',
              '네이버페이', '토스페이', '휴대폰 인증', '인증번호', '카드사 앱'];
            for (var k = 0; k < kws.length; k++) { if (body.indexOf(kws[k]) >= 0) out.keywords.push(kws[k]); }
            if (out.keywords.length > 0) out.reasons.push('auth_keywords');
            try {
              var cc = document.querySelectorAll('input[autocomplete="cc-number"], input[autocomplete="cc-csc"], input[name*="cardNo"], input[id*="cardNo"], input[name*="cardNumber"], input[id*="cardNumber"]');
              if (cc.length > 0) { out.card_fields = cc.length; out.reasons.push('card_fields'); }
            } catch (e4) {}
            if (out.has_password || out.keypad || out.card_fields > 0 || out.reasons.indexOf('auth_keywords') >= 0) out.required = true;
            for (var r = 0; r < out.iframes.length; r++) {
              if (out.reasons.indexOf('auth_iframe:' + out.iframes[r]) >= 0) out.required = true;
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, required: true, reasons: ['eval_error'] }); }
        })()
    """.trimIndent()

    /** 발권 완료 화면 감지: PNR·전자항공권(180-…)·발권 상태 */
    private val KAL_TICKET_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var body = norm(bodyRaw);
            var href = String(location.href || '');
            var out = { ok: true, done: false, ticketed: false, status: '', pnr: '', e_ticket: '',
              e_tickets: [], url: href, title: String(document.title || ''), segments: [] };
            var pm = body.match(/(?:예약\s?(?:번호|코드)|Booking\s?(?:reference|number|ref)|PNR)[\s:：#]*([A-Z0-9]{6})(?![A-Z0-9])/i);
            if (pm) out.pnr = pm[1].toUpperCase();
            var ets = body.match(/180[-\s]?\d{4}[-\s]?\d{6}/g) || [];
            for (var i = 0; i < ets.length && out.e_tickets.length < 4; i++) {
              var d = String(ets[i]).replace(/[^0-9]/g, '');
              if (d.length !== 13) continue;
              var et = d.slice(0, 3) + '-' + d.slice(3);
              if (out.e_tickets.indexOf(et) < 0) out.e_tickets.push(et);
            }
            if (out.e_tickets.length > 0) out.e_ticket = out.e_tickets[0];
            var sm = body.match(/(발권\s?완료|발권\s?됨|Ticketed|Issued|예약\s?완료|결제\s?완료|Booking\s*(?:complete|confirmed)|Payment\s*(?:complete|successful)|전자\s?항공권\s?발행)/i);
            if (sm) out.status = norm(sm[1]);
            out.ticketed = /발권\s?완료|발권\s?됨|Ticketed|Issued|전자\s?항공권\s?발행/i.test(body) ||
              (out.e_tickets.length > 0 && /예약\s?완료|결제\s?완료|Booking\s*(?:complete|confirmed)|Payment\s*(?:complete|successful)/i.test(body));
            out.done = (out.e_tickets.length > 0) && (!!out.pnr || /발권\s?완료|Ticketed|Issued|Booking\s*(?:complete|confirmed)|예약\s?완료|결제\s?완료/i.test(body));
            if (!out.done && out.pnr && /발권\s?완료|Ticketed|Issued/i.test(body)) out.done = true;
            var fls = body.match(/KE\s?\d{2,4}/g) || [];
            var seenFn = {};
            for (var f = 0; f < fls.length && out.segments.length < 6; f++) {
              var fn = fls[f].replace(/\s+/g, ' ').toUpperCase();
              if (seenFn[fn]) continue;
              seenFn[fn] = 1;
              var idx = body.indexOf(fls[f]);
              var ctx = body.slice(Math.max(0, idx - 80), idx + 160);
              var seg = { flight_no: fn, origin: '', destination: '', date: '', dep_time: '', arr_time: '' };
              var aps = ctx.match(/\b[A-Z]{3}\b/g) || [];
              var aps2 = [];
              for (var a = 0; a < aps.length; a++) { if (aps[a] !== 'KE' && aps2.indexOf(aps[a]) < 0) aps2.push(aps[a]); }
              if (aps2.length < 2) {
                var ap3 = ctx.match(/[A-Z]{3}/g) || [];
                for (var a3 = 0; a3 < ap3.length; a3++) {
                  var t3 = ap3[a3];
                  if (/^(KE|KRW|USD|PNR|TAX|VAT|ADT|CHD|INF|AND|THE|FOR|AIR|FLY|WAY|ALL|DAY|ONE|TWO|FEE|APP|REF|NUM|CODE|PDF|BAG|SEAT)$/.test(t3)) continue;
                  if (aps2.indexOf(t3) < 0) aps2.push(t3);
                }
              }
              if (aps2.length > 0) seg.origin = aps2[0];
              if (aps2.length > 1) seg.destination = aps2[1];
              var dm = body.slice(Math.max(0, idx - 120), idx + 200).match(/(20\d{2}[.\-\/]\d{1,2}[.\-\/]\d{1,2})/);
              if (dm) seg.date = dm[1];
              var ts = ctx.match(/\b([01]?\d|2[0-3]):[0-5]\d\b/g) || [];
              if (ts.length > 0) seg.dep_time = ts[0];
              if (ts.length > 1) seg.arr_time = ts[1];
              out.segments.push(seg);
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), done: false, ticketed: false }); }
        })()
    """.trimIndent()

    /** 글자 패턴으로 버튼/링크 클릭(우선순위: BUTTON/A > 역할버튼 > 안쪽 span/div). __WANT__·__AVOID__ 는 정규식 문자열 배열 */
    private val KAL_CLICK_TEXT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18: shadow DOM 안쪽의 실제 버튼까지 찾습니다. kds-button 의 shadow <button> 은 글자가 비어 있고
            //   host(kds-button_1)의 글자가 "항공편 검색" 같은 버튼 이름을 갖습니다(hostText 로 읽음).
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                if (n.getAttribute && (n.getAttribute('aria-hidden') === 'true' || (n.hasAttribute && n.hasAttribute('hidden')))) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            function hostText(el) {
              var r = null;
              try { r = el.getRootNode ? el.getRootNode() : null; } catch (e) {}
              var h = r && r.host ? r.host : null;
              if (!h) return '';
              try { return norm(h.innerText || h.textContent || ''); } catch (e2) {}
              return '';
            }
            var want = __WANT__;
            var avoid = __AVOID__;
            var out = { ok: true, clicked: false, label: '', tag: '', href: '', tried: 0, visible_candidates: [] };
            var els = [];
            try { els = dqIn(document.body || document.documentElement || document, 'button, a, [role="button"], input[type="button"], input[type="submit"], span, div, kds-button_1, kc-button'); } catch (e) {}
            function vis(el) {
              try {
                var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                if (r && (r.width < 2 || r.height < 2)) return false;
                var st = window.getComputedStyle ? window.getComputedStyle(el) : null;
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
                return true;
              } catch (e2) { return true; }
            }
            function matchAny(t, list) {
              for (var i = 0; i < list.length; i++) {
                try { if (new RegExp(list[i], 'i').test(t)) return list[i]; } catch (e3) {}
              }
              return '';
            }
            var best = null;
            var lim = els.length < 6000 ? els.length : 6000;
            for (var k = 0; k < lim; k++) {
              var el = els[k];
              var tag = String(el.tagName || '').toUpperCase();
              var t = norm(vtext(el));
              if (!t) { try { t = norm(el.innerText || el.textContent || ''); } catch (e0) {} }
              if (!t) t = hostText(el);
              if (!t && tag === 'INPUT') t = norm(el.getAttribute ? (el.getAttribute('value') || '') : '');
              if (!t || t.length > 40) continue;
              if (!vis(el)) continue;
              if (out.visible_candidates.length < 25 && (tag === 'BUTTON' || tag === 'A' || tag === 'INPUT')) out.visible_candidates.push(t.slice(0, 24));
              if (matchAny(t, avoid)) continue;
              var hit = matchAny(t, want);
              if (!hit) continue;
              var score = 0;
              if (tag === 'BUTTON' || tag === 'A' || tag === 'INPUT') score += 30;
              if (tag === 'KDS-BUTTON_1' || tag === 'KC-BUTTON') score += 20;
              // v2.19 실측(모바일): 제출 버튼은 <div class="booking-gate__button">항공편 검색</div> (버튼 태그 아님)
              if ((' ' + String(el.className || '') + ' ').indexOf(' booking-gate__button ') >= 0) score += 35;
              if (tag === 'SPAN' || tag === 'DIV') score -= 5;
              try { if (el.querySelectorAll && el.querySelectorAll('button, a').length > 0) score -= 20; } catch (e4) {}
              if (t.length <= 12) score += 5;
              if (!best || score > best.score) best = { el: el, score: score, label: t, tag: tag, hit: hit };
            }
            out.tried = els.length;
            if (!best) return JSON.stringify(out);
            try { best.el.scrollIntoView && best.el.scrollIntoView({ block: 'center' }); } catch (e5) {}
            try { best.el.click(); } catch (e6) {}
            out.clicked = true;
            out.label = best.label.slice(0, 40);
            out.tag = best.tag;
            out.pattern = best.hit;
            out.href = best.el.getAttribute ? String(best.el.getAttribute('href') || '') : '';
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), clicked: false }); }
        })()
    """.trimIndent()

    private val KAL_MYGROUP_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function vtext(el) {
              var out = '';
              var c = (el && el.childNodes) || [];
              for (var i = 0; i < c.length; i++) {
                var n = c[i];
                if (!n) continue;
                if (n.nodeType === 3) { out += String(n.textContent || ''); continue; }
                if (n.nodeType && n.nodeType !== 1) continue;
                var cls = ' ' + String(n.className || '') + ' ';
                if (cls.indexOf(' _hidden ') >= 0) continue;
                if (n.getAttribute && (n.getAttribute('aria-hidden') === 'true' || (n.hasAttribute && n.hasAttribute('hidden')))) continue;
                out += ' ' + vtext(n);
              }
              return out;
            }
            var out = { ok: true, step: 'mygroup', ready: false, loading: false,
              member_name: '', skypass_no: '', tier: '', found: 0 };
            // v2.18 실측: 마이페이지 패널(mygroup) — shadow DOM 안쪽에 있습니다.
            var groups = dq('.mygroup__group-info');
            out.found = groups.length;
            for (var gi = 0; gi < groups.length; gi++) {
              var g = groups[gi];
              var gcls = ' ' + String(g.className || '') + ' ';
              if (gcls.indexOf(' -member ') < 0) continue;
              if (gcls.indexOf(' -loading ') >= 0) { out.loading = true; continue; }
              var seps = [];
              try { seps = g.querySelectorAll('.mygroup__seperate'); } catch (e) {}
              for (var si = 0; si < seps.length; si++) {
                var sep = seps[si];
                var labEl = sep.querySelector ? sep.querySelector('.mygroup__label') : null;
                var valEl = sep.querySelector ? (sep.querySelector('.mygroup__bold') || sep.querySelector('.mygroup__value')) : null;
                var lab = norm(labEl ? vtext(labEl) : '');
                var val = norm(valEl ? vtext(valEl) : '');
                if (!val) continue;
                if (/등급/.test(lab) && !out.tier) out.tier = val;
                if (/회원\s*번호|회원번호|스카이패스|SKYPASS|Member/i.test(lab) && !out.skypass_no) out.skypass_no = val;
              }
            }
            var nameL = dq('.mygroup__name-link');
            for (var ni = 0; ni < nameL.length; ni++) {
              var nt = norm(vtext(nameL[ni]));
              if (nt && nt.length <= 24 && !/로그인|로그아웃|마이페이지/.test(nt)) { out.member_name = nt; break; }
            }
            if (!out.member_name) {
              var nameBox = dq('.mygroup__name');
              for (var nb = 0; nb < nameBox.length; nb++) {
                var nt2 = norm(vtext(nameBox[nb]));
                if (nt2 && nt2.length <= 24 && !/로그인|로그아웃|마이페이지/.test(nt2)) { out.member_name = nt2; break; }
              }
            }
            out.ready = !!(out.member_name || out.skypass_no || out.tier);
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'mygroup', ready: false, error: String(e) }); }
        })()
    """.trimIndent()

    private val KAL_OPEN_MY_JS = """
        (function () {
          try {
            // v2.18 실측: 마이페이지 패널 버튼은 kc-my-panel → kc-button.my-btn → shadow 안
            //   button#my-panel-btn.ux-button[aria-expanded][aria-controls="my-panel"][aria-label="마이페이지, "]
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dq(sel) {
              var all = deepAll(document.body || document.documentElement || document);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var mode = __MODE__;
            var out = { ok: true, step: 'my_panel', mode: mode, found: false, clicked: false, expanded: null, label: '' };
            var cands = dq('#my-panel-btn');
            if (!cands.length) cands = dq('#my-panel-btn, [aria-controls="my-panel"]');
            if (!cands.length) {
              var all = dq('button, [role="button"], kc-button');
              for (var i = 0; i < all.length; i++) {
                var aria = String((all[i].getAttribute && all[i].getAttribute('aria-label')) || '');
                if (/^마이페이지/.test(aria) || /^My\s*page|My\s*Page/i.test(aria)) { cands.push(all[i]); break; }
              }
            }
            var btn = cands.length ? cands[0] : null;
            out.found = !!btn;
            if (!btn) return JSON.stringify(out);
            var exp = (btn.getAttribute && btn.getAttribute('aria-expanded') !== null) ? String(btn.getAttribute('aria-expanded')) : '';
            out.expanded = exp;
            out.label = String((btn.getAttribute && btn.getAttribute('aria-label')) || '').slice(0, 30);
            var shouldClick = (mode === 'close') ? (exp === 'true') : (exp !== 'true');
            if (shouldClick) { try { btn.click(); out.clicked = true; } catch (e) {} }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'my_panel', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    private val KAL_PICK_PASSENGER_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18 실측(탑승객 모달 #passengerModal): kds-spin-button(shadow) → button.ui-spin-button__button
            //   글자/aria "성인 탑승자 한 명 늘리기" · "성인 탑승자 한 명 줄이기", 값 input.ui-spin-button__value (성인·소아·유아 순)
            //   닫기는 button.ui-dialog__button-close "저장 및 닫기"
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            var want = [__ADULTS__, __CHILDREN__, __INFANTS__];
            var names = ['성인', '소아', '유아'];
            var out = { ok: true, step: 'passenger', clicked: false, saved: false, before: [], after: [], via: '' };
            var modal = null;
            try { modal = document.querySelector('#passengerModal'); } catch (e0) {}
            if (!modal) return JSON.stringify(out);
            var btns = dqIn(modal, 'button');
            var inputs = dqIn(modal, 'input.ui-spin-button__value');
            for (var i = 0; i < inputs.length && i < 3; i++) out.before.push(parseInt(String(inputs[i].value || '0'), 10) || 0);
            for (var t = 0; t < 3; t++) {
              var cur = out.before.length > t ? out.before[t] : 0;
              var diff = (want[t] || 0) - cur;
              if (!diff) continue;
              var label = names[t] + ' 탑승자 한 명 ' + (diff > 0 ? '늘리기' : '줄이기');
              for (var step = 0; step < Math.abs(diff); step++) {
                for (var b = 0; b < btns.length; b++) {
                  var t2 = norm(btns[b].innerText || btns[b].textContent || '') + ' ' +
                    norm(btns[b].getAttribute ? (btns[b].getAttribute('aria-label') || '') : '');
                  if (t2.indexOf(label) >= 0 && !btns[b].disabled) {
                    try { btns[b].click(); out.clicked = true; } catch (e) {}
                    break;
                  }
                }
              }
            }
            var afterIn = dqIn(modal, 'input.ui-spin-button__value');
            for (var k = 0; k < afterIn.length && k < 3; k++) out.after.push(parseInt(String(afterIn[k].value || '0'), 10) || 0);
            for (var s = 0; s < btns.length; s++) {
              var st = norm(btns[s].innerText || btns[s].textContent || '') + ' ' +
                norm(btns[s].getAttribute ? (btns[s].getAttribute('aria-label') || '') : '');
              if (/저장\s*및\s*닫기|적용|확인/i.test(st) && st.length <= 30) {
                try { btns[s].click(); out.saved = true; out.via = 'kds_passenger'; } catch (e2) {}
                break;
              }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, step: 'passenger', clicked: false, error: String(e) }); }
        })()
    """.trimIndent()

    /** 실기기 튜닝용 안전 스냅샷: 민감 입력칸 value 는 항상 ***. __SELECTOR__ 비우면 일반 요약, 있으면 그 요소들 상세 */
    private val KAL_DOM_SNAPSHOT_JS = """
        (function () {
          try {
            function norm(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }
            // v2.18: 대한항공은 웹컴포넌트 shadow DOM 안에 실제 버튼·입력이 있습니다.
            //   스냅샷도 shadow 경계를 깊게 훑어 text·buttons·inputs·fields 에 담습니다(값은 그대로 마스킹).
            function kids(el) {
              var c = (el && (el.children || el.childNodes)) || [];
              var out = [];
              for (var i = 0; i < c.length; i++) { var n = c[i]; if (!n) continue; if (n.nodeType && n.nodeType !== 1) continue; out.push(n); }
              return out;
            }
            function deepAll(root, acc) {
              acc = acc || [];
              var c = kids(root);
              for (var i = 0; i < c.length; i++) {
                var el = c[i];
                acc.push(el);
                if (el.shadowRoot) deepAll(el.shadowRoot, acc);
                deepAll(el, acc);
              }
              return acc;
            }
            function dqIn(root, sel) {
              var all = deepAll(root, []);
              var res = [];
              for (var i = 0; i < all.length; i++) {
                try { if (all[i].matches && all[i].matches(sel)) res.push(all[i]); } catch (e) {}
              }
              return res;
            }
            function hostText(el) {
              var r = null;
              try { r = el.getRootNode ? el.getRootNode() : null; } catch (e) {}
              var h = r && r.host ? r.host : null;
              if (!h) return '';
              try { return norm(h.innerText || h.textContent || ''); } catch (e2) {}
              return '';
            }
            function deepText() {
              var parts = [];
              function rec(root) {
                var c = (root && root.childNodes) || [];
                for (var i = 0; i < c.length; i++) {
                  var n = c[i];
                  if (!n) continue;
                  if (n.nodeType === 3) { parts.push(String(n.textContent || '')); continue; }
                  if (n.nodeType && n.nodeType !== 1) continue;
                  var tg = String(n.tagName || '').toUpperCase();
                  if (tg === 'SCRIPT' || tg === 'STYLE' || tg === 'NOSCRIPT') continue;
                  if (n.shadowRoot) rec(n.shadowRoot);
                  rec(n);
                }
              }
              try { rec(document.body || document.documentElement || document); } catch (e) {}
              return norm(parts.join(' '));
            }
            function maskValue(el) {
              try {
                var type = String((el.getAttribute && el.getAttribute('type')) || '').toLowerCase();
                var meta = String(
                  ((el.getAttribute && el.getAttribute('name')) || '') + ' ' +
                  ((el.getAttribute && el.getAttribute('id')) || '') + ' ' +
                  ((el.getAttribute && el.getAttribute('autocomplete')) || '') + ' ' +
                  ((el.getAttribute && el.getAttribute('placeholder')) || '')
                ).toLowerCase();
                var sens = /password|passwd|pass|pin|cvc|cvv|csc|card|security|secret|otp|cert|ssn|resident|birth|phone|mobile|tel|email|contact|생년|주민|비밀번호|카드|전화|휴대/.test(type + ' ' + meta);
                if (sens) return '***';
                var v = String(el.value === undefined || el.value === null ? '' : el.value);
                return v.length > 24 ? v.slice(0, 24) + '…' : v;
              } catch (e) { return '***'; }
            }
            var limit = __LIMIT__;
            var selector = __SELECTOR__;
            var out = { ok: true, url: String(location.href || ''), title: String(document.title || ''),
              ready_state: String(document.readyState || ''), body_text_len: 0, text: '',
              headings: [], buttons: [], links: [], inputs: [], selects: [], checkboxes: [], iframes: [], fields: [], deep: true };
            var bodyRaw = (document.body ? (document.body.innerText || document.body.textContent) : '');
            var dtext = deepText();
            if (!dtext) dtext = norm(bodyRaw);
            out.body_text_len = Math.max(bodyRaw.length, dtext.length);
            out.text = dtext.slice(0, limit);
            function vis(el) {
              try {
                var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                if (r && (r.width < 2 || r.height < 2)) return false;
                var st = window.getComputedStyle ? window.getComputedStyle(el) : null;
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
                return true;
              } catch (e) { return true; }
            }
            var hs = [];
            try { hs = document.querySelectorAll('h1, h2, h3'); } catch (e1) {}
            for (var h = 0; h < hs.length && out.headings.length < 20; h++) {
              var ht = norm(hs[h].innerText || hs[h].textContent || '');
              if (ht) out.headings.push(ht.slice(0, 60));
            }
            var bs = [];
            try { bs = dqIn(document.body || document.documentElement || document, 'button, a, [role="button"], input[type="button"], input[type="submit"], kds-button_1, kc-button'); } catch (e2) {}
            for (var b = 0; b < bs.length; b++) {
              var bel = bs[b];
              if (!vis(bel)) continue;
              var bt = norm(bel.innerText || bel.textContent || '');
              if (!bt && bel.getAttribute) bt = norm(bel.getAttribute('value') || bel.getAttribute('aria-label') || '');
              if (!bt) bt = hostText(bel);
              if (!bt) continue;
              var item = { tag: String(bel.tagName || ''), text: bt.slice(0, 40),
                cls: String((bel.className || '')).slice(0, 48),
                aria: bel.getAttribute ? norm(bel.getAttribute('aria-label') || '').slice(0, 40) : '' };
              if (String(bel.tagName) === 'A') {
                if (out.links.length < 20) { item.href = bel.getAttribute ? String(bel.getAttribute('href') || '').slice(0, 120) : ''; out.links.push(item); }
              } else if (out.buttons.length < 40) out.buttons.push(item);
            }
            var ins = [];
            try { ins = dqIn(document.body || document.documentElement || document, 'input'); } catch (e3) {}
            for (var i = 0; i < ins.length && out.inputs.length < 40; i++) {
              var el = ins[i];
              out.inputs.push({
                type: String((el.getAttribute && el.getAttribute('type')) || 'text'),
                name: String((el.getAttribute && el.getAttribute('name')) || '').slice(0, 40),
                id: String((el.getAttribute && el.getAttribute('id')) || '').slice(0, 40),
                ph: String((el.getAttribute && el.getAttribute('placeholder')) || '').slice(0, 40),
                aria: String((el.getAttribute && el.getAttribute('aria-label')) || '').slice(0, 40),
                autocomplete: String((el.getAttribute && el.getAttribute('autocomplete')) || '').slice(0, 40),
                readonly: !!(el.getAttribute && el.getAttribute('readonly') !== null),
                value: maskValue(el),
                has_value: !!(el.value && String(el.value).length > 0)
              });
            }
            var sels = [];
            try { sels = dqIn(document.body || document.documentElement || document, 'select'); } catch (e4) {}
            for (var s = 0; s < sels.length && out.selects.length < 20; s++) {
              var se = sels[s];
              var opts = [];
              try {
                var os = se.querySelectorAll('option');
                for (var o = 0; o < os.length && opts.length < 10; o++) opts.push(norm(os[o].innerText || os[o].textContent || '').slice(0, 30));
              } catch (e5) {}
              out.selects.push({ name: String((se.getAttribute && se.getAttribute('name')) || '').slice(0, 40),
                id: String((se.getAttribute && se.getAttribute('id')) || '').slice(0, 40), options: opts });
            }
            var cbs = [];
            try { cbs = dqIn(document.body || document.documentElement || document, 'input[type="checkbox"]'); } catch (e6) {}
            for (var c = 0; c < cbs.length && out.checkboxes.length < 20; c++) {
              var cb = cbs[c];
              out.checkboxes.push({
                name: String((cb.getAttribute && cb.getAttribute('name')) || '').slice(0, 30),
                id: String((cb.getAttribute && cb.getAttribute('id')) || '').slice(0, 30),
                checked: cb.checked === true || !!(cb.getAttribute && cb.getAttribute('checked') !== null)
              });
            }
            var frs = [];
            try { frs = document.querySelectorAll('iframe'); } catch (e7) {}
            for (var f = 0; f < frs.length && out.iframes.length < 10; f++) {
              out.iframes.push(String((frs[f].getAttribute && frs[f].getAttribute('src')) || '').slice(0, 120));
            }
            if (selector) {
              try {
                var found = dqIn(document.body || document.documentElement || document, selector);
                for (var q = 0; q < found.length && out.fields.length < 30; q++) {
                  var fe = found[q];
                  out.fields.push({ tag: String(fe.tagName || ''),
                    cls: String((fe.className || '')).slice(0, 48),
                    id: String((fe.getAttribute && fe.getAttribute('id')) || '').slice(0, 40),
                    text: norm(fe.innerText || fe.textContent || '').slice(0, 120),
                    value: fe.value !== undefined ? maskValue(fe) : '' });
                }
              } catch (e8) { out.selector_error = String(e8); }
            }
            return JSON.stringify(out);
          } catch (e) { return JSON.stringify({ ok: false, error: String(e), inputs: [] }); }
        })()
    """.trimIndent()
}

/**
 * v2.13 — 대한항공 로그인/쿠키 상태.
 *
 * 쿠키는 **이름만** 확인합니다(값은 읽지 않음). 대한항공 로그인은 앱 화면에서 사용자가 한 번 직접 합니다.
 * 로그인 판정은 ① 페이지의 로그아웃/회원 표시(마지막 kal_status·페이지 상태) → ② 로그인 쿠키 이름 힌트 순으로 봅니다.
 * 결과는 `BridgeState` 에도 남겨 앱 화면 상단과 `/health` 에 표시합니다.
 */
object KalAuth {

    private const val TAG = "KalAuth"

    val LOGIN_COOKIE_HINTS = KoreanAirWebEngine.LOGIN_COOKIE_HINTS
    val COOKIE_HOSTS = KoreanAirWebEngine.COOKIE_HOSTS

    private fun cookieNames(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').mapNotNull { part ->
            val name = part.substringBefore('=').trim()
            if (name.isEmpty()) null else name
        }
    }

    /** 호스트별 쿠키 이름(값은 읽지 않음) */
    fun cookieSummary(): JSONObject {
        val out = JSONObject()
        val cm = android.webkit.CookieManager.getInstance()
        val hostNames = JSONArray()
        val hits = JSONArray()
        val names = LinkedHashMap<String, List<String>>()
        var total = 0
        for (host in COOKIE_HOSTS) {
            try {
                val list = cookieNames(cm.getCookie("https://" + host + "/"))
                if (list.isEmpty()) continue
                total += list.size
                names[host] = list
                if (hostNames.length() < 8) hostNames.put(host)
                for (hint in LOGIN_COOKIE_HINTS) {
                    if (list.any { it.contains(hint, ignoreCase = true) } && hits.length() < 8) {
                        val key = host + ":" + hint
                        var exists = false
                        for (i in 0 until hits.length()) if (hits.optString(i) == key) exists = true
                        if (!exists) hits.put(key)
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "쿠키 읽기 실패(" + host + "): " + t.message)
            }
        }
        out.put("cookie_count", total)
        out.put("hint_count", hits.length())
        out.put("hosts", names.size)
        out.put("host_names", hostNames)
        out.put("cookie_hints", hits)
        out.put("checked_at", System.currentTimeMillis())
        return out
    }

    /** 로그인·쿠키 상태 JSON. UI·큐(`kal_status`)·`/health` 가 같은 모양을 씁니다. */
    fun status(): JSONObject {
        val cookies = cookieSummary()
        val logged = BridgeState.kalLogin
        val out = JSONObject()
        out.put("ok", true)
        out.put("type", "kal_status")
        out.put("site", KoreanAirWebEngine.SITE)
        out.put("mode", "status")
        out.put("logged_in", logged ?: JSONObject.NULL)
        out.put("login_required", logged == false)
        out.put("login_required_manual", logged == false)
        out.put("status", if (logged == false) "login_required_manual" else if (logged == true) "logged_in" else "unknown")
        out.put("keep_alive_at", if (BridgeState.kalKeepAliveAt > 0) BridgeState.kalKeepAliveAt else JSONObject.NULL)
        out.put("member_name_masked", BridgeState.kalMemberNameMasked ?: JSONObject.NULL)
        out.put("skypass_no_masked", BridgeState.kalSkypassMasked ?: JSONObject.NULL)
        out.put("tier", BridgeState.kalTier ?: JSONObject.NULL)
        out.put("current_url", BridgeState.kalPageUrl ?: JSONObject.NULL)
        out.put("cookie_count", cookies.optInt("cookie_count"))
        out.put("cookie_hint_count", cookies.optInt("hint_count"))
        out.put("cookie_hosts", cookies.optJSONArray("host_names") ?: JSONArray())
        out.put("login_url", KoreanAirWebEngine.LOGIN_URL)
        out.put("checked_at", if (BridgeState.kalLoginCheckedAt > 0) BridgeState.kalLoginCheckedAt else System.currentTimeMillis())
        out.put("message", when (logged) {
            true -> "대한항공 로그인됨" +
                (BridgeState.kalMemberNameMasked?.let { " · " + it } ?: "") +
                (BridgeState.kalSkypassMasked?.let { " · " + it } ?: "")
            false -> "대한항공 로그인 안 됨 · 앱 화면의 '대한항공 로그인'을 눌러 한 번 로그인해 주세요"
            null -> "대한항공 로그인 상태 미확인 · 앱 화면에서 '대한항공 상태'를 눌러 확인해 주세요"
        })
        return out
    }
}
