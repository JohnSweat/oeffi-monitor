package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTest {
    @Test fun clampHourUndScreenOffMinutes() {
        assertEquals(0, Settings.clampHour(-1))
        assertEquals(0, Settings.clampHour(0))
        assertEquals(12, Settings.clampHour(12))
        assertEquals(23, Settings.clampHour(23))
        assertEquals(23, Settings.clampHour(24))
        assertEquals(23, Settings.clampHour(99))

        assertEquals(0, Settings.clampScreenOffMinutes(-10))
        assertEquals(0, Settings.clampScreenOffMinutes(0))
        assertEquals(5, Settings.clampScreenOffMinutes(5))
    }

    @Test fun parseIntsUndParseLines() {
        assertEquals(listOf(4120, 147, 1234), Settings.parseInts("4120, 147; 4120 abc 1234"))
        assertEquals(emptyList<Int>(), Settings.parseInts(null))
        assertEquals(setOf("U1", "13A", "N25"), Settings.parseLines(" u1, 13a; n25  "))
        assertEquals(emptySet<String>(), Settings.parseLines(null))
    }

    @Test fun encodeSelectionBereinigtTrennzeichen() {
        val sel = linkedMapOf(
            4120 to setOf("u1;x", "13a|y\n", "n25:z\r"),
            147 to emptySet(),
        )
        val encoded = Settings.encodeSelection(sel)
        assertEquals("4120:U1X|13AY|N25Z;147:", encoded)
        val decoded = Settings.decodeSelection(encoded)
        assertEquals(setOf("U1X", "13AY", "N25Z"), decoded[4120])
        assertEquals(emptySet<String>(), decoded[147])
    }
}
