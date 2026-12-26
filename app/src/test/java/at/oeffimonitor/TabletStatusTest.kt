package at.oeffimonitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabletStatusTest {
    private val min = 60_000L
    // 2026-12-15 12:00 Uhr Wien
    private val noon = 1_797_332_400_000L
    private val good = TabletStatus(
        version = "1.0.31", android = "7.0", deviceOwner = true, kioskPaused = true, startedAt = noon - 90 * min,
        lastLive = noon - 20_000L, liveError = null, timetable = "Fahrplan 20261215–20261228, 2 Linien",
        update = "15.12. 11:58: Kein Update verfügbar", battery = "100 %, lädt, 31 °C", freeMb = 19_000, clockOffset = 1_200,
        tokenExpires = 0L, crash = null, crashAt = 0L,
    )

    @Test fun allesInOrdnung() {
        val p = good.page(noon)
        assertTrue(p, p.contains("Stand 15.12.2026, 12:00 Uhr. **Alles in Ordnung.**"))
        assertTrue(p, p.contains("| Version | 1.0.31, Android 7.0 |"))
        assertTrue(p, p.contains("| Kiosk-Modus | eingerichtet, pausiert, Updates ohne Rückfrage |"))
        assertTrue(p, p.contains("| Schlüssel | GitHub nennt kein Ablaufdatum |"))
        assertFalse(p, p.contains("Absturz"))
    }

    @Test fun problemeStehenOben() {
        val p = good.copy(lastLive = noon - 30 * min, liveError = "IOException: Zeitüberschreitung", deviceOwner = false,
            tokenExpires = noon + 24 * 60 * min, crash = "NullPointerException: x", crashAt = noon - 60 * min, clockOffset = 400_000).page(noon)
        val top = p.substringBefore("| Was |")
        assertTrue(top, top.contains("- Keine aktuellen Abfahrten seit 11:30 (IOException: Zeitüberschreitung)"))
        assertTrue(top, top.contains("- Kiosk-Modus fehlt, Updates brauchen eine Bestätigung am Tablet"))
        assertTrue(top, top.contains("- Protokoll-Schlüssel läuft am 16.12. ab"))
        assertTrue(top, top.contains("- Absturz um 11:00: NullPointerException: x"))
        assertTrue(top, top.contains("- Uhr des Tablets geht 400 s falsch (die Anzeige gleicht es aus)"))
        assertFalse(p, p.contains("Alles in Ordnung"))
    }

    @Test fun alterAbsturzIstKeinProblemMehr() {
        val p = good.copy(crash = "X", crashAt = noon - 25 * 60 * min).page(noon)
        assertTrue(p, p.contains("**Alles in Ordnung.**"))
        assertTrue(p, p.contains("| Letzter Absturz | 14.12., 11:00: X |"))
    }
}
