package tv.own.owntv.core.live

import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Which playlist the user is watching right now, so background work can step out of its way.
 *
 * This exists because [OpenStreamRegistry] cannot answer the question, although it looks as though
 * it should. That register is the **connection budget** — Multiview tiles and recordings claim
 * against it because they have to ask "may I open one more?". Fullscreen playback never asks, so it
 * never claims, so `openOn(sourceId).total > 0` is false for the single most important case there
 * is. The background catalogue drain was gated on exactly that expression and consequently never
 * yielded once; a channel played for four minutes on the reference portal and the drain paged
 * straight through it.
 *
 * The engines in `:player-core` cannot raise this themselves — they are handed a URL and have no
 * notion of a `sourceId`. So it is the host's playback screen, which holds the row, that opens and
 * closes a session. That makes this one of core's assigned hooks, in the same family as
 * `CoreBuildInfo` and `CrashRecorder.diagnostics`: core owns the state and the meaning, the app
 * supplies the event.
 *
 * Deliberately separate from [OpenStreamRegistry] rather than folded into it. Widening that
 * register would mean fullscreen playback spending from a budget shared with recordings, which
 * would start refusing Multiview tiles the user is entitled to. Nothing here can affect Multiview
 * or recordings at all.
 *
 * Also deliberately not persisted, for the same reason the claim register is not: a session left
 * behind by a crash would hold a drain off forever.
 */
class WatchSession {

    private val _watching = MutableStateFlow<Set<Long>>(emptySet())
    private val shellSources = mutableSetOf<Long>()
    private val auxiliarySources = mutableSetOf<Long>()
    private fun publish() { _watching.value = shellSources + auxiliarySources }

    /** The playlists currently on screen. A set, because Multiview can show several at once. */
    val watching: StateFlow<Set<Long>> = _watching.asStateFlow()

    /** The user started watching something from [sourceId]. Safe to call twice. */
    @Synchronized fun open(sourceId: Long) {
        if (sourceId < 0) return
        shellSources.add(sourceId)
        publish()
        Log.i(TAG, "watch open sourceId=$sourceId watching=${_watching.value}")
    }

    /** Playback of [sourceId] stopped. Safe to call for a session that was never opened. */
    @Synchronized fun close(sourceId: Long) {
        shellSources.remove(sourceId)
        publish()
        Log.i(TAG, "watch close sourceId=$sourceId watching=${_watching.value}")
    }

    /**
     * Nothing is playing at all — what a player screen calls when it is torn down and cannot say
     * which source it held. Cheaper and safer than leaking a session.
     */
    @Synchronized fun closeAll() {
        shellSources.clear()
        auxiliarySources.clear()
        publish()
    }

    @Synchronized fun openAuxiliary(sourceId: Long) {
        if (sourceId >= 0) { auxiliarySources.add(sourceId); publish() }
    }

    @Synchronized fun closeAuxiliary(sourceId: Long) {
        auxiliarySources.remove(sourceId)
        publish()
    }

    fun isWatching(sourceId: Long): Boolean = sourceId in _watching.value

    /** Suspends until nothing is playing — how an automatic refresh waits out a film. */
    suspend fun awaitIdle() {
        _watching.first { it.isEmpty() }
    }

    /** Automatic refreshes yield between network requests. An in-flight streamed
     * response is allowed to finish so a partial catalog cannot lose its rows. */
    suspend fun <T> withAutomaticPriority(block: suspend () -> T): T =
        withContext(AutomaticSyncPriority(this)) { block() }

    private companion object {
        const val TAG = "WatchSession"
    }
}

private class AutomaticSyncPriority(val session: WatchSession) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AutomaticSyncPriority>
}

/** Used at HTTP request boundaries, never inside the response parser or DB transaction. */
internal suspend fun awaitAutomaticSyncIdle() {
    currentCoroutineContext()[AutomaticSyncPriority]?.session?.awaitIdle()
}
