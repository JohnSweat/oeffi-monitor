package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class WeatherTest {
    @Test fun kurzerZeitstringWirdSicherUebersprungen() {
        val json = """
            {
              "current": { "time": "2026-12-04T15:15", "temperature_2m": 3.5, "weather_code": 3 },
              "hourly": {
                "time": ["2026", "bad", "2026-12-04T15:00", "2026-12-04T16:00"],
                "precipitation_probability": [0, 0, 10, 60],
                "precipitation": [0.0, 0.0, 0.0, 0.5],
                "weather_code": [3, 3, 3, 61]
              }
            }
        """.trimIndent()
        val w = WeatherApi.parse(json)
        assertEquals(3.5, w.temperature, 0.001)
        assertEquals("bedeckt", w.description)
        assertTrue(w.wetSoon)
        assertEquals("Regen ab 16 Uhr (60 %)", w.outlook)
    }

    @Test fun fehlendesCurrentWirftKlarenFehler() {
        try {
            WeatherApi.parse("{}")
            fail("Erwartet IllegalStateException")
        } catch (_: IllegalStateException) {
            // ok
        }
    }

    @Test fun nanTemperaturWirftKlarenFehler() {
        try {
            WeatherApi.parse("""{"current":{"time":1700000000,"temperature_2m":"nan","weather_code":0}}""")
            fail("Erwartet IllegalStateException")
        } catch (_: IllegalStateException) {
            // ok
        }
    }

    @Test fun unixtimeUndOktoberZeitumstellungWerdenEindeutigVerarbeitet() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, Calendar.OCTOBER, 25, 0, 0, 0)
        }
        // 2026-10-25 00:00 UTC = 02:00 CEST (Sommerzeit); +3600 s = 02:00 CET (Normalzeit); +7200 s = 03:00 CET
        val t02Cest = cal.timeInMillis / 1000L
        val t02Cet = t02Cest + 3600L
        val t03Cet = t02Cest + 7200L

        val json = """
            {
              "current": { "time": ${t02Cest + 900L}, "temperature_2m": 7.2, "weather_code": 1 },
              "hourly": {
                "time": [${t02Cest - 3600L}, $t02Cest, $t02Cet, $t03Cet],
                "precipitation_probability": [0, 10, 70, 20],
                "precipitation": [0.0, null, 0.8, 0.0],
                "weather_code": [1, 2, 61, 3]
              }
            }
        """.trimIndent()

        val w = WeatherApi.parse(json)
        assertTrue(w.wetSoon)
        assertEquals("Regen ab 2 Uhr (70 %)", w.outlook)

        val dryJson = """
            {
              "current": { "time": $t02Cet, "temperature_2m": 6.0, "weather_code": 0 },
              "hourly": {
                "time": [$t02Cet, $t03Cet],
                "precipitation_probability": [0, 0],
                "precipitation": [null, "bad"],
                "weather_code": [0, 0]
              }
            }
        """.trimIndent()
        val dry = WeatherApi.parse(dryJson)
        assertFalse(dry.wetSoon)
        assertEquals("kein Regen bis 4 Uhr", dry.outlook)
    }
}
