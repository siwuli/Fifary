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

    @Test fun interruptedSyncNeverOverwritesConcurrentEdits() {
        val file = tmp.newFile("local.md").apply { writeText("old") }
        val before = Dav.localVersion(file)
        assertThrows(IllegalStateException::class.java) {
            Dav.installDownload(file, before) { incoming ->
                incoming.writeText("from server")
                file.writeSafely { it.writeText("saved during download") }
            }
        }
        assertEquals("saved during download", file.readText())
        assertEquals(listOf(file), tmp.root.listFiles()!!.toList())
    }

    @Test fun newLocalFileDuringDownloadIsPreserved() {
        val file = File(tmp.root, "new.md")
        assertThrows(IllegalStateException::class.java) {
            Dav.installDownload(file, null) { incoming ->
                incoming.writeText("remote")
                file.writeText("new")
            }
        }
        assertEquals("new", file.readText())
        val version = Dav.installDownload(file, Dav.localVersion(file)) { it.writeText("accepted") }
        assertEquals(Dav.localVersion(file), version)
        file.writeText("edited after download")
        assertNotEquals(Dav.localVersion(file), version)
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

    @Test fun oneWaySyncNeverDeletesFromItsSource() {
        assertEquals(Dav.Action.SKIP, Dav.action(Dav.Mode.UPLOAD, false, null))
        assertEquals(Dav.Action.SKIP, Dav.action(Dav.Mode.DOWNLOAD, null, false))
        assertEquals(Dav.Action.SKIP, Dav.action(Dav.Mode.UPLOAD, false, true))
        assertEquals(Dav.Action.SKIP, Dav.action(Dav.Mode.DOWNLOAD, true, false))
        assertEquals(Dav.Action.DELETE_LOCAL, Dav.action(Dav.Mode.BOTH, false, null))
        assertEquals(Dav.Action.DELETE_REMOTE, Dav.action(Dav.Mode.BOTH, null, false))
        assertEquals(Dav.Action.COMPARE, Dav.action(Dav.Mode.BOTH, true, true))
        assertEquals(Dav.Action.DOWNLOAD, Dav.action(Dav.Mode.BOTH, null, true))
    }

    @Test fun upgradeReusesOnlyMatchingPairsFromLegacyIndex() {
        val mark = Dav.Mark(101, 42, 202, 42)
        val local = Dav.LocalVersion(101, 42, null)
        val remote = Dav.Item("url", 202, 42)
        assertTrue(mark.confirmedPair(local, remote))
        assertFalse(mark.confirmedPair(null, remote))
        assertFalse(mark.confirmedPair(local, null))
        assertFalse(mark.confirmedPair(local.copy(modified = 102), remote))
        assertFalse(mark.confirmedPair(local, remote.copy(time = 203)))
        assertFalse(mark.confirmedPair(local, remote.copy(size = 0)))
        assertFalse(mark.copy(rs = 41).confirmedPair(local, remote.copy(size = 41)))
        assertFalse(mark.copy(rm = 0).confirmedPair(local, remote.copy(time = 0)))
    }

    @Test fun interruptedRunRetainsConfirmedPairsAndUnprocessedMarks() {
        val old = Dav.Mark(77, 4, 99, 4)
        val saves = mutableListOf<Map<String, Dav.Mark>>()
        val progress = Dav.Checkpoint(mapOf("waiting" to old, "deleted" to old)) { saves.add(it) }
        val version = Dav.LocalVersion(101, 42, null)
        val item = Dav.Item("url", 202, 42)
        repeat(19) { progress.confirm("note$it", version, item) }
        assertEquals(1, saves.size)
        assertTrue("note15" in saves.first())
        assertFalse("note16" in saves.first())
        progress.confirm("deleted", null, item)
        progress.flush()
        assertEquals(2, saves.size)
        assertEquals(20, saves.last().size)
        assertEquals(old, saves.last()["waiting"])
        assertFalse("deleted" in saves.last())
        val resumed = Dav.Checkpoint(saves.last()) { fail("unchanged pairs must not be rewritten") }
        repeat(19) { resumed.confirm("note$it", version, item) }
        resumed.flush()
    }

    @Test fun isolateMarksByAccountAndVault() {
        val key = Dav.indexKey(root, "tester", tmp.root)
        assertNotEquals(key, Dav.indexKey(root, "other", tmp.root))
        assertNotEquals(key, Dav.indexKey(root, "tester", tmp.newFolder()))
    }
}
