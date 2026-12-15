package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.SftpAttrs
import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class PrivateAttachmentTest {
    private fun attrs(type: UInt, uid: UInt? = 0u, permissions: Int? = 0b110_000_000) =
        SftpAttributes(uid = uid, gid = 0u, mode = permissions?.let { type or it.toUInt() })

    private companion object {
        const val REGULAR = 0x8000u
        const val DIRECTORY = 0x4000u
        const val SYMLINK = 0xa000u
    }

    private val file = attrs(REGULAR)
    private val dir = attrs(DIRECTORY, permissions = 0b111_000_000)

    private fun reject(f: () -> SftpAttributes, d: () -> SftpAttributes): UnsafeAttachmentDirectory {
        val events = mutableListOf<String>()
        val error = assertThrows(UnsafeAttachmentDirectory::class.java) {
            Closeable { events += "close" }.writePrivateAttachment(
                "/dir", f, d, { events += "remove" }, { events += "write" },
            )
        }
        assertEquals(listOf("close"), events)
        return error
    }

    @Test fun incompleteWireOwnershipAndModesAreRejectedBeforeWriting() {
        val metadata = SftpAttrs(size = null, mtime = null, uid = 0u, gid = 0u, mode = file.mode)
        assertEquals(file, metadata.attributes())
        val directory = metadata.copy(mode = dir.mode)
        assertEquals(dir, directory.attributes())
        for (incomplete in listOf(metadata.copy(uid = null), metadata.copy(gid = null), metadata.copy(mode = null))) {
            reject({ incomplete.attributes() }, { dir })
            reject({ file }, { incomplete.copy(mode = if (incomplete.mode == null) null else dir.mode).attributes() })
        }
    }

    @Test fun missingOwnerNeverMatchesEvenWhenTheOtherUidIsZero() {
        val noFileUid = attrs(REGULAR, uid = null)
        val noDirUid = attrs(DIRECTORY, uid = null)
        reject({ noFileUid }, { noDirUid })
        reject({ file }, { noDirUid })
        reject({ noFileUid }, { dir })
        reject({ file }, { attrs(DIRECTORY, uid = 1u) })
    }

    @Test fun verifyActualTypesAndPermissionsBeforeReadingSource() {
        reject({ attrs(REGULAR, permissions = null) }, { dir })
        reject({ file }, { attrs(DIRECTORY, permissions = null) })
        reject({ attrs(REGULAR, permissions = 0b110_100_000) }, { dir })
        reject({ file }, { attrs(DIRECTORY, permissions = 0b111_000_001) })
        reject({ attrs(SYMLINK) }, { dir })
        reject({ dir }, { dir })
        reject({ file }, { attrs(SYMLINK) })
    }

    @Test fun failedStatClosesHandleAndMarksDirectoryUntrusted() {
        val failure = IOException()
        assertSame(failure, reject({ file }, { throw failure }).cause)
        assertSame(failure, reject({ throw failure }, { dir }).cause)
    }

    @Test fun explicitUidZeroIsValidAndOnlyVerifiedFailuresRollBack() {
        val events = mutableListOf<String>()
        fun upload(fail: Boolean) {
            Closeable { events += "close" }.writePrivateAttachment(
                "/dir", { file }, { dir }, { events += "remove" },
            ) {
                events += "write"
                if (fail) throw IOException()
            }
        }
        upload(false)
        assertEquals(listOf("write", "close"), events)
        events.clear()
        assertThrows(IOException::class.java) { upload(true) }
        assertEquals(listOf("write", "close", "remove"), events)
    }
}
