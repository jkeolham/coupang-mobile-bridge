package com.hoeunworks.coupangbridge

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 화면(Activity)이 없을 때 FCM 푸시로 깨어나 쓰는 **백그라운드(헤드리스) WebView**.
 *
 * v2.0 은 평소에 앱을 닫아 두고 FCM 푸시로만 깨므로, 그때 WebView 를 새로 만들어야 합니다.
 *  - WebView 생성/파괴는 반드시 메인 스레드에서 하고, 작업 스레드는 완료될 때까지 기다립니다.
 *  - 화면에 붙지 않은 WebView 는 크기가 0 이라 레이아웃·뷰포트 계산이 망가지므로
 *    기기 화면 크기로 measure/layout 을 강제로 잡아 줍니다(쿠팡 DOM 판정이 정상 동작하는 조건).
 *  - 작업이 끝나면 WebView 를 곧바로 destroy 해서 메모리·전력을 돌려줍니다.
 *    쿠팡 로그인 쿠키는 CookieManager(앱 공용)에 있으므로 WebView 를 지워도 유지됩니다.
 */
object WebViewHost {

    private const val TAG = "WebViewHost"

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var headlessEngine: CoupangWebEngine? = null

    @Volatile
    private var headlessView: WebView? = null

    fun hasHeadless(): Boolean = headlessEngine != null

    /**
     * 작업에 쓸 엔진을 돌려줍니다.
     * 화면 WebView 가 살아 있으면 그것을, 없으면 헤드리스 WebView 를 새로 만듭니다.
     */
    fun ensureEngine(context: Context, timeoutMs: Long = 25_000L): CoupangWebEngine? {
        CoupangWebEngine.current?.let { return it }
        headlessEngine?.let { if (!it.isReleased) return it }

        val holder = AtomicReference<CoupangWebEngine?>(null)
        val latch = CountDownLatch(1)
        main.post {
            try {
                holder.set(createHeadless(context.applicationContext))
            } catch (t: Throwable) {
                Log.e(TAG, "헤드리스 WebView 생성 실패", t)
                BridgeState.lastError = "WebView 생성 실패: " + (t.message ?: t.javaClass.simpleName)
                BridgeState.log("백그라운드 WebView 생성 실패: " + (t.message ?: t.javaClass.simpleName))
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return holder.get() ?: headlessEngine
    }

    /** 헤드리스 WebView 를 정리합니다. 작업 중이면 건드리지 않습니다. */
    fun destroyHeadless(force: Boolean = false) {
        val engine = headlessEngine ?: return
        if (!force && engine.isWorking) {
            Log.d(TAG, "작업 중이라 헤드리스 WebView 를 유지합니다")
            return
        }
        headlessEngine = null
        val view = headlessView
        headlessView = null
        BridgeState.headlessWebView = false
        main.post {
            try {
                engine.release()
                if (CoupangWebEngine.current === engine) CoupangWebEngine.attach(null)
            } catch (t: Throwable) {
                Log.w(TAG, "엔진 정리 실패: " + t.message)
            }
            try {
                CookieManager.getInstance().flush()
            } catch (e: Exception) {
                // 무시
            }
            try {
                view?.stopLoading()
                view?.destroy()
            } catch (t: Throwable) {
                Log.w(TAG, "WebView destroy 실패: " + t.message)
            }
            BridgeState.log("백그라운드 WebView 정리")
        }
    }

    // ------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHeadless(app: Context): CoupangWebEngine? {
        headlessEngine?.let { if (!it.isReleased) return it }

        val view = WebView(app)
        // v2.2: 화면 WebView 와 같은 위장·설정(UA `.wv`/`Version/4.0` 제거 + X-Requested-With 차단).
        WebViewProfile.configure(view, "백그라운드")

        // 화면이 없는 WebView 는 JS alert/confirm 이나 파일 선택창을 띄우려다 죽을 수 있습니다.
        // 모든 대화상자를 조용히 무시합니다(브리지 작업에는 필요 없음).
        view.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                v: WebView?, url: String?, message: String?, defaultValue: String?,
                result: android.webkit.JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }
        }

        // 화면에 붙지 않으면 뷰포트가 0x0 이 됩니다. 기기 화면 크기로 강제 레이아웃.
        val dm = app.resources.displayMetrics
        val width = if (dm.widthPixels > 0) dm.widthPixels else 1080
        val height = if (dm.heightPixels > 0) dm.heightPixels else 2280
        try {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, width, height)
        } catch (t: Throwable) {
            Log.w(TAG, "레이아웃 강제 실패: " + t.message)
        }
        try {
            view.onResume()
            view.resumeTimers()
        } catch (e: Exception) {
            // 무시
        }

        val engine = CoupangWebEngine(view)
        engine.install()
        CoupangWebEngine.attach(engine)
        headlessView = view
        headlessEngine = engine
        BridgeState.headlessWebView = true
        BridgeState.log("백그라운드 WebView 준비 (" + width + "x" + height + ")")
        // v2.3: 여기서 쿠팡 홈을 선제 로드하지 않습니다.
        //   예전에는 생성 직후 loadUrl(HOME_URL) 을 걸어 두고, 곧바로 작업 엔진이 openHomeIfNeeded() /
        //   loadAndWait() 로 같은 홈을 다시 열어 로드가 겹쳤습니다. 두 로드의 타임아웃이 중첩되면서
        //   작업 하나가 48~151초까지 늘어났고 wake lock 이 풀린 뒤에도 화면이 멈춰 다음 푸시까지
        //   대기하는 원인이 됐습니다(0064/0065). 이제 페이지 이동은 작업 엔진이 필요할 때 한 번만 합니다.
        return engine
    }
}
