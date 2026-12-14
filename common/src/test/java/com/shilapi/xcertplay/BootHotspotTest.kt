package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.shilapi.xcertplay.network.GeelyFactoryHotspot
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

internal fun <T> withH53(context: Context, action: () -> T): T {
    val pm = context.packageManager
    val info = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_META_DATA)
    val oldMeta = info.applicationInfo!!.metaData
    val sdk = Build.VERSION.SDK_INT
    val board = Build.BOARD
    val display = Build.DISPLAY
    try {
        info.applicationInfo!!.metaData = Bundle().apply {
            putBoolean("com.shilapi.xcertplay.GEELY_WIFI_TRIAL", true)
        }
        shadowOf(pm).installPackage(info)
        ReflectionHelpers.setStaticField(Build::class.java, "BOARD", "C3ALFUS")
        ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", "06.03.08600.H53.00060")
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 18)
        assertTrue(GeelyFactoryHotspot.enabled(context))
        return action()
    } finally {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        ReflectionHelpers.setStaticField(Build::class.java, "BOARD", board)
        ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", display)
        info.applicationInfo!!.metaData = oldMeta
        shadowOf(pm).installPackage(info)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BootHotspotTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val events = mutableListOf<String>()
    private var rejectService = false
    private val context = object : ContextWrapper(app) {
        override fun startActivity(intent: Intent) { events.add(intent.component!!.className.substringAfterLast('.')) }
        override fun startService(service: Intent): ComponentName {
            events.add(service.component!!.className.substringAfterLast('.'))
            if (rejectService) throw IllegalStateException("service unavailable")
            return service.component!!
        }
    }

    private fun boot() = BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

    @Test fun defaultPreparesHotspotWithoutOpeningHost() {
        AirPlayPersistence.saveAutoStartOnBoot(app, false)
        withH53(app) { boot() }
        assertEquals(listOf("BootHotspotService"), events)
    }

    @Test fun ignoresOtherDevicesAndOtherBroadcasts() {
        AirPlayPersistence.saveAutoStartOnBoot(app, false)
        boot()
        withH53(app) { BootReceiver().onReceive(context, Intent(Intent.ACTION_SCREEN_ON)) }
        assertTrue(events.isEmpty())
    }

    @Test fun disablingBootHotspotKeepsHostAndSavedAutoConnectIndependent() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        DiPlayPreferences.saveAutoConnect(app, false)
        AirPlayPersistence.saveBootHotspot(app, false)
        withH53(app) { boot() }
        assertEquals(listOf("CarPlayHostActivity"), events)
        assertFalse(DiPlayPreferences.autoConnect(app))
    }

    @Test fun serviceFailureDoesNotPreventHostLaunch() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        rejectService = true
        withH53(app) { boot() }
        assertEquals(listOf("BootHotspotService", "CarPlayHostActivity"), events)
    }

    @Test fun directModeSuspendsBootPreparationWithoutLosingTheSavedChoiceOrHostLaunch() {
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
        withH53(app) {
            boot()
            assertEquals(listOf("CarPlayHostActivity"), events)
            assertTrue(AirPlayPersistence.loadBootHotspot(app))
            assertEquals(WirelessHotspotMode.WIFI_P2P, AirPlayPersistence.loadWirelessHotspotMode(app))
            events.clear()
            AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
            boot()
            assertEquals(listOf("BootHotspotService", "CarPlayHostActivity"), events)
        }
    }
}
