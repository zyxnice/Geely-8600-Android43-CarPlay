package com.shilapi.xcertplay

import android.content.Context
import android.media.AudioManager
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyEvent
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.media.AndroidMediaSink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class GeelyWheelInputTest {
    private val session = Any()
    private val gate = GeelyWheelPress<Any>()
    private var down = 1000L

    private fun key(action: Int, start: Long = down, at: Long = start, code: Int = 267,
                    repeat: Int = 0, flags: Int = 0) =
        KeyEvent(start, at, action, code, repeat, 0, 1, 565, flags)

    private fun press(owner: Any? = session) =
        gate.accept(key(KeyEvent.ACTION_DOWN), down, owner)

    private fun release(owner: Any? = session, duration: Long = 145) =
        gate.accept(key(KeyEvent.ACTION_UP, at = down + duration), down + duration, owner)

    @Test fun threeRecordedPressPairsToggleOnceEachViaTheOemParcel() {
        // 实车 rpc-keys 的三个按下时间和时长，换算为同一单调时钟的毫秒值。
        val toggles = mutableListOf<Long>()
        val listener = GeelyWheelCallback { event ->
            if (gate.accept(event, event.eventTime, session)) toggles.add(event.downTime)
        }
        for ((start, duration) in listOf(988621L to 144L, 990448L to 162L, 992179L to 142L)) {
            deliver(listener, key(KeyEvent.ACTION_DOWN, start))
            deliver(listener, key(KeyEvent.ACTION_UP, start, start + duration))
            deliver(listener, key(KeyEvent.ACTION_UP, start, start + duration))
        }
        assertEquals(listOf(988621L, 990448L, 992179L), toggles)
        assertNull(CarPlayMediaButton.forKeyCode(267))
    }

    @Test fun ignoresVolumeSourceBackArrowsAndMode() {
        for (code in listOf(24, 25, 239, 264, 265, 266, 268, 85)) {
            assertFalse(gate.accept(key(0, code = code), down, session))
            assertFalse(gate.accept(key(1, at = 1150, code = code), 1150, session))
        }
    }

    @Test fun longHoldAndFirstRepeatCannotBecomeAShortPress() {
        press()
        assertFalse(release(duration = 2000))
        down += 3000
        press()
        assertFalse(gate.accept(key(0, at = down + 100, repeat = 1), down + 100, session))
        assertFalse(release())
        down += 1000
        press()
        assertFalse(release(duration = 451))
        down += 1000
        press()
        assertTrue(release(duration = 450))
    }

    @Test fun onlyCompletePairsInOneForegroundSession() {
        assertFalse(release())
        press(null)
        assertFalse(release())
        down += 1000
        press()
        assertFalse(release(Any()))
        down += 1000
        press()
        assertFalse(release(null))
        down += 1000
        press()
        assertFalse(gate.accept(key(1, start = down + 10, at = down + 100), down + 100, session))
        down += 1000
        press()
        assertFalse(gate.accept(key(1, at = down + 150, flags = KeyEvent.FLAG_CANCELED), down + 150, session))
        down += 1000
        press()
        assertFalse(gate.accept(key(1, at = down + 150), down + 2000, session))
    }

    @Test fun modeChangeInvalidatesThePairAndLateDeliveryEvenWhenModeIsZeroAgain() {
        press()
        gate.invalidate(1070)
        assertFalse(release())
        assertFalse(gate.accept(key(0, 1010), 1100, session))
        assertFalse(gate.accept(key(1, 1010, 1180), 1180, session))
        assertFalse(gate.accept(key(0, 2000), 2000, session))
        assertTrue(gate.accept(key(1, 2000, 2140), 2140, session))
    }

    @Test fun pauseWithoutAnAudioStreamAllowsResumeButPhoneModesBlockWheelKeys() {
        val context = RuntimeEnvironment.getApplication()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val sink = AndroidMediaSink(context = context)
        val initial = audio.mode
        try {
            for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
                audio.mode = mode
                assertFalse(sink.allowsWheelMediaKey())
            }
            audio.mode = AudioManager.MODE_NORMAL
            assertTrue(sink.allowsWheelMediaKey())
        } finally {
            audio.mode = initial
            sink.close()
        }
    }

    @Test fun callbackFiltersUnrelatedKeysAndDetaches() {
        val seen = mutableListOf<Int>()
        val listener = GeelyWheelCallback { seen.add(it.keyCode) }
        for (code in listOf(24, 25, 85, 239, 267, 268)) deliver(listener, key(0, code = code))
        listener.detach()
        deliver(listener, key(1))
        assertEquals(listOf(267, 268), seen)
    }

    @Test fun confirmOnlyOnStableModeAndSessionAndCancelOnClose() {
        var mode = 0
        var active: Any? = session
        val toggles = mutableListOf<Any>()
        val input = GeelyWheelInput({ active }, { mode }) { owner, _, valid ->
            if (valid()) toggles.add(owner)
        }
        fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        fun pair() {
            advance(500)
            down = SystemClock.uptimeMillis()
            input.handle(key(0))
            advance(145)
            input.handle(key(1, at = down + 145))
        }
        for (blocked in listOf(-1, 1, 2)) {
            mode = blocked
            pair()
            mode = 0
            advance(130)
        }
        pair()
        mode = 1
        advance(130)
        mode = 0
        pair()
        input.handle(key(0, code = 268))
        pair()
        input.invalidate()
        pair()
        active = Any()
        advance(130)
        active = null
        pair()
        active = session
        pair()
        advance(100)
        assertTrue(toggles.isEmpty())
        advance(30)
        assertEquals(listOf(session), toggles)
        pair()
        input.close()
        advance(150)
        assertEquals(listOf(session), toggles)
    }

    @Test fun queuedPressExpiresOrIsRevokedEvenAfterMainThreadConfirmation() {
        val pending = mutableListOf<() -> Boolean>()
        val input = GeelyWheelInput({ session }, { 0 }) { _, _, valid -> pending.add(valid) }
        fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        fun enqueue(): () -> Boolean {
            advance(500)
            down = SystemClock.uptimeMillis()
            input.handle(key(0))
            advance(150)
            input.handle(key(1, at = down + 150))
            advance(130)
            return pending.removeAt(0).also { assertTrue(it()) }
        }
        val lostFocus = enqueue()
        input.invalidate()
        assertFalse(lostFocus())
        val delayed = enqueue()
        advance(400)
        assertFalse(delayed())
        val paused = enqueue()
        input.close()
        assertFalse(paused())
    }

    private fun deliver(listener: IBinder, event: KeyEvent) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken("android.view.IHardkeyListener")
            data.writeInt(1)
            event.writeToParcel(data, 0)
            assertTrue(listener.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY))
        } finally {
            data.recycle()
        }
    }
}
