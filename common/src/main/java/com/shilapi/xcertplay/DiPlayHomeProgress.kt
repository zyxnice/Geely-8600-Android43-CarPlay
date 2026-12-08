// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.CarPlayStatus

/**
 * Maps the controller's real CarPlayStatus onto the approved three steps (发现 iPhone · 建立连接 · 启动
 * CarPlay). UI derivation only: it reads statuses, it never drives the controller.
 */
internal object DiPlayHomeProgress {
    const val DISCOVER = 0
    const val LINK = 1
    const val CARPLAY = 2

    fun stepOf(status: CarPlayStatus?): Int = when (status) {
        null,
        CarPlayStatus.DiscoveringMfi, CarPlayStatus.WaitingForMfi, CarPlayStatus.RequestingMfiPermission,
        CarPlayStatus.MfiReady, CarPlayStatus.StartingHotspot, is CarPlayStatus.HotspotReady,
        CarPlayStatus.WaitingForPairedIphone, CarPlayStatus.ConnectingBluetooth,
        CarPlayStatus.DiscoveringIphone, CarPlayStatus.WaitingForIphone, CarPlayStatus.RequestingIphonePermission,
        CarPlayStatus.WaitingForReenumeration, CarPlayStatus.SelectingConfiguration,
        CarPlayStatus.ControlEnded, is CarPlayStatus.Failed -> DISCOVER
        CarPlayStatus.BluetoothReady, CarPlayStatus.WirelessIdentified, CarPlayStatus.WirelessAuthenticated,
        CarPlayStatus.WaitingForWifiJoin, CarPlayStatus.OpeningDataPaths, CarPlayStatus.Pairing,
        CarPlayStatus.ConnectingControl, CarPlayStatus.AttachingNetwork -> LINK
        CarPlayStatus.RunningWireless, CarPlayStatus.WirelessActive, CarPlayStatus.RunningControl -> CARPLAY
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

    private fun progress(at: Int, mark: DiPlayStep) = List(3) { i ->
        when {
            i < at -> DiPlayStep.DONE
            i == at -> mark
            else -> DiPlayStep.TODO
        }
    }
}
