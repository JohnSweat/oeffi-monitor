package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TripStatsTest {
    private val min = 60_000L
    private val day = 24 * 60 * min
    // Montag, 2026-11-23 07:45 Uhr Wien
    private val monday = 1_795_416_300_000L
    private val now = monday + 24 * day

    private fun trip(planned: Long, delay: Long, reasons: List<String> = emptyList(), rbl: Int = 1) = TripRecord(
        planned, "99A", rbl, "Teststraße", "Endstation", TripStatus.FORECAST, planned + delay * min, planned, false, reasons,
    )
    private fun page(vararg t: TripRecord) = TripStats.page(MonthData(t.toList(), emptyList()), now)

    @Test fun montagRegelmaessigZuSpaet() {
        val p = page(
            trip(monday, 5, listOf("Falschparker (Ort), veröffentlicht 07:40")), trip(monday + 7 * day, 5),
            trip(monday + 14 * day, 0), trip(monday + 21 * day, 6, listOf("Falschparker (Anderer Ort)")),
        )
        assertTrue(p, p.contains("| 99A | Teststraße | Endstation | Montag | **07:45** | 3 von 4 | **+5 min** | 2× Falschparker, 1× kein Grund gemeldet |"))
        assertTrue(p, p.contains("| 07:45 | **+5 min (3/4)** | **+5 min (3/4)** |"))
        assertTrue(p, p.contains("Noch keine Abfahrt war regelmäßig 1 Minute oder mehr zu früh.\n"))
    }

    @Test fun dreiFahrtenReichenNicht() {
        val p = page(trip(monday, 9), trip(monday + 7 * day, 9), trip(monday + 14 * day, 9))
        assertTrue(p, p.contains("mindestens 4 beobachtete Fahrten, bisher sind es höchstens 3."))
        assertFalse(p, p.contains("Zu spät |"))
        assertFalse(p, p.contains("**+9"))
    }

    @Test fun genauDieHaelfteReichtNicht() {
        val p = page(trip(monday, 9), trip(monday + 7 * day, 9), trip(monday + 14 * day, 0), trip(monday + 21 * day, 0))
        assertTrue(p, p.contains("Noch keine Abfahrt war regelmäßig 3 Minuten oder mehr zu spät.\n"))
        assertTrue(p, p.contains("| 07:45 | +4 min (2/4) |"))
    }

    @Test fun wochentageGetrenntUndZusammen() {
        val p = page(*(0..3).map { trip(monday + it * day, 4) }.toTypedArray())
        assertTrue(p, p.contains("| Montag–Freitag | **07:45** | 4 von 4 | **+4 min** |"))
        assertFalse("je Tag nur eine Fahrt", p.contains("| Montag | **07:45**"))
    }

    @Test fun regelmaessigZuFrueh() {
        val p = page(*(0..3).map { trip(monday + it * 7 * day, -2) }.toTypedArray())
        assertTrue(p, p.contains("| Montag | **07:45** | 4 von 4 | **−2 min** |"))
        assertTrue(p, p.contains("Noch keine Abfahrt war regelmäßig 3 Minuten oder mehr zu spät.\n"))
    }

    @Test fun ohnePrognoseUndZuAltZaehltNicht() {
        val p = page(trip(monday, 5), trip(monday + day, 5).copy(status = TripStatus.PLAN_ONLY), trip(monday - 100 * day, 5))
        assertTrue(p, p.contains("Fahrten mit Prognose: 1,"))
        assertTrue(p, p.contains("nicht gezählt: 1."))
        assertTrue(page().contains("noch keine Fahrt mit Prognose"))
    }

    @Test fun feiertage() {
        fun at(y: Int, m: Int, d: Int) = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Europe/Vienna"))
            .apply { clear(); set(y, m - 1, d, 12, 0) }.timeInMillis
        // Beweglich: Ostermontag, Christi Himmelfahrt, Pfingstmontag, Fronleichnam
        for ((y, m, d) in listOf(Triple(2026, 4, 6), Triple(2026, 5, 14), Triple(2026, 5, 25), Triple(2026, 6, 4),
            Triple(2027, 3, 29), Triple(2027, 5, 6), Triple(2027, 5, 17), Triple(2027, 5, 27), Triple(2026, 12, 25))) {
            assertTrue("$y-$m-$d", TripStats.isHoliday(at(y, m, d)))
        }
        for ((y, m, d) in listOf(Triple(2026, 4, 7), Triple(2026, 5, 24), Triple(2026, 12, 24), Triple(2027, 3, 26))) {
            assertFalse("$y-$m-$d", TripStats.isHoliday(at(y, m, d)))
        }
        val p = page(trip(at(2026, 12, 8), 5))
        assertTrue(p, p.contains("| Planzeit | Feiertag |"))
    }

    @Test fun monateDesZeitraums() =
        assertEquals(listOf("2026-10", "2026-11", "2026-12"), TripStats.months(1_797_332_400_000L + 14 * day))

    @Test fun meldungenEinmalGezaehlt() {
        val n = LineNotice("I1", "99A", "Falschparker (Ort)", "Text", monday, monday + 30 * min)
        val p = TripStats.page(MonthData(listOf(trip(monday, 1)), emptyList(),
            listOf(n, n.copy(text = "Text neu"), n.copy(from = monday + day, to = monday + day + min), n.copy(id = "I2"))), now)
        assertTrue(p, p.contains("| 99A | Falschparker | 2 | 24.11.2026 |"))
    }

    @Test fun haeufigstesZielUndHaltestelleUndEscapingUndSortierung() {
        val trips = listOf(
            TripRecord(monday, "109A", 2, "Halt <A> & B", "Ziel\\One|X", TripStatus.FORECAST, monday + 4 * min, monday),
            TripRecord(monday + day, "109A", 2, "Halt <A> & B", "Ziel\\One|X", TripStatus.FORECAST, monday + day + 4 * min, monday + day),
            TripRecord(monday + 2 * day, "109A", 2, "Ersatz", "Kurzführung", TripStatus.FORECAST, monday + 2 * day + 4 * min, monday + 2 * day),
            TripRecord(monday, "13A", 1, "Mitte", "Nord", TripStatus.FORECAST, monday + 4 * min, monday),
            TripRecord(monday, "2", 3, "Ring", "Ost", TripStatus.FORECAST, monday + 4 * min, monday),
        )
        val p = TripStats.page(MonthData(trips, emptyList()), now)
        assertTrue(p, p.contains("<summary>Linie 109A, Halt &lt;A&gt; &amp; B Richtung Ziel\\One|X</summary>"))
        val i2 = p.indexOf("<summary>Linie 2,")
        val i13 = p.indexOf("<summary>Linie 13A,")
        val i109 = p.indexOf("<summary>Linie 109A,")
        assertTrue("Reihenfolge 2 < 13A < 109A: $i2 $i13 $i109", i2 in 0 until i13 && i13 < i109)
    }

    @Test fun tabelleEscapedBackslashVorPipe() {
        val trips = (0..3).map {
            TripRecord(monday + it * 7 * day, "99A", 1, "A\\|B", "End|Ziel", TripStatus.FORECAST, monday + it * 7 * day + 5 * min, monday + it * 7 * day)
        }
        val p = TripStats.page(MonthData(trips, emptyList()), now)
        assertTrue(p, p.contains("| 99A | A\\\\\\|B | End\\|Ziel |"))
    }
}
