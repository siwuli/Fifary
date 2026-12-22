package io.github.fifary.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// 只认标准 WebDAV：PROPFIND 列目录 / PUT 上传 / GET 下载 / MKCOL 建目录 / DELETE 删文件。
// 冲突策略：谁的最后修改时间新听谁的，两边都改过又不一样就把旧的那份另存成「(冲突 时间)」，
// 不丢任何一边的内容。删除靠本地记的一份索引传播：上次同步时两边都有的文件，
// 这次只有一边没了、另一边没动，就是那一边删的 —— 跟着删，而不是又拉回来。
object Dav {

    enum class Mode { UPLOAD, DOWNLOAD, BOTH }
    internal enum class Action { UPLOAD, DOWNLOAD, DELETE_LOCAL, DELETE_REMOTE, COMPARE, KEEP, SKIP }

    // null 表示该端文件不存在。单向操作跳过反方向的变化，下一次仍以旧索引为准。
    internal fun action(mode: Mode, local: Boolean?, remote: Boolean?): Action {
        val direction = when {
            local == null && remote == null -> Action.KEEP
            local == null -> if (remote == false) Action.DELETE_REMOTE else Action.DOWNLOAD
            remote == null -> if (!local) Action.DELETE_LOCAL else Action.UPLOAD
            local && remote -> when (mode) {
                Mode.BOTH -> Action.COMPARE
                Mode.UPLOAD -> Action.UPLOAD
                Mode.DOWNLOAD -> Action.DOWNLOAD
            }
            local -> Action.UPLOAD
            remote -> Action.DOWNLOAD
            else -> Action.KEEP
        }
        return when (direction) {
            Action.UPLOAD, Action.DELETE_REMOTE -> if (mode == Mode.DOWNLOAD) Action.SKIP else direction
            Action.DOWNLOAD, Action.DELETE_LOCAL -> if (mode == Mode.UPLOAD) Action.SKIP else direction
            else -> direction
        }
    }

    internal fun indexKey(base: String, user: String, directory: File): String =
        listOf(base, user, directory.canonicalPath).joinToString("\u0000")

    var running by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    internal data class Progress(val stage: String, val number: Int = 0, val total: Int = 0)
    internal var progress by mutableStateOf<Progress?>(null)
        private set
    private var active: Endpoint? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val configured: Boolean
        get() = SettingsStore.davUrl.isNotBlank() && SettingsStore.davUser.isNotBlank()

    private class Endpoint(val base: String, val user: String, val authorization: String, val local: File) {
        @Volatile var cancelled = false
        @Volatile var request: Call? = null

        fun ensureRunning() = check(!cancelled) { "同步已取消" }
    }

    fun cancel() {
        val endpoint = active ?: return
        endpoint.cancelled = true
        endpoint.request?.cancel()
    }

