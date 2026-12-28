package at.oeffimonitor

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.ParsePosition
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
            val text = reason.ifEmpty { title.trim().replace(NEWLINE_WS, ", ") }
            return if (location.isEmpty() || text.contains(location)) text else "$text ($location)"
        }

    companion object {
        private val NEWLINE_WS = Regex("\\s*\\n\\s*")

        private fun containsReason(text: String, reason: String): Boolean {
            val needle = reason.trim().lowercase(Locale.GERMAN)
            if (needle.isEmpty()) return false
            val pattern = Regex("(?<!\\p{L})" + Regex.escape(needle) + "(?!\\p{L})")
            return pattern.containsMatchIn(text.lowercase(Locale.GERMAN))
        }

        /**
         * Zur selben Störung gibt es neben der Meldung der Leitstelle („Falschparker“) oft viele
         * Kurztexte der Haltestellenanzeigen („Fahrtbehinderung, Falschparker“). Die fallen weg.
         */
        fun withoutRepeats(infos: Collection<TrafficInfo>): List<TrafficInfo> {
            val full = infos.filter { it.reason.isNotEmpty() }
            return infos.filter { t ->
                t.reasonText.isNotBlank() && (t.reason.isNotEmpty() || full.none { f ->
                    containsReason(t.reasonText, f.reason) && f.lines.any(t::concerns)
                })
            }.distinctBy {
                if (it.reason.isNotEmpty()) Triple(it.id, it.title, it.reasonText)
                else Pair(it.reasonText, it.lines.map { l -> l.uppercase(Locale.GERMAN) }.sorted())
            }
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
    private const val MAX_JSON_BYTES = 4L * 1024 * 1024

    private val ISO_OFFSET_COLON = Regex("([+-]\\d{2}):(\\d{2})$")
    private val ISO_FRAC = Regex("(\\.\\d+)([+-]\\d{4})$")
    private val MULTI_WS = Regex("\\s+")

    private fun JSONObject.optText(key: String): String = if (isNull(key)) "" else optString(key)

    private fun parseTime(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        var norm = s.trim()
        norm = when {
            norm.endsWith("Z") || norm.endsWith("z") -> norm.dropLast(1) + "+0000"
            else -> ISO_OFFSET_COLON.replace(norm, "$1$2")
        }
        norm = ISO_FRAC.replace(norm) { m ->
            val frac = m.groupValues[1].substring(1)
            val ms = frac.take(3).padEnd(3, '0')
            ".$ms${m.groupValues[2]}"
        }
        // Format z. B. 2026-12-03T19:12:00.000+0100, +01:00 oder Z (mit/ohne .SSS)
        val hasMillis = norm.indexOf('.') >= 0
        val fmt = SimpleDateFormat(
            if (hasMillis) "yyyy-MM-dd'T'HH:mm:ss.SSSZ" else "yyyy-MM-dd'T'HH:mm:ssZ",
            Locale.US,
        ).apply { isLenient = false }
        val pos = ParsePosition(0)
        val parsed = fmt.parse(norm, pos) ?: return null
        return if (pos.index == norm.length) parsed.time else null
    }

    fun fetch(rbls: List<Int>, show: (rbl: Int, line: String) -> Boolean): MonitorResult {
        if (rbls.isEmpty()) return MonitorResult(emptyList(), emptyList(), 0L, System.currentTimeMillis())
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
        return Http.use(conn, 30_000L) {
            val code = conn.responseCode
            if (code != 200) {
                conn.errorStream?.close()
                val retryAfter = if (code == 429 || code == 503) conn.getHeaderField("Retry-After")?.trim() else null
                val suffix = if (!retryAfter.isNullOrEmpty()) " (Retry-After: $retryAfter)" else ""
                throw RuntimeException("HTTP $code$suffix")
            }
            Http.readTextBounded(conn.inputStream, MAX_JSON_BYTES)
        }
    }

    fun parse(body: String, rbls: List<Int>, show: (rbl: Int, line: String) -> Boolean): MonitorResult {
        val now = System.currentTimeMillis()
        val root = JSONObject(body)
        val message = root.optJSONObject("message")
        val serverTime = parseTime(message?.optText("serverTime"))
        val offset = if (serverTime != null) serverTime - now else 0L

        // Die API meldet Fehler (z. B. Datenbank nicht erreichbar, Ratenbegrenzung) auch mit HTTP 200.
        // messageCode 1 = OK. Sonst Fehler werfen, damit die letzten guten Daten stehen bleiben.
        val messageCode = message?.optInt("messageCode", -1) ?: -1
        if (messageCode != 1) {
            throw RuntimeException("API-Fehler $messageCode ${message?.optText("value").orEmpty()}".trim())
        }
        val data = root.optJSONObject("data") ?: throw RuntimeException("API-Antwort ohne Daten")
        val boards = mutableListOf<LineBoard>()
        val monitors = data.optJSONArray("monitors") ?: JSONArray()
        for (i in 0 until monitors.length()) {
            val mon = monitors.optJSONObject(i) ?: continue
            val props = mon.optJSONObject("locationStop")?.optJSONObject("properties")
            val title = props?.optText("title").orEmpty()
            val rbl = props?.optJSONObject("attributes")?.optInt("rbl", 0) ?: 0
            val lines = mon.optJSONArray("lines") ?: continue
            for (j in 0 until lines.length()) {
                val ln = lines.optJSONObject(j) ?: continue
                val name = ln.optText("name")
                if (!show(rbl, name)) continue
                val towards = cleanTowards(ln.optText("towards"))
                val deps = mutableListOf<Departure>()
                val depArr = ln.optJSONObject("departures")?.optJSONArray("departure") ?: JSONArray()
                for (k in 0 until depArr.length()) {
                    val d = depArr.optJSONObject(k) ?: continue
                    val dt = d.optJSONObject("departureTime") ?: continue
                    val planned = parseTime(dt.optText("timePlanned"))
                    val real = parseTime(dt.optText("timeReal"))
                    val hasCountdown = !dt.isNull("countdown")
                    val countdownRaw = if (hasCountdown) dt.optInt("countdown", Int.MIN_VALUE) else Int.MIN_VALUE
                    if (real == null && planned == null && countdownRaw == Int.MIN_VALUE) continue
                    val countdown = if (countdownRaw != Int.MIN_VALUE) countdownRaw else -1
                    val t = real ?: planned ?: (serverTime ?: now) + countdownRaw * 60_000L
                    val vTowards = d.optJSONObject("vehicle")?.optText("towards")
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
            val ti = tis.optJSONObject(i) ?: continue
            if (ti.optText("status") == "resolved") continue
            val related = mutableListOf<String>()
            ti.optJSONArray("relatedLines")?.let { arr ->
                for (k in 0 until arr.length()) {
                    if (arr.isNull(k)) continue
                    val line = arr.optString(k)
                    if (line.isNotEmpty()) related += line
                }
            }
            val relatedStops = mutableSetOf<Int>()
            ti.optJSONArray("relatedStops")?.let { arr ->
                for (k in 0 until arr.length()) {
                    if (!arr.isNull(k)) relatedStops += arr.optInt(k)
                }
            }
            val atStop = relatedStops.any { it in rbls }
            // Kurztexte (Kategorie 3) gelten nur für die Anzeige der genannten Haltestellen
            val otherStopOnly = ti.optInt("refTrafficInfoCategoryId") == 3 && relatedStops.isNotEmpty() && !atStop
            val relevant = !otherStopOnly && (related.any { r -> shown.any { it.equals(r, ignoreCase = true) } } || atStop ||
                (related.isEmpty() && relatedStops.isEmpty()))
            if (!relevant) continue
            val time = ti.optJSONObject("time")
            infos += TrafficInfo(
                title = ti.optText("title"),
                description = ti.optText("description").trim(),
                lines = related,
                // Ohne Angabe schickt die API „undefined“
                reason = ti.optText("reasonName").trim().takeUnless { it == "undefined" }.orEmpty(),
                location = ti.optText("location").trim(),
                start = parseTime(time?.optText("start")),
                end = parseTime(time?.optText("end")),
                id = ti.optText("name"),
                created = parseTime(time?.optText("created")),
                // Die Doku schreibt „lastupdate“, geliefert wird „lastUpdate“
                updated = parseTime(time?.optText("lastUpdate")?.ifEmpty { null } ?: time?.optText("lastupdate")),
            )
        }
        return TrafficInfo.withoutRepeats(infos)
    }

    /** Die API liefert Ziele manchmal in Großbuchstaben, z. B. "KARLSPLATZ U". */
    private fun cleanTowards(s: String): String {
        val t = s.trim().replace(MULTI_WS, " ")
        if (t.isEmpty() || t != t.uppercase(Locale.GERMAN)) return t
        return t.lowercase(Locale.GERMAN).split(' ').joinToString(" ") { w ->
            if (w == "u") "U" else w.replaceFirstChar { it.titlecase(Locale.GERMAN) }
        }
    }
}
