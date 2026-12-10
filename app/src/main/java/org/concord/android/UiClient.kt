package org.concord.android

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Settings
import org.json.JSONObject

internal object VpnIpc {
    const val BIND = "org.concord.android.BIND_UI"
    const val START = "org.concord.android.START"
    const val STOP = "org.concord.android.STOP"
    const val OBSERVE = 1
    const val UNOBSERVE = 2
    const val COMMAND = 3
    const val STOP_REQUEST = 4
    const val STATE = 5
    const val COPY_CONTROLLER_SECRET = 6
    const val CONTROLLER_SECRET_RESULT = 7
    const val DRAIN = 8
    const val DRAINED = 9
    const val COMMAND_RESULT = 10

    fun runner(context: Context, action: String) = Intent(context, VpnRunner::class.java).setAction(action)

    // The tile and VPN process can construct this Intent without loading the Flutter activity.
    fun activity(context: Context) = Intent().setClassName(context, "org.concord.android.MainActivity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun settings() = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun state(json: String, controllerVersion: Int) = Message.obtain(null, STATE, controllerVersion, 0).apply {
        data = Bundle().apply { putString("json", json) }
    }

    fun commandResult(id: Int, error: String?, json: String?) = Message.obtain(null, COMMAND_RESULT, id, 0).apply {
        if (error != null) data.putString("error", error)
        if (json != null) data.putString("json", json)
    }
}

internal class CommandFailure(val code: String, message: String) : Exception(message)

class UiClient(
    private val activity: Activity,
    private val onState: (JSONObject) -> Unit,
    onBindingUnavailable: () -> Unit,
    onBindingLost: () -> Unit,
) {
    private var lastState = JSONObject()
    private val connection = RunnerConnection(activity.applicationContext, onBindingUnavailable, onBindingLost) { snapshot ->
        lastState = snapshot
        onState(snapshot)
    }

    fun attach() = connection.attach()
    fun detach() = connection.detach()
    fun retry() = connection.retry()

    internal fun requestControllerSecret(onResult: (String?) -> Unit) = connection.requestControllerSecret(onResult)

    internal fun cancelControllerSecretRequest() = connection.cancelControllerSecretRequest()

    internal val hasPendingCommands get() = connection.hasPendingCommands

    internal fun drain(onComplete: (Boolean) -> Unit) = connection.drain(onComplete)

    internal fun cancelDrain() = connection.cancelDrain()

    fun start() {
        activity.startForegroundService(VpnIpc.runner(activity, VpnIpc.START))
    }

    fun stop() {
        if (lastState.optBoolean("alwaysOn")) activity.startActivity(VpnIpc.settings())
        else if (!connection.send(VpnIpc.STOP_REQUEST)) activity.startService(VpnIpc.runner(activity, VpnIpc.STOP))
    }

    internal fun proxyHidden(token: String) {
        val args = JSONObject().put("token", token).put("visible", false)
        connection.send(VpnIpc.COMMAND, connection.commandPayload("proxyVisibility", args))
    }

    internal fun viewCommand(action: String, args: JSONObject, onResult: (Result<String?>) -> Unit): Boolean =
        connection.command(action, args, onResult, requiresDrain = false)

    internal fun command(action: String, args: JSONObject, onResult: (Result<String?>) -> Unit): Boolean =
        connection.command(action, args, onResult)
}

