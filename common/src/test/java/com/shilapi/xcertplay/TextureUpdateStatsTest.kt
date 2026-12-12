package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test

class TextureUpdateStatsTest {
    @Test fun samplesTextureUpdatesSeparatelyFromDecoderSubmissionsInBoundedWindows() {
        val stats = TextureUpdateStats()
        assertNull(stats.update(1, 10, 0))
        assertNull(stats.update(1, 80, 2_000_000_000))
        assertEquals("Surface: generation=1 windowMs=5000 textureUpdates=2 submissions=150 maxUpdateGapMs=3000",
            stats.update(1, 160, 5_000_000_000))
        assertNull(stats.update(1, 170, 6_000_000_000))
        assertEquals("Surface: generation=1 windowMs=5000 textureUpdates=2 submissions=100 maxUpdateGapMs=4000",
            stats.update(1, 260, 10_000_000_000))
    }

    @Test fun replacedOwnerAndResetSubmissionCounterNeverMixOldAndNewFrames() {
        val stats = TextureUpdateStats()
        stats.update(1, 100, 0)
        assertNull(stats.update(2, 3, 4_000_000_000))
        assertNull(stats.update(2, 4, 5_000_000_000))
        assertTrue(stats.update(2, 9, 9_000_000_000)!!.contains("submissions=6"))
        assertNull(stats.update(2, 0, 10_000_000_000))
        assertTrue(stats.update(2, 5, 15_000_000_000)!!.contains("submissions=5"))
    }
}
