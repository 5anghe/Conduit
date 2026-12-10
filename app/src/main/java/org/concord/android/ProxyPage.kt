package org.concord.android

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.Executors

/** Owns only the foreground proxy view and its manual tests. Profile writes run on VpnRunner's worker. */
internal class ProxyPage : Closeable {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var generation = 0L
    private var version = 0L
    private var mode: String? = null
    private var closed = false

    fun visibility(binder: IBinder, args: JSONObject): String? = synchronized(lock) {
        val token = args.optString("token")
        if (token.isBlank() || token.length > 128 || closed) return@synchronized "代理页面已关闭"
        val previous = view
        if (!args.optBoolean("visible")) {
            if (previous != null && previous.binder == binder && previous.token == token) releaseView()
        } else if (previous == null || previous.binder != binder || previous.token != token) {
            releaseView()
            val next = View(binder, token)
            try {
                binder.linkToDeath(next.death, 0)
            } catch (_: RemoteException) {
                return@synchronized "代理页面已关闭"
            }
            view = next
        }
        null
    }

    fun detach(binder: IBinder) = synchronized(lock) {
        if (view?.binder == binder) releaseView()
    }

    override fun close() = synchronized(lock) {
        closed = true
        releaseView()
    }

    fun invalidate() = synchronized(lock) {
        generation++
        view?.let(::releaseFeed)
    }

    fun epoch(nextMode: String, available: Boolean): Long? = synchronized(lock) {
        val next = nextMode.takeIf { available }
        if (mode != next) {
            invalidate()
            mode = next
        }
        generation.takeIf { available }
    }

    fun command(
        binder: IBinder, action: String, args: JSONObject, core: CoreRpc?, currentMode: String,
        syncSnapshot: (CoreRpc) -> Unit,
    ): JSONObject {
        core ?: throw ProfileException("请先连接 VPN")
        val owner = synchronized(lock) {
            val current = view
            if (current == null || current.binder != binder || current.token != args.optString("token")) {
                throw ProfileException("代理页面已关闭")
            }
            if (mode != currentMode || (action != "proxyPage" && args.optLong("epoch", -1) != generation)) {
                throw ProfileException("当前配置已切换，请重试")
            }
            current
        }
        val feed = ensureFeed(owner, core, currentMode)
        if (action == "proxyPage") return page(feed, args)
        val group = synchronized(lock) {
            requireCurrent(feed)
            feed.catalog.groups[args.optString("group")] ?: throw ProfileException("策略组已更新，请重试")
        }
        return when (action) {
            "proxyStates" -> states(feed, group, args)
            "proxySelect" -> {
                val proxy = args.getString("proxy")
                val automatic = group.kind in automaticKinds
                if ((!automatic && group.kind != "selector") || (proxy.isEmpty() && !automatic) ||
                    (proxy.isNotEmpty() && proxy !in group.memberNames)) {
                    throw ProfileException("该节点无法在此策略组中选定")
                }
                synchronized(lock) { requireCurrent(feed) }
                core.call("proxy.select", JSONObject().put("group", group.name).put("proxy", proxy))
                // Capture selections and their seq while the active profile is still on this worker.
                syncSnapshot(core)
                JSONObject()
            }
            "proxyTest" -> {
                val proxy = args.profileText("proxy")
                if (proxy != null && proxy !in group.memberNames) throw ProfileException("节点已更新，请重试")
                test(feed, group, proxy, args.optString("query"))
                JSONObject()
            }
            else -> error("Unknown proxy page command")
        }
    }

    private fun ensureFeed(owner: View, core: CoreRpc, currentMode: String): Feed {
        val feed = synchronized(lock) {
            if (view !== owner || mode != currentMode) throw ProfileException("代理页面已关闭")
            owner.feed?.let { if (!it.resync) return it }
            releaseFeed(owner)
            Feed(owner, core, currentMode).also { owner.feed = it }
        }
        try {
            if (currentMode == "direct") {
                synchronized(lock) { feed.version = ++version }
                return feed
            }
            // This read can answer the first page immediately. The watch's newer full snapshot
            // replaces it before any deltas, so changes between the read and subscribe aren't lost.
            updateCatalog(feed, core.call("proxy.groups"), full = true)
            synchronized(lock) { requireCurrent(feed) }
            var first = true
            val watch = core.watch("proxy.watch", JSONObject()) {
                updateCatalog(feed, it, full = first)
                first = false
            }
            synchronized(lock) {
                if (isCurrent(feed) && !feed.resync) feed.watch = watch else watch.close()
            }
            return feed
        } catch (failure: Exception) {
            synchronized(lock) { if (isCurrent(feed)) releaseFeed(owner) }
            throw failure
        }
    }

