package org.concord.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import java.io.Closeable

internal class VpnNotification(private val service: VpnRunner, private val visibilityChanged: () -> Unit) : Closeable {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = visibilityChanged()
    }
    private val open = PendingIntent.getActivity(service, 0,
        VpnIpc.activity(service), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private var foreground = false
    private var registered = false
    private var text: String? = null

    fun start() {
        if (foreground) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "VPN 状态", NotificationManager.IMPORTANCE_LOW))
        val starting = "正在建立 VPN…"
        if (Build.VERSION.SDK_INT >= 34) {
            service.startForeground(ID, notification(starting), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            service.startForeground(ID, notification(starting))
        }
        foreground = true
        text = starting
        if (Build.VERSION.SDK_INT >= 28) {
            val filter = IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED).apply {
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else service.registerReceiver(receiver, filter)
            registered = true
        }
    }

    fun visible(): Boolean = foreground && manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE &&
        (Build.VERSION.SDK_INT < 33 || service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun update(phase: String, mode: String, rates: Pair<Long, Long>?) {
        if (!foreground) return
        val content = when (phase) {
            "starting" -> "正在建立 VPN…"
            "running" -> {
                val label = when (mode.lowercase()) {
                    "direct" -> "直连"
                    "global" -> "全局"
                    else -> "规则"
                }
                if (rates == null) "$label · VPN 已开启" else {
                    "$label　↑ ${speed(rates.first)}　↓ ${speed(rates.second)}"
                }
            }
            else -> "正在关闭 VPN…"
        }
        if (content != text) {
            manager.notify(ID, notification(content))
            text = content
        }
    }

    private fun speed(bytes: Long) = "${Formatter.formatShortFileSize(service, bytes.coerceAtLeast(0))}/s"

    private fun notification(content: String) = Notification.Builder(service, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(service.getText(R.string.app_name))
        .setContentText(content)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentIntent(open)
        .build()

    override fun close() {
        if (registered) {
            service.unregisterReceiver(receiver)
            registered = false
        }
        if (foreground) {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            foreground = false
            text = null
        }
    }

    private companion object {
        const val ID = 1
        const val CHANNEL = "vpn_status"
    }
}
