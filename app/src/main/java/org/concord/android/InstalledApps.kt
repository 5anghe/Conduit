package org.concord.android

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.ByteArrayOutputStream
import java.text.Collator

@Suppress("DEPRECATION") // The integer overload is available on all supported Android versions.
internal fun installedApps(pm: PackageManager): List<Map<String, Any>> {
    val collator = Collator.getInstance()
    return pm.getInstalledPackages(0).mapNotNull { record ->
        val app = record.applicationInfo ?: return@mapNotNull null
        val name = app.loadLabel(pm).toString().ifBlank { record.packageName }
        mapOf(
            "package" to record.packageName,
            "name" to name,
            "system" to (app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0),
            "installedAt" to record.firstInstallTime,
            "hasInternet" to (pm.checkPermission(Manifest.permission.INTERNET, record.packageName) == PackageManager.PERMISSION_GRANTED),
        )
    }.sortedWith(compareBy<Map<String, Any>, String>(collator) { it.getValue("name") as String }
        .thenBy { it.getValue("package") as String })
}

internal fun appIcon(context: Context, packageName: String): ByteArray? {
    val drawable = try {
        context.packageManager.getApplicationIcon(packageName)
    } catch (_: PackageManager.NameNotFoundException) {
        return null
    }
    val size = context.resources.getDimensionPixelSize(android.R.dimen.app_icon_size).coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    return try {
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        ByteArrayOutputStream().use {
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) it.toByteArray() else null
        }
    } finally {
        bitmap.recycle()
    }
}
