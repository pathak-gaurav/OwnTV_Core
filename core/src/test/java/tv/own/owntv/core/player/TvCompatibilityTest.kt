package tv.own.owntv.core.player

import org.junit.Assert.*
import org.junit.Test

class TvCompatibilityTest {
    @Test fun deniedMemoryQueryUsesSmallBudget() {
        val budget = PlayerBudget.withMemoryFallback { throw SecurityException() }
        assertTrue(budget.lowSpec)
        assertEquals(96L * 1024 * 1024, budget.filmCeilingBytes)
    }

    @Test fun normalBudgetIsUnchanged() {
        val large = PlayerBudget("256MiB", "64MiB", "60", "120", false)
        assertSame(large, PlayerBudget.withMemoryFallback { large })
    }

    @Test fun unsupportedMonitorDoesNotBlockOtherMonitorsOrLifecycle() {
        assertNull(optionalTvService<Unit> { throw UnsupportedOperationException() })
        assertEquals(true, optionalTvService { true })
        val watch = PlaybackVisibility()
        assertEquals(PlaybackVisibility.Change.VISIBLE, watch.activityStarted())
        assertEquals(PlaybackVisibility.Change.HIDDEN, watch.activityStopped())
    }
}
