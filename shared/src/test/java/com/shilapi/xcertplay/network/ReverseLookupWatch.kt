package com.shilapi.xcertplay.network

import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolverProvider
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream

/**
 * Lets a host test see reverse name lookups, which the JDK otherwise performs out of sight.
 *
 * Registered for the unit-test JVM through META-INF/services. Unless a test is watching an address
 * every lookup goes to the JDK's own resolver untouched. While one is, reverse lookups of exactly
 * that address are counted and answered with the test's name, and that name resolves back to the
 * address, so nothing about the watched address reaches a real name server.
 */
class ReverseLookupWatch : InetAddressResolverProvider() {
    class Watched(val address: ByteArray, val reverseName: String) {
        val reverseLookups = AtomicInteger()
    }

    override fun name(): String = "diplay-test-reverse-lookup-watch"

    override fun get(configuration: Configuration): InetAddressResolver {
        val builtin = configuration.builtinResolver()
        return object : InetAddressResolver {
            override fun lookupByName(host: String, lookupPolicy: InetAddressResolver.LookupPolicy): Stream<InetAddress> {
                val watched = current
                if (watched != null && host.equals(watched.reverseName, ignoreCase = true)) {
                    return Stream.of(InetAddress.getByAddress(host, watched.address))
                }
                return builtin.lookupByName(host, lookupPolicy)
            }

            override fun lookupByAddress(addr: ByteArray): String {
                val watched = current
                if (watched != null && watched.address.contentEquals(addr)) {
                    watched.reverseLookups.incrementAndGet()
                    return watched.reverseName
                }
                return builtin.lookupByAddress(addr)
            }
        }
    }

    companion object {
        @Volatile private var current: Watched? = null

        /** Runs [block] with reverse lookups of [address] counted and answered as [reverseName]. */
        fun <T> watching(address: InetAddress, reverseName: String, block: (Watched) -> T): T {
            val watched = Watched(address.address, reverseName)
            check(current == null) { "another test is already watching reverse lookups" }
            current = watched
            try {
                return block(watched)
            } finally {
                current = null
            }
        }
    }
}
