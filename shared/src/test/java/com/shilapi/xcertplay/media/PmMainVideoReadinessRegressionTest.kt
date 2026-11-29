package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec

/** Exercises the production output-release and sink lifecycle, using only a no-op codec shadow.
 * This checks callback/state wiring, not real hardware decoding or physical display. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [PmMainVideoReadinessRegressionTest.Codec::class])
class PmMainVideoReadinessRegressionTest {
    @Test fun supersededDecoderOutputMustNotMakeReplacementStreamReady() {
        withSink { sink, surface, _ ->
            sink.onScreenStreamActive(110, true)
            val oldDecoder = decoder(sink, 110)
            releaseOutput(oldDecoder, surface)

            sink.onScreenStreamActive(110, true)
            val replacementDecoder = decoder(sink, 110)
            releaseOutput(oldDecoder, surface)
            assertFalse("superseded decoder output must not ready the replacement stream", sink.mainVideoReady())
            releaseOutput(replacementDecoder, surface)
            assertTrue("current replacement decoder output must be accepted", sink.mainVideoReady())
        }
    }

    @Test fun replacementSetupWithoutInactiveEventMustAcceptItsOwnRenderedPicture() {
        withSink { sink, surface, callbacks ->
            sink.onScreenStreamActive(110, true)
            releaseOutput(decoder(sink, 110), surface)
            assertTrue(sink.mainVideoReady())

            // CarPlayMediaEngine can replace a registered stream before closing the old one; the
            // old stream's conditional remove then does not emit inactive=false for the new entry.
            sink.onScreenStreamActive(110, true)
            assertFalse("new setup must invalidate prior readiness", sink.mainVideoReady())
            releaseOutput(decoder(sink, 110), surface)
            assertTrue("replacement setup must accept its current rendered picture", sink.mainVideoReady())
            assertEquals(2, callbacks[0])
        }
    }

    @Test fun aReplacementMainStreamMustNotifyReadinessAgainWithoutResettingDiagnostics() {
        withSink { sink, surface, callbacks ->
            sink.onScreenStreamActive(110, true)
            releaseOutput(decoder(sink, 110), surface)
            assertEquals(1, callbacks[0])
            assertEquals(1L, sink.mainScreenSubmittedFrameCount())

            sink.onScreenStreamActive(110, false)
            sink.onScreenStreamActive(110, true)
            releaseOutput(decoder(sink, 110), surface)
            assertEquals("a new main stream must notify the real host again", 2, callbacks[0])
            assertEquals("diagnostic count retains its cumulative meaning", 2L, sink.mainScreenSubmittedFrameCount())
        }
    }

    @Test fun codecConfigOutputIsNotAUsableMainPicture() {
        withSink { sink, surface, callbacks ->
            sink.onScreenStreamActive(110, true)
            val decoder = decoder(sink, 110)
            releaseOutput(decoder, surface, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            assertEquals(0, callbacks[0])
            releaseOutput(decoder, surface)
            assertEquals(1, callbacks[0])
        }
    }

    @Test fun alternateScreenOutputNeverNotifiesMainReadiness() {
        withSink { sink, surface, callbacks ->
            sink.onScreenStreamActive(111, true)
            releaseOutput(decoder(sink, 111), surface)
            assertEquals(0, callbacks[0])
            assertEquals(0L, sink.mainScreenSubmittedFrameCount())
        }
    }

    private fun withSink(block: (AndroidMediaSink, Surface, IntArray) -> Unit) {
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val callbacks = intArrayOf(0)
        val sink = AndroidMediaSink(surface = surface, onMainVideoRendered = { callbacks[0]++ })
        try { block(sink, surface, callbacks) } finally {
            sink.close()
            surface.release()
            texture.release()
        }
    }

    private fun decoder(sink: AndroidMediaSink, type: Int): Any = sink.javaClass
        .getDeclaredMethod("videoDecoder", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(sink, type)

    private fun releaseOutput(decoder: Any, surface: Surface, flags: Int = 0) {
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            decoder.javaClass.getDeclaredField("outputSurface").apply { isAccessible = true }
                .set(decoder, surface)
            decoder.javaClass.getDeclaredMethod("releaseVideoOutput", MediaCodec::class.java,
                Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(decoder, codec, 0, 1L, flags, true, 16)
        } finally { codec.release() }
    }

    @Implements(MediaCodec::class)
    class Codec : ShadowMediaCodec() {
        @Implementation override fun releaseOutputBuffer(index: Int, render: Boolean) = Unit
    }
}