internal class RunnerConnection(
    private val context: Context,
    private val onBindingUnavailable: () -> Unit = {},
    private val onBindingLost: () -> Unit = {},
    private val onState: (JSONObject) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var attached = false
    private var binding: ServiceConnection? = null
    private var remote: Messenger? = null
    private var callback: Messenger? = null
    private var controllerVersion: Int? = null
    private var secretRequestId = 0
    private var secretRequest: ((String?) -> Unit)? = null
    private var drainRequestId = 0
    private var drainRequest: ((Boolean) -> Unit)? = null
    private var commandRequestId = 0
    private class PendingCommand(val complete: (Result<String?>) -> Unit, val requiresDrain: Boolean)
    private val commandRequests = mutableMapOf<Int, PendingCommand>()
    val hasPendingCommands get() = commandRequests.values.any { it.requiresDrain }

    fun attach() {
        if (attached) return
        attached = true
        bind()
    }

    private fun bind() {
        if (!attached || binding != null) return
        val current = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (binding === this) connect(service)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (binding !== this) return
                clearRemote()
                onBindingLost()
            }

            override fun onBindingDied(name: ComponentName) {
                if (binding !== this) return
                unbind()
                onBindingLost()
                handler.post { bind() }
            }

            override fun onNullBinding(name: ComponentName) {
                if (binding !== this) return
                unbind()
                onBindingUnavailable()
            }
        }
        binding = current
        val accepted = try {
            context.bindService(VpnIpc.runner(context, VpnIpc.BIND), current, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            unbind()
            false
        }
        // Samsung may return false before retrying the binding with this dispatcher.
        if (!accepted) onBindingUnavailable()
    }

    fun retry() {
        if (!attached) return
        unbind()
        bind()
    }

    fun detach() {
        attached = false
        cancelControllerSecretRequest()
        cancelDrain()
        unbind()
    }

    private fun unbind() {
        val current = binding ?: return
        send(VpnIpc.UNOBSERVE)
        binding = null
        clearRemote()
        try {
            context.unbindService(current)
        } catch (_: IllegalArgumentException) {
            // A failed bind can still have (or already have lost) its local dispatcher.
        }
    }

    private fun clearRemote() {
        remote = null
        callback = null
        controllerVersion = null
        cancelCommands()
        finishControllerSecretRequest(null)
        finishDrain(acknowledged = false)
    }

    private fun connect(service: IBinder) {
        if (remote?.binder == service) return
        if (remote != null) {
            send(VpnIpc.UNOBSERVE)
            clearRemote()
            if (!attached || binding == null) return
        }
        remote = Messenger(service)
        lateinit var current: Messenger
        current = Messenger(Handler(handler.looper) { message ->
            if (callback === current) {
                when (message.what) {
                    VpnIpc.STATE -> message.data.getString("json")?.let { json ->
                        runCatching { JSONObject(json) }.getOrNull()?.let { snapshot ->
                            val previousVersion = controllerVersion
                            controllerVersion = message.arg1.takeIf { snapshot.optBoolean("canCopyControllerSecret") }
                            if (previousVersion != controllerVersion) finishControllerSecretRequest(null)
                            onState(snapshot)
                        }
                    }
                    VpnIpc.CONTROLLER_SECRET_RESULT -> if (message.arg1 == secretRequestId && secretRequest != null) {
                        finishControllerSecretRequest(message.data.getString("secret"))
                    }
                    VpnIpc.DRAINED -> if (message.arg1 == drainRequestId) finishDrain(acknowledged = true)
                    VpnIpc.COMMAND_RESULT -> finishCommand(message)
                }
            }
            true
        })
        callback = current
        if (!send(VpnIpc.OBSERVE)) {
            clearRemote()
            onBindingLost()
        }
    }

    fun commandPayload(action: String, args: JSONObject) = Bundle().apply {
        putString("action", action)
        putString("args", args.toString())
    }

    fun command(
        action: String, args: JSONObject, onResult: (Result<String?>) -> Unit, requiresDrain: Boolean = true,
    ): Boolean {
        val data = commandPayload(action, args)
        do {
            commandRequestId++
        } while (commandRequestId == 0 || commandRequestId in commandRequests)
        val id = commandRequestId
        commandRequests[id] = PendingCommand(onResult, requiresDrain)
        var sent = false
        try {
            sent = send(VpnIpc.COMMAND, data, arg1 = id)
            return sent
        } finally {
            if (!sent) commandRequests.remove(id)
        }
    }

    private fun cancelCommands() {
        val pending = commandRequests.values.toList()
        commandRequests.clear()
        val failure = CommandFailure("unavailable", "与 VPN 服务的连接已中断，请重试")
        pending.forEach { it.complete(Result.failure(failure)) }
    }

    private fun finishCommand(message: Message) {
        val complete = commandRequests.remove(message.arg1) ?: return
        val error = message.data.getString("error")
        complete.complete(if (error == null) Result.success(message.data.getString("json"))
            else Result.failure(CommandFailure("command_failed", error)))
    }

    fun drain(onComplete: (Boolean) -> Unit) {
        drainRequest = onComplete
        if (!send(VpnIpc.DRAIN, arg1 = ++drainRequestId)) finishDrain(acknowledged = false)
    }

    fun cancelDrain() {
        drainRequest = null
    }

    private fun finishDrain(acknowledged: Boolean) {
        val complete = drainRequest
        cancelDrain()
        complete?.invoke(acknowledged)
    }

    fun requestControllerSecret(onResult: (String?) -> Unit) {
        val id = ++secretRequestId
        secretRequest = onResult
        val version = controllerVersion
        if (version == null || !send(VpnIpc.COPY_CONTROLLER_SECRET, arg1 = version, arg2 = id)) {
            finishControllerSecretRequest(null)
        }
    }

    fun cancelControllerSecretRequest() {
        secretRequest = null
    }

    private fun finishControllerSecretRequest(value: String?) {
        val request = secretRequest
        cancelControllerSecretRequest()
        request?.invoke(value)
    }

    fun send(what: Int, data: Bundle = Bundle.EMPTY, arg1: Int = 0, arg2: Int = 0): Boolean {
        val target = remote ?: return false
        val message = Message.obtain(null, what, arg1, arg2).apply {
            replyTo = this@RunnerConnection.callback
            this.data = data
        }
        return try {
            target.send(message)
            true
        } catch (_: RemoteException) {
            false
        }
    }
}
