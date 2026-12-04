package com.shilapi.xcertplay.forensics

import android.content.Context
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/**
 * FINAL storage review item 2 (real Runtime start order): an unconfirmed helper writer left by an earlier app
 * process is restored as a store debt BEFORE the emergency log / black box allocate. With a tight cap the black
 * box is then refused (fail closed), and after the old writer delivers its late bytes the total stays <= cap.
 * Previously the black box was granted first and the debt "failed", so the late write overran the cap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RuntimeDebtOrderTest {
    private lateinit var app: Context
    private val mib = 1024L * 1024

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        File(app.filesDir, "logs").mkdirs()
    }

    @After fun tearDown() {
        ForensicsRuntime.stop()
        val deadline = System.nanoTime() + 15_000_000_000L
        while (ForensicsRuntime.ownerPresent() && System.nanoTime() < deadline) Thread.sleep(25)
    }

    @Test fun leftoverWriterDebtIsRestoredBeforeAnyNewAllocationAndTheCapHoldsAfterItsLateWrite() {
        val root = File(app.filesDir, "forensics").apply { mkdirs() }
        val limit = 32 * mib
        File(root, "config.properties").writeText("limitBytes=$limit\n")
        // existing legacy diagnostics (counted, never deleted or evicted by forensics) fill most of the budget
        File(app.filesDir, "logs/legacy-unknown.bin").writeBytes(ByteArray((19 * mib).toInt()))
        // an earlier app process left a helper output whose root writer may still be writing (4 MiB claim)
        val token = "out-" + "ab".repeat(16)
        val helper = File(root, "helper").apply { mkdirs() }
        File(helper, token).apply { mkdirs() }.let { File(it, "thread-1.txt").writeText("partial") }
        File(helper, "$token.claim").writeText(HelperClaim(null, Long.MAX_VALUE, HELPER_MAX_BYTES, HELPER_MAX_FILES).text())

        val runtime = ForensicsRuntime.start(app, object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? = null
            override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
            override fun writerAlive(token: String): Boolean? = true // the old root helper is still alive
        })!!
        val deadline = System.nanoTime() + 15_000_000_000L
        while (runtime.startupStatus != "RUNNING" && System.nanoTime() < deadline) Thread.sleep(25)
        val capabilities = runtime.capabilities()
        assertTrue(capabilities.toString(), capabilities.getString("blackBox").startsWith("SKIPPED"))
        assertTrue("the leftover is kept", File(helper, token).isDirectory)

        // the old writer finishes the file it was writing (up to its claimed maximum)
        File(File(helper, token), "late.bin").writeBytes(ByteArray((HELPER_MAX_BYTES - 64 * 1024).toInt()))
        val store = runtime.storeForTest!!
        assertTrue("charged ${store.chargedBytes()} <= limit $limit", store.chargedBytes() <= limit)
        assertFalse(store.overLimitBytes() > 0)
    }
}
