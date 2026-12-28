package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Erfundene Haltestelle und Linie. */
class TripTrackerTest {
    private val min = 60_000L
    // 2026-12-15 12:00 Uhr Wien
    private val noon = 1_797_332_400_000L
    private var plan: IntArray? = null
    private val tracker = TripTracker { _, _, _ -> plan }
    private val done = ArrayList<TripRecord>()

    private fun dep(planned: Long, time: Long = planned) = Departure(time, planned, time != planned, 0, "Endstation")

    /** Fragt alle 20 s von [from] bis [to] ab; [deps] liefert die Abfahrten zum jeweiligen Zeitpunkt. */
    private fun poll(from: Long, to: Long, jam: Boolean = false, infos: List<TrafficInfo> = emptyList(), deps: (Long) -> List<Departure>) {
        var t = from
        while (t <= to) {
            done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", jam, deps(t))), infos, t)
            t += 20_000L
        }
    }

    @Test fun verspaetungBisZurAbfahrt() {
        val planned = noon + 5 * min
        val real = planned + 4 * min + 50_000L
        poll(noon, real + 3 * min) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        val r = done.single()
        assertEquals(TripStatus.FORECAST, r.status)
        assertEquals("abgerundet, nicht aufgerundet", 4, r.delayMinutes)
        assertEquals(emptyList<String>(), r.reasons)
    }

    @Test fun nurPlanzeitIstKeinePuenktlichkeit() {
        val planned = noon + 5 * min
        poll(noon, planned + 3 * min) { t -> if (t <= planned) listOf(dep(planned)) else emptyList() }
        assertEquals(TripStatus.PLAN_ONLY, done.single().status)
        assertNull(done.single().delayMinutes)
    }

    /** Echter Verlauf: Prognose 86 s vor Plan, danach meldet die API bis zur Planzeit wieder die Planzeit. */
    @Test fun zuFruehAbgefahren() {
        val planned = noon + 5 * min
        val real = planned - 86_000L
        poll(noon, planned + 3 * min) { t ->
            when { t <= real + 20_000L -> listOf(dep(planned, real)); t <= planned -> listOf(dep(planned)); else -> emptyList() }
        }
        assertEquals(TripStatus.FORECAST, done.single().status)
        assertEquals(real, done.single().forecast)
        assertEquals(-1, done.single().delayMinutes)
    }

    @Test fun verlorenePrognoseGiltNicht() {
        val planned = noon + 20 * min
        poll(noon, planned + 3 * min) { t ->
            when { t <= noon + 5 * min -> listOf(dep(planned, planned - 86_000L)); t <= planned -> listOf(dep(planned)); else -> emptyList() }
        }
        assertEquals(TripStatus.PLAN_ONLY, done.single().status)
    }

    @Test fun vorDerAbfahrtVerschwunden() {
        val planned = noon + 20 * min
        poll(noon, noon + 10 * min) { t -> if (t < noon + 5 * min) listOf(dep(planned, planned + 6 * min)) else emptyList() }
        assertEquals(TripStatus.VANISHED, done.single().status)
        assertNull("keine Verspätung behaupten", done.single().delayMinutes)
    }

    /** Wie am 26.12.2026 gesehen: alte Fahrt mit einer auf die Sekunde festen Verschiebung. */
    @Test fun eingefroreneVerspaetungIstKeineVerspaetung() {
        val planned = noon - 60 * min
        val real = planned + 4_304_000L
        poll(noon, real + 3 * min) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        val r = done.single()
        assertEquals(TripStatus.FROZEN, r.status)
        assertEquals(real, r.forecast)
        assertNull(r.delayMinutes)
    }

    @Test fun echteGrosseVerspaetungZaehlt() {
        val planned = noon - 40 * min
        // Die Prognose schwankt wie bei einem georteten Bus
        fun real(t: Long) = noon + 10 * min + (t / min % 3) * 15_000L
        poll(noon, noon + 14 * min) { t -> if (t <= real(t)) listOf(dep(planned, real(t))) else emptyList() }
        assertEquals(TripStatus.FORECAST, done.single().status)
        assertEquals(50, done.single().delayMinutes)
    }

