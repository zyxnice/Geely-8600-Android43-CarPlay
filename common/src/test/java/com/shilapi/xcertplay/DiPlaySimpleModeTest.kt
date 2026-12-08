// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService

/**
 * 简洁模式 (设置 → 显示): on by default = the graphite surfaces with no material work at all; off = the
 * approved glass. The real settings row, the real saved preference, real B shells (DiPlayActivity and the
 * Host home) and a real stored background session; the store's executor only counts the work it is given.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DiPlaySimpleModeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val activities = mutableListOf<ActivityController<*>>()
    private val controllers = mutableListOf<CarPlayController>()
    private val sinks = mutableListOf<AndroidMediaSink>()
    private var previous: Executor? = null
    private var tasks = 0

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        clearPreferences()
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(context, false)
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        previous = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = Executor { tasks++; it.run() }
    }

    @After fun tearDown() {
        try {
            activities.asReversed().forEach { runCatching { it.close() } }
        } finally {
            activities.mapNotNull { it.get() as? DiPlayActivity }
                .forEach { (field(it, "setupExecutor") as ExecutorService).shutdownNow() }
            CarPlayBackgroundSession.active = false
            CarPlayBackgroundSession.clear()
            controllers.forEach { it.close(); it.awaitClosed(2000) }
            sinks.forEach { it.close() }
            setBootstrapReady(false)
            DiPlayGlassStore.shared(context).release()
            previous?.let { DiPlayGlassStore.executor = it }
            clearPreferences()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun field(target: Any, name: String): Any? = target.javaClass
        .getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun clearPreferences() {
        for (name in listOf("diplay", "xcertplay_airplay")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    /** Draws the whole window a few times, letting every posted completion arrive in between. */
    private fun drawFrames(root: View) {
        repeat(4) {
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            bitmap.recycle()
            idle()
        }
    }

    // ------------------------------------------------------------------ settings (DiPlayActivity)

    private fun openSettings(): DiPlayActivity {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        val activity = controller.get()
        (field(activity, "setupExecutor") as ExecutorService).shutdownNow()
        activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
            .set(activity, PausedExecutorService())
        activities += controller
        controller.create().start().postCreate(null).resume().postResume().visible()
        idle()
        views(activity.window.decorView).filterIsInstance<DiPlayTabs>().single().settingsTab.performClick()
        idle()
        views(activity.window.decorView).filterIsInstance<DiPlayCategoryRow>()
            .single { it.text.toString() == activity.getString(R.string.diplay_display) }.performClick()
        idle()
        return activity
    }

    private fun shellOf(activity: android.app.Activity): DiPlayGlassShell =
        views(activity.window.decorView).filterIsInstance<DiPlayGlassShell>().single()

    private fun simpleSwitch(activity: DiPlayActivity): CompoundButton =
        views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .single { it.label.text.toString() == "简洁模式" }
            .let { row -> views(row).filterIsInstance<CompoundButton>().single() }

    private fun installSession(): Long {
        val current = CarPlayController(context,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {})
        controllers += current
        val sink = AndroidMediaSink().also { sinks += it }
        CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
            CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
            CarPlayBackgroundSession.Target(true, null, null)) {}
        assertTrue(CarPlayBackgroundSession.hasSession())
        return CarPlayBackgroundSession.sessionToken()
    }

    @Test fun simpleModeIsOnByDefaultAndNamedInDisplaySettings() {
        assertTrue("no saved choice: 简洁模式 is on", DiPlayPreferences.simpleMode(context))
        val activity = openSettings()
        assertEquals("显示", field(activity, "settingsHeading"))
        val captions = views(activity.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue("its group is 外观: $captions", "外观" in captions)
        val switch = simpleSwitch(activity)
        assertTrue("the native switch shows the saved (default) state", switch.isChecked)
        assertEquals("简洁模式", switch.contentDescription)
        assertTrue(shellOf(activity).simple)
        assertFalse("on = no glass material", shellOf(activity).material)
    }

    @Test fun simpleModeNeverSchedulesMaterialWork() {
        val activity = openSettings()
        drawFrames(activity.window.decorView)
        val store = shellOf(activity).store
        assertEquals("no environment decode, glass or shadow task", 0, tasks)
        assertFalse(store.ready)
        assertEquals(null, store.envBitmap)

        // the Host home in the same process (the projection's home) draws without material work as well
        setBootstrapReady(true)
        val host = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
            .create().start().resume().visible().get()
        idle()
        drawFrames(host.window.decorView)
        assertTrue((field(host, "homeShell") as DiPlayGlassShell).simple)
        assertEquals(0, tasks)
    }

    @Test fun theSwitchAppliesAtOnceKeepsTheSessionAndThePageAndPersists() {
        val token = installSession()
        val activity = openSettings()
        val root = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val shell = shellOf(activity)
        val switch = simpleSwitch(activity)
        drawFrames(activity.window.decorView)
        assertEquals(0, tasks)

        switch.performClick()   // off: the approved glass
        assertFalse("saved", DiPlayPreferences.simpleMode(context))
        assertFalse("the open page follows at once (no idle, no recreate)", shell.simple)
        assertTrue(shell.material)
        idle()
        assertSame("same page: nothing rebuilt", root,
            activity.window.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0))
        assertSame("same row and switch", switch, simpleSwitch(activity))
        assertTrue(switch.isAttachedToWindow)
        assertEquals("显示", field(activity, "settingsHeading"))
        assertEquals("session not rebuilt or stopped", token, CarPlayBackgroundSession.sessionToken())
        drawFrames(activity.window.decorView)
        assertTrue("glass requests its material", tasks > 0)
        assertTrue(shell.store.ready)

        switch.performClick()   // on again: graphite, material freed, no further work
        assertTrue(DiPlayPreferences.simpleMode(context))
        assertTrue(shell.simple)
        assertFalse("turning it on frees the material", shell.store.ready)
        val before = tasks
        drawFrames(activity.window.decorView)
        assertEquals(before, tasks)
        assertEquals(token, CarPlayBackgroundSession.sessionToken())

        // persisted: a new screen starts from the saved choice
        switch.performClick()
        assertFalse(context.getSharedPreferences("diplay", Context.MODE_PRIVATE).getBoolean("simple_mode", true))
        assertFalse(DiPlayGlassShell(activity).simple)
    }

    @Test fun theHostHomeFollowsAChangeAtOnceWithoutRebuilding() {
        setBootstrapReady(true)
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        val host = controller.create().start().resume().visible().get()
        host.javaClass.getDeclaredField("currentConnectionStatus").apply { isAccessible = true }
            .set(host, CarPlayStatus.WaitingForIphone)
        idle()
        val shell = field(host, "homeShell") as DiPlayGlassShell
        val view = field(host, "connectingView")
        assertTrue(shell.simple)

        DiPlayPreferences.saveSimpleMode(host, false)   // what the settings switch writes
        assertFalse("the home follows at once", shell.simple)
        idle()
        assertSame("same home shell", shell, field(host, "homeShell"))
        assertSame("same home view", view, field(host, "connectingView"))
        drawFrames(host.window.decorView)
        assertTrue(tasks > 0)

        DiPlayPreferences.saveSimpleMode(host, true)
        assertTrue(shell.simple)
        assertFalse(shell.store.ready)
    }
}
