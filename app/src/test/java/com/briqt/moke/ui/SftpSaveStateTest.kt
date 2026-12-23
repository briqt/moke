package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveLink
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.TextCodec
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.freeze
import java.io.Closeable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpSaveStateTest {
    private val wire = SaveEvidence("/doc", SftpAttrs(0uL, 0u, 0u, 0u, 0x8000u), SaveLink("file", "/file"), null, "/real")
    private val meta = DecodedText("", TextCharset.UTF_16LE, true, LineEnding.CRLF)
    private val request = EditorSave(7, "/doc", 2, 1, "a\n", wire.freeze(), false)
    private val current = FileViewerUiState(
        active = true, path = request.path, dirty = true, savingId = request.id,
        docMode = DocViewMode.EDIT, modeBeforeEdit = DocViewMode.PREVIEW, editRevision = 1, documentRevision = 2,
        content = RemoteFileContent.Text(request.expected.snapshot(), ViewerFormat.MARKDOWN, meta),
    )

    @Test fun bindingRecordsAreFrozenAndEncodedWithoutDisplayFallbacks() {
        for (attrs in listOf(wire.attrs, SftpAttrs(null, null, 0u, null, null))) {
            val input = wire.copy(attrs = attrs)
            val frozen = input.freeze()
            val snapshot = frozen.snapshot().copy(size = 90)
            val draft = TextCodec.encodeText(request.body, meta.charset, meta.hasBom, meta.lineEnding)
            val submit = checkNotNull(snapshot.evidence).request(snapshot.path, draft, false)
            assertEquals(input, submit.expected)
            assertArrayEquals(byteArrayOf(-1, -2, 97, 0, 13, 0, 10, 0), submit.bytes)
            val check = frozen.request(snapshot.path, draft, true)
            assertTrue(check.reviewOnly && check.bytes.isEmpty())
        }
    }

    @Test fun dialogsBelongToOneConnectionAndOneDraft() {
        val conflict = SaveResult.Conflict(wire, false)
        val shown = current.finishSave(request, SaveReply(conflict, connection = 5uL), "")
        wire.attrs?.mtime = 9u
        wire.link?.raw = "other"
        val pending = checkNotNull(shown.confirmation(7))
        assertEquals(5uL, pending.asked)
        assertEquals(0L, pending.expected.attributes?.mtime)
        assertEquals("file", pending.expected.rawLink)
        assertEquals(request.body, pending.body)
        // The path of the text may lead elsewhere by now, or the server may not say any more.
        fun elsewhere(before: String?, now: String?) = checkNotNull(current.finishSave(
            EditorSave(7, "/doc", 2, 1, request.body, wire.copy(folder = before).freeze(), false),
            SaveReply(SaveResult.Conflict(wire.copy(folder = now), false), connection = 5uL), "",
        ).pendingSave).let { assertEquals(now, it.expected.folder); it.elsewhere }
        assertEquals(
            listOf(false, true, true, false),
            listOf("/real" to "/real", "/real" to "/other", "/real" to null, null to "/other").map { (a, b) -> elsewhere(a, b) },
        )
        assertNull(shown.confirmation(6))
        assertNull(shown.copy(pendingSave = null).confirmation(7))
        assertNull(shown.copy(savingId = 8, pendingSave = null).confirmation(7))
        assertNull(shown.copy(path = "/other").confirmation(7))
        assertNull(shown.copy(documentRevision = 3).confirmation(7))
        assertNull(shown.editorChanged(0, true, true, false).confirmation(7))
        // Without a connection to answer on there is nothing an answer could be sent over.
        assertNull(current.finishSave(request, SaveReply(conflict), "").confirmation(7))
        val edited = current.editorChanged(0, true, true, false).finishSave(request, SaveReply(conflict), "", again = "changed")
        assertNull(edited.pendingSave)
        assertEquals("changed", edited.saveError)
    }

    @Test fun onlyTheEditorSaysThatNothingWasTypedSinceTheSave() {
        for (result in listOf(SaveResult.Committed(wire), SaveResult.CommittedNeedsRefresh(SaveReason.Failed))) {
            val written = current.finishSave(request, SaveReply(result), "message", ahead = "ahead")
            assertEquals(1, written.savedCount)
            val text = written.content as RemoteFileContent.Text
            assertEquals(request.body, text.decoded.text)
            assertEquals(result is SaveResult.Committed, text.snapshot.evidence != null)
            assertSame(written, written.finishSave(request, SaveReply(result), ""))
            // Until then more may have been typed than was reported.
            assertEquals(DocViewMode.EDIT, written.docMode)
            assertTrue(written.unsaved && written.canSave)
            assertSame(written, written.savedShown(0, ""))
            assertEquals(if (result is SaveResult.Committed) "message" else "ahead", written.saveError)
            // Undone to what was opened before the answer came, which is not what the file holds now.
            assertTrue(written.editorChanged(0, false, false, true).dirty)
            assertFalse(written.editorChanged(1, false, true, false).dirty)
            // The same text sent once more: the first save cannot settle what became of the second.
            val again = written.copy(savingId = 8)
            assertSame(again, again.savedShown(1, ""))
            val second = EditorSave(8, "/doc", 2, 1, request.body, wire.freeze(), false)
            val doubt = again.finishSave(second, SaveReply(SaveResult.PossiblyPartial(SaveStage.WRITE)), "in doubt")
            assertSame(doubt, doubt.savedShown(1, ""))

            val shown = written.savedShown(1, "refresh")
            assertEquals(DocViewMode.PREVIEW, shown.docMode)
            assertFalse(shown.saving || shown.unsaved)
            assertEquals(if (result is SaveResult.Committed) "" else "refresh", shown.saveError)
        }
    }

    @Test fun givingUpNamesTheLastSaveForWhatItWas() {
        // B was written but could not be read back, and C was typed meanwhile. Until then the file is known to hold B.
        val ahead = current.editorChanged(0, true, true, false)
            .finishSave(request, SaveReply(SaveResult.CommittedNeedsRefresh(SaveReason.Failed)), "")
        assertEquals("saved", ahead.leaveEditor(DocViewMode.SOURCE, "saved", "look").saveError)
        // C was confirmed and may have been cut short. The text shown is B, the file may hold neither.
        val second = EditorSave(8, request.path, 2, ahead.editRevision, "c\n", request.expected, false)
        for (result in listOf(SaveResult.PossiblyPartial(SaveStage.WRITE), SaveResult.Unknown(SaveStage.RENAME, true))) {
            val left = ahead.copy(savingId = 8).finishSave(second, SaveReply(result), "").leaveEditor(DocViewMode.SOURCE, "saved", "look")
            assertEquals("look", left.saveError)
            assertFalse(left.unsaved)
            assertNull(checkNotNull(left.content).snapshot.evidence)
        }
        assertEquals("", current.leaveEditor(DocViewMode.SOURCE, "saved", "look").saveError)
    }

    @Test fun aCrashedEditorGivesNothingUp() {
        val lost = current.editorLost()
        assertEquals(DocViewMode.PREVIEW, lost.docMode)
        assertTrue(lost.saving && lost.unsaved)
        fun FileViewerUiState.ends(result: SaveResult) = finishSave(request, SaveReply(result), "message", again = "save again")
        for (result in listOf(
            SaveResult.Unknown(SaveStage.RENAME, true), SaveResult.PossiblyPartial(SaveStage.WRITE),
            SaveResult.NotWritten(SaveStage.OPEN, SaveReason.Denied, false), SaveResult.Conflict(wire, false),
        )) {
            val ended = lost.ends(result)
            assertTrue(ended.unsaved)
            assertEquals("message", ended.saveError)
            assertNull(ended.pendingSave)
        }
        for (result in listOf(SaveResult.Committed(wire), SaveResult.CommittedNeedsRefresh(SaveReason.Failed))) {
            // Everything the editor had reported was written, or it had moved on and that is lost.
            assertFalse(lost.ends(result).unsaved)
            assertTrue(current.editorChanged(0, true, true, false).editorLost().ends(result).unsaved)
        }
    }

    @Test fun onlyAmbiguousOrPartialWritesRequireReadOnlyReview() {
        for (result in listOf(
            SaveResult.NotWritten(SaveStage.OPEN, SaveReason.Denied, false),
            SaveResult.Unknown(SaveStage.RENAME, true),
            SaveResult.PossiblyPartial(SaveStage.CLOSE),
        )) {
            val failed = current.finishSave(request, SaveReply(result), "message")
            assertEquals(0, failed.savedCount)
            assertTrue(failed.dirty && !failed.saving)
            assertSame(current.content, failed.content)
            assertEquals(result !is SaveResult.NotWritten, failed.unsettled != null)
        }
    }

    @Test fun aCheckSaysWhoseTextTheFileHolds() {
        val (sent, draft, other) = List(3) { byteArrayOf(it.toByte()) }
        val doubt = current.finishSave(request, SaveReply(SaveResult.Unknown(SaveStage.RENAME, true), sent), "")
        val check = EditorSave(8, request.path, 2, 1, "b\n", request.expected, true)
        fun FileViewerUiState.asked(file: ByteArray?, now: ByteArray = draft) =
            copy(savingId = check.id).finishSave(check, SaveReply(SaveResult.Conflict(wire, false), now, file), "").pendingSave?.checked
        for ((file, expected) in listOf(
            draft to CheckedFile.DRAFT, sent to CheckedFile.SENT, other to CheckedFile.OTHER, null to CheckedFile.UNREAD,
        )) assertEquals(expected, doubt.asked(file)?.file)
        // Unchanged since it was sent, the draft is what the file holds.
        assertEquals(CheckedFile.DRAFT, doubt.asked(sent, now = sent)?.file)
        // Of two saves in doubt the later one counts.
        val again = doubt.copy(savingId = request.id).finishSave(request, SaveReply(SaveResult.PossiblyPartial(SaveStage.WRITE), other), "")
        assertEquals(CheckedFile.SENT, again.asked(other)?.file)
        assertFalse(checkNotNull(again.asked(other)).written)
        // The file changed once more after the answer. It was not read this time, and the first save is still in doubt.
        val confirmed = EditorSave(9, request.path, 2, 1, "b\n", request.expected, false)
        val asked = doubt.copy(savingId = 9).finishSave(confirmed, SaveReply(SaveResult.Conflict(wire, false), draft), "").pendingSave?.checked
        assertEquals(CheckedFile.UNREAD, asked?.file)
        // An ordinary conflict has no save before it to speak of.
        assertNull(checkNotNull(current.finishSave(request, SaveReply(SaveResult.Conflict(wire, false), draft, sent), "").pendingSave).checked)
    }

    @Test fun retiredPagesCannotPublishOrConsumeEvenAtTheSamePath() {
        val work = FilesWork<Closeable>()
        val old = work.attach(Closeable {})
        work.detach()
        work.attach(Closeable {})
        assertFalse(work.commit(old) { error("stale publication") })
        val asked = SaveReply(SaveResult.Conflict(wire, false), connection = 5uL)
        assertNull(current.finishSave(request, asked, "", attached = false).pendingSave)
        val other = current.copy(savingId = request.id + 1)
        assertSame(other, other.finishSave(request, SaveReply(SaveResult.Committed(wire)), ""))
    }
}
