package com.hoeunworks.coupangbridge

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

/**
 * v2.0 부터 FCM 푸시만으로 프로세스가 시작될 수 있어 Application 진입점을 둡니다.
 * (여기서 무거운 초기화는 하지 않습니다 — 앱이 푸시로 깨어날 때 빠르게 움직이기 위함)
 */
class BridgeApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        createPushChannel()
    }

    /** notification 페이로드가 와도 앱이 죽지 않도록 조용한 기본 채널을 만들어 둡니다(알림은 쓰지 않음). */
    private fun createPushChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_PUSH) == null) {
                val channel = NotificationChannel(
                    CHANNEL_PUSH,
                    getString(R.string.push_channel_name),
                    NotificationManager.IMPORTANCE_MIN
                )
                channel.description = getString(R.string.push_channel_description)
                channel.setShowBadge(false)
                manager.createNotificationChannel(channel)
            }
        } catch (t: Throwable) {
            // 채널 생성 실패는 치명적이지 않습니다.
        }
    }

    companion object {
        /** AndroidManifest 의 default_notification_channel_id 와 같은 값 */
        const val CHANNEL_PUSH = "bridge_push"

        @Volatile
        lateinit var instance: BridgeApplication
            private set
    }
}
