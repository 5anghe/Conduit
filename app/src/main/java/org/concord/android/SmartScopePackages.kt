// SPDX-License-Identifier: GPL-3.0-only
// Copyright (c) chen08209 and the FlClash contributors.
// Package classification adapted from FlClash rs.
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/android/app/src/main/kotlin/com/follow/clash/packages/PackageResolver.kt

package org.concord.android

import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import io.flutter.plugin.common.MethodChannel
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlin.concurrent.thread

internal object SmartScopePackages {
    // Accessed on the UI thread. A cancelled scan retains its slot until the worker exits.
    private var active: Scan? = null

    fun handle(activity: MainActivity, args: Map<*, *>, result: MethodChannel.Result) {
        val request = (args["request"] as? Number)?.toLong()
        if (request == null) {
            result.error("invalid_argument", "缺少智能选择请求编号", null)
            return
        }
        if (args["cancel"] == true) {
            active?.takeIf { it.activity === activity && it.request == request }?.cancel()
            result.success(null)
            return
        }
        val packages = args["packages"] as? List<*>
        if (packages == null || packages.any { it !is String || it.isBlank() }) {
            result.error("invalid_argument", "分应用名单必须是包名列表", null)
            return
        }
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            result.error("unavailable", activity.getString(R.string.return_to_app, activity.getString(R.string.app_name)), null)
            return
        }
        if (active != null) {
            result.error("busy", "上一轮智能选择尚未结束，请稍后重试", null)
            return
        }
        val scan = Scan(activity, request, packages.filterIsInstance<String>().toSet(), result)
        active = scan
        activity.lifecycle.addObserver(scan)
        scan.start()
    }

    private class Scan(
        val activity: MainActivity,
        val request: Long,
        packages: Set<String>,
        private val result: MethodChannel.Result,
    ) : DefaultLifecycleObserver {
        @Volatile
        private var cancelled = false
        private val classifier = ScopePackageClassifier(activity.packageManager, activity.packageName) {
            if (cancelled) throw CancellationException()
        }
        private val worker = thread(start = false, name = "concord-scope-scan") {
            val matches = try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                classifier.classify(packages)
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }
            activity.runOnUiThread { finish(matches) }
        }

        fun start() = worker.start()

        fun cancel() {
            cancelled = true
        }

        override fun onPause(owner: LifecycleOwner) = cancel()

        private fun finish(matches: Map<String, Boolean>?) {
            active = null
            activity.lifecycle.removeObserver(this)
            when {
                activity.isDestroyed -> Unit
                cancelled -> result.error("cancelled", "已取消智能选择", null)
                matches == null -> result.error("android_error", "无法完成智能选择，请重试", null)
                else -> result.success(matches)
            }
        }
    }
}

internal class ScopePackageClassifier(
    private val packageManager: PackageManager,
    private val ownPackage: String,
    private val checkCancelled: () -> Unit,
) {
    fun classify(packages: Set<String>): Map<String, Boolean> = buildMap {
        for (name in packages) {
            checkCancelled()
            if (name == ownPackage || name == "android") continue
            val known = when {
                ChinaPackageMatcher.isSkipped(name) -> false
                ChinaPackageMatcher.matchesKnownPrefix(name) -> true
                else -> null
            }
            val info = try {
                getPackageInfo(name, if (known == null) PACKAGE_INFO_FLAGS else 0)
            } catch (_: PackageManager.NameNotFoundException) {
                continue
            }
            put(name, known ?: hasChinaComponentsOrClasses(info))
        }
    }

    private fun hasChinaComponentsOrClasses(info: PackageInfo): Boolean =
        info.componentNames().any(ChinaPackageMatcher::matchesKnownPrefix) ||
            info.applicationInfo?.publicSourceDir?.let(::scanArchive) == true

    private fun getPackageInfo(name: String, flags: Int): PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(name, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(name, flags)
    }

    private fun PackageInfo.componentNames(): Sequence<String> = sequence {
        yieldAll(services.orEmpty().asSequence().map(ComponentInfo::name))
        yieldAll(activities.orEmpty().asSequence().map(ComponentInfo::name))
        yieldAll(receivers.orEmpty().asSequence().map(ComponentInfo::name))
        yieldAll(providers.orEmpty().asSequence().map(ComponentInfo::name))
    }

    private fun scanArchive(sourcePath: String): Boolean = try {
        ZipFile(sourcePath).use { archive ->
            if (archive.entries().asSequence().any { it.name.startsWith("firebase-") }) return@use false
            archive.entries().asSequence()
                .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                .any { entry ->
                    checkCancelled()
                    if (entry.size > MAX_DEX_SIZE_BYTES) return@any true
                    val dexFile = archive.getInputStream(entry).buffered().use { input ->
                        DexBackedDexFile.fromInputStream(null, input)
                    }
                    dexFile.classes.any { clazz ->
                        checkCancelled()
                        ChinaPackageMatcher.matchesKnownPrefix(ChinaPackageMatcher.classNameOf(clazz.type))
                    }
                }
        }
    } catch (_: IOException) {
        false
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        false
    }

    private companion object {
        const val MAX_DEX_SIZE_BYTES = 15_000_000L
        val PACKAGE_INFO_FLAGS = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS
    }
}
