package tv.own.owntv.core.live

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WatchSessionPriorityTest {
    @Test fun automaticRequestsWaitAndManualRequestsRemainAvailable() = runTest {
        val session = WatchSession()
        session.open(7)
        val automatic = async {
            session.withAutomaticPriority {
                awaitAutomaticSyncIdle()
                true
            }
        }
        runCurrent()
        assertFalse(automatic.isCompleted)
        awaitAutomaticSyncIdle() // no automatic-priority context on this caller
        session.close(7)
        assertTrue(automatic.await())
    }

    @Test fun nativeHandoffKeepsPlaybackPriorityAfterShellCloses() {
        val session = WatchSession()
        session.open(7)
        session.openAuxiliary(7)
        session.close(7)
        assertTrue(session.isWatching(7))
        session.closeAuxiliary(7)
        assertFalse(session.isWatching(7))
    }
}
