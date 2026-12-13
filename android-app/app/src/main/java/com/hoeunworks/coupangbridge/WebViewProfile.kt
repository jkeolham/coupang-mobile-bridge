package com.hoeunworks.coupangbridge

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * v2.2 — WebView 를 **일반 모바일 크롬 브라우저**처럼 보이게 만듭니다.
 *
 * 같은 LTE 망·같은 기기에서 삼성 인터넷은 쿠팡 검색이 되는데 브리지 앱의 WebView 만
 * 전체 쿠키를 지운 직후에도 0.9초 만에 Akamai 차단(`쿠팡!`)에 걸렸습니다. 원인은 Android WebView 가
 * 기본으로 노출하는 세 가지입니다.
 *
 *  1) `User-Agent` 안의 `; wv)` 와 `Version/4.0` 표시 — "WebView 로 접속했다"는 표식
 *  2) 모든 HTTP 요청에 자동으로 붙는 `X-Requested-With: com.hoeunworks.coupangbridge` 헤더
 *  3) `CookieManager` 만 지워서는 사라지지 않는 WebStorage(localStorage/sessionStorage) 잔여 데이터
 *
 * 이 파일은 1·2 를 한 곳에서 처리하고, 화면 WebView(`MainActivity`)와 헤드리스 WebView
 * (`WebViewHost`)가 **완전히 같은 설정**을 쓰도록 모읍니다. 3 은 `CoupangWebEngine` 의
 * `clearAllCookies()` / `clearBlockCookies(clearStorage = true)` 가 담당합니다.
 */
object WebViewProfile {

    private const val TAG = "WebViewProfile"

    /** WebView 기본 UA 에서 지워야 하는 WebView 표식 */
    const val WV_MARK = "; wv)"
    const val VERSION_MARK = "Version/4.0 "

    /**
     * 화면·헤드리스 공용 설정 + 위장을 한 번에 적용합니다. 반드시 WebView 를 만든 스레드(메인)에서 부르세요.
     *
     * @param where 로그에 남길 위치 이름("화면", "백그라운드")
     * @return 적용 결과(UA·X-Requested-With·스토리지 설정) — `/health` 에도 그대로 실립니다.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, where: String): JSONObject {
        val settings = webView.settings
        // 쿠팡 화면이 정상 동작하는 데 필요한 설정 — 화면/헤드리스가 똑같아야 합니다.
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadsImagesAutomatically = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.setSupportMultipleWindows(false)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        val profile = disguiseUserAgent(webView, where)
        profile.put("requested_with", hideRequestedWithHeader(settings))
        profile.put("javascript", settings.javaScriptEnabled)
        profile.put("dom_storage", settings.domStorageEnabled)
        profile.put("database", settings.databaseEnabled)
        profile.put("third_party_cookies", true)
        profile.put("where", where)

        BridgeState.webViewProfile = profile
        val summary = "UA 위장(" + where + "): " +
            profile.optString("user_agent_tail") +
            " · X-Requested-With " + requestedWithText(profile.optString("requested_with"))
        BridgeState.log(summary)
        Log.i(TAG, summary + " / " + profile.optString("user_agent"))
        return profile
    }

    /**
     * `webView.settings.userAgentString` 의 `; wv)` 를 `)` 로, `Version/4.0 ` 을 지워
     * 일반 모바일 Chrome 과 같은 UA 로 바꿉니다. 이미 바뀐 UA 를 다시 넣어도 결과는 같습니다.
     */
    fun disguiseUserAgent(webView: WebView, where: String): JSONObject {
        val settings = webView.settings
        val raw = try {
            settings.userAgentString ?: ""
        } catch (t: Throwable) {
            Log.w(TAG, "UA 읽기 실패: " + t.message)
            ""
        }
        val masked = chromeLikeUserAgent(raw)
        val out = JSONObject()
        out.put("user_agent", masked)
        out.put("user_agent_raw", raw)
        out.put("wv_stripped", !masked.contains("wv)") && !masked.contains(" wv"))
        out.put("version_stripped", !masked.contains("Version/4.0"))
        out.put("changed", raw.isNotEmpty() && raw != masked)
        out.put("user_agent_tail", tailOf(masked))
        try {
            settings.userAgentString = masked
        } catch (t: Throwable) {
            Log.w(TAG, "UA 설정 실패: " + t.message)
            out.put("changed", false)
            BridgeState.log("UA 위장 실패(" + where + "): " + (t.message ?: t.javaClass.simpleName))
        }
        return out
    }

    /**
     * WebView 기본 UA → 일반 모바일 Chrome UA.
     *
     * 예) `Mozilla/5.0 (Linux; Android 14; SM-F966N Build/UP1A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.0.0 Mobile Safari/537.36`
     *  → `Mozilla/5.0 (Linux; Android 14; SM-F966N Build/UP1A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36`
     */
    fun chromeLikeUserAgent(raw: String): String {
        if (raw.isBlank()) return raw
        var ua = raw
        ua = ua.replace(WV_MARK, ")")
        ua = ua.replace("; wv)", ")")
        ua = ua.replace(" wv)", ")")
        ua = ua.replace(VERSION_MARK, "")
        ua = ua.replace("Version/4.0", "")
        ua = ua.replace(Regex("[ ]{2,}"), " ")
        return ua.trim()
    }

    /**
     * 모든 요청에 붙는 `X-Requested-With: <패키지명>` 헤더를 끕니다.
     * AndroidX WebKit 의 origin 허용 목록을 **빈 집합**으로 두면 어떤 origin 도 이 헤더를 받지 않습니다.
     * (설치된 WebView 가 이 기능을 지원하지 않으면 "unsupported" 로 남기고 계속 진행합니다.)
     */
    fun hideRequestedWithHeader(settings: WebSettings): String {
        return try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                "unsupported"
            } else {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet<String>())
                "blocked"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "X-Requested-With 차단 실패: " + t.message)
            "failed"
        }
    }

    /** 로그·화면에 쓰는 짧은 설명 */
    fun requestedWithText(state: String): String = when (state) {
        "blocked" -> "차단"
        "unsupported" -> "미지원(WebView 구버전)"
        "failed" -> "차단 실패"
        else -> state
    }

    /** UA 끝부분만 짧게 (로그 한 줄에 넣기 위해) */
    private fun tailOf(ua: String): String {
        val idx = ua.indexOf("AppleWebKit")
        if (idx < 0) return ua.takeLast(40)
        return ua.substring(idx).take(70)
    }
}
