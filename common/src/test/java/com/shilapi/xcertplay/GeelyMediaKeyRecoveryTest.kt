package com.shilapi.xcertplay

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.RemoteControlClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [GeelyMediaKeyRecoveryTest.MediaButtons::class])
class GeelyMediaKeyRecoveryTest {
    private val first = Any()
    private var session: Any? = first
    private var focused = false
    private var allowed = true
    private val restored = mutableListOf<Any>()
    private val recovery = GeelyMediaKeyRecovery({ session }, { focused }, { allowed }) { restored.add(it) }

    @Test fun foregroundAndFocusCanReturnInEitherOrder() {
        recovery.onProjection(first)
        assertEquals(0, restored.size)
        focused = true
        recovery.onFocusGained(first)
        assertEquals(listOf(first), restored)
        recovery.onProjection(null)
        recovery.onFocusGained(first)
        assertEquals(listOf(first), restored)
        recovery.onProjection(first)
        recovery.onProjection(first)
        assertEquals(listOf(first, first), restored)
    }

    @Test fun voiceEndingRestoresOnceWithoutAnotherFocusChange() {
        focused = true
        allowed = false
        recovery.onProjection(first)
        recovery.retryIfPending()
        assertEquals(0, restored.size)
        allowed = true
        recovery.retryIfPending()
        recovery.retryIfPending()
        assertEquals(listOf(first), restored)
    }

    @Test fun pendingRecoveryCannotOutliveFocusedProjectionOrCrossSessions() {
        focused = true
        allowed = false
        recovery.onProjection(first)
        recovery.onProjection(null)
        allowed = true
        recovery.retryIfPending()
        allowed = false
        recovery.onProjection(first)
        focused = false
        allowed = true
        recovery.retryIfPending()
        focused = true
        recovery.retryIfPending()
        val second = Any()
        session = second
        recovery.onFocusGained(first)
        assertEquals(0, restored.size)
        recovery.onProjection(second)
        recovery.onFocusGained(first)
        assertEquals(listOf(second), restored)
    }

    // 复现 H53 AudioService 的同一 PendingIntent 移至栈顶语义。只替代平台分发，注册走生产路径。
    @Implements(AudioManager::class)
    class MediaButtons : ShadowAudioManager() {
        @Implementation
        fun registerMediaButtonEventReceiver(receiver: PendingIntent) {
            receivers.remove(receiver)
            receivers.add(receiver)
        }

        @Implementation
        fun registerRemoteControlClient(client: RemoteControlClient) {
            clients.add(client)
        }
    }

    @Test fun returningFromRadioMovesExistingMediaIntentToTopWithoutNewClient() {
        val app = RuntimeEnvironment.getApplication()
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val radio = PendingIntent.getBroadcast(app, 1, Intent("radio"), 0)
        val keys = CarPlayMediaKeys
        val register = keys.javaClass.getDeclaredMethod("registerLegacyMediaButtons", Context::class.java)
            .apply { isAccessible = true }
        val release = keys.javaClass.getDeclaredMethod("unregisterLegacyMediaButtons")
            .apply { isAccessible = true }
        try {
            register.invoke(keys, app)
            val original = receivers.single()
            audio.registerMediaButtonEventReceiver(radio)
            assertSame(radio, receivers.last())
            register.invoke(keys, app)
            assertSame(original, receivers.last())
            assertEquals(2, receivers.size)
            assertEquals(1, clients.size)
        } finally {
            release.invoke(keys)
            receivers.clear()
            clients.clear()
        }
    }

    companion object {
        private val receivers = mutableListOf<PendingIntent>()
        private val clients = mutableListOf<RemoteControlClient>()
    }
}
