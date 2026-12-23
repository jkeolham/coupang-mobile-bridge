package com.hoeunworks.coupangbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * v2.13 — 대한항공 결제·발권 사용자 인증 핸드오프.
 *
 * `kal_issue` 가 `status: "awaiting_user_auth"` 로 끝나면 JobRunner 가 이 객체를 부릅니다.
 *   ① 앱 전면(MainActivity)으로 대한항공 WebView 를 띄워 사용자가 카드 입력·3DS·간편인증·보안키패드를
 *      직접 마칩니다. (`EXTRA_KAL_AUTH` 인텐트 → MainActivity 가 `BridgeState.kalPendingAuth.url` 을 엽니다.)
 *   ② 알림(채널 `kal_auth`, 중요도 HIGH)을 띄워 앱을 다시 열 수 있게 합니다.
 *   ③ 발권 완료(`status: "ticketed"`)를 확인하면 [clear] 로 알림을 지웁니다.
 *
 * 알림과 인텐트에는 URL·금액 요약 같은 비민감 정보만 싣고, 카드·비밀번호 값은 절대 싣지 않습니다.
 */
object KalAuthHandoff {

    private const val TAG = "KalAuthHandoff"

    const val CHANNEL_ID = "kal_auth"
    const val NOTIFICATION_ID = 4103
    const val EXTRA_KAL_AUTH = "kal_auth"

    /** 엔진이 돌려준 awaiting_user_auth 결과로 알림 + 앱 전면 이동을 실행합니다. */
    fun request(context: Context, out: JSONObject) {
        val app = context.applicationContext
        try {
            createChannel(app)
            notifyUser(app, out)
            bringToFront(app)
        } catch (t: Throwable) {
            Log.w(TAG, "대한항공 핸드오프 실패: " + t.message)
        }
    }

    /** 발권 완료 등으로 더 이상 사용자 인증이 필요 없을 때 알림을 지웁니다. */
    fun clear(context: Context) {
        try {
            val manager = context.applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (t: Throwable) {
            Log.w(TAG, "대한항공 알림 해제 실패: " + t.message)
        }
    }

    private fun createChannel(app: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    app.getString(R.string.kal_auth_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                )
                channel.description = app.getString(R.string.kal_auth_channel_description)
                channel.enableVibration(true)
                manager.createNotificationChannel(channel)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun notifyUser(app: Context, out: JSONObject) {
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(app, MainActivity::class.java).apply {
            putExtra(EXTRA_KAL_AUTH, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            app, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        var text = app.getString(R.string.kal_auth_notification_text)
        val amount = out.optString("final_amount_text").trim()
        if (amount.isNotBlank()) {
            text = text + " (" + amount + ")"
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(app, CHANNEL_ID)
        } else {
            Notification.Builder(app)
        }
        val n = builder
            .setContentTitle(app.getString(R.string.kal_auth_notification_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_bridge)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, n)
        } catch (t: Throwable) {
            Log.w(TAG, "대한항공 알림 표시 실패: " + t.message)
        }
    }

    private fun bringToFront(app: Context) {
        val intent = Intent(app, MainActivity::class.java).apply {
            putExtra(EXTRA_KAL_AUTH, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        try {
            app.startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "대한항공 앱 전면 이동 실패: " + t.message)
        }
    }
}
