package at.oeffimonitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogTest {
    private val min = 60_000L

    @Test fun nurOhneLebenszeichenZurueckholen() {
        assertFalse(Watchdog.isSilent(lastTick = 100 * min, now = 101 * min))
        assertTrue("verlassen oder hängen geblieben", Watchdog.isSilent(lastTick = 100 * min, now = 106 * min))
        assertTrue("nach einem Absturz neuer Prozess ohne Takt", Watchdog.isSilent(lastTick = 0L, now = 2 * min))
    }
}
