package org.concord.android

import android.content.Context
import android.net.Uri
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal class ProfileStorage(private val context: Context) {
    val home = File(context.filesDir, "concord")
    private val host = File(context.filesDir, "concord-profiles")
    private val stateFile = File(host, "state.json")
    private val legacyStateFile = File(home, "android-profile.json")
    private val legacyResourceStatus = File(host, "resources.json")
    private val resourceStatuses = File(host, "resource-status")
    private val geoResourceStatus = File(host, "geo-resources.json")
    private val originals = File(host, "originals")
    private val nodeCaches = File(home, "android-subscriptions")
    private val working = File(home, "config.yaml")

    init {
        ensureDirectory(home)
        ensureDirectory(originals)
        ensureDirectory(nodeCaches)
    }

    fun read(): JSONObject? {
        try {
            if (stateFile.isFile) return JSONObject(stateFile.readText())
            if (!legacyStateFile.isFile) return null
            val state = JSONObject(legacyStateFile.readText())
            val previous = File(home, "android-profiles")
            val profiles = state.optJSONObject("profiles") ?: JSONObject().put(state.getString("id"), state)
            val files = profiles.keys().asSequence().map { id ->
                val profile = profiles.getJSONObject(id)
                val name = profile.getString("revision")
                val from = originalPath(previous, name)
                val cache = profile.profileText("nodeCache")
                if (!from.isFile || (cache != null && nodeCacheFile(cache) == null)) {
                    throw ProfileRecoveryException("旧版配置文件路径无效")
                }
                from to originalPath(originals, name)
            }.distinct().toList()
            for ((from, to) in files) {
                write(to) { output -> from.inputStream().use { it.copyTo(output) } }
                to.setLastModified(from.lastModified())
            }
            save(state)
            for ((from, _) in files) from.delete()
            legacyStateFile.delete()
            return state
        } catch (_: Exception) {
            throw ProfileRecoveryException("无法读取已保存的配置状态")
        }
    }

    fun save(state: JSONObject) {
        if (state.optJSONObject("profiles")?.length() == 0) {
            if (listOf(legacyStateFile, stateFile).any { it.exists() && !it.delete() }) {
                throw ProfileException("无法移除最后一份配置记录")
            }
        } else write(stateFile) { it.write(state.toString().toByteArray()) }
    }

    fun readResourceStatus(id: String?): JSONObject? = runCatching {
        val file = resourceStatusFile(id)
        if (file.isFile) JSONObject(file.readText()) else null
    }.getOrNull()

    fun saveResourceStatus(id: String?, state: JSONObject) {
        val file = resourceStatusFile(id)
        ensureDirectory(file.parentFile!!)
        write(file) { it.write(state.toString().toByteArray()) }
    }

    fun migrateResourceStatus() {
        if (!legacyResourceStatus.isFile) return
        runCatching {
            val state = JSONObject(legacyResourceStatus.readText())
            val (geo, providers) = state.optJSONArray("resources").resourceRows()
                .filter { ResourceKey.fromRow(it) != null }.partition { it.optString("kind") == "geo" }
            if (geo.isNotEmpty() && !geoResourceStatus.exists()) {
                saveResourceStatus(null, JSONObject().put("resources", JSONArray(geo)))
            }
            val revision = state.profileText("revision")
            if (revision != null && providers.isNotEmpty()) {
                val id = legacyResourceOwner(revision)
                if (id != null && !resourceStatusFile(id).exists()) {
                    saveResourceStatus(id, JSONObject().put("revision", revision).put("resources", JSONArray(providers)))
                }
            }
            legacyResourceStatus.delete()
        }
    }

    private fun resourceStatusFile(id: String?): File {
        if (id == null) return geoResourceStatus
        require(id.matches(Regex("[A-Za-z0-9_-]+")))
        return File(resourceStatuses, "$id.json")
    }

    private fun legacyResourceOwner(revision: String): String? {
        val state = read() ?: return null
        val records = state.optJSONObject("profiles")
        val profiles = if (records == null) sequenceOf(state) else records.keys().asSequence().map(records::getJSONObject)
        return profiles.filter { profile ->
            generateSequence(profile) { it.optJSONObject("lastGood") }.any { it.profileText("revision") == revision }
        }.singleOrNull()?.profileText("id")
    }

    fun stage(): File = File.createTempFile("candidate-", ".yaml", originals)

    fun original(revision: String): File = originalPath(originals, revision).also {
        if (!it.isFile) throw ProfileRecoveryException("找不到已保存的配置原文")
    }

    fun nodeCache(file: File): String = "${nodeCaches.name}/${file.nameWithoutExtension}.nodes"

    fun providerCache(path: String): File? = nodeCacheFile(path)?.takeIf(File::isFile)

    fun updatedAt(record: JSONObject): Long = maxOf(record.optLong("checkedAt"),
        record.profileText("revision")?.let { originalPath(originals, it).lastModified() } ?: 0L)

    fun isolatedProviderPath(id: String, path: String, url: String?, legacy: Boolean): String {
        val root = home.canonicalFile
        val supplied = File(path)
        val source = (if (supplied.isAbsolute) supplied else File(root, path)).canonicalFile
        val relative = source.relativeToOrNull(root)?.path?.replace(File.separatorChar, '/')
        if (relative.isNullOrEmpty() || relative == ".." || relative.startsWith("../") ||
            !id.matches(Regex("[A-Za-z0-9_-]+"))) throw ProfileException("配置资源路径无效")
        val partition = if (url == null) "files" else "http/${profileHash("SHA-256", url)}"
        val target = "android-profile-resources/$id/$partition/$relative"
        if (legacy && source.isFile) {
            seedLegacyResource(source, File(root, target))
            if (url != null) seedLegacyResource(File("${source.path}.subscription-info"), File(root, "$target.subscription-info"))
        }
        return target
    }

    private fun seedLegacyResource(source: File, target: File) {
        if (target.exists() || !source.isFile || source.canonicalFile != source.absoluteFile) return
        ensureDirectory(target.parentFile!!)
        write(target) { output -> source.inputStream().use { it.copyTo(output) } }
        target.setLastModified(source.lastModified())
    }

    fun discardResources(id: String) {
        if (id.matches(Regex("[A-Za-z0-9_-]+"))) {
            runCatching { File(home, "android-profile-resources/$id").deleteRecursively() }
            runCatching { resourceStatusFile(id).delete() }
        }
    }

    fun sync(file: File) {
        try {
            FileOutputStream(file, true).use { it.fd.sync() }
        } catch (_: IOException) {
            throw ProfileException("无法保存配置原文")
        }
    }

    fun activate(file: File, beforeReplace: (() -> Unit)? = null): File {
        write(working, beforeReplace) { output -> file.inputStream().use { it.copyTo(output) } }
        return working
    }

    fun clearWorking() {
        if (working.exists() && !working.delete()) throw IOException("无法移除工作配置")
    }

    fun readDocument(args: JSONObject, target: File) {
        try {
            val uri = documentUri(args)
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException()
            input.use { from -> target.outputStream().use { from.copyTo(it) } }
        } catch (_: Exception) {
            throw ProfileException("无法读取所选文件")
        }
    }

    fun writeDocument(args: JSONObject, text: String) {
        try {
            val uri = documentUri(args)
            val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
            output.use { it.write(text.toByteArray()) }
        } catch (_: Exception) {
            throw ProfileException("无法导出分应用名单")
        }
    }

    fun exportDocument(args: JSONObject, source: File) {
        try {
            val output = context.contentResolver.openOutputStream(documentUri(args), "wt") ?: throw IOException()
            output.use { to -> source.inputStream().use { it.copyTo(to) } }
        } catch (_: Exception) {
            throw ProfileException("无法导出配置原文")
        }
    }

    fun seedProvider(path: String, source: File) {
        val target = nodeCacheFile(path) ?: throw ProfileException("节点缓存路径无效")
        write(target) { output -> source.inputStream().use { it.copyTo(output) } }
    }

    fun discard(revision: String, providerPath: String?) {
        runCatching { originalPath(originals, revision).delete() }
        providerPath?.let { path ->
            runCatching {
                nodeCacheFile(path)?.let { cache ->
                    cache.delete()
                    File("${cache.path}.subscription-info").delete()
                }
            }
        }
    }

    private fun originalPath(directory: File, name: String): File {
        val file = File(directory, name)
        if (!name.matches(Regex("candidate-[A-Za-z0-9_-]+\\.yaml")) ||
            file.canonicalFile != File(directory.canonicalFile, name)) {
            throw ProfileRecoveryException("配置原文路径无效")
        }
        return file
    }

    private fun nodeCacheFile(path: String): File? {
        val file = File(home, path)
        val directory = file.parentFile ?: return null
        if (directory !in listOf(nodeCaches, File(home, "android-profiles")) ||
            !file.name.matches(Regex("candidate-[A-Za-z0-9_-]+\\.nodes")) ||
            file.canonicalFile != File(home.canonicalFile, "${directory.name}/${file.name}")) return null
        return file
    }

    private fun write(file: File, beforeRename: (() -> Unit)? = null, block: (FileOutputStream) -> Unit) {
        val temporary = File.createTempFile(".profile-", ".tmp", file.parentFile)
        try {
            FileOutputStream(temporary).use { output ->
                block(output)
                output.fd.sync()
            }
            beforeRename?.invoke()
            Os.rename(temporary.path, file.path)
        } catch (failure: ProfileException) {
            throw failure
        } catch (_: Exception) {
            throw ProfileException("无法保存配置到应用存储")
        } finally {
            temporary.delete()
        }
    }

    private fun ensureDirectory(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw ProfileException("无法访问配置存储目录")
    }

    private fun documentUri(args: JSONObject): Uri = Uri.parse(args.getString("uri")).also {
        require(it.scheme == "content")
    }
}

open class ProfileException(message: String) : IllegalStateException(message)
class ProfileRecoveryException(message: String) : ProfileException(message)

internal fun JSONObject.copyProfileJson(): JSONObject = JSONObject(toString())

internal fun JSONObject.profileText(key: String): String? = opt(key) as? String
