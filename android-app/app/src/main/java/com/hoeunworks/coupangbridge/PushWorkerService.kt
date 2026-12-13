package com.hoeunworks.coupangbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * v2.4: FCM 푸시로 받은 작업이 **도는 동안만** 유지하는 짧은 포그라운드 서비스.
 *
 * 실기기 v2.3 테스트(0068 `product 6525861606`)에서, 화면이 꺼진 채 백그라운드로 내려가면
 * 삼성 One UI/Doze 의 백그라운드 네트워크 제한이 WebView 의 네트워크를 끊어
 * `chrome-error://chromewebdata/`(제목 "웹페이지를 사용할 수 없음")로 착지했고, 70초 마감까지
 * 기다린 뒤에야 `load_timeout` 으로 보고됐습니다.
 *
 * 그래서 푸시를 받으면 JobRunner 를 부르기 전에 이 서비스를 `startForegroundService` 로 띄웁니다.
 * - 앱이 곧바로(5초 안에) `startForeground()` 를 불러야 하므로 `onStartCommand` 첫 줄에서 호출합니다.
 * - 선언한 형식은 `shortService`(API 34) — 별도 권한이 필요 없고, 시스템이 최대 3분 뒤 스스로 멈춥니다.
 * - 알림은 `IMPORTANCE_LOW` 조용한 채널이라 소리·진동이 없고, 작업이 끝나면 `stopSelf()` 로 즉시 사라집니다.
 * - 백그라운드에서의 포그라운드 서비스 시작은 Android 12+ 에서 제한되므로
 *   (`ForegroundServiceStartNotAllowedException`) `start()` 가 예외를 삼키고 false 를 돌려주고,
 *   CoupangFcmService 는 그대로 기존 `JobRunner.submitPush` 경로로 진행합니다(폴백).
 */
class PushWorkerService : Service() {

    companion object {
        private const val TAG = "PushWorkerService"

        const val ACTION_START = "com.hoeunworks.coupangbridge.action.PUSH_WORK_START"
        const val EXTRA_SOURCE = "source"

        /** 조용한(낮은 중요도) 알림 채널 — v2.4 */
        const val CHANNEL_ID = "bridge_push_work"
        const val NOTIFICATION_ID = 4102

        /**
         * 안전장치: JobRunner 가 어떤 이유로 stop 을 부르지 못해도 150초 뒤에는 스스로 끝납니다.
         * (푸시 예산 80초 + 결과 보고 재시도 12초 안쪽, shortService 시스템 한도 3분보다 짧게)
         */
        private const val WATCHDOG_MS = 150_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * 푸시를 받은 직후 호출합니다. 성공하면 `isRunning` 이 true 가 되고,
         * 실패(백그라운드 시작 금지 등)하면 false 를 돌려주며 예외를 밖으로 던지지 않습니다.
         */
        fun start(context: Context, source: String): Boolean {
            val app = context.applicationContext
            val intent = Intent(app, PushWorkerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SOURCE, source)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                true
            } catch (t: Throwable) {
                // Android 12+ 백그라운드 FGS 시작 금지, 서비스 제한(OEM) 등 — 작업은 기존 경로로 계속합니다.
                Log.w(TAG, "포그라운드 서비스 시작 거부: " + t.javaClass.simpleName + " / " + t.message)
                BridgeState.log("작업용 포그라운드 서비스 시작 불가(" + t.javaClass.simpleName + ") → 기존 푸시 처리로 진행")
                false
            }
        }

        /** 작업이 끝났을 때 JobRunner 가 호출합니다. */
        fun stop(context: Context) {
            val app = context.applicationContext
            try {
                app.stopService(Intent(app, PushWorkerService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "포그라운드 서비스 종료 실패: " + t.message)
            }
        }
    }

    private val watchdog = Handler(Looper.getMainLooper())
    private val stopTask = Runnable {
        BridgeState.log("작업용 포그라운드 서비스 안전 종료(150초)")
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val source = intent?.getStringExtra(EXTRA_SOURCE) ?: "push"
        if (intent?.action != null && intent.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        // startForegroundService 뒤 5초 안에 반드시 startForeground 를 불러야 합니다(ANR/예외 방지).
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        BridgeState.foregroundWorker = true
        BridgeState.log("작업용 포그라운드 서비스 유지 (" + source + ") — 백그라운드 네트워크 차단 방지")
        watchdog.removeCallbacks(stopTask)
        watchdog.postDelayed(stopTask, WATCHDOG_MS)
        // 푸시 하나를 처리하는 동안만 살아 있으면 되므로 시스템이 다시 띄우지 않게 합니다.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        watchdog.removeCallbacks(stopTask)
        isRunning = false
        BridgeState.foregroundWorker = false
        BridgeState.log("작업용 포그라운드 서비스 종료")
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // 포그라운드 / 알림
    // ------------------------------------------------------------------

    private fun enterForeground(): Boolean {
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14: 선언한 형식(shortService)을 명시합니다. 선언과 다르면 예외가 납니다.
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground 실패: " + t.javaClass.simpleName + " / " + t.message)
            BridgeState.log("포그라운드 전환 실패(" + t.javaClass.simpleName + ") → 기존 푸시 처리로 진행")
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.worker_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
                channel.description = getString(R.string.worker_channel_description)
                channel.setShowBadge(false)
                channel.enableVibration(false)
                channel.setSound(null, null)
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

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return newBuilder()
            .setContentTitle(getString(R.string.worker_notification_title))
            .setContentText(getString(R.string.worker_notification_text))
            .setSmallIcon(R.drawable.ic_bridge)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSound(null)
            .setContentIntent(pending)
            .build()
    }
}
