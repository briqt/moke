package com.briqt.moke.ui

import com.briqt.moke.R
import com.briqt.moke.sync.RemoteBackup
import com.briqt.moke.sync.RemoteFile
import com.briqt.moke.sync.SyncError
import com.briqt.moke.sync.SyncOutcome
import com.briqt.moke.sync.WebDavFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What is told about a deletion whose page was left before the server answered. */
class DeletionNoticeTest {
    private fun failed(failure: WebDavFailure) = SyncOutcome.Failed(SyncError.WebDav(failure, 412))
    private fun kept(etag: String?) = SyncOutcome.Ok(RemoteBackup(RemoteFile("a.mokesync", 1, null, etag), null))

    @Test
    fun aRefusedDeletionThatCouldNotBeCheckedIsToldAsNotDeleted() =
        assertEquals(R.string.sync_delete_unverified, deletionNotice(failed(WebDavFailure.CHANGED)))

    @Test
    fun onlyAMissingAnswerIsToldAsPossiblyDeleted() =
        assertEquals(R.string.sync_delete_unanswered, deletionNotice(failed(WebDavFailure.NETWORK)))

    @Test
    fun aBackupThatIsStillThereIsToldWithTheReason() {
        assertEquals(R.string.sync_delete_replaced, deletionNotice(kept("\"b\"")))
        assertEquals(R.string.sync_delete_unverified, deletionNotice(kept(null)))
    }

    @Test
    fun aFinishedDeletionNeedsNoNotice() = assertNull(deletionNotice(SyncOutcome.Ok(null)))
}
