package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpStatTest {
    @Test fun `only the upstream missing result is translated to absence`() {
        assertNull(readSftpStat("missing", lstat = { throw SftpStatusException(SftpStatus.NO_SUCH_FILE) }) { error("unexpected stat") })
        var requested = ""
        val present = readSftpStat("present", lstat = { requested = it; SftpAttributes() }) { error("unexpected stat") }
        assertEquals("present", requested)
        assertNotNull(present)
    }

    @Test fun missingSftpPathRecognizesNativeNoSuchFileAcrossCauses() {
        assertTrue(isMissingSftpPath(SftpStatusException(SftpStatus.NO_SUCH_FILE)))
        assertTrue(isMissingSftpPath(IOException("outer", SftpStatusException(SftpStatus.NO_SUCH_FILE))))
        assertFalse(isMissingSftpPath(SftpStatusException(SftpStatus.PERMISSION_DENIED)))
        assertFalse(isMissingSftpPath(SftpStatusException(SftpStatus.NO_CONNECTION)))
        assertFalse(isMissingSftpPath(IOException("network")))
    }

    @Test fun onlyConnectionLossStatusesAllowReconnecting() {
        for (code in 1u..8u) {
            val status = SftpStatusException(code)
            assertEquals("status $code", code != 6u && code != 7u, isLiveServerSftpStatus(status))
        }
        assertFalse(isLiveServerSftpStatus(IOException()))
        assertTrue(isLiveServerSftpStatus(SftpStatusException(SftpStatus.FILE_ALREADY_EXISTS)))
    }

    @Test fun missingAttributesRemainDistinctFromExplicitZero() {
        val missing = SftpAttrs(null, null, null, null, null)
        assertEquals(SftpAttributes(), missing.attributes())
        assertNull(missing.attributes().permissionsMask)
        val zero = SftpAttrs(0uL, 0u, 0u, 0u, 0u)
        assertEquals(SftpAttributes(0, 0, 0u, 0u, 0u), zero.attributes())
        assertEquals(SftpFileType.OTHER, zero.attributes().type)
        val regular = zero.copy(mode = 0x8000u).attributes()
        assertEquals(SftpFileType.REGULAR, regular.type)
        assertEquals(0, regular.permissionsMask)
        assertEquals(0u, zero.copy(gid = null).attributes().uid)
    }

    @Test fun danglingLinkIsNotAnAbsentEntry() {
        val link = SftpAttributes(mode = 0xa1ffu)
        assertThrows(SftpStatusException::class.java) {
            readSftpStat("link", { link }) { throw SftpStatusException(SftpStatus.NO_SUCH_FILE) }
        }
    }

    @Test fun wireSizesAndTimestampsDoNotWrap() {
        val wire = SftpAttrs(size = 5_000_000_000uL, mtime = UInt.MAX_VALUE, uid = null, gid = null, mode = null)
        assertEquals(5_000_000_000L, wire.attributes().size)
        assertEquals(4_294_967_295L, wire.attributes().mtime)
        assertThrows(IOException::class.java) { wire.copy(size = ULong.MAX_VALUE).attributes() }
    }

    @Test fun fileTypesAndPermissionsComeFromDistinctModeBits() {
        val directory = SftpAttributes(size = 4096L, mtime = 4_000_000_000L, mode = 0x4fedu)
        assertEquals(SftpFileType.DIRECTORY, directory.type)
        assertEquals(0xfed, directory.permissionsMask)
        assertEquals(RemoteStat(4096, 4_000_000_000L, true), readSftpStat("dir", lstat = { directory }) { error("unexpected stat") })
        assertEquals(SftpFileType.SYMLINK, SftpAttributes(mode = 0xa1ffu).type)
        assertEquals(SftpFileType.REGULAR, SftpAttributes(mode = 0x81a4u).type)
        assertEquals(SftpFileType.OTHER, SftpAttributes(mode = 0x1000u).type)
        assertEquals(SftpFileType.OTHER, SftpAttributes().type)
    }

    @Test fun `permission transport and non missing SFTP statuses remain failures`() {
        val errors = listOf(
            SftpStatusException(SftpStatus.PERMISSION_DENIED, "denied"),
            SftpStatusException(SftpStatus.NO_CONNECTION, "disconnected"),
            SftpStatusException(SftpStatus.BAD_MESSAGE, "protocol"),
            SftpStatusException(SftpStatus.NO_SUCH_PATH, "not NO_SUCH_FILE"),
            IOException("transport"),
            IllegalStateException("wrapped", IOException("transport")),
            IllegalStateException("outer", RuntimeException(NetworkException("LOGIN_EXPIRED", NetworkEntry(id = "n").summary(), "expired"))),
        )
        errors.forEach { expected ->
            val error = runCatching { readSftpStat("file", lstat = { throw expected }) { error("unexpected stat") } }.exceptionOrNull()
            assertSame(expected, error)
        }
    }
}
