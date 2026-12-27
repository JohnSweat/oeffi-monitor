package at.oeffimonitor

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Was sich über eine Fahrt aus den Daten der Wiener Linien belegen lässt. */
enum class TripStatus(val key: String) {
    /** Bis zur Abfahrt mit eigener Prognose beobachtet. */
    FORECAST("prognose"),
    /** Zuletzt nur die Planzeit gemeldet: keine Aussage über Verspätung oder Ausfall möglich. */
    PLAN_ONLY("nur_planzeit"),
    /** Vor der gemeldeten Abfahrt aus den Live-Daten verschwunden, Ursache unbekannt. */
    VANISHED("verschwunden"),
    /** Zuletzt mit großer Verspätung gemeldet, die nie kleiner wurde (siehe [FrozenForecasts]): Ob und wann der Bus fuhr, ist unbekannt. */
    FROZEN("eingefroren"),
    /** Steht im Fahrplan, kam aber nie in den Live-Daten vor. Kein Beleg für einen Ausfall. */
    NOT_LIVE("nicht_in_live_daten");

    companion object {
        fun of(key: String): TripStatus? = values().firstOrNull { it.key == key }
    }
}

/** Eine abgeschlossene Fahrt im Protokoll. Zeiten in Millisekunden nach der Uhr der Wiener Linien. */
data class TripRecord(
    val planned: Long,
    val line: String,
    val rbl: Int,
    val stop: String,
    val towards: String,
    val status: TripStatus,
    /** Letzte gemeldete Abfahrtszeit; null, wenn die Fahrt nie in den Live-Daten stand. */
    val forecast: Long? = null,
    /** Wann die Fahrt zuletzt in den Live-Daten stand. */
    val lastSeen: Long? = null,
    /** Die Wiener Linien meldeten, solange die Fahrt angezeigt wurde, Stau in der Zufahrt. */
    val jam: Boolean = false,
    /** Störungsmeldungen zur Linie im selben Zeitraum, im Wortlaut der Wiener Linien. */
    val reasons: List<String> = emptyList(),
) {
    /** Ohne Ziel: Das ändert die API manchmal, während die Fahrt schon angezeigt wird. */
    val key: String get() = "$planned|$line|$rbl"

    /** Verspätung in vollen Minuten, abgerundet (2:59 min = 2). Null, wenn nicht belegt. */
    val delayMinutes: Int?
        get() = if (status == TripStatus.FORECAST && forecast != null) ((forecast - planned) / 60_000L).toInt() else null
}

/** Zeitraum, in dem ohne größere Lücke abgefragt wurde. */
data class Coverage(val from: Long, val to: Long)

/**
 * Eine Störungsmeldung der Wiener Linien für eine Linie. [from] und [to] sagen, wann sie in den
 * Live-Daten stand, nicht, wie lange die Störung dauerte.
 */
data class LineNotice(
    val id: String,
    val line: String,
    val reason: String,
    /** Wortlaut der Wiener Linien. */
    val text: String,
    val from: Long,
    val to: Long,
    /** Laut Wiener Linien: Meldung erstellt, zuletzt geändert, Störung von … bis. */
    val created: Long? = null,
    val updated: Long? = null,
    val start: Long? = null,
    val end: Long? = null,
) {
    /** Ändern die Wiener Linien Grund oder Wortlaut, ist das ein eigener Eintrag. */
    val key: String get() = "$id|$line|$reason|$text"
}

/**
 * Verfolgt aus den laufenden Abfragen jede Fahrt bis zu ihrer Abfahrt und hält fest, was die
 * Wiener Linien zuletzt gemeldet haben. Rechnet nur mit gemeldeten Werten, schätzt nichts.
 * Kennt weder Android noch Dateien, damit sich die Regeln einzeln testen lassen.
 */
