package org.concord.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

internal object UiScopeDrafts {
    private const val SCOPE_ROUTE = "scope-route"
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    fun read(context: Context, profileId: String, result: MethodChannel.Result) =
        access(context, result) { it.getString("scope.$profileId", null) }

    fun write(context: Context, profileId: String, draft: String?, expected: String?, result: MethodChannel.Result) =
        access(context, result, writing = true) { prefs ->
            val key = "scope.$profileId"
            if (expected == null || prefs.getString(key, null) == expected) {
                check(prefs.edit().putString(key, draft).commit())
            }
        }

    fun readRoute(context: Context, result: MethodChannel.Result) =
        access(context, result) { it.getBoolean(SCOPE_ROUTE, false) }

    fun writeRoute(context: Context, active: Boolean, result: MethodChannel.Result) =
        access(context, result, writing = true) { check(it.edit().putBoolean(SCOPE_ROUTE, active).commit()) }

    fun readProxyPreference(context: Context, key: String, result: MethodChannel.Result) =
        access(context, result, proxyPreference = true) { it.getString(key, null) }

    fun writeProxyPreference(context: Context, key: String, value: String, result: MethodChannel.Result) =
        access(context, result, writing = true, proxyPreference = true) { check(it.edit().putString(key, value).commit()) }

    private fun access(
        context: Context,
        result: MethodChannel.Result,
        writing: Boolean = false,
        proxyPreference: Boolean = false,
        operation: (SharedPreferences) -> Any?,
    ) {
        val app = context.applicationContext
        if (writing) UiProcessRelease.writing()
        worker.execute {
            val reply = runCatching { operation(app.getSharedPreferences("ui-scope-drafts", Context.MODE_PRIVATE)) }
            main.post {
                try {
                    reply.fold(
                        onSuccess = { result.success(it.takeUnless { value -> value == Unit }) },
                        onFailure = {
                            if (proxyPreference) result.error("proxy_preferences", "无法访问代理页面设置", null)
                            else result.error("draft_storage", "无法访问分应用草稿", null)
                        },
                    )
                } finally {
                    if (writing) UiProcessRelease.wrote()
                }
            }
        }
    }
}
