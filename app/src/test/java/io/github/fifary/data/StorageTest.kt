package io.github.fifary.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StorageTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun relocateChecksConflictsAndCopiesEmptyFolders() {
        val source = tmp.newFolder("source")
        val target = tmp.newFolder("target")
        File(source, "空分组").mkdir()
        File(source, "a.md").writeText("one")
        File(target, "a.md").writeText("two")
        assertThrows(IllegalStateException::class.java) { Storage.copyVault(source, target) }
        assertEquals("two", File(target, "a.md").readText())
        assertFalse(File(target, "空分组").exists())
        File(target, "a.md").delete()
        Storage.copyVault(source, target)
        Storage.copyVault(source, target)
        assertEquals("one", File(target, "a.md").readText())
        assertTrue(File(target, "空分组").isDirectory)
        assertEquals("one", File(source, "a.md").readText())
    }

    @Test fun cannotCopyVaultIntoItself() {
        val source = tmp.newFolder("source")
        val child = File(source, "child")
        assertThrows(IllegalArgumentException::class.java) { Storage.copyVault(source, child) }
        assertFalse(child.exists())
    }

    @Test fun truncatedBackupCannotOverwriteOriginal() {
        val vault = tmp.newFolder("vault")
        val note = File(vault, "a.md").apply { writeText("原件") }
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            zip.putNextEntry(ZipEntry("a.md"))
            zip.write("新内容".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("空目录/"))
            zip.closeEntry()
        }
        val bytes = data.toByteArray()
        assertThrows(java.io.IOException::class.java) {
            Storage.importInto(vault, tmp.root, bytes.copyOf(bytes.size - 30).inputStream())
        }
        assertEquals("原件", note.readText())
        assertEquals(1, Storage.importInto(vault, tmp.root, bytes.inputStream()))
        assertEquals("新内容", note.readText())
        assertTrue(File(vault, "空目录").isDirectory)
        assertEquals(listOf(vault), tmp.root.listFiles()!!.toList())
    }
}
