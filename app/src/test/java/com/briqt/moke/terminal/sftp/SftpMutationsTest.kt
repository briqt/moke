package com.briqt.moke.terminal.sftp

import org.junit.Assert.assertEquals
import org.junit.Test

class SftpMutationsTest {
    @Test
    fun `rename validation handles unchanged invalid and valid names`() {
        assertEquals(RenameValidation.NoOp, validateEntryRename("nginx.conf", "nginx.conf"))
        assertEquals(RenameValidation.NoOp, validateEntryRename("nginx.conf", "  nginx.conf  "))

        for (bad in listOf("", "   ", ".", "..", "a/b", "/root", "a\nb", "a\rb", "a\u0000b")) {
            assertEquals("Expected Invalid for '$bad'", RenameValidation.Invalid, validateEntryRename("old.txt", bad))
        }

        assertEquals(RenameValidation.Valid("new.conf"), validateEntryRename("old.conf", " new.conf "))
        assertEquals(RenameValidation.Valid(".env.production"), validateEntryRename(".env", ".env.production"))
        assertEquals(RenameValidation.Valid("配置 备份.yaml"), validateEntryRename("a.yaml", "配置 备份.yaml"))
    }
}
