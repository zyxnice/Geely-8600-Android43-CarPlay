package com.shilapi.xcertplay.transport

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AnwBluetoothBackendTest {
    private val address = "01:02:03:04:05:06"
    private val remoteUuid = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")

    private inner class FactoryService(var initialized: Boolean = true) : Binder() {
        var initializations = 0
        var connectResult = 1
        var connectIndex = 2
        var initResult = 1
        var stateQueries = 0
        var stateAddress = address
        var requested = false
        /** The link comes up this long after the accepted request; until then the slot reports "not connected". */
        var linkDelayMillis = 0L
        @Volatile var requestedAtNanos = 0L
        /** When set, the service lives on this clock and every link-state reply costs [stateReplyMillis] of it. */
        var clock: ManualClock? = null
        var stateReplyMillis = 0L
        var slowQueryAtMillis: Long? = null
        /** Clock milliseconds since the accepted request at which each link-state query arrived. */
        val stateQueryStarts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        private fun now() = clock?.nanoTime() ?: System.nanoTime()
        var callback: IBinder? = null
        var unregistered = false
        val disconnected = CountDownLatch(1)
        val unregisterDone = CountDownLatch(1)
        val written = ByteArrayOutputStream()
        init { attachInterface(null, AnwSppProtocol.DESCRIPTOR) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val out = requireNotNull(reply)
            data.enforceInterface(AnwSppProtocol.DESCRIPTOR)
            out.writeNoException()
            when (code) {
                3 -> out.writeInt(1)
                0x43 -> out.writeInt(if (initialized) 1 else 0)
                0x3e -> {
                    assertArrayEquals(AnwBluetoothBackend.uuidBytes(UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")), data.createByteArray())
                    initializations++; initialized = true; out.writeInt(initResult)
                }
                0x44 -> callback = data.readStrongBinder()
                0x45 -> {
                    assertSame(callback, data.readStrongBinder()); unregistered = true; unregisterDone.countDown()
                }
                0x40 -> {
                    assertEquals(address, data.readString())
                    assertArrayEquals(AnwBluetoothBackend.uuidBytes(remoteUuid), data.createByteArray())
                    assertEquals(1, data.readInt()); requested = true
                    requestedAtNanos = now()
                    if (connectResult == 1) {
                        val request = Parcel.obtain(); val response = Parcel.obtain()
                        try {
                            request.writeInterfaceToken(AnwSppProtocol.CALLBACK_DESCRIPTOR)
                            request.writeInt(5); request.writeByteArray(byteArrayOf(99)); request.writeInt(1)
                            assertTrue(callback!!.transact(1, request, response, 0)); response.readException()
                            request.setDataSize(0); request.setDataPosition(0)
                            response.setDataSize(0); response.setDataPosition(0)
                            request.writeInterfaceToken(AnwSppProtocol.CALLBACK_DESCRIPTOR)
                            request.writeInt(connectIndex); request.writeByteArray(byteArrayOf(7, 8, 9)); request.writeInt(3)
                            assertTrue(callback!!.transact(1, request, response, 0)); response.readException()
                        } finally { response.recycle(); request.recycle() }
                    }
                    out.writeInt(connectResult); out.writeIntArray(intArrayOf(if (connectResult == 1) connectIndex else -1))
                }
                0xd0 -> {
                    assertEquals(connectIndex, data.readInt()); repeat(4) { assertEquals(1, data.readInt()) }
                    stateQueries++
                    // Cleanup asks once after unregister to validate slot ownership. It is not a
                    // connect poll and must not advance the attempt clock on the cleanup thread.
                    if (!unregistered) {
                        val at = TimeUnit.NANOSECONDS.toMillis(now() - requestedAtNanos)
                        stateQueryStarts += at
                        clock?.advance(if (at == slowQueryAtMillis) 900 else stateReplyMillis)
                    }
                    val linkUp = now() - requestedAtNanos >= TimeUnit.MILLISECONDS.toNanos(linkDelayMillis)
                    out.writeInt(1); out.writeIntArray(intArrayOf(if (linkUp) 1 else 0))
                    out.writeStringArray(arrayOf(stateAddress)); out.writeStringArray(arrayOf("iPhone"))
                    out.writeInt(1); out.writeInt(0) // unused nullable OEM Parcelable
                }
                0x42 -> {
                    assertEquals(2, data.readInt()); val bytes = data.createByteArray()!!
                    assertEquals(bytes.size, data.readInt()); assertEquals(1, data.readInt())
                    val count = minOf(2, bytes.size); written.write(bytes, 0, count)
                    out.writeInt(1); out.writeIntArray(intArrayOf(count))
                }
                0x41 -> { assertEquals(connectIndex, data.readInt()); out.writeInt(1); disconnected.countDown() }
                else -> error("Unexpected vendor transaction $code")
            }
            assertEquals(0, data.dataAvail())
            return true
        }
    }

    /** Time that only moves when the code under test sleeps or the stand-in service takes its latency. */
    private class ManualClock : AnwConnectClock {
        private val nanos = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val sleeps = java.util.concurrent.CopyOnWriteArrayList<Long>()
        override fun nanoTime(): Long = nanos.get()
        override fun sleep(millis: Long) { sleeps += millis; advance(millis) }
        fun advance(millis: Long) { nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis)) }
    }

    private class Paced(val confirmedAtMillis: Long?, val queryStarts: List<Long>, val sleeps: List<Long>, val endedAtMillis: Long, val released: Boolean)

    /** Runs the real connect() on a manual clock against a service whose every link-state reply takes [replyMillis]. */
    private fun paced(polling: AnwConnectPolling, replyMillis: Long, linkUpAfterMillis: Long, slowAt: Long? = null): Paced {
        val clock = ManualClock()
        val service = FactoryService().apply {
            this.clock = clock
            stateReplyMillis = replyMillis
            linkDelayMillis = linkUpAfterMillis
            slowQueryAtMillis = slowAt
        }
        val backend = AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service, clock)
        val stream = runCatching { worker { backend.connect(address, remoteUuid, polling = polling) } }
        val ended = TimeUnit.NANOSECONDS.toMillis(clock.nanoTime() - service.requestedAtNanos)
        val starts = service.stateQueryStarts.toList()
        stream.getOrNull()?.close() ?: assertTrue(stream.exceptionOrNull()?.cause is IOException)
        val released = service.disconnected.await(5, TimeUnit.SECONDS)
        assertTrue(service.unregisterDone.await(5, TimeUnit.SECONDS))
        return Paced(ended.takeIf { stream.isSuccess }, starts, clock.sleeps.toList(), ended, released)
    }

    @Test fun earlyQueriesNeverPostponeAQueryOfTheOriginalPaceWhenTheServiceTakes32Milliseconds() {
        val old = paced(AnwConnectPolling.EVERY_SECOND, replyMillis = 32, linkUpAfterMillis = 2050)
        val new = paced(AnwConnectPolling.EARLY_QUARTER_SECONDS, replyMillis = 32, linkUpAfterMillis = 2050)
        assertEquals(2096L, old.confirmedAtMillis)
        assertEquals(listOf(0L, 1032L, 2064L), old.queryStarts)
        assertEquals(2096L, new.confirmedAtMillis)
        assertTrue("every original query is still made: ${new.queryStarts}", new.queryStarts.containsAll(old.queryStarts))
        assertEquals(listOf(0L, 282L, 564L, 846L, 1032L, 1314L, 1596L, 1878L, 2064L), new.queryStarts)
        assertTrue(old.released && new.released)
    }

    @Test fun aLinkTheOriginalPaceConfirmsLateInTheWindowIsNotTimedOutByEarlyQueriesAt210Milliseconds() {
        val old = paced(AnwConnectPolling.EVERY_SECOND, replyMillis = 210, linkUpAfterMillis = 14300)
        val new = paced(AnwConnectPolling.EARLY_QUARTER_SECONDS, replyMillis = 210, linkUpAfterMillis = 14300)
        assertEquals(14730L, old.confirmedAtMillis)
        assertEquals(14730L, new.confirmedAtMillis)
        assertTrue("every original query is still made: ${new.queryStarts}", new.queryStarts.containsAll(old.queryStarts))
        assertTrue("extra queries ${new.queryStarts.size - old.queryStarts.size}", new.queryStarts.size - old.queryStarts.size in 1..6)
        assertTrue("no extra query after two seconds: ${new.queryStarts}", new.queryStarts.filter { it !in old.queryStarts }.all { it < 2000 + 250 })
    }

    @Test fun earlyQueriesStillNoticeALinkSoonerWhenTheServiceIsSlowButNeverLater() {
        for (reply in listOf(0L, 32L, 210L, 400L, 900L, 1500L)) for (linkUp in listOf(100L, 700L, 1300L, 1900L, 2050L, 2600L, 5000L, 14300L)) {
            val old = paced(AnwConnectPolling.EVERY_SECOND, reply, linkUp)
            val new = paced(AnwConnectPolling.EARLY_QUARTER_SECONDS, reply, linkUp)
            val at = "reply=$reply linkUp=$linkUp old=${old.confirmedAtMillis} new=${new.confirmedAtMillis}"
            if (old.confirmedAtMillis != null) assertTrue(at, new.confirmedAtMillis != null && new.confirmedAtMillis <= old.confirmedAtMillis)
            assertTrue("$at extra=${new.queryStarts.size - old.queryStarts.size}", new.queryStarts.size - old.queryStarts.size in 0..6)
            // One query at a time and a real pause in front of every later one: no overlap, no spinning.
            assertTrue("$at starts=${new.queryStarts}", new.queryStarts.zipWithNext().all { (a, b) -> b - a >= reply + 1 })
            assertTrue("$at sleeps=${new.sleeps}", new.sleeps.all { it in 1..1000 })
        }
        val fast = paced(AnwConnectPolling.EARLY_QUARTER_SECONDS, replyMillis = 32, linkUpAfterMillis = 700)
        assertEquals(878L, fast.confirmedAtMillis)
    }

    @Test fun aLinkThatNeverComesUpFailsWithinTheFifteenSecondWindowAndReleasesTheSlotOnBothPaces() {
        for (polling in AnwConnectPolling.values()) for (reply in listOf(0L, 32L, 210L, 1500L)) {
            val never = paced(polling, reply, linkUpAfterMillis = 60_000)
            assertNull("$polling reply=$reply", never.confirmedAtMillis)
            assertTrue("$polling reply=$reply starts=${never.queryStarts}", never.queryStarts.all { it < 15_000 })
            assertTrue("$polling reply=$reply ended=${never.endedAtMillis}", never.endedAtMillis <= 15_000 + reply + 1000)
            assertTrue(never.released)
        }
    }

    private fun <T> worker(action: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try { return executor.submit<T> { action() }.get(8, TimeUnit.SECONDS) }
        finally { executor.shutdownNow() }
    }

    @Test fun existingSppConnectsWithoutReinitializingAndPreservesEarlyCallbackBytes() {
        val service = FactoryService()
        val backend = AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service)
        val stream = worker { backend.connect(address, remoteUuid) }
        assertArrayEquals(byteArrayOf(7, 8, 9), stream.recv(20, 0))
        stream.send(byteArrayOf(1, 2, 3, 4, 5))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), service.written.toByteArray())
        assertEquals(0, service.initializations)
        stream.close()
        assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
        assertTrue(service.unregistered)
    }

    @Test fun missingInitializationRegistersLocalSppDistinctFromRemoteIap2Uuid() {
        val service = FactoryService(initialized = false)
        val stream = worker { AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid) }
        assertEquals(1, service.initializations)
        stream.close(); assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
    }

    @Test fun rejectedConnectionNeverDisconnectsAnUnownedIndex() {
        val service = FactoryService().apply { connectResult = 2006 }
        val failure = runCatching { worker { AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid) } }.exceptionOrNull()
        assertTrue(failure?.cause is IOException)
        assertTrue(service.unregisterDone.await(5, TimeUnit.SECONDS))
        assertEquals(1L, service.disconnected.count)
    }

    @Test fun cancelledAfterAcceptedRequestReleasesOnlyItsConfirmedSlot() {
        val service = FactoryService()
        val failure = runCatching { worker {
            AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid, cancelled = { service.requested })
        } }.exceptionOrNull()
        assertTrue(failure?.cause is IOException)
        assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
    }

    @Test fun acceptedUnsupportedNativeSlotIsReleasedWithoutCallingRestrictedStateGetter() {
        val service = FactoryService().apply { connectIndex = 5 }
        val failure = runCatching { worker { AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid) } }.exceptionOrNull()
        assertTrue(failure?.cause is IOException)
        assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
        assertEquals(0, service.stateQueries)
    }

    @Test fun initializationFailureCannotBeHiddenByManufacturersTrueJavaFlagOnRetry() {
        val service = FactoryService(initialized = false).apply { initResult = 2006 }
        val backend = AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service)
        repeat(2) {
            val failure = runCatching { worker { backend.connect(address, remoteUuid) } }.exceptionOrNull()
            assertTrue(failure?.cause is IOException)
        }
        assertEquals(1, service.initializations)
        assertFalse(service.requested)
    }

    @Test fun slotReusedByDifferentAddressIsNeverDisconnectedOrReturnedAsOurStream() {
        val service = FactoryService().apply { stateAddress = "11:12:13:14:15:16" }
        val failure = runCatching { worker {
            AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid, cancelled = { service.stateQueries > 0 })
        } }.exceptionOrNull()
        assertTrue(failure?.cause is IOException)
        assertTrue(service.unregisterDone.await(5, TimeUnit.SECONDS))
        assertEquals(1L, service.disconnected.count)
    }

    /** Milliseconds from the accepted request to connect() returning, and the link-state queries it took. */
    private fun confirmation(polling: AnwConnectPolling, linkUpAfterMillis: Long): Pair<Long, Int> {
        val service = FactoryService().apply { linkDelayMillis = linkUpAfterMillis }
        val stream = worker { AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid, polling = polling) }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - service.requestedAtNanos)
        // Read before closing: releasing the slot asks for its state once more.
        val queries = service.stateQueries
        stream.close()
        assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
        return elapsed to queries
    }

    /**
     * Host measurement against an in-process stand-in for the vendor service (its replies are immediate):
     * it shows what the polling pace alone costs, not what a vehicle gains.
     */
    @Test fun aLinkThatComesUpBetweenTwoQueriesWaitsForTheNextOneAndEarlyQueriesAreAQuarterSecondApart() {
        for (linkUp in listOf(100L, 700L, 1300L)) {
            val (oldMillis, oldQueries) = confirmation(AnwConnectPolling.EVERY_SECOND, linkUp)
            val (newMillis, newQueries) = confirmation(AnwConnectPolling.EARLY_QUARTER_SECONDS, linkUp)
            println("ANW_POLL_HOST_MEASURE linkUpMs=$linkUp everySecond=${oldMillis}ms/${oldQueries}q earlyQuarter=${newMillis}ms/${newQueries}q")
            val nextSecond = (linkUp + 999) / 1000 * 1000
            assertTrue("original pace noticed $linkUp at $oldMillis", oldMillis in nextSecond..nextSecond + 400)
            assertEquals((nextSecond / 1000).toInt() + 1, oldQueries)
            assertTrue("early pace noticed $linkUp at $newMillis", newMillis in linkUp..linkUp + 250 + 300)
            assertTrue("early pace asked $newQueries times, the original $oldQueries", newQueries - oldQueries in 0..6)
        }
    }

    @Test fun afterTheFirstTwoSecondsBothPacesAskOnceASecondAndTheExtraQueriesStayAtSix() {
        val (oldMillis, oldQueries) = confirmation(AnwConnectPolling.EVERY_SECOND, 2600)
        val (newMillis, newQueries) = confirmation(AnwConnectPolling.EARLY_QUARTER_SECONDS, 2600)
        println("ANW_POLL_HOST_MEASURE linkUpMs=2600 everySecond=${oldMillis}ms/${oldQueries}q earlyQuarter=${newMillis}ms/${newQueries}q")
        assertTrue("original pace $oldMillis", oldMillis in 3000L..3400L)
        assertEquals(4, oldQueries)
        assertTrue("early pace $newMillis", newMillis in 2600L..3500L)
        assertTrue("extra queries ${newQueries - oldQueries}", newQueries - oldQueries in 1..6)
        assertEquals(1000L, AnwConnectPolling.EARLY_QUARTER_SECONDS.pauseMillis(2000))
        assertEquals(250L, AnwConnectPolling.EARLY_QUARTER_SECONDS.pauseMillis(1999))
        assertEquals(1000L, AnwConnectPolling.EVERY_SECOND.pauseMillis(0))
    }

    @Test fun cancellationDuringTheEarlyQueriesStillReleasesTheSlot() {
        val service = FactoryService().apply { linkDelayMillis = 60_000 }
        val failure = runCatching { worker {
            AnwBluetoothBackend(RuntimeEnvironment.getApplication(), service).connect(address, remoteUuid, cancelled = { service.stateQueries >= 3 })
        } }.exceptionOrNull()
        assertTrue(failure?.cause is IOException)
        assertTrue(service.stateQueries >= 3)
        assertTrue(service.disconnected.await(5, TimeUnit.SECONDS))
        assertTrue(service.unregisterDone.await(5, TimeUnit.SECONDS))
    }

    @Test fun aSingleSlowExtraReplyDoesNotShiftAllSubsequentChecks() {
        val old = paced(AnwConnectPolling.EVERY_SECOND, 65, 14_500)
        val fast = paced(AnwConnectPolling.EARLY_QUARTER_SECONDS, 65, 14_500, slowAt = 315)
        assertEquals(14_975L, old.confirmedAtMillis)
        assertEquals(old.confirmedAtMillis, fast.confirmedAtMillis)
        assertTrue(315L in fast.queryStarts)
        assertTrue(fast.queryStarts.all { it < 15_000L })
        assertTrue(fast.released)
    }
}
