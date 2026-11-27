package org.concord.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

class ConcordTile : TileService() {
    private var shown: Status? = null

    override fun onStartListening() {
        super.onStartListening()
        listener = this
        shown = null
        render(VpnRunner.tileStatus(this))
    }

    override fun onStopListening() {
        if (listener === this) listener = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() = handleClick {
        if (VpnRunner.stopFromTile { open(VpnIpc.settings()) }) return@handleClick
        if (VpnService.prepare(this) != null) {
            open(VpnIpc.activity(this))
        } else {
            VpnRunner.checkTileProfile(this) { hasProfile ->
                handleClick {
                    if (!hasProfile || VpnService.prepare(this) != null) open(VpnIpc.activity(this))
                    else startForegroundService(VpnIpc.runner(this, VpnIpc.START))
                }
            }
        }
    }

    private inline fun handleClick(action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
            Toast.makeText(this, getString(R.string.tile_toggle_failed, getString(R.string.app_name)), Toast.LENGTH_SHORT)
                .show()
        }
    }

    private fun render(status: Status) {
        if (shown == status) return
        val tile = qsTile ?: return
        tile.label = getText(R.string.app_name)
        tile.state = if (status.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = status.subtitle
        runCatching { tile.updateTile() }.onSuccess { shown = status }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun open(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(intent)
        }
    }

    internal enum class Status(val active: Boolean, val subtitle: String) {
        STOPPED(false, "已关闭"),
        STARTING(false, "连接中"),
        RUNNING(true, "已开启"),
        STOPPING(true, "正在关闭"),
        ERROR(false, "连接失败"),
    }

    companion object {
        private var listener: ConcordTile? = null

        internal fun updateListeningTile() {
            listener?.let { it.render(VpnRunner.tileStatus(it)) }
        }
    }
}
