package io.github.fifary.data

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

// 临时文件与目标同目录，完成前不截断或删除已有文件。
internal fun File.writeSafely(replace: Boolean = true, write: (File) -> Unit) {
    val parent = checkNotNull(parentFile)
    check(parent.isDirectory || parent.mkdirs()) { "无法创建目录" }
    val tmp = File.createTempFile(".fifary-", ".tmp", parent)
    try {
        write(tmp)
        if (replace) {
            Files.move(tmp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } else {
            Files.move(tmp.toPath(), toPath())
        }
    } finally {
        tmp.delete()
    }
}

internal fun File.sameContents(other: File): Boolean {
    if (length() != other.length()) return false
    inputStream().buffered().use { left ->
        other.inputStream().buffered().use { right ->
            val a = ByteArray(DEFAULT_BUFFER_SIZE)
            val b = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = left.read(a)
                if (count < 0) return right.read() < 0
                var pos = 0
                while (pos < count) {
                    val n = right.read(b, pos, count - pos)
                    if (n < 0) return false
                    pos += n
                }
                for (i in 0 until count) if (a[i] != b[i]) return false
            }
        }
    }
}
