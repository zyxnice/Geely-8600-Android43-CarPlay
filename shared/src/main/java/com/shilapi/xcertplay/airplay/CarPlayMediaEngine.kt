package com.shilapi.xcertplay.airplay

import android.util.Log
import com.shilapi.xcertplay.compat.RuntimeDiagnostics
import com.shilapi.xcertplay.media.VideoFrameTrace
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/** Identity of one CarPlay audio stream: the stream type plus its CarPlay audio type. */
data class AudioStreamId(val type: Int, val audioType: String)

/**
 * The RTP position that is audible at [sampledAtNs] on the receiver's monotonic clock: the playback head
 * ([playedFrames], what the mixer has taken) less [outputLatencyFrames], the output path below the track as
 * the platform reports it. [outputLatencyNote] says where that figure came from, or why it is zero.
 */
data class AudioPlaybackPosition(
    val rtpSample: Long,
    val playedFrames: Long,
    val sampledAtNs: Long,
    val diagnosticStreamId: String? = null,
    val outputLatencyFrames: Int = 0,
    val outputLatencyNote: String = "",
)

/** Rendering seam for the decrypted CarPlay media streams. */
interface MediaSink {
    fun onVideoCodec(type: Int, codec: VideoCodec) {}
    fun onVideoConfig(type: Int, codecData: ByteArray) {}
    fun onVideoFrame(type: Int, naluBytes: ByteArray) {}
    /** Monotonic receive time from System.nanoTime; C includes decrypt-queue time in its decoder age limit. */
    fun onVideoFrame(type: Int, naluBytes: ByteArray, receivedNs: Long) = onVideoFrame(type, naluBytes)
    /** B diagnostic overload; does not substitute wire-read time for the existing decoder age origin. */
    fun onVideoFrame(type: Int, naluBytes: ByteArray, trace: VideoFrameTrace) = onVideoFrame(type, naluBytes)
    /** Ordered before the next frame after receive-side loss; the decoder must wait for a new keyframe. */
    fun onVideoDiscontinuity(type: Int, reason: String) {}
    fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {}
    fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {}
    fun onScreenStreamActive(type: Int, active: Boolean) {}
    fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {}
    /** Bind to the renderer just started for this stream. Null means the legacy clock applies. */
    fun audioPlaybackPositionSource(id: AudioStreamId): (() -> AudioPlaybackPosition?)? = null
    fun onAudioFeedbackDiagnostic(message: String) {}
    fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {}
    fun onAudioStopped(id: AudioStreamId) {}
    fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {}
    fun onMicrophoneStopped(id: AudioStreamId) {}
    fun onIapMessage(bytes: ByteArray) {}
}

/**
 * Concrete [AirPlayMediaHandler] that binds the screen, audio and iAP2 DataStream ports,
 * decrypts their payloads, and hands decoded media to a [MediaSink]. Telephony and speech
 * streams can additionally return a PCM microphone uplink through the sink.
 */
