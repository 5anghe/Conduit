package org.concord.android

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private lateinit var bridge: ConcordUiBridge
    private val releaseRoot = Any()

    override fun onCreate(savedInstanceState: Bundle?) {
        check(defaultProcess()) { "The Concord UI requires the default app process" }
        UiProcessRelease.opened(releaseRoot)
        bridge = ConcordUiBridge(this, savedInstanceState)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) bridge.receive(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        bridge.connect(flutterEngine.dartExecutor.binaryMessenger)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        bridge.disconnect()
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun shouldHandleDeeplinking() = false

    override fun getInitialRoute() = "/"

    override fun onStart() {
        UiProcessRelease.opened(releaseRoot)
        super.onStart()
        bridge.start()
    }

    override fun onPostResume() {
        super.onPostResume()
        bridge.resume()
    }

    override fun onPause() {
        bridge.pause()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        UiProcessRelease.stopped(releaseRoot)
        bridge.stop()
    }

    override fun onDestroy() {
        UiProcessRelease.destroyed(releaseRoot, isChangingConfigurations)
        bridge.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        if (!isFinishing) {
            UiProcessRelease.opened(releaseRoot)
            bridge.reopen()
        }
        super.onNewIntent(intent)
        setIntent(intent)
        bridge.receive(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        bridge.save(outState)
    }

    @Deprecated("Platform activity result API used by FlutterActivity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        bridge.activityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        bridge.permissionsResult(requestCode)
    }

    internal fun uiWorkChanged(waiting: Boolean, drainUnconfirmed: Boolean) =
        UiProcessRelease.workChanged(releaseRoot, waiting, drainUnconfirmed)

    internal fun finishAndReleaseUi() {
        if (isDestroyed || isFinishing) return
        UiProcessRelease.requestExit(releaseRoot)
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    private fun defaultProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else {
            getSystemService(ActivityManager::class.java).runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.processName
        }
        return processName == applicationInfo.processName
    }
}
