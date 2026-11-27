package org.concord.android

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.VpnService
import android.os.Build
import java.io.IOException
import java.net.InetSocketAddress

internal class CoreRpcPlatform(private val host: VpnService) {
    fun protect(fd: Int): Boolean = host.protect(fd)

    fun resolveUid(protocol: Int, source: String, target: String): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        val connectivity = host.getSystemService(ConnectivityManager::class.java) ?: return -1
        return connectivity.getConnectionOwnerUid(protocol, endpoint(source), endpoint(target))
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun endpoint(address: String): InetSocketAddress {
        val split = address.lastIndexOf(':')
        val ip = address.substring(0, split).removeSurrounding("[", "]")
        return InetSocketAddress(InetAddresses.parseNumericAddress(ip), address.substring(split + 1).toInt())
    }

    fun resolvePackage(uid: Int): ByteArray? =
        host.packageManager.getPackagesForUid(uid)?.firstOrNull()?.toByteArray(Charsets.UTF_8)
}

internal object CoreRpcNative {
    private val hosts = linkedMapOf<Long, CoreRpcPlatform>()

    init {
        System.loadLibrary("concord")
        System.loadLibrary("concord_jni")
        start(CoreRpc::class.java, CoreRpcPlatform::class.java)
    }

    fun openSession(rpc: CoreRpc, host: VpnService): Long = synchronized(hosts) {
        val platform = CoreRpcPlatform(host)
        val session = open(rpc)
        if (session == 0L) throw IOException("Cannot open Concord RPC session")
        try {
            hosts[session] = platform
            setHost(platform)
        } catch (failure: Throwable) {
            hosts.remove(session)
            close(session)
            throw failure
        }
        session
    }

    fun closeSession(session: Long) {
        synchronized(hosts) {
            val active = hosts.keys.lastOrNull() == session
            hosts.remove(session)
            close(session)
            // A retiring service can overlap with its replacement in the same process.
            if (active) setHost(hosts.values.lastOrNull())
        }
    }

    private external fun start(rpc: Class<*>, platform: Class<*>)
    private external fun setHost(platform: CoreRpcPlatform?)
    private external fun open(rpc: CoreRpc): Long
    external fun send(session: Long, frame: ByteArray): Boolean
    private external fun close(session: Long)
    external fun adoptFd(fd: Int, open: Boolean): Long
}
