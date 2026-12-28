package at.oeffimonitor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TripUploadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val min = 60_000L
    // 2026-12-15 12:00 Uhr Wien
    private val noon = 1_797_332_400_000L

    private fun trip(planned: Long, delay: Long = 4 * min, reasons: List<String> = emptyList()) = TripRecord(
        planned, "99A", 1, "Teststraße", "Endstation; \"Nord\"", TripStatus.FORECAST, planned + delay, planned + delay, false, reasons,
    )

    /** Ahmt die benutzten GitHub-Aufrufe nach. */
    private class FakeGitHub(var private: Boolean = true, var empty: Boolean = false) {
        val files = HashMap<String, String>()
        var head = "c0"
        var commits = 0
        var conflicts = 0
        private var pending = JSONArray()

        fun call(method: String, path: String, accept: String, body: String?): HttpReply {
            val p = path.removePrefix("/repos/a/b")
            fun ok(o: JSONObject) = HttpReply(200, o.toString())
            return when {
                p == "" -> ok(JSONObject().put("private", private).put("default_branch", "main"))
                p == "/git/ref/heads/main" -> if (empty) HttpReply(409, "{}") else ok(JSONObject().put("object", JSONObject().put("sha", head)))
                method == "PUT" -> { empty = false; ok(JSONObject().put("commit", JSONObject().put("sha", head))) }
                p == "/git/commits/$head" -> ok(JSONObject().put("tree", JSONObject().put("sha", "t0")))
                p == "/git/trees/t0" -> ok(JSONObject().put("tree", JSONArray(files.keys.filter { '/' !in it }.map { JSONObject().put("path", it) })))
                p.startsWith("/contents/") -> files[p.removePrefix("/contents/").substringBefore('?')]?.let { HttpReply(200, it) } ?: HttpReply(404, "")
                p == "/git/trees" -> { pending = JSONObject(body!!).getJSONArray("tree"); ok(JSONObject().put("sha", "t1")) }
                p == "/git/commits" -> ok(JSONObject().put("sha", "c${commits + 1}"))
                method == "PATCH" -> if (conflicts-- > 0) HttpReply(422, """{"message":"Update is not a fast forward"}""") else {
                    for (i in 0 until pending.length()) pending.getJSONObject(i).let { files[it.getString("path")] = it.getString("content") }
                    commits++; head = "c$commits"
                    ok(JSONObject())
                }
                else -> throw AssertionError("$method $path")
            }
        }
    }

    private fun upload(gh: FakeGitHub, store: TripStore) = TripUpload("a/b", gh::call) { "x" }.upload(store, noon)

    @Test fun csvHinUndZurueck() {
        val t = trip(noon, reasons = listOf("Falschparker (Ort; mit \"Zeichen\")", "Bauarbeiten"))
        assertEquals(listOf(t), TripCsv.parseTrips(TripCsv.trips(MonthData(listOf(t), emptyList()))))
    }

    @Test fun halbeZeileNachStromausfallWirdUebersprungen() {
        val text = TripCsv.trips(MonthData(listOf(trip(noon)), emptyList())) + "2026-12-15T12:3"
        assertEquals(1, TripCsv.parseTrips(text).size)
    }

    @Test fun ueberMitternachtWirdGeteilt() {
        val store = TripStore(tmp.root)
        store.addCoverage(Coverage(noon, noon + 11 * 60 * min))
        store.addCoverage(Coverage(noon, noon + 13 * 60 * min))
        val midnight = noon + 12 * 60 * min
        assertEquals(listOf(Coverage(noon, midnight), Coverage(midnight, midnight + 60 * min)), store.read("2026-12").coverage)
    }

    @Test fun uebertraegtUndBehaeltAelteresNachZuruecksetzen() {
        val gh = FakeGitHub(empty = true)
        val first = TripStore(tmp.newFolder())
        first.add(trip(noon))
        assertEquals(1, upload(gh, first))
        assertTrue(first.dirtyMonths().isEmpty())
        assertEquals("nichts Neues, kein Commit", 0, upload(gh, first))
        assertEquals(1, gh.commits)

        val afterReset = TripStore(tmp.newFolder())
        afterReset.add(trip(noon + 30 * min))
        upload(gh, afterReset)
        assertEquals(2, TripCsv.parseTrips(gh.files["daten/fahrten-2026-12.csv"]!!).size)
        assertEquals(2, afterReset.read("2026-12").trips.size)
        assertTrue(gh.files["README.md"]!!.contains("[Dezember 2026](2026-12.md)"))
    }

    @Test fun zustandDesTabletsKommtAuchOhneNeueFahrten() {
        val gh = FakeGitHub()
        val store = TripStore(tmp.root)
        TripUpload("a/b", gh::call) { "x" }.upload(store, noon, status = { "# Tablet\n" })
        assertEquals("# Tablet\n", gh.files["tablet.md"])
        assertEquals("ohne Fahrten nur der Zustand", setOf("tablet.md"), gh.files.keys)
    }

    @Test fun ablaufdatumDesSchluessels() {
        val day = 24 * 60 * min
        assertEquals(noon, TripUpload.parseExpiry("2026-12-15 11:00:00 UTC"))
        assertEquals(noon, TripUpload.parseExpiry("2026-12-15 12:00:00 +0100"))
        assertEquals(null, TripUpload.parseExpiry(null))
        assertEquals(null, TripUpload.expiryWarning(noon + 15 * day, noon))
        assertEquals("Protokoll-Schlüssel läuft am 25.12. ab", TripUpload.expiryWarning(noon + 10 * day, noon))
        assertEquals("ohne Ablauf keine Warnung", null, TripUpload.expiryWarning(0L, noon))
    }

    @Test fun statistikNimmtAuchDenVormonat() {
        val gh = FakeGitHub()
        val month = 30L * 24 * 60 * min
        val old = TripStore(tmp.newFolder())
        old.add(trip(noon - month))
        upload(gh, old)
        // Zurückgesetztes Tablet: Der Vormonat liegt nur noch im Repo
        upload(gh, TripStore(tmp.newFolder()).apply { add(trip(noon)) })
        assertTrue(gh.files["statistik.md"]!!, gh.files["statistik.md"]!!.contains("Fahrten mit Prognose: 2, vom 15.11.2026 bis 15.12.2026"))
        assertTrue(gh.files["README.md"]!!.contains("(statistik.md)"))
    }

    @Test fun wiederAufgetauchteFahrtUeberschreibtNicht() {
        val first = trip(noon, delay = min)
        val again = first.copy(forecast = noon + 50 * min, lastSeen = noon + 50 * min)
        val gh = FakeGitHub()
        val store = TripStore(tmp.root).apply { add(first) }
        upload(gh, store)
        store.add(again)
        upload(gh, store)
        assertEquals(listOf(first), TripCsv.parseTrips(gh.files["daten/fahrten-2026-12.csv"]!!))
        assertEquals(listOf(first), store.read("2026-12").trips)
    }

    /** Im Repo richtiggestellt: Der alte Eintrag am Tablet darf das nicht zurücksetzen. */
    @Test fun richtiggestellterEintragImRepoBleibt() {
        val wrong = trip(noon, delay = 72 * min)
        val fixed = wrong.copy(status = TripStatus.FROZEN)
        val gh = FakeGitHub()
        val store = TripStore(tmp.root).apply { add(wrong) }
        upload(gh, store)
        gh.files["daten/fahrten-2026-12.csv"] = TripCsv.trips(MonthData(listOf(fixed), emptyList()))
        store.add(trip(noon + 30 * min))
        upload(gh, store)
        assertEquals(listOf(fixed, trip(noon + 30 * min)), TripCsv.parseTrips(gh.files["daten/fahrten-2026-12.csv"]!!))
        assertEquals(fixed, store.read("2026-12").trips.first())
        val page = gh.files["2026-12.md"]!!
        assertFalse(page, page.contains("**72 min**"))
        assertTrue(page, page.contains("- 12:00, Linie 99A, Teststraße Richtung Endstation; \"Nord\": zuletzt mit Abfahrt 13:12 gemeldet, aber die Verspätung wurde nie kleiner."))
    }

    @Test fun kurzVerschwundeneFahrtGiltMitDerNeuerenPrognose() {
        val first = trip(noon, delay = min)
        val later = first.copy(forecast = noon + 4 * min, lastSeen = noon + 4 * min)
        val lost = first.copy(status = TripStatus.VANISHED)
        val back = first.copy(forecast = noon + 30 * min, lastSeen = noon + 30 * min)
        fun merged(a: TripRecord, b: TripRecord) = MonthData(listOf(a), emptyList()).merge(MonthData(listOf(b), emptyList())).trips.single()
        assertEquals(later, merged(first, later))
        assertEquals("war noch nicht abgefahren", back, merged(lost, back))
    }

    @Test fun oeffentlichesRepoWirdAbgelehnt() {
        val gh = FakeGitHub(private = false)
        val store = TripStore(tmp.root).apply { add(trip(noon)) }
        try { upload(gh, store); fail() } catch (e: UploadException) { assertTrue(e.message!!.contains("öffentlich")) }
        assertEquals(0, gh.commits)
        assertEquals(listOf("2026-12"), store.dirtyMonths())
    }

    @Test fun gleichzeitigeAenderungWirdWiederholt() {
        val gh = FakeGitHub().apply { conflicts = 1 }
        assertEquals(1, upload(gh, TripStore(tmp.root).apply { add(trip(noon)) }))
        assertEquals(1, gh.commits)
    }

    @Test fun seiteNenntNurBelegtes() {
        val data = MonthData(
            listOf(
                trip(noon), trip(noon + 10 * min, delay = 2 * min + 59_000L), trip(noon + 20 * min, reasons = listOf("Falschparker (Ort)")),
                trip(noon + 30 * min).copy(status = TripStatus.PLAN_ONLY),
                trip(noon + 40 * min).copy(status = TripStatus.NOT_LIVE, forecast = null, lastSeen = null),
            ),
            listOf(Coverage(noon - 60 * min, noon + 60 * min)),
        )
        val page = TripReport.month("2026-12", data, noon + 60 * min)
        assertTrue(page.contains("| 12:00 | 12:04 | **4 min** | 99A | Teststraße | Endstation; \"Nord\" | kein Grund gemeldet |"))
        assertTrue(page.contains("| Falschparker (Ort) |"))
        assertFalse("2:59 min sind keine 3 min", page.contains("| 12:10 |"))
        assertTrue(page.contains("Beobachtet: 11:00–13:00. Fahrten mit Prognose: 3, nur mit Planzeit: 1."))
        assertTrue(page.contains("- 12:40, Linie 99A, Teststraße Richtung Endstation; \"Nord\": steht im Fahrplan, kam in den Live-Daten nicht vor."))
    }

    private val notice = LineNotice("I1", "99A", "Falschparker (Ort)", "Linie 99A; \"Text\"", noon, noon + 30 * min,
        noon - 5 * min, noon + 10 * min, noon - 20 * min, noon + 60 * min)

    @Test fun meldungenHinUndZurueckUndVerlaengert() {
        val store = TripStore(tmp.root)
        store.addNotices(listOf(notice.copy(to = noon + 5 * min)))
        store.addNotices(listOf(notice))
        assertEquals(listOf(notice), store.read("2026-12").notices)
        val gh = FakeGitHub()
        upload(gh, store)
        assertEquals(listOf(notice), TripCsv.parseNotices(gh.files["daten/stoerungen-2026-12.csv"]!!))
        assertTrue(gh.files["2026-12.md"]!!.contains(
            "| 11:55, geändert 12:10 | 99A | Falschparker (Ort) | Linie 99A; \"Text\" | 11:40–13:00 | 12:00–12:30 |"))
    }

    @Test fun meldungOhneZeitenErfindetKeine() {
        val page = TripReport.month("2026-12", MonthData(emptyList(), emptyList(),
            listOf(notice.copy(created = null, updated = null, start = null, end = null))), noon)
        assertTrue(page.contains("| keine Angabe | 99A | Falschparker (Ort) | Linie 99A; \"Text\" | keine Angabe | 12:00–12:30 |"))
    }

    @Test fun repoNamePrueftUndKonstruktorWeistUngueltigeAb() {
        assertTrue(TripUpload.REPO_NAME.matches("a/b"))
        assertTrue(TripUpload.REPO_NAME.matches("owner-1/repo.name_2"))
        assertTrue(TripUpload.REPO_NAME.matches("a/b..c"))
        assertTrue(TripUpload.REPO_NAME.matches("a/.hidden"))
        assertFalse(TripUpload.REPO_NAME.matches("a/."))
        assertFalse(TripUpload.REPO_NAME.matches("a/.."))
        assertFalse(TripUpload.REPO_NAME.matches("../b"))
        try {
            TripUpload("a/..", { _, _, _, _ -> HttpReply(200, "{}") }) { "x" }
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun isoAblaufdatumUndBereitsAbgelaufenWarnung() {
        val day = 24 * 60 * min
        assertEquals(noon, TripUpload.parseExpiry("2026-12-15 12:00:00 +01:00"))
        assertEquals(noon, TripUpload.parseExpiry("2026-12-15T11:00:00Z"))
        assertEquals(noon, TripUpload.parseExpiry("2026-12-15T12:00:00+01:00"))
        assertEquals("Protokoll-Schlüssel ist am 14.12. abgelaufen", TripUpload.expiryWarning(noon - day, noon))
    }

    @Test fun branchUndPfadWerdenUrlCodiert() {
        val seenPaths = ArrayList<String>()
        val store = TripStore(tmp.root).apply { add(trip(noon)) }
        val up = TripUpload("a/b", { method, path, _, _ ->
            seenPaths += "$method $path"
            when {
                path == "/repos/a/b" -> HttpReply(200, JSONObject().put("private", true).put("default_branch", "feat/my branch").toString())
                path.startsWith("/repos/a/b/git/ref/heads/") -> HttpReply(200, JSONObject().put("object", JSONObject().put("sha", "c0")).toString())
                path.startsWith("/repos/a/b/git/commits/") && method == "GET" -> HttpReply(200, JSONObject().put("tree", JSONObject().put("sha", "t0")).toString())
                path.startsWith("/repos/a/b/git/trees/t0") -> HttpReply(200, JSONObject().put("tree", JSONArray()).toString())
                path.startsWith("/repos/a/b/contents/") -> HttpReply(404, "")
                path == "/repos/a/b/git/trees" -> HttpReply(200, JSONObject().put("sha", "t1").toString())
                path == "/repos/a/b/git/commits" -> HttpReply(200, JSONObject().put("sha", "c1").toString())
                method == "PATCH" -> HttpReply(200, "{}")
                else -> HttpReply(404, "")
            }
        }) { "x" }
        assertEquals(1, up.upload(store, noon))
        assertTrue(seenPaths.any { it == "GET /repos/a/b/git/ref/heads/feat/my%20branch" })
        assertTrue(seenPaths.any { it == "PATCH /repos/a/b/git/refs/heads/feat/my%20branch" })
    }

    @Test fun statistikFuehrtAelterenMonatRemoteUndLokalZusammen() {
        val gh = FakeGitHub()
        val month = 30L * 24 * 60 * min
        val oldRemote = trip(noon - month)
        val oldLocal = trip(noon - month + 10 * min)
        val first = TripStore(tmp.newFolder()).apply { add(oldRemote) }
        upload(gh, first)
        // Zweites Tablet hat im Vormonat eine andere Fahrt (nicht dirty), und im aktuellen Monat eine neue
        val second = TripStore(tmp.newFolder())
        second.markUploaded("2026-11", MonthData(listOf(oldLocal), emptyList()))
        second.add(trip(noon))
        upload(gh, second)
        val stats = gh.files["statistik.md"]!!
        assertTrue(stats, stats.contains("Fahrten mit Prognose: 3,"))
    }

    @Test fun fehler422OhneFastForwardBrichtSofortAb() {
        var patchCalls = 0
        val store = TripStore(tmp.root).apply { add(trip(noon)) }
        val up = TripUpload("a/b", { method, path, _, _ ->
            when {
                path == "/repos/a/b" -> HttpReply(200, JSONObject().put("private", true).put("default_branch", "main").toString())
                path == "/repos/a/b/git/ref/heads/main" -> HttpReply(200, JSONObject().put("object", JSONObject().put("sha", "c0")).toString())
                path == "/repos/a/b/git/commits/c0" -> HttpReply(200, JSONObject().put("tree", JSONObject().put("sha", "t0")).toString())
                path == "/repos/a/b/git/trees/t0" -> HttpReply(200, JSONObject().put("tree", JSONArray()).toString())
                path.startsWith("/repos/a/b/contents/") -> HttpReply(404, "")
                path == "/repos/a/b/git/trees" -> HttpReply(200, JSONObject().put("sha", "t1").toString())
                path == "/repos/a/b/git/commits" -> HttpReply(200, JSONObject().put("sha", "c1").toString())
                method == "PATCH" -> { patchCalls++; HttpReply(422, """{"message":"Validation Failed"}""") }
                else -> HttpReply(404, "")
            }
        }) { "x" }
        try {
            up.upload(store, noon)
            fail("expected UploadException")
        } catch (e: UploadException) {
            assertTrue(e.message!!.contains("422"))
        }
        assertEquals(1, patchCalls)
    }
}
