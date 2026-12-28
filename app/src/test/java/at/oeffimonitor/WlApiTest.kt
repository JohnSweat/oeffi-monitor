package at.oeffimonitor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WlApiTest {
    @Test fun leereRblsLiefertLeeresErgebnisOhneHttp() {
        val r = WlApi.fetch(emptyList()) { _, _ -> true }
        assertTrue(r.boards.isEmpty())
        assertTrue(r.trafficInfos.isEmpty())
        assertEquals(0L, r.clockOffset)
    }

    @Test fun nullWerteUndDefekteElementeWerdenSicherBehandelt() {
        val json = """
            {
              "message": { "messageCode": 1, "serverTime": "2026-12-03T19:12:00+01:00" },
              "data": {
                "monitors": [
                  "kaputt",
                  null,
                  {
                    "locationStop": { "properties": { "title": "Stephansplatz", "attributes": { "rbl": 4120 } } },
                    "lines": [
                      "kaputt",
                      {
                        "name": "U1",
                        "towards": "OBERLAA",
                        "trafficjam": false,
                        "departures": {
                          "departure": [
                            "kaputt",
                            { "departureTime": { } },
                            {
                              "departureTime": { "timePlanned": "2026-12-03T19:15:00Z", "timeReal": "2026-12-03T19:16:00.000+0000" },
                              "vehicle": { "towards": null }
                            },
                            {
                              "departureTime": { "timePlanned": "2026-12-03T19:20:00.000+0100", "countdown": 8 },
                              "vehicle": { "towards": "LEOPOLDAU" }
                            }
                          ]
                        }
                      }
                    ]
                  }
                ],
                "trafficInfos": [
                  "kaputt",
                  {
                    "status": "active",
                    "name": "empty",
                    "title": null,
                    "description": null,
                    "reasonName": null,
                    "location": null,
                    "relatedLines": ["U1", null],
                    "relatedStops": [4120, null],
                    "time": { "start": "2026-12-03T18:00:00Z" }
                  },
                  {
                    "status": "active",
                    "name": "t1",
                    "title": "Bauarbeiten",
                    "description": "Beschreibung",
                    "reasonName": null,
                    "location": null,
                    "relatedLines": ["U1", null],
                    "relatedStops": [4120, null],
                    "time": { "start": "2026-12-03T18:00:00Z", "lastUpdate": null, "lastupdate": "2026-12-03T18:05:00+01:00" }
                  }
                ]
              }
            }
        """.trimIndent()

        val result = WlApi.parse(json, listOf(4120)) { _, _ -> true }
        assertEquals(1, result.boards.size)
        val board = result.boards.first()
        assertEquals("Oberlaa", board.towards)
        // Die leere Abfahrt ohne timeReal/timePlanned/countdown muss übersprungen werden
        assertEquals(2, board.departures.size)
        val first = board.departures.find { it.countdown == 8 }
        assertNotNull(first)
        assertEquals("Leopoldau", first!!.towards)
        val second = board.departures.find { it.countdown == -1 }
        assertNotNull(second)
        assertEquals("Oberlaa", second!!.towards)
        assertTrue(second.realtime)
        assertEquals(60_000L, second.time - second.planned)

        val infos = WlApi.parseTrafficInfos(JSONObject(json).getJSONObject("data"), setOf("U1"), listOf(4120))
        assertEquals(1, infos.size)
        assertEquals("Bauarbeiten", infos[0].title)
        assertEquals("", infos[0].reason)
        assertEquals("", infos[0].location)
        assertNotNull(infos[0].start)
        assertNotNull(infos[0].updated)
    }

    @Test fun withoutRepeatsPrueftWortgrenzenUndTripleSchluessel() {
        val full = TrafficInfo(title = "Störung", description = "", lines = listOf("13A"), reason = "Stau", id = "1")
        val shortMatch = TrafficInfo(title = "Verzögerung, Stau!", description = "", lines = listOf("13A"), reason = "", id = "2")
        val shortWordBoundary = TrafficInfo(title = "Umleitung Stausee", description = "", lines = listOf("13A"), reason = "", id = "3")
        val otherTitleSameId = TrafficInfo(title = "Andere Meldung", description = "", lines = listOf("13A"), reason = "Stau", id = "1")

        val out = TrafficInfo.withoutRepeats(listOf(full, shortMatch, shortWordBoundary, otherTitleSameId))
        assertTrue(out.contains(full))
        assertFalse(out.contains(shortMatch))
        assertTrue(out.contains(shortWordBoundary))
        assertTrue(out.contains(otherTitleSameId))
    }
}
