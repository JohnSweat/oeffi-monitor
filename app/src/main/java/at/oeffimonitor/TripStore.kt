package at.oeffimonitor

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Inhalt eines Monats: Fahrten, Beobachtungszeiten und Störungsmeldungen (tageweise). */
data class MonthData(val trips: List<TripRecord>, val coverage: List<Coverage>, val notices: List<LineNotice> = emptyList()) {
    /** Vereinigt zwei Stände; bei derselben Fahrt gilt in der Regel der Eintrag aus [newer]. */
    fun merge(newer: MonthData) = MonthData(
        (trips + newer.trips).groupBy { it.key }.values.map { same -> same.reduce(::pick) }.sortedWith(compareBy({ it.planned }, { it.line }, { it.rbl })),
        // Derselbe Zeitraum wird laufend verlängert: je Beginn gilt das späteste Ende
        (coverage + newer.coverage).groupBy { it.from }.map { (from, c) -> Coverage(from, c.maxOf { it.to }) }.sortedBy { it.from },
        (notices + newer.notices).groupBy { it.key to TripTracker.timeAt(it.from, 0) }.values
            .map { n -> n.last().copy(from = n.minOf { it.from }, to = n.maxOf { it.to }) }
            .sortedWith(compareBy({ it.from }, { it.line }, { it.id })),
    )
}

/** Taucht eine Fahrt nach so langer Pause wieder auf, war sie schon abgefahren. */
private const val REAPPEARED_MS = 5 * 60_000L

/**
 * Welcher von zwei Einträgen derselben Fahrt gilt. Die API zeigt manchmal eine längst abgefahrene Fahrt
 * noch einmal mit einer neuen Zeit (an echten Daten gesehen, 26.12.2026: fast eine Stunde später).
 * Dann bleibt der erste Eintrag, sonst stünde dort eine Verspätung, die es nicht gab.
 * Ein im Repo als eingefroren richtiggestellter Eintrag bleibt ebenso, solange die Fahrt nicht später noch einmal kam.
 */
private fun pick(older: TripRecord, newer: TripRecord): TripRecord {
    val departed = older.status == TripStatus.FORECAST || older.status == TripStatus.PLAN_ONLY
    val reappeared = older.lastSeen != null && newer.lastSeen != null && newer.lastSeen - older.lastSeen > REAPPEARED_MS
    val corrected = older.status == TripStatus.FROZEN && (newer.lastSeen ?: 0L) <= (older.lastSeen ?: 0L)
    return if (departed && reappeared || corrected) older else newer
}

/** CSV-Format des Protokolls (Strichpunkt, UTF-8, Zeiten nach ISO 8601 in Wiener Zeit). */
object TripCsv {
    const val TRIPS_HEADER = "Planzeit;Linie;Haltepunkt;Haltestelle;Richtung;Status;Letzte Prognose;" +
        "Abweichung in Sekunden;Zuletzt in Live-Daten;Stau gemeldet;Gemeldete Störungen"
    const val COVERAGE_HEADER = "Beobachtet von;Beobachtet bis"
    const val NOTICES_HEADER = "Gemeldet von;Gemeldet bis;Linie;Grund;Meldung der Wiener Linien;Veröffentlicht;Zuletzt geändert;" +
        "Störung von;Störung bis;Kennung"

