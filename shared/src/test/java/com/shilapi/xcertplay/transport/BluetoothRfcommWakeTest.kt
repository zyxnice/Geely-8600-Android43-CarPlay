package com.shilapi.xcertplay.transport

import android.bluetooth.BluetoothSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BluetoothRfcommWakeTest {
    @Test
    fun receiverWakeLeavesSocketReaderAndWriterUsable() {
        val socket = Shadow.newInstanceOf(BluetoothSocket::class.java)
        val peer = Shadow.extract<ShadowBluetoothSocket>(socket)
        socket.connect()
        BluetoothRfcommDuplexStream(socket).use { stream ->
            // Robolectric's socket.close does not close the simulated peer pipe.
            peer.inputStreamFeeder.use { input ->
                val receive = FutureTask { stream.recv(32, 5_000) }
                Thread(receive).start()
                stream.wakeReceiver()
                assertNull(receive.get(2, TimeUnit.SECONDS))
                stream.send(byteArrayOf(42))
                assertEquals(42, peer.outputStreamSink.read())
                input.write(byteArrayOf(7, 8))
                input.flush()
                assertArrayEquals(byteArrayOf(7, 8), stream.recv(32, 2_000))
            }
            assertArrayEquals(byteArrayOf(), stream.recv(32, 2_000))
        }
    }
}
