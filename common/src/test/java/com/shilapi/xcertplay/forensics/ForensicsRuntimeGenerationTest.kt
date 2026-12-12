package com.shilapi.xcertplay.forensics

import android.content.Context
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/** Regression for INDEPENDENT-RECORDER-REVIEW P1-2 (generation ownership across stop/start). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsRuntimeGenerationTest {
    private lateinit var app: Context

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000) // ~8 GB free
        // The runtime starts its disk side only on a mounted shared volume (Robolectric defaults to "removed").
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        File(app.filesDir, "logs").mkdirs()
    }

    @After fun tearDown() {
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
    }

    @Test fun externalBufferedWriterMustConfirmCloseBeforePendingGenerationStarts() {
        val a = ForensicsRuntime.start(app)!!
        await { a.startupStatus == "RUNNING" }
        val store = a.storeForTest!!
        val directory = java.nio.file.Files.createTempDirectory("runtime-external").toFile().canonicalFile
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outputs = ExternalDiagnosticOutputs(store, listOf(File(directory,"audio")), directory,
            { FreeSpace { Long.MAX_VALUE/4 } }, openFile = { file ->
                val raw = java.io.FileOutputStream(file)
                object : java.io.OutputStream() {
                    override fun write(value: Int) = raw.write(value)
                    override fun close() { entered.countDown(); release.await(10,TimeUnit.SECONDS); raw.close() }
                }
            })
        ForensicsRuntime::class.java.getDeclaredField("externalOutputs").apply { isAccessible = true }.set(a,outputs)
        val writer = outputs.openReport("${LegacyProducers.REPORT_PREFIX}generation.txt",32)
        writer.stream.write(byteArrayOf(1,2,3))
        val oldProvider = a.audioCaptureProvider()
        try {
            ForensicsRuntime.stop()
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val b = ForensicsRuntime.start(app)!!
            assertEquals("QUEUED_FRONT_READY",b.startupStatus)
            assertNull(b.storeForTest)
            assertTrue(ForensicsRuntime.ownerPresent())
            assertTrue(!a.exited)
            oldProvider.request(File(directory,"audio"),100,"late",1024) { assertNull(it) }
            release.countDown()
            await { b.startupStatus == "RUNNING" }
            assertTrue(a.exited)
            assertEquals(3,writer.file.length())
            assertThrows(java.io.IOException::class.java) { writer.stream.write(4) }
        } finally { release.countDown(); directory.deleteRecursively() }
    }

    @Test fun productionReportEntryUsesCurrentWorkerBudgetAndPreservesSameName() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val directory = java.nio.file.Files.createTempDirectory("runtime-report").toFile().canonicalFile
        val adapter = ExternalDiagnosticOutputs(runtime.storeForTest!!,emptyList(),directory,{ FreeSpace { Long.MAX_VALUE/4 } })
        ForensicsRuntime::class.java.getDeclaredField("externalOutputs").apply { isAccessible=true }.set(runtime,adapter)
        val old = File(directory,"${LegacyProducers.REPORT_PREFIX}same.txt").apply { writeText("old evidence") }
        val method = com.shilapi.xcertplay.DiagnosticExportStore.javaClass.getDeclaredMethod("writeLegacyFile",File::class.java,String::class.java,String::class.java).apply { isAccessible=true }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val content = "中文😀 malformed:" + '\uD800'
            val file = pool.submit<File> { method.invoke(com.shilapi.xcertplay.DiagnosticExportStore,directory,old.name,content) as File }.get(5,TimeUnit.SECONDS)
            assertEquals("old evidence",old.readText())
            org.junit.Assert.assertNotEquals(old,file)
            org.junit.Assert.assertArrayEquals(content.toByteArray(Charsets.UTF_8),file.readBytes())
        } finally { pool.shutdownNow(); ForensicsRuntime.stop();await { !ForensicsRuntime.ownerPresent() };directory.deleteRecursively() }
    }

    @Test fun audioSetupNeverWaitsForBusyIncidentDiskWorker() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val directory = java.nio.file.Files.createTempDirectory("async-audio").toFile().canonicalFile
        val audio = File(directory,"audio")
        val adapter = ExternalDiagnosticOutputs(runtime.storeForTest!!,listOf(audio),directory,{ FreeSpace { Long.MAX_VALUE/4 } })
        ForensicsRuntime::class.java.getDeclaredField("externalOutputs").apply { isAccessible=true }.set(runtime,adapter)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Suppress("UNCHECKED_CAST")
        val queue = ForensicsRuntime::class.java.getDeclaredField("diskRequests").apply { isAccessible=true }.get(runtime) as java.util.Queue<() -> Unit>
        queue.add { entered.countDown(); release.await(5,TimeUnit.SECONDS) }
        val thread = ForensicsRuntime::class.java.getDeclaredField("worker").apply { isAccessible=true }.get(runtime) as Thread
        java.util.concurrent.locks.LockSupport.unpark(thread)
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        val returned = CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val delivered = CountDownLatch(1)
        val provider = runtime.audioCaptureProvider()
        val setup = pool.submit<com.shilapi.xcertplay.airplay.AudioPacketCapture> {
            com.shilapi.xcertplay.airplay.AudioPacketCapture(audio,100,provider=com.shilapi.xcertplay.airplay.AudioCaptureOutputProvider { dir,type,audioType,bytes,ready ->
                provider.request(dir,type,audioType,bytes) { output -> try { ready(output) } finally { delivered.countDown() } }
            }).also { returned.countDown() }
        }
        try {
            assertTrue("real capture construction in onAudio must not wait for disk before listen/SETUP response",returned.await(500,TimeUnit.MILLISECONDS))
            val capture = setup.get()
            capture.record(byteArrayOf(1),null,null,null) // no buffered packets before admission
            capture.close() // late readiness must close rather than resurrect this capture
            release.countDown()
            assertTrue("late ready callback really finished",delivered.await(5,TimeUnit.SECONDS))
            assertTrue(adapter.describe().contains("writers=0"))
        } finally {
            release.countDown()
            runCatching { setup.get(4,TimeUnit.SECONDS).close() }
            pool.shutdownNow()
            ForensicsRuntime.stop();await { !ForensicsRuntime.ownerPresent() }
            directory.deleteRecursively()
        }
    }

    @Test fun boundedAudioRequestsRefuseOverflowAndCallbacksFinishExactlyOnce() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val directory = java.nio.file.Files.createTempDirectory("async-queue").toFile().canonicalFile
        val audio = File(directory,"audio")
        val adapter = ExternalDiagnosticOutputs(runtime.storeForTest!!,listOf(audio),directory,{ FreeSpace { Long.MAX_VALUE/4 } })
        ForensicsRuntime::class.java.getDeclaredField("externalOutputs").apply { isAccessible=true }.set(runtime,adapter)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Suppress("UNCHECKED_CAST")
        val queue = ForensicsRuntime::class.java.getDeclaredField("diskRequests").apply { isAccessible=true }.get(runtime) as java.util.Queue<() -> Unit>
        queue.add { entered.countDown(); release.await(5,TimeUnit.SECONDS) }
        java.util.concurrent.locks.LockSupport.unpark(ForensicsRuntime::class.java.getDeclaredField("worker").apply { isAccessible=true }.get(runtime) as Thread)
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        val counts = java.util.concurrent.atomic.AtomicIntegerArray(33)
        val callbacks = CountDownLatch(33)
        val refused = java.util.concurrent.atomic.AtomicInteger()
        try {
            repeat(33) { index -> runtime.audioCaptureProvider().request(audio,100,"type-$index",1024) {
                counts.incrementAndGet(index)
                if (it == null) refused.incrementAndGet() else it.stream.close()
                callbacks.countDown()
            } }
            assertEquals(32,queue.size)
            assertEquals(1,refused.get())
            release.countDown()
            assertTrue(callbacks.await(5,TimeUnit.SECONDS))
            repeat(33) { assertEquals(1,counts.get(it)) }
            assertTrue(adapter.describe().contains("writers=0"))
            val thrownCallback = CountDownLatch(1)
            runtime.audioCaptureProvider().request(audio,100,"throwing",1024) {
                thrownCallback.countDown()
                throw java.io.IOException("consumer callback failed")
            }
            assertTrue(thrownCallback.await(5,TimeUnit.SECONDS))
            await { adapter.describe().contains("writers=0") }
        } finally {
            release.countDown();ForensicsRuntime.stop();await { !ForensicsRuntime.ownerPresent() };directory.deleteRecursively()
        }
    }

    @Test fun interruptedDeliveredReportClosesEvenWhenBusinessRequestQueueIsFull() {
        val runtime = ForensicsRuntime.start(app)!!
        await { runtime.startupStatus == "RUNNING" }
        val directory = java.nio.file.Files.createTempDirectory("report-interrupted").toFile().canonicalFile
        val audio = File(directory,"audio")
        val store = runtime.storeForTest!!
        val blockNextScan = java.util.concurrent.atomic.AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val producerField = ForensicsStore::class.java.getDeclaredField("producers").apply { isAccessible=true }
        @Suppress("UNCHECKED_CAST") val existing = producerField.get(store) as List<ExternalProducer>
        producerField.set(store,existing + ExternalProducer("interrupt-history",listOf(directory),{0L},"controlled_actual",{ block ->
            if (blockNextScan.get()) { entered.countDown();release.await(5,TimeUnit.SECONDS) }
            LegacyProducers.strictSize(directory,block)
        }))
        val adapter = ExternalDiagnosticOutputs(store,listOf(audio),directory,{ FreeSpace { Long.MAX_VALUE/4 } },openFile = { file ->
            java.io.FileOutputStream(file).also { blockNextScan.set(true) }
        })
        ForensicsRuntime::class.java.getDeclaredField("externalOutputs").apply { isAccessible=true }.set(runtime,adapter)
        var failed: Throwable? = null
        val caller = Thread { try { runtime.openReport("${LegacyProducers.REPORT_PREFIX}cancel.txt",32) } catch (error: Throwable) { failed=error } }
        val finished = CountDownLatch(32)
        try {
            caller.start()
            assertTrue("result delivered before worker enters refresh scan",entered.await(5,TimeUnit.SECONDS))
            repeat(32) { runtime.audioCaptureProvider().request(audio,100,"queued-$it",64) { out -> try { out?.stream?.close() } finally { finished.countDown() } } }
            caller.interrupt()
            // Old cleanup returns with the writer leaked; fixed close waits for the Store scan lock.
            // Observe that handling began before freeing a slot, without a scheduling sleep.
            await { !caller.isAlive || caller.state == Thread.State.BLOCKED }
            release.countDown()
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(failed is java.io.IOException)
            // This verifies eventual consumer completion/ownership, not a 5s filesystem throughput SLA.
            val allFinished = finished.await(15,TimeUnit.SECONDS)
            assertTrue("audio callbacks remaining=${finished.count}; ${adapter.describe()}",allFinished)
            assertTrue("delivered report has no abandoned registered writer: ${adapter.describe()}",adapter.describe().contains("writers=0"))
        } finally {
            release.countDown();caller.join(5000)
            adapter.revokeAll();ForensicsRuntime.stop();await { !ForensicsRuntime.ownerPresent() }
            producerField.set(store,existing)
            directory.deleteRecursively()
        }
    }

    @Test fun startDuringAStoppingSetupPublishesTheNextFrontAtOnceAndQueuesOnlyItsDiskWork() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return null
            }
            override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
        }
        val a = ForensicsRuntime.start(app, slow)!!
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        ForensicsRuntime.stop()
        // FINAL review item 4: the queued start publishes B's memory front at once (A still owns the store).
        val queued = ForensicsRuntime.start(app, PrivilegedBackends.None)!!
        assertEquals("QUEUED_FRONT_READY", queued.startupStatus)
        assertSame("new sessions attach to B immediately", queued.installationForTest, ForensicsHub.current())
        assertTrue(ForensicsRuntime.ownerPresent())
        release.countDown()

        await { ForensicsRuntime.current()?.startupStatus == "RUNNING" }
        val b = ForensicsRuntime.current()!!
        assertSame("the same generation object continues with its disk worker", queued, b)
        assertTrue(a.exited)
        assertEquals("CANCELLED_DURING_SETUP", a.startupStatus)
        assertNotSame(a, b)
        assertEquals(a.generation + 1, b.generation)
        assertSame("the hub belongs to the only running generation", b.installationForTest, ForensicsHub.current())
        assertNull(a.installationForTest)
    }

    @Test fun anOpenIncidentIsCommittedByItsOwnerBeforeTheNextGenerationRecovers() {
        val a = ForensicsRuntime.start(app)!!
        await { a.startupStatus == "RUNNING" }
        val incidents = File(app.filesDir, "forensics/incidents")
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "test"))
        await { incidents.listFiles()?.any { it.name.startsWith(".tmp-incident-") } == true }
        ForensicsRuntime.stop()
        assertEquals("QUEUED_FRONT_READY", ForensicsRuntime.start(app)!!.startupStatus) // front now, disk after A
        await { ForensicsRuntime.current()?.startupStatus == "RUNNING" }
        val names = incidents.list()!!.toList()
        assertTrue("A committed its own bundle: $names", names.any { OwnedNames.incident.matches(it) })
        assertTrue("B found nothing to recover: $names", names.none { it.endsWith(".incomplete") || it.startsWith(".tmp-") })
        assertEquals("", ForensicsRuntime.current()!!.capabilities().getString("recovery"))
    }

    @Test fun stopDropsAPendingStart() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? {
                entered.countDown(); release.await(10, TimeUnit.SECONDS); return null
            }
            override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
        }
        ForensicsRuntime.start(app, slow)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        ForensicsRuntime.stop()
        ForensicsRuntime.start(app)
        ForensicsRuntime.stop()
        release.countDown()
        await { !ForensicsRuntime.ownerPresent() }
        assertNull(ForensicsRuntime.current())
        assertNull(ForensicsHub.current())
    }

    @Test fun captureLeaseKeepsBeatingWhileASlowFreezeBlocksTheWorker() {
        val beats = java.util.concurrent.atomic.AtomicInteger()
        val beatsDuringSnapshot = java.util.concurrent.atomic.AtomicInteger(-1)
        val capture = object : ManagedCapture {
            override fun status() = "OK"
            override fun freeze(): List<File> = emptyList()
            override fun start() {}
            override fun heartbeat() { beats.incrementAndGet() }
            override fun stop() {}
        }
        val slowHelper = object : PrivilegedEvidence {
            override fun status() = "OK"
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
                val before = beats.get()
                Thread.sleep(3_200) // the worker is blocked inside the freeze for > 3 heartbeat periods
                beatsDuringSnapshot.set(beats.get() - before)
                return "OK"
            }
        }
        val runtime = ForensicsRuntime.start(app, object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore) = slowHelper
            override fun capture(context: Context, store: ForensicsStore) = capture
        })!!
        await { runtime.startupStatus == "RUNNING" }
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "slow"))
        await { beatsDuringSnapshot.get() >= 0 }
        assertTrue("heartbeats continued during the freeze: ${beatsDuringSnapshot.get()}", beatsDuringSnapshot.get() >= 2)
        assertTrue(runtime.capabilities().toString().contains("generation"))
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        val afterStop = beats.get()
        Thread.sleep(1_500)
        assertEquals("heartbeat thread ends with its generation", afterStop, beats.get())
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }
}
