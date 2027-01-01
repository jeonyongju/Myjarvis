package com.example.myjarvis

import android.content.Context
import org.json.JSONArray

/**
 * 간단한 로컬 장기 기억 저장소 (open-jarvis의 Graphify 메모리 개념을 경량화).
 * 비밀번호·카드번호·주민번호 등 민감 정보는 저장하지 않음.
 */
object MemoryStore {
    private const val PREFS = "myjarvis_prefs"
    private const val KEY = "long_term_memories"
    private const val MAX_ITEMS = 40

    private val BLOCKED = listOf("비밀번호", "비번", "카드번호", "주민번호", "계좌번호", "인증번호", "cvc", "pin")

    fun list(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    fun add(context: Context, note: String): String {
        val clean = note.trim().take(120)
        if (clean.length < 2) return "기억할 내용을 조금 더 자세히 말해 줘."
        if (BLOCKED.any { clean.contains(it, ignoreCase = true) }) {
            return "보안상 비밀번호나 금융 정보는 장기 기억에 저장하지 않을게."
        }
        val items = list(context).toMutableList()
        items.removeAll { it.equals(clean, ignoreCase = true) }
        items.add(clean)
        while (items.size > MAX_ITEMS) items.removeAt(0)
        save(context, items)
        return "기억해 뒀어. $clean"
    }

    fun removeMatching(context: Context, query: String): String {
        val q = query.trim().lowercase()
        val items = list(context).toMutableList()
        if (q.isBlank() || q == "전체" || q == "다") {
            save(context, emptyList())
            return "장기 기억을 모두 지웠어."
        }
        val removed = items.filter { it.lowercase().contains(q) }
        if (removed.isEmpty()) return "$query 관련 기억을 찾지 못했어."
        items.removeAll { it.lowercase().contains(q) }
        save(context, items)
        return "${removed.size}개 기억을 지웠어."
    }

    fun summaryText(context: Context): String {
        val items = list(context)
        if (items.isEmpty()) return "아직 저장된 기억이 없어."
        return "기억하고 있는 내용은 ${items.size}개야. " + items.takeLast(5).joinToString(". ")
    }

    fun promptBlock(context: Context): String {
        val items = list(context)
        if (items.isEmpty()) return ""
        return "\n[사용자에 대해 기억할 것]\n" + items.joinToString("\n") { "- $it" }
    }

    private fun save(context: Context, items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }
}
