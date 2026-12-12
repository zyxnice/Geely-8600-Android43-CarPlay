// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import com.shilapi.xcertplay.DiPlayStep.ACTIVE
import com.shilapi.xcertplay.DiPlayStep.DONE
import com.shilapi.xcertplay.DiPlayStep.FAIL
import com.shilapi.xcertplay.DiPlayStep.TODO
import com.shilapi.xcertplay.DiPlayStep.WAIT
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger
import org.junit.Assert.assertEquals
import org.junit.Test

/** The approved three steps are a read-only projection of the controller's real status. */
class DiPlayHomeProgressTest {
    @Test fun discoveryStatusesActivateTheFirstStep() {
        for (s in listOf(null, CarPlayStatus.StartingHotspot, CarPlayStatus.WaitingForPairedIphone,
            CarPlayStatus.WaitingForIphone, CarPlayStatus.WaitingForReenumeration)) {
            assertEquals("$s", listOf(ACTIVE, TODO, TODO), DiPlayHomeProgress.connecting(s))
        }
    }

    @Test fun linkStatusesCompleteDiscovery() {
        for (s in listOf(CarPlayStatus.BluetoothReady, CarPlayStatus.WaitingForWifiJoin,
            CarPlayStatus.RunningWireless, CarPlayStatus.OpeningDataPaths, CarPlayStatus.AttachingNetwork)) {
            assertEquals("$s", listOf(DONE, ACTIVE, TODO), DiPlayHomeProgress.connecting(s))
        }
    }

    @Test fun runningStatusesActivateCarPlay() {
        for (s in listOf(CarPlayStatus.WirelessActive, CarPlayStatus.RunningControl)) {
            assertEquals("$s", listOf(DONE, DONE, ACTIVE), DiPlayHomeProgress.connecting(s))
        }
    }

    @Test fun retriesCountOnceAndFreshRequestsResetTheSequence() {
        val progress = DiPlayHomeAttempt()
        val timeline = ConnectionTimeline(sink = {})
        for (start in listOf(Trigger.USER, Trigger.AUTO_START, Trigger.LAUNCH_INTENT, Trigger.DISPLAY_CHANGE)) {
            progress.begin(timeline.begin(start, "wifi", 0))
            assertEquals(1, progress.number)
            progress.advance(CarPlayStatus.BluetoothReady, true)
            val retry = timeline.begin(Trigger.RETRY_AFTER_LOSS, "wifi", 1)
            progress.begin(retry)
            assertEquals(0, progress.step)
            progress.advance(CarPlayStatus.BluetoothReady, true)
            progress.begin(retry)
            assertEquals(1, progress.step)
            assertEquals(2, progress.number)
            progress.begin(timeline.begin(Trigger.USER_RETRY, "wifi", 2))
            assertEquals(3, progress.number)
        }
        progress.reset()
        assertEquals(1, progress.number)
        assertEquals(0, progress.step)
    }

    @Test fun failureMarksTheStepTheLastRealProgressReached() {
        assertEquals(listOf(FAIL, TODO, TODO), DiPlayHomeProgress.failed(null))
        assertEquals(listOf(DONE, FAIL, TODO), DiPlayHomeProgress.failed(CarPlayStatus.OpeningDataPaths))
        assertEquals(listOf(DONE, DONE, FAIL), DiPlayHomeProgress.failed(CarPlayStatus.RunningControl))
        // a Failed status itself carries no progress: it never advances the failed step
        assertEquals(listOf(FAIL, TODO, TODO), DiPlayHomeProgress.failed(CarPlayStatus.Failed("x")))
    }

    @Test fun unlockWaitsOnTheLinkStepWherePairingHappens() {
        // CarPlayStatus.Pairing is part of the link step; the link is not done while the phone is asked
        assertEquals(DiPlayHomeProgress.LINK, DiPlayHomeProgress.stepOf(CarPlayStatus.Pairing))
        assertEquals(listOf(DONE, WAIT, TODO), DiPlayHomeProgress.unlock())
    }
}
