package com.briqt.moke.sync

import com.briqt.moke.data.PreferencesStoreFixture
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncConfigStoreTest : PreferencesStoreFixture() {
    @Test fun backupTimeBelongsToTheCurrentDestination() = runBlocking {
        val data = preferences("config", encrypt("""{"url":"https://example.org","username":"a"}"""))
        val store = SyncConfigStore(data, encrypt, decrypt)
        val original = requireNotNull(store.settings.first())
        assertNull(original.lastBackupMillis)
        store.recordBackup(original.webDav, 1000L)
        val rotated = original.copy(webDav = original.webDav.copy(password = "updated"))
        assertTrue(store.save(rotated))
        assertEquals(rotated.copy(lastBackupMillis = 1000L), store.settings.first())

        for (other in listOf(
            rotated.webDav.copy(directory = "/other/"),
            rotated.webDav.copy(username = "b"),
            rotated.webDav.copy(url = "https://other.example.org"),
        )) {
            store.save(rotated)
            store.recordBackup(rotated.webDav, 2000L)
            val changed = rotated.copy(webDav = other)
            assertTrue(store.save(changed))
            store.recordBackup(rotated.webDav, 3000L)
            assertEquals(changed, store.settings.first())
        }
        store.clear()
        store.recordBackup(original.webDav, 4000L)
        assertNull(store.settings.first())
    }
}
