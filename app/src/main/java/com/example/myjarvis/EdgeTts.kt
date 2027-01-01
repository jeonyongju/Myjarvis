package com.example.myjarvis

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** API 키 없이 무료로 자연스러운 한국어 음성을 생성하는 Microsoft Edge TTS (Sec-MS-GEC v2) */
object EdgeTts {
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val TOKEN_PREFIX = "Copyright (C) Microsoft Corporation. All rights reserved."
    private const val CHROMIUM_VERSION = "143.0.3650.75"
    private const val CHROMIUM_MAJOR = "143"
    private const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"
    private const val WIN_EPOCH_S = 11644473600.0

    private val CS64_COEFFS = arrayOf(
        longArrayOf(0xE82E91B1L, 0xB32700D0L),
        longArrayOf(0x44DE24C6L, 0x88DFF51DL),
        longArrayOf(0x3BEB65BCL, 0x29514038L),
        longArrayOf(0xC89C5933L, 0xB328CBDFL),
        longArrayOf(0x8D1EC211L, 0xD405B4D5L),
        longArrayOf(0x314EF5D5L, 0x26E55F3CL),
        longArrayOf(0xE92491B1L, 0x607801C6L),
        longArrayOf(0xF0A5B9D5L, 0x82B2C1FBL),
        longArrayOf(0x06064CF3L, 0xFA51A3DAL),
        longArrayOf(0xDA79FA60L, 0x207CC464L),
        longArrayOf(0xBED20560L, 0x3C3C74F3L),
        longArrayOf(0x89F9C9F8L, 0xD2D14B61L),
        longArrayOf(0x35FA38C6L, 0xBB04A2C1L),
        longArrayOf(0xCB49E3C6L, 0xC5626167L),
    )

    private const val U32 = 0xFFFFFFFFL
    private fun rol16(v: Long): Long {
        val x = v and U32
        return ((x shl 16) or (x ushr 16)) and U32
    }

