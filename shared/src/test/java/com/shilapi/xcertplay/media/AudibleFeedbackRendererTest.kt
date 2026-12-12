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
        @Implementation override fun native_write_byte(data: ByteArray, offset: Int, size: Int, format: Int, blocking: Boolean): Int {
            val count = minOf(size, writes.pollFirst() ?: size)
            if (count > 0) capture?.write(data, offset, count)
            return count
        }
        @Implementation override fun getPlaybackHeadPosition(): Int = head
        @Implementation override fun native_get_latency(): Int = totalLatencyMs
        /** The native track's current frame count; a rebuilt native track can report a larger one. */
        @Implementation fun getBufferSizeInFrames(): Int = capacityReads.removeFirstOrNull() ?: capacity
        companion object {
            var capture: java.io.ByteArrayOutputStream? = null
            val writes = java.util.ArrayDeque<Int>()
            @Volatile var head = 0
            @Volatile var totalLatencyMs = 0
            @Volatile var capacity = 24_960
            /** Values handed out before [capacity], one per read: a track changing under the reader. */
            val capacityReads = java.util.concurrent.ConcurrentLinkedDeque<Int>()
            private fun java.util.concurrent.ConcurrentLinkedDeque<Int>.removeFirstOrNull(): Int? = pollFirst()
        }
    }

    private val rate = 48_000
    private val capacityFrames = 24_960 // 520 ms, the H53 track
    private var opened: AudioTrack? = null

    @Before fun reset() { Track.head = 0; Track.totalLatencyMs = 0; Track.capacity = capacityFrames; Track.capacityReads.clear() }
    @After fun release() {
        Track.capture = null
        Track.writes.clear()
        opened?.release()
    }

    /** The time the renderer tells its clock when [heldTime] is set; otherwise it uses the real monotonic time. */
    @Volatile private var now = 5_000_000_000L

    private fun renderer(audible: Boolean, totalLatencyMs: Int, heldTime: Boolean = true): Any {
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
        type.getDeclaredMethod("measureOutputPath", AudioTrack::class.java)
            .apply { isAccessible = true }.invoke(renderer, track)
        if (heldTime) { val held: () -> Long = { now }; set("monotonicNanos", held) }
        set("fadeApplied", true); set("playbackStarted", true)
        set("mappedChannel", AudioChannel.MEDIA) // what the track setup records for a type-102 media stream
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

    @Test fun firstBurstCanStartTheH53MixerWithoutReportingPaddingAsMusic() {
        val renderer = renderer(audible = true, totalLatencyMs = 680)
        val type = renderer.javaClass
        fun set(name: String, value: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
        set("playbackStarted", false)
        set("startThresholdBytes", 57_600)
        val startup = H53AacStartup.create(true, 18, true, rate, 300, capacityFrames, 57_600)!!
        startup.received(now - 390_000_000L)
        set("aacStartup", startup)
        val bytes = java.io.ByteArrayOutputStream()
        Track.capture = bytes
        val music = ByteArray(22 * 1024 * 4) { (it % 127 + 1).toByte() }
        val write = type.getDeclaredMethod("writePcm", ByteArray::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, java.lang.Long::class.java).apply { isAccessible = true }
        repeat(22) { write.invoke(renderer, music, it * 4096, 4096, 1024L * (it + 1)) }
        // A zero write in the prefix, then one failed write and a short write in the music.
        Track.writes.addAll(listOf(0, 2048, 2048, 2048, 2048, 1536, -1, 512))
        now += 260_000_000L
        type.getDeclaredMethod("maintainPlaybackBuffer").apply { isAccessible = true }.invoke(renderer)
        assertEquals("H53 mixer waits until the native track is full", capacityFrames * 4, bytes.size())
        assertEquals(0, Track.writes.size)
        val prefix = capacityFrames - music.size / 4
        org.junit.Assert.assertArrayEquals(ByteArray(prefix * 4) + music, bytes.toByteArray())
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, opened!!.playState)
        Track.head = prefix + 7680
        assertNull(position(renderer))
        Track.head += 48
        assertEquals(1072L, position(renderer)!!.rtpSample)
        write.invoke(renderer, music, 0, 4096, 23L * 1024)
        assertEquals(capacityFrames * 4 + 4096, bytes.size())
        Track.head = capacityFrames + 480
        assertEquals(23L * 1024 + 480 - 7680, position(renderer)!!.rtpSample)
    }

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

    private fun maintainPlaybackBuffer(renderer: Any) =
        renderer.javaClass.getDeclaredMethod("maintainPlaybackBuffer").apply { isAccessible = true }.invoke(renderer)

    private fun playState(): Int = opened!!.playState

    /** Independent review P2-1: the head stops at the end of what was written, the tail is still on its way out. */
    @Test fun afterTheBufferRunsDryTheReportedPositionReachesTheEndOfWhatWasPlayed() {
        val renderer = renderer(audible = true, totalLatencyMs = 620, heldTime = false)
        opened!!.play()
        write(renderer, 9_600, 1_000_000)
        Track.head = 9_600                       // the mixer has taken everything that was written
        maintainPlaybackBuffer(renderer)         // the production rebuffer check pauses the drained track
        assertEquals(AudioTrack.PLAYSTATE_PAUSED, playState())
        Thread.sleep(150)                        // longer than the 100 ms output path
        assertEquals("the last frame taken has been heard", 1_009_600L, position(renderer)!!.rtpSample)
        Thread.sleep(20)
        assertEquals("and the position holds there", 1_009_600L, position(renderer)!!.rtpSample)
    }

    @Test fun aNewRangeAfterADryBufferIsNotReportedThroughTheOldTail() {
        val renderer = renderer(audible = true, totalLatencyMs = 620, heldTime = false)
        opened!!.play()
        write(renderer, 9_600, 1_000_000)
        Track.head = 9_600
        maintainPlaybackBuffer(renderer)
        Thread.sleep(150)
        write(renderer, 9_600, 5_000_000)        // music resumes at a new RTP position; the head has not moved
        Track.head = 9_600 + 2_400               // 50 ms of the new range taken, none of it audible yet
        assertEquals("still the end of the old range, not a second pass through its last 50 ms",
            1_009_600L, position(renderer)!!.rtpSample)
    }

    /** Independent review P2-2: the same Java AudioTrack, its native track rebuilt with a larger buffer. */
    @Test fun aNativeTrackRebuiltWithALargerBufferIsNotMistakenForOutputPath() {
        val renderer = renderer(audible = true, totalLatencyMs = 620) // 520 ms buffer + 100 ms output path
        write(renderer, 96_000, 1_000_000)
        Track.head = 48_000
        assertEquals("platform:100ms", position(renderer)!!.outputLatencyNote)
        Track.capacity = 38_400                  // 800 ms after the rebuild
        Track.totalLatencyMs = 900               // the platform's total follows: 800 ms + the same 100 ms
        Track.head = 57_600
        val position = position(renderer)!!
        assertEquals("the output path is still 100 ms", "platform:100ms", position.outputLatencyNote)
        assertEquals(4_800, position.outputLatencyFrames)
        assertEquals(1_000_000L + 57_600 - 4_800, position.rtpSample)
    }

    @Test fun halfwayThroughTheOutputPathHalfOfTheTailHasBeenHeard() {
        val renderer = renderer(audible = true, totalLatencyMs = 620)
        opened!!.play()
        write(renderer, 9_600, 1_000_000)
        Track.head = 9_600
        maintainPlaybackBuffer(renderer)         // paused at `now`
        assertEquals(1_004_800L, position(renderer)!!.rtpSample)
        now += 50_000_000L
        assertEquals(1_007_200L, position(renderer)!!.rtpSample)
        now += 50_000_000L
        assertEquals(1_009_600L, position(renderer)!!.rtpSample)
        now += 10_000_000_000L
        assertEquals("never past what the mixer took", 1_009_600L, position(renderer)!!.rtpSample)
    }

    @Test fun aRefillOfTheSameRangeIsHeardOneOutputPathAfterTheHeadMovesAgain() {
        val renderer = renderer(audible = true, totalLatencyMs = 620)
        opened!!.play()
        write(renderer, 9_600, 1_000_000)
        Track.head = 9_600
        maintainPlaybackBuffer(renderer)         // the only observation of the stall: the pause itself
        now += 400_000_000L
        write(renderer, 9_600, 1_009_600)        // the same RTP range continues
        Track.head = 9_600 + 960
        now += 20_000_000L
        assertEquals("the refill has been taken for 20 ms and is not out yet", 1_009_600L, position(renderer)!!.rtpSample)
        Track.head = 9_600 + 9_600
        now += 180_000_000L
        assertEquals(1_009_600L + 9_600 - 4_800, position(renderer)!!.rtpSample)
    }

    @Test fun aFrameCountThatChangesUnderTheReaderIsNotCombinedWithTheOtherTracksTotal() {
        val renderer = renderer(audible = true, totalLatencyMs = 620)
        write(renderer, 96_000, 1_000_000)
        Track.head = 48_000
        assertEquals("platform:100ms", position(renderer)!!.outputLatencyNote)
        // The native track is rebuilt between the two frame-count reads, both times the reader tries.
        Track.capacity = 38_400
        Track.totalLatencyMs = 900
        Track.capacityReads.addAll(listOf(24_960, 38_400, 24_960, 38_400))
        Track.head = 52_800
        val unsettled = position(renderer)!!
        assertEquals("buffer_changing", unsettled.outputLatencyNote)
        assertEquals(0, unsettled.outputLatencyFrames)
        // One inconsistent pair, then a settled track: the second attempt is used.
        Track.capacityReads.addAll(listOf(24_960, 38_400))
        Track.head = 57_600
        assertEquals("platform:100ms", position(renderer)!!.outputLatencyNote)
    }

    @Test fun aTrackWhoseFrameCountCannotBeReadContributesNothing() {
        val renderer = renderer(audible = true, totalLatencyMs = 620)
        write(renderer, 96_000, 1_000_000)
        Track.capacity = 0
        Track.head = 48_000
        val position = position(renderer)!!
        assertEquals(0, position.outputLatencyFrames)
        assertEquals("a named fallback, not a platform figure: ${position.outputLatencyNote}", false,
            position.outputLatencyNote.startsWith("platform"))
        assertEquals("the raw head", 1_048_000L, position.rtpSample)
    }
}
