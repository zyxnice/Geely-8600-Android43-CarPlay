package com.shilapi.xcertplay.network

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisconnectEvidence
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.NcmUsbBridge
import com.shilapi.xcertplay.transport.GeelyKernelNcmLink
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hosts the AirPlay TCP listener for NCM/VPN, kernel USB and local-only Wi-Fi transports.
 *
 * The USBFS path also owns the Android VPN tunnel and NCM IPv6 bridge; its VPN consent is requested
 * with [prepare] before binding. Kernel USB uses an existing network interface without configuring it.
 */
class CarPlayVpnService : VpnService() {
    inner class LocalBinder : Binder() {
        val service: CarPlayVpnService get() = this@CarPlayVpnService
    }

    sealed class AttachResult {
        data object Started : AttachResult()
        data object AlreadyStarted : AttachResult()
        data class Failed(val message: String) : AttachResult()
    }

    private data class AirPlayAttachment(
        val address: InetAddress,
        val config: AirPlayConfig,
        val identity: AirPlayIdentity,
        val pairings: PairingStore,
        val mfi: MfiAuthenticator?,
        val listener: AirPlaySessionListener,
        val media: AirPlayMediaHandler,
    )

    private val binder = LocalBinder()
    private val active = AtomicBoolean(false)
    private val sessionsLock = Any()
    private val sessions = mutableSetOf<AirPlaySession>()
    @Volatile private var attachment: AirPlayAttachment? = null
    private var serverSocket: ServerSocket? = null
    private var bridge: Ipv6NcmBridge? = null
    private var tun: ParcelFileDescriptor? = null
    private var kernelNcm: GeelyKernelNcmLink? = null
    private var kernelMonitor: Thread? = null
    private var attachGeneration = 0
    private var firstTcpAccepted = false

    override fun onBind(intent: Intent?): IBinder = binder