    @Test fun entfernteHaltestelleErzeugtKeineEintraege() {
        plan = intArrayOf(730, 750)
        poll(noon, noon + 5 * min) { listOf(dep(noon + 10 * min), dep(noon + 30 * min)) }
        tracker.reset()
        var t = noon + 5 * min + 20_000L
        while (t <= noon + 60 * min) { done += tracker.ingest(emptyList(), emptyList(), t); t += 20_000L }
        assertTrue(done.isEmpty())
    }

    @Test fun kurzerAussetzerBeendetDieFahrtNicht() {
        val planned = noon + 5 * min
        val gone = noon + 2 * min
        poll(noon, planned + 3 * min) { t ->
            if (t == gone || t == gone + 20_000L || t > planned + min) emptyList() else listOf(dep(planned, planned + min))
        }
        assertEquals(1, done.size)
        assertEquals(1, done.single().delayMinutes)
    }

    @Test fun beobachtungslueckeFuehrtZuKeinerAussage() {
        val planned = noon + 5 * min
        poll(noon, noon + min) { listOf(dep(planned, planned + 9 * min)) }
        poll(noon + 30 * min, noon + 35 * min) { emptyList() }
        assertTrue(done.isEmpty())
        assertEquals(noon + 30 * min, tracker.coverage!!.from)
    }

    @Test fun fehlendeFahrtNurBeiLueckenloserBeobachtung() {
        // Plan 12:10, 12:30, 12:50; live gibt es nur 12:50. 12:10 liegt zu nah am Beginn.
        plan = intArrayOf(730, 750, 770)
        val live = noon + 50 * min
        poll(noon, noon + 40 * min) { listOf(dep(live)) }
        val r = done.single()
        assertEquals(TripStatus.NOT_LIVE, r.status)
        assertEquals(noon + 30 * min, r.planned)
        assertNull(r.delayMinutes)
    }

