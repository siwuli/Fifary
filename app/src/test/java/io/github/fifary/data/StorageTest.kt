package io.github.fifary.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
}
