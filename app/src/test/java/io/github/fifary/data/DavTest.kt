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

    private val root = "https://example.org/files/Fifary/"
    private fun entry(name: String, folder: Boolean = false) = """
        <d:response><d:href>$name</d:href><d:propstat><d:prop>
        <d:resourcetype>${if (folder) "<d:collection/>" else ""}</d:resourcetype>
        <d:getcontentlength>42</d:getcontentlength></d:prop>
        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
    """

    private fun listing(body: String) = """<d:multistatus xmlns:d="DAV:">$body</d:multistatus>"""

    @Test fun parseNestedPathsAndXmlEntities() {
        val dir = root + "work/"
        val xml = listing(entry(dir, true) + entry("a+b%20%26%20c.md") + entry("A&amp;B"))
        val entries = parseDavListing(root, dir, xml)
        assertEquals(listOf("work/a+b & c.md", "work/A&B"), entries.map { it.relative })
        assertEquals(42L, entries.first().size)
    }

    @Test fun refuseIncompleteListingsBeforePropagatingDeletions() {
        for (body in listOf("", entry("a.md"), entry(root, true) + "<d:response/>",
            entry(root, true) + entry("https://other.invalid/files/Fifary/a.md"))) {
            assertThrows(IllegalStateException::class.java) { parseDavListing(root, root, listing(body)) }
        }
        assertTrue(parseDavListing(root, root, listing(entry(root, true))).isEmpty())
    }
}
