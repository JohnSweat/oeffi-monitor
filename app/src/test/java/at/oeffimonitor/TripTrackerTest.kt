package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Erfundene Haltestelle und Linie. */
class TripTrackerTest {
    private val min = 60_000L
    // 2026-12-15 12:00 Uhr Wien
    private val noon = 1_797_332_400_000L
    private var plan: IntArray? = null
    private val tracker = TripTracker { _, _, _ -> plan }
    private val done = ArrayList<TripRecord>()

    private fun dep(planned: Long, time: Long = planned) = Departure(time, planned, time != planned, 0, "Endstation")

    /** Fragt alle 20 s von [from] bis [to] ab; [deps] liefert die Abfahrten zum jeweiligen Zeitpunkt. */
    private fun poll(from: Long, to: Long, jam: Boolean = false, infos: List<TrafficInfo> = emptyList(), deps: (Long) -> List<Departure>) {
        var t = from
        while (t <= to) {
            done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", jam, deps(t))), infos, t)
            t += 20_000L
        }
    }

    @Test fun verspaetungBisZurAbfahrt() {
        val planned = noon + 5 * min
        val real = planned + 4 * min + 50_000L
        poll(noon, real + 3 * min) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        val r = done.single()
        assertEquals(TripStatus.FORECAST, r.status)
        assertEquals("abgerundet, nicht aufgerundet", 4, r.delayMinutes)
        assertEquals(emptyList<String>(), r.reasons)
    }

    @Test fun nurPlanzeitIstKeinePuenktlichkeit() {
        val planned = noon + 5 * min
        poll(noon, planned + 3 * min) { t -> if (t <= planned) listOf(dep(planned)) else emptyList() }
        assertEquals(TripStatus.PLAN_ONLY, done.single().status)
        assertNull(done.single().delayMinutes)
    }

    /** Echter Verlauf: Prognose 86 s vor Plan, danach meldet die API bis zur Planzeit wieder die Planzeit. */
    @Test fun zuFruehAbgefahren() {
        val planned = noon + 5 * min
        val real = planned - 86_000L
        poll(noon, planned + 3 * min) { t ->
            when { t <= real + 20_000L -> listOf(dep(planned, real)); t <= planned -> listOf(dep(planned)); else -> emptyList() }
        }
        assertEquals(TripStatus.FORECAST, done.single().status)
        assertEquals(real, done.single().forecast)
        assertEquals(-1, done.single().delayMinutes)
    }

    @Test fun verlorenePrognoseGiltNicht() {
        val planned = noon + 20 * min
        poll(noon, planned + 3 * min) { t ->
            when { t <= noon + 5 * min -> listOf(dep(planned, planned - 86_000L)); t <= planned -> listOf(dep(planned)); else -> emptyList() }
        }
        assertEquals(TripStatus.PLAN_ONLY, done.single().status)
    }

    @Test fun vorDerAbfahrtVerschwunden() {
        val planned = noon + 20 * min
        poll(noon, noon + 10 * min) { t -> if (t < noon + 5 * min) listOf(dep(planned, planned + 6 * min)) else emptyList() }
        assertEquals(TripStatus.VANISHED, done.single().status)
        assertNull("keine Verspätung behaupten", done.single().delayMinutes)
    }

    @Test fun entfernteHaltestelleErzeugtKeineEintraege() {
        plan = intArrayOf(730, 750)
        poll(noon, noon + 5 * min) { listOf(dep(noon + 10 * min), dep(noon + 30 * min)) }
        tracker.reset()
        var t = noon + 5 * min + 20_000L
        while (t <= noon + 60 * min) { done += tracker.ingest(emptyList(), emptyList(), t); t += 20_000L }
        assertTrue(done.isEmpty())
    }

    @Test fun kurzerAussetzerBeendetDieFahrtNicht() {
        val planned = noon + 5 * min
        val gone = noon + 2 * min
        poll(noon, planned + 3 * min) { t ->
            if (t == gone || t == gone + 20_000L || t > planned + min) emptyList() else listOf(dep(planned, planned + min))
        }
        assertEquals(1, done.size)
        assertEquals(1, done.single().delayMinutes)
    }

    @Test fun beobachtungslueckeFuehrtZuKeinerAussage() {
        val planned = noon + 5 * min
        poll(noon, noon + min) { listOf(dep(planned, planned + 9 * min)) }
        poll(noon + 30 * min, noon + 35 * min) { emptyList() }
        assertTrue(done.isEmpty())
        assertEquals(noon + 30 * min, tracker.coverage!!.from)
    }

    @Test fun fehlendeFahrtNurBeiLueckenloserBeobachtung() {
        // Plan 12:10, 12:30, 12:50; live gibt es nur 12:50. 12:10 liegt zu nah am Beginn.
        plan = intArrayOf(730, 750, 770)
        val live = noon + 50 * min
        poll(noon, noon + 40 * min) { listOf(dep(live)) }
        val r = done.single()
        assertEquals(TripStatus.NOT_LIVE, r.status)
        assertEquals(noon + 30 * min, r.planned)
        assertNull(r.delayMinutes)
    }

    @Test fun umZweiMinutenVerschobenerPlanIstKeineFehlendeFahrt() {
        plan = intArrayOf(750, 765)
        poll(noon, noon + 60 * min) { t -> listOf(32L, 47L).map { noon + it * min }.filter { it >= t }.map { dep(it, it + 1000) } }
        assertTrue(done.none { it.status == TripStatus.NOT_LIVE })
    }

    @Test fun grundNurFuerDieseLinieUndDiesenZeitraum() {
        val planned = noon + 5 * min
        val real = planned + 5 * min
        fun info(line: String, reason: String, start: Long, end: Long) =
            TrafficInfo("$line: $reason", "Text", listOf(line), reason, "Beispielgasse", start, end)
        val infos = listOf(
            info("99A", "Falschparker", noon, noon + 60 * min),
            TrafficInfo("Fahrtbehinderung\nFalschparker", "Text", listOf("99A"), "", "", noon, noon + 60 * min),
            info("98B", "Bauarbeiten", noon, noon + 60 * min),
            info("99A", "Rettungseinsatz", noon - 90 * min, noon - 30 * min),
        )
        poll(noon, real + 3 * min, jam = true, infos = infos) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        assertEquals(listOf("Falschparker (Beispielgasse)"), done.single().reasons)
        assertTrue(done.single().jam)
    }
}
