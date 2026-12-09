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
import com.shilapi.xcertplay.forensics.ForensicsRuntime
import com.shilapi.xcertplay.forensics.LegacyProducers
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
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticReportFailureReasonTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val activities = mutableListOf<ActivityController<*>>()
    private lateinit var base: File
    private lateinit var volume: File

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
        val lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        val activity = lifecycle.create().start().resume().visible().get()
        idle()
        return dialogAfter("diplay-connection-report") { call(activity, "saveConnectionReport") }
    }

    /** The settings page's export action on API 18 (its button and the dialog's retry call this entry). */
    private fun settingsSave(): Shown {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).also { activities += it }
        val activity = controller.get()
        val field = activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
        (field.get(activity) as ExecutorService).shutdownNow()
        field.set(activity, PausedExecutorService())
        controller.create().start().postCreate(null).resume().postResume().visible()
        idle()
        return dialogAfter("diplay-export") { call(activity, "chooseReportDestination") }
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
