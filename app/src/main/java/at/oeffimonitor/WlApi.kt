package at.oeffimonitor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Eine Abfahrt. [time] ist ein Zeitstempel in Millisekunden (Echtzeit, sonst Fahrplan).
 * [realtime] nur, wenn es eine eigene Prognose gibt, nicht bei einer Kopie der Planzeit.
 */
data class Departure(
    val time: Long,
    val planned: Long,
    val realtime: Boolean,
    val countdown: Int,
    val towards: String,
)

/** Eine Linie an einem Haltepunkt (RBL) in einer Richtung. */
data class LineBoard(
    val rbl: Int,
    val stopTitle: String,
    val line: String,
    val towards: String,
    val trafficJam: Boolean,
    val departures: List<Departure>,
)

data class TrafficInfo(
    val title: String,
    val description: String,
    val lines: List<String>,
    /** Gemeldeter Grund, z. B. „Falschparker“ (leer, wenn keiner gemeldet ist). */
    val reason: String = "",
    val location: String = "",
    val start: Long? = null,
    val end: Long? = null,
)

data class MonitorResult(
    val boards: List<LineBoard>,
    val trafficInfos: List<TrafficInfo>,
    /** Serverzeit minus Gerätezeit in ms, um eine falsch gehende Tablet-Uhr auszugleichen. */
    val clockOffset: Long,
    val fetchedAt: Long,
)

/**
 * Zugriff auf die Echtzeitdaten der Wiener Linien (Open Government Data, CC BY 4.0).
 * Doku: https://www.wienerlinien.at/ogd_realtime/doku/
 */
object WlApi {
    private const val BASE = "https://www.wienerlinien.at/ogd_realtime/monitor"

    private fun parseTime(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        // Format z. B. 2026-12-03T19:12:00.000+0100
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
        return try { fmt.parse(s)?.time } catch (e: Exception) { null }
    }

    fun fetch(rbls: List<Int>, show: (rbl: Int, line: String) -> Boolean): MonitorResult {
        val query = buildString {
            rbls.forEach { append("stopId=").append(it).append('&') }
            append("activateTrafficInfo=stoerungkurz&activateTrafficInfo=stoerunglang")
        }
        val conn = URL("$BASE?$query").openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
        conn.setRequestProperty("Accept", "application/json")
        val body = try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return parse(body, rbls, show)
    }

    fun parse(body: String, rbls: List<Int>, show: (rbl: Int, line: String) -> Boolean): MonitorResult {
        val now = System.currentTimeMillis()
        val root = JSONObject(body)
        val message = root.optJSONObject("message")
        val serverTime = parseTime(message?.optString("serverTime"))
        val offset = if (serverTime != null) serverTime - now else 0L

        // Die API meldet Fehler (z. B. Datenbank nicht erreichbar, Ratenbegrenzung) auch mit HTTP 200.
        // messageCode 1 = OK. Sonst Fehler werfen, damit die letzten guten Daten stehen bleiben.
        val messageCode = message?.optInt("messageCode", -1) ?: -1
        if (messageCode != 1) {
            throw RuntimeException("API-Fehler $messageCode ${message?.optString("value").orEmpty()}".trim())
        }
        val data = root.optJSONObject("data") ?: throw RuntimeException("API-Antwort ohne Daten")
        val boards = mutableListOf<LineBoard>()
        val monitors = data.optJSONArray("monitors") ?: JSONArray()
        for (i in 0 until monitors.length()) {
            val mon = monitors.getJSONObject(i)
            val props = mon.optJSONObject("locationStop")?.optJSONObject("properties")
            val title = props?.optString("title").orEmpty()
            val rbl = props?.optJSONObject("attributes")?.optInt("rbl", 0) ?: 0
            val lines = mon.optJSONArray("lines") ?: continue
            for (j in 0 until lines.length()) {
                val ln = lines.getJSONObject(j)
                val name = ln.optString("name")
                if (!show(rbl, name)) continue
                val towards = cleanTowards(ln.optString("towards"))
                val deps = mutableListOf<Departure>()
                val depArr = ln.optJSONObject("departures")?.optJSONArray("departure") ?: JSONArray()
                for (k in 0 until depArr.length()) {
                    val d = depArr.getJSONObject(k)
                    val dt = d.optJSONObject("departureTime") ?: continue
                    val planned = parseTime(dt.optString("timePlanned"))
                    val real = parseTime(dt.optString("timeReal"))
                    val countdown = dt.optInt("countdown", -1)
                    val t = real ?: planned ?: (serverTime ?: now) + countdown * 60_000L
                    val vTowards = d.optJSONObject("vehicle")?.optString("towards")
                    deps += Departure(
                        time = t,
                        planned = planned ?: t,
                        // Solange es keine Prognose gibt, liefert die API timeReal als sekundengenaue
                        // Kopie von timePlanned (bei Fahrten in 50 min fast immer). Das ist keine
                        // Echtzeit; die Anzeige darf dann nicht „pünktlich“ behaupten.
                        realtime = real != null && real != planned,
                        countdown = countdown,
                        towards = cleanTowards(if (vTowards.isNullOrBlank()) towards else vTowards),
                    )
                }
                boards += LineBoard(rbl, title, name, towards, ln.optBoolean("trafficjam"), deps.sortedBy { it.time })
            }
        }
        // Reihenfolge wie in der Konfiguration, innerhalb einer RBL nach Linie
        boards.sortWith(compareBy<LineBoard>({ rbls.indexOf(it.rbl).let { idx -> if (idx < 0) 999 else idx } }, { it.line }))

        val infos = mutableListOf<TrafficInfo>()
        val tis = data.optJSONArray("trafficInfos") ?: JSONArray()
        val shownLines = boards.map { it.line.uppercase() }.toSet()
        for (i in 0 until tis.length()) {
            val ti = tis.getJSONObject(i)
            val related = mutableListOf<String>()
            ti.optJSONArray("relatedLines")?.let { arr -> for (k in 0 until arr.length()) related += arr.optString(k) }
            val relatedStops = mutableSetOf<Int>()
            ti.optJSONArray("relatedStops")?.let { arr -> for (k in 0 until arr.length()) relatedStops += arr.optInt(k) }
            val relevant = related.any { it.uppercase() in shownLines } || relatedStops.any { it in rbls } ||
                (related.isEmpty() && relatedStops.isEmpty())
            if (!relevant) continue
            val time = ti.optJSONObject("time")
            infos += TrafficInfo(
                title = ti.optString("title"),
                description = ti.optString("description").trim(),
                lines = related,
                // Ohne Angabe schickt die API „undefined“
                reason = ti.optString("reasonName").trim().takeUnless { it == "undefined" }.orEmpty(),
                location = ti.optString("location").trim(),
                start = parseTime(time?.optString("start")),
                end = parseTime(time?.optString("end")),
            )
        }
        return MonitorResult(boards, infos.distinctBy { it.title + it.description }, offset, now)
    }

    /** Die API liefert Ziele manchmal in Großbuchstaben, z. B. "KARLSPLATZ U". */
    private fun cleanTowards(s: String): String {
        val t = s.trim().replace(Regex("\\s+"), " ")
        if (t.isEmpty() || t != t.uppercase()) return t
        return t.lowercase(Locale.GERMAN).split(' ').joinToString(" ") { w ->
            if (w == "u") "U" else w.replaceFirstChar { it.titlecase(Locale.GERMAN) }
        }
    }
}
