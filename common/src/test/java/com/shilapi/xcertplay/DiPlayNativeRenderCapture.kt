// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.awt.image.BufferedImage
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * Models mirror CarPlayHostActivity.homeModel() (same resource ids and actions); the failed body is the
 * approved sample reason text. Render capture, not a gate: runs only with DIPLAY_RENDER_OUT=<dir>. Draws the real B views with
 * Robolectric's NATIVE (host Skia) graphics into PNGs (glass; DIPLAY_RENDER_MODE=simple for 简洁模式) and, when <dir>/approved/<name>.png exists (the
 * approved index.html captured by Chrome, 1920×720 stage), writes a side-by-side and a difference map.
 *
 * These are HOST renders: fonts are the Robolectric system fonts, not the head unit's, and nothing here
 * says anything about API18 hardware rendering on the car.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
class DiPlayNativeRenderCapture {
    private val out = System.getenv("DIPLAY_RENDER_OUT")?.let(::File)
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private var previousExecutor: Executor? = null

    @Before fun setUp() {
        assumeTrue("set DIPLAY_RENDER_OUT to capture renders", out != null)
        previousExecutor = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = Executor { it.run() }
        File(out, "native").mkdirs()
        File(out, "compare").mkdirs()
        CarPlayBackgroundSession.clear()
        for (name in listOf("diplay", "xcertplay_airplay")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        // 简洁模式 is on by default; DIPLAY_RENDER_MODE=simple renders it, anything else the approved glass.
        DiPlayPreferences.saveSimpleMode(context, System.getenv("DIPLAY_RENDER_MODE") == "simple")
    }

    @After fun tearDown() {
        previousExecutor?.let { DiPlayGlassStore.executor = it }
        CarPlayBackgroundSession.clear()
    }

    // ------------------------------------------------------------------ home (component renders)

    private fun action(title: Int, style: DiPlayButtonStyle = DiPlayButtonStyle.NORMAL, glyph: DiPlayGlyph? = null) =
        DiPlayConnectionView.Action(title, style, glyph) {}

    private fun s(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun model(state: String, wireless: Boolean = true, ctx: Context = context): DiPlayHomeModel {
        fun phone(name: String? = "我的 iPhone") = if (wireless) DiPlayHomeModel.Phone(name) {} else null
        return when (state) {
            "connecting" -> DiPlayHomeModel(DiPlayHomeState.CONNECTING, wireless,
                ctx.getString(R.string.diplay_opening_carplay), ctx.getString(R.string.diplay_b_title_connecting),
                ctx.getString(R.string.keep_your_iphone_nearby_with_bluetooth_and_wi_fi_on_allow), phone(),
                listOf(action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT)), DiPlayHomeProgress.connecting(CarPlayStatus.OpeningDataPaths),
                transportEnabled = false)
            "unlock" -> DiPlayHomeModel(DiPlayHomeState.UNLOCK, wireless, ctx.getString(R.string.diplay_b_status_unlock),
                ctx.getString(R.string.diplay_b_title_unlock), ctx.getString(R.string.diplay_b_body_unlock), phone(),
                listOf(action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT)), DiPlayHomeProgress.unlock(), transportEnabled = false)
            "failed" -> DiPlayHomeModel(DiPlayHomeState.FAILED, wireless, ctx.getString(R.string.diplay_b_status_failed),
                ctx.getString(R.string.diplay_b_title_failed),
                if (wireless) "iPhone 在等待时间内没有回应。请确认 iPhone 已解锁、Wi-Fi 和蓝牙已打开，然后重试。"
                else "没有检测到数据连接。请换一根支持数据传输的线缆或换一个接口，然后重试。",
                phone(), listOfNotNull(action(R.string.diplay_retry_connection, DiPlayButtonStyle.PRIMARY, DiPlayGlyph.RETRY),
                    action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT),
                    if (wireless) action(R.string.diplay_switch_phone) else null),
                DiPlayHomeProgress.failed(CarPlayStatus.OpeningDataPaths))
            "connected" -> DiPlayHomeModel(DiPlayHomeState.CONNECTED, wireless, ctx.getString(R.string.carplay_connected),
                ctx.getString(R.string.diplay_b_title_connected), ctx.getString(if (wireless) R.string.diplay_via_wifi else R.string.diplay_via_usb), phone(),
                listOf(action(R.string.diplay_continue_carplay, DiPlayButtonStyle.PRIMARY), action(R.string.disconnect, DiPlayButtonStyle.DISCONNECT)),
                listOf(DiPlayStep.DONE, DiPlayStep.DONE, DiPlayStep.DONE), transportEnabled = false, showDiagnostics = false)
            "empty" -> DiPlayHomeModel(DiPlayHomeState.EMPTY, true, ctx.getString(R.string.diplay_b_status_empty),
                ctx.getString(R.string.diplay_b_title_empty), ctx.getString(R.string.diplay_b_body_empty), null,
                listOf(action(R.string.diplay_b_add_phone, DiPlayButtonStyle.PRIMARY, DiPlayGlyph.PLUS)),
                DiPlayHomeProgress.pairing(), listOf(ctx.getString(R.string.diplay_b_step_pair),
                    ctx.getString(R.string.diplay_b_step_choose), ctx.getString(R.string.diplay_b_step_carplay)))
            else -> DiPlayHomeModel(DiPlayHomeState.IDLE, wireless, ctx.getString(R.string.diplay_disconnected),
                ctx.getString(R.string.diplay_b_title_idle),
                ctx.getString(if (wireless) R.string.diplay_b_body_idle_wifi else R.string.diplay_b_body_idle_usb), phone(),
                listOf(action(R.string.diplay_connect_action, DiPlayButtonStyle.PRIMARY)),
                listOf(DiPlayStep.TODO, DiPlayStep.TODO, DiPlayStep.TODO))
        }
    }

    private class Home(val activity: Activity, val shell: DiPlayScreenShell, val view: DiPlayConnectionView)

    private fun home(ctx: Context = context): Home {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val c = if (ctx === context) activity else ctx
        val shell = DiPlayScreenShell(c, c.diPlayPageHeader(true, false, {}, {}, {}))
        val view = DiPlayConnectionView(c) {}
        shell.setContent(view)
        activity.setContentView(shell, ViewGroup.LayoutParams(-1, -1))
        return Home(activity, shell, view)
    }

    private fun homeShot(name: String, state: String, wireless: Boolean = true, height: Int = 590) {
        val h = home()
        h.view.show(model(state, wireless))
        capture(name, h.shell, height)
    }

    /** Draw the production home model and controls, with no phone or network dependency. */
    private fun wirelessProgress(height: Int) {
        val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        fun put(name: String, value: Any?) = host.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.set(host, value)
        DiPlayPreferences.savePhone(host, "02:00:00:00:00:02", "iPhone",
            AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(host))
        put("homeIdle", false)
        put("wirelessEnabled", true)
        val progress = host.javaClass.getDeclaredField("homeAttempt").apply { isAccessible = true }
            .get(host) as DiPlayHomeAttempt
        val timeline = ConnectionTimeline(sink = {})
        val view = home()
        fun show(name: String, status: CarPlayStatus?) {
            put("currentConnectionStatus", status)
            progress.advance(status, true)
            val live = host.javaClass.getDeclaredMethod("homeModel").apply { isAccessible = true }
                .invoke(host) as DiPlayHomeModel
            view.view.show(live)
            capture("progress-$name-$height", view.shell, height)
            check(!view.view.statusPane.ledeTruncated)
        }
        progress.begin(timeline.begin(ConnectionTimeline.Trigger.AUTO_START, "wifi", 0))
        show("discovery", CarPlayStatus.ConnectingBluetooth)
        show("link", CarPlayStatus.WirelessAuthenticated)
        progress.mainStreamStarted()
        show("picture", null)
        progress.begin(timeline.begin(ConnectionTimeline.Trigger.USER_RETRY, "wifi", 1))
        show("retry", CarPlayStatus.StartingHotspot)
    }

    @Test fun wirelessProgress590() = wirelessProgress(590)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun wirelessProgress720() = wirelessProgress(720)

    @Test fun homeIdle590() = homeShot("home-idle-590", "idle")
    @Test fun homeIdleUsb590() = homeShot("home-idle-usb-590", "idle", wireless = false)
    @Test fun homeConnecting590() = homeShot("home-connecting-590", "connecting")
    @Test fun homeUnlock590() = homeShot("home-unlock-590", "unlock")
    @Test fun homeFailedUsb590() = homeShot("home-failed-590", "failed", wireless = false)
    @Test fun homeFailedWifi590() = homeShot("home-failed-wifi-590", "failed")
    @Test fun homeConnected590() = homeShot("home-connected-590", "connected")
    @Test fun homeEmpty590() = homeShot("home-empty-590", "empty")

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun homeIdle720() = homeShot("home-idle-720", "idle", height = 720)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun homeConnected720() = homeShot("home-connected-720", "connected", height = 720)

    // ---- Gate-1 PROTOTYPE (docs/aegis/work/2026-12-08-app-performance): the home after an old connection
    // could not be released. Display data only: no Host state feeds these yet, and the two button labels are
    // proposed copy written onto the existing buttons, not string resources.

    private fun teardownPrototype(state: String, wireless: Boolean): Pair<DiPlayHomeModel, Map<Int, String>> {
        // No phone row: 更换 would start a connection, which is exactly what is paused here.
        val phone: DiPlayHomeModel.Phone? = null
        return if (state == "releasing") DiPlayHomeModel(DiPlayHomeState.CONNECTING, wireless,
            "正在断开", "正在断开上一次连接", "断开完成前，暂时不能切换连接方式或更换手机。", phone, emptyList(), transportEnabled = false) to emptyMap()
        else DiPlayHomeModel(DiPlayHomeState.FAILED, wireless, "连接已暂停", "上一次连接还没有完全断开",
            "DiPlay 已暂停重新连接。断开完成前，暂时不能切换连接方式或更换手机。可再检查一次；或退出后，从车机桌面重新打开 DiPlay。",
            phone, listOf(action(R.string.diplay_retry_connection, DiPlayButtonStyle.PRIMARY),
                action(R.string.diplay_cancel_wait)), transportEnabled = false) to
            mapOf(R.string.diplay_retry_connection to "再检查一次", R.string.diplay_cancel_wait to "退出 DiPlay")
    }

    private fun teardownShot(name: String, state: String, wireless: Boolean, height: Int = 590,
        largeFont: Boolean = false, diagnostics: Boolean = false) {
        val ctx = if (largeFont) context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            fontScale = 1.3f
        }) else context
        val h = home(ctx)
        val (model, labels) = teardownPrototype(state, wireless)
        h.view.show(model)
        val buttons = views(h.view).filterIsInstance<android.widget.Button>().toList()
        for ((id, text) in labels) buttons.single { it.isShown && it.text.toString() == s(id) }.text = text
        if (diagnostics) {
            // Display-only pane: S8 will pass this context from the real teardown model, even if the
            // main description fits. Do not change the production pane until Gate1 approves it.
            h.view.restoreDiagnostics(if (state == "releasing")
                "上一次连接正在结束。断开完成前，暂时不能切换连接方式或更换手机。确认断开后才恢复连接入口；若仍未完成，会显示“连接已暂停”。"
            else "上一次连接还没有完全断开，DiPlay 已暂停重新连接。断开完成前，暂时不能切换连接方式或更换手机。")
            val copy = mapOf(
                R.string.diplay_b_diag_usb_title to if (state == "releasing") "等待断开完成" else "再检查一次",
                R.string.diplay_b_diag_usb_body to if (state == "releasing")
                    "当前正在结束上一次连接，请返回连接页查看进度。" else
                    "只确认上一次连接是否已结束；仍未结束就保持暂停，不会开始新连接。",
                R.string.diplay_b_diag_wifi_title to if (state == "releasing") "连接已暂停时" else "退出 DiPlay",
                R.string.diplay_b_diag_wifi_body to if (state == "releasing")
                    "若稍后显示“连接已暂停”，可再检查一次；或退出后从车机桌面重新打开 DiPlay。" else
                    "退出后，请从车机桌面重新打开 DiPlay。不会重启车机，也不会自动重新打开。",
                R.string.diplay_b_diag_phone_title to "连接方式与手机",
                R.string.diplay_b_diag_phone_body to "断开完成前暂不能切换或更换；已保存的设置会保留。",
                R.string.diplay_b_diag_retry_title to "返回连接页",
                R.string.diplay_b_diag_retry_body to "返回后保留当前状态，不会因为查看说明而开始连接。")
            for (text in views(h.view).filterIsInstance<android.widget.TextView>()) {
                copy.entries.firstOrNull { text.text.toString() == ctx.getString(it.key) }?.let { text.text = it.value }
            }
        }
        capture(name, h.shell, height, reference = "none")
    }

    private fun teardownMatrix(height: Int) {
        for (wireless in listOf(false, true)) for (state in listOf("blocked", "releasing")) {
            val name = "proto-$state-${if (wireless) "wifi" else "usb"}-$height"
            teardownShot(name, state, wireless, height)
            teardownShot("$name-largefont", state, wireless, height, largeFont = true)
            teardownShot("$name-diagnostics", state, wireless, height, diagnostics = true)
            teardownShot("$name-diagnostics-largefont", state, wireless, height, largeFont = true, diagnostics = true)
        }
    }

    /** Gate2: obtain the model from the real Host cleanup path; no copied model or rewritten labels. */
    private fun businessTeardownShot(name: String, blocked: Boolean, wireless: Boolean, height: Int,
        largeFont: Boolean, diagnostics: Boolean) {
        val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        shadowOf(host.application).setComponentNameAndServiceForBindService(
            android.content.ComponentName(host, "TestHudService"), android.os.Binder())
        fun put(name: String, value: Any?) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(host, value)
        val oldExecutor = host.javaClass.getDeclaredField("teardownExecutor").apply { isAccessible = true }
            .get(host) as ExecutorService
        oldExecutor.shutdownNow()
        val teardown = PausedExecutorService()
        put("teardownExecutor", teardown)
        put("wirelessEnabled", wireless)
        val config = com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig(
            mfiTarget = com.shilapi.xcertplay.orchestration.MfiTarget.LOCAL,
            transport = if (wireless) com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRELESS
                else com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRED,
            identification = com.shilapi.xcertplay.transport.Iap2IdentificationConfig(
                name = "render", modelIdentifier = "render", manufacturer = "render", serialNumber = "render",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3))
        val controller = com.shilapi.xcertplay.orchestration.CarPlayController(host, config,
            com.shilapi.xcertplay.airplay.AirPlayConfig(deviceName = "render", deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01", sourceVersion = "1",
                main = com.shilapi.xcertplay.airplay.AirPlayDisplayConfig(widthPixels = 1920, heightPixels = height)),
            com.shilapi.xcertplay.airplay.AirPlayIdentity.generate(), com.shilapi.xcertplay.airplay.PairingStore(),
            object : com.shilapi.xcertplay.airplay.AirPlaySessionListener {},
            object : com.shilapi.xcertplay.airplay.AirPlayMediaHandler {}, {},
            locationProvider = object : com.shilapi.xcertplay.transport.Iap2LocationProvider {
                override fun start() = false
                override fun stop() { throw java.io.IOException("render fixture: resource close failed") }
                override fun latestNmea(): String? = null
            })
        val sink = com.shilapi.xcertplay.media.AndroidMediaSink()
        put("controller", controller); put("sink", sink)
        val stop = host.javaClass.getDeclaredMethod("stopSessionInPlace", kotlin.jvm.functions.Function1::class.java)
            .apply { isAccessible = true }
        CarPlayBackgroundSession.store(controller, sink, 1920, height, host,
            CarPlaySessionDisplay(1920, height, android.view.Surface.ROTATION_0, true, true, 1920, height),
            CarPlayBackgroundSession.Target(wireless, null, null)) { done -> host.runOnUiThread { stop.invoke(host, done) } }
        try {
            CarPlayBackgroundSession.stop()
            idle()
            if (blocked) { teardown.runAll(); idle() }
            val live = host.javaClass.getDeclaredMethod("homeModel").apply { isAccessible = true }.invoke(host) as DiPlayHomeModel
            check(live.teardownBlocked == blocked) { "expected=$blocked state=${live.state} phase=${CarPlayBackgroundSession.pendingClose()?.phase}" }
            val ctx = if (largeFont) context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                fontScale = 1.3f
            }) else context
            val h = home(ctx)
            h.view.show(live)
            if (diagnostics) {
                h.view.openDiagnostics()
                check(h.view.diagnosticsFullText == live.diagnosticsBody)
            }
            capture(name, h.shell, height, reference = "none")
            if (diagnostics) { h.view.closeDiagnostics(); check(h.view.model === live) }
            if (blocked) {
                repeat(2) { live.actions.first().click() }
                check(CarPlayBackgroundSession.isStopping())
                check(CarPlayBackgroundSession.isOwner(host))
            }
        } finally {
            teardown.runAll()
            idle()
            controller.close(); controller.awaitClosed(2_000); sink.close()
            teardown.shutdownNow()
            (host.javaClass.getDeclaredField("airPlayCommandExecutor").apply { isAccessible = true }
                .get(host) as ExecutorService).shutdownNow()
            CarPlayBackgroundSession::class.java.getDeclaredField("pendingClose").apply { isAccessible = true }
                .set(CarPlayBackgroundSession, null)
            CarPlayBackgroundSession.clear()
        }
    }

    private fun businessTeardownMatrix(height: Int) {
        for (wireless in listOf(false, true)) for (blocked in listOf(false, true))
            for (large in listOf(false, true)) for (diagnostics in listOf(false, true)) {
                val name = "business-${if (blocked) "blocked" else "releasing"}-${if (wireless) "wifi" else "usb"}-$height" +
                    (if (large) "-largefont" else "") + (if (diagnostics) "-diagnostics" else "")
                businessTeardownShot(name, blocked, wireless, height, large, diagnostics)
            }
    }

    private fun businessLocale(name: String) {
        businessTeardownShot("business-$name-blocked-590-largefont", true, true, 590, true, false)
        businessTeardownShot("business-$name-blocked-590-diagnostics-largefont", true, true, 590, true, true)
    }

    @Config(qualifiers = "en-rUS-w1920dp-h590dp-mdpi")
    @Test fun businessEnglish() = businessLocale("en")
    @Config(qualifiers = "es-w1920dp-h590dp-mdpi")
    @Test fun businessSpanish() = businessLocale("es")
    @Config(qualifiers = "ru-w1920dp-h590dp-mdpi")
    @Test fun businessRussian() = businessLocale("ru")
    @Config(qualifiers = "uk-w1920dp-h590dp-mdpi")
    @Test fun businessUkrainian() = businessLocale("uk")
    @Config(qualifiers = "ar-w1920dp-h590dp-mdpi")
    @Test fun businessArabic() = businessLocale("ar")

    @Test fun businessMatrix590() = businessTeardownMatrix(590)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun businessMatrix720() = businessTeardownMatrix(720)

    @Test fun prototypeMatrix590() = teardownMatrix(590)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun prototypeMatrix720() = teardownMatrix(720)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun homeFailedUsb720() = homeShot("home-failed-720", "failed", wireless = false, height = 720)

    @Test fun homeFailedLargeFont590() {
        val app = RuntimeEnvironment.getApplication()
        val large = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = 1.3f })
        val h = home(large)
        h.view.show(model("failed", true, large))
        capture("home-failed-largefont-590", h.shell, 590, reference = "home-failed-wifi-590")
    }

    /** CarPlayHostActivity's real failed body for an unconfirmed car-Bluetooth data path ("$reason。$advice"). */
    private val realLongFailure get() = "原厂蓝牙数据通路未建立。" + ConnectionRecoveryAdvice.forFailure(
        "H52 ANW connection not confirmed before timeout or cancellation", true).chinese

    private fun largeFailedHome(height: Int, body: String? = null): Home {
        val app = RuntimeEnvironment.getApplication()
        val large = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = 1.3f })
        val h = home(large)
        val m = model("failed", true, large)
        h.view.show(if (body == null) m else DiPlayHomeModel(m.state, m.wireless, m.status, m.title, body, m.phone,
            m.actions, m.steps))
        h.shell.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        h.shell.layout(0, 0, 1920, height)
        return h
    }

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun homeFailedLargeFont720() =
        capture("home-failed-largefont-720", largeFailedHome(720).shell, 720, reference = "none")

    /** The cut description's 更多 (the user's touch path) opens the full text in 诊断说明. */
    private fun fullTextShot(name: String, height: Int, body: String? = null) {
        val h = largeFailedHome(height, body)
        check(h.view.statusPane.ledeTruncated) { "the large-font description should be cut at $height" }
        check(h.view.statusPane.lede.performClick())
        capture(name, h.shell, height, reference = if (height == 590) "diag-590" else "none")
    }

    @Test fun diagnosticsFullTextLargeFont590() = fullTextShot("diag-fulltext-largefont-590", 590)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun diagnosticsFullTextLargeFont720() = fullTextShot("diag-fulltext-largefont-720", 720, realLongFailure)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun homeFailedLongRealLargeFont720() =
        capture("home-failed-longreal-largefont-720", largeFailedHome(720, realLongFailure).shell, 720, reference = "none")

    private fun pickerShot(name: String, long: Boolean) {
        val h = home()
        h.view.show(model("idle"))
        val phones = if (long) listOf("张晓明的 iPhone 15 Pro Max（家庭共享 · 车载专用）" to "当前连接",
            "Alexandra Konstantinopoulou’s iPhone 16 Pro" to "已配对", "我的 iPhone" to "已配对")
            else listOf("我的 iPhone" to "当前连接", "家人的 iPhone" to "已配对", "工作 iPhone" to "已配对")
        val list = h.activity.diPlayColumn()
        phones.forEachIndexed { i, (n, sub) -> list.addView(DiPlayPickRow(h.activity, n, sub, i == 0) {}) }
        h.view.showPhonePicker(list, {}, {})
        capture(name, h.shell, 590)
    }

    @Test fun picker590() = pickerShot("picker-590", false)
    @Test fun pickerLong590() = pickerShot("picker-long-590", true)

    @Test fun diagnostics590() {
        val h = home()
        h.view.show(model("idle"))
        h.view.openDiagnostics()
        capture("diag-590", h.shell, 590)
    }

    // ------------------------------------------------------------------ settings (real DiPlayActivity)

    private fun settingsShot(name: String, category: Int, height: Int) {
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(context, false)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        val activity = controller.get()
        (activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }.get(activity) as ExecutorService).shutdownNow()
        activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }.set(activity, PausedExecutorService())
        controller.create().start().postCreate(null).resume().postResume().visible()
        idle()
        views(activity.window.decorView).filterIsInstance<DiPlayTabs>().single().settingsTab.performClick()
        idle()
        views(activity.window.decorView).filterIsInstance<DiPlayCategoryRow>()
            .single { it.text.toString() == activity.getString(category) }.performClick()
        idle()
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        capture(name, root, height)
        controller.pause().stop().destroy()
    }

    @Test fun settingsConnection590() = settingsShot("settings-conn-590", R.string.diplay_connection_startup, 590)
    @Test fun settingsDisplay590() = settingsShot("settings-display-590", R.string.diplay_display, 590)
    @Test fun settingsSound590() = settingsShot("settings-sound-590", R.string.diplay_sound, 590)
    @Test fun settingsHud590() = settingsShot("settings-hud-590", R.string.diplay_hud_navigation, 590)
    @Test fun settingsAdvanced590() = settingsShot("settings-adv-590", R.string.diplay_advanced_diagnostics, 590)

    @Config(qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
    @Test fun settingsConnection720() = settingsShot("settings-conn-720", R.string.diplay_connection_startup, 720)

    // ------------------------------------------------------------------ capture + compare

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun capture(name: String, view: View, height: Int, reference: String = name) {
        val width = 1920
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // glass / shadows / environment resolve over several passes (store posts back to the main thread)
        repeat(8) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            bitmap.eraseColor(0)
            view.draw(Canvas(bitmap))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        }
        val nativeFile = File(out, "native/$name.png")
        FileOutputStream(nativeFile).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        compare(name, nativeFile, File(out, "approved/$reference.png"), height)
    }

    private fun compare(name: String, nativeFile: File, refFile: File, height: Int) {
        if (!refFile.isFile) return
        val native = ImageIO.read(nativeFile)
        val stage = ImageIO.read(refFile)
        // the approved stage is 1920×720; with the OEM bars the app occupies y 50..640
        val top = if (height == 590) 50 else 0
        val ref = stage.getSubimage(0, top, 1920, height)
        val w = 1920
        val diff = BufferedImage(w, height, BufferedImage.TYPE_INT_RGB)
        var sum = 0L
        var over16 = 0
        for (y in 0 until height) for (x in 0 until w) {
            val a = ref.getRGB(x, y)
            val b = native.getRGB(x, y)
            var d = 0
            for (sh in intArrayOf(16, 8, 0)) d = maxOf(d, abs(((a shr sh) and 255) - ((b shr sh) and 255)))
            sum += d
            if (d > 16) over16++
            val v = minOf(255, d * 3)
            diff.setRGB(x, y, (v shl 16) or ((v / 3) shl 8) or (v / 3))
        }
        ImageIO.write(diff, "png", File(out, "compare/$name-diff.png"))
        val side = BufferedImage(w, height * 2 + 8, BufferedImage.TYPE_INT_RGB)
        val g = side.createGraphics()
        g.drawImage(ref, 0, 0, null)
        g.drawImage(native, 0, height + 8, null)
        g.dispose()
        ImageIO.write(side, "png", File(out, "compare/$name-side.png"))
        val total = w.toLong() * height
        File(out, "compare/metrics.tsv").appendText(
            "%s\t%.2f\t%.2f%%\n".format(name, sum.toDouble() / total, over16 * 100.0 / total))
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }
}
