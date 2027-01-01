package com.example.myjarvis

import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.net.Uri
import android.provider.AlarmClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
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
            Regex("환율|달러|엔화|유로|위안").containsMatchIn(compact) -> ({ exchangeRate(compact) })
            compact.contains("날씨") -> ({ weather(text, city) })
            compact.contains("깨워") || (compact.contains("알람") &&
                Regex("맞춰|설정|해줘|켜").containsMatchIn(compact)) -> ({ alarm(text) })
            Regex("(켜줘|켜|열어줘|열어|실행해줘|실행해|실행)$").containsMatchIn(compact) ->
                ({ openApp(compact) })
            else -> null
        }
    }


    // ---------- 유튜브 / 인터넷 검색 ----------

    private fun cleanQuery(raw: String): String {
        return raw
            .replace(Regex("(유튜브|유튜부|유투브|유투부|유트브|유트부|youtube|네이버|네이바|내이버|naver|구글|google|인터넷)(에서|에)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("(좀)?\\s*(검색해\\s*줘|검색해|검색|찾아\\s*줘|찾아|틀어\\s*줘|틀어|보여\\s*줘|보여)$"), "")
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


    // ---------- 실시간 환율 (무료 Open ER API) ----------

    private fun exchangeRate(compact: String): Action {
        return runCatching {
            val conn = URL("https://open.er-api.com/v6/latest/USD").openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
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
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })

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

    // ---------- 알람 ----------

    private fun alarm(text: String): Action {
        var s = text
        // "일곱 시" 같은 한글 숫자를 숫자로 변환 (긴 것부터)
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
            // 오전/오후를 말하지 않았으면 가장 가까운 시각으로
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
        var name = compact
            .replace(Regex("(좀)?(켜줘|켜|열어줘|열어|실행해줘|실행해|실행)$"), "")
            .removeSuffix("좀").removeSuffix("앱").removeSuffix("을").removeSuffix("를")
            .lowercase()
        name = mapOf("카톡" to "카카오톡", "유튜브" to "youtube", "인스타" to "instagram")[name] ?: name
        if (name.isEmpty()) return Action("어떤 앱을 열지 말해 줘.")

        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0).map {
            it.loadLabel(pm).toString() to it.activityInfo.packageName
        }
        fun clean(label: String) = label.replace(" ", "").lowercase()
        val found = apps.firstOrNull { clean(it.first) == name }
            ?: apps.firstOrNull { name.length >= 2 && clean(it.first).contains(name) }
            ?: return Action("$name 앱을 못 찾았어.")

        return Action("${found.first} 열게.", pm.getLaunchIntentForPackage(found.second))
    }
}