    @Synchronized
    fun attach(
        ncm: NcmUsbBridge,
        linkLocal: String,
        hostMac: ByteArray,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
    ): AttachResult {
        if (active.get()) {
            Log.i(TAG, "replacing stale NCM/VPN attachment")
            releaseLocked()
        }
        active.set(true)
        val generation = ++attachGeneration
        return try {
            val address = InetAddress.getByName(linkLocal)
            if (address !is Inet6Address || !address.isLinkLocalAddress) {
                throw IllegalArgumentException("linkLocal must be a link-local IPv6 literal")
            }
            require(hostMac.size == 6) { "hostMac must be 6 bytes" }

            val builder = Builder()
                .addAddress(linkLocal, LINK_PREFIX)
                .addRoute(LINK_LOCAL_ROUTE, LINK_PREFIX)
                .setSession(SESSION_NAME)
                .setMtu(TUN_MTU)
            // setBlocking() only exists from API 21. API 18's non-blocking tun is handled by
            // VpnTunnelCompat's EAGAIN retry path below.
            VpnTunnelCompat.configureBlocking(builder)
            val tunFd = builder.establish() ?: throw IOException("VpnService.establish returned null")
            tun = tunFd

            val ipv6Bridge = Ipv6NcmBridge(ncm, tunFd, hostMac) { error ->
                onTransportError(generation, listener, error)
            }
            ipv6Bridge.start()
            bridge = ipv6Bridge

            startAirPlayServer(
                generation,
                AirPlayAttachment(address, config, identity, pairings, mfi, listener, media),
            )
            AttachResult.Started
        } catch (error: Exception) {
            releaseLocked()
            AttachResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * Starts the AirPlay listener on the local-only Wi-Fi AP address without establishing a VPN or
     * NCM bridge.
     */
    @Synchronized
    fun attachWireless(
        bindAddress: InetAddress,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
    ): AttachResult {
        return attachLocalNetwork(bindAddress, config, identity, pairings, mfi, listener, media, null)
    }

    /**
     * Bind the AirPlay server to an already prepared, scoped kernel USB address. No TUN,
     * interface/IPv6/route/DNS configuration or NCM USB claim is performed. Ownership of [link]
     * transfers to this attachment, including failure cleanup. The TCP listener and accepted peer
     * addresses retain this scope; UDP receivers keep the existing wildcard bindings.
     */
    @Synchronized
    fun attachKernelNcm(
        link: GeelyKernelNcmLink,
        bindAddress: Inet6Address,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
    ): AttachResult = attachLocalNetwork(bindAddress, config, identity, pairings, mfi, listener, media, link)

    /** Caller holds this service's monitor; both local transports share the server/session owner. */
    private fun attachLocalNetwork(
        bindAddress: InetAddress,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
        kernelLink: GeelyKernelNcmLink?,
    ): AttachResult {
        if (active.get()) {
            Log.i(TAG, "replacing stale local-network attachment")
            releaseLocked()
        }
        active.set(true)
        val generation = ++attachGeneration
        return try {
            kernelNcm = kernelLink
            if (kernelLink != null) kernelLink.beginAttachment(bindAddress as Inet6Address)
            startAirPlayServer(
                generation,
                AirPlayAttachment(bindAddress, config, identity, pairings, mfi, listener, media),
            )
            if (kernelLink != null) startKernelMonitor(generation, kernelLink, listener)
            AttachResult.Started
        } catch (error: Exception) {
            releaseLocked()
            AttachResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    /** Releases the active AirPlay listener and whichever VPN/NCM transport resources are active. */
    @Synchronized
    fun detach() {
        releaseLocked()
    }

    fun isAttached(): Boolean = active.get() && attachment != null

    /** Port the AirPlay listener actually bound, which may differ from the configured port. */
    fun boundPort(): Int? = attachment?.config?.port

    /** Actual address of the current listener, including IPv6 scope for native USB sockets. */
    fun boundAddress(): InetAddress? = attachment?.address

    /** Identifies this attachment, so a delayed control worker cannot affect a replacement. */
    @Synchronized
    fun startupGeneration(): Int = attachGeneration

    /** Null means this attachment ended/replaced; true remains latched after a TCP session ends. */
    @Synchronized
    fun hasAcceptedConnection(generation: Int): Boolean? =
        if (!active.get() || generation != attachGeneration) null else firstTcpAccepted

    /**
     * Atomically ends only this still-pending attachment. acceptLoop uses the same monitor, so an
     * accepted TCP wins over startup expiry. A stale controller cannot detach a replacement.
     * Notify outside the monitor, through the existing transport-loss recovery path.
     */
    fun expireStartupIfPending(generation: Int): Boolean {
        val listener = synchronized(this) {
            if (!active.get() || generation != attachGeneration || firstTcpAccepted) return false
            val pending = attachment ?: return false
            releaseLocked()
            pending.listener
        }
        listener.onTransportError("Wired media TCP did not connect after StartSession")
        return true
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    private fun startAirPlayServer(
        generation: Int,
        replacement: AirPlayAttachment,
    ) {
        val server = AirPlayPortSelector.bind(replacement.address, replacement.config.port) { busy, bound ->
            Log.w(TAG, "AirPlay port $busy is in use; listening on $bound instead")
        }
        attachment = replacement.copy(config = replacement.config.copy(port = server.localPort))
        serverSocket = server
        Thread(
            { acceptLoop(generation, server) },
            "airplay-accept",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop(
        generation: Int,
        server: ServerSocket,
    ) {
        try {
            while (active.get()) {
                val socket: Socket = server.accept()
                Log.i(TAG, "airplay connection accepted from ${socket.remoteSocketAddress}")
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.setSoLinger(true, 0)
                val (session, listener) = synchronized(this) {
                    if (!active.get() || generation != attachGeneration) {
                        socket.close()
                        return
                    }
                    val current = attachment
                    if (current == null) {
                        socket.close()
                        return
                    }
                    firstTcpAccepted = true
                    AirPlaySession(
                        socket = socket,
                        config = current.config,
                        identity = current.identity,
                        pairings = current.pairings,
                        mfi = current.mfi,
                        listener = object : AirPlaySessionListener by current.listener {
                            override fun onRemoteControlMessage(
                                session: AirPlaySession,
                                streamId: Long,
                                message: Map<String, Any?>,
                            ) {
                                current.listener.onRemoteControlMessage(session, streamId, message)
                            }

                            override fun onVideoPlaybackUiRequested(session: AirPlaySession) {
                                current.listener.onVideoPlaybackUiRequested(session)
                            }

                            override fun onSessionEnded(session: AirPlaySession) {
                                removeSession(session)
                                current.listener.onSessionEnded(session)
                            }
                        },
                        media = current.media,
                    ).also(::addSession) to current.listener
                }
                // Never call diagnostics while holding the service lock.
                runCatching { listener.onControlSocketAccepted() }
                session.start()
            }
        } catch (error: IOException) {
            if (active.get()) {
                attachment?.listener?.let { onTransportError(generation, it, error) }
            }
        }
    }

    private fun addSession(session: AirPlaySession) {
        synchronized(sessionsLock) { sessions.add(session) }
    }

    private fun removeSession(session: AirPlaySession?) {
        if (session == null) return
        synchronized(sessionsLock) { sessions.remove(session) }
    }

    private fun closeSessionsLocked() {
        synchronized(sessionsLock) {
            sessions.toList().forEach { session ->
                try {
                    session.close()
                } catch (error: Exception) {
                    Log.w(TAG, "AirPlay session replacement failed", error)
                }
            }
            sessions.clear()
        }
    }

    private fun onTransportError(
        generation: Int,
        listener: AirPlaySessionListener,
        error: Throwable,
    ) {
        val message = error.message ?: error.javaClass.simpleName
        Log.e(TAG, "CarPlay transport stopped: $message", error)
        Thread(
            {
                synchronized(this) {
                    if (generation != attachGeneration) return@Thread
                    runCatching {
                        listener.onDisconnectObserved(null,
                            AirPlayDisconnectEvidence.from(AirPlayDisconnectEvidence.Source.LISTENER, error))
                    }
                    releaseLocked()
                }
                listener.onTransportError(message)
                stopSelf()
            },
            "airplay-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun startKernelMonitor(generation: Int, link: GeelyKernelNcmLink, listener: AirPlaySessionListener) {
        kernelMonitor = Thread({
            try {
                while (kernelAttachmentCurrent(generation, link)) {
                    if (!link.isAttachedCurrent()) {
                        onTransportError(generation, listener, IOException("Kernel USB network binding became unavailable"))
                        return@Thread
                    }
                    Thread.sleep(500)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "kernel-ncm-monitor").apply { isDaemon = true; start() }
    }

    @Synchronized
    private fun kernelAttachmentCurrent(generation: Int, link: GeelyKernelNcmLink): Boolean =
        active.get() && attachGeneration == generation && kernelNcm === link

    /** Caller must hold this service's monitor. Closes only resources active for this attachment. */
    private fun releaseLocked() {
        attachGeneration += 1
        active.set(false)
        firstTcpAccepted = false
        attachment = null
        serverSocket?.close()
        serverSocket = null
        closeSessionsLocked()
        bridge?.close()
        bridge = null
        // Never join this worker while holding the service monitor it reads for generation checks.
        kernelMonitor?.interrupt()
        kernelMonitor = null
        kernelNcm?.close()
        kernelNcm = null
        tun?.close()
        tun = null
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        internal const val LINK_PREFIX = 64
        internal const val LINK_LOCAL_ROUTE = "fe80::"
        internal const val SESSION_NAME = "xcertplay CarPlay"
        internal const val TUN_MTU = 1500

        /** Returns the VPN consent intent, or null when consent is already granted. */
        fun prepare(context: Context): Intent? = VpnService.prepare(context)
    }
}
