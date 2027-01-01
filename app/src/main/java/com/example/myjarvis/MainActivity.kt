package com.example.myjarvis

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class Mode(val color: String, val speed: Float) {
        IDLE("#3B82F6", 0.5f), STANDBY("#3B82F6", 0.9f), LISTENING("#2DD4BF", 2.5f),
        THINKING("#FACC15", 4.5f), SPEAKING("#38BDF8", 3f)
    }

    private val prefs by lazy { getSharedPreferences("myjarvis_prefs", MODE_PRIVATE) }
    private val history = mutableListOf<Pair<String, String>>()
    private var mode = Mode.IDLE
    private var requestId = 0
    private var inForeground = false
    private lateinit var voice: Voice
    private val skills by lazy { Skills(applicationContext) }
    private lateinit var hud: HudView
    private lateinit var status: TextView
    private lateinit var subtitle: TextView
    private lateinit var bgCheck: CheckBox

    private val apiKey get() = prefs.getString("gemini_api_key", "").orEmpty()
    private val bgEnabled get() = prefs.getBoolean("bg_enabled", false)
    private val assistantName get() = prefs.getString("assistant_name", "자비스").orEmpty().trim().ifEmpty { "자비스" }
    private val wakeLabel get() = assistantName
    private val rawWakeLabel get() = prefs.getString("wake_words", "자비스").orEmpty().split(",").map { it.trim() }.firstOrNull { it.isNotBlank() } ?: "자비스"
    private var convoUntilMs = 0L
    private val ghostPhrases = setOf("감사합니다", "시청해 주셔서 감사합니다", "시청해주셔서 감사합니다", "구독과 좋아요", "고맙습니다")
    private fun wakeWords(): List<String> = prefs.getString("wake_words", "자비스, 재비스, 저비스, 차비스, 자비야, jarvis").orEmpty().split(",").map { it.trim() }.filter { it.isNotBlank() }.ifEmpty { listOf("자비스") }
    private fun matchLeadingWake(raw: String): Pair<String, String>? {
        val cleaned = raw.trim().trimStart(',', '.', '!', '?', ' ')
        if (cleaned.isEmpty() || cleaned in ghostPhrases) return null
        val wake = wakeWords().firstOrNull { w ->
            cleaned.startsWith(w, ignoreCase = true)
        } ?: return null
        val rest = cleaned.substring(wake.length).trim(' ', ',', '.', '!', '?')
        return wake to rest
    }
    private fun nowStamp(): String = SimpleDateFormat("yyyy-MM-dd (E) HH:mm", Locale.KOREAN).format(Date())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        voice = Voice(this)
        buildUi()
        JarvisService.onStopRequested = {
            runOnUiThread {
                bgCheck.isChecked = false
                voice.stop()
                show(Mode.IDLE, "백그라운드 대기 꺼짐")
            }
        }
        if (!hasMic()) askPermissions()
        if (prefs.getBoolean("floating_enabled", false) && Settings.canDrawOverlays(this)) {
            startService(Intent(this, FloatingButtonService::class.java))
        }
        handleShortcutIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun handleShortcutIntent(intent: Intent?) {
        if (intent == null) return
        when {
            intent.getBooleanExtra(FloatingButtonService.EXTRA_DESCRIBE_NOW, false) -> {
                intent.removeExtra(FloatingButtonService.EXTRA_DESCRIBE_NOW)
                moveTaskToBack(true)
                voice.later(450) { describeScreen("현재 화면에 뭐가 있는지 설명해 줘") }
            }
            intent.getBooleanExtra(FloatingButtonService.EXTRA_AUTO_LISTEN, false) -> {
                intent.removeExtra(FloatingButtonService.EXTRA_AUTO_LISTEN)
                if (hasMic()) voice.later(250) { listen() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        inForeground = true
        voice.unmute()
        MessageListenerService.onMessage = { message ->
            if (prefs.getBoolean("read_messages", false) &&
                (mode == Mode.IDLE || mode == Mode.STANDBY)) say(message, false)
        }
        if (bgEnabled && hasMic()) startBgService()
        if (mode == Mode.IDLE) idle()
    }

    override fun onStop() {
        inForeground = false
        if (!bgEnabled) {
            MessageListenerService.onMessage = null
            requestId++
            voice.stop()
        }
        super.onStop()
    }

    override fun onDestroy() {
        JarvisService.onStopRequested = null
        MessageListenerService.onMessage = null
        voice.release()
        stopService(Intent(this, JarvisService::class.java))
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasMic()) idle()
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, list.toTypedArray(), 1)
    }

    private fun startBgService() {
        val intent = Intent(this, JarvisService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun show(next: Mode, label: String) {
        mode = next
        hud.color = Color.parseColor(next.color)
        hud.speed = next.speed
        status.text = label
        status.setTextColor(hud.color)
    }

    private fun idle() {
        voice.stop()
        if (apiKey.isBlank()) show(Mode.IDLE, "'설정'에 API 키를 넣어 줘")
        else if (prefs.getBoolean("wake_enabled", false) && hasMic()) standby()
        else show(Mode.IDLE, "원을 눌러 말해 줘")
    }

    private fun wakeScreen() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (!pm.isInteractive) {
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "myjarvis:wakeup"
                )
                wl.acquire(4000L)
            }
        }
    }

    private fun standby() {
        if (!inForeground && voice.isMediaPlaying()) {
            voice.unmute()
            voice.later(2000L) { standby() }
            return
        }
        show(Mode.STANDBY, "'$assistantName'라고 불러 줘")
        voice.listen(silent = bgEnabled && !inForeground, heard = { text ->
            val matched = matchLeadingWake(text)
            if (matched == null) {
                voice.later(400) { standby() }
            } else {
                wakeScreen()
                convoUntilMs = System.currentTimeMillis() + 30_000L
                val command = matched.second
                if (command.isEmpty()) say("응, 말해 줘.", true) else handle(command)
            }
        }, failed = { error ->
            if (error == -1 || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                show(Mode.IDLE, "음성 인식을 쓸 수 없어")
            } else {
                voice.later(1000) { standby() }
            }
        })
    }

    private fun listen() {
        if (convoUntilMs > 0L && System.currentTimeMillis() > convoUntilMs) {
            convoUntilMs = 0L
            return idle()
        }
        show(Mode.LISTENING, "듣는 중...")
        voice.listen(heard = {
            convoUntilMs = System.currentTimeMillis() + 30_000L
            handle(it)
        }, failed = {
            convoUntilMs = 0L
            idle()
        })
    }

    private fun handle(command: String) {
        val trimmed = command.trim()
        val compact = trimmed.replace(" ", "").trimEnd('.', '!', '?')
        val sensitive = listOf("비밀번호", "비번", "카드번호", "주민번호", "주민등록번호", "인증번호", "계좌번호", "cvc", "비밀코드")
        when {
            compact.isEmpty() || trimmed in ghostPhrases -> idle()
            sensitive.any { compact.contains(it, ignoreCase = true) } ->
                say("비밀번호나 카드번호, 인증번호 같은 민감한 정보는 보안상 내가 다루지 않아.", false)
            compact in setOf("대기", "대기해", "자비스대기", "자비스대기해", "${assistantName}대기", "${assistantName}대기해", "멈춰", "조용히") -> {
                convoUntilMs = 0L
                say("알겠어, 대기하고 있을게.", false)
            }
            compact in setOf("종료", "종료해", "자비스종료", "자비스종료해", "자비스꺼줘", "${assistantName}종료", "${assistantName}종료해", "${assistantName}꺼줘") -> {
                convoUntilMs = 0L
                voice.speak("알겠어, 다음에 또 불러 줘.") {
                    moveTaskToBack(true)
                    idle()
                }
            }
            compact in setOf("뒤로", "뒤로가", "뒤로가기") -> {
                val acc = JarvisAccessibilityService.instance
                if (acc == null) say("화면 제어를 쓰려면 접근성 설정에서 MyJarvis 화면 제어를 켜 줘.", false)
                else { acc.goBack(); say("뒤로 갔어.", false) }
            }
            compact in setOf("홈", "홈으로", "홈화면") -> {
                val acc = JarvisAccessibilityService.instance
                if (acc == null) say("화면 제어를 쓰려면 접근성 설정에서 MyJarvis 화면 제어를 켜 줘.", false)
                else { acc.goHome(); say("홈으로 왔어.", false) }
            }
            Regex("아래로내려|밑으로내려|스크롤내려|아래로스크롤").containsMatchIn(compact) -> {
                val acc = JarvisAccessibilityService.instance
                if (acc == null) say("접근성 설정에서 MyJarvis 화면 제어를 먼저 켜 줘.", false)
                else { acc.scroll(true); say("내렸어.", true) }
            }
            Regex("위로올려|스크롤올려|위로스크롤").containsMatchIn(compact) -> {
                val acc = JarvisAccessibilityService.instance
                if (acc == null) say("접근성 설정에서 MyJarvis 화면 제어를 먼저 켜 줘.", false)
                else { acc.scroll(false); say("올렸어.", true) }
            }
            Regex("(눌러줘|눌러|클릭해줘|클릭해|탭해줘|탭해)$").containsMatchIn(compact) -> {
                val acc = JarvisAccessibilityService.instance
                val target = trimmed.replace(Regex("(좀)?\\s*(버튼|글자)?\\s*(눌러\\s*줘|눌러|클릭해\\s*줘|클릭해|탭해\\s*줘|탭해)$"), "").trim()
                when {
                    acc == null -> say("접근성 설정에서 MyJarvis 화면 제어를 먼저 켜 줘.", false)
                    target.isEmpty() -> say("어떤 버튼을 누를지 말해 줘.", true)
                    JarvisAccessibilityService.isSensitiveLabel(target) ->
                        say("결제나 전송, 삭제 같은 민감한 버튼은 보안상 내가 누르지 않아.", false)
                    acc.clickByText(target) -> say("${target} 눌렀어.", true)
                    else -> say("화면에서 ${target} 버튼을 못 찾았어.", true)
                }
            }
            Regex("기억보여|기억알려|기억목록|뭐기억").containsMatchIn(compact) -> say(MemoryStore.summaryText(this), false)
            Regex("기억삭제|기억지워|잊어줘").containsMatchIn(compact) -> {
                val target = trimmed.replace(Regex("기억\\s*(삭제|지워|지워줘|삭제해|삭제해줘)|잊어줘|잊어"), "").trim()
                say(MemoryStore.removeMatching(this, target), false)
            }
            Regex("기억해|저장해둬|잊지마").containsMatchIn(compact) -> {
                val note = trimmed.replace(Regex("기억해\\s*(줘|둬)?|저장해\\s*둬|잊지\\s*마"), "").trim()
                say(MemoryStore.add(this, note), false)
            }
            Regex("화면설명|화면봐|이거뭐야|이거설명|이미지설명|그림설명|사진설명|보고설명|화면읽어|화면분석|무슨화면").containsMatchIn(compact) -> describeScreen(trimmed)
            Regex("화면보고|화면에서").containsMatchIn(compact) -> runScreenAgent(trimmed)
            else -> {
                val job = skills.match(command, prefs.getString("city", "천안").orEmpty())
                if (job == null) ask(command) else run(command, job)
            }
        }
    }

    private fun describeScreen(question: String) {
        val acc = JarvisAccessibilityService.instance
        if (acc == null) {
            say("설정에서 MyJarvis 화면 제어 접근성을 먼저 켜 줘.", false)
            return
        }
        val key = apiKey
        if (key.isBlank()) {
            say("설정에서 Gemini API 키를 먼저 넣어 줘.", false)
            return
        }
        voice.stop()
        show(Mode.THINKING, "화면 보는 중...")
        subtitle.text = "나: $question"
        val id = ++requestId
        val tone = when (prefs.getInt("reply_style", 1)) {
            0 -> "오래된 친한 친구처럼 편하고 생동감 있는 반말로"
            1 -> "차분하고 다정하며 살짝 설레는 매력적인 중저음 보이스의 한국어 비서처럼 자연스러운 반말로"
            2 -> "예의 바르면서도 딱딱하지 않은 따뜻한 존댓말 비서처럼"
            else -> "아이언맨의 자비스처럼 침착하고 지적이면서 위트 있게"
        }
        val system = "너는 한국어 AI 음성 비서 ${assistantName}야. $tone 말해. " +
            "사용자가 보낸 휴대폰 화면 스크린샷을 직접 눈으로 보고 핵심 내용·그림·사진·글자를 2~3문장으로 자연스럽게 설명해 줘. " +
            "소리로 읽을 글이니까 별표, 샵, 이모지, 괄호, 인터넷 주소는 쓰지 마."
        val liveVoice = prefs.getString("ai_voice_name", "Aoede").orEmpty().let { v ->
            if (v in listOf("Kore", "Aoede", "Leda", "Charon", "Orus", "Puck", "Zephyr", "Fenrir")) v else "Aoede"
        }

        acc.captureScreenJpeg { jpeg, err ->
            runOnUiThread {
                if (id != requestId) return@runOnUiThread
                if (jpeg == null) {
                    say(err ?: "화면을 캡처하지 못했어.", false)
                    return@runOnUiThread
                }
                var showedSpeaking = false
                GeminiLive.askAndSpeak(
                    context = this,
                    apiKey = key,
                    systemPrompt = system,
                    voiceName = liveVoice,
                    userText = "이 화면 이미지를 보고 답해 줘: $question",
                    imageJpeg = jpeg,
                    onTranscript = { snap ->
                        if (id != requestId) return@askAndSpeak
                        if (!showedSpeaking) {
                            showedSpeaking = true
                            show(Mode.SPEAKING, "설명 중...")
                        }
                        subtitle.text = snap
                    },
                    onDone = { finalReply ->
                        if (id != requestId) return@askAndSpeak
                        val clean = finalReply.ifBlank { "(화면 설명 완료)" }
                        subtitle.text = clean
                        if (prefs.getBoolean("auto_listen", true) && hasMic()) listen() else idle()
                    },
                    onFail = { reason ->
                        if (id != requestId) return@askAndSpeak
                        subtitle.text = "화면 설명 오류: $reason"
                        say("화면 이미지를 읽는 중 연결이 안 됐어. 설정에서 최근 Live 상태를 확인해 줘.", false)
                    }
                )
            }
        }
    }

    private fun runScreenAgent(goal: String) {
        val acc = JarvisAccessibilityService.instance
        if (acc == null) {
            say("화면 보고 조작하려면 설정에서 접근성 'MyJarvis 화면 제어'를 먼저 켜 줘.", false)
            return
        }
        voice.stop()
        show(Mode.THINKING, "화면 보는 중...")
        subtitle.text = "화면 작업: $goal"
        val id = ++requestId
        val key = apiKey
        Thread {
            var finalMsg = "작업을 마쳤어."
            for (step in 1..4) {
                if (id != requestId) return@Thread
                val (pkg, tree) = acc.readScreen()
                val prompt = "목표: $goal\n현재 앱: $pkg\n단계: $step/4\n화면 요소:\n$tree\n" +
                    "반드시 JSON 한 줄로만 답해. 가능한 action: click(id), scroll_down, scroll_up, back, home, done(msg). " +
                    "결제·송금·전송·삭제·비밀번호는 절대 누르지 말고 done으로 거절해."
                val res = Gemini.ask(key, "너는 안드로이드 화면 제어 에이전트야. JSON 한 줄만 출력해.", listOf("user" to prompt))
                val raw = res.getOrNull()?.trim().orEmpty()
                val jsonText = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(raw)?.value ?: break
                val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: break
                when (obj.optString("action")) {
                    "click" -> {
                        val nid = obj.optInt("id", -1)
                        if (!acc.clickById(nid)) {
                            finalMsg = "보안상 막혔거나 해당 버튼을 누르지 못했어."
                            break
                        }
                        Thread.sleep(1000L)
                    }
                    "scroll_down" -> { acc.scroll(true); Thread.sleep(900L) }
                    "scroll_up" -> { acc.scroll(false); Thread.sleep(900L) }
                    "back" -> { acc.goBack(); Thread.sleep(800L) }
                    "home" -> { acc.goHome(); finalMsg = "홈으로 왔어."; break }
                    "done" -> { finalMsg = obj.optString("msg", "완료했어."); break }
                    else -> break
                }
            }
            runOnUiThread {
                if (id == requestId) say(finalMsg, true)
            }
        }.start()
    }

    private fun run(text: String, job: () -> Action) {
        voice.stop()
        show(Mode.THINKING, "처리 중...")
        subtitle.text = "나: $text"
        val id = ++requestId
        Thread {
            val action = runCatching(job).getOrElse { Action("그건 실행하지 못했어.") }
            runOnUiThread {
                if (id != requestId) return@runOnUiThread
                val intent = action.launch
                if (intent == null) {
                    say(action.reply, prefs.getBoolean("auto_listen", true))
                } else {
                    show(Mode.SPEAKING, "말하는 중...")
                    subtitle.text = action.reply
                    voice.speak(action.reply) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { startActivity(intent) }
                            .onSuccess { idle() }
                            .onFailure { say("실행하지 못했어.", false) }
                    }
                }
            }
        }.start()
    }

    private fun ask(text: String) {
        voice.stop()
        show(Mode.THINKING, "생각 중...")
        subtitle.text = "나: $text"
        val id = ++requestId
        val key = apiKey
        val tone = when (prefs.getInt("reply_style", 1)) {
            0 -> "오래된 친한 친구처럼 편하고 생동감 있는 반말로"
            1 -> "차분하고 다정하며 살짝 설레는 매력적인 중저음 보이스의 한국어 비서처럼 자연스러운 반말로"
            2 -> "예의 바르면서도 딱딱하지 않은 따뜻한 존댓말 비서처럼"
            else -> "아이언맨의 자비스처럼 침착하고 지적이면서 위트 있게"
        }
        val system = "너는 한국어 AI 음성 비서 ${assistantName}야. $tone 말해. " +
            "실제 사람과 대화하듯 1~2문장, 많아도 3문장으로 짧게 답해. " +
            "소리로 읽을 글이니까 별표, 샵, 번호 목록, 이모지, 괄호, 인터넷 주소는 절대 쓰지 마. " +
            "뉴스나 주가처럼 실시간 확인이 필요한 걸 모르겠으면 지어내지 말고 모른다고 솔직하게 말해." +
            MemoryStore.promptBlock(this)
        val stampedText = "[현재 시각: ${nowStamp()}] $text"
        val messages = history + ("user" to stampedText)

        val useLive = prefs.getBoolean("gemini_live_enabled", true)
        val liveVoice = prefs.getString("ai_voice_name", "Aoede").orEmpty().let { v ->
            if (v in listOf("Kore", "Aoede", "Leda", "Charon", "Orus", "Puck", "Zephyr", "Fenrir")) v else "Aoede"
        }

        if (useLive && key.isNotBlank()) {
            val recent = history.takeLast(6).joinToString("\n") { (r, t) ->
                (if (r == "user") "사용자: " else "$assistantName: ") + t
            }
            val livePrompt = if (recent.isNotBlank()) "$stampedText\n\n(이전 대화 참고:\n$recent)" else stampedText
            var showedSpeaking = false
            GeminiLive.askAndSpeak(
                context = this,
                apiKey = key,
                systemPrompt = system,
                voiceName = liveVoice,
                userText = livePrompt,
                onTranscript = { snap ->
                    if (id != requestId) return@askAndSpeak
                    if (!showedSpeaking) {
                        showedSpeaking = true
                        show(Mode.SPEAKING, "말하는 중...")
                    }
                    subtitle.text = snap
                },
                onDone = { finalReply ->
                    if (id != requestId) return@askAndSpeak
                    val clean = finalReply.ifBlank { "(음성 답변 완료)" }
                    history.add("user" to text)
                    history.add("model" to clean)
                    if (history.size > 24) history.subList(0, 2).clear()
                    subtitle.text = clean
                    if (prefs.getBoolean("auto_listen", true) && hasMic()) listen() else idle()
                },
                onFail = {
                    if (id != requestId) return@askAndSpeak
                    // Live 실패 시 기존 Gemini 텍스트 + Edge TTS로 자동 전환
                    Thread {
                        val result = Gemini.ask(key, system, messages)
                        runOnUiThread {
                            if (id != requestId) return@runOnUiThread
                            result.onSuccess { reply ->
                                history.add("user" to text)
                                history.add("model" to reply)
                                if (history.size > 24) history.subList(0, 2).clear()
                                say(reply, prefs.getBoolean("auto_listen", true))
                            }.onFailure {
                                subtitle.text = "연결 오류: ${it.message}"
                                idle()
                            }
                        }
                    }.start()
                }
            )
            return
        }

        Thread {
            val result = Gemini.ask(key, system, messages)
            runOnUiThread {
                if (id != requestId) return@runOnUiThread
                result.onSuccess { reply ->
                    history.add("user" to text)
                    history.add("model" to reply)
                    if (history.size > 24) history.subList(0, 2).clear()
                    say(reply, prefs.getBoolean("auto_listen", true))
                }.onFailure {
                    subtitle.text = "연결 오류: ${it.message}"
                    idle()
                }
            }
        }.start()
    }

    private fun say(text: String, follow: Boolean) {
        show(Mode.SPEAKING, "말하는 중...")
        subtitle.text = text
        voice.speak(text) { if (follow && hasMic()) listen() else idle() }
    }

    private fun buildUi() {
        fun label(size: Float) = TextView(this).apply {
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        fun button(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { action() }
        }
        fun option(title: String, key: String, default: Boolean, onToggle: ((Boolean) -> Unit)? = null) =
            CheckBox(this).apply {
                text = title
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean(key, default)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean(key, checked).apply()
                    onToggle?.invoke(checked)
                }
            }

        hud = HudView(this).apply {
            setOnClickListener {
                when {
                    apiKey.isBlank() -> settings()
                    !hasMic() -> askPermissions()
                    mode == Mode.LISTENING -> idle()
                    mode != Mode.THINKING -> listen()
                }
            }
        }
        status = label(19f)
        subtitle = label(17f)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A18"))
            setPadding(48, 72, 48, 48)
        }
        val top = LinearLayout(this)
        top.addView(button("설정 · 목소리") { settings() }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(button("새 대화") {
            requestId++
            history.clear()
            subtitle.text = ""
            idle()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top)
        root.addView(hud, LinearLayout.LayoutParams(-1, 0, 1.2f))
        root.addView(status)
        root.addView(ScrollView(this).apply { addView(subtitle) }, LinearLayout.LayoutParams(-1, 0, 1f))

        bgCheck = option("백그라운드 대기 (다른 앱 써도 유지)", "bg_enabled", false) { checked ->
            if (checked) {
                if (!hasMic()) {
                    bgCheck.isChecked = false
                    askPermissions()
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                        Toast.makeText(this, "백그라운드 앱 실행을 위해 '다른 앱 위에 표시'를 켜 줘!", Toast.LENGTH_LONG).show()
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")))
                    }
                    startBgService()
                    Toast.makeText(this, "백그라운드 대기 켜짐! 상단 알림에서 끌 수 있어.", Toast.LENGTH_SHORT).show()
                }
            } else {
                stopService(Intent(this, JarvisService::class.java))
            }
        }
        root.addView(bgCheck)

        root.addView(option("호출어로 깨우기", "wake_enabled", false) {
            if (mode == Mode.IDLE || mode == Mode.STANDBY) idle()
        })
        root.addView(option("플로팅 버튼 띄우기 (탭=듣기 · 길게=화면설명)", "floating_enabled", false) { on ->
            if (on) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "'다른 앱 위에 표시' 권한을 켜 줘.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                } else {
                    startService(Intent(this, FloatingButtonService::class.java))
                }
            } else {
                stopService(Intent(this, FloatingButtonService::class.java))
            }
        })
        root.addView(option("Gemini Live 실시간 음성 (무료 · 실패 시 자동 전환)", "gemini_live_enabled", true))
        root.addView(option("AI 자연스러운 목소리 (Edge TTS)", "ai_voice_enabled", true))
        root.addView(option("백그라운드 대기 시 띵띵 소리 끄기", "mute_beep", true))
        root.addView(option("대답 후 이어 듣기", "auto_listen", true))
        root.addView(option("메시지 알림 읽기", "read_messages", false) { checked ->
            if (checked && packageName !in NotificationManagerCompat.getEnabledListenerPackages(this)) {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        })
        setContentView(root)
    }

    private fun settings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        fun title(text: String) = TextView(this).apply {
            this.text = text
            setPadding(0, 20, 0, 4)
        }.also { box.addView(it) }

        val input = EditText(this).apply {
            hint = "Gemini API 키"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(apiKey)
        }
        box.addView(input)

        val cityInput = EditText(this).apply {
            hint = "날씨 기본 지역 (예: 천안)"
            setSingleLine()
            setText(prefs.getString("city", "천안"))
        }
        box.addView(cityInput)

        title("호출어 (쉼표로 여러 개 입력 가능)")
        box.addView(Button(this).apply {
            val on = JarvisAccessibilityService.isEnabled
            text = if (on) "화면 제어 (스카이다이브): 켜짐 ✅" else "화면 제어 (스카이다이브) 켜기 → 접근성 설정"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })

        title("비서 이름 (예: 자비스, 알파, 주디)")
        val nameInput = EditText(this).apply {
            setSingleLine(true)
            setText(assistantName)
        }
        box.addView(nameInput)

        val wakeInput = EditText(this).apply {
            hint = "예: 자비스, 자기, 비서야"
            setSingleLine()
            setText(prefs.getString("wake_words", "자비스, 저비스, 자비야, jarvis"))
        }
        box.addView(wakeInput)

        title("말투 성격")
        val styles = RadioGroup(this)
        listOf("편한 반말 친구", "다정하고 매력적인 말투", "따뜻한 존댓말 비서", "시크한 아이언맨 자비스")
            .forEachIndexed { i, name ->
                styles.addView(RadioButton(this).apply { text = name; id = 10 + i })
            }
        styles.check(10 + prefs.getInt("reply_style", 1))
        box.addView(styles)

        val curRate = prefs.getFloat("tts_rate", 0.96f)
        val curPitch = prefs.getFloat("tts_pitch", 0.90f)
        val rateLabel = title("목소리 속도: %.2fx".format(curRate))
        val rateBar = SeekBar(this).apply {
            max = 60 // 0.75 ~ 1.35
            progress = ((curRate - 0.75f) * 100).roundToInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    rateLabel.text = "목소리 속도: %.2fx".format(0.75f + p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(rateBar)

        val pitchLabel = title("목소리 톤(낮을수록 허스키/섹시): %.2f".format(curPitch))
        val pitchBar = SeekBar(this).apply {
            max = 60 // 0.70 ~ 1.30
            progress = ((curPitch - 0.70f) * 100).roundToInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    pitchLabel.text = "목소리 톤(낮을수록 허스키/섹시): %.2f".format(0.70f + p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(pitchBar)

        val presetRow = LinearLayout(this)
        presetRow.addView(Button(this).apply {
            text = "낮고 섹시"
            setOnClickListener {
                rateBar.progress = 17 // 0.92x
                pitchBar.progress = 14 // 0.84
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        presetRow.addView(Button(this).apply {
            text = "자연스러움"
            setOnClickListener {
                rateBar.progress = 25 // 1.00x
                pitchBar.progress = 28 // 0.98
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        presetRow.addView(Button(this).apply {
            text = "밝고 경쾌"
            setOnClickListener {
                rateBar.progress = 35 // 1.10x
                pitchBar.progress = 42 // 1.12
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(presetRow)

        val aiVoiceIds = listOf("Aoede", "Kore", "Leda", "Puck", "Zephyr", "Charon", "Orus", "Fenrir")
        val aiVoiceLabels = listOf(
            "Aoede (따뜻하고 자연스러운 여성 · 추천)",
            "Kore (부드럽고 차분한 여성)",
            "Leda (맑고 매력적인 여성)",
            "Puck (생동감 있고 밝은 음성)",
            "Zephyr (자연스럽고 경쾌한 음성)",
            "Charon (낮고 묵직한 남성 · 자비스)",
            "Orus (차분하고 지적인 남성)",
            "Fenrir (강인하고 또렷한 남성)"
        )
        val savedAiVoice = prefs.getString("ai_voice_name", "Aoede").orEmpty()
        title("AI 목소리 (Gemini Live 1 · Edge TTS 겸용)")
        val lastLive = prefs.getString("last_live_err", "").orEmpty()
        if (lastLive.isNotBlank()) {
            box.addView(TextView(this).apply {
                text = "최근 Live 상태: $lastLive"
                textSize = 12f
                setTextColor(if (lastLive.startsWith("정상")) Color.parseColor("#86EFAC") else Color.parseColor("#FCA5A5"))
            })
        }
        val aiSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, aiVoiceLabels)
            val idx = aiVoiceIds.indexOf(savedAiVoice)
            if (idx >= 0) setSelection(idx)
        }
        box.addView(aiSpinner)

        val voices = voice.koreanVoices()
        val voiceLabels = listOf("자동 (최고음질 추천)") + voices.map { (if (it.quality >= 400) "★고음질 " else "") + it.name }
        val voiceNames = listOf("") + voices.map { it.name }
        val savedVoice = prefs.getString("tts_voice_name", "").orEmpty()
        title("설치된 한국어 음성 선택 (${voices.size}개)")
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, voiceLabels)
            val idx = voiceNames.indexOf(savedVoice)
            if (idx >= 0) setSelection(idx)
        }
        box.addView(spinner)

        box.addView(Button(this).apply {
            text = "이 목소리로 미리 듣기"
            setOnClickListener {
                val chosenName = if (spinner.selectedItemPosition <= 0) "" else voiceNames[spinner.selectedItemPosition]
                prefs.edit()
                    .putFloat("tts_rate", 0.75f + rateBar.progress / 100f)
                    .putFloat("tts_pitch", 0.70f + pitchBar.progress / 100f)
                    .putString("tts_voice_name", chosenName)
                    .putString("ai_voice_name", aiVoiceIds[aiSpinner.selectedItemPosition])
                    .apply()
                prefs.edit().putString("ai_voice_name", aiVoiceIds[aiSpinner.selectedItemPosition]).apply()
                voice.preview("안녕, 오늘 기분은 어때? 필요한 거 있으면 언제든 편하게 불러 줘.")
            }
        })

        AlertDialog.Builder(this)
            .setTitle("$assistantName 설정 · 목소리")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                val chosenName = if (spinner.selectedItemPosition <= 0) "" else voiceNames[spinner.selectedItemPosition]
                prefs.edit()
                    .putString("gemini_api_key", input.text.toString().trim())
                    .putString("city", cityInput.text.toString().trim().ifEmpty { "천안" })
                    .putString("assistant_name", nameInput.text.toString().trim().ifEmpty { "자비스" })
                    .putString("wake_words", wakeInput.text.toString().trim().ifEmpty { "자비스" })
                    .putInt("reply_style", (styles.checkedRadioButtonId - 10).coerceIn(0, 3))
                    .putFloat("tts_rate", 0.75f + rateBar.progress / 100f)
                    .putFloat("tts_pitch", 0.70f + pitchBar.progress / 100f)
                    .putString("tts_voice_name", chosenName)
                    .putString("ai_voice_name", aiVoiceIds[aiSpinner.selectedItemPosition])
                    .apply()
                voice.applyVoiceSettings()
                hud.label = assistantName
                idle()
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
