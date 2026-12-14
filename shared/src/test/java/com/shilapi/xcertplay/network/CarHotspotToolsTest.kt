package com.shilapi.xcertplay.network

import android.net.wifi.WifiConfiguration
import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CarHotspotToolsTest {
    @Test
    fun readsWpaAndOpenConfigurationWithoutNormalizingTheStoredStrings() {
        val securedNative = WifiConfiguration().apply {
            SSID = "\"quoted ssid\""
            preSharedKey = "\"quoted secret\""
            allowedKeyManagement.clear()
            allowedKeyManagement.set(1) // WPA_PSK
        }
        val secured = CarHotspotTools.configurationFrom(securedNative, bandValue = null, channelValue = null)
        assertNotNull(secured)
        assertEquals("\"quoted ssid\"", secured!!.ssid)
        assertEquals("\"quoted secret\"", secured.passphrase)
        assertEquals(ManualHotspotSecurity.WPA2, secured.security)
        assertNull(secured.band)
        assertNull(secured.channel)
        assertFalse(secured.toString().contains("quoted secret"))

        val openNative = WifiConfiguration().apply {
            SSID = "Guest"
            allowedKeyManagement.clear()
            allowedKeyManagement.set(0) // NONE
        }
        val open = CarHotspotTools.configurationFrom(openNative, bandValue = null, channelValue = null)
        assertNotNull(open)
        assertEquals("Guest", open!!.ssid)
        assertEquals("", open.passphrase)
        assertEquals(ManualHotspotSecurity.OPEN, open.security)
    }

    @Test
    fun knownBandAndChannelAreMappedAndUnknownFieldsStayUnknown() {
        val native = WifiConfiguration().apply {
            SSID = "car"
            preSharedKey = "12345678"
            allowedKeyManagement.clear()
            allowedKeyManagement.set(4) // WPA2_PSK
        }
        val known = CarHotspotTools.configurationFrom(native, bandValue = 1, channelValue = 44)
        assertNotNull(known)
        assertEquals(ManualHotspotBand.GHZ_5, known!!.band)
        assertEquals(44, known.channel)
        assertEquals(ManualHotspotSecurity.WPA2, known.security)
        assertEquals(
            ManualHotspotBand.AUTO,
            CarHotspotTools.configurationFrom(native, bandValue = -1, channelValue = 0)?.band,
        )

        val unknown = CarHotspotTools.configurationFrom(native, bandValue = null, channelValue = null)
        assertNotNull(unknown)
        assertNull(unknown!!.band)
        assertNull(unknown.channel)
    }

    @Test
    fun alreadyEnabledAndAlreadyStartingNeverSubmitASecondEnableRequest() {
        val alreadyEnabled = FakeWifiAccess(configuration(), states = listOf(13))
        assertTrue(CarHotspotTools.start(alreadyEnabled, 1000, 100, {}).isAlreadyEnabled())
        assertEquals(0, alreadyEnabled.enableRequests)

        var now = 0L
        val starting = FakeWifiAccess(configuration(), states = listOf(12, 12, 13))
        val result = CarHotspotTools.start(
            starting,
            timeoutMillis = 1000,
            pollIntervalMillis = 100,
            pause = { now += it },
            cancelled = { false },
            nowMillis = { now },
        )
        assertTrue(result.isEnabled())
        assertEquals(0, starting.enableRequests)
    }

    @Test
    fun missingConfigurationNeverCallsSetter() {
        val access = FakeWifiAccess(configurationValue = null, states = listOf(11))
        val result = CarHotspotTools.start(access, 1000, 100, {})
        assertFailure(CarHotspotFailure.CONFIGURATION_UNAVAILABLE, result)
        assertEquals(0, access.stateReads)
        assertEquals(0, access.enableRequests)
    }

    @Test
    fun cancellationWhileStateReadIsBlockedPreventsTheLaterSetterCall() {
        var cancelled = false
        var requests = 0
        val access = object : CarHotspotWifiAccess {
            override fun readConfiguration(): CarHotspotConfiguration = configuration()
            override fun readState(): Int {
                cancelled = true
                return 11
            }
            override fun requestEnable(configuration: CarHotspotConfiguration): Boolean {
                requests++
                return true
            }
        }
        val result = CarHotspotTools.start(access, 1000, 100, {}, cancelled = { cancelled })
        assertFailure(CarHotspotFailure.OPERATION_CANCELLED, result)
        assertEquals(0, requests)
    }

    @Test
    fun acceptedRequestIsNotReadyUntilStateReportsEnabled() {
        var now = 0L
        val access = FakeWifiAccess(configuration(), states = listOf(11, 12, 13))
        val result = CarHotspotTools.start(
            access,
            timeoutMillis = 1000,
            pollIntervalMillis = 100,
            pause = { now += it },
            cancelled = { false },
            nowMillis = { now },
        )
        assertTrue(result.isEnabled())
        assertEquals(1, access.enableRequests)
        assertSame(access.expectedConfiguration.nativeConfiguration, access.configurationPassedToSetter)
    }

    @Test
    fun timeoutDoesNotRetryAnAcceptedStartRequest() {
        var now = 0L
        val access = FakeWifiAccess(configuration(), states = listOf(11, 12, 11, 12, 11))
        val result = CarHotspotTools.start(
            access,
            timeoutMillis = 250,
            pollIntervalMillis = 100,
            pause = { now += it },
            cancelled = { false },
            nowMillis = { now },
        )
        assertFailure(CarHotspotFailure.START_TIMED_OUT, result)
        assertEquals(1, access.enableRequests)
    }

    @Test
    fun rejectedAndPermissionDeniedRequestsAreReportedSeparately() {
        val rejected = FakeWifiAccess(configuration(), states = listOf(11)).apply { acceptRequest = false }
        assertFailure(CarHotspotFailure.REQUEST_REJECTED, CarHotspotTools.start(rejected, 1000, 100, {}))
        assertEquals(1, rejected.enableRequests)

        val denied = FakeWifiAccess(configuration(), states = listOf(11)).apply { throwOnEnable = SecurityException() }
        assertFailure(CarHotspotFailure.PERMISSION_DENIED, CarHotspotTools.start(denied, 1000, 100, {}))
        assertEquals(1, denied.enableRequests)
    }

    @Test
    fun api18AndAospStateNumbersMapToTheSameStates() {
        assertEquals(CarHotspotState.DISABLING, CarHotspotTools.stateFromRaw(0))
        assertEquals(CarHotspotState.DISABLED, CarHotspotTools.stateFromRaw(1))
        assertEquals(CarHotspotState.ENABLING, CarHotspotTools.stateFromRaw(2))
        assertEquals(CarHotspotState.ENABLED, CarHotspotTools.stateFromRaw(3))
        assertEquals(CarHotspotState.FAILED, CarHotspotTools.stateFromRaw(4))
        assertEquals(CarHotspotState.DISABLED, CarHotspotTools.stateFromRaw(11))
        assertEquals(CarHotspotState.ENABLED, CarHotspotTools.stateFromRaw(13))
        assertEquals(CarHotspotState.FAILED, CarHotspotTools.stateFromRaw(14))
        assertEquals(CarHotspotState.UNKNOWN, CarHotspotTools.stateFromRaw(99))
    }

    @Test
    fun unknownSecurityDoesNotGetMisreportedAsWpa2() {
        val native = WifiConfiguration().apply {
            SSID = "head unit"
            preSharedKey = "secret"
            allowedKeyManagement.clear()
            allowedKeyManagement.set(2) // EAP is not a supported AP security type here.
        }
        val access = object : CarHotspotWifiAccess {
            override fun readConfiguration(): CarHotspotConfiguration? =
                CarHotspotTools.configurationFrom(native, bandValue = null, channelValue = null)
            override fun readState(): Int? = 11
            override fun requestEnable(configuration: CarHotspotConfiguration): Boolean = error("must not start")
        }
        val result = CarHotspotTools.read(access)
        assertTrue(result is CarHotspotReadResult.Failure)
        assertEquals(
            CarHotspotFailure.UNSUPPORTED_CONFIGURATION,
            (result as CarHotspotReadResult.Failure).reason,
        )
    }

    private fun configuration(): CarHotspotConfiguration = CarHotspotConfiguration(
        ssid = "head unit",
        passphrase = "secret-not-logged",
        security = ManualHotspotSecurity.WPA2,
        band = null,
        channel = null,
        nativeConfiguration = Any(),
    )

    private fun assertFailure(expected: CarHotspotFailure, result: CarHotspotStartResult) {
        assertTrue("expected $expected, got $result", result is CarHotspotStartResult.Failure)
        assertEquals(expected, (result as CarHotspotStartResult.Failure).reason)
    }

    private fun CarHotspotStartResult.isEnabled(): Boolean = this is CarHotspotStartResult.Enabled
    private fun CarHotspotStartResult.isAlreadyEnabled(): Boolean = this is CarHotspotStartResult.AlreadyEnabled

    private class FakeWifiAccess(
        private val configurationValue: CarHotspotConfiguration?,
        private val states: List<Int>,
    ) : CarHotspotWifiAccess {
        private var nextState = 0
        var stateReads = 0
        var enableRequests = 0
        var acceptRequest = true
        override var disabledStation = false
        var restores = 0
        override fun restoreStationAfterFailure() {
            restores++
        }
        var throwOnEnable: SecurityException? = null
        var configurationPassedToSetter: Any? = null
        val expectedConfiguration: CarHotspotConfiguration
            get() = requireNotNull(configurationValue)

        override fun readConfiguration(): CarHotspotConfiguration? = configurationValue

        override fun readState(): Int? {
            stateReads++
            return states.getOrNull(nextState++) ?: states.lastOrNull()
        }

        override fun requestEnable(configuration: CarHotspotConfiguration): Boolean {
            enableRequests++
            configurationPassedToSetter = configuration.nativeConfiguration
            throwOnEnable?.let { throw it }
            return acceptRequest
        }
    }

    @Test fun bootWaitsOnlyForReadinessAndDoesNotRepeatAfterShutdown() {
        var now = 0L
        val startup = GeelyHotspotStartup({ now }, { now += it })
        val access = FakeWifiAccess(configuration(), listOf(11, 13))
        val result = startup.run(true, { false }) {
            if (now == 0L) error("Wi-Fi service is starting")
            if (now < 500L) FakeWifiAccess(null, emptyList()) else access
        }
        assertTrue(result is CarHotspotStartResult.Enabled)
        assertEquals(625L, now)
        assertEquals(1, access.enableRequests)
        assertNull(startup.run(true, { false }) { error("duplicate boot") })
    }

    @Test fun finiteBootWaitLeavesRegularConnectionAvailable() {
        var now = 0L
        val startup = GeelyHotspotStartup({ now }, { now += it })
        val unavailable = FakeWifiAccess(null, emptyList())
        assertFailure(CarHotspotFailure.CONFIGURATION_UNAVAILABLE,
            startup.run(true, { false }) { unavailable }!!)
        assertEquals(2000L, now)
        val ready = FakeWifiAccess(configuration(), listOf(11, 13))
        assertTrue(startup.run(false, { false }) { ready } is CarHotspotStartResult.Enabled)
        assertEquals(1, ready.enableRequests)
    }

    @Test fun timeoutDoesNotIssueSecondEnableFromWaitingConnectionAndLateSuccessIsReused() {
        var now = 0L
        val startup = GeelyHotspotStartup({ now }, { now += it })
        val slow = FakeWifiAccess(configuration(), listOf(11))
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(true, { false }) { slow }!!)
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(false, { false }) { slow }!!)
        assertEquals(1, slow.enableRequests)
        val late = FakeWifiAccess(configuration(), listOf(13))
        assertTrue(startup.run(false, { false }) { late } is CarHotspotStartResult.AlreadyEnabled)
        assertEquals(0, late.enableRequests)
    }

    @Test fun cancelledWorkerLeavesRemainingBudgetForConnectionWithoutResubmission() {
        for (state in listOf(11, 12)) {
            var now = 0L
            val startup = GeelyHotspotStartup({ now }, { now += it })
            val initial = FakeWifiAccess(configuration(), listOf(11))
            assertFailure(CarHotspotFailure.OPERATION_CANCELLED, startup.run(true, { now > 0L }) { initial }!!)
            val late = FakeWifiAccess(configuration(), listOf(state, 13))
            assertTrue(startup.run(false, { false }) { late } is CarHotspotStartResult.Enabled)
            assertEquals(1, initial.enableRequests)
            assertEquals(0, late.enableRequests)
            assertEquals(250L, now)
        }
    }

    @Test fun stuckEnablingDoesNotDoubleTheWaitForQueuedConnection() {
        var now = 0L
        val startup = GeelyHotspotStartup({ now }, { now += it })
        val slow = FakeWifiAccess(configuration(), listOf(11, 12))
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(true, { false }) { slow }!!)
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(false, { false }) { slow }!!)
        assertEquals(CarHotspotTools.DEFAULT_START_TIMEOUT_MILLIS, now)
        assertEquals(1, slow.enableRequests)
    }

    @Test fun definitiveFailureOrShutdownDoesNotBlockTheNextConnection() {
        for (state in listOf(14, 10)) {
            for (boot in listOf(true, false)) {
                val startup = GeelyHotspotStartup({ 0L }, {})
                val failed = FakeWifiAccess(configuration(), listOf(11, state))
                assertTrue(startup.run(boot, { false }) { failed } is CarHotspotStartResult.Failure)
                val recovered = FakeWifiAccess(configuration(), listOf(11, 13))
                assertTrue(startup.run(false, { false }) { recovered } is CarHotspotStartResult.Enabled)
                assertEquals(1, recovered.enableRequests)
            }
        }
    }

    @Test fun connectionWithoutConfigurationDoesNotConsumeBootPreparation() {
        val startup = GeelyHotspotStartup({ 0L }, {})
        val missing = FakeWifiAccess(null, emptyList())
        assertFailure(CarHotspotFailure.CONFIGURATION_UNAVAILABLE, startup.run(false, { false }) { missing }!!)
        val available = FakeWifiAccess(configuration(), listOf(11, 13))
        assertTrue(startup.run(true, { false }) { available } is CarHotspotStartResult.Enabled)
        assertEquals(1, available.enableRequests)
    }

    @Test fun concurrentBootAndConnectionShareOneEnableInEitherOrder() {
        for (bootFirst in listOf(true, false)) {
            val started = CountDownLatch(1)
            val joining = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val startup = GeelyHotspotStartup({ 0L }) {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            val access = FakeWifiAccess(configuration(), listOf(11, 13))
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit<CarHotspotStartResult?> { startup.run(bootFirst, { false }) { access } }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val second = pool.submit<CarHotspotStartResult?> {
                    joining.countDown()
                    startup.run(!bootFirst, { false }) { access }
                }
                assertTrue(joining.await(5, TimeUnit.SECONDS))
                resume.countDown()
                assertTrue(first.get(5, TimeUnit.SECONDS) is CarHotspotStartResult.Enabled)
                val joined = second.get(5, TimeUnit.SECONDS)
                if (bootFirst) assertTrue(joined is CarHotspotStartResult.AlreadyEnabled) else assertNull(joined)
                assertEquals(1, access.enableRequests)
            } finally {
                resume.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test fun queuedCallCannotReopenAfterShutdownFailureOrSuccessButFreshConnectionCan() {
        for (endState in listOf(10, 14, 13)) {
            val holding = CountDownLatch(1)
            val queued = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val startup = GeelyHotspotStartup({ 0L }) {
                holding.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            val wifi = FakeWifiAccess(configuration(), listOf(11, endState, 11, 11, 13))
            val pool = Executors.newFixedThreadPool(2)
            try {
                val boot = pool.submit<CarHotspotStartResult?> { startup.run(true, { false }) { wifi } }
                assertTrue(holding.await(3, TimeUnit.SECONDS))
                val connection = pool.submit<CarHotspotStartResult?> {
                    startup.run(false, { queued.countDown(); false }) { wifi }
                }
                // The cancellation check runs while waiting for the boot worker's lock.
                assertTrue(queued.await(3, TimeUnit.SECONDS))
                resume.countDown()
                boot.get(3, TimeUnit.SECONDS)
                val result = connection.get(3, TimeUnit.SECONDS)
                assertEquals("end state $endState", 1, wifi.enableRequests)
                assertTrue(result is CarHotspotStartResult.Failure)
                assertTrue(startup.run(false, { false }) { wifi } is CarHotspotStartResult.Enabled)
                assertEquals(2, wifi.enableRequests)
            } finally {
                resume.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test fun cancellingQueuedConnectionDoesNotWaitForBootOrPreventReconnect() {
        for (interrupt in listOf(true, false)) {
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val startup = GeelyHotspotStartup({ 0L }) {
                holding.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val ap = FakeWifiAccess(configuration(), listOf(11, 13))
            val owner = Executors.newSingleThreadExecutor()
            val controller = Executors.newSingleThreadExecutor()
            val cancelled = AtomicBoolean()
            val waiter = AtomicReference<Thread>()
            try {
                val boot = owner.submit<CarHotspotStartResult?> { startup.run(true, { false }) { ap } }
                assertTrue(holding.await(3, TimeUnit.SECONDS))
                val connection = controller.submit<CarHotspotStartResult?> {
                    waiter.set(Thread.currentThread())
                    startup.run(false, cancelled::get) { error("cancelled waiter touched Wi-Fi") }
                }
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                val waiting = setOf(Thread.State.BLOCKED, Thread.State.TIMED_WAITING, Thread.State.WAITING)
                while (waiter.get()?.state !in waiting && System.nanoTime() < until) Thread.sleep(5)
                assertTrue(waiter.get()?.state in waiting)
                cancelled.set(true)
                if (interrupt) controller.shutdownNow() else controller.shutdown()
                assertTrue("controller shutdown exceeded 2 seconds", controller.awaitTermination(2, TimeUnit.SECONDS))
                assertFailure(CarHotspotFailure.OPERATION_CANCELLED, connection.get()!!)
                assertFalse(boot.isDone)
                release.countDown()
                assertTrue(boot.get(3, TimeUnit.SECONDS) is CarHotspotStartResult.Enabled)
                assertTrue(startup.run(false, { false }) { ap } is CarHotspotStartResult.AlreadyEnabled)
                assertEquals(1, ap.enableRequests)
            } finally {
                release.countDown()
                controller.shutdownNow()
                owner.shutdownNow()
            }
        }
    }

    @Test fun newConnectionAfterTimeoutCanRetryOnlyIfReallyOff() {
        var now = 0L
        val startup = GeelyHotspotStartup({ now }, { now += it })
        val slow = FakeWifiAccess(configuration(), listOf(11))
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(true, { false }) { slow }!!)
        assertEquals(15_000L, now)
        now += 2_000L
        val enabling = FakeWifiAccess(configuration(), listOf(12))
        assertFailure(CarHotspotFailure.START_TIMED_OUT, startup.run(false, { false }) { enabling }!!)
        assertEquals(17_000L, now)
        val off = FakeWifiAccess(configuration(), listOf(11, 13))
        assertTrue(startup.run(false, { false }) { off } is CarHotspotStartResult.Enabled)
        assertEquals(1, off.enableRequests)
        assertEquals(0, enabling.enableRequests)
    }

    @Test fun openProfileIsNotStartedByBootOrAutomaticConnection() {
        val open = CarHotspotConfiguration("open", "", ManualHotspotSecurity.OPEN, null, null, Any())
        val startup = GeelyHotspotStartup({ 0L }, {})
        for (boot in listOf(true, false)) {
            val ap = FakeWifiAccess(open, listOf(11, 13))
            assertTrue(startup.run(boot, { false }) { ap } is CarHotspotStartResult.Failure)
            assertEquals(0, ap.enableRequests)
        }
    }

    @Test fun openPermissionIsForOneConfirmedStartOnly() {
        val open = CarHotspotConfiguration("open", "", ManualHotspotSecurity.OPEN, null, null, Any())
        val startup = GeelyHotspotStartup({ 0L }, {})
        val ap = FakeWifiAccess(open, listOf(11, 13, 13, 11))
        assertTrue(startup.run(false, { false }, confirmed = true) { ap } is CarHotspotStartResult.Enabled)
        assertTrue(startup.run(false, { false }) { ap } is CarHotspotStartResult.AlreadyEnabled)
        assertFailure(CarHotspotFailure.OPEN_REQUIRES_CONFIRMATION, startup.run(false, { false }) { ap }!!)
        assertEquals(1, ap.enableRequests)
    }

    @Test fun bootConnectionAndConfirmedSettingsShareOneStart() {
        val accepted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val joined = CountDownLatch(2)
        val startup = GeelyHotspotStartup({ 0L }) {
            accepted.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
        val ap = FakeWifiAccess(configuration(), listOf(11, 13))
        val pool = Executors.newFixedThreadPool(3)
        try {
            val boot = pool.submit<CarHotspotStartResult?> { startup.run(true, { false }) { ap } }
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val waiting = listOf(false, true).map { manual ->
                val observedWait = AtomicBoolean()
                pool.submit<CarHotspotStartResult?> {
                    startup.run(false, {
                        if (observedWait.compareAndSet(false, true)) joined.countDown()
                        false
                    }, confirmed = manual) { ap }
                }
            }
            assertTrue(joined.await(3, TimeUnit.SECONDS))
            resume.countDown()
            assertTrue(boot.get(3, TimeUnit.SECONDS) is CarHotspotStartResult.Enabled)
            waiting.forEach { assertTrue(it.get(3, TimeUnit.SECONDS) is CarHotspotStartResult.AlreadyEnabled) }
            assertEquals(1, ap.enableRequests)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun onlyOwnedConfirmedFirmwareFailureMayRestoreStation() {
        for (owned in listOf(true, false)) {
            for (state in listOf(14, 13, 10, 11, 12)) {
                var now = 0L
                val startup = GeelyHotspotStartup({ now }, { now += it })
                val ap = FakeWifiAccess(configuration(), listOf(11, state)).apply { disabledStation = owned }
                startup.run(true, { false }) { ap }
                assertEquals(if (owned && state == 14) 1 else 0, ap.restores)
            }
        }
    }

    @Test fun onlyFactoryStartupChecksEarlyAndStillConfirmsEnabled() {
        for (early in listOf(false, true)) {
            val access = FakeWifiAccess(configuration(), states = listOf(11, 12, 13))
            var now = 0L
            val result = CarHotspotTools.start(access, 2000, 500, { now += it },
                nowMillis = { now }, earlyFactoryChecks = early)
            assertTrue(result.isEnabled())
            assertEquals(1, access.enableRequests)
            assertEquals(if (early) 250L else 1000L, now)
        }
    }
}
