package com.shilapi.xcertplay.network

import java.net.InetAddress
import javax.jmdns.JmDNS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

/**
 * CarPlayBonjour creates its interface responder as JmDNS.create(numericAddress, "carplay-<id>"),
 * inside the wireless bring-up and before Bluetooth is connected. An address built from numeric
 * text carries no host name, so asking it for one is a blocking reverse lookup through the
 * platform resolver. The library asked even though the caller had already supplied the name and no
 * answer could change it.
 *
 * These tests go through the same JmDNS.create entry on loopback. They show whether the lookup
 * happens, not how long it takes on the vehicle.
 */
class InterfaceMdnsHostNameLookupTest {
    @Test fun aResponderGivenItsNameDoesNotLookUpTheAddressesName() {
        val address = numericLoopback()
        ReverseLookupWatch.watching(address, REVERSE_NAME) { watched ->
            val responder = create(address, "carplay-020000000002")
            try {
                assertEquals("carplay-020000000002.local.", responder.hostName)
                assertEquals("reverse lookups made for a responder that was given its name", 0, watched.reverseLookups.get())
            } finally {
                responder.close()
            }
        }
    }

    @Test fun aGivenNameThatHappensToEqualTheReverseNameIsStillUsedWithoutALookup() {
        val address = numericLoopback()
        ReverseLookupWatch.watching(address, REVERSE_NAME) { watched ->
            val responder = create(address, REVERSE_NAME)
            try {
                assertEquals("$REVERSE_NAME.local.", responder.hostName)
                assertEquals(0, watched.reverseLookups.get())
            } finally {
                responder.close()
            }
        }
    }

    // The two cases below are the path this project does not use and the change leaves alone: with no
    // name the library still asks the resolver, exactly as upstream, and still ends up naming the
    // responder after the numeric address. They also prove the watch sees a lookup when one is made.
    @Test fun aResponderWithoutANameStillAsksTheResolverAndIsNamedAsBefore() {
        val address = numericLoopback()
        ReverseLookupWatch.watching(address, REVERSE_NAME) { watched ->
            val responder = create(address, null)
            try {
                assertEquals("127-0-0-1.local.", responder.hostName)
                assertTrue("the watch saw no reverse lookup, so it proves nothing above", watched.reverseLookups.get() >= 1)
            } finally {
                responder.close()
            }
        }
    }

    @Test fun anEmptyNameIsTreatedAsNoName() {
        val address = numericLoopback()
        ReverseLookupWatch.watching(address, REVERSE_NAME) { watched ->
            val responder = create(address, "")
            try {
                assertEquals("127-0-0-1.local.", responder.hostName)
                assertTrue(watched.reverseLookups.get() >= 1)
            } finally {
                responder.close()
            }
        }
    }

    /** A fresh address object each time: a host name, once looked up, is cached on the object. */
    private fun numericLoopback(): InetAddress = InetAddress.getByName("127.0.0.1")

    private fun create(address: InetAddress, name: String?): JmDNS = try {
        JmDNS.create(address, name)
    } catch (error: java.io.IOException) {
        // A host that cannot join the mDNS group on loopback cannot run this check.
        assumeNoException(error)
        throw error
    }

    private companion object {
        const val REVERSE_NAME = "reverse-name-from-resolver"
    }
}
