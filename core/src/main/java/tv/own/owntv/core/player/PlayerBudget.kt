package tv.own.owntv.core.player

import android.app.ActivityManager
import android.content.Context

/**
 * Device-scaled memory budget for the player. The old fixed 256 MiB demuxer cache was tuned on the
 * Android Studio emulator (which borrows the host PC's RAM) and OOM-killed real TVs: a budget
 * 4K Google TV gives a foreground app only a few hundred MB before the low-memory killer fires
 * (observed: PSS 389–620 MB at death on a TCL G10, all reason=LOW_MEMORY).
 */
data class PlayerBudget(
    /** mpv demuxer-max-bytes (forward read-ahead cache). */
    val demuxerMaxBytes: String,
    /** mpv demuxer-max-back-bytes (kept-behind cache for small back-seeks). */
    val demuxerBackBytes: String,
    /** mpv demuxer-readahead-secs. */
    val readaheadSecs: String,
    /** mpv cache-secs. */
    val cacheSecs: String,
    /** True on TV-class / low-RAM devices: also use cheaper rgba8 framebuffers (a 4K rgba16f
     *  intermediate is ~64 MB each; rgba8 halves that, invisible on 8-bit panels). */
    val lowSpec: Boolean,
    /**
     * The most a film's forward buffer may hold when the user picked a Film buffer (Settings → Player
     * → Streaming), in either engine; ExoPlayer is held lower still, to a fraction of the Java heap, because it
     * buffers there rather than in native memory (`SmartBuffer.exoHeapCapBytes`). Both Auto
     * and explicit movie buffer targets respect this ceiling. A value of 0 means no increase
     * above the base tier's bytes. See `SmartBuffer` in player-core.
     */
    val filmCeilingBytes: Long = 0L,
) {
    companion object {
        /** Aggressive shrink target applied live when the OS signals critical memory pressure. */
        const val TRIM_DEMUXER_BYTES = "24MiB"

        private const val MIB = 1024L * 1024L

        /** Maximum forward movie cache on each physical memory class. */
        const val LOW_FILM_CEILING_BYTES = 128 * MIB
        const val MID_FILM_CEILING_BYTES = 512 * MIB
        const val HIGH_FILM_CEILING_BYTES = 1024 * MIB

        /** Keep the previous proven ceiling when there is little memory headroom. */
        private fun filmCeiling(info: ActivityManager.MemoryInfo, conservative: Long, maximum: Long): Long {
            if (info.lowMemory) return conservative
            val headroom = ((info.availMem - info.threshold).coerceAtLeast(0L) / 2 / MIB) * MIB
            return headroom.coerceIn(conservative, maximum)
        }

        // Establish the device tier and initial available-memory ceiling once per process.
        // Playback memory-pressure callbacks still reduce the active cache.
        @Volatile private var cached: PlayerBudget? = null

        fun of(context: Context): PlayerBudget = cached ?: compute(context).also { cached = it }

        private fun small(ceiling: Long = 96 * MIB) = PlayerBudget(
            demuxerMaxBytes = "48MiB", demuxerBackBytes = "16MiB",
            readaheadSecs = "10", cacheSecs = "30", lowSpec = true,
            filmCeilingBytes = ceiling,
        )

        // Some firmware denies access to memory statistics. Image loading and the
        // player both ask for this budget, even before a stream is selected.
        internal fun withMemoryFallback(read: () -> PlayerBudget): PlayerBudget = try {
            read()
        } catch (_: RuntimeException) {
            small()
        }

        private fun compute(context: Context): PlayerBudget = withMemoryFallback {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@withMemoryFallback small()
            if (am.isLowRamDevice) return@withMemoryFallback small()
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val totalGb = info.totalMem / (1024.0 * 1024.0 * 1024.0)
            when {
                info.totalMem <= 0 -> small()
                totalGb < 3.0 -> small(filmCeiling(info, 96 * MIB, LOW_FILM_CEILING_BYTES))
                totalGb < 6.0 -> PlayerBudget(
                    demuxerMaxBytes = "128MiB", demuxerBackBytes = "32MiB",
                    readaheadSecs = "30", cacheSecs = "60", lowSpec = false,
                    filmCeilingBytes = filmCeiling(info, 256 * MIB, MID_FILM_CEILING_BYTES),
                )
                else -> PlayerBudget(
                    // RAM-rich devices (emulators, high-end boxes) keep the deep 4K/8K read-ahead.
                    demuxerMaxBytes = "256MiB", demuxerBackBytes = "64MiB",
                    readaheadSecs = "60", cacheSecs = "120", lowSpec = false,
                    filmCeilingBytes = filmCeiling(info, 512 * MIB, HIGH_FILM_CEILING_BYTES),
                )
            }
        }
    }
}
