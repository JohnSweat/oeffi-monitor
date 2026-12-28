package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TripStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val min = 60_000L
    // 2026-12-15 12:00 Uhr Wien
    private val noon = 1_797_332_400_000L

    @Test fun parseTripsPrueftPflichtfelder() {
        val csv = buildString {
            appendLine(TripCsv.TRIPS_HEADER)
            appendLine("2026-12-15T12:00:00+01:00;99A;1;Halt;Ziel;prognose;;0;2026-12-15T12:00:00+01:00;nein;")
            appendLine("2026-12-15T12:01:00+01:00;99A;1;Halt;Ziel;eingefroren;;;2026-12-15T12:01:00+01:00;nein;")
            appendLine("2026-12-15T12:02:00+01:00;99A;1;Halt;Ziel;verschwunden;2026-12-15T12:05:00+01:00;;;nein;")
            appendLine("2026-12-15T12:03:00+01:00;99A;1;Halt;Ziel;verschwunden;;;2026-12-15T12:03:00+01:00;nein;")
            appendLine("2026-12-15T12:04:00+01:00;99A;1;Halt;Ziel;nicht_in_live_daten;;;;nein;")
            appendLine("2026-12-15T12:05:00+01:00;99A;1;Halt;Ziel;nur_planzeit;;;;nein;")
        }
        val parsed = TripCsv.parseTrips(csv)
        assertEquals(listOf(TripStatus.NOT_LIVE, TripStatus.PLAN_ONLY), parsed.map { it.status })
    }

    @Test fun csvErhaeltMillisekundenUndEscapedReasonsUndFormeln() {
        val t = TripRecord(
            noon + 345L, "99A", 1, "=SUM(1)", "Ziel",
            TripStatus.FORECAST, noon - 60_000L + 123L, noon + 789L, false,
            listOf("Grund | mit Pipe", "Pfad\\Ende\\", "Zweiter"),
        )
        val row = TripCsv.row(t)
        assertTrue(row, row.contains("'=SUM(1)"))
        assertTrue(row, row.contains(";-60;"))
        val parsed = TripCsv.parseTrips(TripCsv.TRIPS_HEADER + "\n" + row).single()
        assertEquals(t.planned, parsed.planned)
        assertEquals(t.forecast, parsed.forecast)
        assertEquals(t.lastSeen, parsed.lastSeen)
        assertEquals(t.reasons, parsed.reasons)

        // Altes Format ohne Millisekunden und ohne Escaping von " | " bleibt lesbar
        val legacy = "2026-12-15T12:00:00+01:00;99A;1;Halt;Ziel;prognose;2026-12-15T12:02:00+01:00;120;2026-12-15T12:02:00+01:00;nein;A | B"
        val legacyParsed = TripCsv.parseTrips(legacy).single()
        assertEquals(listOf("A", "B"), legacyParsed.reasons)
    }

    @Test fun parseCoverageWeistRueckwaertsZeitraumAb() {
        val csv = """
            ${TripCsv.COVERAGE_HEADER}
            2026-12-15T12:10:00+01:00;2026-12-15T12:00:00+01:00
            2026-12-15T12:00:00+01:00;2026-12-15T12:10:00+01:00
        """.trimIndent()
        val cov = TripCsv.parseCoverage(csv)
        assertEquals(1, cov.size)
        assertEquals(noon, cov.single().from)
    }

    @Test fun mergeBehaeltBekannteMeldungszeitenUndSchuetztLiveStatusVorNotLive() {
        val full = LineNotice("I1", "99A", "Grund", "Text", noon, noon + 5 * min, noon - min, noon, noon - 2 * min, noon + 30 * min)
        val partial = full.copy(to = noon + 10 * min, created = null, updated = null, start = null, end = null)
        val mergedNotice = MonthData(emptyList(), emptyList(), listOf(full))
            .merge(MonthData(emptyList(), emptyList(), listOf(partial))).notices.single()
        assertEquals(full.created, mergedNotice.created)
        assertEquals(full.updated, mergedNotice.updated)
        assertEquals(full.start, mergedNotice.start)
        assertEquals(full.end, mergedNotice.end)
        assertEquals(partial.to, mergedNotice.to)

        val notLive = TripRecord(noon, "99A", 1, "Halt", "Ziel", TripStatus.NOT_LIVE)
        for (status in listOf(TripStatus.FORECAST, TripStatus.PLAN_ONLY, TripStatus.VANISHED, TripStatus.FROZEN)) {
            val live = TripRecord(noon, "99A", 1, "Halt", "Ziel", status, forecast = noon + min, lastSeen = noon)
            val m = MonthData(listOf(live), emptyList()).merge(MonthData(listOf(notLive), emptyList())).trips.single()
            assertEquals(status, m.status)
        }
    }

    @Test fun dirtyMonthsFiltertStrengNachMonatsmuster() {
        File(tmp.root, "offen-2026-12").createNewFile()
        File(tmp.root, "offen-2026-12.tmp").createNewFile()
        File(tmp.root, "offen-invalid").createNewFile()
        File(tmp.root, "offen-..").createNewFile()
        val store = TripStore(tmp.root)
        assertEquals(listOf("2026-12"), store.dirtyMonths())
    }

    @Test fun addCoverageUndNoticesVerkraftenRueckwaertssprungUndMitternacht() {
        val store = TripStore(tmp.root)
        val midnight = noon + 12 * 60 * min
        store.addCoverage(Coverage(noon, midnight))
        store.addCoverage(Coverage(noon - 60 * min, noon - 30 * min))
        assertEquals(
            listOf(Coverage(noon - 60 * min, noon - 30 * min), Coverage(noon, midnight)),
            store.read("2026-12").coverage,
        )

        val n = LineNotice("I1", "99A", "Grund", "Text", noon, midnight)
        store.addNotices(listOf(n))
        store.addNotices(listOf(n.copy(from = noon - 60 * min, to = noon - 30 * min)))
        val merged = store.read("2026-12").notices.single()
        assertEquals(noon - 60 * min, merged.from)
        assertEquals(midnight, merged.to)
        val raw = TripCsv.parseNotices(File(tmp.root, "stoerungen-2026-12.csv").readText(Charsets.UTF_8))
        assertEquals(2, raw.size)
    }
}
