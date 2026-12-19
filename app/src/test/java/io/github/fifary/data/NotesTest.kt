package io.github.fifary.data

import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NotesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        NotesStore.all.clear()
        Vault.open(tmp.root)
        PrivateVault.lock()
    }

    @Test fun unnamedAttachmentsInDefaultFolderUseVisibleUniqueNames() {
        val body = "![](attachments/p.jpg)"
        val first = NotesStore.save("", NotesStore.DEFAULT, "", body)
        assertEquals("无标题.md", first)
        assertEquals("无标题 2.md", NotesStore.save("", "", "", body))
        assertEquals(first, NotesStore.save(first, "", "", body))
        assertEquals(2, Vault.open(tmp.root)!!.size)
    }

    @Test fun protectFilesCreatedAfterOpeningVault() {
        val other = File(tmp.root, "外部.md").apply { writeText("来自电脑") }
        assertEquals("外部 2.md", NotesStore.save("", "", "外部", "手机"))
        assertEquals("来自电脑", other.readText())
    }
}
