// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import com.shilapi.xcertplay.DiPlayStep.ACTIVE
import com.shilapi.xcertplay.DiPlayStep.DONE
import com.shilapi.xcertplay.DiPlayStep.FAIL
import com.shilapi.xcertplay.DiPlayStep.TODO
import com.shilapi.xcertplay.DiPlayStep.WAIT
import com.shilapi.xcertplay.orchestration.CarPlayStatus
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
            CarPlayStatus.OpeningDataPaths, CarPlayStatus.AttachingNetwork)) {
            assertEquals("$s", listOf(DONE, ACTIVE, TODO), DiPlayHomeProgress.connecting(s))
        }
    }

    @Test fun runningStatusesActivateCarPlay() {
        for (s in listOf(CarPlayStatus.RunningWireless, CarPlayStatus.WirelessActive, CarPlayStatus.RunningControl)) {
            assertEquals("$s", listOf(DONE, DONE, ACTIVE), DiPlayHomeProgress.connecting(s))
        }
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
