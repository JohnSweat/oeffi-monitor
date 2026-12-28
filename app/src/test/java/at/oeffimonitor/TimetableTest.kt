package at.oeffimonitor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class TimetableTest {
    private fun t(s: String) = SimpleDateFormat("yyyy-MM-dd HH:mm Z", Locale.US).parse(s)!!.time

    @Test fun minuteAmSelbenTag() = assertEquals(601, Timetable.minuteOn(t("2026-12-15 08:00 +0100"), t("2026-12-15 10:01 +0100")))

    @Test fun fahrtNachMitternachtZaehltWeiter() =
        assertEquals(1469, Timetable.minuteOn(t("2026-12-15 23:50 +0100"), t("2026-12-16 00:29 +0100")))

    /** Am Tag der Zeitumstellung hat der Tag 23 Stunden, der Fahrplan nennt trotzdem die Uhrzeit. */
    @Test fun zeitumstellungVerschiebtDenPlanNicht() {
        assertEquals(600, Timetable.minuteOn(t("2027-03-28 09:00 +0200"), t("2027-03-28 10:00 +0200")))
        assertEquals(600, Timetable.minuteOn(t("2027-10-31 09:00 +0100"), t("2027-10-31 10:00 +0100")))
        assertEquals(t("2027-03-28 10:00 +0200"), TripTracker.timeAt(t("2027-03-28 09:00 +0200"), 600))
    }

    @Test fun vortagBeiZeitumstellungImFruehjahrUndHerbst() {
        val before = Timetable.version()
        Timetable.setSnapshotForTest(
            sequenceOf(
                "V\t1",
                "D\t20270328\t20270329\t20271031\t20271101",
                "R\t10\t99a",
                "T\t0,2\t1475",
                "T\t1,3\t300",
            ),
            setOf(10),
        )
        assertTrue(Timetable.version() > before)
        // 2027-03-29 00:30 CEST liegt nur 23:30 h nach 2027-03-28 01:00 CET
        assertArrayEquals(intArrayOf(35, 300), Timetable.minutesAround(10, "99A", t("2027-03-29 00:30 +0200")))
        // 2027-11-01 00:30 CET liegt 25:30 h nach 2027-10-31 00:00 CEST
        assertArrayEquals(intArrayOf(35, 300), Timetable.minutesAround(10, "99A", t("2027-11-01 00:30 +0100")))
        assertNull(Timetable.minutesAround(10, "99B", t("2027-03-29 00:30 +0200")))
    }

    @Test fun kaputteTZeileMarkiertTagNichtAlsAbgedeckt() {
        val snap = Timetable.parseLines(
            sequenceOf(
                "V\t1",
                "D\t20261215\t20261216",
                "R\t1\t99A",
                "T\t0",
                "T\t1\t600",
            ),
            setOf(1),
        )
        assertEquals(setOf("20261216"), snap.covered)
    }
}
