package com.briqt.moke.ui

import com.briqt.moke.sync.WebDavConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BackupLocationTest {
    @Test fun `IPv6 location shows the port and root without account or query details`() {
        val config = WebDavConfig(
            url = "https://alice:pass@[2001:db8::1]:8443/files/alice?token=hidden",
            username = "account",
            password = "",
            directory = "",
        )

        val location = requireNotNull(backupLocation(config))
        assertEquals("[2001:db8::1]:8443 · /", location)
        assertFalse(location.contains("alice"))
        assertFalse(location.contains(config.username))
        assertFalse(location.contains("token"))
        assertFalse(location.contains("hidden"))
    }
}
