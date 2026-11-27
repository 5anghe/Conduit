package org.concord.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject

internal class BrowserPanelLauncher(
    private val activity: Activity,
    private val result: MethodChannel.Result,
    private val foreground: () -> Boolean,
    private val submit: (String, JSONObject, (Result<String?>) -> Unit) -> Boolean,
) {
    fun open() {
        val accepted = submit("openPanel", JSONObject()) { reply ->
            reply.fold(onSuccess = ::launch, onFailure = {
                result.error("panel_unavailable", it.message ?: "无法打开管理面板，请重试", null)
            })
        }
        if (!accepted) result.error("panel_unavailable", "VPN 服务正在重新连接，请重试", null)
    }

    private fun launch(json: String?) {
        val page = runCatching { Uri.parse(JSONObject(json.orEmpty()).getString("url")) }.getOrNull()
        if (!foreground() || page?.scheme != "http" || page.host != "127.0.0.1" || page.port !in 1..65535 ||
            page.userInfo != null || page.query != null || page.path != "/" ||
            page.fragment?.matches(Regex("[a-zA-Z0-9_-]{43}")) != true) {
            result.error("panel_unavailable", "当前无法打开管理面板，请重试", null)
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, page)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .apply { selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER) }
            activity.startActivity(intent)
            result.success(null)
        } catch (_: ActivityNotFoundException) {
            result.error("browser_unavailable", "未找到可打开管理面板的系统浏览器", null)
        } catch (_: RuntimeException) {
            result.error("browser_unavailable", "系统无法打开管理面板，请重试", null)
        }
    }
}