    private fun updateCatalog(feed: Feed, data: JSONObject, full: Boolean) = synchronized(lock) {
        if (!isCurrent(feed)) return@synchronized
        if (data.optBoolean("resync")) {
            feed.resync = true
            return@synchronized
        }
        if (full) {
            feed.delays.clear()
            feed.groups.clear()
            feed.nodes.clear()
        }
        data.optJSONArray("removed")?.texts()?.forEach {
            feed.delays.remove(it)
            feed.delays.values.forEach { delays -> delays.remove(it) }
            feed.groups.remove(it)
            feed.nodes.remove(it)
        }
        data.optJSONArray("order")?.let { feed.order = it.texts() }
        data.optJSONArray("groups")?.objects()?.forEach { info ->
            val group = Group(info)
            val old = feed.groups.put(group.name, group)
            if (old != null) {
                if (old.url != group.url || old.expected != group.expected || old.members != group.members || old.type != group.type) {
                    feed.delays.remove(group.name)
                }
                if (old.now != group.now || old.fixed != group.fixed) {
                    // A nested member's previous measurement may describe an old exit.
                    feed.delays.values.forEach { delays -> delays.remove(group.name) }
                }
            }
        }
        data.optJSONArray("nodes")?.objects()?.forEach { info ->
            feed.nodes[info.getString("name")] = Node(info.getString("type"), info.profileText("provider"))
        }
        feed.catalog = Catalog(feed.mode, feed.order, feed.groups, feed.nodes)
        feed.version = ++version
    }

    private fun page(feed: Feed, args: JSONObject): JSONObject = synchronized(lock) {
        requireCurrent(feed)
        val offset = args.getInt("offset")
        if (offset < 0) throw ProfileException("代理列表分页偏移无效")
        val expected = args.optLong("version", -1)
        val rows = JSONArray()
        val response = JSONObject().put("epoch", generation).put("version", feed.version)
            .put("nextOffset", JSONObject.NULL).put("rows", rows)
            .put("testing", feed.test != null).put("testVersion", feed.testVersion)
            .put("testGroup", feed.test?.group).put("testProxy", feed.test?.proxy)
            .put("finishedTests", feed.finishedTests)
            .put("testError", feed.testError)
        if (offset == 0 && expected == feed.version) return@synchronized response.put("unchanged", true)
        if (offset > 0 && expected != feed.version) return@synchronized response.put("reset", true)
        var chars = 0
        var index = offset
        while (rows.length() < PAGE_ROWS && index < feed.catalog.size) {
            val row = feed.catalog.row(index)
            val length = row.toString().length + 1
            if (length > PAGE_CHARS) throw ProfileException("策略组或节点名称超过代理列表的传输上限")
            if (chars + length > PAGE_CHARS) break
            rows.put(row)
            chars += length
            index++
        }
        if (index < feed.catalog.size) response.put("nextOffset", index)
        response
    }

    private fun states(feed: Feed, group: Group, args: JSONObject): JSONObject {
        val names = args.getJSONArray("names").texts()
        if (names.size > STATE_NAMES || names.any { it !in group.memberNames }) {
            throw ProfileException("节点已更新，请重试")
        }
        val entries = feed.core.call("proxy.states", JSONObject().put("names", JSONArray(names)))
            .getJSONArray("proxies")
        return synchronized(lock) {
            requireCurrent(feed)
            val rows = JSONArray()
            for (state in entries.objects()) {
                val name = state.getString("name")
                val history = if (group.url.isEmpty()) state.optJSONArray("history") else
                    state.optJSONArray("extra")?.objects()?.firstOrNull { it.optString("url") == group.url }
                        ?.optJSONArray("history")
                val record = history?.optJSONObject(history.length() - 1)
                val manual = feed.delays[group.name]?.get(name)
                val delay = if (manual != null && manual.time >= (record?.optLong("time") ?: 0L)) manual.value
                    else record?.getInt("delay")?.let { if (it == 0) -1 else it }
                rows.put(JSONObject().put("name", name).put("udp", state.getBoolean("udp")).put("delay", delay))
            }
            JSONObject().put("states", rows)
        }
    }

