package com.shilapi.xcertplay

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class DiPlayStartupTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()

    @Before fun setUp() {
        setBootstrapReady(false)
        CarPlayBackgroundSession.clear()
        clearPreferences()
        // Keep unrelated hotspot/vendor probes out of these UI gate tests.
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(context, false)
        DiPlayPreferences.savePhone(context, "02:00:00:00:00:01", "Test iPhone")
    }

    @After fun tearDown() {
        try {
            controllers.asReversed().forEach { it.close() }
        } finally {
            controllers.forEach { executor(it).shutdownNow() }
            setBootstrapReady(false)
            CarPlayBackgroundSession.clear()
            clearPreferences()
        }
    }

    @Test fun realOnCreateShowsHomeAndSettingsBeforeAuthenticationRuns() {
        val controller = createActivity()
        val activity = controller.get()

        assertPreparing(controller)
        assertTrue(views(activity.window.decorView).filterIsInstance<TextView>().none {
            it.text.toString() == activity.getString(R.string.diplay_connection_mode)
        })
        assertTrue(text(activity, R.string.preparing_mfi_authentication).isShown)
        assertTrue(modeButton(activity, wireless = true).isEnabled)
        assertTrue(modeButton(activity, wireless = false).isEnabled)
        assertNoNavigation(activity)

        click(activity, R.string.settings)
        assertTrue(button(activity, R.string.open_connection_setup).isShown)
        assertPreparing(controller)
        assertNoNavigation(activity)
    }

    @Test fun earlyUsbAndWirelessClicksOnlyResumeTheLastRequestOnce() {
        val controller = createActivity()
        val activity = controller.get()

        clickMode(activity, wireless = false)
        assertEquals(false, field(activity, "pendingConnection"))
        assertNoNavigation(activity)
        repeat(2) {
            clickMode(activity, wireless = true)
            assertEquals(true, field(activity, "pendingConnection"))
            assertNoNavigation(activity)
        }
        assertPreparing(controller)

        completeAuthenticationSuccessfully(controller)
        assertEquals(true, field(activity, "setupComplete"))
        assertNull(field(activity, "setupError"))
        assertNull(field(activity, "pendingConnection"))
        assertProjection(activity, wireless = true)
        assertEquals(0, executor(controller).runAll())
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNoNavigation(activity)
    }

    @Test fun missingAuthenticationAssetsShowTheErrorAndDiscardQueuedConnections() {
        // Refuse provisioned sandboxes without reading or deleting credentials.
        assertFalse(File(context.noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY).exists())
        assertTrue(context.assets.list("offline-mfi").orEmpty().isEmpty())
        val controller = createActivity()
        val activity = controller.get()
        clickMode(activity, wireless = false)
        clickMode(activity, wireless = true)
        assertPreparing(controller)
        assertNoNavigation(activity)

        assertEquals(1, executor(controller).runAll())
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(true, field(activity, "setupComplete"))
        assertEquals(activity.getString(R.string.setup_error_auth), field(activity, "setupError"))
        assertNull(field(activity, "pendingConnection"))
        assertTrue(text(activity, R.string.setup_error_auth).isShown)
        assertTrue(text(activity, R.string.setup_needs_attention).isShown)
        assertFalse(modeButton(activity, wireless = true).isEnabled)
        assertTrue(ShadowLog.getLogsForTag("DiPlaySetup").single().throwable is FileNotFoundException)
        assertNoNavigation(activity)

        assertFalse(modeButton(activity, wireless = false).isEnabled)
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNoNavigation(activity)
    }

    @Test fun authenticationWhilePausedWaitsForResumeBeforeOpeningProjection() {
        val controller = createActivity()
        val activity = controller.get()
        clickMode(activity, wireless = false)
        controller.pause()

        completeAuthenticationSuccessfully(controller)
        assertEquals(true, field(activity, "setupComplete"))
        assertEquals(false, field(activity, "activityResumed"))
        assertEquals(false, field(activity, "pendingConnection"))
        assertNoNavigation(activity)

        controller.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(field(activity, "pendingConnection"))
        assertProjection(activity, wireless = false)
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNoNavigation(activity)
    }

    @Test fun authenticationCallbackDeliveredAfterDestroyIsIgnored() {
        val controller = createActivity()
        val activity = controller.get()
        clickMode(activity, wireless = false)
        controller.pause().stop()

        // Finish the task before shutdown clears it, but deliver its callback after destruction.
        setBootstrapReady(true)
        assertEquals(1, executor(controller).runAll())
        assertEquals(false, field(activity, "setupComplete"))
        controller.destroy()
        assertTrue(activity.isDestroyed)
        assertTrue(executor(controller).isShutdown)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(false, field(activity, "setupComplete"))
        assertNull(field(activity, "setupError"))
        assertNoNavigation(activity)
    }

    @Test fun savedPendingUsbFalseSurvivesRecreationAndOverridesWirelessAutoConnect() {
        AirPlayPersistence.saveWirelessEnabled(context, true)
        val original = createActivity()
        clickMode(original.get(), wireless = true)
        clickMode(original.get(), wireless = false)
        assertEquals(false, field(original.get(), "pendingConnection"))
        assertNoNavigation(original.get())
        val state = Bundle()
        original.pause().saveInstanceState(state).stop().destroy()
        assertTrue(state.containsKey("pending_connection"))
        assertFalse(state.getBoolean("pending_connection"))

        DiPlayPreferences.saveAutoConnect(context, true)
        val recreated = createActivity(state)
        val activity = recreated.get()
        assertPreparing(recreated)
        assertEquals(false, field(activity, "pendingConnection"))
        assertNoNavigation(activity)

        completeAuthenticationSuccessfully(recreated)
        assertNull(field(activity, "pendingConnection"))
        assertFalse(AirPlayPersistence.loadWirelessEnabled(context))
        assertProjection(activity, wireless = false)
        assertNoNavigation(original.get())
    }

    @Test fun autoConnectQueuesTheSavedTransportUntilAuthenticationCompletes() {
        DiPlayPreferences.saveAutoConnect(context, true)
        AirPlayPersistence.saveWirelessEnabled(context, true)
        val controller = createActivity()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        assertPreparing(controller)
        assertNull(field(activity, "pendingConnection"))
        assertEquals(true, field(activity, "pendingAutoConnect"))
        assertNoNavigation(activity)

        completeAuthenticationSuccessfully(controller)
        assertNull(field(activity, "pendingConnection"))
        assertEquals(false, field(activity, "pendingAutoConnect"))
        assertProjection(activity, wireless = true)
        controller.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNoNavigation(activity)
    }

    @Test fun authenticationFailureRemainsVisibleOnConnectionSettings() {
        val controller = createActivity()
        val activity = controller.get()
        click(activity, R.string.settings)
        click(activity, R.string.open_connection_setup)
        assertEquals("connection", field(activity, "page"))

        assertEquals(1, executor(controller).runAll())
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(text(activity, R.string.setup_error_auth).isShown)
        assertNoNavigation(activity)
    }

    @Test fun queuedAutoConnectDoesNotRestartASessionCreatedWhilePaused() {
        DiPlayPreferences.saveAutoConnect(context, true)
        val controller = createActivity()
        val activity = controller.get()
        assertEquals(true, field(activity, "pendingAutoConnect"))
        controller.pause()
        var stops = 0
        val stopAction: ((Boolean) -> Unit) -> Unit = { completion -> stops++; completion(true) }
        CarPlayBackgroundSession::class.java.getDeclaredField("stopAction")
            .apply { isAccessible = true }.set(CarPlayBackgroundSession, stopAction)
        CarPlayBackgroundSession.active = true

        completeAuthenticationSuccessfully(controller)
        controller.resume()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, stops)
        assertTrue(CarPlayBackgroundSession.hasSession())
        assertEquals(false, field(activity, "pendingAutoConnect"))
        assertNoNavigation(activity)
    }

    @Test fun queuedAutoConnectRechecksThePreferenceBeforeStarting() {
        DiPlayPreferences.saveAutoConnect(context, true)
        val controller = createActivity()
        assertEquals(true, field(controller.get(), "pendingAutoConnect"))
        DiPlayPreferences.saveAutoConnect(context, false)

        completeAuthenticationSuccessfully(controller)

        assertEquals(false, field(controller.get(), "pendingAutoConnect"))
        assertNoNavigation(controller.get())
    }

    @Test fun existingSessionCanBeReopenedWithoutWaitingOrRestartingIt() {
        // Model the process-local session marker, not a live USB/Bluetooth transport.
        var stops = 0
        val stopAction: ((Boolean) -> Unit) -> Unit = { completion -> stops++; completion(true) }
        CarPlayBackgroundSession::class.java.getDeclaredField("stopAction")
            .apply { isAccessible = true }.set(CarPlayBackgroundSession, stopAction)
        CarPlayBackgroundSession.active = true
        DiPlayPreferences.saveAutoConnect(context, true)
        AirPlayPersistence.saveWirelessEnabled(context, false)
        val controller = createActivity()
        val activity = controller.get()

        assertPreparing(controller)
        assertNull(field(activity, "pendingConnection"))
        assertTrue(text(activity, R.string.carplay_connected).isShown)
        assertNoNavigation(activity)
        click(activity, R.string.diplay_continue_carplay)
        assertProjection(activity, wireless = false)
        assertPreparing(controller)
        assertNull(field(activity, "pendingConnection"))

        completeAuthenticationSuccessfully(controller)
        assertNoNavigation(activity)
        assertEquals(0, stops)
        assertTrue(CarPlayBackgroundSession.hasSession())
        assertTrue(CarPlayBackgroundSession.active)
    }

    @Test fun switchingPairedPhonesWaitsForTheCurrentSessionToClose() {
        var completedStop: ((Boolean) -> Unit)? = null
        val stopAction: ((Boolean) -> Unit) -> Unit = { completedStop = it }
        CarPlayBackgroundSession::class.java.getDeclaredField("stopAction")
            .apply { isAccessible = true }.set(CarPlayBackgroundSession, stopAction)
        CarPlayBackgroundSession::class.java.getDeclaredField("target").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, CarPlayBackgroundSession.Target(true, "02:00:00:00:00:01", "Test iPhone"))
        CarPlayBackgroundSession.active = true
        val controller = createActivity()
        val activity = controller.get()
        completeAuthenticationSuccessfully(controller)

        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        adapter.enable()
        val current = adapter.getRemoteDevice("02:00:00:00:00:01")
        val replacement = adapter.getRemoteDevice("02:00:00:00:00:02")
        shadowOf(current).setName("Test iPhone")
        shadowOf(replacement).setName("Other iPhone")
        shadowOf(adapter).setBondedDevices(setOf(current, replacement))

        // B: the connected home changes phones from the .phone-row (更换) instead of a 换一台 iPhone action.
        val phoneRow = views(activity.window.decorView).filterIsInstance<DiPlayPhoneRow>().single()
        assertTrue(phoneRow.isShown)
        assertTrue(phoneRow.performClick())
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val buttons = views(dialog.window!!.decorView).filterIsInstance<Button>().toList()
        assertTrue(buttons.any { it.text.contains(activity.getString(R.string.diplay_phone_current)) })
        buttons.single { it.text == activity.getString(R.string.diplay_switch_to_phone, "Other iPhone") }.performClick()
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertTrue(text(activity, R.string.diplay_disconnecting).isShown)
        assertNoNavigation(activity)

        CarPlayBackgroundSession.clear()
        requireNotNull(completedStop).invoke(true)
        assertProjection(activity, wireless = true)
        assertEquals(replacement.address, DiPlayPreferences.phoneAddress(activity))
    }

    @Test fun failedCurrentSessionCloseDoesNotLaunchTheReplacementPhone() {
        var completedStop: ((Boolean) -> Unit)? = null
        val stopAction: ((Boolean) -> Unit) -> Unit = { completedStop = it }
        CarPlayBackgroundSession::class.java.getDeclaredField("stopAction")
            .apply { isAccessible = true }.set(CarPlayBackgroundSession, stopAction)
        CarPlayBackgroundSession::class.java.getDeclaredField("target").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, CarPlayBackgroundSession.Target(true, "02:00:00:00:00:01", "Test iPhone"))
        CarPlayBackgroundSession.active = true
        val controller = createActivity()
        val activity = controller.get()
        completeAuthenticationSuccessfully(controller)

        val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
        adapter.enable()
        val current = adapter.getRemoteDevice("02:00:00:00:00:01")
        val replacement = adapter.getRemoteDevice("02:00:00:00:00:02")
        shadowOf(current).setName("Test iPhone")
        shadowOf(replacement).setName("Other iPhone")
        shadowOf(adapter).setBondedDevices(setOf(current, replacement))

        // B: the connected home changes phones from the .phone-row (更换) instead of a 换一台 iPhone action.
        val phoneRow = views(activity.window.decorView).filterIsInstance<DiPlayPhoneRow>().single()
        assertTrue(phoneRow.isShown)
        assertTrue(phoneRow.performClick())
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val buttons = views(dialog.window!!.decorView).filterIsInstance<Button>().toList()
        assertTrue(buttons.any { it.text.contains(activity.getString(R.string.diplay_phone_current)) })
        buttons.single { it.text == activity.getString(R.string.diplay_switch_to_phone, "Other iPhone") }.performClick()
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertTrue(text(activity, R.string.diplay_disconnecting).isShown)
        assertNoNavigation(activity)

        requireNotNull(completedStop).invoke(false)
        assertNoNavigation(activity)
        assertFalse(CarPlayBackgroundSession.isStopping())
        assertTrue(CarPlayBackgroundSession.hasSession())
    }

    @Test fun switchPhoneExtraOpensTheHomePhonePickerAndIsConsumedOnce() {
        // Host-side switch-phone emits an EXTRA_CHOOSE_PHONE intent (asserted in SingleWindowConnectingTest);
        // here the home window consumes it on resume and opens the real picker (an in-home AlertDialog)
        // without needing a transport change, and the one-shot extra is removed so a later resume cannot
        // re-open it. Default (non-Geely) BT path keeps this adapter-state independent.
        DiPlayPreferences.saveAutoConnect(context, false)   // isolate the switch-phone route from auto-connect
        val intent = Intent(context, DiPlayActivity::class.java).putExtra(EXTRA_CHOOSE_PHONE, true)
        val controller = createActivity(intent = intent)
        val activity = controller.get()

        assertNotNull("switch-phone must open the picker dialog", ShadowAlertDialog.getLatestAlertDialog())
        assertFalse("the one-shot extra must be consumed", activity.intent.hasExtra(EXTRA_CHOOSE_PHONE))
        assertNull("opening the picker must not launch projection", shadowOf(activity).nextStartedActivity)

        // A second resume (e.g. return from the picker/background) must not re-trigger the route.
        controller.pause().resume()
        assertFalse("consumed extra must stay consumed across a later resume",
            activity.intent.hasExtra(EXTRA_CHOOSE_PHONE))
        assertNull("a later resume must not launch projection", shadowOf(activity).nextStartedActivity)
    }

    // NOTE: the former "connectRouteCurrentlyStartsASeparateHostActivity_inPlaceGap" anchor is removed.
    // The persistent home is now CarPlayHostActivity (ADR-0015), so the in-place requirement — the home
    // shows 打开连接 and connects without launching a separate Activity before a real MAIN frame — is
    // verified at the host boundary in HostPersistentHomeTest. DiPlayActivity is now a secondary
    // settings/phone-picker page reached from that host home.

    private fun createActivity(state: Bundle? = null, intent: Intent? = null): ActivityController<DiPlayActivity> {
        val controller = if (intent != null) Robolectric.buildActivity(DiPlayActivity::class.java, intent)
            else Robolectric.buildActivity(DiPlayActivity::class.java)
        val activity = controller.get()
        (field(activity, "setupExecutor") as ExecutorService).shutdownNow()
        activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
            .set(activity, PausedExecutorService())
        controllers.add(controller)
        // Exercise the real page and AndroidX lifecycle; do not replace onCreate or render.
        controller.create(state).start()
        if (state != null) controller.restoreInstanceState(state)
        return controller.postCreate(state).resume().postResume().visible()
    }

    private fun completeAuthenticationSuccessfully(controller: ActivityController<DiPlayActivity>) {
        // Supply an already-validated identity; execute the real task without reading assets.
        setBootstrapReady(true)
        assertEquals(1, executor(controller).runAll())
        assertEquals(false, field(controller.get(), "setupComplete"))
        assertNoNavigation(controller.get())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertPreparing(controller: ActivityController<DiPlayActivity>) {
        assertTrue(executor(controller).hasQueuedTasks())
        assertEquals(false, field(controller.get(), "setupComplete"))
        assertNull(field(controller.get(), "setupError"))
    }

    private fun assertProjection(activity: DiPlayActivity, wireless: Boolean) {
        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull("Expected exactly one projection launch", intent)
        assertEquals(CarPlayHostActivity::class.java.name, intent!!.component?.className)
        assertTrue(intent.hasExtra(EXTRA_TRANSPORT_WIRELESS))
        assertEquals(wireless, intent.getBooleanExtra(EXTRA_TRANSPORT_WIRELESS, !wireless))
        assertEquals(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT, intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        assertNoNavigation(activity)
    }

    private fun assertNoNavigation(activity: DiPlayActivity) {
        assertNull("Authentication must not launch an Activity here", shadowOf(activity).nextStartedActivity)
    }

    private fun modeButton(activity: DiPlayActivity, wireless: Boolean): Button =
        views(activity.window.decorView).filterIsInstance<Button>()
            .single { it.text.startsWith(if (wireless) "Wi-Fi" else "USB") }

    private fun clickMode(activity: DiPlayActivity, wireless: Boolean) {
        val button = modeButton(activity, wireless)
        assertTrue(button.isShown)
        assertTrue(button.isEnabled)
        assertTrue(button.performClick())
    }

    private fun click(activity: DiPlayActivity, textId: Int) {
        val button = button(activity, textId)
        assertTrue(button.isShown)
        assertTrue(button.isEnabled)
        assertTrue(button.performClick())
    }

    private fun button(activity: DiPlayActivity, textId: Int): Button = text(activity, textId) as Button

    private fun text(activity: DiPlayActivity, textId: Int): TextView = views(activity.window.decorView)
        .filterIsInstance<TextView>().single { it.text.toString() == activity.getString(textId) }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    private fun executor(controller: ActivityController<DiPlayActivity>): PausedExecutorService =
        field(controller.get(), "setupExecutor") as PausedExecutorService

    private fun field(activity: DiPlayActivity, name: String): Any? = activity.javaClass
        .getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun clearPreferences() {
        for (name in listOf("diplay", "xcertplay_airplay")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
