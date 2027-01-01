package com.example.myjarvis

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MessageListenerService : NotificationListenerService() {

    companion object {
        /** MainActivity가 화면에 있을 때만 연결됨 */
        var onMessage: ((String) -> Unit)? = null

        private val APPS = setOf(
            "com.kakao.talk",
            "com.samsung.android.messaging",
            "com.google.android.apps.messaging"
        )
    }

    private var lastMessage = ""

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in APPS) return
        val notification = sbn.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val sender = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (sender.isBlank() || body.isBlank()) return
        val safeBody = body.replace(Regex("\\b\\d{4,8}\\b"), "인증번호")

        val key = "${sbn.key}|${notification.`when`}|$safeBody"
        if (key == lastMessage) return // 같은 알림 반복 방지
        lastMessage = key

        onMessage?.invoke("${sender}님의 메시지. $safeBody")
    }
}
