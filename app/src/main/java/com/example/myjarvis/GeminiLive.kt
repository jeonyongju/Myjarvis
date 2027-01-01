package com.example.myjarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google AI Studio Gemini Live 1 (gemini-live-1) WebSocket 실시간 음성 클라이언트.
 * 무료 티어(2026-12-16 GA)로 BidiGenerateContent에 연결해 24kHz PCM 음성과 텍스트 자막을 스트리밍 재생.
 */
object GeminiLive {
    private const val MODEL = "models/gemini-live-1"
    private const val SAMPLE_RATE = 24000
    private val mainHandler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeSessionId = 0L

    fun stop() {
        activeSessionId++
        val ws = activeWs
        activeWs = null
        runCatching { ws?.close(1000, "stopped") }
        runCatching { ws?.cancel() }

        val tr = activeTrack
        activeTrack = null
        runCatching {
            tr?.pause()
            tr?.flush()
            tr?.stop()
            tr?.release()
        }
    }

    /**
     * 질문 텍스트를 Gemini Live 1 세션으로 보내 실시간 음성 재생 + 자막 콜백.
     * 실패 시 onFail(사유) 호출 -> 기존 Gemini.ask + EdgeTts로 자동 전환.
     */
    fun askAndSpeak(
        context: Context,
        apiKey: String,
        systemPrompt: String,
        voiceName: String,
        userText: String,
        imageJpeg: ByteArray? = null,
        onTranscript: (String) -> Unit,
        onDone: (String) -> Unit,
        onFail: (String) -> Unit
    ) {
        stop()
        val key = apiKey.trim()
        if (key.isBlank()) {
            onFail("API 키 없음")
            return
        }

        val sessionId = ++activeSessionId
        val finished = AtomicBoolean(false)
        val setupSent = AtomicBoolean(false)
        val transcriptBuf = StringBuilder()
        val audioReceived = AtomicBoolean(false)
        val prefs = context.getSharedPreferences("myjarvis_prefs", Context.MODE_PRIVATE)

        fun finishOk(finalText: String) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post {
                if (sessionId != activeSessionId) return@post
                val ws = activeWs
                activeWs = null
                runCatching { ws?.close(1000, "done") }
                // AudioTrack 마지막 버퍼가 잘리지 않도록 살짝 대기 후 정리
                mainHandler.postDelayed({
                    if (sessionId == activeSessionId) {
                        val tr = activeTrack
                        activeTrack = null
                        runCatching {
                            tr?.stop()
                            tr?.release()
                        }
                    }
                    onDone(finalText)
                }, 400)
            }
        }

        fun finishFail(reason: String) {
            if (!finished.compareAndSet(false, true)) return
            prefs.edit().putString("last_live_err", reason.take(180)).apply()
            mainHandler.post {
                if (sessionId != activeSessionId) return@post
                stop()
                onFail(reason)
            }
        }

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        if (track == null) {
            finishFail("AudioTrack 생성 실패")
            return
        }
        activeTrack = track
        runCatching { track.play() }

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$key"
        val req = Request.Builder().url(url).build()

        // 최대 25초 타임아웃 보호
        mainHandler.postDelayed({
            if (sessionId == activeSessionId && !finished.get() && !audioReceived.get()) {
                finishFail("응답 시간 초과")
            }
        }, 25000)

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (sessionId != activeSessionId) {
                    webSocket.close(1000, "stale")
                    return
                }
                val setup = JSONObject().put(
                    "setup", JSONObject()
                        .put("model", MODEL)
                        .put(
                            "generationConfig", JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put(
                                    "speechConfig", JSONObject().put(
                                        "voiceConfig", JSONObject().put(
                                            "prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)
                                        )
                                    )
                                )
                        )
                        .put("outputAudioTranscription", JSONObject())
                        .put(
                            "systemInstruction", JSONObject().put(
                                "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
                            )
                        )
                )
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (sessionId != activeSessionId || finished.get()) return
                runCatching {
                    val obj = JSONObject(text)

                    if (obj.has("setupComplete") && setupSent.compareAndSet(false, true)) {
                        val parts = JSONArray()
                        if (imageJpeg != null && imageJpeg.isNotEmpty()) {
                            val b64 = Base64.encodeToString(imageJpeg, Base64.NO_WRAP)
                            parts.put(
                                JSONObject().put(
                                    "inlineData", JSONObject()
                                        .put("mimeType", "image/jpeg")
                                        .put("data", b64)
                                )
                            )
                        }
                        parts.put(JSONObject().put("text", userText))
                        val content = JSONObject().put(
                            "clientContent", JSONObject()
                                .put(
                                    "turns", JSONArray().put(
                                        JSONObject()
                                            .put("role", "user")
                                            .put("parts", parts)
                                    )
                                )
                                .put("turnComplete", true)
                        )
                        webSocket.send(content.toString())
                        return
                    }

                    val sc = obj.optJSONObject("serverContent") ?: return

                    // 실시간 출력 자막
                    sc.optJSONObject("outputTranscription")?.optString("text")?.let { chunk ->
                        if (chunk.isNotEmpty()) {
                            transcriptBuf.append(chunk)
                            val snap = transcriptBuf.toString().trim()
                            mainHandler.post {
                                if (sessionId == activeSessionId && !finished.get()) {
                                    onTranscript(snap)
                                }
                            }
                        }
                    }

                    // 실시간 오디오 청크 (24kHz PCM 16-bit mono)
                    val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val p = parts.optJSONObject(i) ?: continue
                            val inline = p.optJSONObject("inlineData")
                            val b64 = inline?.optString("data").orEmpty()
                            if (b64.isNotEmpty()) {
                                val pcm = Base64.decode(b64, Base64.DEFAULT)
                                if (pcm.isNotEmpty()) {
                                    audioReceived.set(true)
                                    runCatching { activeTrack?.write(pcm, 0, pcm.size) }
                                }
                            } else {
                                val txt = p.optString("text")
                                if (txt.isNotEmpty() && transcriptBuf.isEmpty()) {
                                    transcriptBuf.append(txt)
                                }
                            }
                        }
                    }

                    if (sc.optBoolean("turnComplete", false)) {
                        prefs.edit().putString("last_live_err", "정상 (gemini-live-1 · $voiceName)").apply()
                        finishOk(transcriptBuf.toString().trim())
                    }
                }.onFailure { e ->
                    finishFail("파싱 오류: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val msg = if (code != null) "HTTP $code · ${t.message}" else (t.message ?: "연결 실패")
                finishFail(msg)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (finished.get()) return
                if (audioReceived.get()) {
                    prefs.edit().putString("last_live_err", "정상 (gemini-live-1 · $voiceName)").apply()
                    finishOk(transcriptBuf.toString().trim())
                } else {
                    finishFail("닫힘 $code: $reason")
                }
            }
        })
        activeWs = ws
    }
}
