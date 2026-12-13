package com.hoeunworks.coupangbridge

import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Apps Script 웹앱 큐와 직접 통신하는 클라이언트 (v2.0).
 *
 *   POST {action:"register_fcm", token, fcm_token, device, app_version} → 내 기기 토큰 등록
 *   GET  ?action=poll&token=...                                        → 대기 중인 작업(jobs) 수신
 *   POST {action:"complete", token, job_id, ok, result, error}         → 작업 결과 보고
 *
 * Apps Script `/exec` 는 POST 에도 `302` 로 답하고, 실제 JSON 본문은 리다이렉트된
 * `script.googleusercontent.com/macros/echo?...` 를 **GET** 으로 읽어야 나옵니다.
 * HttpURLConnection 은 POST→302 를 자동으로 따라가지 않으므로 리다이렉트를 직접 처리합니다.
 */
class AppsScriptQueueClient(
    private val scriptUrl: String = DEFAULT_SCRIPT_URL,
    private val scriptToken: String = DEFAULT_SCRIPT_TOKEN
) {

    companion object {
        private const val TAG = "AppsScriptQueue"

        // v2.10: 실제 배포 URL·토큰은 소스에 두지 않습니다(공개 저장소).
        //   android-app/local-script.properties 또는 앱 화면 [스크립트] 설정에서 채웁니다.
        val DEFAULT_SCRIPT_URL: String = BuildConfig.SCRIPT_URL
        val DEFAULT_SCRIPT_TOKEN: String = BuildConfig.SCRIPT_TOKEN

        const val DEVICE_NAME = "z-fold8"

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_BODY_CHARS = 200_000
    }

    /** 이 기기의 FCM 토큰을 큐에 등록합니다. */
    fun registerFcm(
        fcmToken: String,
        device: String = DEVICE_NAME,
        appVersion: String = BuildConfig.VERSION_NAME
    ): JSONObject? {
        val body = JSONObject()
            .put("action", "register_fcm")
            .put("token", scriptToken)
            .put("fcm_token", fcmToken)
            .put("device", device)
            .put("app_version", appVersion)
        return post(body.toString())
    }

    /**
     * 대기 중인 작업을 가져옵니다.
     * v2 스크립트는 `jobs` 배열을, v1 스크립트는 `job` 1건을 돌려줍니다(둘 다 받습니다).
     */
    fun pollJobs(limit: Int = 5): JSONObject? {
        val url = scriptUrl +
            (if (scriptUrl.contains("?")) "&" else "?") +
            "action=poll&token=" + urlEncode(scriptToken) + "&limit=" + limit
        return get(url)
    }

    /** 작업 결과를 큐에 보고합니다. */
    fun completeJob(
        jobId: String,
        ok: Boolean,
        result: JSONObject?,
        error: String?
    ): JSONObject? {
        val body = JSONObject()
            .put("action", "complete")
            .put("token", scriptToken)
            .put("job_id", jobId)
            .put("ok", ok)
            .put("result", result ?: JSONObject())
            .put("error", error ?: JSONObject.NULL)
        return post(body.toString())
    }

    /** 앱 상태를 큐에 알립니다(디버그·배터리 확인용, 실패해도 무시). */
    fun health(): JSONObject? = get(
        scriptUrl + (if (scriptUrl.contains("?")) "&" else "?") +
            "action=health&token=" + urlEncode(scriptToken)
    )

    // ------------------------------------------------------------------
    // HTTP (리다이렉트 수동 처리)
    // ------------------------------------------------------------------

    private fun post(body: String): JSONObject? = parse(request("POST", scriptUrl, body))

    private fun get(url: String): JSONObject? = parse(request("GET", url, null))

    private fun parse(text: String?): JSONObject? {
        if (text.isNullOrBlank()) return null
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "JSON 아님: " + text.take(160).replace("\n", " "))
            null
        }
    }

    /**
     * 요청을 보내고 본문을 문자열로 돌려줍니다.
     * 302/303 을 만나면 본문 없이 GET 으로 Location 을 따라갑니다(Apps Script 규칙).
     */
    private fun request(initialMethod: String, initialUrl: String, initialBody: String?): String? {
        var method = initialMethod
        var url = initialUrl
        var body = initialBody

        for (hop in 0..MAX_REDIRECTS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = method
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", "CoupangBridge/" + BuildConfig.VERSION_NAME)
                    if (body != null && method == "POST") {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }

                if (body != null && method == "POST") {
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }

                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = conn.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        Log.w(TAG, "리다이렉트 Location 없음 (HTTP $code)")
                        return null
                    }
                    Log.d(TAG, "redirect $code → " + location.take(90))
                    method = "GET"
                    body = null
                    url = location
                    continue
                }

                val stream: InputStream? =
                    if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.let { readAll(it) } ?: ""
                if (code !in 200..299) {
                    Log.w(TAG, "HTTP $code: " + text.take(160).replace("\n", " "))
                }
                return text
            } catch (e: Exception) {
                Log.w(TAG, "요청 실패(" + method + " " + url.take(80) + "): " + e.message)
                return null
            } finally {
                try {
                    conn?.disconnect()
                } catch (e: Exception) {
                    // 무시
                }
            }
        }
        Log.w(TAG, "리다이렉트가 너무 많습니다")
        return null
    }

    private fun readAll(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < MAX_BODY_CHARS) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
}
