package com.shilapi.xcertplay.forensics

import android.content.Context
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        File(app.filesDir, "logs").mkdirs()
    }

    @After fun tearDown() {
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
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
