// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger

/**
 * Maps the controller's real CarPlayStatus onto the approved three steps (发现 iPhone · 建立连接 · 启动
 * CarPlay). UI derivation only: it reads statuses, it never drives the controller.
 */
internal object DiPlayHomeProgress {
    const val DISCOVER = 0
    const val LINK = 1
    const val CARPLAY = 2

    fun stepOf(status: CarPlayStatus?, wireless: Boolean = false): Int = when (status) {
        null,
        CarPlayStatus.DiscoveringMfi, CarPlayStatus.WaitingForMfi, CarPlayStatus.RequestingMfiPermission,
        CarPlayStatus.MfiReady, CarPlayStatus.StartingHotspot, is CarPlayStatus.HotspotReady,
        CarPlayStatus.WaitingForPairedIphone, CarPlayStatus.ConnectingBluetooth,
        CarPlayStatus.DiscoveringIphone, CarPlayStatus.WaitingForIphone, CarPlayStatus.RequestingIphonePermission,
        CarPlayStatus.WaitingForReenumeration, CarPlayStatus.SelectingConfiguration,
        CarPlayStatus.ControlEnded, is CarPlayStatus.Failed -> DISCOVER
        CarPlayStatus.BluetoothReady, CarPlayStatus.WirelessIdentified, CarPlayStatus.WirelessAuthenticated,
        CarPlayStatus.WaitingForWifiJoin, CarPlayStatus.OpeningDataPaths, CarPlayStatus.Pairing,
        CarPlayStatus.ConnectingControl -> LINK
        // Wi-Fi attaches the car interface before Bluetooth. The phone hasn't been found yet.
        CarPlayStatus.AttachingNetwork -> if (wireless) DISCOVER else LINK
        // The Bluetooth control loop starts before identification and Wi-Fi association.
        CarPlayStatus.RunningWireless -> LINK
        CarPlayStatus.WirelessActive, CarPlayStatus.RunningControl -> CARPLAY
    }

    /** Steps while connecting: everything before the current step is done, the current one is active. */
    fun connecting(status: CarPlayStatus?): List<DiPlayStep> = progress(stepOf(status), DiPlayStep.ACTIVE)

    /**
     * Unlock / trust prompt (CarPlayStatus.Pairing). Pairing belongs to the link step, so the wait is shown
     * there (the approved sample waits on the last step; marking the link done would overstate progress).
     */
    fun unlock(): List<DiPlayStep> = progress(LINK, DiPlayStep.WAIT)

    /** Failure marks the step the last real progress status had reached. */
    fun failed(lastProgress: CarPlayStatus?): List<DiPlayStep> = progress(stepOf(lastProgress), DiPlayStep.FAIL)

    fun pairing(): List<DiPlayStep> = listOf(DiPlayStep.TODO, DiPlayStep.TODO, DiPlayStep.TODO)

    fun progress(at: Int, mark: DiPlayStep) = List(3) { i ->
        when {
            i < at -> DiPlayStep.DONE
            i == at -> mark
            else -> DiPlayStep.TODO
        }
    }
}

/** Main-thread presentation only. A delayed reconnect can be revoked before it starts. */
internal class DiPlayHomeAttempt {
    private var owner: ConnectionTimeline.Attempt? = null
    var number = 1
        private set
    var step = DiPlayHomeProgress.DISCOVER
        private set

    fun reset() {
        owner = null
        number = 1
        step = DiPlayHomeProgress.DISCOVER
    }

    fun begin(attempt: ConnectionTimeline.Attempt) {
        if (attempt === owner) return
        owner = attempt
        number = when (attempt.trigger) {
            Trigger.USER_RETRY, Trigger.RETRY_AFTER_LOSS, Trigger.INTERNAL_RETRY -> number + 1
            else -> 1
        }
        step = DiPlayHomeProgress.DISCOVER
    }

    fun advance(status: CarPlayStatus?, wireless: Boolean) {
        // RECORD clears the raw status and late handshake callbacks can follow the main stream.
        step = maxOf(step, DiPlayHomeProgress.stepOf(status, wireless))
    }

    fun mainStreamStarted() {
        step = DiPlayHomeProgress.CARPLAY
    }

    fun steps(mark: DiPlayStep = DiPlayStep.ACTIVE) = DiPlayHomeProgress.progress(step, mark)
}
