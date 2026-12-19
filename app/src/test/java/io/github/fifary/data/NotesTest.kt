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

    @Test fun neverWritePrivateDraftAsPlainTextWhenLocked() {
        assertThrows(IllegalStateException::class.java) {
            NotesStore.save("", NotesStore.PRIVATE, "草稿", "只应加密写入")
        }
        assertTrue(NotesStore.all.isEmpty())
        assertTrue(tmp.root.listFiles()!!.isEmpty())
    }

    @Test fun staleEditorCannotRecreateMissingNote() {
        assertThrows(IllegalStateException::class.java) {
            NotesStore.save("旧路径.md", "", "新标题", "正文")
        }
        assertTrue(tmp.root.listFiles()!!.isEmpty())
    }

    @Test fun interruptedWriteKeepsOldFile() {
        val file = File(tmp.root, "old.md").apply { writeText("原文") }
        assertThrows(IllegalStateException::class.java) {
            file.writeSafely {
                it.writeText("仅写一部分")
                error("磁盘已满")
            }
        }
        assertEquals("原文", file.readText())
        assertEquals(listOf(file), tmp.root.listFiles()!!.toList())
    }

    @Test fun failedNewNoteDoesNotAppearInMemory() {
        File(tmp.root, "位置").writeText("已存在")
        assertThrows(IllegalStateException::class.java) {
            NotesStore.save("", "位置", "标题", "内容")
        }
        assertTrue(NotesStore.all.isEmpty())
    }

    @Test fun renameCommitsContentBeforeRemovingOldFile() {
        val old = NotesStore.save("", "", "原名", "原文")
        val fresh = NotesStore.save(old, "", "新名", "新内容")
        assertFalse(File(tmp.root, old).exists())
        assertEquals("新名.md", fresh)
        assertEquals("新内容", Vault.open(tmp.root)!!.single().body)
        assertEquals(NotesStore.byPath(fresh), Vault.open(tmp.root)!!.single())
    }
}
