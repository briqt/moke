package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.summary
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 续传判定：**宁可重传，不可拼坏**。
 * 拼坏的文件看起来是完整的（大小对得上），却在中间一段是旧内容——这种损坏最难被发现。
 */
class TransferResumeTest {

    private fun download(done: Long, size: Long, mtime: Long, append: Boolean = true) = TransferTask(
        hostId = "h",
        hostLabel = "h",
        direction = TransferDirection.DOWNLOAD,
        remotePath = "/tmp/f",
        name = "f",
        total = size,
        done = done,
        remoteSize = size,
        remoteMtime = mtime,
        appendSupported = append,
    )

    @Test
    fun `任务表 JSON 往返保留断点信息`() {
        val t = download(done = 123, size = 456, mtime = 789).copy(
            localUri = "content://x/y",
            treeUri = "content://tree",
            state = TransferState.FAILED,
            error = "boom", sourceVerified = true, remoteUid = 0u, remoteGid = UInt.MAX_VALUE,
        )
        val back = TransferTask.fromJson(t.toJson())
        org.junit.Assert.assertEquals(t.downloadSource(), back.downloadSource())
        // 断点信息丢一个，重启后就要么续错、要么白传一遍。
        assertTrue(back.done == 123L && back.remoteSize == 456L && back.remoteMtime == 789L)
        assertTrue(back.localUri == "content://x/y" && back.treeUri == "content://tree")
        assertTrue(back.state == TransferState.FAILED && back.error == "boom")
    }

    @Test
    fun `legacy and bound download checkpoints both decode`() {
        val legacy = download(12, 100, 42)
        val identity = UploadDestination.from(com.briqt.moke.data.Host(id = "source").summary(), null, null)
        val json = legacy.copy(destination = identity).toJson()
        org.junit.Assert.assertEquals(identity, TransferTask.fromJson(json).destination)
        json.remove("sourceVerified")
        org.junit.Assert.assertNull(TransferTask.fromJson(json).downloadSource())
        json.remove("destination")
        org.junit.Assert.assertEquals(legacy, TransferTask.fromJson(json))
    }
}
