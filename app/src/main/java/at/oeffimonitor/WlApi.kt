package at.oeffimonitor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

/** Eine Störungsmeldung der Wiener Linien. Zeiten nur, wenn sie belegt sind (siehe [WlApi.fetchTrafficInfos]). */
data class TrafficInfo(
    val title: String,
    val description: String,
    val lines: List<String>,
    /** Gemeldeter Grund, z. B. „Falschparker“ (leer, wenn keiner gemeldet ist). */
    val reason: String = "",
    val location: String = "",
    val start: Long? = null,
    val end: Long? = null,
    /** Kennung der Meldung; bleibt gleich, wenn die Wiener Linien Text oder Zeiten ändern. */
    val id: String = "",
    /** Wann die Wiener Linien die Meldung erstellt und zuletzt geändert haben. */
    val created: Long? = null,
    val updated: Long? = null,
) {
    fun concerns(line: String) = lines.any { it.equals(line, ignoreCase = true) }

    /** Kurzer Grund im Wortlaut der Wiener Linien, z. B. „Falschparker (Blindengasse)“. */
    val reasonText: String
        get() {
            val text = reason.ifEmpty { title.trim().replace(Regex("\\s*\\n\\s*"), ", ") }
            return if (location.isEmpty() || text.contains(location)) text else "$text ($location)"
        }

    companion object {
        /**
         * Zur selben Störung gibt es neben der Meldung der Leitstelle („Falschparker“) oft viele
         * Kurztexte der Haltestellenanzeigen („Fahrtbehinderung, Falschparker“). Die fallen weg.
         */
        fun withoutRepeats(infos: Collection<TrafficInfo>): List<TrafficInfo> {
            val full = infos.filter { it.reason.isNotEmpty() }
            return infos.filter { t -> t.reasonText.isNotBlank() && (t.reason.isNotEmpty() || full.none { f -> t.reasonText.contains(f.reason) && f.lines.any(t::concerns) }) }
                .distinctBy { if (it.reason.isNotEmpty()) it.id + it.reasonText else it.reasonText + it.lines }
        }

        /** Was die Wiener Linien für [line] gerade melden. Gilt für die Linie, nicht für einen bestimmten Bus. */
        fun active(infos: Collection<TrafficInfo>, line: String, now: Long): List<TrafficInfo> =
            withoutRepeats(infos.filter { it.concerns(line) && (it.start ?: now) <= now && (it.end ?: now) >= now })
    }
}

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
    private const val INFOS = "https://www.wienerlinien.at/ogd_realtime/trafficInfoList"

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
        return parse(get("$BASE?$query"), rbls, show)
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
        conn.setRequestProperty("Accept", "application/json")
        return try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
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

        // Die Zeiten der Meldungen sind in dieser Abfrage nicht verlässlich, siehe fetchTrafficInfos
        val infos = parseTrafficInfos(data, boards.map { it.line }.toSet(), rbls)
            .map { it.copy(start = null, end = null, created = null, updated = null) }
        return MonitorResult(boards, infos, offset, now)
    }

    /**
     * Störungsmeldungen für [lines] mit Veröffentlichungszeit. Eigene Abfrage, weil die
     * Abfahrtsabfrage dieselben Zeiten um eine Stunde zu spät liefert: Am 24.12.2026 stand dort
     * um 20:33 Uhr als letzte Änderung 21:01, in dieser Liste 20:01.
     */
    fun fetchTrafficInfos(lines: Set<String>, rbls: List<Int>): List<TrafficInfo> {
        if (lines.isEmpty()) return emptyList()
        val query = lines.joinToString("") { "relatedLine=" + URLEncoder.encode(it, "UTF-8") + "&" }
        val root = JSONObject(get("$INFOS?${query}name=stoerunglang&name=stoerungkurz"))
        val code = root.optJSONObject("message")?.optInt("messageCode", -1) ?: -1
        if (code != 1) throw RuntimeException("API-Fehler $code")
        return parseTrafficInfos(root.optJSONObject("data") ?: JSONObject(), lines, rbls)
    }

    fun parseTrafficInfos(data: JSONObject, shown: Set<String>, rbls: List<Int>): List<TrafficInfo> {
        val infos = mutableListOf<TrafficInfo>()
        val tis = data.optJSONArray("trafficInfos") ?: JSONArray()
        for (i in 0 until tis.length()) {
            val ti = tis.getJSONObject(i)
            if (ti.optString("status") == "resolved") continue
            val related = mutableListOf<String>()
            ti.optJSONArray("relatedLines")?.let { arr -> for (k in 0 until arr.length()) related += arr.optString(k) }
            val relatedStops = mutableSetOf<Int>()
            ti.optJSONArray("relatedStops")?.let { arr -> for (k in 0 until arr.length()) relatedStops += arr.optInt(k) }
            val atStop = relatedStops.any { it in rbls }
            // Kurztexte (Kategorie 3) gelten nur für die Anzeige der genannten Haltestellen
            val otherStopOnly = ti.optInt("refTrafficInfoCategoryId") == 3 && relatedStops.isNotEmpty() && !atStop
            val relevant = !otherStopOnly && (related.any { r -> shown.any { it.equals(r, ignoreCase = true) } } || atStop ||
                (related.isEmpty() && relatedStops.isEmpty()))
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
                id = ti.optString("name"),
                created = parseTime(time?.optString("created")),
                // Die Doku schreibt „lastupdate“, geliefert wird „lastUpdate“
                updated = parseTime(time?.optString("lastUpdate")?.ifEmpty { null } ?: time?.optString("lastupdate")),
            )
        }
        return TrafficInfo.withoutRepeats(infos)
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
