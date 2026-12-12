package com.lunaexplorer.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultImagePreloadTest {
    private val mib = 1024L * 1024

    @Test fun `preloading considers the encoded file and both decoded images and leaves room for a foreground read`() {
        fun fits(encoded: Int, active: Int, preview: Int, free: Int) =
            canPreloadVaultImage(256 * mib, free * mib, encoded * mib, active * mib, preview * mib)
        assertTrue(fits(4, 32, 32, 128))
        assertFalse(fits(12, 32, 32, 128))
        assertFalse(fits(4, 64, 32, 128))
        assertFalse(fits(4, 32, 32, 80))
        assertTrue(fits(4, 32, 4, 80))
        assertFalse(fits(4, 4, 4, 32))
    }
}
