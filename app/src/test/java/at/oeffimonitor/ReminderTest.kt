package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderTest {
    @Test fun encodeBereinigtTabsUndZeilenumbrueche() {
        val r = Reminder(
            rbl = 4120,
            line = "U1\tX\n",
            towards = "Oberlaa\r\nEndstation\tSüd",
            planned = 1_700_000_000_000L,
            time = 1_700_000_060_000L,
            realtime = true,
            walk = 5,
            seenAt = 1_699_999_900_000L,
        )
        val encoded = r.encode()
        assertEquals(7, encoded.count { it == '\t' })
        val decoded = Reminder.decode(encoded)
        assertNotNull(decoded)
        assertEquals(4120, decoded!!.rbl)
        assertEquals("U1 X ", decoded.line)
        assertEquals("Oberlaa  Endstation Süd", decoded.towards)
        assertEquals(true, decoded.realtime)
        assertEquals(5, decoded.walk)
    }

    @Test fun decodeValidiertBooleanUndFelderStreng() {
        assertNull(Reminder.decode("4120\t100\t200\tyes\t5\t90\tU1\tOberlaa"))
        assertNull(Reminder.decode("4120\t100\t200\tTRUE\t5\t90\tU1\tOberlaa"))
        assertNull(Reminder.decode("4120\t100\t200\t1\t5\t90\tU1\tOberlaa"))
        assertNull(Reminder.decode("4120\t100\t200\tfalse\t5\t90\tU1"))
        assertNull(Reminder.decode(null))

        val validFalse = Reminder.decode("4120\t100\t200\tfalse\t5\t90\tU1\tOberlaa")
        assertNotNull(validFalse)
        assertEquals(false, validFalse!!.realtime)
    }
}
