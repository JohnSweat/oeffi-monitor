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
            .map { n ->
                n.last().copy(
                    from = n.minOf { it.from },
                    to = n.maxOf { it.to },
                    created = n.mapNotNull { it.created }.lastOrNull(),
                    updated = n.mapNotNull { it.updated }.lastOrNull(),
                    start = n.mapNotNull { it.start }.lastOrNull(),
                    end = n.mapNotNull { it.end }.lastOrNull(),
                )
            }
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
 * Ein vorhandener Live-Eintrag wird niemals durch NOT_LIVE überschrieben.
 */
private fun pick(older: TripRecord, newer: TripRecord): TripRecord {
    if (newer.status == TripStatus.NOT_LIVE && older.status != TripStatus.NOT_LIVE) return older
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

    private const val REASON_SEP = " | "
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")
    private fun fmtMs() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply { timeZone = vienna }
    private fun fmtSec() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { timeZone = vienna }
    private fun time(t: Long?) = t?.let { fmtMs().format(it) }.orEmpty()
    private fun parseTime(s: String?): Long? {
        if (s.isNullOrEmpty()) return null
        return try {
            if ('.' in s) fmtMs().parse(s)?.time else fmtSec().parse(s)?.time
        } catch (_: Exception) {
            try { fmtSec().parse(s)?.time } catch (_: Exception) { null }
        }
    }

    private fun quote(s: String): String {
        val flat = s.replace(Regex("[\\r\\n]+"), " ")
        val safe = if (flat.isNotEmpty() && flat[0] in charArrayOf('=', '+', '@', '\t')) "'$flat" else flat
        return if (safe.any { it == ';' || it == '"' }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    private fun encodeReasons(reasons: List<String>): String =
        reasons.joinToString(REASON_SEP) { it.replace("\\", "\\\\").replace("|", "\\|") }

    private fun decodeReasons(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            when {
                s[i] == '\\' && i + 1 < s.length && (s[i + 1] == '|' || s[i + 1] == '\\') -> {
                    cur.append(s[i + 1])
                    i += 2
                }
                s.startsWith(REASON_SEP, i) -> {
                    if (cur.isNotEmpty()) out += cur.toString()
                    cur.setLength(0)
                    i += REASON_SEP.length
                }
                else -> {
                    cur.append(s[i])
                    i++
                }
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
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
        time(t.lastSeen), if (t.jam) "ja" else "nein", encodeReasons(t.reasons),
    ).joinToString(";") { quote(it) }

    fun row(c: Coverage): String = time(c.from) + ";" + time(c.to)

    fun row(n: LineNotice): String =
        listOf(time(n.from), time(n.to), n.line, n.reason, n.text, time(n.created), time(n.updated), time(n.start), time(n.end), n.id).joinToString(";") { quote(it) }

    /** Unlesbare Zeilen (z. B. nach Stromausfall halb geschrieben) werden übersprungen. */
    fun parseTrips(text: String): List<TripRecord> = text.lineSequence().mapNotNull { l ->
        val f = split(l.trimEnd('\r'))
        if (f.size < 11) return@mapNotNull null
        val status = TripStatus.of(f[5]) ?: return@mapNotNull null
        val forecast = parseTime(f[6])
        val lastSeen = parseTime(f[8])
        if ((status == TripStatus.FORECAST || status == TripStatus.FROZEN) && forecast == null) return@mapNotNull null
        if (status == TripStatus.VANISHED && (forecast == null || lastSeen == null)) return@mapNotNull null
        TripRecord(
            planned = parseTime(f[0]) ?: return@mapNotNull null,
            line = f[1], rbl = f[2].toIntOrNull() ?: return@mapNotNull null, stop = f[3], towards = f[4],
            status = status, forecast = forecast, lastSeen = lastSeen, jam = f[9] == "ja",
            reasons = decodeReasons(f[10]),
        )
    }.toList()

    fun parseCoverage(text: String): List<Coverage> = text.lineSequence().mapNotNull { l ->
        val f = split(l.trimEnd('\r'))
        val from = parseTime(f.getOrNull(0)) ?: return@mapNotNull null
        val to = parseTime(f.getOrNull(1)) ?: return@mapNotNull null
        if (to < from) return@mapNotNull null
        Coverage(from, to)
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
        private val MONTH_RE = Regex("\\d{4}-\\d{2}")
        private const val NOTICE_KEEP_MS = 7 * 24 * 60 * 60_000L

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
        val needsHeader = !f.exists() || f.length() == 0L
        java.io.FileOutputStream(f, true).use { out ->
            if (needsHeader) out.write((header + "\n").toByteArray(Charsets.UTF_8))
            out.write((row + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    @Synchronized fun add(t: TripRecord) {
        val m = month(t.planned)
        append(tripsFile(m), TripCsv.TRIPS_HEADER, TripCsv.row(t))
        dirtyFile(m).createNewFile()
    }

    /** Teilt einen Zeitraum an Mitternacht. */
    private inline fun eachDay(start: Long, end: Long, block: (from: Long, to: Long) -> Unit) {
        if (start == end) {
            block(start, end)
            return
        }
        var from = start
        while (from < end) {
            val nextDay = TripTracker.timeAt(from, 24 * 60)
            block(from, minOf(end, nextDay))
            from = nextDay
        }
    }

    /** Schreibt den laufenden Beobachtungszeitraum. */
    @Synchronized fun addCoverage(c: Coverage) {
        if (c.to <= c.from) return
        val backwards = c.to < coverageWrittenTo
        eachDay(c.from, c.to) { from, to ->
            if (to > from && (backwards || to > coverageWrittenTo)) {
                val m = month(from)
                append(coverageFile(m), TripCsv.COVERAGE_HEADER, TripCsv.row(Coverage(from, to)))
                dirtyFile(m).createNewFile()
            }
        }
        coverageWrittenTo = c.to
    }

    /** Schreibt neue oder weiter bestehende Störungsmeldungen. */
    @Synchronized fun addNotices(notices: List<LineNotice>) {
        var maxTo = noticeWrittenTo.values.maxOrNull() ?: 0L
        for (n in notices) {
            if (n.to < n.from) continue
            val prev = noticeWrittenTo[n.key]
            val backwards = prev != null && n.to < prev
            val written = if (backwards) 0L else (prev ?: 0L)
            if (!backwards && n.to <= written) continue
            eachDay(n.from, n.to) { from, to ->
                if (backwards || to > written) {
                    val m = month(from)
                    append(noticesFile(m), TripCsv.NOTICES_HEADER, TripCsv.row(n.copy(from = from, to = to)))
                    dirtyFile(m).createNewFile()
                }
            }
            noticeWrittenTo[n.key] = n.to
            if (n.to > maxTo) maxTo = n.to
        }
        if (maxTo > 0L) {
            noticeWrittenTo.values.removeAll { it < maxTo - NOTICE_KEEP_MS }
        }
    }

    @Synchronized fun read(month: String): MonthData {
        fun text(f: File) = if (f.exists()) f.readText(Charsets.UTF_8) else ""
        return MonthData(emptyList(), emptyList())
            .merge(MonthData(TripCsv.parseTrips(text(tripsFile(month))), TripCsv.parseCoverage(text(coverageFile(month))),
                TripCsv.parseNotices(text(noticesFile(month)))))
    }

    /** Ob Fahrten dieses Monats am Gerät liegen. */
    @Synchronized fun has(month: String): Boolean = tripsFile(month).exists()

    @Synchronized fun dirtyMonths(): List<String> =
        dir.list().orEmpty().filter { it.startsWith("offen-") }
            .map { it.removePrefix("offen-") }
            .filter { MONTH_RE.matches(it) }
            .sorted()

    /** Alles neu übertragen, z. B. nach einem Wechsel des Repos. */
    @Synchronized fun markAllDirty() {
        dir.list().orEmpty().filter { it.startsWith("fahrten-") && it.endsWith(".csv") }
            .map { it.removePrefix("fahrten-").removeSuffix(".csv") }
            .filter { MONTH_RE.matches(it) }
            .forEach { dirtyFile(it).createNewFile() }
    }

    /**
     * Nach erfolgreicher Übertragung von [uploaded]: übernimmt den gemeinsamen Stand (so sind nach
     * einem Zurücksetzen des Tablets auch ältere Einträge wieder da). Kam inzwischen etwas dazu,
     * bleibt der Monat offen.
     */
    @Synchronized fun markUploaded(month: String, uploaded: MonthData) {
        val merged = uploaded.merge(read(month))
        val tripsCsv = TripCsv.trips(merged)
        val coverageCsv = TripCsv.coverage(merged)
        val noticesCsv = TripCsv.notices(merged)
        dir.mkdirs()
        write(tripsFile(month), tripsCsv)
        write(coverageFile(month), coverageCsv)
        write(noticesFile(month), noticesCsv)
        if (tripsCsv == TripCsv.trips(uploaded) && coverageCsv == TripCsv.coverage(uploaded) && noticesCsv == TripCsv.notices(uploaded)) {
            dirtyFile(month).delete()
        }
    }

    private fun write(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        var renamed = false
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) throw java.io.IOException("Speichern fehlgeschlagen: ${f.name}")
            renamed = true
        } finally {
            if (!renamed) tmp.delete()
        }
    }
}
