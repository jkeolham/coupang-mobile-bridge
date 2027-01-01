package com.hoeunworks.coupangbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.firebase.messaging.FirebaseMessaging
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 화면: 위쪽에 FCM/서버 상태 패널, 아래쪽 전체에 실제 쿠팡 WebView.
 *
 * v2.0 — 평소에는 앱을 닫아 두고 FCM 푸시로만 깨우는 "무전력 대기" 구조입니다.
 *  · 앱을 열면 FirebaseMessaging 토큰을 받아 Apps Script 큐에 자동 등록합니다.
 *  · 로컬 HTTP 서버(8765)는 선택 사항이고 기본은 꺼짐입니다(소켓도, 포그라운드 서비스도 없음).
 *  · FCM 푸시가 오면 CoupangFcmService → JobRunner 가 큐를 처리합니다.
 *    화면이 없을 때는 WebViewHost 가 백그라운드 WebView 를 만들고, 끝나면 정리합니다.
 *
 * 사용자는 여기서 한 번만 쿠팡에 로그인해 두면 됩니다. 결제는 하지 않습니다.
 */
class MainActivity : Activity() {

    private lateinit var swServer: Switch
    private lateinit var tvState: TextView
    private lateinit var tvVersion: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvToken: TextView
    private lateinit var tvFcm: TextView
    private lateinit var tvPush: TextView
    private lateinit var tvScript: TextView
    private lateinit var tvNaver: TextView
    private lateinit var tvKal: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvUpdate: TextView
    private lateinit var btnUpdate: android.widget.Button
    private lateinit var webContainer: FrameLayout
    // v2.14: 슬림 상단 바 상태 요약 · 설정/로그 접기 토글
    private lateinit var tvHeaderSummary: TextView
    private lateinit var btnToggleSettings: android.widget.Button
    private lateinit var btnToggleLog: android.widget.Button
    private lateinit var settingsScroll: View
    private var settingsCollapsed = true
    private var logCollapsed = true

    private var webView: WebView? = null
    private var engine: CoupangWebEngine? = null

    private val ui = Handler(Looper.getMainLooper())
    private var bindingSwitch = false
    private var updating = false
    /** v2.13: 대한항공 결제·인증 화면을 보는 동안 WebView 유휴 절전을 막습니다. */
    private var kalKeepAwake = false

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        swServer = findViewById(R.id.swServer)
        tvState = findViewById(R.id.tvState)
        tvVersion = findViewById(R.id.tvVersion)
        tvIp = findViewById(R.id.tvIp)
        tvToken = findViewById(R.id.tvToken)
        tvFcm = findViewById(R.id.tvFcm)
        tvPush = findViewById(R.id.tvPush)
        tvScript = findViewById(R.id.tvScript)
        tvNaver = findViewById(R.id.tvNaver)
        tvKal = findViewById(R.id.tvKal)
        tvLog = findViewById(R.id.tvLog)
        tvUpdate = findViewById(R.id.tvUpdate)
        btnUpdate = findViewById(R.id.btnUpdate)
        tvUpdate.text = getString(R.string.update_idle)
        webContainer = findViewById(R.id.webContainer)
        tvHeaderSummary = findViewById(R.id.tvHeaderSummary)
        btnToggleSettings = findViewById(R.id.btnToggleSettings)
        btnToggleLog = findViewById(R.id.btnToggleLog)
        settingsScroll = findViewById(R.id.settingsScroll)

        val token = Prefs.ensureToken(this)
        tvToken.text = getString(R.string.token_label, token)
        tvVersion.text = getString(R.string.version_badge, BuildConfig.VERSION_NAME)

        bindingSwitch = true
        swServer.isChecked = Prefs.autoStart(this)
        bindingSwitch = false

        setupWebView()
        wireButtons()
        // v2.14: 저장된 접힘 상태 복원 (기본 = 설정·로그 모두 접힘) — 재실행해도 유지됩니다.
        applySettingsCollapsed(Prefs.settingsCollapsed(this), save = false)
        applyLogCollapsed(Prefs.logCollapsed(this), save = false)
        startFcm()

