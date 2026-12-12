package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.Environment
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs

/**
 * Native review P2-2: how often the running forensics generation walks the diagnostic history when nothing
 * asks for it. Real runtime, real Store and producers; the counters are the Store's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BudgetScanFrequencyTest {
    private lateinit var app: Context
    private lateinit var base: File
    private lateinit var volume: File

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        File(app.filesDir, "logs").mkdirs()
        base = Files.createTempDirectory("budget-scan").toFile().canonicalFile
        volume = File(base, "sdcard").apply { mkdirs() }
        ShadowStatFs.registerStats(base, 4_000_000, 2_000_000, 2_000_000)
        ShadowEnvironment.setExternalStorageDirectory(volume.toPath())
        ShadowEnvironment.setExternalStoragePublicDirectory(File(volume, "Android/data/diplay/files").apply { mkdirs() }.toPath())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
    }

    @After fun tearDown() {
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        base.deleteRecursively()
    }

    @Test fun anIdleGenerationDoesNotWalkTheHistoryOnATimer() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val store = runtime.storeForTest!!
        Thread.sleep(500) // let the start-up work settle
        val passes = store.producerScanPasses
        val roots = store.rootScans
        Thread.sleep(11_500) // more than two of the former five-second periods, with no request of any kind
        val idlePasses = store.producerScanPasses - passes
        val idleRoots = store.rootScans - roots
        println("BUDGET_SCAN idle11.5s producerScanPasses=$idlePasses rootScans=$idleRoots")
        assertEquals("producer passes while idle", 0L, idlePasses)
        assertEquals("forensics root scans while idle", 0L, idleRoots)
    }

    @Test fun statusIsSampledWhenAskedAndEveryAdmissionStillScansFresh() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val store = runtime.storeForTest!!
        assertTrue(runtime.capabilities().getString("budgetState").startsWith("KNOWN_PATHS_BUDGETED"))

        // History that appears later is seen by the next admission immediately (never a stale status) ...
        File(volume, "${LegacyProducers.REPORT_PREFIX}later.txt").writeBytes(ByteArray(10_000))
        val before = store.producerScanPasses
        val granted = store.reserve(4096, emptyList(), "probe", evictable = false).reservation
        assertNotNull(granted)
        granted!!.release()
        assertTrue("a reserve scans the producers itself", store.producerScanPasses > before)
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_UNMOUNTED)
        assertNull("unknown history refuses at once, whatever the last status said",
            store.reserve(4096, emptyList(), "probe", evictable = false).reservation)
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)

        // ... and the status text follows when somebody asks for it.
        await { runtime.capabilities().getString("budgetState").contains("legacy_reports:actual=12288") }
        assertTrue(runtime.capabilities().getLong("budgetSampleAgeMs") >= 0)
    }

    /** Host numbers for one status sample on a tree of realistic size; not an H53 measurement. */
    @Test fun costOfOneStatusSampleOnARepresentativeTree() {
        val files = app.filesDir
        val root = File(files, "forensics-cost").apply { deleteRecursively(); mkdirs() }
        repeat(40) { i -> File(root, "incidents/incident-$i").apply { mkdirs() }.let { dir -> repeat(25) { File(dir, "part-$it.bin").writeBytes(ByteArray(2048)) } } }
        repeat(2000) { File(volume, "user-file-$it.dat").writeBytes(ByteArray(16)) }
        repeat(50) { File(volume, "${LegacyProducers.REPORT_PREFIX}$it.txt").writeBytes(ByteArray(4096)) }
        val external = app.getExternalFilesDir(null)!!
        File(external, "frame-trace").apply { mkdirs() }.let { dir -> repeat(8) { File(dir, "trace-$it.bin").writeBytes(ByteArray(4096)) } }
        File(external, LegacyProducers.AUDIO_CAPTURE_DIRECTORY).apply { mkdirs() }.let { dir -> repeat(20) { File(dir, "audio-$it.xcap").writeBytes(ByteArray(4096)) } }
        val store = ForensicsStore(root, ForensicsBudget.of(null), object : FreeSpace { override fun availableBytes() = 8L shl 30 },
            producers = LegacyProducers.of(files, external, true, volume))
        store.initialize()
        val threads = ManagementFactory.getThreadMXBean()
        fun sample() { store.chargedBytes(); store.producerReport() } // exactly what one status sample does
        repeat(5) { sample() }
        val passes = store.producerScanPasses; val roots = store.rootScans
        val cpu = threads.currentThreadCpuTime; val wall = System.nanoTime()
        val rounds = 20
        repeat(rounds) { sample() }
        val wallMs = (System.nanoTime() - wall) / 1e6 / rounds
        val cpuMs = (threads.currentThreadCpuTime - cpu) / 1e6 / rounds
        println("BUDGET_SCAN oneSample entries: incidents=1000 rootEntries=2050 reports=50 trace=8 audio=20 " +
            "producerScanPasses=${(store.producerScanPasses - passes) / rounds} rootScans=${(store.rootScans - roots) / rounds} " +
            "wallMs=%.2f cpuMs=%.2f (host)".format(wallMs, cpuMs))
        assertTrue(wallMs > 0)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }
}
