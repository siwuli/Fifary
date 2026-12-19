package io.github.fifary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultTest {
    @Test fun keepEmptyFencesAndForeignHeaders() {
        for (text in listOf("---\n---\n正文", "---\n\n---\n", "---\ntitle: x\n---\n", "---\ncreated\n---\n")) {
            assertEquals(text, Vault.parse("a.md", text, 1).body)
        }
        assertTrue(Vault.selfCheck())
    }

    @Test fun readWindowsHeaderWithoutRewritingBody() {
        val text = "---\r\ncreated: 23\r\npinned: true\r\n---\r\n一\r\n二\n"
        val note = Vault.parse("a.md", text, 1)
        assertEquals(23L, note.createdAt)
        assertTrue(note.pinned)
        assertEquals("一\r\n二\n", note.body)
    }
}
