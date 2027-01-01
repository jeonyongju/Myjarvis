package com.example.myjarvis

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object GeminiTts {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    fun stop() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
    }

    /** 백그라운드에서 WAV 생성 후 메인 스레드에서 재생. 실패 시 원인을 길게 표시하고 설정에도 저장 */
    fun speak(
        context: Context,
        apiKey: String,
        text: String,
        voiceName: String,
        stylePrompt: String,
        onDone: () -> Unit,
        onFail: () -> Unit
    ) {
        val prefs = context.getSharedPreferences("myjarvis_prefs", Context.MODE_PRIVATE)
        if (apiKey.isBlank()) {
            prefs.edit().putString("last_tts_err", "API 키가 비어 있음").apply()
            mainHandler.post(onFail)
            return
        }
        Thread {
            val attempts = listOf(
                Triple("gemini-3.8-flash-tts", true, true),
                Triple("gemini-3.8-flash-lite-tts", false, true),
                Triple("gemini-3.8-flash-lite-tts", false, false)
            )
            var lastErr = "알 수 없는 오류"
            var wavBytes: ByteArray? = null
            for ((model, useStyle, useLang) in attempts) {
                val res = runCatching { fetchWav(model, apiKey, text, voiceName, stylePrompt, useStyle, useLang) }
                if (res.isSuccess) {
                    wavBytes = res.getOrNull()
                    prefs.edit().putString("last_tts_err", "정상 ($model)").apply()
                    break
                } else {
                    lastErr = res.exceptionOrNull()?.message?.take(140).orEmpty().ifBlank { "$model 실패" }
                }
            }
            if (wavBytes == null || wavBytes.isEmpty()) {
                val errMsg = lastErr
                prefs.edit().putString("last_tts_err", errMsg).apply()
                mainHandler.post {
                    Toast.makeText(context, "TTS 오류: $errMsg", Toast.LENGTH_LONG).show()
                    onFail()
                }
                return@Thread
            }
            val file = File(context.cacheDir, "jarvis_tts.wav")
            val saved = runCatching { file.writeBytes(wavBytes) }.isSuccess
            if (!saved) {
                prefs.edit().putString("last_tts_err", "임시 WAV 저장 실패").apply()
                mainHandler.post(onFail)
                return@Thread
            }
            mainHandler.post {
                stop()
                runCatching {
                    player = MediaPlayer().apply {
                        setDataSource(file.absolutePath)
                        setOnCompletionListener {
                            stop()
                            onDone()
                        }
                        setOnErrorListener { _, what, extra ->
                            prefs.edit().putString("last_tts_err", "재생 오류 ($what/$extra)").apply()
                            stop()
                            onFail()
                            true
                        }
                        prepare()
                        start()
                    }
                }.onFailure { e ->
                    prefs.edit().putString("last_tts_err", "재생 실패: ${e.message?.take(60)}").apply()
                    stop()
                    onFail()
                }
            }
        }.start()
    }

    private fun fetchWav(
        model: String,
        apiKey: String,
        text: String,
        voiceName: String,
        stylePrompt: String,
        useStyle: Boolean,
        useLang: Boolean
    ): ByteArray {
        val part = JSONObject().put("text", text)
        if (useStyle) {
            part.put("speechMetadata", JSONObject().put("style", stylePrompt))
        }
        val speechConfig = JSONObject()
            .put("voiceConfig", JSONObject().put("voice", voiceName))
        if (useLang) {
            speechConfig.put("languageCode", "ko-KR")
        }

        val body = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(part))
            ))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", speechConfig)
            )

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 12000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                val msg = runCatching {
                    JSONObject(errBody).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("").ifBlank { errBody }
                    .replace("\n", " ").trim().take(80)
                error("HTTP $code $model · $msg")
            }

            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val parts = json.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val b64 = (0 until parts.length())
                .mapNotNull { parts.getJSONObject(it).optJSONObject("inlineData")?.optString("data") }
                .firstOrNull { it.isNotBlank() }
                ?: error("오디오 데이터 없음")
            return Base64.decode(b64, Base64.DEFAULT)
        } finally {
            conn.disconnect()
        }
    }
}
