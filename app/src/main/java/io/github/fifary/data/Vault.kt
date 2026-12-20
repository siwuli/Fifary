package io.github.fifary.data

import android.content.Context
import java.io.File

// vault 目录里的 .md 就是全部数据：目录 = 分组，文件头的 front matter 记元数据。
// 整个目录拷走就是一次完整备份，放回来就能用，不需要数据库。
object Vault {

    private const val FENCE = "---"
    private const val CREATED = "created"
    private const val UPDATED = "updated"
    private const val PINNED = "pinned"
    private const val DELETED = "deleted"
    private const val SECRET = "secret"
    private val KEYS = setOf(CREATED, UPDATED, PINNED, DELETED, SECRET)

    private var root: File? = null

    // 只有首次初始化内部目录时才创建示例。外部目录消失可能只是存储未挂载。
    fun open(context: Context): List<Note>? =
        open(Storage.root(context), create = SettingsStore.vaultPath.isEmpty())

    internal fun open(dir: File, create: Boolean = false): List<Note>? {
        root = null
        val notes = if (create && !dir.exists() && dir.mkdirs()) null else readNotes(dir)
        root = dir
        return notes
    }

    internal fun readNotes(dir: File): List<Note> {
        check(dir.isDirectory && dir.canRead()) { "笔记目录不可用" }
        return dir.walkTopDown().onFail { _, error -> throw error }
            .filter { it.isFile && it.extension == "md" }
            .map { parse(it.relativeTo(dir).invariantSeparatorsPath, it.readText(), it.lastModified()) }
            .toList()
    }

    internal fun exists(path: String): Boolean = fileFor(path)?.exists() == true

    fun save(note: Note) = saveAs(note, note.path)

    fun saveAs(note: Note, oldPath: String) {
        val file = checkNotNull(fileFor(note.path))
        val old = if (oldPath.isNotEmpty() && oldPath != note.path) {
            checkNotNull(fileFor(oldPath)).also { check(it.isFile) { "原笔记已移动" } }
        } else null
        file.writeSafely(replace = oldPath == note.path) { it.writeText(encode(note)) }
        if (old != null && !old.delete()) {
            file.delete()
            error("无法移除旧文件，改名失败")
        }
    }

    fun remove(path: String) {
        val file = checkNotNull(fileFor(path))
        check(!file.exists() || (file.isFile && file.delete())) { "笔记删除失败" }
    }

    fun move(from: String, to: String) {
        if (from == to) return
        val dst = checkNotNull(fileFor(to))
        val parent = checkNotNull(dst.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        java.nio.file.Files.move(checkNotNull(fileFor(from)).toPath(), dst.toPath())
    }

    fun makeFolder(name: String): Boolean = fileFor(name)?.mkdir() == true

    fun renameFolder(from: String, to: String): Boolean {
        val src = fileFor(from) ?: return false
        val dst = fileFor(to) ?: return false
        if (!src.isDirectory || dst.exists()) return false
        return src.renameTo(dst)
    }

    fun removeEmptyFolder(name: String): Boolean {
        val folder = fileFor(name) ?: return false
        return folder.isDirectory && folder.listFiles()?.isEmpty() == true && folder.delete()
    }

    // 盘上真空着的目录：用户建了分组但还没写笔记。附件目录不是分组
    fun emptyFolderNames(dir: File? = root): List<String> = dir?.listFiles()
        ?.filter {
            it.isDirectory && !it.name.startsWith(".") && it.name != Attach.DIR && it.name != "assets" &&
                it.listFiles()?.isEmpty() == true
        }
        ?.map { it.name }
        .orEmpty()

    private fun fileFor(path: String): File? {
        val dir = root ?: return null
        // 只挡真正会跳出 vault 的路径：标题里带「..」（比如「第1..3章」）得能存
        if (path.isEmpty() || path.startsWith("/") || path.split('/').any { it == ".." }) return null
        return File(dir, path)
    }

    private fun encode(note: Note): String = buildString {
        append(FENCE).append('\n')
        append(CREATED).append(": ").append(note.createdAt).append('\n')
        append(UPDATED).append(": ").append(note.updatedAt).append('\n')
        if (note.pinned) append(PINNED).append(": true\n")
        if (note.secret) append(SECRET).append(": true\n")
        if (note.deletedAt > 0L) append(DELETED).append(": ").append(note.deletedAt).append('\n')
        append(FENCE).append('\n')
        append(note.body)
    }

    internal fun parse(path: String, text: String, modified: Long): Note {
        val head = frontMatter(text)
        val values = head?.first.orEmpty()
            .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        return Note(
            path = path,
            body = if (head == null) text else text.substring(head.second),
            createdAt = values[CREATED]?.toLongOrNull() ?: modified,
            updatedAt = values[UPDATED]?.toLongOrNull() ?: modified,
            pinned = values[PINNED] == "true",
            secret = values[SECRET] == "true",
            deletedAt = values[DELETED]?.toLongOrNull() ?: 0L,
        )
    }

    // 只认我们写的那几个键：出现别的行就整篇当正文，
    // 免得把笔记开头自己写的 --- 分割线当成文件头吃掉
    private fun frontMatter(text: String): Pair<List<String>, Int>? {
        val start = when {
            text.startsWith("$FENCE\n") -> FENCE.length + 1
            text.startsWith("$FENCE\r\n") -> FENCE.length + 2
            else -> return null
        }
        val lines = mutableListOf<String>()
        var pos = start
        while (pos < text.length) {
            val end = text.indexOf('\n', pos)
            if (end < 0) return null
            val line = text.substring(pos, end).removeSuffix("\r")
            if (line == FENCE) return if (lines.isEmpty()) null else lines to end + 1
            if (line.isNotBlank()) {
                if (':' !in line || line.substringBefore(':').trim() !in KEYS) return null
                lines.add(line)
            }
            pos = end + 1
        }
        return null
    }

    // 自检：写进去的必须原样读回来。正文自带 --- 和别的 App 的 md 是最容易踩的两处
    fun selfCheck(): Boolean {
        val note = Note(
            path = "检查/回环.md",
            body = "---\n不是文件头\n---\n正文",
            createdAt = 1L,
            updatedAt = 2L,
            pinned = true,
            secret = true,
            deletedAt = 3L,
        )
        if (parse(note.path, encode(note), 0L) != note) return false
        val foreign = "---\ntitle: hi\n---\n正文"
        return parse("别人的.md", foreign, 0L).body == foreign
    }
}
