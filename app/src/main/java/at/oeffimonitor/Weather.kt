package at.oeffimonitor

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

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

    fun fetch(lat: Double, lon: Double): WeatherNow {
        val la = String.format(Locale.US, "%.2f", lat)
        val lo = String.format(Locale.US, "%.2f", lon)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$la&longitude=$lo" +
            "&current=temperature_2m,weather_code" +
            "&hourly=precipitation_probability,precipitation,weather_code" +
            "&forecast_days=2&timezone=Europe%2FVienna"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
        val body = try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("Wetter HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return parse(body)
    }

    fun parse(body: String): WeatherNow {
        val root = JSONObject(body)
        val current = root.getJSONObject("current")
        val temp = current.getDouble("temperature_2m")
        val code = current.optInt("weather_code", -1)
        // „2026-12-04T15:15“ → Stunde „2026-12-04T15“
        val nowHour = current.optString("time").take(13)

        val hourly = root.optJSONObject("hourly")
        val times = hourly?.optJSONArray("time")
        val prob = hourly?.optJSONArray("precipitation_probability")
        val amount = hourly?.optJSONArray("precipitation")
        val codes = hourly?.optJSONArray("weather_code")

        var outlook = ""
        var wet = false
        if (times != null) {
            var start = 0
            while (start < times.length() && times.optString(start).take(13) < nowHour) start++
            val end = minOf(times.length(), start + HOURS)
            var lastHour = -1
            for (i in start until end) {
                val hour = times.optString(i).substring(11, 13).toIntOrNull() ?: continue
                lastHour = hour
                val p = prob?.optInt(i, 0) ?: 0
                val mm = amount?.optDouble(i, 0.0) ?: 0.0
                if (p >= 50 || mm >= 0.3) {
                    val c = codes?.optInt(i, -1) ?: -1
                    val what = if (isSnow(c)) "Schnee" else "Regen"
                    val pct = if (p > 0) " ($p %)" else ""
                    outlook = if (i == start) "$what jetzt$pct" else "$what ab $hour Uhr$pct"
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