    private fun fmt() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }
    private fun time(t: Long?) = t?.let { fmt().format(it) }.orEmpty()
    private fun parseTime(s: String?): Long? = if (s.isNullOrEmpty()) null else try { fmt().parse(s)?.time } catch (_: Exception) { null }

    private fun quote(s: String): String {
        val flat = s.replace(Regex("[\\r\\n]+"), " ")
        return if (flat.any { it == ';' || it == '"' }) "\"" + flat.replace("\"", "\"\"") + "\"" else flat
    }

    private fun split(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quoted && c == '"' && line.getOrNull(i + 1) == '"' -> { cur.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == ';' && !quoted -> { out += cur.toString(); cur.setLength(0) }
                else -> cur.append(c)
            }
            i++
        }
        out += cur.toString()
        return out
    }

    fun row(t: TripRecord): String = listOf(
        time(t.planned), t.line, t.rbl.toString(), t.stop, t.towards, t.status.key, time(t.forecast),
        // Ohne eigene Prognose wäre 0 eine erfundene Pünktlichkeit
        if (t.status == TripStatus.FORECAST && t.forecast != null) ((t.forecast - t.planned) / 1000).toString() else "",
        time(t.lastSeen), if (t.jam) "ja" else "nein", t.reasons.joinToString(" | "),
    ).joinToString(";") { quote(it) }

    fun row(c: Coverage): String = time(c.from) + ";" + time(c.to)

    fun row(n: LineNotice): String =
        listOf(time(n.from), time(n.to), n.line, n.reason, n.text, time(n.created), time(n.updated), time(n.start), time(n.end), n.id).joinToString(";") { quote(it) }

    /** Unlesbare Zeilen (z. B. nach Stromausfall halb geschrieben) werden übersprungen. */
    fun parseTrips(text: String): List<TripRecord> = text.lineSequence().mapNotNull { l ->
        val f = split(l.trimEnd('\r'))
        if (f.size < 11) return@mapNotNull null
        TripRecord(
            planned = parseTime(f[0]) ?: return@mapNotNull null,
            line = f[1], rbl = f[2].toIntOrNull() ?: return@mapNotNull null, stop = f[3], towards = f[4],
            status = TripStatus.of(f[5]) ?: return@mapNotNull null,
            forecast = parseTime(f[6]), lastSeen = parseTime(f[8]), jam = f[9] == "ja",
            reasons = f[10].split(" | ").filter { it.isNotEmpty() },
        )
    }.toList()

    fun parseCoverage(text: String): List<Coverage> = text.lineSequence().mapNotNull { l ->
        val f = split(l.trimEnd('\r'))
        val from = parseTime(f.getOrNull(0)) ?: return@mapNotNull null
        Coverage(from, parseTime(f.getOrNull(1)) ?: return@mapNotNull null)
    }.toList()

    fun parseNotices(text: String): List<LineNotice> = text.lineSequence().mapNotNull { l ->
        val f = split(l.trimEnd('\r'))
        if (f.size < 10) return@mapNotNull null
        LineNotice(
            from = parseTime(f[0]) ?: return@mapNotNull null, to = parseTime(f[1]) ?: return@mapNotNull null,
            line = f[2], reason = f[3], text = f[4], id = f[9],
            created = parseTime(f[5]), updated = parseTime(f[6]), start = parseTime(f[7]), end = parseTime(f[8]),
        )
    }.toList()

    fun notices(m: MonthData) = (listOf(NOTICES_HEADER) + m.notices.map { row(it) }).joinToString("\n", postfix = "\n")
    fun trips(m: MonthData) = (listOf(TRIPS_HEADER) + m.trips.map { row(it) }).joinToString("\n", postfix = "\n")
    fun coverage(m: MonthData) = (listOf(COVERAGE_HEADER) + m.coverage.map { row(it) }).joinToString("\n", postfix = "\n")
}

