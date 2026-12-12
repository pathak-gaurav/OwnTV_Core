package tv.own.owntv.core.sync

import org.junit.Assert.*
import org.junit.Test
import tv.own.owntv.core.settings.PlaylistRefresh
import tv.own.owntv.core.weather.parseWeather

class StabilityRefreshTest {
    @Test fun periodicChecksRespectIntervalsAndManualMode() {
        for ((mode, hours) in listOf("HOURS_6" to 6, "HOURS_12" to 12, "MANUAL:1" to 24, "MANUAL:7" to 168)) {
            val interval = PlaylistRefresh.parse(mode)
            val due = 100L + hours * 3_600_000L
            assertTrue(playlistRefreshDue(interval, null, 1L, false))
            assertFalse(playlistRefreshDue(interval, 100L, due - 1, false))
            assertTrue(playlistRefreshDue(interval, 100L, due, false))
            assertFalse(playlistRefreshDue(interval, due, due + 1, false))
        }
        assertFalse(playlistRefreshDue(PlaylistRefresh.OFF, null, Long.MAX_VALUE, true))
        val startup = PlaylistRefresh.parse("STARTUP")
        assertFalse(playlistRefreshDue(startup, null, Long.MAX_VALUE, false))
        assertTrue(playlistRefreshDue(startup, null, Long.MAX_VALUE, true))
    }

    @Test fun weatherUsesReportedApparentTemperature() {
        val info = parseWeather("""{"current":{"temperature_2m":-1.8,"apparent_temperature":-6.2,"weather_code":3,"is_day":0}}""", "City")
        assertEquals(-1.8f, info.temperatureC, 0.001f)
        assertEquals(-6.2f, info.feelsLikeC!!, 0.001f)
        assertFalse(info.isDay)
    }

    @Test fun missingFeelsLikeIsNotZero() {
        val info = parseWeather("""{"current":{"temperature_2m":0,"weather_code":0}}""", "City")
        assertNull(info.feelsLikeC)
    }
}
