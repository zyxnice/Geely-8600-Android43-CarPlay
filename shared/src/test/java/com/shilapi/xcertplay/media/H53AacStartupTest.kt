package com.shilapi.xcertplay.media

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class H53AacStartupTest {
    private fun plan(wifi: Boolean = true, sdk: Int = 18, media: Boolean = true, rate: Int = 48000,
        ms: Int = 300, capacity: Int = 24960, threshold: Int = 57600) =
        H53AacStartup.create(wifi, sdk, media, rate, ms, capacity, threshold)

    @Test fun onlyVerifiedNativeTrackAndMediaProfileAreEligible() {
        assertNotNull(plan())
        assertNull(plan(wifi = false))
        assertNull(plan(media = false))
        assertNull(plan(rate = 44100))
        assertNull(plan(sdk = 19))
        for (value in listOf(-1, 0, 14400, 24959, 24961, 30720)) assertNull(plan(capacity = value))
        for (value in listOf(0, 500, 1000)) assertNull(plan(ms = value))
        assertNull(plan(threshold = 48000))
    }

    private fun burst(count: Int): H53AacStartup = plan()!!.apply {
        received(600_000_000L)
        val block = ByteArray(4096)
        repeat(count) { assertTrue(hold(block, 0, 4096, it * 1024L, 1_000_000_000L)) }
    }

    @Test fun noEarlyPaddingDuringBriefGapOrFreshInputAndNoDoubleWaitForShortTail() {
        val fast = plan()!!
        fast.received(1_000_000_000L)
        fast.received(1_050_000_000L)
        assertTrue(fast.hold(ByteArray(90112), 0, 90112, 0, 1_100_000_000L))
        assertFalse(fast.readyInGap(1_519_999_999L, 1_050_000_000L))
        assertTrue(fast.readyInGap(1_520_000_000L, 1_050_000_000L))
        assertFalse(burst(16).readyInGap(1_900_000_000L, 1_000_000_000L))
        val startup = burst(22)
        assertFalse(startup.readyInGap(1_255_999_999L, 0))
        assertFalse(startup.readyInGap(1_300_000_000L, 1_200_000_000L))
        assertTrue(startup.readyInGap(1_256_000_000L, 1_000_000_000L))
        val tail = burst(14)
        assertFalse(tail.readyInGap(1_600_000_000L, 0))
        assertFalse(tail.passThroughDue(1_499_999_999L, 500_000_000L))
        assertTrue(tail.passThroughDue(1_500_000_000L, 500_000_000L))
        var received = 0
        tail.drain(false) { _, _, length, rtp ->
            assertEquals(received / 4L, rtp)
            received += length
        }
        assertEquals(14 * 4096, received)
    }

    @Test fun smallerBurstsLikeTheObservedEighteenPacketsNeverReceiveAPrefix() {
        for (units in 15..21) {
            val startup = burst(units)
            assertFalse(startup.readyInGap(1_386_000_000L, 1_000_000_000L))
            assertTrue(startup.passThroughDue(1_120_000_000L, 500_000_000L))
            var received = 0
            startup.drain(false) { _, _, length, rtp ->
                assertNotNull(rtp)
                received += length
            }
            assertEquals(units * 4096, received)
        }
    }

    @Test fun fillingNormallyOrLosingAPacketReleasesAllStagedMusicUnchanged() {
        for (count in listOf(1, 17, 24)) {
            val startup = burst(count)
            val sample = count * 1024L + if (count == 24) 0 else 1024
            assertFalse(startup.hold(ByteArray(4096), 0, 4096, sample, 1_020_000_000L))
            var frames = 0L
            startup.drain(false) { _, _, length, rtp ->
                assertEquals(frames, rtp)
                frames += length / 4
            }
            assertEquals(count * 1024L, frames)
        }
    }

    @Test fun wrapAndReusedDecoderBufferPreserveEveryMusicByteAndAllSampleOffsets() {
        val startup = plan()!!
        val block = ByteArray(4100)
        val expected = ByteArrayOutputStream()
        repeat(22) {
            block.fill((it + 1).toByte())
            expected.write(block, 4, 4096)
            assertTrue(startup.hold(block, 4, 4096, ((it - 1) * 1024L) and 0xffffffffL, 1))
        }
        block.fill(0)
        val actual = ByteArrayOutputStream()
        var padding = 0
        startup.drain(true) { data, offset, length, sample ->
            assertTrue(length in 4..4096)
            if (sample == null) {
                assertEquals(0, actual.size())
                assertTrue(data.copyOfRange(offset, offset + length).all { it == 0.toByte() })
                padding += length
            } else {
                assertEquals((actual.size() / 4 - 1024L) and 0xffffffffL, sample)
                actual.write(data, offset, length)
            }
        }
        assertEquals(99840, padding + actual.size())
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
    }

    @Test fun twoLongGapsWithASmallMiddleBurstStillLeaveReserve() {
        // Synthetic pressure case, not a recording. Times are relative to the first burst's last PCM.
        for (gap in listOf(386, 456)) {
            val startup = burst(22)
            val trigger = (0..gap).first { startup.readyInGap(1_000_000_000L + it * 1_000_000L, 0) }
            var frames = 0
            startup.drain(true) { _, _, length, _ -> frames += length / 4 }
            assertEquals(24960, frames)
            assertTrue(frames - (gap + 100 - trigger) * 48 > 0)
            // Only eight units in batch two, third batch decoded 30 ms after arrival.
            assertTrue(frames + 8 * 1024 - (gap + 456 + 30 - trigger) * 48 > 0)
        }
    }
}
