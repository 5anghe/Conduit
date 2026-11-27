package org.concord.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.OpenableColumns
import android.widget.Toast
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

internal class DocumentActions(
    private val activity: MainActivity,
    saved: Bundle?,
    private val canPrompt: () -> Boolean,
    private val submit: (String, JSONObject, (Result<String?>) -> Unit) -> Boolean,
) {
    private enum class Operation(val command: String) {
        ADD_FILE("addProfileFile"),
        REPLACE_FILE("replaceProfileFile"),
        EXPORT("exportProfile"),
        ADD_URL("addProfileUrl"),
        RESOURCE("resourceFile"),
    }

    private data class Selection(
        val operation: Operation,
        val profileId: String? = null,
        val kind: String? = null,
        val name: String? = null,
        val uri: Uri? = null,
        val confirming: Boolean = false,
        val requestId: String = UUID.randomUUID().toString(),
    ) {
        fun save() = Bundle().apply {
            putString("operation", operation.name)
            putString("profileId", profileId)
            putString("kind", kind)
            putString("name", name)
            putString("uri", uri?.toString())
            putBoolean("confirming", confirming)
            putString("requestId", requestId)
        }
    }

    private class Share(val uri: Uri, val requestId: String = UUID.randomUUID().toString()) {
        var name: String? = null

        fun save() = Bundle().apply {
            putString("uri", uri.toString())
            putString("requestId", requestId)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var closed = false
    private var result: MethodChannel.Result? = null
    private var inFlight = false
    private var readingName = false
    private var namingShare: Share? = null
    private var dialog: AlertDialog? = null
    @Suppress("DEPRECATION")
    private val shares = ArrayDeque<Share>().apply {
        saved?.getParcelableArrayList<Bundle>("documentShares")?.forEach { share ->
            val uri = share.getString("uri")
            val requestId = share.getString("requestId")
            if (uri != null && requestId != null) addLast(Share(Uri.parse(uri), requestId))
        }
    }
    private var selection = saved?.getBundle("documentSelection")?.let { value ->
        val operation = Operation.entries.find { it.name == value.getString("operation") } ?: return@let null
        val requestId = value.getString("requestId") ?: return@let null
        Selection(
            operation = operation,
            profileId = value.getString("profileId"),
            kind = value.getString("kind"),
            name = value.getString("name"),
            uri = value.getString("uri")?.let(Uri::parse),
            confirming = value.getBoolean("confirming"),
            requestId = requestId,
        )
    }
        set(value) {
            val awaiting = isAwaitingSystemResult
            val pending = hasPendingWork
            field = value
            if (awaiting != isAwaitingSystemResult) onAwaitingSystemResultChanged?.invoke()
            notifyPendingChange(pending)
        }

    val isAwaitingSystemResult: Boolean
        get() = selection?.let { !it.confirming && it.uri == null } == true
    var onAwaitingSystemResultChanged: (() -> Unit)? = null

    val hasPendingWork: Boolean
        get() = selection != null || shares.isNotEmpty()
    var onPendingWorkChanged: (() -> Unit)? = null

    fun save(out: Bundle) {
        // Once sent, a command's outcome can be unknown after recreation. Never send it again.
        selection?.takeUnless { inFlight }?.let { out.putBundle("documentSelection", it.save()) }
        if (shares.isNotEmpty()) out.putParcelableArrayList("documentShares", ArrayList(shares.map(Share::save)))
    }

    fun pause() {
        dialog?.dismiss()
        dialog = null
    }

    fun close() {
        if (closed) return
        closed = true
        pause()
        val pending = hasPendingWork
        shares.clear()
        notifyPendingChange(pending)
        complete("文件操作已取消", "closed")
        worker.shutdownNow()
    }

    fun pickProfile(profileId: String?, callback: MethodChannel.Result) {
        val operation = if (profileId == null) Operation.ADD_FILE else Operation.REPLACE_FILE
        pick(Selection(operation, profileId = profileId), callback)
    }

    fun exportProfile(profileId: String, name: String?, callback: MethodChannel.Result) {
        val next = Selection(Operation.EXPORT, profileId = profileId, name = name?.let(::yamlFileName), confirming = true)
        if (begin(next, callback)) prompt()
    }

    fun pickResource(profileId: String, kind: String, name: String, callback: MethodChannel.Result) =
        pick(Selection(Operation.RESOURCE, profileId = profileId, kind = kind, name = name), callback)

    private fun begin(next: Selection, callback: MethodChannel.Result): Boolean {
        if (selection != null || dialog != null) {
            callback.error("busy", "请等待当前文件操作完成", null)
            return false
        }
        result = callback
        selection = next
        return true
    }

    private fun pick(next: Selection, callback: MethodChannel.Result) {
        if (!begin(next, callback)) return
        launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(READ)
        })
    }

    @Suppress("DEPRECATION")
    private fun launch(intent: Intent) {
        try {
            activity.startActivityForResult(intent, PICK)
        } catch (_: RuntimeException) {
            complete("无法打开系统文件选择器")
        }
    }

    fun picked(resultCode: Int, data: Intent?) {
        val selected = selection ?: return
        if (!isAwaitingSystemResult) return
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            complete()
            return
        }
        if (!hasGrant(uri, selected.operation.access)) {
            complete(grantError(selected))
            return
        }
        selection = selected.copy(uri = uri)
        dispatch()
    }

    fun receive(intent: Intent) {
        if (closed) return
        val candidate = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> sharedUri(intent)
            else -> return
        }
        val uri = candidate?.let {
            if (hasGrant(it, READ)) it else subscriptionUri(it.toString())
        }
        if (uri == null) {
            notice("无法读取分享内容，请选择配置文件或分享 HTTP(S) 订阅链接")
            return
        }
        val pending = hasPendingWork
        shares.addLast(Share(uri))
        notifyPendingChange(pending)
        prompt()
    }

    fun prompt() {
        if (closed || !canPrompt() || dialog != null) return
        val selected = selection
        if (selected != null) {
            if (selected.confirming) confirmExport(selected) else dispatch()
            return
        }
        val share = shares.firstOrNull() ?: return
        val uri = share.uri
        val link = uri.scheme != "content"
        if (!link && !hasGrant(uri, READ)) {
            removeShare(share)
            notice("分享的文件授权已失效，请重新选择文件")
            prompt()
            return
        }
        val origin = if (link) uri.host.orEmpty() else share.name
        if (origin == null) {
            nameShare(share)
            return
        }
        confirm(
            if (link) "导入分享的订阅" else "导入分享的配置文件",
            origin,
            "导入",
            cancel = { removeShare(share) },
            accept = { acceptShare(share, link) },
        )
    }

    private fun confirmExport(selected: Selection) = confirm(
        "导出配置原文",
        activity.getString(R.string.profile_export_warning, activity.getString(R.string.app_name)),
        "选择保存位置",
        cancel = { if (selection === selected) complete() },
        accept = {
            if (selection === selected) {
                selection = selected.copy(confirming = false)
                launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/yaml"
                    putExtra(Intent.EXTRA_TITLE, selected.name ?: "配置.yaml")
                    addFlags(WRITE)
                })
            }
        },
    )

    private fun confirm(title: String, message: String, positive: String, cancel: () -> Unit, accept: () -> Unit) {
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消") { _, _ -> cancel() }
            .setPositiveButton(positive) { _, _ -> accept() }
            .setOnCancelListener { cancel() }
            .setOnDismissListener {
                if (dialog === it) {
                    dialog = null
                    prompt()
                }
            }
            .show()
    }

    private fun nameShare(share: Share) {
        if (namingShare === share) return
        namingShare = share
        worker.execute {
            val display = displayName(share.uri)
            activity.runOnUiThread {
                if (namingShare !== share || closed) return@runOnUiThread
                namingShare = null
                share.name = display
                prompt()
            }
        }
    }

    private fun acceptShare(share: Share, link: Boolean) {
        if (shares.firstOrNull() !== share || selection != null) return
        selection = Selection(
            if (link) Operation.ADD_URL else Operation.ADD_FILE,
            uri = share.uri,
            name = share.name,
            requestId = share.requestId,
        )
        removeShare(share)
        dispatch()
    }

    private fun removeShare(share: Share) {
        if (shares.firstOrNull() !== share) return
        val pending = hasPendingWork
        shares.removeFirst()
        if (namingShare === share) namingShare = null
        notifyPendingChange(pending)
    }

    fun dispatch() {
        if (closed || inFlight || !canPrompt()) return
        val selected = selection ?: return
        val uri = selected.uri ?: return
        val operation = selected.operation
        if (operation == Operation.RESOURCE && selected.profileId.isNullOrBlank()) {
            complete("资源文件操作已过期，请重新选择文件", "stale_profile")
            return
        }
        if (operation != Operation.ADD_URL && !hasGrant(uri, operation.access)) {
            complete(grantError(selected))
            return
        }
        if ((operation == Operation.ADD_FILE || operation == Operation.REPLACE_FILE) && selected.name == null) {
            if (!readingName) readName(selected, uri)
            return
        }
        val args = JSONObject()
        if (operation == Operation.ADD_URL) args.put("url", uri.toString())
        else {
            args.put("uri", uri.toString())
            selected.profileId?.let { args.put("profileId", it) }
            selected.name?.let { args.put("name", it) }
            selected.kind?.let { args.put("kind", it) }
        }
        if (operation == Operation.ADD_FILE || operation == Operation.ADD_URL) args.put("requestId", selected.requestId)
        inFlight = true
        try {
            val sent = submit(operation.command, args) { reply ->
                if (selection === selected) complete(reply.exceptionOrNull()?.message)
            }
            if (!sent && selection === selected) inFlight = false
        } catch (_: RuntimeException) {
            if (selection === selected) complete("无法发送文件操作，请重试")
        }
    }

    private fun readName(selected: Selection, uri: Uri) {
        readingName = true
        worker.execute {
            val display = displayName(uri)
            activity.runOnUiThread {
                readingName = false
                if (selection !== selected) return@runOnUiThread
                selection = selected.copy(name = display)
                dispatch()
            }
        }
    }

    private fun displayName(uri: Uri): String {
        val display = try {
            val field = OpenableColumns.DISPLAY_NAME
            activity.contentResolver.query(uri, arrayOf(field), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(field)) else null
            }
        } catch (_: RuntimeException) {
            null
        }
        return display?.takeIf(String::isNotBlank)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "配置文件"
    }

    private fun complete(error: String? = null, code: String = "document") {
        val callback = result
        result = null
        inFlight = false
        selection = null
        if (error == null) callback?.success(null)
        else if (callback != null) callback.error(code, error, null)
        else if (!closed) notice(error)
        prompt()
    }

    private fun notifyPendingChange(previous: Boolean) {
        if (previous != hasPendingWork) onPendingWorkChanged?.invoke()
    }

    private val Operation.access: Int get() = if (this == Operation.EXPORT) WRITE else READ

    private fun grantError(selected: Selection) = if (selected.operation == Operation.EXPORT) {
        "无法写入所选位置，请重新选择"
    } else "无法读取所选文件，请重新选择"

    // The active Activity's grant also applies to the worker in :core, which shares its UID.
    private fun hasGrant(uri: Uri, access: Int) = uri.scheme == "content" && !uri.authority.isNullOrEmpty() &&
        activity.checkUriPermission(uri, Process.myPid(), Process.myUid(), access) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun sharedUri(intent: Intent): Uri? = try {
        val stream = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri
        stream ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(::subscriptionUri)
    } catch (_: RuntimeException) {
        null
    }

    private fun notice(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    companion object {
        const val PICK = 2301
        private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
        private const val WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private val UNSAFE_FILENAME = Regex("[\\p{Cc}\\p{Cf}\\\\/:*?\"<>|]")

        private fun yamlFileName(name: String): String {
            val clean = name.replace(UNSAFE_FILENAME, "_").trim { it == '.' || it.isWhitespace() }
            val extension = clean.substringAfterLast('.', "").takeIf { it.equals("yaml", true) || it.equals("yml", true) }
            val stem = if (extension == null) clean else clean.substringBeforeLast('.')
            val safe = stem.take(80).trimEnd { it == '.' || it.isWhitespace() || it.isHighSurrogate() }
            return "${safe.ifBlank { "配置" }}.${extension?.lowercase() ?: "yaml"}"
        }
    }
}

internal fun subscriptionUri(value: String): Uri? {
    val text = value.trim()
    val uri = Uri.parse(text)
    return uri.takeIf {
        it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() && text.none(Char::isWhitespace)
    }
}
