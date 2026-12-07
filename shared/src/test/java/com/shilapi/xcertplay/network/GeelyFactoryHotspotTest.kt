package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeelyFactoryHotspotTest {
    private fun info(channel: Int = 6, frequency: Int? = 2437) = WirelessHotspotInfo(
        ssid = "Geely", passphrase = "test-only", security = com.shilapi.xcertplay.transport.Iap2WirelessSecurity.WPA_WPA2,
        channel = channel, frequencyMHz = frequency, bssid = "a4:04:50:6e:48:07",
        interfaceName = "wlan0", hostAddress = null, bandLabel = "2.4 GHz", backend = WirelessHotspotBackend.MANUAL_HOTSPOT,
    )

    @Test fun rootOracleWinsOverStaleOrMissingWextForPhoneAdvertisement() {
        for (observed in listOf(info(), info(0, null))) {
            val prepared = GeelyFactoryHotspot.radioFromPreparation(observed, "READY:149")
            assertEquals(149, prepared.channel)
            assertEquals(5745, prepared.frequencyMHz)
            assertEquals("5 GHz", prepared.bandLabel)
            assertEquals(observed.ssid, prepared.ssid)
            assertEquals(observed.passphrase, prepared.passphrase)
            assertEquals(observed.interfaceName, prepared.interfaceName)
        }
    }

    @Test fun failedFiveGhzPreservesTheRootConfirmedOriginalChannel() {
        val prepared = GeelyFactoryHotspot.radioFromPreparation(info(149, 5745), "FALLBACK:6:switch_failed")
        assertEquals(6, prepared.channel)
        assertEquals(2437, prepared.frequencyMHz)
        assertEquals("2.4 GHz", prepared.bandLabel)
        val original = info()
        assertTrue(original === GeelyFactoryHotspot.radioFromPreparation(original, "UNAVAILABLE"))
    }

    @Test fun onlyOptedInExactFirmwareCanUseTheFactoryPath() {
        val display = "06.03.08600.H53.00060"
        assertTrue(GeelyFactoryHotspot.matches(18, "C3ALFUS", display, true))
        assertFalse(GeelyFactoryHotspot.matches(18, "C3ALFUS", display, false))
        assertFalse(GeelyFactoryHotspot.matches(18, "C3ALFUS", "$display.1", true))
        assertFalse(GeelyFactoryHotspot.matches(18, "another-board", display, true))
        assertFalse(GeelyFactoryHotspot.matches(19, "C3ALFUS", display, true))
    }

    @Test fun stationOffIsQueuedBeforeApAndDoesNotToggleAnIdleStation() {
        val actions = mutableListOf<String>()
        fun start(stationActive: Boolean) = requestGeelySavedAp(
            stationActive = stationActive,
            cancelled = { false },
            setStationEnabled = { actions.add("station=$it") },
            enableSavedAp = { actions.add("saved-ap") },
            restoreFailure = { error("Unexpected restore failure") },
        )
        assertTrue(start(true))
        assertEquals(listOf("station=false", "saved-ap"), actions)
        actions.clear()
        assertTrue(start(false))
        assertEquals(listOf("saved-ap"), actions)
    }

    @Test fun rejectionOrCancellationBeforeApRestoresStationButNeverStartsTwice() {
        for (cancelAfterStationOff in listOf(false, true)) {
            val actions = mutableListOf<String>()
            val accepted = requestGeelySavedAp(
                stationActive = true,
                cancelled = { cancelAfterStationOff && actions.isNotEmpty() },
                setStationEnabled = { actions.add("station=$it") },
                enableSavedAp = { actions.add("saved-ap"); false },
                restoreFailure = { error("Unexpected restore failure") },
            )
            assertFalse(accepted)
            assertEquals(
                if (cancelAfterStationOff) listOf("station=false", "station=true")
                else listOf("station=false", "saved-ap", "station=true"),
                actions,
            )
        }
    }
}
