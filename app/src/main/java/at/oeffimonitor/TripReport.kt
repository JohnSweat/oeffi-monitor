package at.oeffimonitor

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Schreibt aus den aufgezeichneten Fahrten die lesbaren Seiten für GitHub (Markdown). */
object TripReport {
    /** Ab so vielen vollen Minuten steht eine Verspätung in der Tagestabelle. Die CSV enthält alle Fahrten. */
    const val LATE_MINUTES = 3

    private val at = Locale("de", "AT")
    private fun fmt(p: String) = SimpleDateFormat(p, at).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }
    private fun hm(t: Long) = fmt("HH:mm").format(t)
    private fun flat(s: String) = s.replace(Regex("\\s+"), " ").trim()
    private fun cell(s: String) = flat(s).replace("\\", "\\\\").replace("|", "\\|")

    /** „Dezember 2026“ für „2026-12“. */
    fun monthName(month: String): String = fmt("MMMM yyyy").format(fmt("yyyy-MM").parse(month)!!)

    private fun reason(t: TripRecord): String {
        val parts = t.reasons + if (t.jam) listOf("Stau in der Zufahrt") else emptyList()
        return if (parts.isEmpty()) "kein Grund gemeldet" else parts.joinToString("; ")
    }

    fun month(month: String, data: MonthData, now: Long): String = buildString {
        append("# Verspätungen im ${monthName(month)}\n\n")
        append("Stand ${fmt("dd.MM.yyyy, HH:mm").format(now)} Uhr. [Wie diese Seite zu lesen ist](README.md)\n\n")
        append("Alle Verspätungen beruhen auf der **letzten Prognose der Wiener Linien vor der Abfahrt**, ")
        append("nicht auf gemessenen Abfahrten.\n\n")

        append("## Überblick\n\n")
        append("| Linie | Haltestelle | Richtung | Fahrten mit Prognose | davon ab $LATE_MINUTES min zu spät | Größte Verspätung |\n")
        append("|---|---|---|---:|---:|---:|\n")
        data.trips.groupBy { it.line to it.rbl }.toSortedMap(compareBy({ it.first }, { it.second })).forEach { (k, trips) ->
            val known = trips.mapNotNull { it.delayMinutes }
            val max = known.maxOrNull()?.takeIf { it > 0 }
            // Kurzgeführte Fahrten haben ein anderes Ziel: das häufigste nennen
            val towards = trips.groupingBy { it.towards }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            val stop = trips.groupingBy { it.stop }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            append("| ${cell(k.first)} | ${cell(stop)} | ${cell(towards)} | ${known.size} | ")
            append("${known.count { it >= LATE_MINUTES }} | ${max?.let { "$it min" } ?: "–"} |\n")
        }

        val dayKey = fmt("yyyy-MM-dd")
        val trips = data.trips.groupBy { dayKey.format(it.planned) }
        val coverage = data.coverage.groupBy { dayKey.format(it.from) }
        val notices = data.notices.groupBy { dayKey.format(it.from) }
        for (day in (trips.keys + coverage.keys + notices.keys).sortedDescending()) {
            append(day(trips[day].orEmpty(), coverage[day].orEmpty(), notices[day].orEmpty()))
        }
    }

    /** Ende um Mitternacht als 24:00 schreiben. */
    private fun span(from: Long, to: Long) =
        hm(from) + "–" + if (to == TripTracker.timeAt(from, 24 * 60)) "24:00" else TripTracker.clock(to, from)

    private fun day(trips: List<TripRecord>, coverage: List<Coverage>, notices: List<LineNotice>): String = buildString {
        val any = trips.firstOrNull()?.planned ?: coverage.firstOrNull()?.from ?: notices.first().from
        append("\n## ${fmt("EEEE, dd.MM.yyyy").format(any)}\n\n")
        append("Beobachtet: ")
        append(if (coverage.isEmpty()) "keine Angabe" else coverage.joinToString(", ") { span(it.from, it.to) })
        append(". Fahrten mit Prognose: ${trips.count { it.status == TripStatus.FORECAST }}")
        val planOnly = trips.count { it.status == TripStatus.PLAN_ONLY }
        if (planOnly > 0) append(", nur mit Planzeit: $planOnly")
        append(".\n\n")

        val late = trips.filter { (it.delayMinutes ?: 0) >= LATE_MINUTES && it.forecast != null }
        if (late.isEmpty()) append("Keine beobachtete Fahrt war laut Prognose $LATE_MINUTES Minuten oder mehr zu spät.\n")
        else {
            append("| Planzeit | Prognose | Zu spät | Linie | Haltestelle | Richtung | Offizielle Meldung zur selben Zeit |\n")
            append("|---|---|---:|---|---|---|---|\n")
            for (t in late) {
                val fc = t.forecast ?: continue
                append("| ${hm(t.planned)} | ${TripTracker.clock(fc, t.planned)} | **${t.delayMinutes} min** | ${cell(t.line)} | ")
                append("${cell(t.stop)} | ${cell(t.towards)} | ${cell(reason(t))} |\n")
            }
        }

        if (notices.isNotEmpty()) {
            append("\n**Offizielle Meldungen der Wiener Linien** (gelten für die Linie, nicht für einen bestimmten Bus):\n\n")
            append("| Veröffentlicht | Linie | Grund | Wortlaut | Störung von–bis | In den Live-Daten |\n|---|---|---|---|---|---|\n")
            for (n in notices.sortedWith(compareBy({ it.created ?: it.from }, { it.line }))) {
                fun t(x: Long?) = x?.let { TripTracker.clock(it, n.from) }
                val published = t(n.created)
                val changed = t(n.updated)?.takeIf { it != published }
                val timeInfo = when {
                    published != null && changed != null -> "$published, geändert $changed"
                    published != null -> published
                    changed != null -> "geändert $changed"
                    else -> "keine Angabe"
                }
                append("| $timeInfo | ${cell(n.line)} | ${cell(n.reason)} | ${cell(n.text)} | ")
                append(if (n.start == null && n.end == null) "keine Angabe" else "${t(n.start) ?: "?"}–${t(n.end) ?: "?"}")
                append(" | ${span(n.from, n.to)} |\n")
            }
        }

        val open = trips.filter { it.status == TripStatus.VANISHED || it.status == TripStatus.FROZEN || it.status == TripStatus.NOT_LIVE }
        if (open.isNotEmpty()) {
            append("\n**Ungeklärt** (kein Beleg für einen Ausfall):\n\n")
            for (t in open) {
                append("- ${hm(t.planned)}, Linie ${flat(t.line)}, ${flat(t.stop)} Richtung ${flat(t.towards)}: ")
                val desc = when (t.status) {
                    TripStatus.NOT_LIVE -> "steht im Fahrplan, kam in den Live-Daten nicht vor."
                    TripStatus.FROZEN -> t.forecast?.let {
                        "zuletzt mit Abfahrt ${TripTracker.clock(it, t.planned)} gemeldet, aber die Verspätung wurde nie kleiner."
                    } ?: "zuletzt mit eingefrorener Prognose gemeldet (keine Abfahrtszeit vorhanden)."
                    else -> {
                        val seen = t.lastSeen?.let { TripTracker.clock(it, t.planned) }
                        val fc = t.forecast?.let { TripTracker.clock(it, t.planned) }
                        when {
                            seen != null && fc != null -> "zuletzt um $seen mit Abfahrt $fc gemeldet, danach nicht mehr in den Live-Daten."
                            fc != null -> "zuletzt mit Abfahrt $fc gemeldet, danach nicht mehr in den Live-Daten."
                            seen != null -> "zuletzt um $seen gemeldet, danach nicht mehr in den Live-Daten."
                            else -> "vor der Abfahrt nicht mehr in den Live-Daten."
                        }
                    }
                }
                append(desc)
                append(" Gemeldet zur selben Zeit: ${flat(reason(t))}.\n")
            }
        }
    }

    fun readme(months: List<String>): String = buildString {
        append("# Verspätungsprotokoll\n\n")
        append("Der Öffi Monitor schreibt hier mit, wie pünktlich die Busse an den gewählten Haltestellen laut ")
        append("Wiener Linien sind. Diese Seiten entstehen automatisch, eigene Änderungen werden überschrieben.\n\n")
        append("**[Statistik: Wann ist welcher Bus zu spät?](statistik.md)**\n\n")
        append("Läuft das Tablet? [Zustand des Tablets](tablet.md)\n\n")
        append("## Monate\n\n")
        months.sortedDescending().forEach { append("- [${monthName(it)}]($it.md) (alle Fahrten: [CSV](daten/fahrten-$it.csv))\n") }
        append("""

## Was die Angaben bedeuten

- **Planzeit:** Abfahrt laut Wiener Linien.
- **Prognose:** die letzte Abfahrtszeit, die die Wiener Linien vor der Abfahrt gemeldet haben. Das Tablet fragt
  etwa alle 20 Sekunden ab. Es ist **keine gemessene Abfahrt**.
- **Zu spät:** Prognose minus Planzeit in vollen Minuten, abgerundet. Die Tabelle zeigt Fahrten ab $LATE_MINUTES Minuten.
- **Offizielle Meldung zur selben Zeit:** Störungsmeldungen der Wiener Linien für diese Linie und Stau in der Zufahrt. Dass
  genau das die Verspätung verursacht hat, geht aus den Daten nicht hervor. Ohne Meldung steht dort „kein Grund gemeldet“.
- **Offizielle Meldungen:** alle Störungsmeldungen der Wiener Linien zu den gewählten Linien, auch wenn kein Bus zu
  spät war. Veröffentlichung, Änderung und Dauer der Störung sind Angaben der Wiener Linien. „In den Live-Daten“
  sagt, wann das Tablet die Meldung gesehen hat. Ändert sich der Wortlaut, steht er als eigene Zeile da.
- **Nur mit Planzeit:** Bis zur Abfahrt kam keine eigene Prognose. Ob der Bus pünktlich, verspätet oder gar nicht
  fuhr, ist unbekannt.
- **Ungeklärt:** Die Fahrt steht im Fahrplan, fehlte aber in den Live-Daten, oder sie verschwand dort vor der
  Abfahrt. Das kann ein Ausfall sein, aber auch eine Abweichung in den Daten. Dazu zählen auch Verspätungen ab
  ${FrozenForecasts.LATE_MS / 60_000L} Minuten, bei denen sich die Prognose nicht bewegte: Dahinter steht vermutlich kein georteter Bus.
- **Typisch** (Statistik): der Median, also die mittlere Abweichung, wenn man alle Fahrten der Größe nach ordnet.
- **Regelmäßig** (Statistik): mindestens ${TripStats.MIN_TRIPS} beobachtete Fahrten, davon mehr als die Hälfte betroffen. Als zu spät
  zählen ab $LATE_MINUTES Minuten, als zu früh ab ${TripStats.EARLY_MINUTES} Minute. Gesetzliche Feiertage zählen nicht zum Wochentag.
- **Beobachtet:** Außerhalb dieser Zeiten kamen keine Daten an, zum Beispiel ohne Strom oder WLAN.

Datenquelle: Wiener Linien, Echtzeitdaten und Fahrplandaten, Lizenz CC BY 4.0.
""".trimStart('\n').let { "\n$it" })
    }
}
