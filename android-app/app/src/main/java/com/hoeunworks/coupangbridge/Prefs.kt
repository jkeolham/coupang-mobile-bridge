package com.hoeunworks.coupangbridge

import android.content.Context
import java.util.UUID

/**
 * 앱 설정·토큰 보관.
 * 토큰은 앱 설치 시 한 번 만들어지고, N100의 .env 에 같은 값을 넣어 씁니다.
 */
object Prefs {

    private const val FILE = "coupang_bridge"
    private const val KEY_TOKEN = "token"
    private const val KEY_PORT = "port"
    private const val KEY_KEEP_AWAKE = "keep_awake"
    private const val KEY_AUTO_START = "auto_start"
    private const val KEY_FORCE_BIND_ALL = "force_bind_all"
    private const val KEY_FCM_TOKEN = "fcm_token"
    private const val KEY_SCRIPT_URL = "script_url"
    private const val KEY_SCRIPT_TOKEN = "script_token"
    // v2.14: 상단 설정 패널·하단 로그창 접힘 상태 (기본 = 접힘)
    private const val KEY_SETTINGS_COLLAPSED = "settings_collapsed"
    private const val KEY_LOG_COLLAPSED = "log_collapsed"

    const val DEFAULT_PORT = 8765

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun ensureToken(ctx: Context): String {
        val existing = sp(ctx).getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "cb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24)
        sp(ctx).edit().putString(KEY_TOKEN, created).apply()
        return created
    }

    fun token(ctx: Context): String = ensureToken(ctx)

    fun rotateToken(ctx: Context): String {
        val created = "cb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24)
        sp(ctx).edit().putString(KEY_TOKEN, created).apply()
        return created
    }

    fun port(ctx: Context): Int = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT)

    fun keepAwake(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_KEEP_AWAKE, true)

    fun setKeepAwake(ctx: Context, value: Boolean) {
        sp(ctx).edit().putBoolean(KEY_KEEP_AWAKE, value).apply()
    }

    /**
     * 로컬 HTTP 서버 사용 여부. v2.0 부터는 FCM 푸시가 기본 통로이므로
     * 기본값이 false(꺼짐)입니다. 켜면 예전처럼 8765 포트를 열고 포그라운드 서비스를 띄웁니다.
     */
    fun autoStart(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_AUTO_START, false)

    fun setAutoStart(ctx: Context, value: Boolean) {
        sp(ctx).edit().putBoolean(KEY_AUTO_START, value).apply()
    }

    // --- v2.0 FCM / Apps Script -------------------------------------

    fun fcmToken(ctx: Context): String? = sp(ctx).getString(KEY_FCM_TOKEN, null)

    fun setFcmToken(ctx: Context, value: String?) {
        sp(ctx).edit().putString(KEY_FCM_TOKEN, value).apply()
    }

    fun scriptUrl(ctx: Context): String =
        sp(ctx).getString(KEY_SCRIPT_URL, null)?.takeIf { it.isNotBlank() }
            ?: AppsScriptQueueClient.DEFAULT_SCRIPT_URL

    fun setScriptUrl(ctx: Context, value: String) {
        sp(ctx).edit().putString(KEY_SCRIPT_URL, value.trim()).apply()
    }

    fun scriptToken(ctx: Context): String =
        sp(ctx).getString(KEY_SCRIPT_TOKEN, null)?.takeIf { it.isNotBlank() }
            ?: AppsScriptQueueClient.DEFAULT_SCRIPT_TOKEN

    fun setScriptToken(ctx: Context, value: String) {
        sp(ctx).edit().putString(KEY_SCRIPT_TOKEN, value.trim()).apply()
    }

    fun queueClient(ctx: Context): AppsScriptQueueClient =
        AppsScriptQueueClient(scriptUrl(ctx), scriptToken(ctx))

    // --- v2.14 화면 접기/펼치기 ----------------------------------------

    /** 설정 패널 접힘 상태. 기본 true(접힘) — 앱을 열면 바로 웹화면을 넓게 봅니다. */
    fun settingsCollapsed(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_SETTINGS_COLLAPSED, true)

    fun setSettingsCollapsed(ctx: Context, value: Boolean) {
        sp(ctx).edit().putBoolean(KEY_SETTINGS_COLLAPSED, value).apply()
    }

    /** 하단 로그창 접힘 상태. 기본 true(접힘). */
    fun logCollapsed(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LOG_COLLAPSED, true)

    fun setLogCollapsed(ctx: Context, value: Boolean) {
        sp(ctx).edit().putBoolean(KEY_LOG_COLLAPSED, value).apply()
    }

    /** Tailscale 주소를 못 찾았을 때도 Wi-Fi 로 붙게 할지 (기본 false = Tailscale 주소에만 바인딩) */
    fun forceBindAll(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_FORCE_BIND_ALL, false)

    fun setForceBindAll(ctx: Context, value: Boolean) {
        sp(ctx).edit().putBoolean(KEY_FORCE_BIND_ALL, value).apply()
    }
}
