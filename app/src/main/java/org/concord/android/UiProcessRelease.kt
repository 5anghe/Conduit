package org.concord.android

import android.app.ActivityManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock

// All roots and blockers report on the main looper of the default process.
internal object UiProcessRelease {
    private val main = Handler(Looper.getMainLooper())
    private val policy = UiReleasePolicy<Any>()
    private var pendingWrites = 0
    val foregroundGeneration get() = policy.foregroundGeneration

    private val release = Runnable {
        if (pendingWrites == 0 && policy.releaseDelay(SystemClock.uptimeMillis()) == 0L) {
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            if (state.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
                Process.killProcess(Process.myPid())
            } else if (policy.resumeGraceAfterExplicitExit()) {
                schedule()
            }
        }
    }

    fun opened(root: Any) = update { policy.opened(root) }

    fun stopped(root: Any) = update { policy.stopped(root, SystemClock.uptimeMillis()) }

    fun destroyed(root: Any, recreating: Boolean) = update {
        policy.destroyed(root, SystemClock.uptimeMillis(), recreating)
    }

    fun requestExit(root: Any) = update { policy.requestExit(root) }

    fun workChanged(root: Any, waiting: Boolean, drainUnconfirmed: Boolean) = update {
        policy.setBlocked(root, waiting)
        policy.setDrainUnconfirmed(root, drainUnconfirmed)
    }

    fun writing() = update { pendingWrites++ }

    fun wrote() = update { pendingWrites-- }

    private inline fun update(change: () -> Unit) {
        change()
        schedule()
    }

    private fun schedule() {
        main.removeCallbacks(release)
        if (pendingWrites != 0) return
        policy.releaseDelay(SystemClock.uptimeMillis())?.let { main.postDelayed(release, it) }
    }
}
