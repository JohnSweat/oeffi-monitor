package at.oeffimonitor

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Statistikseite: welche Abfahrt an welchem Wochentag wie oft und wie viel von der Planzeit abweicht.
 * Rechnet nur mit aufgezeichneten Fahrten und schreibt immer dazu, auf wie vielen sie beruht.
 */
object TripStats {
    /** Ältere Fahrten zählen nicht mehr mit, damit die Seite den heutigen Zustand zeigt. */
    const val WEEKS = 12
    /** Erst ab so vielen Fahrten und wenn mehr als die Hälfte betroffen ist, heißt eine Abweichung „regelmäßig“. */
    const val MIN_TRIPS = 4
    const val EARLY_MINUTES = 1

    private const val HOLIDAY = 7
    private const val WORKDAYS = 8
    private val DAYS = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag", "Feiertag", "Montag–Freitag")
    private val SHORT = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So", "Feiertag", "Mo–Fr")
    private const val NO_REASON = "kein Grund gemeldet"

    private val vienna = TimeZone.getTimeZone("Europe/Vienna")
    private val LINE_KEY = Regex("^([^0-9]*)(\\d+)(.*)$")
    private fun fmt(p: String) = SimpleDateFormat(p, Locale("de", "AT")).apply { timeZone = vienna }
    private fun flat(s: String) = s.replace(Regex("\\s+"), " ").trim()
    private fun cell(s: String) = flat(s).replace("\\", "\\\\").replace("|", "\\|")
    private fun html(s: String) = flat(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun compareLines(a: String, b: String): Int {
        val ma = LINE_KEY.matchEntire(a)
        val mb = LINE_KEY.matchEntire(b)
        if (ma != null && mb != null) {
            val prefix = ma.groupValues[1].compareTo(mb.groupValues[1])
            if (prefix != 0) return prefix
            val num = (ma.groupValues[2].toIntOrNull() ?: 0).compareTo(mb.groupValues[2].toIntOrNull() ?: 0)
            if (num != 0) return num
            val suffix = ma.groupValues[3].compareTo(mb.groupValues[3])
            if (suffix != 0) return suffix
        }
        return a.compareTo(b)
    }

    private fun mostCommon(values: List<String>): String =
        values.groupingBy { it }.eachCount().entries
            .sortedWith(compareBy({ -it.value }, { it.key }))
            .first().key

    /** Beginn des ausgewerteten Zeitraums. */
    fun from(now: Long): Long = TripTracker.timeAt(now, -WEEKS * 7 * 24 * 60)

    /** Kalendermonate, die der Zeitraum berührt, z. B. „2026-10“ bis „2026-12“. */
    fun months(now: Long): List<String> {
        val c = Calendar.getInstance(vienna, Locale.GERMAN).apply { timeInMillis = from(now); set(Calendar.DAY_OF_MONTH, 1) }
        return generateSequence(TripStore.month(c.timeInMillis)) { c.add(Calendar.MONTH, 1); TripStore.month(c.timeInMillis) }
            .takeWhile { it <= TripStore.month(now) }.toList()
    }

    /** Gesetzliche Feiertage in Österreich: An ihnen gilt ein anderer Fahrplan als am gleichen Wochentag sonst. */
    fun isHoliday(t: Long): Boolean {
        val c = Calendar.getInstance(vienna, Locale.GERMAN).apply { timeInMillis = t }
        val md = (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
        if (md in setOf(101, 106, 501, 815, 1026, 1101, 1208, 1225, 1226)) return true
        // Ostersonntag nach der gregorianischen Osterformel
        val y = c.get(Calendar.YEAR)
        val a = y % 19; val b = y / 100; val d = y % 100
        val h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30
        val l = (32 + 2 * (b % 4) + 2 * (d / 4) - h - d % 4) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val n = h + l - 7 * m + 114
        val easter = Calendar.getInstance(vienna, Locale.GERMAN).apply { clear(); set(y, n / 31 - 1, n % 31 + 1) }.get(Calendar.DAY_OF_YEAR)
        // Ostermontag, Christi Himmelfahrt, Pfingstmontag, Fronleichnam
        return c.get(Calendar.DAY_OF_YEAR) - easter in setOf(1, 39, 50, 60)
    }

    private fun day(t: Long): Int = if (isHoliday(t)) HOLIDAY else
        (Calendar.getInstance(vienna, Locale.GERMAN).apply { timeInMillis = t }.get(Calendar.DAY_OF_WEEK) + 5) % 7

    /** Zusammenfassung mehrerer Fahrten, alle mit Prognose. */
    private class Group(val trips: List<TripRecord>) {
        val n = trips.size
        /** Median: die mittlere Abweichung der Größe nach, einzelne Ausreißer verzerren sie nicht. */
        val typical: Int = trips.map { it.forecast!! - it.planned }.sorted().let { s ->
            ((s[(s.size - 1) / 2] + s[s.size / 2]) / 2 / 60_000L).toInt()
        }
        fun often(affected: (TripRecord) -> Boolean) = n >= MIN_TRIPS && trips.count(affected) * 2 > n
    }

    private fun late(t: TripRecord) = t.delayMinutes!! >= TripReport.LATE_MINUTES
    private fun early(t: TripRecord) = t.delayMinutes!! <= -EARLY_MINUTES

    private fun reasons(trips: List<TripRecord>): String = trips
        .flatMap { t -> (t.reasons.map(::kind) + if (t.jam) listOf("Stau in der Zufahrt") else emptyList()).distinct().ifEmpty { listOf(NO_REASON) } }
        .groupingBy { it }.eachCount().entries.sortedWith(compareBy({ it.key == NO_REASON }, { -it.value }, { it.key }))
        .joinToString(", ") { "${it.value}× ${it.key}" }

    /** „Falschparker“ aus „Falschparker (Ort), veröffentlicht 12:03“. */
    private fun kind(reason: String) = reason.substringBefore(", veröffentlicht ").substringBefore(" (").trim()

    private fun minutes(m: Int) = when { m > 0 -> "+$m min"; m < 0 -> "−${-m} min"; else -> "0 min" }

    fun page(data: MonthData, now: Long): String = buildString {
        val hm = fmt("HH:mm")
        val date = fmt("dd.MM.yyyy")
        val since = from(now)
        val all = data.trips.filter { it.planned >= since }
        val trips = all.filter { it.delayMinutes != null }
        append("# Statistik: Wann ist welcher Bus zu spät?\n\n")
        append("Stand ${fmt("dd.MM.yyyy, HH:mm").format(now)} Uhr. ")
        if (trips.isEmpty()) {
            append("In den letzten $WEEKS Wochen gibt es noch keine Fahrt mit Prognose.\n")
            return@buildString
        }
        append("Fahrten mit Prognose: ${trips.size}, vom ${date.format(trips.minOf { it.planned })} bis ")
        append("${date.format(trips.maxOf { it.planned })} (höchstens die letzten $WEEKS Wochen).")
        if (all.size > trips.size) append(" Ohne Prognose und deshalb nicht gezählt: ${all.size - trips.size}.")
        append(" [Was die Angaben bedeuten](README.md)\n\n")
        append("Grundlage ist die **letzte Prognose der Wiener Linien vor der Abfahrt**, keine gemessene Abfahrt.\n")

        data class PlatformInfo(val line: String, val rbl: Int, val stop: String, val towards: String)
        class Slot(val platform: PlatformInfo, val time: String, val day: Int, val group: Group)

        val platformOrder = Comparator<Pair<String, Int>> { a, b ->
            compareLines(a.first, b.first).takeIf { it != 0 } ?: a.second.compareTo(b.second)
        }
        val platforms = trips.groupBy { it.line to it.rbl }.toSortedMap(platformOrder)
        val platformInfos = platforms.entries.associate { (k, p) ->
            k to PlatformInfo(k.first, k.second, mostCommon(p.map { it.stop }), mostCommon(p.map { it.towards }))
        }
        val slots = platforms.entries.flatMap { (k, p) ->
            val info = platformInfos.getValue(k)
            p.groupBy { hm.format(it.planned) }.toSortedMap().flatMap { (time, t) ->
                val byDay = t.groupBy { day(it.planned) }.toSortedMap().toMutableMap()
                t.filter { day(it.planned) < 5 }.let { if (it.isNotEmpty()) byDay[WORKDAYS] = it }
                byDay.map { (d, g) -> Slot(info, time, d, Group(g)) }
            }
        }

        val slotOrder = Comparator<Slot> { a, b ->
            compareLines(a.platform.line, b.platform.line).takeIf { it != 0 }
                ?: a.platform.rbl.compareTo(b.platform.rbl).takeIf { it != 0 }
                ?: a.time.compareTo(b.time).takeIf { it != 0 }
                ?: (if (a.day == WORKDAYS) -1 else a.day).compareTo(if (b.day == WORKDAYS) -1 else b.day)
        }

        fun table(title: String, head: String, none: String, affected: (TripRecord) -> Boolean) {
            append("\n## $title\n\n")
            val found = slots.filter { it.group.often(affected) }
            if (found.isEmpty()) {
                append(none)
                if (slots.none { it.group.n >= MIN_TRIPS }) append(" Dafür braucht es je Abfahrt mindestens $MIN_TRIPS beobachtete Fahrten, bisher sind es höchstens ${slots.maxOf { it.group.n }}.")
                append("\n")
                return
            }
            append("| Linie | Haltestelle | Richtung | Tag | Planzeit | $head | Typisch | Offizielle Meldungen zur selben Zeit |\n|---|---|---|---|---|---:|---:|---|\n")
            for (s in found.sortedWith(slotOrder)) {
                append("| ${cell(s.platform.line)} | ${cell(s.platform.stop)} | ${cell(s.platform.towards)} | ${DAYS[s.day]} | **${s.time}** | ")
                val hit = s.group.trips.filter(affected)
                append("${hit.size} von ${s.group.n} | **${minutes(s.group.typical)}** | ${cell(reasons(hit))} |\n")
            }
        }
        table("Regelmäßig zu spät", "Zu spät", "Noch keine Abfahrt war regelmäßig ${TripReport.LATE_MINUTES} Minuten oder mehr zu spät.", ::late)
        table("Regelmäßig zu früh", "Zu früh", "Noch keine Abfahrt war regelmäßig $EARLY_MINUTES Minute oder mehr zu früh.", ::early)

        append("\n## Jede Abfahrt nach Wochentag\n\n")
        append("„+5 min (7/8)“ heißt: typisch 5 Minuten zu spät, 7 von 8 Fahrten waren ${TripReport.LATE_MINUTES} Minuten oder mehr zu spät. ")
        append("**Fett** ist, was als regelmäßig zu spät gilt. Leer heißt: keine Fahrt mit Prognose beobachtet.\n")
        for (info in platformInfos.values) {
            val own = slots.filter { it.platform == info }
            val days = (0..WORKDAYS).filter { d -> own.any { it.day == d } }
            append("\n<details>\n<summary>Linie ${html(info.line)}, ${html(info.stop)} Richtung ${html(info.towards)}</summary>\n\n")
            append("| Planzeit | ${days.joinToString(" | ") { SHORT[it] }} |\n|---|${days.joinToString("") { "---|" }}\n")
            own.groupBy { it.time }.toSortedMap().forEach { (time, row) ->
                append("| $time |")
                for (d in days) {
                    val g = row.firstOrNull { it.day == d }?.group
                    val text = g?.let { "${minutes(it.typical)} (${it.trips.count(::late)}/${it.n})" }.orEmpty()
                    append(if (g?.often(::late) == true) " **$text** |" else " $text |")
                }
                append("\n")
            }
            append("\n</details>\n")
        }

        append("\n## Offizielle Meldungen der Wiener Linien\n\n")
        val lateTrips = trips.filter(::late)
        if (lateTrips.isNotEmpty()) append("Zu den ${lateTrips.size} Fahrten ab ${TripReport.LATE_MINUTES} Minuten Verspätung: ${reasons(lateTrips)}.\n\n")
        // Geänderter Wortlaut und jeder Tag sind eigene Einträge, gezählt wird jede Meldung einmal
        val notices = data.notices.filter { it.to >= since }
        if (notices.isEmpty()) append("In diesem Zeitraum gab es keine Meldung zu den beobachteten Linien.\n")
        else {
            append("| Linie | Grund | Meldungen | Zuletzt in den Live-Daten |\n|---|---|---:|---|\n")
            val noticeOrder = Comparator<Triple<Pair<String, String>, Int, Long>> { a, b ->
                compareLines(a.first.first, b.first.first).takeIf { it != 0 }
                    ?: (-a.second).compareTo(-b.second).takeIf { it != 0 }
                    ?: a.first.second.compareTo(b.first.second)
            }
            notices.groupBy { it.line to kind(it.reason) }.entries
                .map { (k, v) -> Triple(k, v.distinctBy { it.id.ifEmpty { it.text } }.size, v.maxOf { it.to }) }
                .sortedWith(noticeOrder)
                .forEach { (k, count, last) -> append("| ${cell(k.first)} | ${cell(k.second)} | $count | ${date.format(last)} |\n") }
            append("\nDer genaue Wortlaut mit Uhrzeit steht auf der Seite des jeweiligen Monats.\n")
        }
    }
}
