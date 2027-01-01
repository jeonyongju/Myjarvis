package com.example.myjarvis

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object GeminiTts {
    private val MODELS = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    fun stop() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
    }

    /** 백그라운드에서 WAV 생성 후 메인 스레드에서 재생. 실패 시 onFail() 호출(로컬 TTS fallback용) */
    fun speak(
        context: Context,
        apiKey: String,
        text: String,
        voiceName: String,
        stylePrompt: String,
        onDone: () -> Unit,
        onFail: () -> Unit
    ) {
        if (apiKey.isBlank()) {
            mainHandler.post(onFail)
            return
        }
        Thread {
            val wavBytes = MODELS.firstNotNullOfOrNull { model ->
                runCatching { fetchWav(model, apiKey, text, voiceName, stylePrompt) }.getOrNull()
            }
            if (wavBytes == null || wavBytes.isEmpty()) {
                mainHandler.post(onFail)
                return@Thread
            }
            val file = File(context.cacheDir, "jarvis_tts.wav")
            val saved = runCatching { file.writeBytes(wavBytes) }.isSuccess
            if (!saved) {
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
                        setOnErrorListener { _, _, _ ->
                            stop()
                            onFail()
                            true
                        }
                        prepare()
                        start()
                    }
                }.onFailure {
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
        stylePrompt: String
    ): ByteArray {
        val part = JSONObject()
            .put("text", text)
            .put("speechMetadata", JSONObject().put("style", stylePrompt))

        val body = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(part))
            ))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject()
                    .put("voiceConfig", JSONObject().put("voice", voiceName))
                )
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
            check(conn.responseCode in 200..299) { "$model HTTP ${conn.responseCode}" }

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
