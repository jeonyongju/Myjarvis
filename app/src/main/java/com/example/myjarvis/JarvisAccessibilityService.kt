package com.example.myjarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null

        private val BLOCKED_WORDS = listOf(
            "결제", "송금", "이체", "구매", "주문", "결재", "출금",
            "삭제", "탈퇴", "지우기", "비밀번호", "비번", "카드번호",
            "인증번호", "주민번호", "전송", "보내기"
        )

        fun isSensitiveLabel(label: String): Boolean =
            BLOCKED_WORDS.any { label.contains(it, ignoreCase = true) }
    }

    data class NodeItem(val id: Int, val label: String, val clickable: Boolean, val editable: Boolean, val node: AccessibilityNodeInfo)

    private var lastItems: List<NodeItem> = emptyList()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand reading keeps battery usage tiny
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun readScreen(): Pair<String, String> {
        val root = rootInActiveWindow ?: return "" to "현재 화면을 읽지 못했어."
        val pkg = root.packageName?.toString().orEmpty()
        val items = mutableListOf<NodeItem>()
        val sb = StringBuilder()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || items.size >= 80) return
            val rawText = when {
                node.isPassword -> "[비밀번호 칸]"
                !node.text.isNullOrBlank() -> node.text.toString().trim()
                !node.contentDescription.isNullOrBlank() -> node.contentDescription.toString().trim()
                else -> ""
            }
            val interactive = node.isClickable || node.isEditable
            if (rawText.isNotEmpty() || interactive) {
                val id = items.size + 1
                val clean = rawText.replace("\n", " ").take(40)
                if (clean.isNotEmpty() || node.isEditable) {
                    items.add(NodeItem(id, clean, node.isClickable, node.isEditable, node))
                    val tag = buildString {
                        if (node.isClickable) append(" 클릭")
                        if (node.isEditable) append(" 입력")
                    }
                    sb.append("[$id] $clean$tag\n")
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }
        walk(root)
        lastItems = items
        return pkg to sb.toString().ifBlank { "화면에 읽을 글자가 없어." }
    }

    fun clickById(id: Int): Boolean {
        val item = lastItems.firstOrNull { it.id == id } ?: return false
        if (isSensitiveLabel(item.label)) return false
        return clickNode(item.node)
    }

    fun clickByText(query: String): Boolean {
        if (isSensitiveLabel(query)) return false
        readScreen()
        val q = query.replace(" ", "").lowercase()
        val item = lastItems.firstOrNull { it.label.replace(" ", "").lowercase() == q }
            ?: lastItems.firstOrNull { q.length >= 1 && it.label.replace(" ", "").lowercase().contains(q) }
            ?: return false
        if (isSensitiveLabel(item.label)) return false
        return clickNode(item.node)
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun typeById(id: Int, text: String): Boolean {
        val item = lastItems.firstOrNull { it.id == id } ?: return false
        if (item.node.isPassword || isSensitiveLabel(item.label)) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return item.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(down: Boolean): Boolean {
        val metrics = resources.displayMetrics
        val cx = metrics.widthPixels / 2f
        val startY = if (down) metrics.heightPixels * 0.75f else metrics.heightPixels * 0.30f
        val endY = if (down) metrics.heightPixels * 0.25f else metrics.heightPixels * 0.75f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * 현재 화면을 캡처해 최대 폭 960px JPEG 바이트로 반환 (Android 11 / API 30+).
     * 비밀번호·카드·인증번호 등 민감 화면은 보안상 캡처를 거부하고 null 반환.
     */
    fun captureScreenJpeg(callback: (ByteArray?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null, "Android 11 이상에서만 화면 캡처를 지원해.")
            return
        }
        val (_, screenText) = readScreen()
        val sensitiveWords = listOf("[비밀번호 칸]", "비밀번호", "카드번호", "인증번호", "주민번호", "cvc", "CVC")
        if (sensitiveWords.any { screenText.contains(it, ignoreCase = true) }) {
            callback(null, "보안상 비밀번호나 인증 정보가 보이는 화면은 캡처하지 않을게.")
            return
        }
        runCatching {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hb = screenshot.hardwareBuffer
                        val cs = screenshot.colorSpace
                        val raw = runCatching { Bitmap.wrapHardwareBuffer(hb, cs) }.getOrNull()
                        if (raw == null) {
                            runCatching { hb.close() }
                            callback(null, "화면 이미지를 변환하지 못했어.")
                            return
                        }
                        val sw = runCatching { raw.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                        runCatching { hb.close() }
                        if (sw == null) {
                            callback(null, "화면 복사에 실패했어.")
                            return
                        }
                        val maxW = 960
                        val scaled = if (sw.width > maxW) {
                            val h = (sw.height.toFloat() * maxW / sw.width).toInt().coerceAtLeast(1)
                            Bitmap.createScaledBitmap(sw, maxW, h, true)
                        } else sw
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
                        if (scaled !== sw) scaled.recycle()
                        sw.recycle()
                        callback(out.toByteArray(), null)
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null, "화면 캡처 실패 (코드 $errorCode). 보안 화면이거나 캡처 권한을 확인해 줘.")
                    }
                }
            )
        }.onFailure { e ->
            callback(null, "화면 캡처 오류: ${e.message}")
        }
    }
}
