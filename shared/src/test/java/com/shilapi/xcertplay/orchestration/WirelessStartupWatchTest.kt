package com.shilapi.xcertplay.orchestration

import android.os.Handler
import android.os.Looper
import com.shilapi.xcertplay.orchestration.WirelessStartupWatch.Step
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class WirelessStartupWatchTest {
    private var generation = 1
    private val alerts = mutableListOf<String>()
    private val watch = WirelessStartupWatch(Handler(Looper.getMainLooper()), { it == generation }) { alerts.add(it) }
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun phoneNotAvailableSuspendsTimeoutUntilPhoneReturns() {
        watch.progress(1, Step.AUTHENTICATED)
        watch.availability(1, false)
        watch.progress(1, Step.CONFIG)
        advance(180_000)
        assertTrue(alerts.isEmpty())
        watch.availability(1, true)
        advance(59_999)
        assertFalse(watch.stalled())
        advance(1)
        assertTrue(watch.stalled())
        assertEquals(listOf("AVAILABLE"), alerts)
    }

    @Test fun onlyNewMilestonesExtendBringUpAndOlderRunsCannotCancel() {
        watch.progress(1, Step.BLUETOOTH)
        advance(30_000)
        generation++
        watch.progress(2, Step.LINK)
        advance(31_000)
        watch.rendered(1)
        watch.availability(1, false)
        watch.progress(2, Step.LINK)
        assertFalse(watch.stalled())
        advance(29_000)
        assertEquals(listOf("LINK"), alerts)
        watch.progress(2, Step.IDENTIFIED)
        assertFalse(watch.stalled())
        advance(60_000)
        assertEquals(listOf("LINK", "IDENTIFIED"), alerts)
    }

    @Test fun replacementAfterDisplayOrStallGetsItsOwnDeadline() {
        watch.replacement(1)
        watch.rendered(1)
        watch.progress(1, Step.TUNNEL)
        advance(90_000)
        assertTrue(alerts.isEmpty())
        watch.replacement(1)
        advance(60_000)
        assertTrue(watch.stalled())
        watch.replacement(1)
        assertFalse(watch.stalled())
        advance(60_000)
        assertEquals(listOf("RECORD", "RECORD"), alerts)
    }
}
