package at.oeffimonitor

import org.junit.Assert.assertEquals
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
}