    fun start(context: Context, mode: Mode) {
        if (running || !configured) return
        if (!NotesStore.loaded) {
            message = "笔记目录不可用，请检查存储权限后重试"
            return
        }
        val app = context.applicationContext
        val endpoint = Endpoint(base(), SettingsStore.davUser, basic(), Storage.root(app))
        active = endpoint
        running = true
        message = null
        progress = Progress("正在读取目录")
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching { endpoint.sync(app, mode) }
                }
                // 中途取消也可能已有下载落盘，刷新列表后再允许下一次同步。
                progress = Progress("正在刷新笔记")
                val (notes, folders) = withContext(Dispatchers.IO) {
                    Vault.readNotes(endpoint.local) to Vault.emptyFolderNames(endpoint.local)
                }
                if (NotesStore.loaded && Storage.root(app) == endpoint.local) {
                    NotesStore.replaceFromDisk(notes, folders)
                }
                message = result.getOrThrow()
            } catch (error: Exception) {
                message = if (endpoint.cancelled) "同步已取消" else "同步失败：${error.message ?: "网络错误"}"
            } finally {
                active = null
                progress = null
                running = false
            }
        }
    }

    // 回到前台时在后台线程执行同步
    fun auto(context: Context) {
        if (SettingsStore.davAuto && configured) start(context, Mode.BOTH)
    }

    internal data class Item(val url: String, val time: Long, val size: Long)

    // 上次同步完某一刻两边各是什么样。有它才能分辨「这边刚改了」和「那边删了」
    internal data class Mark(val lm: Long, val ls: Long, val rm: Long, val rs: Long) {
        // 1.2.8 的记录只有服务器地址。仅当两端都还在、时间和长度都与原记录
        // 一致时跳过重复传输。决不能用旧索引推断删除或哪一端需要被覆盖。
        fun confirmedPair(file: LocalVersion?, item: Item?): Boolean =
            file != null && item != null && lm > 0 && rm > 0 && ls > 0 && ls == rs &&
                file.modified == lm && file.size == ls && item.time == rm && item.size == rs

        fun localChanged(file: LocalVersion): Boolean = lm != file.modified || ls != file.size
        // 服务器不报 content-length 时 size 是 0，只比时间，不然每轮都被当成远端改过
        fun remoteChanged(item: Item): Boolean =
            rm != item.time || (rs > 0 && item.size > 0 && rs != item.size)
    }

    internal data class LocalVersion(val modified: Long, val size: Long, val fileKey: Any?)

    internal fun localVersion(file: File): LocalVersion? {
        val path = file.toPath()
        if (java.nio.file.Files.notExists(path)) return null
        val attributes = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
        check(attributes.isRegularFile) { "同步目标不是文件" }
        return LocalVersion(attributes.lastModifiedTime().toMillis(), attributes.size(), attributes.fileKey())
    }

    private fun requireVersion(file: File, expected: LocalVersion?) {
        check(localVersion(file) == expected) { "同步期间笔记有改动，请重试" }
    }

    // 网络请求期间，编辑器或外部应用可能已经保存了同名文件。
    internal fun installDownload(file: File, expected: LocalVersion?, write: (File) -> Unit): LocalVersion {
        lateinit var downloaded: LocalVersion
        file.writeSafely(replace = expected != null) { tmp ->
            write(tmp)
            downloaded = checkNotNull(localVersion(tmp))
            requireVersion(file, expected)
        }
        return downloaded
    }

    // 笔记和附件分开数：一个库里的图片往往比笔记多，混在一起报「上传 200 多个」会让人以为同步算错了
    private class Tally {
        private var upNotes = 0
        private var upFiles = 0
        private var downNotes = 0
        private var downFiles = 0
        private var goneNotes = 0
        private var goneFiles = 0

        fun up(rel: String) = if (rel.endsWith(".md", true)) upNotes++ else upFiles++
        fun down(rel: String) = if (rel.endsWith(".md", true)) downNotes++ else downFiles++
        fun gone(rel: String) = if (rel.endsWith(".md", true)) goneNotes++ else goneFiles++

        fun summary(): String = listOfNotNull(
            part("上传", upNotes, upFiles),
            part("下载", downNotes, downFiles),
            part("删除", goneNotes, goneFiles),
        ).joinToString(" · ").ifEmpty { "已是最新" }

        private fun part(verb: String, notes: Int, files: Int): String? = when {
            notes > 0 && files > 0 -> "$verb $notes 篇笔记和 $files 个附件"
            notes > 0 -> "$verb $notes 篇笔记"
            files > 0 -> "$verb $files 个附件"
            else -> null
        }
    }

    private fun Endpoint.sync(context: Context, mode: Mode): String {
        val tally = Tally()
        val key = indexKey(base, user, local)

        if (mode != Mode.DOWNLOAD) mkcol(base)
        val directories = mutableSetOf<String>()
        val remote = list(base, 0, directories)
        ensureRunning()
        progress = Progress("正在扫描本地文件")
        check(local.isDirectory && local.canRead()) { "本地笔记目录不可用" }
        val files = local.walkTopDown().onFail { _, error -> throw error }
            .filter { it.isFile && it.extension != "tmp" }
            .associateBy { it.relativeTo(local).invariantSeparatorsPath }

        val versions = files.mapValuesTo(HashMap()) { checkNotNull(localVersion(it.value)) }
        val marks = loadMarks(context, key, base, versions, remote)
        val uploaded = mutableSetOf<String>()
        val checkpoint = Checkpoint(marks) { saveMarks(context, key, it) }

        // 远端缺的目录先建出来，不然 PUT 到不存在的目录会 409
        if (mode != Mode.DOWNLOAD) files.keys.mapNotNull { it.substringBeforeLast('/', "").ifEmpty { null } }
            .flatMap { path ->
                val parts = path.split('/')
                parts.indices.map { i -> parts.take(i + 1).joinToString("/") }
            }
            .distinct()
            .filterNot { it in directories }
            .forEach { mkcol(base + encodePath(it) + "/") }

        try {
            val paths = files.keys + remote.keys + marks.keys
            for ((index, rel) in paths.withIndex()) {
                ensureRunning()
                val file = files[rel]
                val item = remote[rel]
                val mark = marks[rel]
                val before = versions[rel]
                val localChanged = before?.let { mark == null || mark.localChanged(it) }
                val remoteChanged = item?.let { mark == null || mark.remoteChanged(it) }
                val direction = action(mode, localChanged, remoteChanged)
                if (direction != Action.KEEP && direction != Action.SKIP) {
                    val stage = when (direction) {
                        Action.COMPARE -> "正在比对文件"
                        Action.DOWNLOAD -> "正在下载"
                        Action.UPLOAD -> "正在上传"
                        else -> "正在同步…"
                    }
                    progress = Progress(stage, index + 1, paths.size)
                }
                when (direction) {
                    Action.KEEP -> Unit
                    Action.SKIP -> continue
                    Action.UPLOAD -> {
                        requireVersion(checkNotNull(file), before)
                        put(base + encodePath(rel), file)
                        requireVersion(file, before)
                        uploaded.add(rel)
                        tally.up(rel)
                    }
                    Action.DOWNLOAD -> {
                        checkNotNull(item)
                        versions[rel] = get(item.url, file ?: File(local, rel), item.time, before)
                        tally.down(rel)
                    }
                    Action.DELETE_LOCAL -> {
                        requireVersion(checkNotNull(file), before)
                        check(file.delete()) { "本地文件删除失败" }
                        versions.remove(rel)
                        tally.gone(rel)
                    }
                    Action.DELETE_REMOTE -> {
                        requireVersion(File(local, rel), null)
                        remove(checkNotNull(item).url)
                        tally.gone(rel)
                    }
                    Action.COMPARE -> {
                        checkNotNull(file)
                        checkNotNull(item)
                        requireVersion(file, before)
                        val localNewer = checkNotNull(before).modified > item.time
                        val changed = resolveConflict(file, localNewer) { remoteCopy ->
                            get(item.url, remoteCopy, item.time, localVersion(remoteCopy))
                        }
                        if (changed) {
                            tally.down(rel)
                            if (localNewer) {
                                requireVersion(file, before)
                                put(base + encodePath(rel), file)
                                requireVersion(file, before)
                                uploaded.add(rel)
                                tally.up(rel)
                            } else {
                                versions[rel] = checkNotNull(localVersion(file))
                            }
                        }
                    }
                }
                // PUT 后的远端时间尚未核实，不能提前标记为完成。
                if (rel !in uploaded) checkpoint.confirm(rel, versions[rel], item)
            }
            if (uploaded.isNotEmpty()) {
                progress = Progress("正在核对上传结果")
                val after = list(base, 0)
                for (rel in uploaded) {
                    val item = checkNotNull(after[rel]) { "上传后未找到文件，请重试" }
                    checkpoint.confirm(rel, versions[rel], item)
                }
            }
        } finally {
            // 网络中断或用户取消时保留已核对的进度，未处理的记录保持原状。
            checkpoint.flush()
        }
        ensureRunning()
        return tally.summary()
    }

    internal class Checkpoint(initial: Map<String, Mark>, private val save: (Map<String, Mark>) -> Unit) {
        private val records = initial.toMutableMap()
        private var pending = 0

        fun confirm(path: String, version: LocalVersion?, item: Item?) {
            val next = if (version != null && item != null) {
                Mark(version.modified, version.size, item.time, item.size)
            } else null
            if (records[path] == next) return
            if (next == null) records.remove(path) else records[path] = next
            if (++pending >= 16) flush()
        }

        fun flush() {
            if (pending == 0) return
            save(records.toMap())
            pending = 0
        }
    }

    // ---- 同步索引：只存两边都有的文件，删掉的自然就不在了 ----

    private fun indexFile(context: Context) = File(context.filesDir, "sync-state.json")

    private fun loadMarks(
        context: Context, key: String, base: String,
        versions: Map<String, LocalVersion>, remote: Map<String, Item>,
    ): Map<String, Mark> {
        val file = indexFile(context)
        if (!file.exists()) return emptyMap()
        val root = JSONObject(file.readText())
        val scoped = root.optJSONObject(key)
        if (scoped == null && root.keys().asSequence().any { it.startsWith(base + "\u0000") }) {
            return emptyMap()
        }
        val one = scoped ?: root.optJSONObject(base) ?: return emptyMap()
        val marks = HashMap<String, Mark>()
        for (rel in one.keys()) {
            val a = one.optJSONArray(rel) ?: continue
            if (a.length() != 4) continue
            val mark = Mark(a.getLong(0), a.getLong(1), a.getLong(2), a.getLong(3))
            if (scoped != null || mark.confirmedPair(versions[rel], remote[rel])) {
                marks[rel] = mark
            }
        }
        // 全部匹配时本轮没有传输，也要完成索引迁移。
        if (scoped == null && marks.isNotEmpty()) saveMarks(context, key, marks)
        return marks
    }

    private fun saveMarks(context: Context, key: String, fresh: Map<String, Mark>) {
        val file = indexFile(context)
        val root = if (file.exists()) JSONObject(file.readText()) else JSONObject()
        val one = JSONObject()
        fresh.forEach { (rel, m) -> one.put(rel, JSONArray().put(m.lm).put(m.ls).put(m.rm).put(m.rs)) }
        root.put(key, one)
        file.writeSafely { it.writeText(root.toString()) }
    }

    // 冲突不覆盖：另存一份「名字 (冲突 时间)」放同一个目录，下一轮它会自己传上去
    internal fun resolveConflict(file: File, localNewer: Boolean, fetch: (File) -> Unit): Boolean {
        val before = checkNotNull(localVersion(file))
        val incoming = File.createTempFile(".fifary-remote-", ".tmp", file.parentFile)
        try {
            fetch(incoming)
            requireVersion(file, before)
            if (file.sameContents(incoming)) return false
            val stamp = SimpleDateFormat("yyyy-MM-dd HHmmss", Locale.US).format(Date())
            val ext = if (file.extension.isEmpty()) "" else ".${file.extension}"
            var n = 1
            var conflict: File
            do {
                val suffix = if (n == 1) "" else " $n"
                conflict = File(file.parentFile, "${file.nameWithoutExtension} (冲突 $stamp)$suffix$ext")
                n++
            } while (conflict.exists())

            if (localNewer) {
                java.nio.file.Files.move(incoming.toPath(), conflict.toPath())
            } else {
                conflict.writeSafely(replace = false) { tmp -> file.inputStream().use { src -> tmp.outputStream().use { src.copyTo(it) } } }
                java.nio.file.Files.move(incoming.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
            return true
        } finally {
            incoming.delete()
        }
    }

    // ---- WebDAV ----

    // 用户填的地址只当父目录，真正读写的永远是它下面的 Fifary/：
    // 直接把根目录当同步目录，会和用户 WebDAV 里已有的文件混在一起
    private fun base(): String {
        val url = SettingsStore.davUrl.trim().trimEnd('/')
        if (url.endsWith("/$DIR", true)) return "$url/"
        return "$url/$DIR/"
    }

    private const val DIR = "Fifary"

    private fun basic(): String {
        val raw = "${SettingsStore.davUser}:${SettingsStore.davPass}"
        return "Basic " + android.util.Base64.encodeToString(raw.toByteArray(), android.util.Base64.NO_WRAP)
    }

    private fun Endpoint.mkcol(url: String) {
        call(url, "MKCOL", null).use { response ->
            // 目录已存在时 WebDAV 通常返回 405。部分服务拒绝 MKCOL 但支持已有目录。
            if (response.code == 401) error("创建目录失败 HTTP 401")
        }
    }

    private fun Endpoint.call(url: String, method: String, body: RequestBody?, depth: Int? = null): Response {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .header("User-Agent", "Fifary")
            .apply { if (depth != null) header("Depth", depth.toString()) }
            .method(method, body)
            .build()
        val call = client.newCall(request)
        this.request = call
        ensureRunning()
        return call.execute()
    }

    // 列表不完整时不能把缺少的条目当作删除。先完整读取一层，再递归子目录。
    private fun Endpoint.list(
        dirUrl: String, depth: Int, directories: MutableSet<String> = mutableSetOf(),
    ): Map<String, Item> {
        check(depth <= 64) { "同步目录层级过深" }
        val entries = call(dirUrl, "PROPFIND", XmlBody.toRequestBody(Xml), 1).use { response ->
            check(response.code == 207) { "列目录失败 HTTP ${response.code}" }
            parseDavListing(base, dirUrl, response.body?.string().orEmpty())
        }
        val result = LinkedHashMap<String, Item>()
        for (entry in entries) {
            if (entry.directory) {
                check(directories.add(entry.relative)) { "WebDAV 返回重复目录" }
                result.putAll(list(entry.url.trimEnd('/') + "/", depth + 1, directories))
            } else {
                result[entry.relative] = Item(entry.url, time(entry.modified), entry.size)
            }
        }
        return result
    }

    private fun Endpoint.put(url: String, file: File) {
        call(url, "PUT", file.asRequestBody(Octet)).use { response ->
            if (!response.isSuccessful) error("上传失败 HTTP ${response.code}")
        }
    }

    // 下完把 mtime 对齐成远端那份的修改时间。
    private fun Endpoint.get(url: String, file: File, stamp: Long, expected: LocalVersion?): LocalVersion =
        call(url, "GET", null).use { response ->
            if (response.code != 200) error("下载失败 HTTP ${response.code}")
            val body = response.body ?: error("下载失败：没有内容")
            installDownload(file, expected) { tmp ->
                body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (stamp > 0L) tmp.setLastModified(stamp)
            }
        }

    private fun Endpoint.remove(url: String) {
        call(url, "DELETE", null).use { response ->
            // 404 = 已经没了，目的达到
            if (!response.isSuccessful && response.code != 404) error("删除失败 HTTP ${response.code}")
        }
    }

    private fun encodePath(path: String): String = path.split('/').joinToString("/") {
        URLEncoder.encode(it, "UTF-8").replace("+", "%20")
    }

    private fun time(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        return runCatching { format.parse(text)?.time ?: 0L }.getOrDefault(0L)
    }

    private const val XmlBody =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
            "<d:getlastmodified/><d:getcontentlength/><d:resourcetype/>" +
            "</d:prop></d:propfind>"

    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .build()
    }

    private val Xml = "application/xml; charset=utf-8".toMediaType()
    private val Octet = "application/octet-stream".toMediaType()
}