class CarPlayMediaEngine(
    private val sink: MediaSink,
    private val microphoneEnabled: Boolean = false,
    private val audioCaptureDirectory: File? = null,
    private val audioCaptureOutputProvider: AudioCaptureOutputProvider? = null,
) : AirPlayMediaHandler {
    internal data class StreamKey(
        val session: AirPlaySession,
        val type: Int,
        val audioType: String = "",
    )

    private class AudioMeta(
        val type: Int,
        val format: AudioFormat,
        val connectionId: Any?,
        val playoutLatencyMs: Int,
        @Volatile var start: AudioStart? = null,
        @Volatile var nextFeedbackLogNs: Long = Long.MIN_VALUE,
        @Volatile var latestReceivedRtpSample: Long = -1L,
        /** What the phone sent to this stream's control port; read for the diagnostic line only. */
        @Volatile var controlPackets: (() -> AudioControlPackets.Snapshot)? = null,
        /** The stream instance's key, the same one its raw control-packet lines carry. */
        @Volatile var audioStream: Int = 0,
    )

    private data class AudioStart(
        val firstSample: Int,
        val originNs: Long,
        val playbackPosition: (() -> AudioPlaybackPosition?)?,
    )

    private data class PendingIapTunnel(
        val bridge: AirPlayIapTunnelStream,
        val handler: (BlockingDuplexByteStream) -> Boolean,
    )

    private val streams = ConcurrentHashMap<StreamKey, Closeable>()
    // The sink shares a decoder per screen type and a renderer per (type, audioType), even when
    // two control sockets overlap. Serialize ownership changes, independently for audio and video.
    private val screenLock = Any()
    private val audioLock = Any()
    private val audioMeta = ConcurrentHashMap<StreamKey, AudioMeta>()
    private val pendingMicrophone = ConcurrentHashMap<StreamKey, MicrophoneConfig>()
    private val audioCaptures = ConcurrentHashMap<StreamKey, AudioPacketCapture>()
    private val pendingIapTunnels = ConcurrentHashMap<AirPlaySession, PendingIapTunnel>()
    private val videoSettingsChannels = ConcurrentHashMap<AirPlaySession, VideoSettingsChannel>()
    @Volatile private var nextRemoteControlStreamId = FIRST_REMOTE_CONTROL_STREAM_ID
    @Volatile private var iapTunnelHandler: ((BlockingDuplexByteStream) -> Boolean)? = null

    override fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {
        iapTunnelHandler = handler
    }

    override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
        val key = outputKey(session, stream) ?: return null
        val streamKey = StreamKey(session, type)
        var previous: Closeable? = null
        try {
            synchronized(screenLock) {
                if (!session.acceptsStreams) return null
                previous = streams.keys.firstOrNull { it.type == type }?.let {
                    if (type == STREAM_TYPE_MAIN_SCREEN) it.session.replaceMainPicture(null)
                    streams.remove(it)
                }
                // Retire the old decoder as well as its callbacks, including on a session switch.
                if (previous != null) sink.onScreenStreamActive(type, false)
                return startScreen(streamKey, key, stream)
            }
        } finally {
            // ScreenStream.close fences an in-flight callback which may itself need screenLock.
            previous?.close()
        }
    }

    private fun startScreen(streamKey: StreamKey, key: ByteArray, stream: Map<String, Any?>): Int {
        val (session, type) = streamKey
        Log.i(TAG, "airplay screen key connectionID=${unsignedPlistDecimal(stream["streamConnectionID"])}")
        val screen = ScreenStream(key, session::logDebug, session.mediaPerformance)
        val token = Any()
        if (type == STREAM_TYPE_MAIN_SCREEN) session.replaceMainPicture(token)
        sink.setVideoDiagnosticHandler(type) {
            if (it == "first frame rendered" && type == STREAM_TYPE_MAIN_SCREEN && streams[streamKey] === screen) {
                session.videoFrameRendered(token)
            }
            session.logDebug("Video: $it")
        }
        sink.setVideoRecoveryHandler(type) {
            if (streams[streamKey] === screen) {
                // The cluster asks for a keyframe of its own screen; the plain command is the main screen's.
                val command = if (type == STREAM_TYPE_ALT_SCREEN) {
                    mapOf("type" to "forceKeyFrame", "params" to mapOf("uuid" to AirPlayInfoPlist.ALT_UUID))
                } else {
                    mapOf("type" to "forceKeyFrame")
                }
                val sent = session.sendCommand(command)
                session.logDebug("Video recovery: requested keyframe sent=$sent")
            }
        }
        val port = screen.listen(
            object : ScreenStream.Listener {
                private inline fun deliver(block: () -> Unit) {
                    synchronized(screenLock) {
                        if (streams[streamKey] === screen) block()
                    }
                }
                override fun onCodec(codec: VideoCodec) = deliver { sink.onVideoCodec(type, codec) }
                override fun onConfig(codecData: ByteArray) = deliver { sink.onVideoConfig(type, codecData) }
                override fun onFrame(naluBytes: ByteArray) = deliver { sink.onVideoFrame(type, naluBytes) }
                override fun onFrame(naluBytes: ByteArray, receivedNs: Long) =
                    deliver { sink.onVideoFrame(type, naluBytes, receivedNs) }
                override fun onFrame(naluBytes: ByteArray, trace: VideoFrameTrace) =
                    deliver { sink.onVideoFrame(type, naluBytes, trace) }
                override fun onDiscontinuity(reason: String) = deliver { sink.onVideoDiscontinuity(type, reason) }
                override fun onClosed(cause: Throwable?) {
                    Log.w(
                        TAG,
                        "screen stream ended type=$type reason=${cause?.message ?: "peer EOF"}",
                    )
                    synchronized(screenLock) {
                        if (!streams.remove(streamKey, screen)) return
                        session.observeDisconnect(AirPlayDisconnectEvidence.from(AirPlayDisconnectEvidence.Source.VIDEO, cause))
                        sink.onScreenStreamActive(type, false)
                    }
                    session.close()
                }
            },
        )
        streams[streamKey] = screen
        sink.onScreenStreamActive(type, true)
        return port
    }

    override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? =
        synchronized(audioLock) {
            if (!session.acceptsStreams) return null
            startAudio(session, type, stream)
        }

    private fun startAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        val audioType = stream["audioType"]?.toString()?.lowercase() ?: "default"
        // Concurrent streams may share a type (e.g. music, guidance and Siri can all arrive as
        // type 100); only the same (type, audioType) pair replaces a previous stream.
        val streamKey = StreamKey(session, type, audioType)
        val streamId = AudioStreamId(type, audioType)
        val key = outputKey(session, stream) ?: return null
        streams.keys.firstOrNull { it.type == type && it.audioType == audioType }?.let(::stopAudio)
        val format = AudioStreamCodec.fromFormatBits(
            (stream["audioFormat"] as? Number)?.toLong() ?: 0L,
            type,
            audioType,
        )
        Log.i(
            TAG,
            "airplay audio format type=$type audioType=$audioType codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "micPort=${(stream["dataPort"] as? Number)?.toInt() ?: 0}",
        )
        val connectionId = stream["streamConnectionID"]
        val latencyMs = (stream["audioLatencyMs"] as? Number)?.toInt() ?: 0
        if (RuntimeDiagnostics.enabled() && type == 102 && audioType == "media") {
            Log.i("DiPlay-AAC", "AAC: event=session_timing negotiatedLatencyMs=$latencyMs rate=${format.sampleRate}")
        }
        val meta = AudioMeta(type, format, connectionId, latencyMs)
        val microphone = microphoneConfig(session, type, stream, format)

        val capture = audioCaptureDirectory?.let { AudioPacketCapture(it, type, provider = audioCaptureOutputProvider, audioType = audioType) }
        val audio = AudioStream(
            key, type, session::logDebug, session.mediaPerformance,
            diagnosticIdentity = "audioType=$audioType streamConnectionID=${unsignedPlistDecimal(connectionId ?: 0L)}",
        )
        meta.audioStream = audio.diagnosticSequence
        val (dataPort, controlPort) = audio.listen(
            object : AudioStream.Listener {
                override fun onStarted(firstSample: Int) = synchronized<Unit>(meta) {
                    if (audioMeta[streamKey] !== meta) return@synchronized
                    val originNs = System.nanoTime()
                    sink.onAudioStarted(streamId, format, firstSample)
                    meta.start = AudioStart(firstSample, originNs, sink.audioPlaybackPositionSource(streamId))
                    microphone?.let { sink.onMicrophoneStarted(streamId, it) }
                }

                override fun onRtp(rtp: ByteArray, sample: Int) {
                    if (RuntimeDiagnostics.enabled() && meta.start?.playbackPosition != null) {
                        val previous = meta.latestReceivedRtpSample
                        // Keep the newest decrypted packet in RTP order, including 32-bit wrap.
                        if (previous == -1L || sample - previous.toInt() > 0) {
                            meta.latestReceivedRtpSample = sample.toLong() and 0xffff_ffffL
                        }
                    }
                    synchronized(meta) {
                        if (audioMeta[streamKey] === meta) sink.onAudioRtp(streamId, format, rtp, sample)
                    }
                }

                override fun onPacket(
                    wire: ByteArray,
                    rtp: ByteArray?,
                    sample: Int?,
                    error: Throwable?,
                ) {
                    if (capture != null) synchronized(meta) {
                        if (audioMeta[streamKey] === meta) capture.record(wire, rtp, sample, error)
                    }
                }
            },
        )
        meta.controlPackets = audio::controlPackets
        streams[streamKey] = audio
        if (microphone != null) pendingMicrophone[streamKey] = microphone
        if (capture != null) audioCaptures[streamKey] = capture
        audioMeta[streamKey] = meta
        return linkedMapOf(
            "type" to type,
            "dataPort" to dataPort,
            "controlPort" to controlPort,
            "streamConnectionID" to unsignedPlistInteger(connectionId ?: 0L),
        )
    }

    override fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
        if (!session.acceptsStreams) return null
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase() ?: return null
        if (session.videoInCar) videoDataStream(session, uuid, stream)?.let { return it }
        if (uuid != IAP_DATASTREAM_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        session.logDebug(
            "AirPlay iAP SETUP uuid=$uuid seed=$seed " +
                "streamConnectionID=${unsignedPlistDecimal(stream["streamConnectionID"]) ?: "none"}",
        )
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            DATASTREAM_OUTPUT_KEY.toByteArray(Charsets.US_ASCII),
            32,
        )
        val tunnel = IapTunnel(
            readKey = key,
            bindAddress = session.localAddress
                ?: when (session.remoteAddress) {
                    is Inet6Address -> com.shilapi.xcertplay.compat.WildcardBind.listenAddress()
                    is Inet4Address -> InetAddress.getByName("0.0.0.0")
                    else -> InetAddress.getByName("0.0.0.0")
                },
        )
        val bridge = AirPlayIapTunnelStream(session, tunnel)
        val handler = iapTunnelHandler
        val port = try {
            if (handler != null) {
                val boundPort = bridge.listen()
                session.logDebug(
                    "AirPlay iAP tunnel listening address=" +
                        "${session.localAddress?.hostAddress ?: "wildcard"} port=$boundPort",
                )
                replacePendingIapTunnel(session, PendingIapTunnel(bridge, handler))
                boundPort
            } else {
                tunnel.listen(
                    object : IapTunnel.Listener {
                        override fun onIap(bytes: ByteArray) = sink.onIapMessage(bytes)

                        override fun onClosed(cause: Throwable?) {
                            Log.w(
                                TAG,
                                "iAP tunnel ended reason=${cause?.message ?: "peer EOF"}",
                            )
                            session.close()
                        }
                    },
                )
            }
        } catch (error: Throwable) {
            bridge.close()
            throw error
        }
        streams[StreamKey(session, STREAM_TYPE_DATA)] = if (handler != null) bridge else tunnel
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    /**
     * Video in car: the settings channel gets its own encrypted socket; the remote control sessions that
     * carry playback have none (controlType 1), their messages arrive as commands with X-Apple-StreamID.
     */
    private fun videoDataStream(session: AirPlaySession, uuid: String, stream: Map<String, Any?>): Map<String, Any?>? {
        if (uuid in VideoInCar.REMOTE_CONTROL_UUIDS && (stream["controlType"] as? Number)?.toInt() == 1) {
            return linkedMapOf("type" to STREAM_TYPE_DATA, "streamID" to nextRemoteControlStreamId++)
        }
        if (uuid != VideoInCar.SETTINGS_CHANNEL_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        fun key(label: String) = AirPlayCrypto.hkdfSha512(
            shared, "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII), label.toByteArray(Charsets.US_ASCII), 32,
        )
        val channel = VideoSettingsChannel(key(DATASTREAM_OUTPUT_KEY), key(DATASTREAM_INPUT_KEY)) { session.logDebug(it) }
        val port = channel.listen(session.localAddress ?: com.shilapi.xcertplay.compat.WildcardBind.listenAddress())
        videoSettingsChannels.put(session, channel)?.close()
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to VIDEO_SETTINGS_STREAM_ID, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    override fun onSetupResponseSent(session: AirPlaySession) {
        val pending = pendingIapTunnels.remove(session) ?: return
        val attached = try {
            session.acceptsStreams && pending.handler(pending.bridge)
        } catch (error: Throwable) {
            Log.w(TAG, "iAP tunnel relay attachment failed", error)
            false
        }
        if (!attached) {
            Log.w(TAG, "iAP tunnel relay attachment was rejected after SETUP")
            pending.bridge.close()
            session.close()
        }
    }

    override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
        val active = audioMeta.entries.filter { it.key.session === session }.map { it.value }
        if (active.isEmpty()) return null
        val streams = active.map { meta ->
            val entry = linkedMapOf<String, Any?>(
                "type" to meta.type,
                "sampleRate" to meta.format.sampleRate,
            )
            val start = meta.start
            if (start != null) {
                val diagnosticsEnabled = RuntimeDiagnostics.enabled()
                val latestReceived = if (diagnosticsEnabled) meta.latestReceivedRtpSample else -1L
                val playbackPosition = start.playbackPosition
                val position = playbackPosition?.invoke()
                val nowNs = position?.sampledAtNs ?: System.nanoTime()
                val firstUnsigned = start.firstSample.toLong() and 0xffff_ffffL
                // Only streams without playback-head feedback need the elapsed-time calculation.
                val legacySample = if (playbackPosition == null || diagnosticsEnabled) {
                    val elapsedSec = Math.max(
                        0.0,
                        (nowNs - start.originNs) / 1e9 - meta.playoutLatencyMs / 1000.0,
                    )
                    (firstUnsigned + Math.round(elapsedSec * meta.format.sampleRate)) and 0xffff_ffffL
                } else {
                    firstUnsigned
                }
                val sampleTime = when {
                    position != null -> position.rtpSample
                    playbackPosition != null -> firstUnsigned // PCM has not reached the playback head yet.
                    else -> legacySample
                }
                entry["streamConnectionID"] = unsignedPlistInteger(meta.connectionId ?: 0L)
                // Even the initial awaiting_playback reply must use one instant for both clocks.
                entry["timestamp"] = if (playbackPosition != null) session.syncedNtpAt(nowNs) else session.syncedNtp()
                entry["timestampRawNs"] = nowNs
                entry["sampleTime"] = sampleTime
                if (diagnosticsEnabled && meta.type == 102 && meta.format.audioType == "media" &&
                    (playbackPosition != null || nowNs >= meta.nextFeedbackLogNs)
                ) {
                    meta.nextFeedbackLogNs = nowNs + 5_000_000_000L
                    val source = when {
                        position != null -> "playback_head"
                        playbackPosition != null -> "awaiting_playback"
                        else -> "legacy"
                    }
                    val streamTag = position?.diagnosticStreamId?.let { "stream=$it " }.orEmpty()
                    val rxAheadMs = if (latestReceived >= 0L) {
                        ((latestReceived - sampleTime).toInt() * 1000L / meta.format.sampleRate).toString()
                    } else "unknown"
                    val legacyAheadMs = (legacySample - sampleTime).toInt() * 1000L / meta.format.sampleRate
                    val line = "AAC: ${streamTag}event=feedback_timing sampledAtNs=$nowNs " +
                        "rate=${meta.format.sampleRate} firstRtpSample=$firstUnsigned " +
                        "feedbackRtpSample=$sampleTime negotiatedLatencyMs=${meta.playoutLatencyMs} " +
                        "legacyRtpSample=$legacySample feedbackSource=$source " +
                        "playbackHeadFrames=${position?.playedFrames ?: -1L} " +
                        "streamConnectionID=${unsignedPlistDecimal(meta.connectionId ?: 0L)} " +
                        "latestReceivedRtpSample=$latestReceived rxAheadOfFeedbackMs=$rxAheadMs " +
                        "legacyAheadOfFeedbackMs=$legacyAheadMs" +
                        // The reported sample trails the head by this much; the note names the source.
                        (position?.let { " outputLatencyFrames=${it.outputLatencyFrames} outputLatency=${it.outputLatencyNote}" } ?: "") +
                        // What the phone announced for this stream and how far the report is from it.
                        (meta.controlPackets?.let {
                            " audioStream=${meta.audioStream}" +
                                AudioControlPackets.describe(it(), sampleTime, meta.format.sampleRate, nowNs, session.phoneClock())
                        } ?: "")
                    Log.i("DiPlay-AAC", line)
                    if (playbackPosition != null) sink.onAudioFeedbackDiagnostic(line)
                }
            }
            entry
        }
        return linkedMapOf("streams" to streams)
    }

    override fun onTeardown(session: AirPlaySession, type: Int) {
        when {
            type == STREAM_TYPE_DATA -> {
                clearPendingIapTunnel(session)
                streams.remove(StreamKey(session, type))?.close()
            }
            isScreenStreamType(type) -> stopScreen(session, type, explicitTeardown = true)
            // TEARDOWN carries only the stream type; release every audioType variant of it.
            else -> stopSessionAudio(session, type)
        }
    }

    override fun onSessionClosed(session: AirPlaySession) {
        clearPendingIapTunnel(session)
        videoSettingsChannels.remove(session)?.close()
        streams.remove(StreamKey(session, STREAM_TYPE_DATA))?.close()
        stopScreen(session, STREAM_TYPE_MAIN_SCREEN)
        stopScreen(session, STREAM_TYPE_ALT_SCREEN)
        stopSessionAudio(session)
    }

    private fun stopScreen(session: AirPlaySession, type: Int, explicitTeardown: Boolean = false) {
        val removed = synchronized(screenLock) {
            val screen = streams.remove(StreamKey(session, type))
            if (type == STREAM_TYPE_MAIN_SCREEN) session.replaceMainPicture(null)
            // Preserve the explicit TEARDOWN notification only when no replacement owns this type.
            if (screen != null || (explicitTeardown && streams.keys.none { it.type == type })) {
                sink.onScreenStreamActive(type, false)
            }
            screen
        }
        removed?.close()
    }

    private fun stopSessionAudio(session: AirPlaySession, type: Int? = null) = synchronized(audioLock) {
        streams.keys.filter {
            it.session === session && !isScreenStreamType(it.type) && it.type != STREAM_TYPE_DATA &&
                (type == null || type == it.type)
        }.forEach(::stopAudio)
    }

    private fun stopAudio(key: StreamKey) {
        streams.remove(key)?.close()
        // Join only the old stream's in-flight sink call. Other audio types keep playing.
        val meta = audioMeta[key] ?: return
        synchronized(meta) { audioMeta.remove(key) }
        val id = AudioStreamId(key.type, key.audioType)
        if (pendingMicrophone.remove(key) != null) sink.onMicrophoneStopped(id)
        audioCaptures.remove(key)?.close()
        sink.onAudioStopped(id)
    }

    private fun replacePendingIapTunnel(session: AirPlaySession, next: PendingIapTunnel) {
        val previous = pendingIapTunnels.put(session, next)
        previous?.bridge?.close()
    }

    private fun clearPendingIapTunnel(session: AirPlaySession? = null) {
        if (session == null) {
            val pending = pendingIapTunnels.values.toList()
            pendingIapTunnels.clear()
            pending.forEach { it.bridge.close() }
            return
        }
        pendingIapTunnels.remove(session)?.bridge?.close()
    }

    private fun outputKey(session: AirPlaySession, stream: Map<String, Any?>): ByteArray? {
        return dataStreamKey(session, stream, DATASTREAM_OUTPUT_KEY)
    }

    private fun microphoneConfig(
        session: AirPlaySession,
        type: Int,
        stream: Map<String, Any?>,
        format: AudioFormat,
    ): MicrophoneConfig? {
        if (!microphoneEnabled || type != STREAM_TYPE_MAIN_AUDIO) return null
        if (format.audioType != "telephony" && format.audioType != "speechrecognition") return null
        val port = (stream["dataPort"] as? Number)?.toInt() ?: return null
        if (port !in 1..65535) return null
        val host = session.remoteAddress ?: return null
        val key = dataStreamKey(session, stream, DATASTREAM_INPUT_KEY) ?: return null
        val formatBits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val framesPerPacket = (stream["framesPerPacket"] as? Number)?.toInt() ?: 0
        val frameMillis = if (format.codec == AudioCodecKind.OPUS) {
            20
        } else if (framesPerPacket > 0) {
            Math.round(framesPerPacket * 1000.0 / format.sampleRate).toInt().coerceIn(5, 60)
        } else {
            20
        }
        val opusBitrate = when {
            formatBits and OPUS_48K != 0L -> 96_000
            formatBits and OPUS_24K != 0L -> 64_000
            else -> 48_000
        }
        return MicrophoneConfig(
            audioType = format.audioType,
            sampleRate = format.sampleRate,
            channels = format.channels,
            payloadType = type,
            frameMillis = frameMillis,
            host = host,
            port = port,
            key = key,
            codec = format.codec,
            bitrate = if (format.codec == AudioCodecKind.OPUS) opusBitrate else null,
        )
    }

    private fun dataStreamKey(
        session: AirPlaySession,
        stream: Map<String, Any?>,
        label: String,
    ): ByteArray? {
        val shared = session.sharedSecret ?: return null
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"]) ?: return null
        return AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
    }

    private fun isScreenStreamType(type: Int): Boolean =
        type == STREAM_TYPE_MAIN_SCREEN || type == STREAM_TYPE_ALT_SCREEN

    private companion object {
        const val TAG = "xcertplay-usb"
        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_DATA = 130
        const val DATASTREAM_OUTPUT_KEY = "DataStream-Output-Encryption-Key"
        const val DATASTREAM_INPUT_KEY = "DataStream-Input-Encryption-Key"
        const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"
        const val VIDEO_SETTINGS_STREAM_ID = 2L
        const val FIRST_REMOTE_CONTROL_STREAM_ID = 3L
        const val OPUS_24K = 0x20000000L
        const val OPUS_48K = 0x40000000L
    }
}

internal fun unsignedPlistDecimal(value: Any?): String? = when (value) {
    is Long -> java.lang.Long.toUnsignedString(value)
    is Int -> Integer.toUnsignedString(value)
    is Short -> (value.toInt() and 0xffff).toString()
    is Byte -> (value.toInt() and 0xff).toString()
    is BigInteger -> if (value.signum() >= 0) value.toString() else null
    else -> (value as? Number)?.toLong()?.let(java.lang.Long::toUnsignedString)
}

internal fun unsignedPlistInteger(value: Any?): Any = when (value) {
    is Long -> if (value < 0) BigInteger(java.lang.Long.toUnsignedString(value)) else value
    is Int -> if (value < 0) BigInteger(Integer.toUnsignedString(value)) else value
    else -> value ?: 0L
}
