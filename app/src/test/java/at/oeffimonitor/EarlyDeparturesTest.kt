package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Test

/** Verläufe wie am 26.12.2026 in den Live-Daten gesehen, Linie und Haltestelle erfunden. */
class EarlyDeparturesTest {
    private val sec = 1_000L
    // 2026-12-15 12:00 Uhr Wien
    private val planned = 1_797_332_400_000L
    private val next = planned + 30 * 60 * sec
    private val filter = EarlyDepartures()

    private fun dep(planned: Long, real: Long? = null) = Departure(real ?: planned, planned, real != null, 0, "Endstation")
    private fun shown(now: Long, vararg deps: Departure): List<Long> =
        filter.apply(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, deps.toList())), now).single().departures.map { it.planned }

    @Test fun zuFruehAbgefahrenerBusVerschwindet() {
        val real = planned - 120 * sec
        assertEquals(listOf(planned, next), shown(real - 10 * sec, dep(planned, real), dep(next)))
        // Ab hier meldet die API für den abgefahrenen Bus wieder die Planzeit
        assertEquals(listOf(next), shown(real + 10 * sec, dep(planned), dep(next)))
        assertEquals("bleibt weg bis zur Planzeit", listOf(next), shown(planned - 5 * sec, dep(planned), dep(next)))
    }

    @Test fun kommtDiePrognoseZurueckIstDerBusWiederDa() {
        val real = planned - 60 * sec
        shown(real - 10 * sec, dep(planned, real))
        assertEquals(emptyList<Long>(), shown(real + 10 * sec, dep(planned)))
        assertEquals(listOf(planned), shown(real + 30 * sec, dep(planned, planned - 5 * sec)))
    }

    @Test fun verlorenePrognoseWeitVorDerAbfahrtBlendetNichtsAus() {
        val real = planned - 120 * sec
        shown(planned - 600 * sec, dep(planned, real))
        assertEquals(listOf(planned), shown(planned - 580 * sec, dep(planned)))
        assertEquals("alte Prognose sagt später nichts mehr", listOf(planned), shown(planned - 60 * sec, dep(planned)))
    }

    @Test fun verspaeteterBusOhnePrognoseBleibt() {
        shown(planned - 20 * sec, dep(planned, planned + 120 * sec))
        assertEquals(listOf(planned), shown(planned, dep(planned)))
    }

    @Test fun uhrRueckwaertssprungVerwirftAltenZustand() {
        val real = planned - 60 * sec
        shown(real - 10 * sec, dep(planned, real))
        // Uhr springt zurück: gespeicherter Zustand darf den Bus nicht ausblenden
        assertEquals(listOf(planned), shown(real - 30 * sec, dep(planned)))
    }
}