    /** Kurz nach Mitternacht gilt schon der Plan des neuen Tages, 23:58 steht aber noch im alten. */
    @Test fun fehlendeFahrtKurzVorMitternacht() {
        val midnight = noon + 12 * 60 * min
        val t = TripTracker { _, _, now -> if (now < midnight) intArrayOf(23 * 60 + 58) else intArrayOf() }
        var now = midnight - 40 * min
        while (now <= midnight + 10 * min) {
            done += t.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(midnight + 30 * min)))), emptyList(), now)
            now += 20_000L
        }
        assertEquals(midnight - 2 * min, done.single { it.status == TripStatus.NOT_LIVE }.planned)
    }

    @Test fun umZweiMinutenVerschobenerPlanIstKeineFehlendeFahrt() {
        plan = intArrayOf(750, 765)
        poll(noon, noon + 60 * min) { t -> listOf(32L, 47L).map { noon + it * min }.filter { it >= t }.map { dep(it, it + 1000) } }
        assertTrue(done.none { it.status == TripStatus.NOT_LIVE })
    }

    @Test fun grundNurFuerDieseLinieUndDiesenZeitraum() {
        val planned = noon + 5 * min
        val real = planned + 5 * min
        fun info(line: String, reason: String, start: Long, end: Long) =
            TrafficInfo("$line: $reason", "Text", listOf(line), reason, "Beispielgasse", start, end)
        val infos = listOf(
            info("99A", "Falschparker", noon, noon + 60 * min),
            TrafficInfo("Fahrtbehinderung\nFalschparker", "Text", listOf("99A"), "", "", noon, noon + 60 * min),
            info("98B", "Bauarbeiten", noon, noon + 60 * min),
            info("99A", "Rettungseinsatz", noon - 90 * min, noon - 30 * min),
        )
        poll(noon, real + 3 * min, jam = true, infos = infos) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        assertEquals(listOf("Falschparker (Beispielgasse)"), done.single().reasons)
        assertTrue(done.single().jam)
    }

    private val info = TrafficInfo("99A: Falschparker", "Linie 99A: Nach einer Fahrtbehinderung unterschiedliche Intervalle.", listOf("99A"),
        "Falschparker", "Beispielgasse", noon - 5 * min, noon + 60 * min, "I1", noon + 2 * min, noon + 2 * min)

    @Test fun meldungMitVeroeffentlichungszeitAuchOhneVerspaetung() {
        poll(noon, noon + 10 * min, infos = listOf(info)) { emptyList() }
        // Die Abfrage mit den Zeiten fällt aus: Zeiten bleiben erhalten
        poll(noon + 10 * min + 20_000L, noon + 12 * min, infos = listOf(info.copy(start = null, end = null, created = null, updated = null))) { emptyList() }
        val n = tracker.notices(setOf("99A")).single()
        assertEquals(noon + 2 * min, n.created)
        assertEquals("Falschparker (Beispielgasse)", n.reason)
        assertEquals(noon, n.from)
        assertEquals(noon + 12 * min, n.to)
        assertTrue(tracker.notices(setOf("98B")).isEmpty())
    }

    @Test fun geaenderterWortlautIstEinEigenerEintrag() {
        poll(noon, noon + 5 * min, infos = listOf(info)) { emptyList() }
        poll(noon + 5 * min + 20_000L, noon + 9 * min, infos = listOf(info.copy(description = "Neuer Text"))) { emptyList() }
        assertEquals(listOf(info.description, "Neuer Text"), tracker.notices(setOf("99A")).map { it.text })
    }

    @Test fun fahrtNenntVeroeffentlichungszeit() {
        val planned = noon + 5 * min
        val real = planned + 5 * min
        poll(noon, real + 3 * min, infos = listOf(info)) { t -> if (t <= real) listOf(dep(planned, real)) else emptyList() }
        assertEquals(listOf("Falschparker (Beispielgasse), veröffentlicht 12:02"), done.single().reasons)
    }

    /** Aufbau wie in einer echten Antwort von trafficInfoList (24.12.2026), Linie und Ort erfunden. */
    @Test fun liestMeldungenAusDerListe() {
        val data = org.json.JSONObject("""{"trafficInfos":[
          {"refTrafficInfoCategoryId":2,"reasonName":"Falschparker","name":"I1","title":"99A: Falschparker","description":"Text","location":"Beispielgasse","status":"active",
           "time":{"start":"2026-12-15T11:36:00.000+0100","end":"2026-12-15T12:43:00.000+0100","created":"2026-12-15T11:55:00.000+0100","lastUpdate":"2026-12-15T12:01:00.000+0100"},"relatedLines":["99A"]},
          {"refTrafficInfoCategoryId":3,"reasonName":"undefined","name":"R1","title":"Fahrtbehinderung\nFalschparker","description":"","relatedLines":["99A"],"relatedStops":[1]},
          {"refTrafficInfoCategoryId":3,"reasonName":"undefined","name":"R2","title":"Bauarbeiten\nEinstieg verlegt","description":"","relatedLines":["99A"],"relatedStops":[2]}]}""")
        val t = WlApi.parseTrafficInfos(data, setOf("99A"), listOf(1)).single()
        assertEquals("Falschparker (Beispielgasse)", t.reasonText)
        assertEquals(noon - 5 * min, t.created)
        assertEquals(noon + min, t.updated)
        assertEquals(1, TrafficInfo.active(listOf(t), "99a", noon).size)
        assertEquals(0, TrafficInfo.active(listOf(t), "99A", noon + 60 * min).size)
    }

    @Test fun fehlendeFahrtNichtWennTafelNichtMehrGeliefertWird() {
        plan = intArrayOf(750) // 12:30
        poll(noon, noon + 5 * min) { listOf(dep(noon + 60 * min)) }
        var t = noon + 5 * min + 20_000L
        while (t <= noon + 40 * min) {
            done += tracker.ingest(emptyList(), emptyList(), t)
            t += 20_000L
        }
        assertTrue(done.none { it.status == TripStatus.NOT_LIVE })
    }

    @Test fun fehlendeFahrtWirdNachgeholtSobaldFahrplanDaIst() {
        plan = null
        poll(noon, noon + 35 * min) { listOf(dep(noon + 60 * min)) }
        assertTrue(done.none { it.status == TripStatus.NOT_LIVE })
        plan = intArrayOf(745) // 12:25
        done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(noon + 60 * min)))), emptyList(), noon + 35 * min + 20_000L)
        assertEquals(noon + 25 * min, done.single { it.status == TripStatus.NOT_LIVE }.planned)
    }

    @Test fun fehlendeFahrtUeberMitternachtNutztBeideTage() {
        val midnight = noon + 12 * 60 * min
        val t = TripTracker { _, _, now ->
            if (now < midnight) intArrayOf(23 * 60 + 58) else intArrayOf(4)
        }
        var now = midnight - 30 * min
        while (now <= midnight + 20 * min) {
            done += t.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(midnight + 50 * min)))), emptyList(), now)
            now += 20_000L
        }
        val missing = done.filter { it.status == TripStatus.NOT_LIVE }.map { it.planned }
        assertEquals(listOf(midnight - 2 * min, midnight + 4 * min), missing)
    }

    @Test fun liveFahrtZaehltBeiGleichstandNurFuerFrueherePlanabfahrt() {
        // Plan 12:20 und 12:30; live nur 12:25 (exakt je 5 min entfernt)
        plan = intArrayOf(740, 750)
        poll(noon, noon + 40 * min) { listOf(dep(noon + 25 * min)) }
        val missing = done.filter { it.status == TripStatus.NOT_LIVE }.map { it.planned }
        assertEquals(listOf(noon + 30 * min), missing)
    }

    @Test fun uhrRueckwaertssprungWirdAlsLueckeBehandelt() {
        val planned = noon + 5 * min
        poll(noon, noon + 2 * min) { listOf(dep(planned, planned + 4 * min)) }
        val jumped = tracker.ingest(emptyList(), emptyList(), noon + min)
        assertTrue(jumped.isEmpty())
        assertEquals(noon + min, tracker.coverage!!.from)
    }

    @Test fun stauMarkiertErsteNichtEingefroreneAbfahrt() {
        val frozenPlanned = noon - 60 * min
        val frozenReal = frozenPlanned + 4_304_000L
        val activePlanned = noon + 5 * min
        val activeReal = activePlanned + 2 * min
        poll(noon, maxOf(activeReal, frozenReal) + 3 * min, jam = true) { t ->
            buildList {
                if (t <= frozenReal) add(dep(frozenPlanned, frozenReal))
                if (t <= activeReal) add(dep(activePlanned, activeReal))
            }
        }
        val active = done.single { it.planned == activePlanned }
        val frozen = done.single { it.planned == frozenPlanned }
        assertTrue(active.jam)
        assertTrue(!frozen.jam)
    }

    @Test fun resetLeertAuchEingefrorenePrognosen() {
        val planned = noon - 30 * min
        val late = planned + 40 * min
        // Zwei Messpunkte mit Bewegung: ohne reset() bliebe die Fahrt 5 Minuten "lebendig"
        done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(planned, late)))), emptyList(), noon)
        done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(planned, late + 30_000L)))), emptyList(), noon + 20_000L)
        tracker.reset()
        // Nach reset() ist die alte Bewegung vergessen: einzelne starre Prognose ab +20 min ist sofort eingefroren
        done += tracker.ingest(listOf(LineBoard(1, "Teststraße", "99A", "Endstation", false, listOf(dep(planned, late + 30_000L)))), emptyList(), noon + 40_000L)
        var t = noon + 60_000L
        while (t <= noon + 3 * min) {
            done += tracker.ingest(emptyList(), emptyList(), t)
            t += 20_000L
        }
        assertEquals(TripStatus.FROZEN, done.single().status)
    }
}
