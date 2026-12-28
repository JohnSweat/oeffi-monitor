package at.oeffimonitor

/**
 * Erkennt Fahrten mit großer Verspätung, hinter denen kein fahrender Bus steht, für Tafel und Protokoll.
 * In den Live-Daten gibt es zwei Formen (Aufzeichnungen vom 26. und 28.12.2026):
 * - Die Verspätung bleibt bei jeder Abfrage auf die Sekunde gleich.
 * - Die Abfahrt rückt genau mit der Uhr weiter, der Bus kommt nie näher.
 *
 * Gemeinsam ist beiden: Die Verspätung wird nie kleiner. Bei Bussen, die wirklich fahren, sinkt sie
 * alle paar Minuten ein wenig, auch wenn sie insgesamt wächst. Eine echte große Verspätung bleibt
 * daher zu sehen.
 */
class FrozenForecasts {
    companion object {
        /** Darunter bleibt jede Fahrt: Auch echte Prognosen sinken manchmal eine Weile nicht. */
        const val LATE_MS = 20 * 60_000L
        const val SANK_MS = 5_000L
        /** Springt die Prognose zwischen zwei Abfragen weiter, gilt das frühere Sinken nicht mehr. */
        const val JUMP_MS = 10 * 60_000L
        /** So lange gilt eine Fahrt als echt, nachdem ihre Verspätung zuletzt kleiner wurde. */
        const val ALIVE_MS = 10 * 60_000L
    }

    /** [peak] ist die größte Verspätung, seit sie zuletzt kleiner wurde. */
    private class Seen(val peak: Long, val at: Long, val sankAt: Long?)
    private val seen = HashMap<Triple<Int, String, Long>, Seen>()

    fun clear() {
        seen.clear()
    }

    /** Boards ohne die eingefrorenen Fahrten. [now] nach der Uhr der Wiener Linien. */
    fun apply(boards: List<LineBoard>, now: Long): List<LineBoard> {
        val frozen = find(boards, now)
        return boards.map { b -> b.copy(departures = b.departures.filterNot { Triple(b.rbl, b.line, it.planned) in frozen }) }
    }

    /** Eingefrorene Fahrten als Haltepunkt, Linie und Planzeit. Jede Abfrage genau einmal übergeben. */
    fun find(boards: List<LineBoard>, now: Long): Set<Triple<Int, String, Long>> {
        seen.values.removeAll { now - it.at < 0L || now - it.at > TripTracker.MAX_GAP_MS }
        return boards.flatMap { b -> b.departures.filter { frozen(b, it, now) }.map { Triple(b.rbl, b.line, it.planned) } }.toSet()
    }

    private fun frozen(b: LineBoard, d: Departure, now: Long): Boolean {
        if (!d.realtime) return false
        val key = Triple(b.rbl, b.line, d.planned)
        val late = d.time - d.planned
        val old = seen[key]
        val s = when {
            old == null || late - old.peak > JUMP_MS -> Seen(late, now, null)
            old.peak - late >= SANK_MS -> Seen(late, now, now)
            else -> Seen(maxOf(late, old.peak), now, old.sankAt)
        }
        seen[key] = s
        return late >= LATE_MS && (s.sankAt == null || now - s.sankAt > ALIVE_MS)
    }
}
