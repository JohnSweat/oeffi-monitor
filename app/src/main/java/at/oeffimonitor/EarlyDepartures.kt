package at.oeffimonitor

/**
 * Nimmt Busse von der Tafel, die vor ihrer Planzeit abgefahren sind. Die Wiener Linien melden für
 * sie bis zur Planzeit wieder die reine Planzeit (am 26.12.2026 an vielen Linien gesehen). Die Tafel
 * zeigte dann „1 min, laut Plan“ für einen Bus, der schon weg ist.
 */
class EarlyDepartures {
    private companion object {
        /** Die Prognose endet meist kurz nach der gemeldeten Abfahrt, selten einige Sekunden davor. */
        const val BEFORE_MS = 30_000L
    }

    private class Seen(var real: Long, var at: Long, var left: Boolean = false)
    private val seen = HashMap<Triple<Int, String, Long>, Seen>()

    /** @param now Zeit nach der Uhr der Wiener Linien */
    fun apply(boards: List<LineBoard>, now: Long): List<LineBoard> {
        seen.entries.removeAll { (key, s) -> key.third < now - 60 * 60_000L || now < s.at }
        return boards.map { b -> b.copy(departures = b.departures.filterNot { left(b, it, now) }) }
    }

    private fun left(b: LineBoard, d: Departure, now: Long): Boolean {
        val key = Triple(b.rbl, b.line, d.planned)
        if (d.realtime) {
            seen[key] = Seen(d.time, now)
            return false
        }
        val s = seen[key] ?: return false
        if (s.real < d.planned && now >= s.real - BEFORE_MS && now - s.at in 0L..TripTracker.MAX_GAP_MS) s.left = true
        return s.left
    }
}
