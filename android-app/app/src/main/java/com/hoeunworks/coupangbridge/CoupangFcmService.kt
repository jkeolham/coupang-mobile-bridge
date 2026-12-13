package com.hoeunworks.coupangbridge

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM 푸시로 깨어나 Apps Script 큐를 처리하는 서비스 (v2.0).
 *
 * · data 메시지 하나를 받으면 곧바로 JobRunner 로 넘깁니다.
 *   JobRunner 가 PARTIAL_WAKE_LOCK(최대 90초)을 잡고, 단일 스레드에서
 *   poll → 작업 실행 → complete 를 끝낸 뒤 WakeLock 을 놓고 WebView 를 정리합니다.
 * · 알림(POST_NOTIFICATIONS) 권한이 없어도 data 메시지는 수신됩니다.
 *   그래서 이 앱은 사용자에게 알림을 띄우지 않고 조용히 일만 합니다.
 * · notification 메시지(알림 페이로드)도 오면 본문을 로그에만 남기고 큐를 확인합니다.
 */
class CoupangFcmService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "CoupangFcmService"
    }

    /** 토큰이 새로 발급/갱신될 때 */
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "새 FCM 토큰: " + token.takeLast(8))
        Prefs.setFcmToken(this, token)
        BridgeState.fcmToken = token
        BridgeState.log("FCM 토큰 갱신 (" + token.takeLast(8) + ")")
        JobRunner.submitFcmRegister(this, token)
    }

    /** 푸시 도착 */
    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        val action = data["action"] ?: data["type"] ?: ""
        Log.i(TAG, "푸시 수신: from=" + message.from + " action=" + action + " data=" + data.keys)
        val source = when {
            action.isNotBlank() -> action
            data.containsKey("job_id") -> "job:" + data["job_id"]
            else -> "wake"
        }

        // v2.4: 화면이 꺼진 백그라운드에서 Android(Doze / One UI 백그라운드 네트워크 제한)가
        //   WebView 의 네트워크를 끊어 chrome-error://chromewebdata/ 로 떨어지던 문제 대응.
        //   작업이 도는 동안만 짧은 포그라운드 서비스(shortService)를 띄워 프로세스와 네트워크를
        //   유지하고, JobRunner 가 끝나면 그 서비스가 즉시 stopSelf() 합니다.
        //   · high priority 푸시는 Android 12+ 에서도 FGS 시작이 허용되는 예외입니다.
        //   · 일반 priority 이거나 앱이 화면에 보이는 경우에도 시도하되, 거부되면(예외) 조용히
        //     기존 JobRunner.submitPush 경로로 폴백합니다(작업 자체는 그대로 수행).
        val high = message.priority == RemoteMessage.PRIORITY_HIGH
        if (high || BridgeState.appVisible) {
            val started = PushWorkerService.start(this, source)
            if (!started) {
                Log.w(TAG, "포그라운드 서비스 없이 진행(high=" + high + ")")
            }
        } else {
            BridgeState.log("일반 priority 푸시(" + source + ") — 포그라운드 서비스 없이 처리")
        }

        // WebView 네트워크 작업은 수십 초가 걸릴 수 있어 여기서 기다리지 않고 작업 스레드로 넘깁니다.
        JobRunner.submitPush(this, source)
    }
}
