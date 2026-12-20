package com.briqt.moke.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreEditTest {
    @Test fun `malformed decrypted or legacy JSON is protected rather than treated as empty`() {
        assertTrue(decodeHosts("cipher", { "[broken" }).unreadable)
        assertTrue(decodeHosts("[broken", { error("must not decrypt legacy data") }).unreadable)
        assertTrue(decodeHosts("cipher", { "[1]" }).unreadable)
        assertFalse(decodeHosts("cipher", { "[]" }).unreadable)
    }
}
