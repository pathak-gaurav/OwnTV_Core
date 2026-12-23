package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.player.PlayerBudget

/** Film forward buffer, timeout and reconnect policy. */
class FilmNetworkTest {

    private val lowSpec = PlayerBudget("48MiB", "16MiB", readaheadSecs = "10", cacheSecs = "30", lowSpec = true)

    @Test
    fun `Auto keeps a deep buffer but bounds silent reads`() {
        assertEquals(60, FilmNetwork.bufferSecs(0, lowSpec))
        assertEquals("60", FilmNetwork.readaheadSecs(0, lowSpec))
        assertEquals(12, FilmNetwork.mpvTimeoutSecs(0))
    }

    @Test
    fun `busy sessions get one delay and respect disabled retries`() {
        assertEquals(true, FilmNetwork.retryBusy(false, 1))
        assertEquals(false, FilmNetwork.retryBusy(true, 5))
        assertEquals(false, FilmNetwork.retryBusy(false, 0))
        assertEquals(2000L, FilmNetwork.handoffDelay(true))
        assertEquals(OwnTVPlayer.DECODER_RELEASE_MS, FilmNetwork.handoffDelay(false))
    }

    @Test
    fun `repeated remote seeks settle once but buffered jumps stay quick`() {
        assertEquals(110L, FilmNetwork.scrubDelayMs(true, 0, 80_000, 30_000))
        assertEquals(250L, FilmNetwork.scrubDelayMs(false, 0, 80_000, 290_123))
        assertEquals(1050L, FilmNetwork.scrubDelayMs(true, 290_123, 320_000, 625_718))
        assertEquals(1050L, FilmNetwork.scrubDelayMs(true, 290_123, 320_000, 90_000))
        assertEquals(2000L, FilmNetwork.rangeRetryMs(1, 1))
        assertNull(FilmNetwork.rangeRetryMs(2, 1))
        assertNull(FilmNetwork.rangeRetryMs(1, 0))
    }

    @Test
    fun `a choice replaces the seconds`() {
        assertEquals(300, FilmNetwork.bufferSecs(300, lowSpec))
        assertEquals("300", FilmNetwork.readaheadSecs(300, lowSpec))
        assertEquals(10, FilmNetwork.mpvTimeoutSecs(10))
    }

    @Test
    fun `the default budget is the single reload films always had`() {
        assertEquals(1, FilmNetwork.nextReconnect(used = 0, lastAtPosMs = 0, posMs = 5_000, budget = 1))
        assertNull(FilmNetwork.nextReconnect(used = 1, lastAtPosMs = 5_000, posMs = 20_000, budget = 1))
    }

    @Test
    fun `a minute of playback since the last reopen earns the budget back`() {
        assertEquals(1, FilmNetwork.nextReconnect(used = 1, lastAtPosMs = 5_000, posMs = 5_000 + FilmNetwork.HEALTHY_MS, budget = 1))
    }

    @Test
    fun `quick drops use the budget up, then stop`() {
        var used = 0
        var at = 0L
        var pos = 10_000L
        repeat(3) {
            used = FilmNetwork.nextReconnect(used, at, pos, budget = 3) ?: error("budget ran out early")
            at = pos
            pos += 5_000
        }
        assertNull(FilmNetwork.nextReconnect(used, at, pos, budget = 3))
    }

    @Test
    fun `Auto targets the larger forward duration on both engines`() {
        val mid = PlayerBudget("128MiB", "32MiB", readaheadSecs = "30", cacheSecs = "60", lowSpec = false)
        assertEquals(120, FilmNetwork.bufferSecs(0, mid))
        assertEquals("120", FilmNetwork.readaheadSecs(0, mid))
    }

    @Test
    fun `the new film ceiling defaults to no raise`() {
        assertEquals(0L, lowSpec.filmCeilingBytes)
    }
}
