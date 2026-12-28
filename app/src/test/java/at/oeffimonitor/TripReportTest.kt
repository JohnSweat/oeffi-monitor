package at.oeffimonitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TripReportTest {
    private val min = 60_000L
    // 2026-12-15 23:55 Uhr Wien
    private val lateNight = 1_797_375_300_000L

    @Test fun frozenUndVanishedOhneOptionaleZeitenStuerzenNichtAb() {
        val trips = listOf(
            TripRecord(lateNight, "99A", 1, "Halt", "Ziel", TripStatus.FROZEN, forecast = null, lastSeen = null),
            TripRecord(lateNight + min, "99A", 1, "Halt", "Ziel", TripStatus.VANISHED, forecast = null, lastSeen = null),
            TripRecord(lateNight + 2 * min, "99A", 1, "Halt", "Ziel", TripStatus.VANISHED, forecast = lateNight + 5 * min, lastSeen = null),
            TripRecord(lateNight + 3 * min, "99A", 1, "Halt", "Ziel", TripStatus.VANISHED, forecast = null, lastSeen = lateNight + 4 * min),
        )
        val page = TripReport.month("2026-12", MonthData(trips, emptyList()), lateNight + 10 * min)
        assertTrue(page, page.contains("eingefrorener Prognose gemeldet"))
        assertTrue(page, page.contains("vor der Abfahrt nicht mehr in den Live-Daten"))
        assertTrue(page, page.contains("zuletzt mit Abfahrt 16.12., 00:00 gemeldet"))
        assertTrue(page, page.contains("zuletzt um 23:59 gemeldet"))
    }

    @Test fun mitternachtsUebergangUndUpdatedOhneCreated() {
        val forecast = lateNight + 10 * min // 16.12., 00:05
        val trip = TripRecord(lateNight, "99A", 1, "Halt", "Ziel", TripStatus.FORECAST, forecast, lateNight)
        val notice = LineNotice("I1", "99A", "Störung", "Text", lateNight, lateNight + 10 * min, created = null, updated = forecast)
        val page = TripReport.month("2026-12", MonthData(listOf(trip), listOf(Coverage(lateNight, forecast)), listOf(notice)), forecast)
        assertTrue(page, page.contains("| 23:55 | 16.12., 00:05 | **10 min** |"))
        assertTrue(page, page.contains("Beobachtet: 23:55–16.12., 00:05."))
        assertTrue(page, page.contains("| geändert 16.12., 00:05 | 99A | Störung |"))
    }

    @Test fun escapingVonBackslashPipeUndZeilenumbruechen() {
        val trip = TripRecord(lateNight, "99A\nX", 1, "A\\|B", "C\nD", TripStatus.FORECAST, lateNight + 5 * min, lateNight, reasons = listOf("Grund\nmit\\|Sonder"))
        val vanished = TripRecord(lateNight + min, "99A\nX", 1, "A\nB", "C\nD", TripStatus.NOT_LIVE, reasons = listOf("Test\nZeile"))
        val page = TripReport.month("2026-12", MonthData(listOf(trip, vanished), emptyList()), lateNight + 10 * min)
        assertTrue(page, page.contains("| 99A X | A\\\\\\|B | C D | Grund mit\\\\\\|Sonder |"))
        assertTrue(page, page.contains("- 23:56, Linie 99A X, A B Richtung C D: steht im Fahrplan, kam in den Live-Daten nicht vor. Gemeldet zur selben Zeit: Test Zeile.\n"))
        assertFalse(page, page.contains("99A\nX"))
    }

    @Test fun readmeNutztFrozenForecastsKonstante() {
        val readme = TripReport.readme(listOf("2026-12"))
        assertTrue(readme, readme.contains("${FrozenForecasts.LATE_MS / 60_000L} Minuten"))
    }
}
