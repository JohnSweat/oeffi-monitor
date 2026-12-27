package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Test

/** Verläufe wie am 26.12.2026 in den Live-Daten gesehen, Linie und Haltestelle erfunden. */
class FrozenForecastsTest {
    private val sec = 1_000L
    // 2026-12-15 12:00 Uhr Wien
    private val planned = 1_797_332_400_000L
    private val filter = FrozenForecasts()

    /** @param late gemeldete Verspätung in Sekunden, null = nur Planzeit */
    private fun visible(now: Long, late: Long?): Boolean {
        val d = Departure(planned + (late ?: 0) * sec, planned, late != null, 0, "Endstation")
        val next = Departure(planned + 1_800 * sec, planned + 1_800 * sec, false, 0, "Endstation")
        val left = filter.apply(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(d, next))), now).single().departures
        assertEquals("die nächste Fahrt bleibt immer", true, next in left)
        return d in left
    }

    private fun shown(from: Long, vararg late: Long): List<Boolean> = late.mapIndexed { i, l -> visible(from + i * 30 * sec, l) }

    @Test fun eingefroreneVerspaetungVerschwindet() =
        assertEquals(List(13) { false }, shown(planned + 600 * sec, *LongArray(13) { 4_304 }))

    @Test fun echteGrosseVerspaetungErscheintSobaldSieSichBewegt() =
        assertEquals(listOf(false, true, true, true), shown(planned + 600 * sec, 2_400, 2_431, 2_431, 2_422))

    @Test fun wachsendeVerspaetungIstDurchgehendZuSehen() =
        assertEquals(List(5) { true }, shown(planned + 600 * sec, 1_150, 1_180, 1_210, 1_240, 1_270))

    @Test fun bleibtEineVerspaetungStehenVerschwindetSieNachFuenfMinuten() {
        shown(planned + 600 * sec, 2_400, 2_431)
        assertEquals(List(10) { true } + false, shown(planned + 660 * sec, *LongArray(11) { 2_431 }))
    }

    /** Fahrt vom 25.12., 23:26: mit +90 s abgefahren und eine Stunde später mit +76 min wieder da. */
    @Test fun wiederAufgetauchteFahrtGiltNichtAlsBewegung() {
        assertEquals(listOf(true, true), shown(planned + 30 * sec, 85, 90))
        assertEquals(listOf(false, false), shown(planned + 3_600 * sec, 4_584, 4_584))
    }

    @Test fun sprungZwischenZweiAbfragenGiltNichtAlsBewegung() =
        assertEquals(listOf(true, false, false), shown(planned + 30 * sec, 90, 4_584, 4_584))

    @Test fun kleineVerspaetungUndPlanzeitBleiben() {
        assertEquals(listOf(true, true, true), shown(planned - 600 * sec, 1_025, 1_025, 1_025))
        assertEquals(true, visible(planned - 60 * sec, null))
    }

    @Test fun uhrRueckwaertssprungUndClearSetzenZustandZurueck() {
        assertEquals(20 * 60_000L, FrozenForecasts.LATE_MS)
        assertEquals(listOf(false, true), shown(planned + 600 * sec, 2_400, 2_430))
        // Rückwärtssprung der Uhr: alter Eintrag wird verworfen, kein fälschliches "lebendig"
        assertEquals(false, visible(planned + 500 * sec, 2_430))
        assertEquals(true, visible(planned + 530 * sec, 2_450))
        filter.clear()
        assertEquals(false, visible(planned + 560 * sec, 2_450))
    }
}