    private fun test(feed: Feed, group: Group, proxy: String?, query: String) = synchronized(lock) {
        requireCurrent(feed)
        if (feed.test != null) throw ProfileException("正在测速，请稍后重试")
        val terms = query.lowercase().split(searchWhitespace).filter(String::isNotEmpty)
        val targets = if (proxy != null) listOf(proxy) else group.members.filter { name ->
            terms.isEmpty() || feed.catalog.matches(name, terms)
        }
        if (targets.isEmpty()) throw ProfileException("当前策略组没有可测速的节点")
        feed.testError = null
        feed.testVersion++
        val run = TestRun(feed, group.name, proxy)
        feed.test = run
        val params = JSONObject().put("timeout", TEST_TIMEOUT)
        if (group.url.isNotEmpty()) params.put("url", group.url)
        group.expected?.takeIf(String::isNotEmpty)?.let { params.put("expected", it) }
        monitor(run)
        run.executor.execute {
            try {
                if (proxy != null) {
                    val result = feed.core.call("delay.test", params.put("proxy", proxy))
                    recordTest(run, group.name, result)
                    synchronized(lock) { finishTest(feed, run) }
                } else {
                    params.put("proxies", JSONArray(targets)).put("concurrency", 16)
                    val subscription = feed.core.watch("delay.run", params) { data ->
                        when {
                            data.optBoolean("resync") -> synchronized(lock) { finishTest(feed, run, "测速结果传输已中断") }
                            data.optString("type") == "done" -> synchronized(lock) { finishTest(feed, run) }
                            data.optString("type") == "result" -> recordTest(run, group.name, data)
                        }
                    }
                    synchronized(lock) {
                        if (feed.test === run) run.subscription = subscription else subscription.close()
                    }
                }
            } catch (_: Exception) {
                synchronized(lock) { finishTest(feed, run, "无法完成测速，请重试") }
            }
        }
    }

    private fun recordTest(run: TestRun, group: String, data: JSONObject) = synchronized(lock) {
        val feed = run.feed
        if (!isCurrent(feed) || feed.test !== run) return@synchronized
        val name = data.getString("name")
        feed.delays.getOrPut(group) { mutableMapOf() }[name] = Delay(System.currentTimeMillis(), data.getInt("value"))
        feed.testVersion++
        monitor(run)
    }

    private fun monitor(run: TestRun) {
        main.removeCallbacks(run.expired)
        // The pinned RPC has no stream-end notification when the engine stops before `done`.
        main.postDelayed(run.expired, TEST_TIMEOUT * 3L)
    }

    private fun finishTest(feed: Feed, run: TestRun, error: String? = null) = synchronized(lock) {
        if (feed.test !== run) return@synchronized
        feed.test = null
        feed.finishedTests++
        feed.testError = error
        feed.testVersion++
        main.removeCallbacks(run.expired)
        run.subscription?.close()
        run.executor.shutdownNow()
    }

    private fun isCurrent(feed: Feed) = view === feed.owner && view?.feed === feed

    private fun requireCurrent(feed: Feed) {
        if (!isCurrent(feed)) throw ProfileException("代理页面或当前配置已切换，请重试")
    }

    private fun releaseFeed(owner: View) {
        val feed = owner.feed ?: return
        owner.feed = null
        feed.test?.let { finishTest(feed, it) }
        feed.watch?.close()
    }

    private fun releaseView() {
        val previous = view ?: return
        view = null
        releaseFeed(previous)
        runCatching { previous.binder.unlinkToDeath(previous.death, 0) }
    }

    private inner class View(val binder: IBinder, val token: String) {
        var feed: Feed? = null
        val death = IBinder.DeathRecipient { synchronized(lock) { if (view === this) releaseView() } }
    }

