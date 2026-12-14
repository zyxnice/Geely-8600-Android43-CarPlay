package com.shilapi.xcertplay.media

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.IdentityHashMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowAudioTrack

/** Drives the production focus coordinator through the OEM's self-navigation duck callback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE,
    shadows = [GeelyNoDuckFocusTest.FocusDriver::class, GeelyNoDuckFocusTest.VolumeTrack::class])
class GeelyNoDuckFocusTest {
    private lateinit var focus: AudioFocusCoordinator
    private lateinit var media: AudioTrack
    private lateinit var navigation: AudioTrack

    @Before fun setUp() {
        listeners.clear()
        volumes.clear()
        focus = AudioFocusCoordinator(RuntimeEnvironment.getApplication(), true, {}, true)
        media = track()
        navigation = track()
        focus.acquireLegacy(media, AudioChannel.MEDIA, 23)
        assertEquals(1f, volumes[media]!!, 0f)
    }

    @After fun tearDown() {
        focus.release(navigation)
        focus.release(media)
        navigation.release()
        media.release()
    }

    @Test fun radioLossAndRegainNotifyOnlyForLiveMediaFocus() {
        var gains = 0
        focus.onGeelyMediaFocusGained = { gains++ }
        assertEquals(true, focus.hasGeelyMediaFocus)
        val original = listeners[23]!!
        original.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(false, focus.hasGeelyMediaFocus)
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        listeners[11]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(false, focus.hasGeelyMediaFocus)
        assertEquals(0, gains)
        original.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        original.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(true, focus.hasGeelyMediaFocus)
        assertEquals(1, gains)
        focus.release(media)
        original.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(false, focus.hasGeelyMediaFocus)
        assertEquals(1, gains)
        focus.acquireLegacy(media, AudioChannel.MEDIA, 23)
        assertEquals(2, gains)
        original.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(true, focus.hasGeelyMediaFocus)
    }

    @Test fun returningFromOwnNavigationDoesNotReclaimKeys() {
        var gains = 0
        focus.onGeelyMediaFocusGained = { gains++ }
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        focus.release(navigation)
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, gains)
    }

    @Test fun ownNavigationKeepsMusicAndGuidanceAtTheirExistingGain() {
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        assertEquals(1f, volumes[media]!!, 0f)
        assertEquals(1f, volumes[navigation]!!, 0f)
    }

    @Test fun externalTransientLossStillMutesBothTracksDuringNavigation() {
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        listeners[11]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0f, volumes[media]!!, 0f)
        assertEquals(0f, volumes[navigation]!!, 0f)
    }

    @Test fun externalDuckWithoutNavigationAndAfterItsReleaseStillAttenuatesMusic() {
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0.2f, volumes[media]!!, 0f)
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        focus.release(navigation)
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0.2f, volumes[media]!!, 0f)
    }

    @Test fun navigationCannotRaiseMusicAlreadyAttenuatedByAnotherOwner() {
        listeners[23]!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        assertEquals(0.2f, volumes[media]!!, 0f)
    }

    @Test fun releasedNavigationLeaseCannotMuteItsReplacement() {
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        val old = listeners[11]!!
        focus.release(navigation)
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1f, volumes[navigation]!!, 0f)
    }

    @Test fun navigationAlreadyPlayingSurvivesMediaCreationAndReopening() {
        focus.release(media)
        focus.acquireLegacy(navigation, AudioChannel.NAVIGATION, 11)
        focus.acquireLegacy(media, AudioChannel.MEDIA, 23)
        assertEquals(1f, volumes[navigation]!!, 0f)
        assertEquals(1f, volumes[media]!!, 0f)
        focus.release(media)
        focus.acquireLegacy(media, AudioChannel.MEDIA, 23)
        assertEquals(1f, volumes[navigation]!!, 0f)
        assertEquals(1f, volumes[media]!!, 0f)
    }

    @Suppress("DEPRECATION")
    private fun track() = AudioTrack(AudioManager.STREAM_MUSIC, 48_000,
        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT, 8192, AudioTrack.MODE_STREAM)

    @Implements(AudioManager::class)
    class FocusDriver : ShadowAudioManager() {
        @Implementation
        override fun requestAudioFocus(listener: AudioManager.OnAudioFocusChangeListener?, streamType: Int, durationHint: Int): Int {
            listeners[streamType] = requireNotNull(listener)
            if (streamType == 11) listeners[23]?.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        @Implementation
        override fun abandonAudioFocus(listener: AudioManager.OnAudioFocusChangeListener?): Int {
            listeners.entries.removeAll { it.value === listener }
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    @Implements(AudioTrack::class)
    class VolumeTrack : ShadowAudioTrack() {
        @RealObject private lateinit var track: AudioTrack

        @Implementation fun setVolume(value: Float): Int {
            volumes[track] = value
            return AudioTrack.SUCCESS
        }
    }

    companion object {
        private val listeners = mutableMapOf<Int, AudioManager.OnAudioFocusChangeListener>()
        private val volumes = IdentityHashMap<AudioTrack, Float>()
    }
}
