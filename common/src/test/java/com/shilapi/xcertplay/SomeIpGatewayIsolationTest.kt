// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.Application
import android.content.ComponentName
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * The cross-test timing behind the Windows failure on 5c27c04, made deterministic: a process-wide
 * BydHudBridge holding an EARLIER test's application context, unbound, ticks in the next test before that
 * test has declared the SOME/IP gateway unbindable (the reset -> @Before window); the old fixture then
 * declares it (too late) and idles the main looper, as ActivityController.setup does.
 *
 * Production code is untouched: the step is BydHudBridge's own daemon `tick()`; only its process-wide
 * fields are set to the state a previous test leaves behind and restored afterwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SomeIpGatewayIsolationTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private companion object {
        var earlierApp: Application? = null
        var saved: Triple<Any?, Any?, Any?>? = null

        // `internal object` of the shared module, so by name; the instance is the object's INSTANCE.
        val owner: Class<*> get() = Class.forName("com.shilapi.xcertplay.hud.BydHudBridge")
        val instance: Any get() = owner.getDeclaredField("INSTANCE").get(null)
        fun field(name: String) = owner.getDeclaredField(name).apply { isAccessible = true }
        fun receiver(name: String): Any? =
            if (java.lang.reflect.Modifier.isStatic(field(name).modifiers)) null else instance
        fun read(name: String): Any? = field(name).get(receiver(name))
        fun write(name: String, value: Any?) = field(name).set(receiver(name), value)
        fun tick() = owner.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(instance)

        /**
         * The bridge's own monitor (`BydHudBridge.lock`), which its 300 ms daemon `tick()` takes. Holding it
         * over arrange -> read -> manual tick -> exact count makes the interval atomic with respect to the
         * daemon: a daemon tick waits and runs after the block. The manual `tick()` re-enters on this thread.
         */
        fun <T> withBridgeLock(block: () -> T): T = synchronized(read("lock")!!) { block() }
    }

    @Test fun step1_anEarlierTestLeavesItsApplicationInTheProcessWideHudBridge() = withBridgeLock {
        saved = Triple(read("context"), read("binder"), read("binding"))
        // What BydHudBridge.initialize does on its first use in the JVM: keep that application context;
        // the gateway is unbound (refused), so its daemon keeps ticking bindLocked().
        write("context", app)
        write("binder", null)
        write("binding", false)
        earlierApp = app
    }

    @Test fun step2_aTickBeforeThisTestsSetupQueuesNoNullNameCallback() {
        val stale = earlierApp
        try { withBridgeLock {
            assertNotNull("step1 ran first", stale)
            assertNotSame("positive control: a fresh test environment, not step1's", stale, app)
            assertSame("positive control: the bridge still holds the earlier test's context", stale, read("context"))
            write("binder", null); write("binding", false)          // unbound, as step1 left it
            val refusedBefore = NoSomeIpGatewayShadow.refused.get()

            tick()                                                   // the daemon's step, before any declaration
            shadowOf(app).declareComponentUnbindable(NoSomeIpGatewayShadow.GATEWAY)   // the old @Before: too late
            shadowOf(Looper.getMainLooper()).idle()                  // what ActivityController.setup does

            assertEquals("positive control: the production bind ran (from the stale context) and was refused",
                refusedBefore + 1, NoSomeIpGatewayShadow.refused.get())
            assertFalse("still unbound, so nothing pretends a gateway exists", read("binding") as Boolean)
            assertTrue("no callback left queued", shadowOf(Looper.getMainLooper()).isIdle)
        } } finally { withBridgeLock {
            saved?.let { (context, binder, binding) -> write("context", context); write("binder", binder); write("binding", binding) }
            saved = null
            earlierApp = null
        } }
    }

    /** The fixture is narrow: any other service keeps Robolectric's normal, configured binding. */
    @Test fun step3_otherServicesStillBindWithTheirConfiguredName() {
        val name = ComponentName("com.anwsdk.service", "com.anwsdk.service.AnwSdkService")
        val binder = Binder()
        shadowOf(app).setComponentNameAndServiceForBindService(name, binder)
        var connected: Pair<ComponentName?, IBinder?>? = null
        val bound = app.bindService(android.content.Intent().setComponent(name), object : android.content.ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, s: IBinder?) { connected = n to s }
            override fun onServiceDisconnected(n: ComponentName?) = Unit
        }, android.content.Context.BIND_AUTO_CREATE)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bound)
        assertEquals(name to binder, connected)
    }

    /**
     * The failing Windows test's own configuration (class shadow GatedApState, NATIVE graphics, its
     * qualifiers): the fixture from robolectric.properties is merged in, not replaced.
     */
    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(shadows = [ManualHotspotDiagnosticsHoldTest.GatedApState::class], qualifiers = "en-w1920dp-h590dp-mdpi")
    fun step4_theFixtureAlsoAppliesWithAClassShadowAndNativeGraphics() {
        val wifi = app.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        assertTrue("the class's own shadow is installed",
            org.robolectric.shadow.api.Shadow.extract<Any>(wifi) is ManualHotspotDiagnosticsHoldTest.GatedApState)
        withBridgeLock {   // no daemon refusal can fall between the read and the exact count
        val refusedBefore = NoSomeIpGatewayShadow.refused.get()
        val bound = app.bindService(android.content.Intent().setComponent(NoSomeIpGatewayShadow.GATEWAY),
            object : android.content.ServiceConnection {
                override fun onServiceConnected(n: ComponentName?, s: IBinder?) = Unit
                override fun onServiceDisconnected(n: ComponentName?) = Unit
            }, android.content.Context.BIND_AUTO_CREATE)
        assertFalse("the gateway is refused here too", bound)
        assertEquals(refusedBefore + 1, NoSomeIpGatewayShadow.refused.get())
        assertTrue(shadowOf(Looper.getMainLooper()).isIdle)
        }
    }

    /**
     * Controlled concurrency for the exact counts above: a production `tick()` on another thread (what the
     * 300 ms daemon runs) started inside the locked interval waits on the bridge's monitor, so it can only
     * run after the interval, never between the read and the exact count.
     */
    @Test fun step5_aDaemonTickStartedInsideTheLockedIntervalRunsOnlyAfterIt() {
        val previous = withBridgeLock { Triple(read("context"), read("binder"), read("binding")) }
        val ran = java.util.concurrent.atomic.AtomicBoolean(false)
        var daemon: Thread? = null
        try {
            withBridgeLock {
                write("context", app); write("binder", null); write("binding", false)
                val refusedBefore = NoSomeIpGatewayShadow.refused.get()
                daemon = Thread({ tick(); ran.set(true) }, "ordered-daemon-tick").apply { isDaemon = true; start() }
                val end = System.nanoTime() + 5_000_000_000L
                while (daemon!!.state != Thread.State.BLOCKED && System.nanoTime() < end) Thread.sleep(1)
                assertEquals("positive control: the production tick is waiting for the bridge's monitor",
                    Thread.State.BLOCKED, daemon!!.state)
                tick()                                               // re-entrant on this thread
                assertEquals("exact: only this interval's tick is counted", refusedBefore + 1, NoSomeIpGatewayShadow.refused.get())
                assertFalse("the concurrent tick has not run inside the interval", ran.get())
            }
            daemon!!.join(5000)
            assertFalse("no thread left blocked", daemon!!.isAlive)
            assertTrue("the concurrent tick ran after the interval", ran.get())
        } finally {
            daemon?.takeIf { it.isAlive }?.let { it.interrupt(); it.join(1000) }
            withBridgeLock { previous.let { (c, b, g) -> write("context", c); write("binder", b); write("binding", g) } }
        }
    }
}
