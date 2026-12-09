package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.Environment
import com.shilapi.xcertplay.DiagnosticExportStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs

/**
 * Native review P1-1: the runtime's dependency on the shared-storage report root, exercised through the
 * PRODUCTION wiring only. Nothing here replaces `externalOutputs`, `producers` or the disk queue by
 * reflection: the root is whatever `Environment` reports, its state is `Environment`'s, free space and
 * block size come from `StatFs`, and reports go through the real `DiagnosticExportStore.saveLegacy`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsStorageWiringTest {
    private lateinit var app: Context
    private lateinit var base: File
    private lateinit var volume: File
    private val pool = Executors.newSingleThreadExecutor()

    /** Counts every disk-side side effect a setup can start, so a retried setup cannot hide a second one. */
    private class CountingBackends : PrivilegedBackends {
        val restores = AtomicInteger()
        val privileged = AtomicInteger()
        val captures = AtomicInteger()
        val captureStarts = AtomicInteger()
        val captureStops = AtomicInteger()
        override fun restoreDebts(context: Context, store: ForensicsStore): List<String> { restores.incrementAndGet(); return emptyList() }
        override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? { privileged.incrementAndGet(); return null }
        override fun capture(context: Context, store: ForensicsStore): ManagedCapture? {
            captures.incrementAndGet()
            return object : ManagedCapture {
                override fun status() = "OK"
                override fun freeze(): List<File> = emptyList()
                override fun start() { captureStarts.incrementAndGet() }
                override fun heartbeat() {}
                override fun stop() { captureStops.incrementAndGet() }
            }
        }
        fun total() = restores.get() + privileged.get() + captures.get() + captureStarts.get()
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000) // ~8 GB free
        File(app.filesDir, "logs").mkdirs()
        base = Files.createTempDirectory("forensics-wiring").toFile().canonicalFile
        volume = File(base, "sdcard")
        ShadowStatFs.registerStats(base, 4_000_000, 2_000_000, 2_000_000)
    }

    @After fun tearDown() {
        pool.shutdownNow()
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        base.setReadable(true); volume.setReadable(true)
        base.deleteRecursively()
    }

    /** The volume as the platform reports it: root path, app files directory on it, and its mount state. */
    private fun report(root: File, state: String) {
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        ShadowEnvironment.setExternalStoragePublicDirectory(File(root, "Android/data/diplay/files").toPath())
        ShadowEnvironment.setExternalStorageState(state)
    }

    /**
     * The volume is not there at all. MEDIA_UNKNOWN is the shadow's state in which `getExternalFilesDir`
     * returns null (as a device does while unmounted) instead of creating directories under the root.
     */
    private fun absent() = report(volume, Environment.MEDIA_UNKNOWN)

    private fun mount(root: File = volume) {
        File(volume, "Android/data/diplay/files").mkdirs()
        report(root, Environment.MEDIA_MOUNTED)
    }

    private fun save(name: String, text: String): Result<File> = runCatching {
        // The production entry refuses the UI thread; reports are saved from a background thread.
        File(pool.submit<android.net.Uri> { DiagnosticExportStore.saveLegacy(app, name, text) }.get(10, TimeUnit.SECONDS).path!!)
    }

    private fun heartbeats() = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("diplay-forensics-heartbeat-") }
    private fun incidents() = File(app.filesDir, "forensics/incidents").list().orEmpty().toList()
    private fun trigger(detail: String) =
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, detail))

    @Test fun storageNotReadyAtStartKeepsTheMemoryFrontAndStartsDiskWorkOnceAfterMount() {
        absent() // boot auto-start before the volume exists at all
        val backends = CountingBackends()
        val runtime = ForensicsRuntime.start(app, backends)!!
        await { runtime.startupStatus != "STARTING" }

        assertTrue("waiting, not failed: ${runtime.startupStatus}", runtime.startupStatus.startsWith("WAITING_STORAGE:"))
        assertSame("the generation stays the owner while it waits", runtime, ForensicsRuntime.current())
        assertSame("sessions still get probes from this generation's front", runtime.installationForTest, ForensicsHub.current())
        assertNotNull(ForensicsHub.current())
        trigger("before-mount")
        assertEquals("no helper, capture or debt restore before the budget inputs are known", 0, backends.total())
        assertEquals(0, heartbeats())
        assertNull("no Store is adopted while external history is unknown", runtime.storeForTest)
        assertFalse("nothing is written under the forensics root", File(app.filesDir, "forensics").exists())
        val refused = save("${LegacyProducers.REPORT_PREFIX}waiting.txt", "x")
        assertTrue("a report is refused, not written without a budget", refused.isFailure)
        assertEquals("WAITING", runtime.capabilities().getString("startup").substringBefore('_'))

        // Old history only becomes visible with the mount; it must be counted, never assumed zero.
        volume.mkdirs()
        File(volume, "${LegacyProducers.REPORT_PREFIX}old.txt").writeText("history")
        mount()
        await { runtime.startupStatus == "RUNNING" }

        assertSame("the same generation continued; no second owner", runtime, ForensicsRuntime.current())
        assertEquals(1, backends.restores.get())
        assertEquals(1, backends.privileged.get())
        assertEquals(1, backends.captures.get())
        assertEquals(1, backends.captureStarts.get())
        assertEquals(1, heartbeats())
        val store = runtime.storeForTest!!
        assertTrue("history is charged: ${store.producerReport()}", store.producerReport().contains("legacy_reports:actual=4096"))
        await { incidents().any { it.startsWith(".tmp-incident-") } } // the buffered trigger was replayed
        assertEquals(1L, runtime.capabilities().getLong("earlySignalsReplayed"))
        val saved = save("${LegacyProducers.REPORT_PREFIX}after.txt", "after mount").getOrThrow()
        assertEquals(volume, saved.parentFile)
        assertEquals("after mount", saved.readText())
        assertSame("still exactly one Store", store, runtime.storeForTest)
        assertEquals(1, backends.captures.get())
    }

    @Test fun anUnmountedEmptyMountPointIsUnknownHistoryNotZero() {
        volume.mkdirs() // the mount point exists and lists as empty while the volume is not mounted
        report(volume, Environment.MEDIA_UNMOUNTED)
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus != "STARTING" }
        assertTrue("an empty mount point is not a scan: ${runtime.startupStatus}", runtime.startupStatus.startsWith("WAITING_STORAGE:"))
        assertNull(runtime.storeForTest)

        mount()
        await { runtime.startupStatus == "RUNNING" }
        assertTrue(runtime.capabilities().getString("budgetState").startsWith("KNOWN_PATHS_BUDGETED"))
    }

    @Test fun anUnreadableReportRootWaitsAndRecovers() {
        volume.mkdirs()
        mount()
        assumeTrue("needs POSIX permissions", volume.setReadable(false) && !volume.canRead())
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus != "STARTING" }
        assertTrue(runtime.startupStatus, runtime.startupStatus.startsWith("WAITING_STORAGE:"))
        volume.setReadable(true)
        await { runtime.startupStatus == "RUNNING" }
    }

    @Test fun thePlatformAliasOfTheRootIsResolvedButLinksInsideItStayUnknown() {
        volume.mkdirs()
        val alias = File(base, "sdcard-alias")
        assumeTrue("needs symbolic links", runCatching { Files.createSymbolicLink(alias.toPath(), volume.toPath()) }.isSuccess)
        mount(alias) // a ROM whose Environment root is itself a link to the real mount point
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus != "STARTING" }
        assertEquals("RUNNING", runtime.startupStatus)
        val saved = save("${LegacyProducers.REPORT_PREFIX}alias.txt", "through the alias").getOrThrow()
        assertEquals("written on the real volume", volume, saved.parentFile)

        // Only the platform's own root alias is trusted. A link INSIDE the root is still never followed.
        val outside = File(base, "outside.txt").apply { writeText("not ours") }
        val planted = File(volume, "${LegacyProducers.REPORT_PREFIX}planted.txt")
        Files.createSymbolicLink(planted.toPath(), outside.toPath())
        assertTrue("a planted link makes history unknown and refuses growth", save("${LegacyProducers.REPORT_PREFIX}refused.txt", "x").isFailure)
        assertNull(runtime.storeForTest!!.reserve(4096, emptyList(), "probe", evictable = false).reservation)
        assertEquals("not ours", outside.readText())
        planted.delete()
        assertEquals("ok", save("${LegacyProducers.REPORT_PREFIX}again.txt", "ok").getOrThrow().readText())
    }

    @Test fun storageLostWhileRunningRefusesGrowthStillCommitsItsOpenIncidentAndRecovers() {
        volume.mkdirs()
        mount()
        val backends = CountingBackends()
        val a = ForensicsRuntime.start(app, backends)!!
        await { a.startupStatus == "RUNNING" }
        trigger("before-loss")
        await { incidents().any { it.startsWith(".tmp-incident-") } }
        val store = a.storeForTest!!

        // The volume goes away under the running generation (unmount / USB storage mode).
        val parked = File(base, "sdcard.unmounted")
        assertTrue(volume.renameTo(parked))
        absent()
        val refusal = store.reserve(4096, emptyList(), "probe", evictable = false)
        assertNull("unknown external history is never treated as zero", refusal.reservation)
        assertTrue(refusal.detail, refusal.detail.contains("SCAN_UNKNOWN"))
        assertTrue(save("${LegacyProducers.REPORT_PREFIX}lost.txt", "x").isFailure)
        assertSame("the generation keeps running, degraded", a, ForensicsRuntime.current())
        assertEquals("RUNNING", a.startupStatus)

        // Its already-reserved incident must still be committed by its owner, not left for recovery.
        ForensicsRuntime.stop()
        await { a.exited }
        assertTrue("committed by its owner: ${incidents()}", incidents().any { OwnedNames.incident.matches(it) })
        assertTrue("no leftover bundle: ${incidents()}", incidents().none { it.startsWith(".tmp-") || it.endsWith(".incomplete") })
        assertEquals(1, backends.captureStops.get())
        assertEquals(0, heartbeats())

        // A new generation started while the volume is still gone waits instead of failing ...
        val b = ForensicsRuntime.start(app, backends)!!
        await { b.startupStatus != "STARTING" }
        assertTrue(b.startupStatus, b.startupStatus.startsWith("WAITING_STORAGE:"))
        assertEquals("the waiting generation started no second capture", 1, backends.captures.get())
        // ... and continues when it is back.
        assertTrue(parked.renameTo(volume))
        mount()
        await { b.startupStatus == "RUNNING" }
        assertEquals(2, backends.captures.get())
        assertEquals(1, heartbeats())
        assertNotNull(b.storeForTest!!.reserve(4096, emptyList(), "probe", evictable = false).reservation?.also { it.release() })
        assertEquals("back", save("${LegacyProducers.REPORT_PREFIX}back.txt", "back").getOrThrow().readText())
    }

    @Test fun aRunningGenerationRecoversByItselfWhenTheVolumeReturns() {
        volume.mkdirs()
        mount()
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val parked = File(base, "sdcard.unmounted")
        assertTrue(volume.renameTo(parked))
        absent()
        assertNull(runtime.storeForTest!!.reserve(4096, emptyList(), "probe", evictable = false).reservation)
        await { runtime.capabilities().getString("budgetState").startsWith("SCAN_UNKNOWN") }

        assertTrue(parked.renameTo(volume))
        mount()
        assertEquals("ok", save("${LegacyProducers.REPORT_PREFIX}returned.txt", "ok").getOrThrow().readText())
        await { runtime.capabilities().getString("budgetState").startsWith("KNOWN_PATHS_BUDGETED") }
        assertEquals("RUNNING", runtime.startupStatus)
    }

    @Test fun stoppingAWaitingGenerationStartsNothingAndHandsOverCleanly() {
        absent()
        val backends = CountingBackends()
        val a = ForensicsRuntime.start(app, backends)!!
        await { a.startupStatus != "STARTING" }
        assertTrue(a.startupStatus, a.startupStatus.startsWith("WAITING_STORAGE:"))
        ForensicsRuntime.stop()
        await { a.exited }
        assertEquals("CANCELLED_DURING_SETUP", a.startupStatus)
        assertEquals(0, backends.total())
        assertEquals(0, heartbeats())
        assertNull(ForensicsHub.current())

        volume.mkdirs()
        mount()
        val b = ForensicsRuntime.start(app, backends)!!
        await { b.startupStatus == "RUNNING" }
        assertEquals(a.generation + 1, b.generation)
        assertEquals(1, backends.captures.get())
        assertEquals(1, heartbeats())
    }

    /**
     * The app as the runtime sees it, with only the platform answer for the app-specific external directory
     * made controllable. Everything else (files, StatFs, Environment, the runtime's own calls) stays real.
     */
    private class AppDirectoryAnswers(base: Context) : android.content.ContextWrapper(base) {
        @Volatile var answer = "real"
        val calls = AtomicInteger()
        override fun getApplicationContext(): Context = this
        override fun getExternalFilesDir(type: String?): File? {
            calls.incrementAndGet()
            return when (answer) {
                "null" -> null
                "throws" -> throw IllegalStateException("mount service not answering")
                else -> super.getExternalFilesDir(type)
            }
        }
    }

    /** Independent review of A1: mounted shared root, but the app-specific external directory is not answerable. */
    @Test fun aMountedVolumeWhoseAppDirectoryCannotBeNamedIsUnknownHistoryNotZero() {
        volume.mkdirs()
        mount()
        // History of the two producers that live under the app-specific external directory, at the path
        // the platform itself names for this app on the mounted volume.
        val externalFiles = app.getExternalFilesDir(null)!!
        assertTrue("on the mounted volume: $externalFiles", externalFiles.canonicalPath.startsWith(volume.canonicalPath + File.separator))
        File(externalFiles, LegacyProducers.AUDIO_CAPTURE_DIRECTORY).mkdirs()
        File(externalFiles, "${LegacyProducers.AUDIO_CAPTURE_DIRECTORY}/audio-1-type-102.xcap").writeBytes(ByteArray(10_000))
        File(externalFiles, "frame-trace").mkdirs()
        File(externalFiles, "frame-trace/trace-old.bin").writeBytes(ByteArray(5_000))
        val context = AppDirectoryAnswers(app).apply { answer = "null" }
        val backends = CountingBackends()

        val runtime = ForensicsRuntime.start(context, backends)!!
        await { runtime.startupStatus != "STARTING" }
        assertTrue("a null app directory on a mounted volume is not 'no history': ${runtime.startupStatus} " +
            "producers=${runtime.storeForTest?.producerReport()}", runtime.startupStatus.startsWith("WAITING_STORAGE:"))
        assertTrue(runtime.startupStatus, runtime.startupStatus.contains("external_files_dir"))
        assertNull(runtime.storeForTest)
        assertEquals(0, backends.total())
        assertEquals(0, heartbeats())
        assertFalse(File(app.filesDir, "forensics").exists())
        assertTrue(save("${LegacyProducers.REPORT_PREFIX}null.txt", "x").isFailure)

        context.answer = "throws"
        val seen = context.calls.get()
        await { context.calls.get() > seen }
        await { runtime.startupStatus.contains("IllegalStateException") }
        assertTrue(runtime.startupStatus, runtime.startupStatus.startsWith("WAITING_STORAGE:"))
        assertNull(runtime.storeForTest)
        assertEquals(0, backends.total())
        assertTrue(save("${LegacyProducers.REPORT_PREFIX}throws.txt", "x").isFailure)

        context.answer = "real"
        await { runtime.startupStatus == "RUNNING" }
        assertSame("the same generation continued", runtime, ForensicsRuntime.current())
        assertEquals(1, backends.restores.get())
        assertEquals(1, backends.captures.get())
        assertEquals(1, backends.captureStarts.get())
        assertEquals(1, heartbeats())
        val report = runtime.storeForTest!!.producerReport()
        // directory block + 10 000 B rounded to 4 KiB blocks; the internal directory does not exist yet.
        assertTrue("external capture history is charged: $report", report.contains("audio_captures:actual=${4096 + 12288},"))
        // directory block + 5 000 B rounded; charged as the ACTIVE trace directory, with its 64 MiB bound.
        assertTrue("external trace history is charged: $report", report.contains("frame_trace:actual=${4096 + 8192},"))
        assertEquals("ok", save("${LegacyProducers.REPORT_PREFIX}ok.txt", "ok").getOrThrow().readText())
    }

    /** Native review P2-1: the refusing owner names the kind of failure; entries never parse messages. */
    @Test fun aRefusedReportCarriesItsKindFromTheOwnerAndKeepsTheDetailForLogs() {
        fun kind(result: Result<File>): DiagnosticSaveFailure {
            // `save` unwraps through a Future: the production exception is the cause.
            val error = generateSequence(result.exceptionOrNull()) { it.cause }.filterIsInstance<DiagnosticSaveException>().first()
            assertTrue("detail kept: ${error.message}", !error.message.isNullOrEmpty())
            return error.failure
        }
        volume.mkdirs()
        mount()
        assertEquals("no owner in this process", DiagnosticSaveFailure.NOT_RUNNING, kind(save("${LegacyProducers.REPORT_PREFIX}none.txt", "x")))

        val context = AppDirectoryAnswers(app).apply { answer = "null" }
        val waiting = ForensicsRuntime.start(context)!!
        await { waiting.startupStatus.startsWith("WAITING_STORAGE:") }
        assertEquals(DiagnosticSaveFailure.STORAGE_NOT_READY, kind(save("${LegacyProducers.REPORT_PREFIX}waiting.txt", "x")))
        context.answer = "real"
        await { waiting.startupStatus == "RUNNING" }

        // The single disk worker is held by another piece of diagnostic work (here: an optional audio
        // output whose consumer is slow). The report gets no answer in time: busy, not "storage".
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        waiting.audioCaptureProvider().request(File(app.filesDir, LegacyProducers.AUDIO_CAPTURE_DIRECTORY), 102, "media", 1024) { output ->
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            output?.stream?.close()
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val busy = save("${LegacyProducers.REPORT_PREFIX}busy.txt", "x")
        release.countDown()
        assertEquals(DiagnosticSaveFailure.BUSY, kind(busy))
        assertTrue("the worker never opened the abandoned request", volume.list().orEmpty().none { it.endsWith("busy.txt") })

        // A full diagnostic budget and a volume below the floor are different answers.
        java.io.RandomAccessFile(File(volume, "${LegacyProducers.REPORT_PREFIX}huge.txt"), "rw").use { it.setLength(300L * 1024 * 1024) }
        assertEquals(DiagnosticSaveFailure.LIMIT_REACHED, kind(save("${LegacyProducers.REPORT_PREFIX}full.txt", "x")))
        assertTrue(File(volume, "${LegacyProducers.REPORT_PREFIX}huge.txt").delete())
        ShadowStatFs.registerStats(volume, 4_000_000, 1_000, 1_000)
        assertEquals(DiagnosticSaveFailure.LOW_SPACE, kind(save("${LegacyProducers.REPORT_PREFIX}low.txt", "x")))
        ShadowStatFs.registerStats(volume, 4_000_000, 2_000_000, 2_000_000)
        assertEquals("ok", save("${LegacyProducers.REPORT_PREFIX}fine.txt", "ok").getOrThrow().readText())

        ForensicsRuntime.stop()
        assertTrue("a stopping generation asks to retry, never claims a storage fault",
            kind(save("${LegacyProducers.REPORT_PREFIX}stopping.txt", "x")) in setOf(DiagnosticSaveFailure.TRY_LATER, DiagnosticSaveFailure.NOT_RUNNING))
    }

    /** What the gap costs: the same disk, listed with and without the app directory. */
    @Test fun producersBuiltWithoutTheAppDirectoryDoNotSeeItsHistory() {
        volume.mkdirs()
        val externalFiles = File(volume, "Android/data/diplay/files")
        File(externalFiles, LegacyProducers.AUDIO_CAPTURE_DIRECTORY).mkdirs()
        File(externalFiles, "${LegacyProducers.AUDIO_CAPTURE_DIRECTORY}/audio-1-type-102.xcap").writeBytes(ByteArray(10_000))
        fun charged(external: File?) = LegacyProducers.of(app.filesDir, external, false, volume)
            .filter { it.name == "audio_captures" }.sumOf { it.actual(4096) }
        assertEquals(4096L + 12288L, charged(externalFiles))
        assertEquals("this is why null must never reach the producer list while the volume is mounted", 0L, charged(null))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }
}
