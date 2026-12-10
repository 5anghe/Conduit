package org.concord.android

import android.net.VpnService
import android.util.Log
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class CoreRpc(host: VpnService, private val onUnexpectedClose: () -> Unit = {}) : Closeable {
    private val lock = Any()
    private val replies = Executors.newSingleThreadExecutor { Thread(it, "Concord RPC replies") }
    private val listeners = Executors.newSingleThreadExecutor { Thread(it, "Concord RPC listeners") }
    private val pending = mutableMapOf<Long, Pending>()
    private val subscriptions = mutableMapOf<Long, Subscription>()
    private var nextId = 0L
    private var session = 0L

    init {
        try {
            synchronized(lock) { session = CoreRpcNative.openSession(this, host) }
        } catch (failure: Throwable) {
            replies.shutdown()
            listeners.shutdown()
            throw failure
        }
    }

    /** Waits for the core's reply on the caller's worker thread. */
    fun call(method: String, params: JSONObject = JSONObject()): JSONObject = exchange(method, params)

    /** Waits for stream setup. The listener runs on a separate thread and can call [call]. */
    fun watch(method: String, params: JSONObject, listener: (JSONObject) -> Unit): Closeable {
        val watch = Subscription(listener)
        // One credit lets the listener's consumption pace this subscription.
        val options = JSONObject(params.toString()).put("credit", 1)
        exchange(method, options, watch)
        return watch
    }

    /** Reads a stream's initial state and releases the subscription without granting event credit. */
    internal fun snapshot(method: String): JSONObject {
        val watch = Subscription { }
        try {
            return exchange(method, JSONObject().put("credit", 0), watch).getJSONObject("snapshot")
        } finally {
            watch.close()
        }
    }

    /** Takes ownership of a detached descriptor and returns the core's handle, or zero on failure. */
    fun adoptFd(fd: Int): Long {
        require(fd >= 0) { "Expected a detached file descriptor" }
        return synchronized(lock) { CoreRpcNative.adoptFd(fd, session != 0L) }
    }

    override fun close() = endSession(IOException("Concord RPC session is closed"))

    private fun exchange(method: String, params: JSONObject, watch: Subscription? = null): JSONObject {
        val request = Pending(watch)
        val id = synchronized(lock) {
            if (session == 0L) throw IOException("Concord RPC session is closed")
            val id = ++nextId
            watch?.requestId = id
            pending[id] = request
            try {
                if (!send(method, params, id)) throw IOException("Concord RPC session is gone")
            } catch (failure: Throwable) {
                pending.remove(id)
                throw failure
            }
            id
        }
        try {
            return request.await()
        } catch (interrupted: InterruptedException) {
            try {
                synchronized(lock) {
                    pending.remove(id)
                    watch?.let { subscriptions.remove(it.sub) }
                    cancel(id)
                }
            } finally {
                Thread.currentThread().interrupt()
            }
            throw IOException("Interrupted while waiting for $method", interrupted)
        }
    }

    private fun send(method: String, params: JSONObject, id: Long? = null): Boolean {
        val message = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        if (id != null) message.put("id", id)
        return CoreRpcNative.send(session, message.toString().toByteArray(Charsets.UTF_8))
    }

    private fun cancel(id: Long) {
        if (session != 0L) send("\$/cancel", JSONObject().put("id", id))
    }

    @Suppress("unused") // Called by JNI on a core thread.
    private fun receiveFrame(frame: ByteArray): Boolean = postReply {
        try {
            receive(JSONObject(frame.toString(Charsets.UTF_8)))
        } catch (failure: Exception) {
            endSession(IOException("Invalid Concord RPC frame", failure), unexpected = true)
        }
    }

    @Suppress("unused") // Runs when the core releases its session context.
    private fun sessionEnded() {
        postReply { endSession(IOException("Concord core ended the RPC session"), unexpected = true) }
    }

    private fun postReply(action: () -> Unit): Boolean = try {
        replies.execute { action() }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun receive(message: JSONObject) = synchronized(lock) {
        if (session == 0L) return
        check(message.getString("jsonrpc") == "2.0") { "Unexpected JSON-RPC version" }
        if (message.has("method")) {
            if (message.getString("method") == "\$/event") receiveEvent(message.getJSONObject("params"))
            return
        }

        val id = message.getLong("id")
        val request = pending[id] ?: return
        val result = if (message.has("error")) {
            Result.failure(CoreRpcException(message.getJSONObject("error")))
        } else {
            val value = message.getJSONObject("result")
            request.watch?.let { watch ->
                val snapshot = if (value.isNull("snapshot")) null else value.getJSONObject("snapshot")
                watch.sub = value.getLong("sub")
                subscriptions[watch.sub] = watch
                if (snapshot != null) watch.dispatch { watch.emit(snapshot) }
            }
            Result.success(value)
        }
        pending.remove(id)
        request.complete(result)
    }

    private fun receiveEvent(event: JSONObject) {
        val watch = subscriptions[event.getLong("sub")] ?: return
        if (event.optBoolean("resync")) {
            watch.dispatch {
                try {
                    watch.emit(JSONObject().put("resync", true))
                } finally {
                    synchronized(lock) { subscriptions.remove(watch.sub) }
                }
            }
            return
        }
        val data = event.getJSONArray("data")
        watch.dispatch {
            for (index in 0 until data.length()) {
                if (!watch.emit(data.getJSONObject(index))) return@dispatch
            }
            synchronized(lock) {
                if (watch.active()) send("\$/credit", JSONObject().put("sub", watch.sub).put("n", 1))
            }
        }
    }

    private fun endSession(failure: IOException, unexpected: Boolean = false) {
        val closing = synchronized(lock) {
            val current = session
            if (current == 0L) return
            session = 0L
            pending.values.forEach { it.complete(Result.failure(failure)) }
            pending.clear()
            subscriptions.clear()
            current
        }
        replies.shutdown()
        listeners.shutdown()
        try {
            CoreRpcNative.closeSession(closing)
        } finally {
            if (unexpected) onUnexpectedClose()
        }
    }

    private inner class Subscription(private val listener: (JSONObject) -> Unit) : Closeable {
        var requestId = 0L
        var sub = 0L

        fun active(): Boolean = subscriptions[sub] === this

        fun dispatch(action: () -> Unit) {
            listeners.execute {
                try {
                    action()
                } catch (failure: Exception) {
                    close()
                    Log.e("ConcordRpc", "Concord stream listener failed", failure)
                }
            }
        }

        fun emit(value: JSONObject): Boolean {
            if (!synchronized(lock) { active() }) return false
            listener(value)
            return true
        }

        override fun close() {
            synchronized(lock) {
                if (!active()) return
                subscriptions.remove(sub)
                cancel(requestId)
            }
        }
    }

    private class Pending(val watch: Subscription?) {
        private val done = CountDownLatch(1)
        private var reply: Result<JSONObject>? = null

        fun complete(result: Result<JSONObject>) {
            reply = result
            done.countDown()
        }

        fun await(): JSONObject {
            done.await()
            return checkNotNull(reply).getOrThrow()
        }
    }
}

class CoreRpcException(val error: JSONObject) : IOException(error.getString("message"))