/** Speichert das Protokoll monatsweise am Gerät. Neue Zeilen werden nur angehängt. */
class TripStore(private val dir: File) {
    companion object {
        /** „2026-12“ für den Wiener Kalendermonat von [t]. */
        fun month(t: Long): String =
            SimpleDateFormat("yyyy-MM", Locale.US).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }.format(t)
    }

    private fun tripsFile(month: String) = File(dir, "fahrten-$month.csv")
    private fun coverageFile(month: String) = File(dir, "beobachtung-$month.csv")
    private fun noticesFile(month: String) = File(dir, "stoerungen-$month.csv")
    /** Liegt neben den Daten, solange der Monat noch nicht vollständig übertragen ist. */
    private fun dirtyFile(month: String) = File(dir, "offen-$month")
    private var coverageWrittenTo = 0L
    private val noticeWrittenTo = HashMap<String, Long>()

    private fun append(f: File, header: String, row: String) {
        dir.mkdirs()
        if (!f.exists()) f.writeText(header + "\n")
        f.appendText(row + "\n")
    }

    @Synchronized fun add(t: TripRecord) {
        val m = month(t.planned)
        append(tripsFile(m), TripCsv.TRIPS_HEADER, TripCsv.row(t))
        dirtyFile(m).createNewFile()
    }

    /** Teilt einen Zeitraum an Mitternacht. */
    private inline fun eachDay(start: Long, end: Long, block: (from: Long, to: Long) -> Unit) {
        var from = start
        while (from <= end) {
            val nextDay = TripTracker.timeAt(from, 24 * 60)
            block(from, minOf(end, nextDay))
            from = nextDay
        }
    }

    /** Schreibt den laufenden Beobachtungszeitraum. */
    @Synchronized fun addCoverage(c: Coverage) {
        eachDay(c.from, c.to) { from, to ->
            if (to > coverageWrittenTo && to > from) {
                val m = month(from)
                append(coverageFile(m), TripCsv.COVERAGE_HEADER, TripCsv.row(Coverage(from, to)))
                dirtyFile(m).createNewFile()
            }
        }
        coverageWrittenTo = c.to
    }

    /** Schreibt neue oder weiter bestehende Störungsmeldungen. */
    @Synchronized fun addNotices(notices: List<LineNotice>) {
        for (n in notices) {
            val written = noticeWrittenTo[n.key] ?: 0L
            if (n.to <= written) continue
            eachDay(n.from, n.to) { from, to ->
                if (to > written) {
                    val m = month(from)
                    append(noticesFile(m), TripCsv.NOTICES_HEADER, TripCsv.row(n.copy(from = from, to = to)))
                    dirtyFile(m).createNewFile()
                }
            }
            noticeWrittenTo[n.key] = n.to
        }
    }

    @Synchronized fun read(month: String): MonthData {
        fun text(f: File) = if (f.exists()) f.readText() else ""
        return MonthData(emptyList(), emptyList())
            .merge(MonthData(TripCsv.parseTrips(text(tripsFile(month))), TripCsv.parseCoverage(text(coverageFile(month))),
                TripCsv.parseNotices(text(noticesFile(month)))))
    }

    /** Ob Fahrten dieses Monats am Gerät liegen. */
    @Synchronized fun has(month: String): Boolean = tripsFile(month).exists()

    @Synchronized fun dirtyMonths(): List<String> =
        dir.list().orEmpty().filter { it.startsWith("offen-") }.map { it.removePrefix("offen-") }.sorted()

    /** Alles neu übertragen, z. B. nach einem Wechsel des Repos. */
    @Synchronized fun markAllDirty() {
        dir.list().orEmpty().filter { it.startsWith("fahrten-") && it.endsWith(".csv") }
            .forEach { dirtyFile(it.removePrefix("fahrten-").removeSuffix(".csv")).createNewFile() }
    }

    /**
     * Nach erfolgreicher Übertragung von [uploaded]: übernimmt den gemeinsamen Stand (so sind nach
     * einem Zurücksetzen des Tablets auch ältere Einträge wieder da). Kam inzwischen etwas dazu,
     * bleibt der Monat offen.
     */
    @Synchronized fun markUploaded(month: String, uploaded: MonthData) {
        val merged = uploaded.merge(read(month))
        dir.mkdirs()
        write(tripsFile(month), TripCsv.trips(merged))
        write(coverageFile(month), TripCsv.coverage(merged))
        write(noticesFile(month), TripCsv.notices(merged))
        if (merged == uploaded) dirtyFile(month).delete()
    }

    private fun write(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) throw java.io.IOException("Speichern fehlgeschlagen: ${f.name}")
    }
}