        if (Prefs.autoStart(this) && !BridgeForegroundService.isRunning) {
            startBridge()
        }
        askNotificationPermission()
        refresh()
        // v2.5: 네이버 로그인 상태를 백그라운드에서 한 번 확인해 화면에 표시합니다.
        JobRunner.submit(this) {
            NaverAuth.status()
            ui.post { refresh() }
        }
        // v2.13: 대한항공 로그인 상태(마지막 확인값 + 쿠키 이름)를 표시합니다.
        JobRunner.submit(this) {
            KalAuth.status()
            ui.post { refresh() }
        }
        // v2.13: 알림에서 대한항공 결제·인증 핸드오프로 열렸으면 해당 화면을 엽니다.
        handleKalHandoff(intent)
    }

    /** v2.13: singleTask 런치모드에서 알림·핸드오프 인텐트로 다시 들어올 때 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleKalHandoff(intent)
    }

    /** v2.13: awaiting_user_auth 핸드오프 — 대한항공 결제·인증 화면을 앱 전면 WebView 로 엽니다. */
    private fun handleKalHandoff(intent: Intent?) {
        if (intent == null || !intent.getBooleanExtra(KalAuthHandoff.EXTRA_KAL_AUTH, false)) return
        val target = engine ?: return
        val pending = BridgeState.kalPendingAuth
        val url = pending?.optString("url").orEmpty().ifBlank { KoreanAirWebEngine.HOME_URL }
        BridgeState.log("대한항공 결제·인증 화면을 엽니다: " + url)
        KoreanAirWebEngine(target).loadHandoff(url)
        collapseSettingsForWeb()
        kalKeepAwake = true
        Toast.makeText(this, R.string.kal_handoff_opened, Toast.LENGTH_LONG).show()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        BridgeState.appVisible = true
        ui.post(ticker)
        // v2.13: 대한항공 결제·인증 화면이 열려 있는 동안에는 유휴 절전(about:blank)으로 넘어가지 않게 합니다.
        if (BridgeState.kalPendingAuth != null) {
            engine?.beginWork("대한항공 결제·인증 화면")
            kalKeepAwake = true
        }
    }

    override fun onPause() {
        super.onPause()
        BridgeState.appVisible = false
        ui.removeCallbacks(ticker)
        if (kalKeepAwake) {
            engine?.endWork()
            kalKeepAwake = false
        }
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        engine?.release()
        engine = null
        val view = webView
        webView = null
        if (view != null) {
            webContainer.removeView(view)
            try {
                view.destroy()
            } catch (e: Exception) {
                // 이미 파괴된 경우 무시
            }
        }
        CoupangWebEngine.attach(null)
        super.onDestroy()
    }

    /**
     * 뒤로가기: 웹 히스토리가 있으면 웹 뒤로가기, 없으면 앱을 백그라운드로.
     * Activity 를 finish 하면 WebView 가 사라지지만, v2.0 은 FCM 푸시로 다시 깨어나므로 괜찮습니다.
     */
    @Deprecated("Activity#onBackPressed 는 API 33 부터 deprecated 이지만 동작은 그대로입니다")
    override fun onBackPressed() {
        val view = webView
        if (view != null && view.canGoBack()) {
            view.goBack()
            return
        }
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------------
    // v2.14 화면 접기/펼치기
    // ------------------------------------------------------------------

    /** 설정 패널 접힘/펼침 적용. save=true 면 SharedPreferences 에 저장해 재실행 시 유지합니다. */
    private fun applySettingsCollapsed(collapsed: Boolean, save: Boolean = true) {
        settingsCollapsed = collapsed
        if (save) Prefs.setSettingsCollapsed(this, collapsed)
        settingsScroll.visibility = if (collapsed) View.GONE else View.VISIBLE
        btnToggleSettings.text = getString(if (collapsed) R.string.settings_show else R.string.settings_hide)
    }

    /** 하단 로그창 접힘/펼침 적용. */
    private fun applyLogCollapsed(collapsed: Boolean, save: Boolean = true) {
        logCollapsed = collapsed
        if (save) Prefs.setLogCollapsed(this, collapsed)
        tvLog.visibility = if (collapsed) View.GONE else View.VISIBLE
        btnToggleLog.text = getString(if (collapsed) R.string.log_show else R.string.log_hide)
    }

    /** 페이지를 여는 버튼(쿠팡·네이버 로그인·대한항공 로그인 등)을 누르면 설정 패널을 접어 웹화면을 넓게 보여 줍니다. */
    private fun collapseSettingsForWeb() {
        if (!settingsCollapsed) applySettingsCollapsed(true)
    }

    // ------------------------------------------------------------------
    // 화면 구성
    // ------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        // 푸시로 만들어 둔 백그라운드 WebView 가 남아 있으면(작업 중이 아닐 때) 정리하고 화면용 하나만 씁니다.
        if (!JobRunner.busy) {
            WebViewHost.destroyHeadless()
        }

        val view = WebView(this)
        // v2.2: 일반 모바일 크롬 위장(UA 의 `; wv)`·`Version/4.0` 제거 + X-Requested-With 헤더 차단)과
        //      쿠팡에 필요한 WebView 설정을 헤드리스 WebView 와 같은 코드로 적용합니다.
        WebViewProfile.configure(view, "화면")

        view.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        webContainer.addView(view)

        val created = CoupangWebEngine(view)
        created.install()
        CoupangWebEngine.attach(created)
        engine = created
        webView = view
        view.loadUrl(CoupangWebEngine.HOME_URL)
        // 첫 화면도 유휴 타이머에 올려 둔다(2분 뒤 절전). 앱을 처음 열어 둔 채 방치해도 전력을 쓰지 않게.
        created.beginWork("앱 시작")
        created.endWork()
    }

    private fun wireButtons() {
        swServer.setOnCheckedChangeListener { _, checked ->
            if (bindingSwitch) return@setOnCheckedChangeListener
            Prefs.setAutoStart(this, checked)
            if (checked) startBridge() else stopBridge()
        }
        findViewById<android.widget.Button>(R.id.btnFcmRetry).setOnClickListener { startFcm() }
        findViewById<android.widget.Button>(R.id.btnScript).setOnClickListener { editScriptDialog() }
        findViewById<android.widget.Button>(R.id.btnPollNow).setOnClickListener {
            BridgeState.log("수동으로 큐 확인을 시작합니다")
            JobRunner.submitPush(this, "manual")
            Toast.makeText(this, R.string.poll_started, Toast.LENGTH_SHORT).show()
            refresh()
        }
        findViewById<android.widget.Button>(R.id.btnHome).setOnClickListener {
            engine?.loadHome()
            collapseSettingsForWeb()
        }
        findViewById<android.widget.Button>(R.id.btnCart).setOnClickListener {
            engine?.loadCart()
            collapseSettingsForWeb()
        }
        findViewById<android.widget.Button>(R.id.btnBack).setOnClickListener {
            engine?.goBack()
            collapseSettingsForWeb()
        }
        findViewById<android.widget.Button>(R.id.btnReload).setOnClickListener {
            engine?.reload()
            collapseSettingsForWeb()
        }
        // v2.14: 슬림 상단 바의 설정 패널 접기/펼치기, 하단 로그창 접기/펼치기
        btnToggleSettings.setOnClickListener { applySettingsCollapsed(!settingsCollapsed) }
        btnToggleLog.setOnClickListener { applyLogCollapsed(!logCollapsed) }
        // v2.14: 한 줄 빠른 조작 바 (쿠팡 · 네이버 · 대한항공 · ← · ↻)
        findViewById<android.widget.Button>(R.id.btnQuickCoupang).setOnClickListener {
            engine?.loadHome()
            collapseSettingsForWeb()
        }
        findViewById<android.widget.Button>(R.id.btnQuickNaver).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("네이버 쇼핑 홈 화면을 엽니다")
                NaverWebEngine(target).loadHome()
                collapseSettingsForWeb()
            }
        }
        findViewById<android.widget.Button>(R.id.btnQuickKal).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("대한항공 홈 화면을 엽니다")
                KoreanAirWebEngine(target).loadHome()
                collapseSettingsForWeb()
            }
        }
        findViewById<android.widget.Button>(R.id.btnQuickBack).setOnClickListener {
            engine?.goBack()
            collapseSettingsForWeb()
        }
        findViewById<android.widget.Button>(R.id.btnQuickReload).setOnClickListener {
            engine?.reload()
            collapseSettingsForWeb()
        }
        // v2.1: 쿠키 초기화 — 한 번 누르면 Akamai 차단 쿠키만, 길게 누르면 전체 쿠키.
        findViewById<android.widget.Button>(R.id.btnCookies).setOnClickListener {
            BridgeState.log("쿠키 초기화(차단 쿠키) 시작")
            Toast.makeText(this, R.string.cookie_block_started, Toast.LENGTH_SHORT).show()
            JobRunner.submit(this) { runCookieReset(all = false) }
            refresh()
        }
        findViewById<android.widget.Button>(R.id.btnCookies).setOnLongClickListener {
            confirmClearAllCookies()
            true
        }
        findViewById<android.widget.Button>(R.id.btnCopyToken).setOnClickListener {
            copyToken(Prefs.token(this))
        }
        findViewById<android.widget.Button>(R.id.btnRefreshIp).setOnClickListener { refresh() }
        findViewById<android.widget.Button>(R.id.btnSettings).setOnClickListener { openBatterySettings() }
        // v2.5: 네이버 로그인·상태·장바구니 (쿠팡과 같은 WebView/쿠키를 그대로 씁니다)
        findViewById<android.widget.Button>(R.id.btnNaverLogin).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("네이버 로그인 화면을 엽니다 (직접 로그인 후 쇼핑 홈으로 돌아옵니다)")
                NaverWebEngine(target).loadLogin()
                collapseSettingsForWeb()
                Toast.makeText(this, R.string.naver_login_started, Toast.LENGTH_LONG).show()
                refresh()
            }
        }
        findViewById<android.widget.Button>(R.id.btnNaverCart).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("네이버 장바구니 화면을 엽니다(로그인 필요)")
                NaverWebEngine(target).loadCart()
                collapseSettingsForWeb()
            }
        }
        findViewById<android.widget.Button>(R.id.btnNaverStatus).setOnClickListener {
            BridgeState.log("네이버 로그인·쿠키 상태 확인 시작")
            JobRunner.submit(this) {
                val out = NaverAuth.status()
                val message = out.optString("message").ifBlank { "네이버 상태 확인 완료" }
                BridgeState.lastRequest = "네이버 상태: " + message
                ui.post {
                    Toast.makeText(this, message.take(160), Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
            refresh()
        }
        // v2.13: 대한항공 로그인·홈·상태 (같은 WebView·쿠키를 그대로 씁니다)
        findViewById<android.widget.Button>(R.id.btnKalLogin).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("대한항공 로그인 화면을 엽니다 (직접 로그인)")
                KoreanAirWebEngine(target).loadLogin()
                collapseSettingsForWeb()
                Toast.makeText(this, R.string.kal_login_started, Toast.LENGTH_LONG).show()
                refresh()
            }
        }
        // v2.17: 대한항공 로그인 버튼 길게 누르기 → 자동 재로그인 자격증명 저장/삭제(Keystore 암호화)
        findViewById<android.widget.Button>(R.id.btnKalLogin).setOnLongClickListener {
            val idInput = android.widget.EditText(this).apply { hint = "대한항공 아이디" }
            val pwInput = android.widget.EditText(this).apply {
                hint = "비밀번호"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(idInput); addView(pwInput)
            }
            android.app.AlertDialog.Builder(this)
                .setTitle("대한항공 자동 재로그인")
                .setMessage(
                    if (KalCredentialStore.hasCredentials(this))
                        "저장된 자격증명이 있습니다. 새로 입력하면 교체됩니다."
                    else "세션이 풀리면 저장된 정보로 1회 자동 재로그인합니다."
                )
                .setView(box)
                .setPositiveButton("저장") { _, _ ->
                    val ok = KalCredentialStore.save(
                        this, idInput.text.toString(), pwInput.text.toString()
                    )
                    pwInput.text.clear()
                    Toast.makeText(
                        this,
                        if (ok) "자동 재로그인 정보를 저장했습니다" else "저장하지 못했습니다",
                        Toast.LENGTH_SHORT
                    ).show()
                    BridgeState.log("대한항공 자동 재로그인 정보 " + if (ok) "저장" else "저장 실패")
                }
                .setNeutralButton("삭제") { _, _ ->
                    KalCredentialStore.clear(this)
                    Toast.makeText(this, "자동 재로그인 정보를 삭제했습니다", Toast.LENGTH_SHORT).show()
                    BridgeState.log("대한항공 자동 재로그인 정보 삭제")
                }
                .setNegativeButton("취소", null)
                .show()
            true
        }
        findViewById<android.widget.Button>(R.id.btnKalHome).setOnClickListener {
            val target = engine
            if (target == null) {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
            } else {
                BridgeState.log("대한항공 홈 화면을 엽니다")
                KoreanAirWebEngine(target).loadHome()
                collapseSettingsForWeb()
            }
        }
        findViewById<android.widget.Button>(R.id.btnKalStatus).setOnClickListener {
            BridgeState.log("대한항공 로그인·회원 상태 확인 시작")
            JobRunner.submit(this) {
                val host = WebViewHost.ensureEngine(this)
                val out = if (host == null) {
                    val o = org.json.JSONObject()
                    o.put("message", "WebView 를 만들지 못했습니다")
                    o
                } else {
                    KoreanAirWebEngine(host).status(25_000L)
                }
                val message = out.optString("message").ifBlank { "대한항공 상태 확인 완료" }
                BridgeState.lastRequest = "대한항공 상태: " + message
                ui.post {
                    Toast.makeText(this, message.take(160), Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
            refresh()
        }
        findViewById<android.widget.Button>(R.id.btnClearLog).setOnClickListener {
            BridgeState.clearLog()
            refresh()
        }
        // v2.10: GitHub Releases 인앱 업데이트 확인 → 새 버전이면 APK 내려받아 설치 화면
        btnUpdate.setOnClickListener { checkForUpdate() }
    }

    // ------------------------------------------------------------------
    // v2.10 인앱 업데이트 (GitHub Releases)
    // ------------------------------------------------------------------

    /**
     * "업데이트 확인" — GitHub 의 최신 릴리즈 태그와 이 빌드의 VERSION_NAME 을 비교합니다.
     * 네트워크·파일 작업은 별도 스레드에서 하고 화면 문구·토스트로 결과를 알립니다.
     * 설치 화면은 사용자가 직접 [설치] 를 눌러야 진행됩니다(무음 설치 없음).
     */
    private fun checkForUpdate() {
        if (updating) return
        updating = true
        btnUpdate.isEnabled = false
        btnUpdate.text = getString(R.string.update_checking)
        tvUpdate.text = getString(R.string.update_checking)
        Thread {
            val message = try {
                AppUpdater.checkAndInstall(this, BuildConfig.VERSION_NAME) { status ->
                    ui.post { tvUpdate.text = status }
                }
            } catch (e: AppUpdater.UpdateException) {
                getString(R.string.update_error, e.message ?: "")
            } catch (e: Exception) {
                getString(R.string.update_error, e.message ?: e.javaClass.simpleName)
            }
            ui.post {
                tvUpdate.text = message
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                btnUpdate.isEnabled = true
                btnUpdate.text = getString(R.string.update_check)
                updating = false
                BridgeState.log("업데이트: " + message)
                refresh()
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // FCM 토큰
    // ------------------------------------------------------------------

    /** FCM 토큰을 확보하고 Apps Script 큐에 등록합니다(버튼으로 다시 시도 가능). */
    private fun startFcm() {
        val stored = Prefs.fcmToken(this)
        if (!stored.isNullOrBlank()) BridgeState.fcmToken = stored
        BridgeState.fcmError = null
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    val message = task.exception?.message ?: task.exception?.javaClass?.simpleName ?: "알 수 없음"
                    BridgeState.fcmRegistered = false
                    BridgeState.fcmError = "FCM 토큰 조회 실패: " + message
                    BridgeState.log("FCM 토큰 조회 실패: " + message)
                    refresh()
                    return@addOnCompleteListener
                }
                val token = task.result
                if (token.isNullOrBlank()) {
                    BridgeState.fcmError = "FCM 토큰이 비어 있습니다"
                    refresh()
                    return@addOnCompleteListener
                }
                Prefs.setFcmToken(this, token)
                BridgeState.fcmToken = token
                BridgeState.log("FCM 토큰 확보 (" + token.takeLast(8) + ")")
                JobRunner.submitFcmRegister(this, token)
                refresh()
            }
        } catch (t: Throwable) {
            BridgeState.fcmError = "Firebase 초기화 실패: " + (t.message ?: t.javaClass.simpleName)
            BridgeState.log("Firebase 초기화 실패: " + (t.message ?: t.javaClass.simpleName))
            refresh()
        }
    }

    // ------------------------------------------------------------------
    // 서비스 제어 (선택: 로컬 HTTP 서버)
    // ------------------------------------------------------------------

    private fun startBridge() {
        val intent = Intent(this, BridgeForegroundService::class.java)
            .setAction(BridgeForegroundService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopBridge() {
        val intent = Intent(this, BridgeForegroundService::class.java)
            .setAction(BridgeForegroundService.ACTION_STOP)
        startService(intent)
    }

    // ------------------------------------------------------------------
    // 상태 표시
    // ------------------------------------------------------------------

    private fun refresh() {
        val running = BridgeForegroundService.isRunning
        if (swServer.isChecked != running) {
            bindingSwitch = true
            swServer.isChecked = running
            bindingSwitch = false
        }

        // 상단: v2.0 의 주 통로는 FCM 입니다.
        when {
            BridgeState.fcmRegistered -> {
                tvState.text = getString(R.string.fcm_waiting)
                tvState.setTextColor(getColor(R.color.ok))
            }
            BridgeState.fcmError != null -> {
                tvState.text = getString(R.string.fcm_unregistered)
                tvState.setTextColor(getColor(R.color.warn))
            }
            else -> {
                tvState.text = getString(R.string.fcm_checking)
                tvState.setTextColor(getColor(R.color.text_secondary))
            }
        }

        val tokenTail = BridgeState.fcmToken?.takeLast(8)
        val fcmText = when {
            BridgeState.fcmRegistered && tokenTail != null ->
                getString(R.string.fcm_label_registered, tokenTail)
            BridgeState.fcmError != null ->
                getString(R.string.fcm_label_failed, BridgeState.fcmError ?: "")
            tokenTail != null -> getString(R.string.fcm_label_registered, tokenTail)
            else -> getString(R.string.fcm_label_none)
        }
        tvFcm.text = fcmText
        tvFcm.setTextColor(getColor(if (BridgeState.fcmRegistered) R.color.ok else R.color.text_secondary))

        tvPush.text = if (BridgeState.lastPushAt > 0) {
            val whenText = clock.format(Date(BridgeState.lastPushAt))
            val summary = BridgeState.lastPushSummary.ifBlank { "결과 없음" }
            getString(R.string.push_value, whenText, summary)
        } else {
            getString(R.string.push_none)
        }

        val script = Prefs.scriptUrl(this)
        val scriptLabel = try {
            val uri = Uri.parse(script)
            (uri.host ?: script) + " · " + Prefs.scriptToken(this).take(12) + "…"
        } catch (e: Exception) {
            script
        }
        tvScript.text = getString(R.string.script_label, scriptLabel)

        // v2.5: 네이버 로그인·쿠키 상태
        tvNaver.text = when (BridgeState.naverLogin) {
            true -> getString(R.string.naver_status_logged_in, BridgeState.naverCookieCount)
            false -> getString(R.string.naver_status_logged_out)
            null -> getString(R.string.naver_status_unknown)
        }
        tvNaver.setTextColor(getColor(if (BridgeState.naverLogin == true) R.color.ok else R.color.text_secondary))

        // v2.13: 대한항공 로그인·회원 상태
        tvKal.text = when (BridgeState.kalLogin) {
            true -> getString(
                R.string.kal_status_logged_in,
                BridgeState.kalMemberNameMasked ?: "회원",
                BridgeState.kalSkypassMasked ?: "—"
            )
            false -> getString(R.string.kal_status_logged_out)
            null -> getString(R.string.kal_status_unknown)
        }
        tvKal.setTextColor(getColor(if (BridgeState.kalLogin == true) R.color.ok else R.color.text_secondary))

        if (running) {
            val ip = Net.primaryTailscale()
            if (ip != null) {
                tvIp.text = getString(R.string.ip_value, ip, Prefs.port(this))
                tvIp.setTextColor(getColor(R.color.text_primary))
            } else {
                tvIp.text = getString(R.string.ip_missing)
                tvIp.setTextColor(getColor(R.color.warn))
            }
        } else {
            tvIp.text = getString(R.string.server_off_hint)
            tvIp.setTextColor(getColor(R.color.text_secondary))
        }

        tvLog.text = BridgeState.logText()

        // v2.14: 슬림 상단 바 상태 요약 — 버전 · FCM · 대한항공 한 줄
        val fcmShort = when {
            BridgeState.fcmRegistered -> getString(R.string.header_fcm_waiting)
            BridgeState.fcmError != null -> getString(R.string.header_fcm_error)
            else -> getString(R.string.header_fcm_checking)
        }
        val kalShort = when (BridgeState.kalLogin) {
            true -> getString(R.string.header_kal_logged_in)
            false -> getString(R.string.header_kal_logged_out)
            null -> getString(R.string.header_kal_unknown)
        }
        tvHeaderSummary.text = getString(R.string.header_summary, BuildConfig.VERSION_NAME, fcmShort, kalShort)
    }

    /**
     * 쿠키 초기화 실행 (백그라운드 스레드에서 호출).
     *  all=false → Akamai 차단 쿠키만(로그인 유지) / all=true → 전체 쿠키(로그인 풀림).
     * SharedPreferences(앱 토큰·디바이스 설정)는 어느 쪽도 건드리지 않습니다.
     */
    private fun runCookieReset(all: Boolean) {
        val target = CoupangWebEngine.current
        if (target == null) {
            BridgeState.log("쿠키 초기화 실패: WebView 가 없습니다(앱을 다시 열어 주세요)")
            ui.post {
                Toast.makeText(this, R.string.cookie_no_webview, Toast.LENGTH_SHORT).show()
                refresh()
            }
            return
        }
        val out = try {
            if (all) target.clearAllCookies() else target.clearBlockCookies()
        } catch (t: Throwable) {
            BridgeState.log("쿠키 초기화 오류: " + (t.message ?: t.javaClass.simpleName))
            ui.post { refresh() }
            return
        }
        val message = out.optString("message").ifBlank {
            if (out.optBoolean("ok")) "쿠키 초기화 완료" else out.optString("error", "쿠키 초기화 실패")
        }
        BridgeState.lastRequest = "쿠키 초기화: " + message
        ui.post {
            Toast.makeText(this, message.take(140), Toast.LENGTH_LONG).show()
            refresh()
        }
    }

    /** 길게 누르기: 전체 쿠키 초기화는 쿠팡 로그인까지 지우므로 한 번 묻습니다. */
    private fun confirmClearAllCookies() {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.cookie_all_title)
            .setMessage(R.string.cookie_all_message)
            .setPositiveButton(R.string.cookie_all_ok) { _, _ ->
                BridgeState.log("쿠키 초기화(전체) 시작")
                Toast.makeText(this, R.string.cookie_all_started, Toast.LENGTH_SHORT).show()
                JobRunner.submit(this) { runCookieReset(all = true) }
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyToken(token: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("coupang bridge token", token))
        Toast.makeText(this, R.string.token_copied, Toast.LENGTH_SHORT).show()
    }

    /** Apps Script 큐 주소·토큰을 화면에서 확인/수정합니다. */
    private fun editScriptDialog() {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val urlField = android.widget.EditText(this).apply {
            setText(Prefs.scriptUrl(this@MainActivity))
            hint = getString(R.string.script_url_hint)
            setSingleLine(true)
            textSize = 12f
        }
        val tokenField = android.widget.EditText(this).apply {
            setText(Prefs.scriptToken(this@MainActivity))
            hint = getString(R.string.script_token_hint)
            setSingleLine(true)
            textSize = 12f
        }
        box.addView(urlField)
        box.addView(tokenField)

        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.script_dialog_title)
            .setView(box)
            .setPositiveButton(R.string.script_dialog_save) { _, _ ->
                val url = urlField.text.toString().trim()
                val tok = tokenField.text.toString().trim()
                if (url.isNotBlank()) Prefs.setScriptUrl(this, url)
                if (tok.isNotBlank()) Prefs.setScriptToken(this, tok)
                BridgeState.fcmRegistered = false
                Toast.makeText(this, R.string.script_saved, Toast.LENGTH_SHORT).show()
                startFcm()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            } catch (e2: Exception) {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val REQ_NOTIFICATIONS = 4101
    }
}
