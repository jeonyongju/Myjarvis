package com.example.myjarvis

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Gemini {
    private val MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-4-hydrogen")

    /** 백그라운드 스레드에서 호출할 것. messages는 (role, text) 목록 */
    fun ask(key: String, system: String, messages: List<Pair<String, String>>): Result<String> {
        var result: Result<String> = Result.failure(Exception("모델 없음"))
        for (model in MODELS) {
            result = runCatching { call(model, key, system, messages, useSearch = true) }
            if (result.isSuccess) break
            result = runCatching { call(model, key, system, messages, useSearch = false) }
            if (result.isSuccess) break
        }
        return result
    }

    private fun parts(text: String) = JSONArray().put(JSONObject().put("text", text))

    private fun call(
        model: String, key: String, system: String, messages: List<Pair<String, String>>,
        useSearch: Boolean = false
    ): String {
        val contents = JSONArray()
        messages.forEach { (role, text) ->
            contents.put(JSONObject().put("role", role).put("parts", parts(text)))
        }
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", parts(system)))
            .put("contents", contents)
        if (useSearch) {
            body.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("x-goog-api-key", key)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            check(conn.responseCode in 200..299) { "$model HTTP ${conn.responseCode}" }

            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val out = json.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val answer = (0 until out.length())
                .map { out.getJSONObject(it) }
                .filterNot { it.optBoolean("thought") }
                .joinToString("") { it.optString("text") }
                .replace("*", "")
                .replace("#", "")
                .replace(Regex("https?://\\S+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            check(answer.isNotEmpty()) { "빈 응답" }
            return answer
        } finally {
            conn.disconnect()
        }
    }
}
