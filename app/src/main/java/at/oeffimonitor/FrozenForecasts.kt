package at.oeffimonitor

import kotlin.math.abs

/**
 * Erkennt Fahrten, deren große Verspätung eingefroren ist, für Tafel und Protokoll. Die Wiener Linien melden
 * manchmal eine alte Fahrt eine halbe Stunde und mehr später noch einmal. Ihre Zeit ist dann nur
 * die Planzeit plus eine feste Verschiebung, an jeder Haltestelle und bei jeder Abfrage auf die
 * Sekunde gleich (am 26.12.2026 an mehreren Buslinien gesehen). Bei einem Bus, der wirklich
 * geortet wird, ändert sich die Prognose laufend. Eine echte große Verspätung bleibt daher zu sehen.
 */
class FrozenForecasts {
    companion object {
        /** Darunter bleibt jede Fahrt: Auch echte Prognosen stehen manchmal eine Weile still. */
        const val LATE_MS = 20 * 60_000L
        private const val MOVED_MS = 5_000L
        /** Springt die Prognose zwischen zwei Abfragen weiter, ist das kein fahrender Bus. */
        private const val JUMP_MS = 10 * 60_000L
        /** So lange gilt eine Prognose nach ihrer letzten Änderung als lebendig. */
        private const val ALIVE_MS = 5 * 60_000L
    }

    private class Seen(val late: Long, val at: Long, val movedAt: Long?)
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
        val change = if (old == null) 0L else abs(late - old.late)
        val s = when {
            old == null || change > JUMP_MS -> Seen(late, now, null)
            change >= MOVED_MS -> Seen(late, now, now)
            // Den alten Wert behalten, damit auch viele kleine Änderungen als Bewegung zählen
            else -> Seen(old.late, now, old.movedAt)
        }
        seen[key] = s
        val alive = s.movedAt != null && now >= s.movedAt && now - s.movedAt <= ALIVE_MS
        return late >= LATE_MS && !alive
    }
}
