package com.example.myjarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice as TtsVoice
import java.util.Locale
import java.util.UUID

/** 듣기와 말하기 담당. 모든 함수는 메인 스레드에서 호출 */
class Voice(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("myjarvis_prefs", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    private var ready = false
    private var utteranceId = ""
    private var onSpoken: (() -> Unit)? = null
    private var mutedByMe = false
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = tts.setLanguage(Locale.KOREAN) >= TextToSpeech.LANG_AVAILABLE
                applyVoiceSettings()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) = finish(id)
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) = finish(id)
                })
            }
        }
    }

    private fun setBeepMute(mute: Boolean) {
        val shouldMute = mute && prefs.getBoolean("mute_beep", true)
        if (shouldMute == mutedByMe) return
        runCatching {
            val dir = if (shouldMute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            audio.adjustStreamVolume(AudioManager.STREAM_SYSTEM, dir, 0)
            audio.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, dir, 0)
            mutedByMe = shouldMute
        }
    }

    fun applyVoiceSettings() {
        if (!ready) return
        val rate = prefs.getFloat("tts_rate", 0.96f)
        val pitch = prefs.getFloat("tts_pitch", 0.90f)
        val chosen = prefs.getString("tts_voice_name", "").orEmpty()
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        val voices = koreanVoices()
        val target = if (chosen.isNotBlank()) {
            voices.firstOrNull { it.name == chosen }
        } else {
            voices.firstOrNull() // 가장 고음질 한국어 음성 자동 선택
        }
        target?.let { tts.voice = it }
    }

    /** 고음질(QUALITY_HIGH 이상) 우선 정렬된 한국어 음성 목록 */
    fun koreanVoices(): List<TtsVoice> {
        if (!ready) return emptyList()
        return tts.voices
            ?.filter { it.locale.language == Locale.KOREAN.language }
            ?.sortedWith(compareByDescending<TtsVoice> { it.quality }.thenBy { it.name })
            .orEmpty()
    }

    private fun finish(id: String?) {
        handler.post { if (id == utteranceId) onSpoken?.also { onSpoken = null }?.invoke() }
    }

    private fun aiStylePrompt(): String = when (prefs.getInt("reply_style", 1)) {
        0 -> "friendly, bright, casual and natural Korean conversation"
        1 -> "warm, soft, slightly husky, intimate and charming Korean voice"
        2 -> "polite, calm, warm and natural Korean assistant voice"
        else -> "calm, intelligent, slightly deep and witty Jarvis-like Korean voice"
    }

    fun preview(text: String) {
        speak(text) {}
    }

    fun speak(text: String, done: () -> Unit) {
        stop()
        setBeepMute(false)
        val useAi = prefs.getBoolean("ai_voice_enabled", true)
        val apiKey = prefs.getString("gemini_api_key", "").orEmpty()
        val aiVoice = prefs.getString("ai_voice_name", "Kore").orEmpty().ifBlank { "Kore" }

        if (useAi) {
            val edgeVoice = when (aiVoice) {
                "Charon", "Orus", "Fenrir", "ko-KR-InJoonNeural" -> "ko-KR-InJoonNeural"
                "Puck", "ko-KR-HyunsuMultilingualNeural" -> "ko-KR-HyunsuMultilingualNeural"
                else -> "ko-KR-SunHiNeural"
            }
            EdgeTts.speak(
                context = context,
                text = text,
                voice = edgeVoice,
                rateFactor = prefs.getFloat("tts_rate", 0.96f),
                pitchFactor = prefs.getFloat("tts_pitch", 0.95f),
                onDone = { done() },
                onFail = { speakLocal(text, done) }
            )
            return
        }
        speakLocal(text, done)
    }

    private fun speakLocal(text: String, done: () -> Unit) {
        if (!ready) return done()
        applyVoiceSettings()
        onSpoken = done
        utteranceId = UUID.randomUUID().toString()
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.ERROR) {
            finish(utteranceId)
        }
    }

    /** silent=true면 대기 모드 비프음(띵띵 소리)을 잠시 음소거 */
    fun listen(silent: Boolean = false, heard: (String) -> Unit, failed: (Int) -> Unit) {
        stop()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return failed(-1)
        setBeepMute(silent)
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    setBeepMute(false)
                    heard(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty())
                }
                override fun onError(error: Int) {
                    if (!silent) setBeepMute(false)
                    failed(error)
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR"))
        }
    }

    fun later(delay: Long, action: () -> Unit) {
        handler.postDelayed(action, delay)
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        onSpoken = null
        recognizer?.destroy()
        recognizer = null
        EdgeTts.stop()
        GeminiLive.stop()
        GeminiTts.stop()
        tts.stop()
    }

    /** 유튜브/음악 등 외부 미디어가 재생 중인지 확인 (내 TTS 재생 제외) */
    fun isMediaPlaying(): Boolean = runCatching { audio.isMusicActive }.getOrDefault(false)

    fun unmute() = setBeepMute(false)

    fun release() {
        stop()
        setBeepMute(false)
        tts.shutdown()
    }
}
