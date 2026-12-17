package dev.androidfly.driver

/** Times a continuously unavailable tree for one selected physical window. */
internal class LiveInterruption {
    private var window: Int? = null
    private var firstMissing: Long = 0
    private var expired = false

    /** True means to wait for the same window's tree. Use monotonic timestamps. */
    fun missingTree(windowId: Int, nowMs: Long): Boolean {
        if (window != windowId) {
            window = windowId
            firstMissing = nowMs
            expired = false
            return true
        }
        if (expired) return false
        val elapsed = nowMs - firstMissing
        if (nowMs < firstMissing || elapsed < 0 || elapsed >= TREE_TIMEOUT_MS) {
            expired = true
            return false
        }
        return true
    }

    fun reset() {
        window = null
        firstMissing = 0
        expired = false
    }

    private companion object {
        const val TREE_TIMEOUT_MS = 20_000L
    }
}

/** Mutes an unresolved window after a sustained ambiguity or an immediate privacy signal. */
internal class LiveWindowMute {
    private var firstAmbiguous: Long? = null
    private var muted = false

    /** Use a monotonic timestamp and reset after the target window is verified. */
    fun shouldMute(immediate: Boolean, nowMs: Long): Boolean {
        if (muted) return true
        if (immediate) {
            muted = true
            return true
        }
        val start = firstAmbiguous
        if (start == null) {
            firstAmbiguous = nowMs
            return false
        }
        val elapsed = nowMs - start
        if (nowMs < start || elapsed < 0 || elapsed >= AMBIGUITY_MS) {
            muted = true
            return true
        }
        return false
    }

    fun reset() {
        firstAmbiguous = null
        muted = false
    }

    private companion object {
        const val AMBIGUITY_MS = 4_000L
    }
}
