// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Environment
import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.forensics.ForensicsRuntime
import com.shilapi.xcertplay.forensics.LegacyProducers
import com.shilapi.xcertplay.hud.GeelyNavigationReport
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.util.ReflectionHelpers

/**
 * Native review P2-1: when a report cannot be saved, BOTH entries (the Host main screen and the settings
 * export) must tell the user what is wrong and what to do, in the app's language, without raw exception
 * names or internal reason codes. Real Activities, the real API18 save path (`saveLegacy`), the real
 * forensics runtime and Store; only the platform (mount state, free space, API level) is arranged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi", shadows = [DiagnosticReportFailureReasonTest.UnreadableFreeSpace::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticReportFailureReasonTest {
    /**
     * The platform's StatFs with one extra arrangement: the free-space read can fail while the block size
     * still answers (the production reader turns that failure into "unknown", -1).
     */
    @org.robolectric.annotation.Implements(android.os.StatFs::class)
    class UnreadableFreeSpace : ShadowStatFs() {
        @org.robolectric.annotation.Implementation
        override fun getAvailableBytes(): Long {
            if (unreadable) throw IllegalStateException("statfs: free space unavailable")
            return super.getAvailableBytes()
        }
        companion object { @Volatile var unreadable = false }
    }

    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val activities = mutableListOf<ActivityController<*>>()
    private lateinit var base: File
    private lateinit var volume: File
    private var releaseWorker: java.util.concurrent.CountDownLatch? = null

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000) // ~8 GB free
        File(app.filesDir, "logs").mkdirs()
        base = Files.createTempDirectory("report-reason").toFile().canonicalFile
        volume = File(base, "sdcard").apply { mkdirs() }
    }

    @After fun tearDown() {
        UnreadableFreeSpace.unreadable = false
        releaseWorker?.countDown()
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 29)
        activities.asReversed().forEach { runCatching { it.close() } }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        CarPlayBackgroundSession.clear()
        setBootstrapReady(false)
        ShadowStatFs.reset()
        base.deleteRecursively()
    }

    // ------------------------------------------------------------------------------------- platform

    private fun mounted(freeBlocks: Int = 2_000_000) {
        ShadowEnvironment.setExternalStorageDirectory(volume.toPath())
        ShadowEnvironment.setExternalStoragePublicDirectory(File(volume, "Android/data/diplay/files").apply { mkdirs() }.toPath())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        ShadowStatFs.registerStats(volume, 4_000_000, freeBlocks, freeBlocks)
    }

    private fun unmounted() {
        ShadowEnvironment.setExternalStorageDirectory(volume.toPath())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_UNMOUNTED)
    }

    private fun runningForensics(): ForensicsRuntime {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        return runtime
    }

    // ---------------------------------------------------------------------------------- entry points

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun call(target: Any, name: String): Any? =
        target.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)

    private class Shown(val title: String, val message: String) {
        val all get() = "$title\n$message"
    }

    /** Runs a save entry as the head unit does (API 18: straight to the storage root) and returns its dialog. */
    private fun dialogAfter(worker: String, entry: () -> Unit): Shown {
        ShadowAlertDialog.reset()
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 18)
        entry()
        await { Thread.getAllStackTraces().keys.none { it.isAlive && it.name == worker } }
        idle()
        val dialog: AlertDialog = ShadowAlertDialog.getLatestAlertDialog() ?: throw AssertionError("no dialog was shown")
        val shadow = shadowOf(dialog)
        return Shown(shadow.title?.toString().orEmpty(), shadow.message?.toString().orEmpty())
    }

    /** The Host main screen's "save diagnostic report" action (both of its buttons call this entry). */
    private fun hostSave(): Shown {
        val activity = openHost().get()
        return dialogAfter("diplay-connection-report") { call(activity, "saveConnectionReport") }
    }

    private fun openHost(): ActivityController<CarPlayHostActivity> {
        val lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        lifecycle.create().start().resume().visible()
        idle()
        return lifecycle
    }

    /** The settings page's export action on API 18 (its button and the dialog's retry call this entry). */
    private fun settingsSave(): Shown {
        val activity = openSettings().get()
        return dialogAfter("diplay-export") { call(activity, "chooseReportDestination") }
    }

    private fun openSettings(): ActivityController<DiPlayActivity> {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).also { activities += it }
        val activity = controller.get()
        val field = activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
        (field.get(activity) as ExecutorService).shutdownNow()
        field.set(activity, PausedExecutorService())
        controller.create().start().postCreate(null).resume().postResume().visible()
        idle()
        return controller
    }

    /**
     * Holds the single disk worker with other diagnostic work (an optional audio output whose consumer is
     * slow), so a report gets no answer in time. No incident is being recorded.
     */
    private fun occupyDiskWorker(runtime: ForensicsRuntime) {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1).also { releaseWorker = it }
        runtime.audioCaptureProvider().request(File(app.filesDir, LegacyProducers.AUDIO_CAPTURE_DIRECTORY), 102, "media", 1024) { output ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            output?.stream?.close()
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    private fun failureLogs() = org.robolectric.shadows.ShadowLog.getLogs()
        .filter { it.msg?.contains("diagnostic report not saved") == true }

    /** Starts a save, removes the page while the save is still waiting, and lets the save fail afterwards. */
    private fun saveFailsAfterThePageIsGone(worker: String, controller: ActivityController<*>, entry: String, expectedEntry: String) {
        val runtime = runningForensics()
        occupyDiskWorker(runtime)
        org.robolectric.shadows.ShadowLog.clear()
        ShadowAlertDialog.reset()
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 18)
        call(controller.get(), entry)
        // The API level stays at 18 until the save thread has ended: it chooses its save path after it has
        // built the report text, which can be later than this line.
        controller.pause().stop().destroy() // the user left, or the Host was rebuilt, before the result
        await { Thread.getAllStackTraces().keys.none { it.isAlive && it.name == worker } }
        idle()

        assertEquals("no stale dialog on a destroyed page", null, ShadowAlertDialog.getLatestAlertDialog())
        assertTrue("the same generation is still the only owner", ForensicsRuntime.current() === runtime)
        val logged = failureLogs()
        assertEquals("the original failure is logged once: ${logged.map { it.msg }}", 1, logged.size)
        val line = logged.single()
        assertTrue(line.msg, line.msg.contains("entry=$expectedEntry") && line.msg.contains("kind=BUSY") && line.msg.contains("worker_timeout"))
        assertTrue("with the untouched exception", line.throwable is com.shilapi.xcertplay.forensics.DiagnosticSaveException)
    }

    private fun text(name: String): String {
        val id = app.resources.getIdentifier(name, "string", app.packageName)
        return if (id == 0) "<no string resource $name>" else app.getString(id)
    }

    private fun assertUserFacing(shown: Shown, reason: String) {
        assertEquals("the reason and what to do about it (shown: ${shown.all})", text(reason), shown.message)
        assertEquals("a title that names the situation", text("could_not_save_the_report"), shown.title)
        for (internal in listOf("Exception", "SCAN_UNKNOWN", "diagnostic_", "QUOTA", "LOW_SPACE", "/", "uid", "available="))
            assertFalse("no internal detail ($internal) in: ${shown.all}", shown.all.contains(internal))
    }

    // ------------------------------------------------------------------------------------- the cases

    @Test fun hostSaysStorageIsNotReadyWhenTheVolumeIsNotMounted() {
        unmounted()
        assertUserFacing(hostSave(), "report_failure_storage_not_ready")
        assertEquals("nothing was written", emptyList<String>(), volume.list().orEmpty().toList())
    }

    private fun replayRoute(diagnostic: (String) -> Unit = {}, limits: Boolean = false) {
        // Exercise the shared module's internal worker without widening its API or attaching a HUD sink.
        val type = Class.forName("com.shilapi.xcertplay.hud.GeelyNavigationObservation")
        val submitted = java.util.concurrent.CountDownLatch(if (limits) 2 else 1)
        val save: (GeelyNavigationReport) -> Unit = {
            NavigationReportAutoSave.enqueue(app, it)
            submitted.countDown()
        }
        val worker = type.getConstructor(Boolean::class.javaPrimitiveType, Function1::class.java,
            Boolean::class.javaPrimitiveType, Function1::class.java).newInstance(true, save, limits, diagnostic)
        try {
            val token = type.getMethod("beginChannel", Int::class.javaPrimitiveType).invoke(worker, 1)
            val accept = type.getMethod("accept", Long::class.javaPrimitiveType, Iap2Frame::class.java)
            fun send(id: Int, bytes: ByteArray) {
                assertEquals(true, accept.invoke(worker, token, Iap2Frame(id, bytes)))
            }
            send(0x5202, byteArrayOf(0, 6, 0, 1, 0, 1, 0, 5, 0, 3, 2, 0, 5, 0, 8, 0))
            for (sample in listOf(40, 40, 60)) {
                send(0x5201, byteArrayOf(0, 5, 0, 1, 1, 0, 8, 0, 3, 82, 79, 65, 68,
                    0, 6, 0, 13, 0, 1, 0, 6, 0, 31, 0, sample.toByte()))
            }
            send(0x5201, byteArrayOf(0, 5, 0, 1, 0))
            assertTrue("save must be submitted before disconnect", submitted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            type.getMethod("close").invoke(worker)
        }
    }

    private fun automaticReports() = volume.listFiles().orEmpty().filter {
        it.name.startsWith(LegacyProducers.REPORT_PREFIX + "导航-")
    }

    @Test fun limitEvidenceAndOriginalReportBothReachStorage() {
        mounted()
        runningForensics()
        replayRoute(limits = true)
        assertTrue(NavigationReportAutoSave.awaitIdle(5_000))
        assertEquals(1, automaticReports().size)
        val report = volume.listFiles().orEmpty().single {
            it.name.startsWith(LegacyProducers.REPORT_PREFIX + "限速-")
        }.readLines()
        assertTrue(report.any { "reason=limit-routeEnd droppedLines=0" in it })
        assertTrue(report.any { "field=31/2 rawNumber=60" in it })
        assertFalse(report.any { "ROAD" in it })
        assertEquals("endOfReport lines=" + (report.size - 3), report.last())
    }

    @Test fun automaticSaveHonoursStorageFloorAndTheNextRouteStillSaves() {
        mounted()
        runningForensics()
        ShadowStatFs.registerStats(volume, 4_000_000, 1_000, 1_000)
        replayRoute()
        assertTrue(NavigationReportAutoSave.awaitIdle(5_000))
        assertTrue(automaticReports().isEmpty())
        assertTrue(failureLogs().any { "entry=navigation kind=LOW_SPACE" in it.msg.orEmpty() })
        mounted()
        replayRoute()
        assertTrue(NavigationReportAutoSave.awaitIdle(5_000))
        assertEquals(1, automaticReports().size)
    }

    @Test fun automaticSaveRetriesTransientUnmountWithoutAnotherRoute() {
        mounted()
        runningForensics()
        unmounted()
        replayRoute()
        assertFalse(NavigationReportAutoSave.awaitIdle(150))
        assertTrue(automaticReports().isEmpty())
        mounted()
        assertTrue(NavigationReportAutoSave.awaitIdle(6_000))
        assertEquals(1, automaticReports().size)
    }

    @Test fun settingsReportKeepsNavigationFieldChangesAcrossLogRotation() {
        mounted()
        runningForensics()
        val host = openHost().get()
        val log = SessionLogFile(File(app.filesDir, "logs/diplay.log"))
        log.reset("synthetic navigation replay")
        ReflectionHelpers.setField(host, "sessionLog", log)
        val listener = host.javaClass.getDeclaredMethod("createSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(host, 0) as AirPlaySessionListener
        ReflectionHelpers.setField(host, "menuOpen", true)
        replayRoute(listener::onDebugLog)
        assertTrue(AsyncDiagnosticLog.awaitIdle(2_000))
        // There must already be a navigation-only file before the user opens Settings.
        assertTrue(NavigationReportAutoSave.awaitIdle(5_000))
        val automatic = automaticReports().singleOrNull()
        assertNotNull("no automatic report after route end", automatic)
        val summary = automatic!!.readText()
        assertTrue(summary, "reason=routeEnd droppedLines=0" in summary && "endOfReport lines=2" in summary)
        assertTrue(summary, Regex("31/2=40@[0-9]+>60@[0-9]+#3~1").containsMatchIn(summary))
        assertTrue("msg=5202" in summary)
        assertFalse("ROAD" in summary || "synthetic navigation replay" in summary)
        log.reset("next session")
        val saved = settingsSave()
        val report = volume.listFiles().orEmpty().singleOrNull {
            it != automatic && it.name.startsWith(LegacyProducers.REPORT_PREFIX)
        }
        assertNotNull(saved.all, report)
        val lines = report!!.readLines().filter { "GEELY_NAV_FIELDS " in it }
        assertEquals(1, lines.count { "event=ready" in it })
        assertEquals(1, lines.count { "msg=5202" in it })
        val route = lines.single { "msg=5201" in it }
        assertTrue(route, Regex("31/2=40@[0-9]+>60@[0-9]+#3~1").containsMatchIn(route))
        assertTrue(route, "3/4#3~0" in route)
        assertFalse(lines.any { "ROAD" in it })
    }

    @Test fun hostSaysSpaceIsLowWhenTheVolumeIsBelowTheFloor() {
        mounted()
        runningForensics()
        ShadowStatFs.registerStats(volume, 4_000_000, 1_000, 1_000) // ~4 MB left, far below the 512 MiB floor
        assertUserFacing(hostSave(), "report_failure_low_space")
        assertTrue("no report was created", volume.list().orEmpty().none { it.startsWith(LegacyProducers.REPORT_PREFIX) })
    }

    @Test fun settingsSaysTheDiagnosticLimitIsReachedWhenHistoryFillsTheBudget() {
        mounted()
        // Old reports on the volume already exceed the default 256 MiB diagnostic budget (sparse file).
        RandomAccessFile(File(volume, "${LegacyProducers.REPORT_PREFIX}old.txt"), "rw").use { it.setLength(300L * 1024 * 1024) }
        runningForensics()
        assertUserFacing(settingsSave(), "report_failure_limit_reached")
        assertEquals("history is kept, nothing new is created", listOf("${LegacyProducers.REPORT_PREFIX}old.txt"),
            volume.list().orEmpty().filter { it.startsWith(LegacyProducers.REPORT_PREFIX) })
    }

    @Test fun settingsSaysDiagnosticStorageIsNotRunningWhenTheHostNeverStartedIt() {
        mounted()
        assertFalse(ForensicsRuntime.ownerPresent()) // e.g. the Host's start-up check failed and sent the user here
        assertUserFacing(settingsSave(), "report_failure_not_running")
    }

    @Test fun settingsSaysStorageIsNotReadyWhileTheRuntimeIsStillWaitingForIt() {
        mounted()
        // The volume answers "mounted" to the export, but this generation cannot name the app's directory
        // on it yet, so its budget inputs are unknown and it is still waiting.
        val unanswered = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDir(type: String?): File? = null
        }
        val runtime = ForensicsRuntime.start(unanswered)!!
        await { runtime.startupStatus.startsWith("WAITING_STORAGE:") }
        assertUserFacing(settingsSave(), "report_failure_storage_not_ready")
        assertTrue(runtime.startupStatus, runtime.startupStatus.startsWith("WAITING_STORAGE:"))
    }

    // ------------------------------------------------------------- independent review of A2 (three P2)

    @Test fun hostSaysStorageIsNotReadyWhenFreeSpaceCannotBeRead() {
        mounted()
        runningForensics()
        UnreadableFreeSpace.unreadable = true // the platform read fails: unknown, not "low"
        assertUserFacing(hostSave(), "report_failure_storage_not_ready")
        assertTrue("still refused, nothing written", volume.list().orEmpty().none { it.startsWith(LegacyProducers.REPORT_PREFIX) })
    }

    @Test fun settingsSaysStorageIsNotReadyWhenFreeSpaceCannotBeRead() {
        mounted()
        val runtime = runningForensics()
        UnreadableFreeSpace.unreadable = true
        assertUserFacing(settingsSave(), "report_failure_storage_not_ready")
        assertTrue(volume.list().orEmpty().none { it.startsWith(LegacyProducers.REPORT_PREFIX) })
        UnreadableFreeSpace.unreadable = false
        // A KNOWN shortage keeps its own answer.
        ShadowStatFs.registerStats(volume, 4_000_000, 1_000, 1_000)
        assertUserFacing(settingsSave(), "report_failure_low_space")
        assertTrue(runtime.startupStatus, runtime.startupStatus == "RUNNING")
    }

    @Test fun aBusyWorkerIsReportedAsBusyWithoutClaimingAnIncidentIsBeingRecorded() {
        mounted()
        occupyDiskWorker(runningForensics())
        val shown = settingsSave()
        assertUserFacing(shown, "report_failure_busy")
        for (claim in listOf("故障", "记录", "事件"))
            assertFalse("only 'busy' is known, not what the worker is doing ($claim): ${shown.message}", shown.message.contains(claim))
        val english = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.ENGLISH) })
            .getString(app.resources.getIdentifier("report_failure_busy", "string", app.packageName))
        for (claim in listOf("recording", "event", "incident"))
            assertFalse("$claim: $english", english.contains(claim, ignoreCase = true))
    }

    @Test fun hostLogsTheOriginalFailureEvenWhenItsWindowIsGoneBeforeTheResult() {
        mounted()
        saveFailsAfterThePageIsGone("diplay-connection-report", openHost(), "saveConnectionReport", "host")
    }

    @Test fun settingsLogsTheOriginalFailureEvenWhenThePageIsGoneBeforeTheResult() {
        mounted()
        saveFailsAfterThePageIsGone("diplay-export", openSettings(), "chooseReportDestination", "settings")
    }

    @Test fun everyReasonIsTranslatedInAllSixLanguagesAndFreeOfInternalCodes() {
        val names = listOf("storage_not_ready", "low_space", "limit_reached", "busy", "try_later", "not_running", "other")
            .map { "report_failure_$it" }
        fun localized(language: String): Context = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
        val english = localized("en")
        for (name in names) {
            val id = app.resources.getIdentifier(name, "string", app.packageName)
            assertTrue("string resource $name exists", id != 0)
            val default = english.getString(id)
            assertNotNull(default)
            for (language in listOf("zh-CN", "ar", "es", "ru", "uk")) {
                val value = localized(language).getString(id)
                assertNotEquals("$name is translated for $language", default, value)
                assertFalse("$name/$language has no placeholder or code: $value", value.contains('%') || value.contains('_'))
            }
        }
        assertEquals("each reason reads differently", names.size, names.map { english.getString(app.resources.getIdentifier(it, "string", app.packageName)) }.toSet().size)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }
}
