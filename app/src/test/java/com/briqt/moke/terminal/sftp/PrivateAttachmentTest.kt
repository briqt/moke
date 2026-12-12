package com.briqt.moke.terminal.sftp

import java.io.Closeable
import java.io.IOException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode.Type
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class PrivateAttachmentTest {
    private fun attrs(type: Type, uid: Int? = 0, permissions: Int? = 0b110_000_000) =
        FileAttributes.Builder().apply {
            if (uid != null) withUIDGID(uid, 0)
            if (permissions != null) withPermissions(permissions).withType(type)
        }.build()

    private val file = attrs(Type.REGULAR)
    private val dir = attrs(Type.DIRECTORY, permissions = 0b111_000_000)

    private fun reject(f: () -> FileAttributes, d: () -> FileAttributes): UnsafeAttachmentDirectory {
        val events = mutableListOf<String>()
        val error = assertThrows(UnsafeAttachmentDirectory::class.java) {
            Closeable { events += "close" }.writePrivateAttachment(
                "/dir", f, d, { events += "remove" }, { events += "write" },
            )
        }
        assertEquals(listOf("close"), events)
        return error
    }

    @Test fun missingOwnerNeverMatchesEvenWhenTheOtherUidIsZero() {
        val noFileUid = attrs(Type.REGULAR, uid = null)
        val noDirUid = attrs(Type.DIRECTORY, uid = null)
        reject({ noFileUid }, { noDirUid })
        reject({ file }, { noDirUid })
        reject({ noFileUid }, { dir })
        reject({ file }, { attrs(Type.DIRECTORY, uid = 1) })
    }

    @Test fun verifyActualTypesAndPermissionsBeforeReadingSource() {
        reject({ attrs(Type.REGULAR, permissions = null) }, { dir })
        reject({ file }, { attrs(Type.DIRECTORY, permissions = null) })
        reject({ attrs(Type.REGULAR, permissions = 0b110_100_000) }, { dir })
        reject({ file }, { attrs(Type.DIRECTORY, permissions = 0b111_000_001) })
        reject({ attrs(Type.SYMLINK) }, { dir })
        reject({ dir }, { dir })
        reject({ file }, { attrs(Type.SYMLINK) })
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
