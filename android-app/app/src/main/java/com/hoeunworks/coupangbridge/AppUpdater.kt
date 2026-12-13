package com.hoeunworks.coupangbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * v2.10: GitHub Releases 기반 인앱 업데이트.
 *
 *   1) `https://api.github.com/repos/jkeolham/coupang-mobile-bridge/releases/latest` 를 읽어
 *      `tag_name`(예: `v2.10`)을 앱의 `BuildConfig.VERSION_NAME` 과 비교합니다(2.10 > 2.9).
 *   2) 더 새 버전이면 릴리즈 에셋 중 `*.apk` 를 `cacheDir/updates/` 로 내려받습니다.
 *   3) `FileProvider` URI 로 설치 화면(`application/vnd.android.package-archive`)을 엽니다.
 *      설치 여부는 사용자가 그 화면에서 직접 고릅니다(무음 설치 없음).
 *
 * 결제·쿠팡 로그인과 무관하고, 이 클래스는 네트워크·파일만 건드립니다.
 * 네트워크 호출은 반드시 백그라운드 스레드에서 부르세요([MainActivity.checkForUpdate] 참고).
 */
object AppUpdater {

    const val REPO = "jkeolham/coupang-mobile-bridge"
    const val API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest"
    const val AUTHORITY_SUFFIX = ".fileprovider"
    private const val USER_AGENT = "coupang-bridge-updater"
    private const val APK_MIME = "application/vnd.android.package-archive"

    /** 릴리즈 하나의 요약. */
    data class Release(
        val tag: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long
    )

    /** 업데이트 확인·내려받기에서 나온, 사람이 읽을 수 있는 오류. */
    class UpdateException(message: String) : Exception(message)

    /** "v2.10" → [2, 10]. 앞의 v/V 와 `-beta` 같은 꼬리는 버립니다. */
    fun versionParts(raw: String?): List<Int> {
        var core = (raw ?: "").trim()
        if (core.startsWith("v") || core.startsWith("V")) core = core.substring(1)
        core = core.split('-', '+', ' ').firstOrNull() ?: ""
        if (core.isBlank()) return emptyList()
        return core.split('.').map { seg -> seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
    }

    /** remote 가 local 보다 새 버전인지. 자리수가 달라도 숫자로 비교합니다(2.10 > 2.9, 1.0 > 0.9.9). */
    fun isNewer(remote: String?, local: String?): Boolean {
        val r = versionParts(remote)
        if (r.isEmpty()) return false
        val l = versionParts(local)
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /** 최신 릴리즈(태그·APK 에셋)를 읽습니다. 네트워크 — 백그라운드 스레드에서 호출하세요. */
    fun latestRelease(): Release {
        val conn = open(API_LATEST, 10000, 20000)
        try {
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw UpdateException("GitHub 릴리즈 조회 실패 (HTTP " + code + ")")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw UpdateException("GitHub 응답을 읽지 못했습니다")
            }
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) throw UpdateException("릴리즈 태그(tag_name)가 없습니다")

            var apkUrl = ""
            var apkName = ""
            var apkSize = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (!name.lowercase().endsWith(".apk")) continue
                    val url = a.optString("browser_download_url")
                    if (url.isEmpty()) continue
                    apkUrl = url
                    apkName = name
                    apkSize = a.optLong("size", 0L)
                    break
                }
            }
            if (apkUrl.isEmpty()) throw UpdateException("릴리즈에 APK 에셋이 없습니다")

            return Release(
                tag = tag,
                title = json.optString("name").ifBlank { tag },
                notes = json.optString("body"),
                apkUrl = apkUrl,
                apkName = apkName,
                apkSize = apkSize
            )
        } finally {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // 무시
            }
        }
    }

    /** 릴리즈 APK 를 `cacheDir/updates/` 로 내려받고 그 파일을 돌려줍니다. */
    fun download(context: Context, release: Release, onProgress: (Int) -> Unit = {}): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists() && !dir.mkdirs()) throw UpdateException("내려받을 폴더를 만들지 못했습니다")
        val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "coupang-bridge-" + release.tag + ".apk" }
        val target = File(dir, safeName)
        val part = File(dir, safeName + ".part")

        val conn = open(release.apkUrl, 15000, 30000)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw UpdateException("APK 내려받기 실패 (HTTP " + code + ")")
            }
            val total = conn.contentLengthLong
            var copied = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        copied += n
                        if (total > 0) {
                            val pct = ((copied * 100) / total).toInt().coerceIn(0, 100)
                            if (pct >= lastPct + 10) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (release.apkSize > 0 && copied != release.apkSize) {
                part.delete()
                throw UpdateException("내려받은 파일 크기가 다릅니다 (" + copied + " / " + release.apkSize + " bytes)")
            }
            if (!looksLikeApk(part)) {
                part.delete()
                throw UpdateException("내려받은 파일이 APK 가 아닙니다")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            onProgress(100)
            return target
        } finally {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // 무시
            }
        }
    }

    /** 출처 불명 앱 설치가 허용돼 있는지(Android 8+ 는 앱별 설정). */
    fun canInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    /** '이 출처의 앱 설치' 설정 화면을 엽니다. */
    fun openInstallPermission(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:" + context.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e2: Exception) {
                // 설정 화면도 못 열면 아무것도 하지 않습니다(호출부가 안내 문구를 보여 줍니다).
            }
        }
    }

    /** FileProvider URI 로 설치 화면을 엽니다(사용자가 설치를 확인해야 설치됩니다). */
    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * 최신 버전을 확인하고, 새 버전이면 내려받아 설치 화면까지 엽니다(백그라운드 스레드에서 호출).
     * 돌려주는 값은 화면·토스트에 그대로 보여 줄 안내 문구입니다.
     */
    fun checkAndInstall(context: Context, localVersion: String, onStatus: (String) -> Unit = {}): String {
        onStatus(context.getString(R.string.update_checking))
        val latest = latestRelease()
        if (!isNewer(latest.tag, localVersion)) {
            return context.getString(R.string.update_latest, localVersion)
        }
        onStatus(context.getString(R.string.update_found, latest.tag))
        val apk = download(context, latest) { pct ->
            onStatus(context.getString(R.string.update_downloading, latest.tag, pct))
        }
        if (!canInstall(context)) {
            openInstallPermission(context)
            return context.getString(R.string.update_need_permission, latest.tag)
        }
        val intent = installIntent(context, apk)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            throw UpdateException(context.getString(R.string.update_install_failed, e.message ?: e.javaClass.simpleName))
        }
        return context.getString(R.string.update_install_started, latest.tag)
    }

    /** APK 는 ZIP 이므로 첫 두 바이트가 'PK' 입니다(깨진 파일·오류 페이지 방지). */
    private fun looksLikeApk(file: File): Boolean {
        if (!file.exists() || file.length() < 1024) return false
        return try {
            file.inputStream().use { input ->
                val two = ByteArray(2)
                input.read(two) == 2 && two[0] == 0x50.toByte() && two[1] == 0x4B.toByte()
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun open(url: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.instanceFollowRedirects = true
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", USER_AGENT)
        return conn
    }
}
