package io.github.fifary.data

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipOutputStream

// vault 就是一个普通目录：换位置 = 把整棵树拷过去再改一个路径，不是数据库迁移
object Storage {

    const val INTERNAL = ""

    fun internalRoot(context: Context): File = File(context.filesDir, "vault")

    fun externalRoot(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "vault")

    fun root(context: Context): File =
        SettingsStore.vaultPath.takeIf { it.isNotEmpty() }?.let(::File) ?: internalRoot(context)

    // 自定义到 /sdcard 之类的地方要「所有文件访问权限」；应用自己的目录不用
    fun hasAllFiles(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    fun label(context: Context): String = when (root(context).absolutePath) {
        internalRoot(context).absolutePath -> "内部存储"
        externalRoot(context).absolutePath -> "应用外部目录"
        else -> "自定义目录"
    }

    // 先检查整棵目录树，切换位置不能覆盖同名的其他笔记。
    internal fun copyVault(source: File, destination: File) {
        val from = source.canonicalFile
        val target = destination.canonicalFile
        if (from == target) return
        require(from.isDirectory && !target.toPath().startsWith(from.toPath()) &&
            !from.toPath().startsWith(target.toPath())) { "笔记库目录不能相互包含" }
        val tree = from.walkTopDown().onFail { _, error -> throw error }.map { file ->
            val dst = File(target, file.relativeTo(from).path)
            check(dst.canonicalFile.toPath().startsWith(target.toPath()))
            if (dst.exists()) {
                check(if (file.isDirectory) dst.isDirectory else dst.isFile && file.sameContents(dst)) {
                    "目标已有不同内容的同名文件"
                }
            }
            file to dst
        }.toList()
        for ((file, dst) in tree) {
            if (file.isDirectory) {
                check(dst.isDirectory || dst.mkdirs())
            } else if (!dst.exists()) {
                dst.writeSafely(replace = false) { tmp ->
                    file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    check(file.sameContents(tmp))
                    tmp.setLastModified(file.lastModified())
                }
            }
        }
    }

    fun relocate(context: Context, target: File): Boolean = runCatching {
        copyVault(root(context), target)
        SettingsStore.updateVaultPath(
            if (target.canonicalFile == internalRoot(context).canonicalFile) INTERNAL else target.absolutePath
        )
        true
    }.getOrDefault(false)

    fun notes(context: Context): Int = root(context).walkTopDown().count { it.isFile && it.extension == "md" }

    fun attachments(context: Context): Int =
        File(root(context), Attach.dirName(context)).listFiles()?.count { it.isFile } ?: 0

    fun bytes(context: Context): Long =
        root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // 导出：整棵树打成 zip，附件和空分组都在里面
    fun export(context: Context, out: OutputStream): Int {
        val root = root(context)
        var count = 0
        ZipOutputStream(out.buffered()).use { zip ->
            root.walkTopDown().forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                if (rel.isEmpty()) return@forEach
                if (file.isDirectory) {
                    zip.putNextEntry(ZipEntry("$rel/"))
                    zip.closeEntry()
                } else if (file.isFile) {
                    zip.putNextEntry(ZipEntry(rel))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    count++
                }
            }
        }
        return count
    }

    // 检查整个归档后才覆盖同名笔记。临时文件放在私有缓存，避免同步到远端。
    fun import(context: Context, input: InputStream): Int = importInto(root(context), context.cacheDir, input)

    internal fun importInto(root: File, cache: File, input: InputStream): Int {
        val zipFile = File.createTempFile("fifary-", ".zip", cache)
        val pending = linkedMapOf<File, File?>()
        val base = root.canonicalFile
        try {
            zipFile.outputStream().use { input.copyTo(it) }
            ZipFile(zipFile).use { zip ->
                for (entry in zip.entries()) {
                    val name = entry.name.trimEnd('/')
                    require(name.isNotEmpty() && !name.startsWith("/") && '\\' !in name &&
                        name.split('/').none { it == ".." || it == "." || it.isEmpty() })
                    val target = File(base, name).canonicalFile
                    require(target != base && target.toPath().startsWith(base.toPath()) && target !in pending)
                    require(!target.exists() || entry.isDirectory == target.isDirectory)
                    if (entry.isDirectory) {
                        pending[target] = null
                    } else {
                        val tmp = File.createTempFile("fifary-", ".tmp", cache)
                        pending[target] = tmp
                        val crc = CRC32()
                        CheckedInputStream(zip.getInputStream(entry), crc).use { src ->
                            tmp.outputStream().use { src.copyTo(it) }
                        }
                        check(tmp.length() == entry.size && crc.value == entry.crc) { "备份文件不完整" }
                    }
                }
            }
            for ((target, staged) in pending) {
                if (staged == null) {
                    check(target.isDirectory || target.mkdirs())
                } else {
                    target.writeSafely { tmp ->
                        staged.inputStream().use { src -> tmp.outputStream().use { src.copyTo(it) } }
                    }
                }
            }
            return pending.values.count { it != null }
        } finally {
            pending.values.forEach { it?.delete() }
            zipFile.delete()
        }
    }
}
