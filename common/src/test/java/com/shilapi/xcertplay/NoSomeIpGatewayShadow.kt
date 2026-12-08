// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.UserHandle
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContextImpl
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit-test fixture (registered for every common test in robolectric.properties): the BYD SOME/IP gateway
 * does not exist in this H53 environment, so a bind to it is refused (false, no callback), as the platform
 * does for a missing service. Every other bind is Robolectric's own behaviour.
 *
 * Why not only `declareComponentUnbindable` in @Before: BydHudBridge is process-wide. It keeps the first
 * application context it saw and, while unbound, re-binds every 300 ms from its own daemon thread. Every
 * bind reaches the CURRENT test's ShadowInstrumentation (ShadowContextImpl resolves it from the current
 * ActivityThread, whichever context calls). Each test gets a fresh instrumentation whose unbindable list is
 * empty until that test's @Before runs. A tick between the environment reset and @Before is therefore
 * accepted and queues `onServiceConnected(null, null)` (no configured ComponentName) on the main looper; a
 * declaration made later cannot remove it, and the first idle (e.g. ActivityController.setup) throws in
 * the bridge's non-null `name` parameter. A shadow is part of the sandbox configuration, applied before
 * that reset, so the window does not exist.
 */
@Implements(className = "android.app.ContextImpl")
class NoSomeIpGatewayShadow : ShadowContextImpl() {
    companion object {
        val GATEWAY = ComponentName("com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService")

        /** Binds to the gateway that were refused (positive control for tests of this fixture). */
        @JvmField val refused = AtomicInteger()

        private fun refuse(intent: Intent): Boolean =
            (intent.component == GATEWAY).also { if (it) refused.incrementAndGet() }
    }

    @Implementation
    override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean =
        if (refuse(intent)) false else super.bindService(intent, connection, flags)

    @Implementation
    override fun bindService(intent: Intent, flags: Int, executor: Executor, connection: ServiceConnection): Boolean =
        if (refuse(intent)) false else super.bindService(intent, flags, executor, connection)

    @Implementation
    override fun bindServiceAsUser(intent: Intent, connection: ServiceConnection, flags: Int, user: UserHandle): Boolean =
        if (refuse(intent)) false else super.bindServiceAsUser(intent, connection, flags, user)
}
