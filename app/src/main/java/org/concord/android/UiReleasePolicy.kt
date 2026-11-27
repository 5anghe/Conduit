package org.concord.android

internal class UiReleasePolicy<T : Any> {
    private val visible = mutableSetOf<T>()
    private val blocked = mutableSetOf<T>()
    private val unconfirmed = mutableSetOf<T>()
    private var lastStop: Pair<T, Long>? = null
    private var explicitExit: T? = null
    private var expedited = false
    var foregroundGeneration = 0L
        private set

    fun opened(root: T) {
        foregroundGeneration++
        visible.add(root)
        lastStop = null
        explicitExit = null
        expedited = false
        unconfirmed.clear()
    }

    fun stopped(root: T, now: Long) {
        if (visible.remove(root) && visible.isEmpty()) lastStop = root to now
    }

    fun requestExit(root: T) {
        if (visible.size == 1 && root in visible) explicitExit = root
    }

    fun destroyed(root: T, now: Long, recreating: Boolean) {
        stopped(root, now)
        if (recreating && lastStop?.first == root) lastStop = null
        if (explicitExit == root) {
            explicitExit = null
            if (visible.isEmpty() && !recreating) expedited = true
        }
    }

    fun resumeGraceAfterExplicitExit(): Boolean {
        val wasExpedited = expedited
        expedited = false
        return wasExpedited
    }

    fun setBlocked(root: T, waiting: Boolean) {
        if (waiting) blocked.add(root) else blocked.remove(root)
    }

    fun setDrainUnconfirmed(root: T, waiting: Boolean) {
        if (waiting) unconfirmed.add(root) else unconfirmed.remove(root)
    }

    fun releaseDelay(now: Long): Long? {
        if (visible.isNotEmpty() || blocked.isNotEmpty() || unconfirmed.isNotEmpty()) return null
        if (expedited) return 0
        return lastStop?.let { (_, stoppedAt) -> (GRACE_MILLIS - (now - stoppedAt)).coerceAtLeast(0) }
    }

    private companion object {
        const val GRACE_MILLIS = 15_000L
    }
}