class TripTracker(
    /** Planabfahrten rund um einen Zeitpunkt, als Minuten ab Mitternacht (Wien); null = kein Fahrplan. */
    private val timetable: (rbl: Int, line: String, now: Long) -> IntArray?,
) {
    companion object {
        /** Längere Pausen zwischen zwei Abfragen gelten als Beobachtungslücke. */
        const val MAX_GAP_MS = 90_000L
        /** So lange muss eine Fahrt fehlen, bevor sie abgeschlossen wird (einzelne Aussetzer der API). */
        private const val GONE_MS = 60_000L
        /** Verschwindet eine Fahrt höchstens so lange vor der gemeldeten Abfahrt, gilt sie als abgefahren. */
        private const val DEPARTED_MS = 90_000L
        /** So lange vor und nach der Planzeit muss lückenlos beobachtet worden sein, bevor eine Fahrt als fehlend gilt. */
        private const val MISSING_BEFORE_MS = 15 * 60_000L
        private const val MISSING_AFTER_MS = 5 * 60_000L
        /** Live-Planzeiten weichen auf manchen Linien durchgehend um 2 Minuten von den Fahrplandaten ab. */
        private const val MATCH_MINUTES = 5
        private const val KEEP_MS = 3 * 60 * 60_000L
        private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")

        /** „19:55“, an einem anderen Tag als [day] „23.12., 19:55“. */
        fun clock(t: Long, day: Long): String =
            SimpleDateFormat(if (timeAt(t, 0) == timeAt(day, 0)) "HH:mm" else "dd.MM., HH:mm", Locale.GERMAN)
                .apply { timeZone = vienna }.format(t)

        /** Zeitstempel für Minute [minute] (auch negativ oder ab 1440) des Wiener Kalendertags von [day]. */
        fun timeAt(day: Long, minute: Int): Long = Calendar.getInstance(vienna, Locale.GERMAN).apply {
            timeInMillis = day
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private data class Platform(val rbl: Int, val line: String)

    private class Open(
        val planned: Long, val platform: Platform,
        var stop: String, var towards: String, var forecast: Long, var realtime: Boolean,
        var lastSeen: Long, var jam: Boolean, var firstMissing: Long? = null,
        /** Letzte eigene Prognose und wann sie gemeldet wurde. */
        var real: Long? = null, var realSeen: Long = 0L, var leftEarly: Boolean = false,
        var frozen: Boolean = false,
    )

    private class Info(var info: TrafficInfo, val firstSeen: Long, var lastSeen: Long) {
        /** Frühester gemeldeter Beginn: Bei Verlängerungen rückt die API den Beginn nach hinten. */
        var start: Long = info.start ?: firstSeen
    }

    private val frozenForecasts = FrozenForecasts()
    private val open = LinkedHashMap<Pair<Platform, Long>, Open>()
    /** Alle zuletzt gesehenen Planzeiten je Tafel, um fehlende Fahrten zu erkennen. */
    private val seen = HashMap<Platform, HashSet<Long>>()
    /** Haltestellenname und Ziel je Tafel. */
    private val names = HashMap<Platform, Pair<String, String>>()
    private val infos = LinkedHashMap<String, Info>()
    /** Bis zu diesem Planzeitpunkt ist schon geprüft, ob Fahrten fehlen. */
    private var missingCheckedTo = 0L

    /** Aktueller lückenloser Beobachtungszeitraum. */
    var coverage: Coverage? = null
        private set

    /** Nach geänderter Auswahl: Entfernte Haltestellen dürfen nicht als verschwundene Fahrten erscheinen. */
    fun reset() {
        open.clear(); seen.clear(); names.clear(); infos.clear()
        coverage = null
    }

    /** Verarbeitet eine erfolgreiche Abfrage und liefert die damit abgeschlossenen Fahrten. */
    fun ingest(boards: List<LineBoard>, trafficInfos: List<TrafficInfo>, now: Long): List<TripRecord> {
        val before = coverage
        // Uhr springt zurück (z. B. Zeitkorrektur) oder Lücke: neuer Zeitraum
        val continuous = before != null && now >= before.to && now - before.to <= MAX_GAP_MS
        coverage = Coverage(if (continuous) before!!.from else now, now)
        if (!continuous) missingCheckedTo = now

        trafficInfos.forEach { ti ->
            val id = "${ti.id}|${ti.reason}|${ti.location}|${ti.title}|${ti.description}"
            val known = infos[id]
            if (known == null) infos[id] = Info(ti, now, now) else {
                // Fällt die Abfrage mit den Zeiten einmal aus, die schon bekannten behalten
                val old = known.info
                known.info = ti.copy(
                    start = ti.start ?: old.start, end = ti.end ?: old.end,
                    created = ti.created ?: old.created, updated = ti.updated ?: old.updated,
                )
                known.lastSeen = now
                known.start = minOf(known.start, ti.start ?: known.start)
            }
        }

        val frozen = frozenForecasts.find(boards, now)
        for (b in boards) {
            val platform = Platform(b.rbl, b.line)
            names[platform] = b.stopTitle to b.towards
            for (d in b.departures) {
                seen.getOrPut(platform) { HashSet() } += d.planned
                val o = open.getOrPut(platform to d.planned) {
                    Open(d.planned, platform, b.stopTitle, d.towards, d.time, d.realtime, now, b.trafficJam)
                }
                o.stop = b.stopTitle
                o.towards = d.towards
                // Fährt ein Bus vor der Planzeit ab, springt die API danach bis zur Planzeit auf die
                // Planzeit zurück (an echten Daten gesehen, 24.12.2026). Dann zählt die Prognose davor.
                val real = o.real
                val leftEarly = !d.realtime && real != null && real < d.planned &&
                    now >= real - DEPARTED_MS && (o.leftEarly || now - o.realSeen <= MAX_GAP_MS)
                o.leftEarly = leftEarly
                if (d.realtime) { o.real = d.time; o.realSeen = now }
                o.forecast = if (leftEarly) real!! else d.time
                o.realtime = d.realtime || leftEarly
                o.frozen = Triple(b.rbl, b.line, d.planned) in frozen
                o.lastSeen = now
                o.jam = o.jam || (b.trafficJam && d === b.departures.first())
                o.firstMissing = null
            }
        }

        val done = ArrayList<TripRecord>()
        val it = open.values.iterator()
        while (it.hasNext()) {
            val o = it.next()
            if (o.lastSeen == now) continue
            val firstMissing = o.firstMissing ?: now.also { t -> o.firstMissing = t }
            if (now - firstMissing < GONE_MS) continue
            it.remove()
            // Während der Lücke könnte alles passiert sein: nichts behaupten
            if (firstMissing - o.lastSeen > MAX_GAP_MS) continue
            done += record(o)
        }
        done += missing(now)

        seen.values.forEach { s -> s.removeAll { p -> p < now - KEEP_MS } }
        infos.values.removeAll { i -> i.lastSeen < now - KEEP_MS }
        return done
    }

    private fun record(o: Open): TripRecord {
        val status = when {
            o.frozen -> TripStatus.FROZEN
            o.forecast - o.lastSeen > DEPARTED_MS -> TripStatus.VANISHED
            o.realtime -> TripStatus.FORECAST
            else -> TripStatus.PLAN_ONLY
        }
        return TripRecord(
            o.planned, o.platform.line, o.platform.rbl, o.stop, o.towards, status, o.forecast, o.lastSeen, o.jam,
            reasons(o.platform, minOf(o.planned, o.forecast), maxOf(o.planned, o.forecast)),
        )
    }

    /**
     * Fahrten aus dem Fahrplan, die in den Live-Daten nie vorkamen. Nur wenn rund um die Planzeit
     * lückenlos abgefragt wurde und die Tafel in dieser Zeit überhaupt Daten hatte.
     */
    private fun missing(now: Long): List<TripRecord> {
        val cov = coverage ?: return emptyList()
        val from = maxOf(missingCheckedTo, cov.from + MISSING_BEFORE_MS)
        val to = now - MISSING_AFTER_MS
        if (to - from < 60_000L) return emptyList()
        missingCheckedTo = to
        val out = ArrayList<TripRecord>()
        for ((platform, name) in names) {
            // Plan des Tages von [to], nicht von [now]: Kurz nach Mitternacht fehlten sonst die letzten Fahrten davor
            val plan = (timetable(platform.rbl, platform.line, to) ?: continue)
                .map { timeAt(to, it) }.sorted()
            val live = seen[platform].orEmpty()
            for (p in plan) {
                if (p <= from || p > to) continue
                // Jede Live-Fahrt zählt nur für die Planabfahrt, der sie am nächsten liegt
                val found = live.any { l ->
                    abs(l - p) < (MATCH_MINUTES + 1) * 60_000L && plan.none { q -> abs(l - q) < abs(l - p) }
                }
                if (!found) out += TripRecord(
                    p, platform.line, platform.rbl, name.first, name.second, TripStatus.NOT_LIVE,
                    reasons = reasons(platform, p, p),
                )
            }
        }
        return out
    }

    /** Störungsmeldungen, die diese Linie nennen und im Zeitraum [from] bis [to] galten. */
    private fun reasons(platform: Platform, from: Long, to: Long): List<String> = TrafficInfo.withoutRepeats(
        infos.values.filter { i ->
            i.info.concerns(platform.line) && i.start <= to && minOf(i.info.end ?: i.lastSeen, i.lastSeen) >= from
        }.map { it.info }).map { ti -> ti.reasonText + (ti.created?.let { ", veröffentlicht " + clock(it, from) } ?: "") }.distinct()

    /** Alle beobachteten Störungsmeldungen je Linie in [lines], auch ohne verspätete Fahrt. */
    fun notices(lines: Set<String>): List<LineNotice> = infos.values.flatMap { i ->
        val ti = i.info
        lines.filter { ti.concerns(it) }.map { line ->
            // Kurztexte haben keinen eigenen Grund und je Anzeige eine andere Kennung
            LineNotice(if (ti.reason.isEmpty()) "" else ti.id, line, ti.reasonText, ti.description,
                i.firstSeen, i.lastSeen, ti.created, ti.updated, ti.start, ti.end)
        }
    }
}
