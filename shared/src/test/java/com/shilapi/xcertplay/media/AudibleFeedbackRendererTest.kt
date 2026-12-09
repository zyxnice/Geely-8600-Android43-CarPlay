package com.shilapi.xcertplay.media

import android.media.AudioManager
import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioPlaybackPosition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack

/**
 * The actual wireless AAC renderer's feedback source: its own PCM writer, its own clock and the production
 * latency reader, over an AudioTrack whose head and reported latency the test sets (the platform's side).
 * Not AAC decoding and not audible playback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [AudibleFeedbackRendererTest.Track::class])
class AudibleFeedbackRendererTest {
    @Implements(AudioTrack::class)
    class Track : ShadowAudioTrack() {
        @Implementation override fun native_write_byte(data: ByteArray, offset: Int, size: Int, format: Int, blocking: Boolean): Int = size
        @Implementation override fun getPlaybackHeadPosition(): Int = head
        @Implementation override fun native_get_latency(): Int = totalLatencyMs
        companion object {
            @Volatile var head = 0
            @Volatile var totalLatencyMs = 0
        }
    }

    private val rate = 48_000
    private val capacityFrames = 24_960 // 520 ms, the H53 track
    private var opened: AudioTrack? = null

    @Before fun reset() { Track.head = 0; Track.totalLatencyMs = 0 }
    @After fun release() { opened?.release() }

    private fun renderer(audible: Boolean, totalLatencyMs: Int): Any {
        Track.totalLatencyMs = totalLatencyMs
        val context = RuntimeEnvironment.getApplication()
        val report: (String) -> Unit = {}
        val focus = Class.forName("com.shilapi.xcertplay.media.AudioFocusCoordinator").declaredConstructors
            .single { it.parameterCount == 4 }.apply { isAccessible = true }.newInstance(context, false, report, false)
        val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
        val renderer = type.declaredConstructors.single { it.parameterCount == 12 }.apply { isAccessible = true }
            .newInstance(AudioFormat(AudioCodecKind.AAC_LC, rate, 2, 102, "media"),
                false, false, 0, 0, focus, AudioManager.STREAM_MUSIC, 640, report, null, false, true)
        type.getMethod("setAudibleFeedback", Boolean::class.javaPrimitiveType).invoke(renderer, audible)
        @Suppress("DEPRECATION")
        val track = AudioTrack(AudioManager.STREAM_MUSIC, rate, android.media.AudioFormat.CHANNEL_OUT_STEREO,
            android.media.AudioFormat.ENCODING_PCM_16BIT, capacityFrames * 4, AudioTrack.MODE_STREAM)
        opened = track
        // What the renderer's own track setup does once the track exists (the setup itself needs a real
        // output device): hand over the track, then the production measurement of its output path.
        fun set(name: String, value: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
        set("track", track)
        type.getDeclaredMethod("measureOutputPath", AudioTrack::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(renderer, track, capacityFrames)
        set("fadeApplied", true); set("playbackStarted", true)
        return renderer
    }

    private fun write(renderer: Any, frames: Int, rtpSample: Long) {
        renderer.javaClass.getDeclaredMethod("writePcm", ByteArray::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, java.lang.Long::class.java).apply { isAccessible = true }
            .invoke(renderer, ByteArray(frames * 4), 0, frames * 4, rtpSample)
    }

    @Suppress("UNCHECKED_CAST")
    private fun position(renderer: Any): AudioPlaybackPosition? =
        (renderer.javaClass.getMethod("playbackPositionSource").invoke(renderer) as () -> AudioPlaybackPosition?).invoke()

    @Test fun theRendererReportsTheAudibleSampleUsingThePlatformsFigureForItsTrack() {
        val renderer = renderer(audible = true, totalLatencyMs = 620) // the 520 ms buffer + 100 ms of output path
        write(renderer, 9_600, 1_000_000)
        write(renderer, 9_600, 1_009_600)
        Track.head = 2_400
        assertNull("the mixer has taken 50 ms; none of it has left a 100 ms output path", position(renderer))
        Track.head = 14_400
        val position = position(renderer)
        assertNotNull(position)
        assertEquals("300 ms taken by the mixer, 200 ms audible", 1_000_000L + 14_400 - 4_800, position!!.rtpSample)
        assertEquals("the raw head stays in the diagnostics", 14_400L, position.playedFrames)
        assertEquals(4_800, position.outputLatencyFrames)
        assertEquals("platform:100ms", position.outputLatencyNote)
    }

    @Test fun aLostPacketIsReportedWhenItsGapIsHeard() {
        val renderer = renderer(audible = true, totalLatencyMs = 620)
        write(renderer, 9_600, 1_000_000)
        Track.head = 9_000
        write(renderer, 9_600, 5_000_000) // RTP jumps; the writer reads the head while recording the new range
        Track.head = 12_000               // the mixer is 2,400 frames into the new range
        assertEquals("the ear is still in the old range", 1_000_000L + 12_000 - 4_800, position(renderer)!!.rtpSample)
        Track.head = 14_500
        assertEquals(5_000_000L + (14_500 - 4_800 - 9_600), position(renderer)!!.rtpSample)
    }

    @Test fun aPlatformThatReportsNothingBelowTheBufferLeavesTheRawHead() {
        val renderer = renderer(audible = true, totalLatencyMs = 520)
        write(renderer, 9_600, 1_000_000)
        Track.head = 4_800
        val position = position(renderer)!!
        assertEquals(1_004_800L, position.rtpSample)
        assertEquals(0, position.outputLatencyFrames)
        assertEquals("none:total=520ms,buffer=520ms", position.outputLatencyNote)
    }

    @Test fun theComparisonSwitchRestoresTheRawHead() {
        val renderer = renderer(audible = false, totalLatencyMs = 620)
        write(renderer, 9_600, 1_000_000)
        Track.head = 4_800
        val position = position(renderer)!!
        assertEquals("exactly what 51 reported", 1_004_800L, position.rtpSample)
        assertEquals(0, position.outputLatencyFrames)
        assertEquals("off", position.outputLatencyNote)
    }
}
