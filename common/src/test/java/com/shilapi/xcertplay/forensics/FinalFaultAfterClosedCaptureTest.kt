package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.Environment
import android.os.StatFs
import com.shilapi.xcertplay.airplay.AudioPacketCapture
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs

/**
 * A5 independent review P2: an audio capture closed normally just before the runtime stops. Its promise is
 * returned to the Store by the disk worker; if the stop lands before the worker's next tick, the final fault
 * must not be refused because of that already finished file.
 *
 * Real runtime, real Store, the runtime's real capture provider and a real `AudioPacketCapture`. Nothing of
 * the product is replaced. The only arrangement is the platform: ONE `StatFs` block-size read made by the
 * forensics worker takes as long as the test holds it (a slow filesystem), which fixes the moment in the
 * worker's loop at which the close, the fault and the stop arrive. Every wait has a positive timeout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FinalFaultAfterClosedCaptureTest.SlowStatFs::class])
class FinalFaultAfterClosedCaptureTest {
    @Implements(StatFs::class)
    class SlowStatFs : ShadowStatFs() {
        @Implementation
        override fun getBlockSizeLong(): Long {
            if (Thread.currentThread().name.startsWith("diplay-forensics-") && slowOnce.compareAndSet(true, false)) {
                entered.countDown()
                mayFinish.await(20, TimeUnit.SECONDS)
            }
            return super.getBlockSizeLong()
        }
        companion object {
            val slowOnce = AtomicBoolean(false)
            @Volatile var entered = CountDownLatch(1)
            @Volatile var mayFinish = CountDownLatch(1)
        }
    }

    private lateinit var app: Context
    private lateinit var base: File
    private lateinit var captures: File
    private val kib = 1024L

    @Before fun setUp() {
        SlowStatFs.slowOnce.set(false)
        SlowStatFs.entered = CountDownLatch(1)
        SlowStatFs.mayFinish = CountDownLatch(1)
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        File(app.filesDir, "logs").mkdirs()
        File(app.filesDir, "forensics").deleteRecursively()
        base = Files.createTempDirectory("final-fault").toFile().canonicalFile
        val volume = File(base, "sdcard").apply { mkdirs() }
        ShadowStatFs.registerStats(base, 4_000_000, 2_000_000, 2_000_000)
        ShadowEnvironment.setExternalStorageDirectory(volume.toPath())
        ShadowEnvironment.setExternalStoragePublicDirectory(File(volume, "Android/data/diplay/files").apply { mkdirs() }.toPath())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        captures = File(app.getExternalFilesDir(null)!!.canonicalFile, LegacyProducers.AUDIO_CAPTURE_DIRECTORY).apply { deleteRecursively() }
    }

    @After fun tearDown() {
        SlowStatFs.slowOnce.set(false)
        SlowStatFs.mayFinish.countDown()
        ForensicsRuntime.stop()
        await("runtime exit") { !ForensicsRuntime.ownerPresent() }
        ShadowStatFs.reset()
        base.deleteRecursively()
        File(app.filesDir, "forensics").deleteRecursively()
    }

    private class Running(val runtime: ForensicsRuntime, val store: ForensicsStore, val capture: AudioPacketCapture, val other: Reservation)

    /**
     * A running generation with one admitted audio capture (its production 16 MiB promise, a few packets
     * written) and other, legitimate non-evictable diagnostics holding the rest of the budget: less than the
     * recorder's smallest incident (1 MiB) is left.
     */
    private fun runningWithATightBudget(): Running {
        val runtime = ForensicsRuntime.start(app)!!
        await("runtime running: ${runtime.startupStatus}") { runtime.startupStatus == "RUNNING" }
        val store = runtime.storeForTest!!
        val capture = AudioPacketCapture(captures, 102, provider = runtime.audioCaptureProvider(), audioType = "media")
        await("capture admitted: ${runtime.capabilities().getString("externalOutputs")}") { capture.file.isFile }
        repeat(8) { capture.record(ByteArray(48), ByteArray(20), it * 1024, null) }
        val remaining = store.limitBytes - store.chargedBytes()
        val other = store.reserve(remaining - 512 * kib, emptyList(), "other-diagnostics", evictable = false).reservation
            ?: throw AssertionError("fixture: the Store refused the other diagnostics: ${store.lastRefusal}")
        assertTrue("less than the smallest incident is left", store.limitBytes - store.chargedBytes() < 1024 * kib)
        return Running(runtime, store, capture, other)
    }

    private fun fault(detail: String) =
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, detail))

    private fun committedIncidents() = File(app.filesDir, "forensics/incidents").list().orEmpty().filter { OwnedNames.incident.matches(it) }
    private fun skipped(store: ForensicsStore) = EmergencyLog(store).records().filter { it.contains("SKIPPED_NO_SPACE") }
    private fun outputs(runtime: ForensicsRuntime) = runtime.capabilities().getString("externalOutputs")

    /** Holds the forensics worker inside its status scan: after this iteration's release point, before its tick. */
    private fun holdTheWorkerInsideItsStatusScan(runtime: ForensicsRuntime) {
        SlowStatFs.slowOnce.set(true)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!SlowStatFs.entered.await(200, TimeUnit.MILLISECONDS)) {
            runtime.capabilities() // asks the worker for a status sample once the last one is a second old
            if (System.nanoTime() > deadline) throw AssertionError("fixture: the worker never started a status scan")
        }
    }

    @Test fun theFinalFaultIsRecordedWhenACaptureClosedJustBeforeTheStop() {
        val fixture = runningWithATightBudget()
        holdTheWorkerInsideItsStatusScan(fixture.runtime)

        // While the worker is busy: the capture ends normally, a fault is raised, and the runtime is stopped.
        fixture.capture.close()
        val closed = outputs(fixture.runtime)
        assertTrue("the capture file is closed and confirmed, its promise not yet returned: $closed",
            closed.contains("writers=0") && !closed.contains("promised=0") && closed.contains("closeFailure="))
        fault("final fault before stop")
        ForensicsRuntime.stop()
        SlowStatFs.mayFinish.countDown()
        await("generation exit: ${fixture.runtime.startupStatus}") { fixture.runtime.exited }

        val skipped = skipped(fixture.store)
        val incidents = committedIncidents()
        assertTrue("the final fault was skipped for space that only a finished capture still held: $skipped; incidents=$incidents",
            skipped.isEmpty() && incidents.size == 1)
        val manifest = File(app.filesDir, "forensics/incidents/${incidents.single()}/manifest.json")
        assertTrue("the bundle is complete (manifest written)", manifest.isFile && manifest.readText().contains("HANDLER_STALL"))
        // The capture is history now: charged by what it actually wrote, and never deleted.
        assertTrue(fixture.capture.file.isFile && fixture.capture.file.length() > 24)
        assertFalse("the other diagnostics kept their reservation throughout", fixture.other.released)
        assertTrue(fixture.store.chargedBytes() <= fixture.store.limitBytes)
    }

    /** The other side of the same rule: a capture that is still OPEN keeps its whole promise until it is closed. */
    @Test fun anOpenCaptureKeepsItsPromiseAndTheFaultIsStillRefusedForSpace() {
        val fixture = runningWithATightBudget()
        val before = fixture.store.chargedBytes()
        fault("fault while the capture is still writing")
        ForensicsRuntime.stop()
        await("generation exit: ${fixture.runtime.startupStatus}") { fixture.runtime.exited }

        val skipped = skipped(fixture.store)
        assertEquals("refused for space, and said so: $skipped", 1, skipped.size)
        assertTrue(skipped.single(), skipped.single().contains("trigger=HANDLER_STALL"))
        assertTrue("no bundle was opened on the open capture's promise", committedIncidents().isEmpty())
        // The stop then closed the writer itself (revocation), which is what finally returns the promise.
        assertTrue(outputs(fixture.runtime), outputs(fixture.runtime).contains("writers=0 promised=0"))
        assertTrue(fixture.store.chargedBytes() < before)
        assertNotNull(fixture.capture.file.takeIf { it.isFile })
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("not reached within 20 s: $what")
            Thread.sleep(10)
        }
    }
}
