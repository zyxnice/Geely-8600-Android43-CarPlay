package com.shilapi.xcertplay.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.view.Surface
import com.shilapi.xcertplay.compat.GeelyMediaOptions
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec

/**
 * The real video decoder's output drain in front of a scripted codec: which decoded pictures it hands
 * to the Surface and in what order. The codec, the Surface queue and the display are not real here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [VideoOutputDrainPacingTest.Codec::class])
class VideoOutputDrainPacingTest {
    private val opened = ArrayList<Closeable>()
    private val surface = Surface(SurfaceTexture(1))
    private val longPeriod = 5_000_000_000L // keeps "the display is still busy" independent of host timing

    @Before fun reset() { script.clear(); released.clear(); closeAfterDequeues = null; dequeues = 0; failReleaseOf = -1 }

    @After fun tearDown() { opened.forEach { runCatching { it.close() } }; surface.release() }

    @Test fun aPairDecodedTogetherIsShownInOrderWhileTheDisplayQueueIsEmpty() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        pass(decoder, picture(3), picture(5))
        assertEquals(listOf(3 to true, 5 to true), released)
        assertEquals(0L, counter(decoder, "superseded"))
        assertEquals(1L, counter(decoder, "paced"))
    }

    @Test fun aSecondPairBeforeTheDisplayHasCaughtUpShowsOnlyItsNewestPicture() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        pass(decoder, picture(3), picture(5))
        released.clear()
        pass(decoder, picture(1), picture(2))
        assertEquals(listOf(1 to false, 2 to true), released)
        assertEquals(1L, counter(decoder, "superseded"))
        assertEquals(1L, counter(decoder, "paced"))
    }

    @Test fun ofThreeDecodedTogetherTheOldestIsStillReturnedUnrendered() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        pass(decoder, picture(1), picture(2), picture(3))
        assertEquals(listOf(1 to false, 2 to true, 3 to true), released)
        assertEquals(1L, counter(decoder, "superseded"))
    }

    @Test fun aPredecessorPastTheStaleFrameBoundIsNotShown() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        pass(decoder, picture(1, ageNs = 400_000_000L), picture(2))
        assertEquals(listOf(1 to false, 2 to true), released)
    }

    @Test fun withoutADisplayPeriodOnlyTheNewestPictureOfAPassIsShownAsOn51() {
        val decoder = decoder(displayPeriodNs = 0L)
        pass(decoder, picture(3), picture(5))
        assertEquals(listOf(3 to false, 5 to true), released)
        assertEquals(1L, counter(decoder, "superseded"))
        assertEquals(0L, counter(decoder, "paced"))
        released.clear()
        pass(decoder, picture(1), picture(2), picture(4))
        assertEquals(listOf(1 to false, 2 to false, 4 to true), released)
    }

    @Test fun configurationAndEmptyEndOfStreamBuffersNeitherRenderNorTakeAPicturesPlace() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        pass(decoder, picture(1), Output(2, nowUs(), MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 20), picture(3),
            Output(4, nowUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM, 0))
        assertEquals(listOf(2 to false, 4 to false, 1 to true, 3 to true), released)
    }

    @Test fun aDecoderClosedInTheMiddleOfAPassReturnsBothHeldPicturesWithoutRendering() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        script.add(picture(1)); script.add(picture(2)); script.add(picture(3))
        closeAfterDequeues = 2 to (decoder as Closeable)
        drain(decoder)
        assertEquals(listOf(1 to false, 2 to false), released)
        assertEquals("the third output was never taken from the codec", 1, script.size)
        assertEquals(0L, counter(decoder, "paced"))
    }

    /** Independent review P2: the policy allowed the predecessor, the decoder's own render gate refused it. */
    @Test fun aPredecessorTheRecoveryGateRefusesIsNotCountedAsShown() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        val policy = decoder.javaClass.getDeclaredField("recoveryPolicy").apply { isAccessible = true }.get(decoder) as VideoRecoveryPolicy
        policy.onRendered()
        assertEquals(VideoRecoveryPolicy.Action.KEEP_DECODER, policy.begin(referenceGap = true, decoderAvailable = true))
        val keyFramePtsUs = nowUs()
        policy.onKeyFrameQueued(keyFramePtsUs, System.nanoTime())
        // An output from before the recovery keyframe and the keyframe itself, decoded together.
        pass(decoder, Output(1, keyFramePtsUs - 40_000, 0, 1000), Output(2, keyFramePtsUs, 0, 1000))
        assertEquals(listOf(1 to false, 2 to true), released)
        assertEquals("no extra picture reached the Surface", 0L, counter(decoder, "paced"))
        assertEquals("it was returned unrendered behind a newer picture", 1L, counter(decoder, "superseded"))
        assertEquals(2L, counter(decoder, "decoded"))
        assertEquals(1L, counter(decoder, "rendered"))
    }

    @Test fun aPredecessorIsNotCountedAsShownWhenThereIsNoSurfaceToShowItOn() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        decoder.javaClass.getDeclaredField("outputSurface").apply { isAccessible = true }.set(decoder, null)
        pass(decoder, picture(1), picture(2))
        assertEquals(listOf(1 to false, 2 to false), released)
        assertEquals(0L, counter(decoder, "paced"))
        assertEquals(0L, counter(decoder, "rendered"))
    }

    @Test fun aPredecessorWhoseReleaseFailsIsNotCountedAsShown() {
        val decoder = decoder(displayPeriodNs = longPeriod)
        failReleaseOf = 1
        script.add(picture(1)); script.add(picture(2))
        try { drain(decoder); org.junit.Assert.fail("the codec failure reaches the worker") } catch (expected: java.lang.reflect.InvocationTargetException) {
            assertEquals("codec closed", expected.targetException.message)
        }
        assertEquals("the failed index was tried once and the newer one left to codec teardown", listOf(1 to true), released)
        assertEquals(0L, counter(decoder, "paced"))
        failReleaseOf = -1
        released.clear()
        // Nothing reached the Surface in the failed pass, so the display is still estimated idle.
        pass(decoder, picture(3), picture(4))
        assertEquals(listOf(3 to true, 4 to true), released)
        assertEquals("only the picture that was really shown is counted", 1L, counter(decoder, "paced"))
    }

    @Test fun theSinkGivesOnlyTheMainScreenDecoderTheDisplayPeriodAndTheSwitchTurnsItOff() {
        val context: Context = RuntimeEnvironment.getApplication()
        fun period(paced: Boolean, type: Int, label: String?): Long {
            val sink = AndroidMediaSink(surface = surface, context = context,
                performance = GeelyMediaOptions(stage = "B"), pacedVideoOutput = paced)
            opened.add(Closeable { sink.close() })
            val made = sink.javaClass.getDeclaredMethod("newVideoDecoder", Int::class.javaPrimitiveType,
                Surface::class.java, String::class.java).apply { isAccessible = true }.invoke(sink, type, surface, label)
            opened.add(made as Closeable)
            val pacing = made.javaClass.getDeclaredField("pacing").apply { isAccessible = true }.get(made) as VideoOutputPacing
            return pacing.periodMicros
        }
        val expected = VideoOutputPacing.periodNs(60f) / 1000 // Robolectric's default display
        assertEquals(expected, period(paced = true, type = 110, label = null))
        assertEquals("the HUD output keeps its behaviour", 0L, period(paced = true, type = 111, label = null))
        assertEquals("a mirror of the main stream keeps its behaviour", 0L, period(paced = true, type = 110, label = " mirror"))
        assertEquals("the comparison switch", 0L, period(paced = false, type = 110, label = null))
    }

    private fun nowUs() = System.nanoTime() / 1000
    private fun picture(index: Int, ageNs: Long = 40_000_000L) = Output(index, (System.nanoTime() - ageNs) / 1000, 0, 1000)

    private fun pass(decoder: Any, vararg outputs: Output) {
        script.addAll(outputs)
        drain(decoder)
        assertEquals("the pass took every scripted output", 0, script.size)
    }

    private fun drain(decoder: Any) {
        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            decoder.javaClass.getDeclaredMethod("drainOutput", MediaCodec::class.java).apply { isAccessible = true }
                .invoke(decoder, codec)
        } finally {
            codec.release()
        }
    }

    private fun counter(decoder: Any, name: String): Long {
        val pipeline = decoder.javaClass.getDeclaredField("pipeline").apply { isAccessible = true }.get(decoder)
        return pipeline.javaClass.getDeclaredField(name).apply { isAccessible = true }.getLong(pipeline)
    }

    private fun decoder(displayPeriodNs: Long): Any {
        val type = Class.forName("com.shilapi.xcertplay.media.VideoDecoder")
        val requestKeyFrame: () -> Unit = {}
        val report: (String) -> Unit = {}
        val made = type.declaredConstructors.single { it.parameterCount == 13 }.apply { isAccessible = true }
            .newInstance(110, surface, 1280, 720, false, requestKeyFrame, report, null as String?,
                GeelyMediaOptions(stage = "B"), null as File?, null as AtomicLong?, null as (() -> Unit)?, displayPeriodNs)
        opened.add(made as Closeable)
        return made
    }

    class Output(val index: Int, val presentationTimeUs: Long, val flags: Int, val size: Int)

    @Implements(MediaCodec::class)
    class Codec : ShadowMediaCodec() {
        @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            val next = script.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
            dequeues++
            closeAfterDequeues?.let { (count, decoder) -> if (dequeues == count) decoder.close() }
            info.set(0, next.size, next.presentationTimeUs, next.flags)
            return next.index
        }

        @Implementation override fun releaseOutputBuffer(index: Int, render: Boolean) {
            released.add(index to render)
            if (index == failReleaseOf) throw IllegalStateException("codec closed")
        }
    }

    companion object {
        private val script = ArrayDeque<Output>()
        private val released = ArrayList<Pair<Int, Boolean>>()
        private var closeAfterDequeues: Pair<Int, Closeable>? = null
        private var dequeues = 0
        private var failReleaseOf = -1
    }
}