    private class Feed(val owner: View, val core: CoreRpc, val mode: String) {
        var watch: Closeable? = null
        var resync = false
        var order = emptyList<String>()
        val groups = mutableMapOf<String, Group>()
        val nodes = mutableMapOf<String, Node>()
        var catalog = Catalog(mode, order, groups, nodes)
        var version = 0L
        var test: TestRun? = null
        var testVersion = 0L
        var finishedTests = 0L
        var testError: String? = null
        val delays = mutableMapOf<String, MutableMap<String, Delay>>()
    }

    private inner class TestRun(val feed: Feed, val group: String, val proxy: String?) {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "Concord manual proxy test") }
        val expired: Runnable = Runnable { finishTest(feed, this, "测速超时，请重试") }
        var subscription: Closeable? = null
    }

    private data class Delay(val time: Long, val value: Int)

    private data class Node(val type: String, val provider: String?)
    private class Group(private val info: JSONObject) {
        val name = info.getString("name")
        val type = info.getString("type")
        val kind = type.lowercase()
        val hidden = info.optBoolean("hidden")
        val url = info.optString("testUrl")
        val now = info.profileText("now")
        val fixed = info.profileText("fixed")
        val expected = info.profileText("expectedStatus")
        val members = info.optJSONArray("all")?.texts()?.distinct().orEmpty()
        val memberNames = members.toHashSet()

        fun row(topLevel: Boolean) = JSONObject().put("group", JSONObject()
            .put("name", name).put("type", type).put("hidden", hidden).put("topLevel", topLevel)
            .put("now", info.opt("now")).put("fixed", info.opt("fixed"))
            .put("icon", info.optString("icon").takeIf { it.length <= 4096 }.orEmpty()).put("testUrl", url).put("expectedStatus", expected))
    }

    private class Catalog(mode: String, order: List<String>, allGroups: Map<String, Group>, private val nodes: Map<String, Node>) {
        private val top = when (mode) {
            "global" -> order.filter { it in allGroups }
            "direct" -> emptyList()
            else -> order.filter { allGroups[it]?.hidden == false }
        }.toSet()
        val groups: Map<String, Group>
        private val sections: List<Section>
        val size: Int

        init {
            val reachable = linkedMapOf<String, Group>()
            val pending = ArrayDeque(top)
            while (pending.isNotEmpty()) {
                val group = allGroups[pending.removeFirst()] ?: continue
                if (reachable.putIfAbsent(group.name, group) == null) {
                    group.members.filterTo(pending) { it in allGroups }
                }
            }
            groups = reachable
            var offset = 0
            // Emit top-level groups in core order, followed by any hidden groups reached by nesting.
            sections = (top.mapNotNull(reachable::get) + reachable.values.filter { it.name !in top }).map { group ->
                Section(offset, group).also { offset += group.members.size + 1 }
            }
            size = offset
        }

        fun row(index: Int): JSONObject {
            val position = sections.binarySearchBy(index) { it.offset }
            if (position >= 0) {
                val group = sections[position].group
                return group.row(group.name in top)
            }
            val section = sections[-position - 2]
            val name = section.group.members[index - section.offset - 1]
            return JSONObject().put("member", JSONObject().put("group", section.group.name).put("name", name)
                .put("type", memberType(name)).put("provider", nodes[name]?.provider))
        }

        private fun memberType(name: String) = nodes[name]?.type ?: groups[name]?.type.orEmpty()

        fun matches(name: String, terms: List<String>): Boolean {
            val text = listOfNotNull(name, memberType(name), nodes[name]?.provider).joinToString("\n").lowercase()
            return terms.all { text.contains(it) }
        }
        private data class Section(val offset: Int, val group: Group)
    }

    companion object {
        val commands = setOf("proxyPage", "proxyStates", "proxySelect", "proxyTest")
        private val automaticKinds = setOf("urltest", "url-test", "fallback", "smart")
        private val searchWhitespace = Regex("[\\p{javaWhitespace}\\p{Z}\\uFEFF]+")
        private const val STATE_NAMES = 32
        private const val PAGE_ROWS = 192
        // Bundle's String is UTF-16. Keep each reply well below Binder's shared 1 MiB buffer.
        private const val PAGE_CHARS = 32 * 1024
        private const val TEST_TIMEOUT = 5_000
    }
}

private fun JSONArray.texts() = List(length()) { getString(it) }
private fun JSONArray.objects() = (0 until length()).asSequence().map(::getJSONObject)
