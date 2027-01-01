package com.example.myjarvis

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import androidx.core.content.ContextCompat
import android.Manifest
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** reply를 말한 뒤 launch가 있으면 실행 */
class Action(val reply: String, val launch: Intent? = null)

class Skills(private val context: Context) {

    /** 해당하는 기능이 없으면 null. 반환된 작업은 백그라운드에서 실행 */
    fun match(command: String, city: String): (() -> Action)? {
        val text = command.trim().trimEnd('.', '!', '?')
        val compact = text.replace(" ", "")
        return when {
            Regex("유튜브|유튜부|유투브|유투부|유트브|유트부|youtube", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
                Regex("검색|찾아|틀어|보여").containsMatchIn(compact) -> ({ searchYouTube(text) })
            Regex("네이버|네이바|내이버|구글|인터넷|naver|google", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
                Regex("검색|찾아").containsMatchIn(compact) -> ({ searchWeb(text) })
            Regex("검색해줘|검색해|검색$").containsMatchIn(compact) -> ({ searchWeb(text) })
            Regex("길찾기|지도|가는길").containsMatchIn(compact) -> ({ searchMap(text) })
            Regex("뉴스|헤드라인|속보").containsMatchIn(compact) -> ({ news(text) })
            Regex("비트코인|이더리움|리플|코인|btc|eth|xrp", RegexOption.IGNORE_CASE).containsMatchIn(compact) -> ({ crypto(compact) })
            Regex("환율|달러|엔화|유로|위안").containsMatchIn(compact) -> ({ exchangeRate(compact) })
            Regex("미세먼지|초미세먼지|공기질").containsMatchIn(compact) -> ({ airQuality(text, city) })
            Regex("위키|백과").containsMatchIn(compact) -> ({ wiki(text) })
            Regex("전화|통화|걸어줘|걸어").containsMatchIn(compact) && !compact.contains("문자") -> ({ dial(text) })
            compact.contains("날씨") -> ({ weather(text, city) })
            Regex("몇시|지금시간|현재시간|오늘날짜|무슨요일|며칠").containsMatchIn(compact) -> ({ nowTime(compact) })
            compact.contains("타이머") -> ({ timer(text) })
            compact.contains("깨워") || (compact.contains("알람") &&
                Regex("맞춰|설정|해줘|켜").containsMatchIn(compact)) -> ({ alarm(text) })
            Regex("(켜줘|켜|열어줘|열어|실행해줘|실행해|실행)$").containsMatchIn(compact) ->
                ({ openApp(compact) })
            else -> null
        }
    }

    private fun httpGet(url: String, timeoutMs: Int = 10000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "myjarvis-app/1.0")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // ---------- 유튜브 / 인터넷 / 지도 검색 ----------

    private fun cleanQuery(raw: String): String {
        return raw
            .replace(Regex("(유튜브|유튜부|유투브|유투부|유트브|유트부|youtube|네이버|네이바|내이버|naver|구글|google|인터넷|지도)(에서|에)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("(좀)?\\s*(검색해\\s*줘|검색해|검색|찾아\\s*줘|찾아|틀어\\s*줘|틀어|보여\\s*줘|보여|길찾기|가는\\s*길)$"), "")
            .trim()
    }

    private fun searchYouTube(text: String): Action {
        val query = cleanQuery(text)
        if (query.isEmpty()) return Action("유튜브에서 뭘 검색할지 말해 줘.")
        val encoded = URLEncoder.encode(query, "UTF-8")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded"))
        return Action("유튜브에서 $query 검색할게.", intent)
    }

    private fun searchWeb(text: String): Action {
        val useNaver = Regex("네이버|네이바|내이버|naver", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val query = cleanQuery(text)
        if (query.isEmpty()) return Action("뭘 검색할지 말해 줘.")
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = if (useNaver) {
            "https://search.naver.com/search.naver?query=$encoded"
        } else {
            "https://www.google.com/search?q=$encoded"
        }
        val site = if (useNaver) "네이버" else "구글"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        return Action("${site}에서 $query 검색할게.", intent)
    }

    private fun searchMap(text: String): Action {
        val query = cleanQuery(text)
        if (query.isEmpty()) return Action("어디를 찾을지 말해 줘.")
        val encoded = URLEncoder.encode(query, "UTF-8")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded"))
        return Action("지도에서 $query 찾아 줄게.", intent)
    }

    // ---------- 뉴스 헤드라인 (Google News Korea RSS) ----------

    private fun news(text: String): Action {
        return runCatching {
            val topic = text
                .replace(Regex("(오늘|최신|주요|실시간|뉴스|헤드라인|속보|좀|알려\\s*줘|읽어\\s*줘|보여\\s*줘)"), "")
                .trim()
            val url = if (topic.length >= 2) {
                val q = URLEncoder.encode(topic, "UTF-8")
                "https://news.google.com/rss/search?q=$q&hl=ko&gl=KR&ceid=KR:ko"
            } else {
                "https://news.google.com/rss?hl=ko&gl=KR&ceid=KR:ko"
            }
            val xml = httpGet(url)
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))
            val titles = mutableListOf<String>()
            var inItem = false
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT && titles.size < 3) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "item") inItem = true
                        else if (inItem && parser.name == "title") {
                            val rawTitle = parser.nextText().substringBeforeLast(" - ").trim()
                            if (rawTitle.isNotEmpty()) titles.add(rawTitle)
                        }
                    }
                    XmlPullParser.END_TAG -> if (parser.name == "item") inItem = false
                }
                event = parser.next()
            }
            if (titles.isEmpty()) return Action("관련 뉴스를 못 찾았어.")
            val head = if (topic.length >= 2) "$topic 관련 최신 뉴스야. " else "오늘 주요 뉴스 세 가지야. "
            Action(head + titles.mapIndexed { i, t -> "${i + 1}번째, $t." }.joinToString(" "))
        }.getOrElse { Action("뉴스를 가져오지 못했어.") }
    }

    // ---------- 실시간 코인 시세 (Upbit 공개 API) ----------

    private fun crypto(compact: String): Action {
        return runCatching {
            val nf = NumberFormat.getNumberInstance(Locale.KOREA)
            val json = httpGet("https://api.upbit.com/v1/ticker?markets=KRW-BTC,KRW-ETH,KRW-XRP")
            val arr = JSONArray(json)
            val map = mutableMapOf<String, Long>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                map[obj.getString("market")] = obj.getDouble("trade_price").toLong()
            }
            when {
                compact.contains("이더") || compact.contains("eth", true) ->
                    Action("지금 이더리움은 ${nf.format(map["KRW-ETH"] ?: 0)}원이야.")
                compact.contains("리플") || compact.contains("xrp", true) ->
                    Action("지금 리플은 ${nf.format(map["KRW-XRP"] ?: 0)}원이야.")
                compact.contains("비트") || compact.contains("btc", true) ->
                    Action("지금 비트코인은 ${nf.format(map["KRW-BTC"] ?: 0)}원이야.")
                else -> Action(
                    "비트코인 ${nf.format(map["KRW-BTC"] ?: 0)}원, " +
                        "이더리움 ${nf.format(map["KRW-ETH"] ?: 0)}원, " +
                        "리플 ${nf.format(map["KRW-XRP"] ?: 0)}원이야."
                )
            }
        }.getOrElse { Action("코인 시세를 가져오지 못했어.") }
    }

    // ---------- 실시간 환율 (무료 Open ER API) ----------

    private fun exchangeRate(compact: String): Action {
        return runCatching {
            val json = JSONObject(httpGet("https://open.er-api.com/v6/latest/USD"))
            val rates = json.getJSONObject("rates")
            val krw = rates.getDouble("KRW")
            val jpy100 = (krw / rates.getDouble("JPY")) * 100.0
            val eur = krw / rates.getDouble("EUR")
            val cny = krw / rates.getDouble("CNY")
            when {
                compact.contains("엔") -> Action("지금 100엔에 약 ${jpy100.roundToInt()}원이야.")
                compact.contains("유로") -> Action("지금 1유로에 약 ${eur.roundToInt()}원이야.")
                compact.contains("위안") -> Action("지금 1위안에 약 ${cny.roundToInt()}원이야.")
                compact.contains("달러") -> Action("지금 1달러에 약 ${krw.roundToInt()}원이야.")
                else -> Action("지금 1달러에 약 ${krw.roundToInt()}원, 100엔에 약 ${jpy100.roundToInt()}원, 1유로에 약 ${eur.roundToInt()}원이야.")
            }
        }.getOrElse { Action("환율 정보를 가져오지 못했어.") }
    }

    // ---------- 실시간 미세먼지 (Open-Meteo Air Quality) ----------

    private fun airQuality(text: String, defaultCity: String): Action {
        return runCatching {
            val skip = setOf("오늘", "지금", "현재", "자비스", "미세먼지", "초미세먼지", "공기질")
            val city = text.substringBefore("미세").substringBefore("초미세").substringBefore("공기").split(" ")
                .map { it.removeSuffix("의") }
                .lastOrNull { it.isNotBlank() && it !in skip } ?: defaultCity

            @Suppress("DEPRECATION")
            val place = Geocoder(context, Locale.KOREA).getFromLocationName(city, 1)?.firstOrNull()
                ?: return Action("$city 위치를 못 찾았어.")

            val url = "https://air-quality-api.open-meteo.com/v1/air-quality" +
                "?latitude=${place.latitude}&longitude=${place.longitude}&current=pm10,pm2_5"
            val current = JSONObject(httpGet(url)).getJSONObject("current")
            val pm10 = current.getDouble("pm10").roundToInt()
            val pm25 = current.getDouble("pm2_5").roundToInt()
            val grade = when {
                pm10 <= 30 && pm25 <= 15 -> "좋음"
                pm10 <= 80 && pm25 <= 35 -> "보통"
                pm10 <= 150 && pm25 <= 75 -> "나쁨"
                else -> "매우 나쁨"
            }
            Action("$city 현재 공기질은 ${grade}이야. 미세먼지 ${pm10}, 초미세먼지 ${pm25}이야.")
        }.getOrElse { Action("미세먼지 정보를 가져오지 못했어.") }
    }

    // ---------- 위키백과 요약 (Korean Wikipedia REST) ----------

    private fun wiki(text: String): Action {
        return runCatching {
            val query = text
                .replace(Regex("(위키백과|위키|백과사전|백과)(에서|에)?"), "")
                .replace(Regex("(좀)?\\s*(알려\\s*줘|설명해\\s*줘|찾아\\s*줘|검색해\\s*줘|검색|뭐야|누구야)$"), "")
                .trim()
            if (query.isEmpty()) return Action("백과사전에서 뭘 찾을지 말해 줘.")
            val q = URLEncoder.encode(query, "UTF-8")
            val json = JSONObject(httpGet("https://ko.wikipedia.org/api/rest_v1/page/summary/$q"))
            val extract = json.optString("extract").trim()
            if (extract.isEmpty()) return Action("$query 설명을 못 찾았어.")
            val short = extract.split(". ").take(2).joinToString(". ")
            Action(short)
        }.getOrElse { Action("위키백과에서 찾지 못했어.") }
    }

    // ---------- 현재 시각 / 날짜 ----------

    private fun nowTime(compact: String): Action {
        val now = Date()
        return if (Regex("날짜|요일|며칠").containsMatchIn(compact)) {
            val fmt = SimpleDateFormat("M월 d일 E요일", Locale.KOREAN)
            Action("오늘은 ${fmt.format(now)}이야.")
        } else {
            val fmt = SimpleDateFormat("a h시 m분", Locale.KOREAN)
            Action("지금 ${fmt.format(now)}이야.")
        }
    }


    // ---------- 전화 걸기 (ACTION_DIAL · 안전하게 번호 입력 후 확인) ----------

    private fun dial(text: String): Action {
        // 1) 숫자 전화번호가 직접 들어 있는 경우
        val digitsOnly = Regex("[0-9\\- ]{7,}").find(text)?.value?.replace(Regex("[^0-9]"), "")
        if (digitsOnly != null && digitsOnly.length in 7..12) {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digitsOnly"))
            return Action("${digitsOnly}로 통화 화면 열게.", intent)
        }

        // 2) 연락처 이름으로 찾기
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            return Action("연락처 권한이 필요해. 앱 정보에서 연락처 권한을 허용해 줘.")
        }

        val name = text
            .replace(Regex("(한테|에게|께|로|으로)?\\s*(전화|통화)\\s*(좀)?\\s*(걸어\\s*줘|걸어|연결해\\s*줘|연결해|해\\s*줘|해|줘)?"), "")
            .replace(Regex("(좀)?\\s*(걸어\\s*줘|걸어)$"), "")
            .trim()
        if (name.isEmpty()) return Action("누구한테 전화할지 말해 줘.")

        return runCatching {
            val target = name.replace(" ", "").lowercase()
            val matches = mutableListOf<Pair<String, String>>()
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val disp = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.replace(Regex("[^0-9+]"), "").orEmpty()
                    if (disp.isNotEmpty() && num.isNotEmpty()) {
                        val cleanDisp = disp.replace(" ", "").lowercase()
                        if (cleanDisp == target || cleanDisp.contains(target)) {
                            matches.add(disp to num)
                        }
                    }
                }
            }
            val found = matches.firstOrNull { it.first.replace(" ", "").lowercase() == target }
                ?: matches.firstOrNull()
                ?: return Action("연락처에서 ${name} 번호를 못 찾았어.")

            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${found.second}"))
            Action("${found.first} 통화 화면 열게.", intent)
        }.getOrElse { Action("연락처를 읽지 못했어.") }
    }

    // ---------- 날씨 (Open-Meteo) ----------

    private fun weather(text: String, defaultCity: String): Action {
        return runCatching {
            if (text.contains("모레") || text.contains("주말") || text.contains("이번 주")) {
                return Action("날씨는 오늘이랑 내일만 알려 줄 수 있어.")
            }
            val skip = setOf("오늘", "내일", "지금", "현재", "자비스")
            val city = text.substringBefore("날씨").split(" ")
                .map { it.removeSuffix("의") }
                .lastOrNull { it.isNotBlank() && it !in skip } ?: defaultCity

            @Suppress("DEPRECATION")
            val place = Geocoder(context, Locale.KOREA).getFromLocationName(city, 1)?.firstOrNull()
                ?: return Action("$city 위치를 못 찾았어.")

            val url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=${place.latitude}&longitude=${place.longitude}" +
                "&current=temperature_2m&timezone=auto&forecast_days=2" +
                "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max"
            val json = JSONObject(httpGet(url))

            val day = if (text.contains("내일")) 1 else 0
            val daily = json.getJSONObject("daily")
            fun value(name: String) = daily.getJSONArray(name).getDouble(day).roundToInt()
            val now = if (day == 0) {
                "지금 ${json.getJSONObject("current").getDouble("temperature_2m").roundToInt()}도, "
            } else ""

            Action(
                "$city ${if (day == 0) "오늘" else "내일"} 날씨야. $now" +
                    "최저 ${value("temperature_2m_min")}도, 최고 ${value("temperature_2m_max")}도, " +
                    "비나 눈 올 확률은 ${value("precipitation_probability_max")}퍼센트야."
            )
        }.getOrElse { Action("날씨를 가져오지 못했어.") }
    }

    // ---------- 타이머 ----------

    private fun timer(text: String): Action {
        val m = Regex("(\\d+)\\s*(시간|분|초)").find(text)
            ?: return Action("몇 분 타이머인지 말해 줘. 예를 들면 3분 타이머 맞춰 줘.")
        val amount = m.groupValues[1].toInt()
        val unit = m.groupValues[2]
        val seconds = when (unit) {
            "시간" -> amount * 3600
            "분" -> amount * 60
            else -> amount
        }
        if (seconds !in 1..86400) return Action("24시간 안으로 말해 줘.")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return Action("$amount$unit 타이머 맞출게.", intent)
    }

    // ---------- 알람 ----------

    private fun alarm(text: String): Action {
        var s = text
        listOf("열두" to 12, "열한" to 11, "열" to 10, "아홉" to 9, "여덟" to 8, "일곱" to 7,
            "여섯" to 6, "다섯" to 5, "네" to 4, "세" to 3, "두" to 2, "한" to 1)
            .forEach { (word, n) -> s = s.replace(Regex("$word ?시"), "${n}시") }

        val now = Calendar.getInstance()
        val target = now.clone() as Calendar
        val later = Regex("(\\d+) ?(분|시간) ?(뒤|후|있다)").find(s)
        if (later != null) {
            val amount = later.groupValues[1].toInt()
            if (amount !in 1..1440) return Action("24시간 안으로 말해 줘.")
            val unit = if (later.groupValues[2] == "분") Calendar.MINUTE else Calendar.HOUR_OF_DAY
            target.add(unit, amount)
            if (target.timeInMillis - now.timeInMillis > 86_400_000L) {
                return Action("24시간 안으로 말해 줘.")
            }
        } else {
            val m = Regex("(\\d{1,2}) ?시 ?(반|(\\d{1,2}) ?분)?").find(s)
                ?: return Action("몇 시인지 넣어서 말해 줘. 예를 들면 오전 7시 알람 맞춰 줘.")
            var hour = m.groupValues[1].toInt()
            val minute = if (m.groupValues[2] == "반") 30 else m.groupValues[3].toIntOrNull() ?: 0
            if (hour > 23 || minute > 59) return Action("시간을 다시 말해 줘.")

            val am = Regex("오전|아침|새벽").containsMatchIn(s)
            val pm = Regex("오후|저녁|낮").containsMatchIn(s)
            val night = s.contains("밤")
            if ((am || night) && hour == 12) hour = 0
            if (pm && hour < 12) hour += 12
            if (night && hour in 6..11) hour += 12

            target.set(Calendar.HOUR_OF_DAY, hour)
            target.set(Calendar.MINUTE, minute)
            target.set(Calendar.SECOND, 0)
            val vague = !am && !pm && !night && !s.contains("내일") && hour in 1..12
            while (!target.after(now)) target.add(Calendar.HOUR_OF_DAY, if (vague) 12 else 24)
            if (s.contains("내일") && target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)) {
                return Action("그 시각은 지금 맞추면 오늘 울려. 시간이 지난 뒤에 다시 말해 줘.")
            }
        }

        val hour = target.get(Calendar.HOUR_OF_DAY)
        val minute = target.get(Calendar.MINUTE)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val half = if (hour < 12) "오전" else "오후"
        val shown = if (hour % 12 == 0) 12 else hour % 12
        return Action("$half ${shown}시 ${minute}분 알람 맞출게.", intent)
    }

    // ---------- 앱 실행 ----------

    private fun openApp(compact: String): Action {
        val rawName = compact
            .replace(Regex("(좀)?(켜줘|켜|열어줘|열어|실행해줘|실행해|실행)$"), "")
            .removeSuffix("좀").removeSuffix("앱").removeSuffix("을").removeSuffix("를")
            .lowercase()
        if (rawName.isEmpty()) return Action("어떤 앱을 열지 말해 줘.")

        val pm = context.packageManager
        val pkgAliases = mapOf(
            "네이버" to "com.nhn.android.search",
            "네이바" to "com.nhn.android.search",
            "naver" to "com.nhn.android.search",
            "네이버페이" to "com.naverfin.payapp",
            "네이버지도" to "com.nhn.android.nmap",
            "네이버웹툰" to "com.nhn.android.webtoon",
            "네이버메일" to "com.nhn.android.mail",
            "카톡" to "com.kakao.talk",
            "카카오톡" to "com.kakao.talk",
            "카카오페이" to "com.kakaopay.app",
            "카카오맵" to "net.daum.android.map",
            "카카오택시" to "com.kakao.taxi",
            "유튜브" to "com.google.android.youtube",
            "유튜부" to "com.google.android.youtube",
            "유투브" to "com.google.android.youtube",
            "유투부" to "com.google.android.youtube",
            "인스타" to "com.instagram.android",
            "인스타그램" to "com.instagram.android"
        )
        pkgAliases[rawName]?.let { pkg ->
            pm.getLaunchIntentForPackage(pkg)?.let { launch ->
                val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(rawName)
                return Action("${label} 열게.", launch)
            }
        }

        val name = mapOf(
            "네이버" to "naver",
            "네이바" to "naver",
            "카톡" to "카카오톡",
            "유튜브" to "youtube",
            "인스타" to "instagram"
        )[rawName] ?: rawName

        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0).map {
            it.loadLabel(pm).toString() to it.activityInfo.packageName
        }
        fun clean(label: String) = label.replace(" ", "").lowercase()
        val found = apps.firstOrNull { clean(it.first) == name || clean(it.first) == rawName }
            ?: apps.filter { name.length >= 2 && clean(it.first).contains(name) }
                .minByOrNull { clean(it.first).length }
            ?: return Action("$rawName 앱을 못 찾았어.")

        return Action("${found.first} 열게.", pm.getLaunchIntentForPackage(found.second))
    }
}
