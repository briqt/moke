package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.planPreview
import com.briqt.moke.ui.DocViewMode
import com.briqt.moke.ui.defaultDocMode
import com.briqt.moke.ui.editableFormatForNewFile
import com.briqt.moke.ui.resolveRefreshedDocMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewPlanTest {
    private fun probe(value: String): ByteArray? = when (value) {
        "none" -> null
        "empty" -> byteArrayOf()
        "last" -> ByteArray(8192) { if (it == 8191) 0 else 1 }
        else -> value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun document(kind: String): RemoteFileContent {
        val snapshot = RemoteFileSnapshot("", "", 0, 0, false, false, 0, "")
        if (kind == "other") return RemoteFileContent.Binary(snapshot)
        val format = ViewerFormat.valueOf(kind.drop(1))
        return if (kind.startsWith('L')) {
            RemoteFileContent.LargeText(snapshot, format, File("unused"), TextCharset.UTF_8, LineEnding.LF)
        } else {
            RemoteFileContent.Text(snapshot, format, DecodedText("", TextCharset.UTF_8, false, LineEnding.LF))
        }
    }

    @Test fun previewBindingsAndDocumentModesMatchSavedContract() {
        val lines = checkNotNull(javaClass.getResource("/preview/preview.tsv")).readText().lines()
        for (line in lines.drop(1).filter(String::isNotEmpty)) {
            val f = line.split('\t')
            when (f[0]) {
                "limits" -> {
                    val plan = planPreview("", 0, false, null)
                    assertEquals(f[1].toInt(), plan.probeBytes)
                    assertEquals(f[2].toLong(), plan.editableTextBytes)
                    assertEquals(f[3].toInt(), plan.tailReadBytes)
                }
                "read" -> {
                    val plan = planPreview(f[1], f[2].toLong(), f[3].toBooleanStrict(), probe(f[4]))
                    assertEquals(line, f[5], plan.format.name)
                    assertEquals(line, f[6], plan.read.name)
                    assertEquals(line, f[7].toLong(), plan.softBytes)
                    assertEquals(line, f[8].toLong(), plan.hardBytes)
                }
                "new" -> assertEquals(line, f[2].takeUnless { it == "-" }, editableFormatForNewFile(f[1])?.name)
                "mode" -> {
                    val loaded = document(f[1])
                    val previous = f[2].takeUnless { it == "-" }?.let(::document)
                    val mode = if (previous == null) defaultDocMode(loaded)
                        else resolveRefreshedDocMode(previous, DocViewMode.valueOf(f[3]), loaded)
                    assertEquals(line, f[4], mode.name)
                }
                else -> error(line)
            }
        }
    }
}
