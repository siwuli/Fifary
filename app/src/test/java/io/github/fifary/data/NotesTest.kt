package io.github.fifary.data

import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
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

    @Test fun missingExternalStorageIsNotAnEmptyVault() {
        val path = NotesStore.save("", "", "保留", "还在")
        val external = File(tmp.root, "未挂载")
        assertThrows(IllegalStateException::class.java) { Vault.open(external) }
        assertFalse(external.exists())
        assertEquals("还在", NotesStore.byPath(path)?.body)
        assertThrows(IllegalStateException::class.java) { NotesStore.save("", "", "误写", "正文") }
        assertFalse(File(tmp.root, "误写.md").exists())
        assertNull(Vault.open(external, create = true))
        assertTrue(Vault.open(external, create = true)!!.isEmpty())
    }

    @Test fun fileAtVaultPathCannotBeTreatedAsAnEmptyDirectory() {
        val file = tmp.newFile("占用")
        assertThrows(IllegalStateException::class.java) { Vault.open(file, create = true) }
        assertTrue(file.isFile)
    }

    @Test fun protectFilesCreatedAfterOpeningVault() {
        val other = File(tmp.root, "外部.md").apply { writeText("来自电脑") }
        assertEquals("外部 2.md", NotesStore.save("", "", "外部", "手机"))
        assertEquals("来自电脑", other.readText())
    }

    @Test fun backgroundSelfCheckCompletesBeforeEnablingPrivateNotes() = runBlocking {
        PrivateVault.prepare()
        assertEquals(true, PrivateVault.verified)
        PrivateVault.prepare()
        assertFalse(PrivateVault.unlocked)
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

    @Test fun onlyPublishFolderChangesAfterSuccess() {
        assertFalse(NotesStore.createFolder(".."))
        assertFalse(NotesStore.createFolder("assets"))
        assertTrue(NotesStore.createFolder("空组"))
        val existing = File(tmp.root, "已存在").apply { mkdir() }
        assertFalse(NotesStore.renameFolder("空组", existing.name))
        assertTrue(NotesStore.folders().any { it.name == "空组" })
        assertTrue(NotesStore.renameFolder("空组", "新组"))
        NotesStore.deleteFolder("新组")
        assertFalse(File(tmp.root, "新组").exists())
        assertFalse(NotesStore.folders().any { it.name == "新组" })
    }

    @Test fun deletingVisibleGroupKeepsPrivateNotes() {
        val secret = Note("工作/私密.md", "密文", 1, 2, secret = true)
        Vault.save(secret)
        NotesStore.all.add(secret)
        val other = NotesStore.save("", "工作", "公开", "普通笔记")
        NotesStore.deleteFolder("工作")
        assertEquals(secret, NotesStore.byPath(secret.path))
        assertTrue(NotesStore.byPath(other)!!.deletedAt > 0)
    }

    @Test fun failedMoveAndPinLeaveListUnchanged() {
        val path = NotesStore.save("", "", "原名", "原文")
        val before = NotesStore.byPath(path)
        File(tmp.root, "工作").writeText("占用")
        assertThrows(IllegalStateException::class.java) { NotesStore.move(setOf(path), "工作") }
        assertEquals(before, NotesStore.byPath(path))
        val file = File(tmp.root, path)
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        assertThrows(java.io.IOException::class.java) { NotesStore.togglePin(setOf(path)) }
        assertEquals(before, NotesStore.byPath(path))
        assertThrows(IllegalStateException::class.java) { NotesStore.purge(setOf(path)) }
        assertEquals(before, NotesStore.byPath(path))
    }

    @Test fun resolveAttachmentsRelativeToSelectedVault() {
        val vault = tmp.newFolder("我的库")
        val image = File(vault, "assets/img.jpg").apply { parentFile!!.mkdir(); writeText("image") }
        assertEquals(image.canonicalFile, Attach.resolve(vault, "assets/img.jpg"))
        assertNull(Attach.resolve(vault, "attachments/img.jpg"))
        File(tmp.root, "other.jpg").writeText("other")
        assertNull(Attach.resolve(vault, "../other.jpg"))
    }

    @Test fun openingImportedNoteKeepsItsFilenameAndFormatting() {
        val text = "# 外部标题\r\n\r\n![说明](assets/a.jpg)\r\n"
        val file = File(tmp.root, "固定名称.md").apply { writeText(text) }
        NotesStore.all.addAll(Vault.open(tmp.root)!!)
        assertEquals(file.name, NotesStore.save(file.name, "", "外部标题", text))
        assertEquals(text, file.readText())
    }

    @Test fun privatePreviewInvalidatedWhenContentsChangeEvenWithSameTimestamp() {
        val key = Secret.newDataKey()
        runBlocking { PrivateVault.prepare() }
        PrivateVault.adopt(key)
        val first = Note("note.md", Secret.encrypt(key, "before"), 1, 2, secret = true)
        assertEquals("before", PrivateVault.plain(first))
        val next = first.copy(body = Secret.encrypt(key, "after"))
        assertEquals("after", PrivateVault.plain(next))
        PrivateVault.lock()
        assertEquals("", PrivateVault.plain(next))
    }
}
