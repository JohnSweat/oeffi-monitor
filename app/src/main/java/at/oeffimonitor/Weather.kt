package at.oeffimonitor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class WeatherNow(
    val temperature: Double,
    val description: String,
    /** z. B. „Regen ab 16 Uhr (60 %)“ oder „kein Regen bis 22 Uhr“ */
    val outlook: String,
    /** true, wenn in den nächsten Stunden Niederschlag zu erwarten ist */
    val wetSoon: Boolean,
    val fetchedAt: Long,
)

/**
 * Wetter von Open-Meteo (https://open-meteo.com, ohne API-Schlüssel, Daten CC BY 4.0).
 * Übertragen werden nur auf 2 Nachkommastellen gerundete Koordinaten (etwa 1 km genau).
 */
object WeatherApi {
    private const val HOURS = 8
    private const val MAX_JSON_BYTES = 2L * 1024 * 1024
    private val VIENNA = TimeZone.getTimeZone("Europe/Vienna")

    fun fetch(lat: Double, lon: Double): WeatherNow {
        require(lat.isFinite() && lon.isFinite()) { "Ungültige Koordinaten" }
        val la = String.format(Locale.US, "%.2f", lat)
        val lo = String.format(Locale.US, "%.2f", lon)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$la&longitude=$lo" +
            "&current=temperature_2m,weather_code" +
            "&hourly=precipitation_probability,precipitation,weather_code" +
            "&forecast_days=2&timeformat=unixtime&timezone=Europe%2FVienna"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
        val body = Http.use(conn, 30_000L) {
            val code = conn.responseCode
            if (code != 200) {
                conn.errorStream?.close()
                throw RuntimeException("Wetter HTTP $code")
            }
            Http.readTextBounded(conn.inputStream, MAX_JSON_BYTES)
        }
        return parse(body)
    }

    private fun parseUnixTimeOrNull(obj: JSONObject, key: String): Long? {
        if (obj.isNull(key)) return null
        return (obj.opt(key) as? Number)?.toLong()?.takeIf { it > 0L }
    }

    private fun parseUnixTimeAt(arr: JSONArray, index: Int): Long? {
        if (arr.isNull(index)) return null
        return (arr.opt(index) as? Number)?.toLong()?.takeIf { it > 0L }
    }

    private fun hourOfUnix(sec: Long): Int {
        val cal = Calendar.getInstance(VIENNA)
        cal.timeInMillis = sec * 1000L
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    fun parse(body: String): WeatherNow {
        val root = JSONObject(body)
        val current = root.optJSONObject("current")
            ?: throw IllegalStateException("Wetter-Antwort ohne 'current'")
        val temp = current.optDouble("temperature_2m", Double.NaN)
        if (temp.isNaN() || !temp.isFinite()) {
            throw IllegalStateException("Ungültige Temperatur in Wetter-Antwort")
        }
        val code = current.optInt("weather_code", -1)

        val hourly = root.optJSONObject("hourly")
        val times = hourly?.optJSONArray("time")
        val prob = hourly?.optJSONArray("precipitation_probability")
        val amount = hourly?.optJSONArray("precipitation")
        val codes = hourly?.optJSONArray("weather_code")

        var outlook = ""
        var wet = false
        if (times != null && times.length() > 0) {
            val currentUnix = parseUnixTimeOrNull(current, "time")
            val useUnix = currentUnix != null || times.opt(0) is Number
            val start = if (useUnix) {
                val nowHourStart = currentUnix?.let { it - (it % 3600L) }
                var idx = 0
                while (idx < times.length()) {
                    val ts = parseUnixTimeAt(times, idx)
                    if (ts != null && (nowHourStart == null || ts >= nowHourStart)) break
                    idx++
                }
                idx
            } else {
                // Rückwärtskompatibel für ISO-Zeitstrings ohne Offset (z. B. "2026-12-04T15:15")
                val nowHour = if (current.isNull("time")) "" else current.optString("time").take(13)
                var idx = 0
                while (idx < times.length()) {
                    val ts = if (times.isNull(idx)) "" else times.optString(idx)
                    if (ts.length >= 13 && ts.take(13) >= nowHour) break
                    idx++
                }
                idx
            }
            val end = minOf(times.length(), start + HOURS)
            var lastHour = -1
            var firstValid = -1
            for (i in start until end) {
                val hour = if (useUnix) {
                    parseUnixTimeAt(times, i)?.let(::hourOfUnix) ?: continue
                } else {
                    val ts = if (times.isNull(i)) "" else times.optString(i)
                    if (ts.length < 13) continue
                    ts.substring(11, 13).toIntOrNull() ?: continue
                }
                if (firstValid < 0) firstValid = i
                lastHour = hour
                val p = if (prob == null || prob.isNull(i)) 0 else prob.optInt(i, 0).coerceAtLeast(0)
                val mmRaw = if (amount == null || amount.isNull(i)) 0.0 else amount.optDouble(i, 0.0)
                val mm = if (mmRaw.isNaN() || !mmRaw.isFinite()) 0.0 else mmRaw
                if (p >= 50 || mm >= 0.3) {
                    val c = if (codes == null || codes.isNull(i)) -1 else codes.optInt(i, -1)
                    val what = if (isSnow(c)) "Schnee" else "Regen"
                    val pct = if (p > 0) " ($p %)" else ""
                    outlook = if (i == firstValid) "$what jetzt$pct" else "$what ab $hour Uhr$pct"
                    wet = true
                    break
                }
            }
            if (!wet && lastHour >= 0) outlook = "kein Regen bis ${(lastHour + 1) % 24} Uhr"
        }
        return WeatherNow(temp, describe(code), outlook, wet, System.currentTimeMillis())
    }

    private fun isSnow(code: Int) = code in 71..77 || code == 85 || code == 86

    /** WMO-Wettercodes, wie Open-Meteo sie liefert. */
    fun describe(code: Int): String = when (code) {
        0 -> "klar"
        1 -> "meist klar"
        2 -> "teils bewölkt"
        3 -> "bedeckt"
        45, 48 -> "Nebel"
        51, 53, 55 -> "Nieselregen"
        56, 57, 66, 67 -> "gefrierender Regen"
        61, 63, 65 -> "Regen"
        71, 73, 75, 77 -> "Schnee"
        80, 81, 82 -> "Regenschauer"
        85, 86 -> "Schneeschauer"
        95, 96, 99 -> "Gewitter"
        else -> ""
    }
}
