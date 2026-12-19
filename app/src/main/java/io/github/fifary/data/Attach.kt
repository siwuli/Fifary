package io.github.fifary.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

// 图片和录音跟笔记放在同一个 vault 里，目录拷走时附件跟着走
object Attach {

    const val DIR = "attachments"

    // 从 Obsidian 之类搬过来的库本来就用 assets/ 存图片，跟着它走，不然同一个库里图片分两处
    fun dirName(context: Context): String =
        if (File(Storage.root(context), ASSETS).isDirectory) ASSETS else DIR

    private fun dir(context: Context): File =
        File(Storage.root(context), dirName(context)).apply { mkdirs() }

    internal fun resolve(root: File, relative: String): File? {
        val base = root.canonicalFile
        val target = File(base, relative).canonicalFile
        return target.takeIf { it.toPath().startsWith(base.toPath()) && it.isFile }
    }

    private fun shared(context: Context): File = File(context.cacheDir, "shared").apply { mkdirs() }

    fun copy(context: Context, uri: Uri): String? = runCatching {
        val type = context.contentResolver.getType(uri)
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "bin"
        val target = File(dir(context), "img_${System.currentTimeMillis()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.writeSafely(replace = false) { tmp -> tmp.outputStream().use { input.copyTo(it) } }
        } ?: return null
        "${dirName(context)}/${target.name}"
    }.getOrNull()

    // 自定义目录不属于 FileProvider 的静态映射，按需分享缓存副本。
    fun open(context: Context, relative: String) {
        runCatching {
            val file = resolve(Storage.root(context), relative) ?: return
            val authority = "${context.packageName}.file"
            val uri = try {
                FileProvider.getUriForFile(context, authority, file)
            } catch (_: IllegalArgumentException) {
                val cached = File.createTempFile("attachment-", ".${file.extension}", shared(context))
                file.inputStream().use { src -> cached.outputStream().use { src.copyTo(it) } }
                FileProvider.getUriForFile(context, authority, cached, file.name)
            }
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun newAudio(context: Context): File = File(dir(context), "rec_${System.currentTimeMillis()}.m4a")

    fun newImage(context: Context): File = File.createTempFile("img_", ".jpg", shared(context))

    fun savePhoto(context: Context, photo: File): String {
        check(photo.length() > 0)
        val target = File(dir(context), photo.name)
        target.writeSafely(replace = false) { tmp ->
            photo.inputStream().use { src -> tmp.outputStream().use { src.copyTo(it) } }
        }
        return target.relativeTo(Storage.root(context)).invariantSeparatorsPath
    }

    private const val ASSETS = "assets"
}