    private fun generateSecMsGecV2(): String {
        var ticks = (System.currentTimeMillis() / 1000.0) + WIN_EPOCH_S
        ticks -= (ticks % 300.0)
        ticks *= 1e7
        val ticksStr = String.format(Locale.US, "%.0f", ticks)
        val data = (ticksStr + TRUSTED_CLIENT_TOKEN).toByteArray(Charsets.US_ASCII)
        val msg = TOKEN_PREFIX.toByteArray(Charsets.US_ASCII) + data
        val digest = MessageDigest.getInstance("SHA-256").digest(msg)

        val dBuf = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (dBuf.getInt(0).toLong() and U32) or 1L
        val keyB = (dBuf.getInt(4).toLong() and U32) or 1L
        val f0 = (keyA * 0x82893933L) and U32
        val f1 = (keyB * 0x82893933L) and U32

        val terms = ArrayList<Long>()
        val offsets = ArrayList<Long>()
        for (i in CS64_COEFFS.indices) {
            val f = if (i % 2 == 0) f0 else f1
            terms.add((CS64_COEFFS[i][0] * f) and U32)
            offsets.add(CS64_COEFFS[i][1])
        }

        val raw = ByteArray(1 + data.size)
        System.arraycopy(data, 0, raw, 1, data.size)
        val padLen = (4 - (raw.size % 4)) % 4
        val padded = raw.copyOf(raw.size + padLen)
        val wBuf = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        val wordCount = padded.size / 4
        val words = ArrayList<Long>(wordCount + 1)
        for (i in 0 until wordCount) words.add(wBuf.getInt(i * 4).toLong() and U32)
        if (words.size % 2 != 0) words.add(0L)

        for (i in words.indices) {
            val w = words[i]
            var t = (w * (if (i % 2 == 0) keyA else keyB)) and U32
            var o = (rol16(w) * (if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL)) and U32
            if (i == 0) {
                t = (t + 0xF2F90B1AL * f0) and U32
                o = (o + 0x0B1A0000L) and U32
            }
            terms.add(t)
            offsets.add(o)
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < terms.size) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16((offsets[i] + x) and U32)
            var q = (t * 0x76F50F34L) and U32
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32)) and U32
            t = rol16((offsets[i + 1] + y) and U32)
            q = (t * 0x1881CE3CL) and U32
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32
            swapAcc = (swapAcc + swapLast) and U32

            state = (state * keyA + x) and U32
            state = (rol16(state) * 0xCF98B111L) and U32
            state = (rol16(state) * 0x87085B9FL) and U32
            state = (rol16(state) * 0x12CEB96DL) and U32
            state = (rol16(state) * 0x257E1D83L) and U32
            acc = (acc + state) and U32
            t = (state * keyB + y) and U32
            t = (rol16(t) * 0xA27416F5L) and U32
            t = (rol16(t) * 0xD38396FFL) and U32
            state = (rol16((rol16(t) * 0x7C932B89L) and U32) * 0xBFA49F69L) and U32
            acc = (acc + state) and U32
            i += 2
        }

        val out = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt((swapLast xor state).toInt())
        out.putInt((swapAcc xor acc).toInt())
        val cs64Hex = out.array().joinToString("") { "%02X".format(it) }
        val shaHex = digest.joinToString("") { "%02X".format(it) }
        return "$cs64Hex-$shaHex"
    }

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

    private fun rfcDate(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var activeWs: WebSocket? = null

    fun stop() {
        runCatching { activeWs?.cancel() }
        activeWs = null
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
    }

    fun speak(
        context: Context,
        text: String,
        voice: String,
        rateFactor: Float,
        pitchFactor: Float,
        onDone: () -> Unit,
        onFail: () -> Unit
    ) {
        stop()
        val prefs = context.getSharedPreferences("myjarvis_prefs", Context.MODE_PRIVATE)
        val connId = UUID.randomUUID().toString().replace("-", "")
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val muid = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(32).uppercase()
        val gec = generateSecMsGecV2()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connId" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=2-$CHROMIUM_VERSION"

        val ratePct = ((rateFactor - 1.0f) * 100f).toInt().coerceIn(-30, 50)
        val pitchHz = ((pitchFactor - 1.0f) * 20f).toInt().coerceIn(-10, 10)
        val rateStr = if (ratePct >= 0) "+${ratePct}%" else "${ratePct}%"
        val pitchStr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR.0.0.0 Safari/537.36 Edg/$CHROMIUM_MAJOR.0.0.0")
            .header("Cookie", "muid=$muid;")
            .build()

        val audioBuf = ByteArrayOutputStream()
        val finished = AtomicBoolean(false)

        fun failOnce(msg: String) {
            if (!finished.compareAndSet(false, true)) return
            prefs.edit().putString("last_tts_err", msg).apply()
            mainHandler.post {
                Toast.makeText(context, "Edge TTS 오류: $msg", Toast.LENGTH_LONG).show()
                onFail()
            }
        }

        activeWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val cfg = "X-Timestamp:${rfcDate()}\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"$OUTPUT_FORMAT"}}}}"""
                ws.send(cfg)

                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ko-KR'>" +
                    "<voice name='${xmlEscape(voice)}'>" +
                    "<prosody rate='$rateStr' pitch='$pitchStr'>${xmlEscape(text)}</prosody>" +
                    "</voice></speak>"
                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${rfcDate()}Z\r\n" +
                    "Path:ssml\r\n\r\n" + ssml
                ws.send(ssmlMsg)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val dataStart = 2 + headerLen
                if (dataStart < arr.size) {
                    val header = String(arr, 2, headerLen, Charsets.UTF_8)
                    if (header.contains("Path:audio")) {
                        audioBuf.write(arr, dataStart, arr.size - dataStart)
                    }
                }
            }

            override fun onMessage(ws: WebSocket, msg: String) {
                if (msg.contains("Path:turn.end")) {
                    if (!finished.compareAndSet(false, true)) return
                    val mp3 = audioBuf.toByteArray()
                    runCatching { ws.close(1000, "done") }
                    if (mp3.isEmpty()) {
                        prefs.edit().putString("last_tts_err", "Edge TTS 오디오 비어 있음").apply()
                        mainHandler.post(onFail)
                        return
                    }
                    val file = File(context.cacheDir, "jarvis_edge.mp3")
                    val saved = runCatching { file.writeBytes(mp3) }.isSuccess
                    if (!saved) {
                        mainHandler.post(onFail)
                        return
                    }
                    val shortVoice = voice.substringAfter("ko-KR-").removeSuffix("Neural")
                    prefs.edit().putString("last_tts_err", "정상 (Edge TTS · $shortVoice)").apply()
                    mainHandler.post {
                        stop()
                        runCatching {
                            player = MediaPlayer().apply {
                                setDataSource(file.absolutePath)
                                setOnCompletionListener { stop(); onDone() }
                                setOnErrorListener { _, what, extra ->
                                    prefs.edit().putString("last_tts_err", "MP3 재생 오류 ($what/$extra)").apply()
                                    stop(); onFail(); true
                                }
                                prepare()
                                start()
                            }
                        }.onFailure { e ->
                            prefs.edit().putString("last_tts_err", "재생 실패: ${e.message?.take(50)}").apply()
                            stop(); onFail()
                        }
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code?.let { "HTTP $it " }.orEmpty()
                failOnce("$code${t.message?.take(80).orEmpty()}")
            }
        })
    }
}
