package io.github.fifary.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DavTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun sameLengthDifferentTextKeepsBothVersions() {
        val file = File(tmp.root, "工作.md").apply { writeText("本地") }
        assertTrue(Dav.resolveConflict(file, true) { it.writeText("远端") })
        assertEquals("本地", file.readText())
        assertTrue(Dav.resolveConflict(file, false) { it.writeText("新版") })
        assertEquals("新版", file.readText())
        assertEquals(setOf("本地", "远端", "新版"), tmp.root.listFiles()!!.map { it.readText() }.toSet())
    }

    @Test fun identicalContentAndInterruptedDownloadsPreserveOriginal() {
        val body = "abc".repeat(10000)
        val file = File(tmp.root, "work.md").apply { writeText(body) }
        assertFalse(Dav.resolveConflict(file, false) { it.writeText(body) })
        assertThrows(IllegalStateException::class.java) {
            Dav.resolveConflict(file, false) { it.writeText("部分内容"); error("中断") }
        }
        assertEquals(listOf(file), tmp.root.listFiles()!!.toList())
        assertEquals(body, file.readText())
    }
}
