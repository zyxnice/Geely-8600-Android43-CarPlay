package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioPlaybackPosition
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.airplay.toHexString
import com.shilapi.xcertplay.compat.getOrPutCompat
import com.shilapi.xcertplay.compat.systemService
import com.shilapi.xcertplay.compat.RuntimeDiagnostics
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

private const val MAIN_SCREEN_STREAM_TYPE = 110

/** MediaCodec buffer accessors moved from array to indexed methods in API 21. */
private fun inputBufferAt(codec: MediaCodec, index: Int): ByteBuffer? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) codec.getInputBuffer(index)
    else codec.inputBuffers?.getOrNull(index)

private fun outputBufferAt(codec: MediaCodec, index: Int): ByteBuffer? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) codec.getOutputBuffer(index)
    else codec.outputBuffers?.getOrNull(index)

/** Owns one focus request for all eligible tracks in a CarPlay sink. */
internal class AudioFocusCoordinator(
    context: Context?,
    private val enabled: Boolean,
    private val report: (String) -> Unit = {},
    private val separateGeelyFocus: Boolean = false,
) {
    // AudioAttributes/AudioFocusRequest are absent on Android 4.3; keep them as Any and reflect.
    private data class Entry(val channel: AudioChannel, val attributes: Any)
    private data class GeelyFocusKey(val channel: AudioChannel, val streamType: Int)
    private class GeelyFocusLease(
        val key: GeelyFocusKey,
        val listener: AudioManager.OnAudioFocusChangeListener,
        val callbackVersion: AtomicInteger = AtomicInteger(),
    )

    private val manager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val active = LinkedHashMap<AudioTrack, Entry>()
    private var request: Any? = null
    private var currentLegacyStreamType = AudioManager.STREAM_MUSIC
    private val legacyOnlyTracks = LinkedHashMap<AudioTrack, Pair<AudioChannel, Int>>()
    private var legacyOnlyFocusHeld = false
    private var legacyRequestHeld = false
    private var requestedChannel: AudioChannel? = null
    private val geelyTracks = LinkedHashMap<AudioTrack, GeelyFocusKey>()
    private val geelyListeners = LinkedHashMap<GeelyFocusKey, GeelyFocusLease>()
    private val geelyVolumes = LinkedHashMap<GeelyFocusKey, Float>()
    @Volatile var hasGeelyMediaFocus = false
        private set
    @Volatile var onGeelyMediaFocusGained: (() -> Unit)? = null

    // 仅跟踪原厂 CarPlay 媒体通道。导航和电话获得焦点不能代替音乐重新接管按键。
    private fun updateMediaFocus(key: GeelyFocusKey, held: Boolean) {
        if (key.channel != AudioChannel.MEDIA || key.streamType != 23 || held == hasGeelyMediaFocus) return
        hasGeelyMediaFocus = held
        // 仍持有音频锁，接收方仅向主线程投递通知。
        if (held) onGeelyMediaFocusGained?.invoke()
    }
    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        synchronized(this) {
            runCatching { report("Audio: focus change=$change activeTracks=${active.size}") }
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setVolume(DUCKED_VOLUME)
                AudioManager.AUDIOFOCUS_GAIN -> setVolume(FULL_VOLUME)
                // Keep CarPlay audio running on permanent or transient loss. Some head units
                // do not send a later gain callback after taking focus back.
            }
        }
    }

    @Synchronized
    fun acquire(track: AudioTrack, channel: AudioChannel, attributes: Any?, legacyStreamType: Int) {
        if (separateGeelyFocus) {
            acquireGeely(track, channel, legacyStreamType)
            return
        }
        if (!enabled || manager == null || channel == AudioChannel.NAVIGATION) return
        currentLegacyStreamType = legacyStreamType
        if (attributes == null) return
        active[track] = Entry(channel, attributes)
        refreshRequest()
    }

    @Synchronized
    fun acquireLegacy(track: AudioTrack, channel: AudioChannel, streamType: Int) {
        if (separateGeelyFocus) {
            acquireGeely(track, channel, streamType)
            return
        }
        if (!enabled || channel == AudioChannel.NAVIGATION) return
        currentLegacyStreamType = streamType
        legacyOnlyTracks[track] = channel to streamType
        refreshLegacyFocus()
    }

    @Synchronized
    fun release(track: AudioTrack) {
        val geelyKey = geelyTracks.remove(track)
        if (geelyKey != null && geelyTracks.values.none { it == geelyKey }) {
            updateMediaFocus(geelyKey, false)
            geelyVolumes.remove(geelyKey)
            geelyListeners.remove(geelyKey)?.let { lease ->
                runCatching { manager?.abandonAudioFocus(lease.listener) }
                runCatching {
                    report("Audio: Geely focus released channel=${geelyKey.channel} stream=${geelyKey.streamType}")
                }
            }
        }
        if (legacyOnlyTracks.remove(track) != null) refreshLegacyFocus()
        if (active.remove(track) != null) refreshRequest()
    }

    @Suppress("DEPRECATION")
    private fun acquireGeely(track: AudioTrack, channel: AudioChannel, streamType: Int) {
        if (!enabled) return
        val key = GeelyFocusKey(channel, streamType)
        val oldKey = geelyTracks[track]
        if (oldKey == key) return
        if (oldKey != null) release(track)
        geelyTracks[track] = key
        geelyListeners[key]?.let {
            setGeelyChannelVolume(key, geelyVolumes[key] ?: FULL_VOLUME)
            return
        }
        // A stream is silent until AudioService grants focus. This prevents a rejected vendor
        // stream from continuing over a call, reversing alert, or another system prompt.
        if (!geelyVolumes.containsKey(key)) geelyVolumes[key] = MUTED_VOLUME
        setGeelyChannelVolume(key, geelyVolumes[key] ?: MUTED_VOLUME)
        val service = manager
        if (service == null) {
            runCatching { report("Audio: Geely focus unavailable channel=$channel stream=$streamType; route muted") }
            return
        }
        lateinit var lease: GeelyFocusLease
        val focus = AudioManager.OnAudioFocusChangeListener { change ->
            handleGeelyFocusChange(key, lease, change)
        }
        lease = GeelyFocusLease(key, focus)
        // Install identity before requesting focus: an OEM may dispatch a callback immediately.
        geelyListeners[key] = lease
        val gain = when (channel) {
            AudioChannel.MEDIA -> AudioManager.AUDIOFOCUS_GAIN
            AudioChannel.NAVIGATION -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            AudioChannel.PHONE, AudioChannel.ASSISTANT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        }
        val versionBeforeRequest = lease.callbackVersion.get()
        val result = runCatching { service.requestAudioFocus(focus, streamType, gain) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            // Do not overwrite a loss callback that raced with requestAudioFocus's return.
            if (lease.callbackVersion.get() == versionBeforeRequest) {
                setGeelyChannelVolume(key, FULL_VOLUME)
                updateMediaFocus(key, true)
            }
            runCatching {
                report("Audio: Geely focus requested channel=$channel stream=$streamType gain=$gain granted=true")
            }
        } else {
            if (geelyListeners[key] === lease) geelyListeners.remove(key)
            updateMediaFocus(key, false)
            setGeelyChannelVolume(key, MUTED_VOLUME)
            runCatching {
                report("Audio: Geely focus denied channel=$channel stream=$streamType gain=$gain; route muted")
            }
        }
    }

    @Synchronized
    private fun handleGeelyFocusChange(
        key: GeelyFocusKey,
        lease: GeelyFocusLease,
        change: Int,
    ) {
        if (geelyListeners[key] !== lease) {
            runCatching {
                report("Audio: ignored stale Geely focus callback channel=${key.channel} stream=${key.streamType} change=$change")
            }
            return
        }
        lease.callbackVersion.incrementAndGet()
        val volume = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> FULL_VOLUME
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                if (key.channel == AudioChannel.MEDIA &&
                    geelyListeners.keys.any { it.channel == AudioChannel.NAVIGATION }) {
                    // Our separately focused navigation overlays music. Preserve its
                    // current gain, including an earlier external duck/mute, rather
                    // than applying another reduction for our own guidance.
                    geelyVolumes[key] ?: FULL_VOLUME
                } else {
                    DUCKED_VOLUME
                }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS -> MUTED_VOLUME
            else -> return
        }
        setGeelyChannelVolume(key, volume)
        updateMediaFocus(key, volume == FULL_VOLUME)
        runCatching {
            report("Audio: Geely focus change channel=${key.channel} stream=${key.streamType} change=$change volume=$volume")
        }
    }

    private fun setGeelyChannelVolume(key: GeelyFocusKey, volume: Float) {
        geelyVolumes[key] = volume
        geelyTracks.filterValues { it == key }.keys.forEach { track ->
            runCatching { PortableAudio.setVolume(track, volume) }
        }
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocusLegacy(streamType: Int): Int = manager
        ?.requestAudioFocus(listener, streamType, AudioManager.AUDIOFOCUS_GAIN)
        ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED

    private fun refreshLegacyFocus() {
        val primary = legacyOnlyTracks.values.maxByOrNull { it.first.focusPriority() }
        if (primary == null) {
            if (legacyOnlyFocusHeld) runCatching { manager?.abandonAudioFocus(listener) }
            legacyOnlyFocusHeld = false
            return
        }
        if (legacyOnlyFocusHeld) runCatching { manager?.abandonAudioFocus(listener) }
        currentLegacyStreamType = primary.second
        legacyOnlyFocusHeld = requestAudioFocusLegacy(primary.second) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val current = request
        if (current == null) {
            if (legacyRequestHeld) {
                @Suppress("DEPRECATION")
                runCatching { manager?.abandonAudioFocus(listener) }
            }
            legacyRequestHeld = false
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                manager?.javaClass?.getMethod(
                    "abandonAudioFocusRequest", Class.forName("android.media.AudioFocusRequest"),
                )?.invoke(manager, current)
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { manager?.abandonAudioFocus(listener) }
        }
        request = null
        legacyRequestHeld = false
    }

    private fun refreshRequest() {
        val primary = active.values.maxByOrNull { it.channel.focusPriority() }
        if (primary == null) {
            abandonFocus()
            requestedChannel = null
            return
        }
        if (request != null && requestedChannel == primary.channel) return
        abandonFocus()
        val gain = when (primary.channel) {
            AudioChannel.MEDIA -> AudioManager.AUDIOFOCUS_GAIN
            AudioChannel.PHONE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioChannel.ASSISTANT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            AudioChannel.NAVIGATION -> return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val streamType = if (modernAudioSupported) ModernAudio.legacyStreamType(primary.attributes)
            else currentLegacyStreamType
            legacyRequestHeld = requestAudioFocusLegacy(streamType) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            return
        }
        val builderClass = Class.forName("android.media.AudioFocusRequest\$Builder")
        val builder = builderClass.getConstructor(Integer.TYPE).newInstance(gain)
        builderClass.getMethod("setAudioAttributes", Class.forName("android.media.AudioAttributes"))
            .invoke(builder, primary.attributes)
        builderClass.getMethod(
            "setOnAudioFocusChangeListener", AudioManager.OnAudioFocusChangeListener::class.java,
            android.os.Handler::class.java,
        ).invoke(builder, listener, android.os.Handler(android.os.Looper.getMainLooper()))
        val next = builderClass.getMethod("build").invoke(builder)
        request = next
        requestedChannel = primary.channel
        val result = runCatching {
            manager?.javaClass?.getMethod(
                "requestAudioFocus", Class.forName("android.media.AudioFocusRequest"),
            )?.invoke(manager, next) as? Int
        }.getOrNull()
        val line = "Audio: focus requested channel=${primary.channel} gain=$gain granted=$result activeTracks=${active.size}"
        Log.i(TAG, line)
        runCatching { report(line) }
    }

    private fun setVolume(volume: Float) {
        active.keys.forEach { track -> PortableAudio.setVolume(track, volume) }
    }

    private fun AudioChannel.focusPriority(): Int = when (this) {
        AudioChannel.MEDIA -> 3
        AudioChannel.PHONE -> 2
        AudioChannel.ASSISTANT -> 1
        AudioChannel.NAVIGATION -> 0
    }

    private companion object {
        const val TAG = "DiPlay-AudioFocus"
        const val FULL_VOLUME = 1f
        const val DUCKED_VOLUME = 0.2f
        const val MUTED_VOLUME = 0f
    }
}

/**
 * Observes the main screen stream by epoch: every setup and every end of a main stream is a new epoch of
 * the sink, and a picture is reported for the epoch whose decoder rendered it, once, and only while that
 * epoch is still the current one. For timing; implementations must not block.
 */
interface MainStreamObserver {
    /** A main stream was set up as [epoch]. Called on the thread that set it up, before its pictures. */
    fun onMainStreamBegin(epoch: Int)
    /** The first picture of [epoch] was released to the surface. Called on a decoder thread. */
    fun onMainFirstPicture(epoch: Int, submittedNs: Long)
}

/**
 * Android rendering backend for the CarPlay media engine. Video frames are
 * decoded with MediaCodec onto a Surface; audio streams are decoded to PCM and
 * played through AudioTrack. Each audio stream keeps its own track and usage so
 * media and navigation guidance stay independently routable. Call [close]
 * when the session tears down.
 */
class AndroidMediaSink(
    surface: Surface? = null,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val preferSoftwareHevcDecoder: Boolean = false,
    private val advancedAudioChannelMapping: Boolean = false,
    private val audioFocusEnabled: Boolean = false,
    private val mediaChannel: Int = 0,
    private val navigationChannel: Int = 0,
    geelyAudioRouting: Boolean = false,
    private val geelyNavigationAlert: Boolean = false,
    context: Context? = null,
    private val navigationStreamType: Int = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
    onScreenStreamActiveChanged: ((Int, Boolean) -> Unit)? = null,
    /**
     * Fired once per MAIN-screen readiness epoch, on a decode thread, when the CURRENT main stream
     * renders a real picture to the surface (MediaCodec.releaseOutputBuffer(render=true), excluding
     * codec-config and ALT streams). This is the honest "usable video" signal for the single-home-
     * window gate — NOT screen-stream-active and NOT decoder-submission. The sink OWNS this readiness
     * (see [mainVideoReady]); the listener is retargetable ([setMainVideoReadyListener]) so an adopting
     * Activity receives it without capturing the destroyed previous host.
     */
    onMainVideoRendered: (() -> Unit)? = null,
    private val mediaBufferMillis: Int = MediaAudioBuffer.DEFAULT_MILLIS,
    /** Enables the H53 wireless-specific AAC decoder and playback recovery behavior. */
    private val h53WirelessAacEnabled: Boolean = false,
    private val onAudioDiagnostic: (String) -> Unit = {},
    /** True while any music ("media") audio stream is running; called from media threads. */
    private val onMediaAudioChanged: (Boolean) -> Unit = {},
    /** Same immutable local options as the controller's AirPlayConfig. */
    private val performance: com.shilapi.xcertplay.compat.GeelyMediaOptions = com.shilapi.xcertplay.compat.GeelyMediaOptions(),
    /**
     * Wireless AAC feedback reports the audible position (playback head less the platform's output latency).
     * False reports the raw head as before; it exists for an on-vehicle comparison of the two.
     */
    private val audibleAudioFeedback: Boolean = true,
    /**
     * The main screen also shows the decoded picture just before the newest one of a dequeue pass while
     * the display queue is estimated empty (see [VideoOutputPacing]). False shows only the newest, as
     * before; it exists for an on-vehicle comparison of the two.
     */
    private val pacedVideoOutput: Boolean = true,
) : MediaSink {
    private val appContext = context?.applicationContext
    private val mainDisplayPeriodNs: Long = if (!pacedVideoOutput) 0L else VideoOutputPacing.periodNs(runCatching {
        @Suppress("DEPRECATION")
        (appContext?.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)?.defaultDisplay?.refreshRate
    }.getOrNull())
    private val audioManager = appContext?.systemService(AudioManager::class.java, "audio")
    private val geelyAudio = if (geelyAudioRouting) GeelyAudioCapabilities.detect() else null
    private val audioFocusCoordinator = AudioFocusCoordinator(
        appContext,
        audioFocusEnabled || geelyAudio != null,
        onAudioDiagnostic,
        separateGeelyFocus = geelyAudio != null,
    )
    private val screenStateLock = Any()
    private val activeScreenTypes = mutableSetOf<Int>()
    private val defaultSurface = surface
    @Volatile private var screenStreamActiveChanged = onScreenStreamActiveChanged
    private val mainScreenSubmittedFrames = AtomicLong()

    // Sink-owned CURRENT-main-stream reveal readiness (single-home-window gate, ADR-0014). Separate
    // from the cumulative diagnostic [mainScreenSubmittedFrames]: an epoch advances on every main
    // stream setup/end, so a replacement main stream must render its OWN picture before readiness,
    // and a stale/old-epoch decoder's late output is rejected. The listener is retargetable so an
    // adopting Activity owns it without capturing the destroyed previous host.
    private val mainReadyLock = Any()
    private var mainStreamEpoch = 0
    private var mainReadyEpoch = -1
    @Volatile private var mainVideoReadyListener = onMainVideoRendered

    /** True iff the CURRENT main-screen stream epoch has rendered a usable picture. Main-only. */
    fun mainVideoReady(): Boolean = synchronized(mainReadyLock) { mainReadyEpoch == mainStreamEpoch }

    val hasGeelyMediaFocus: Boolean get() = audioFocusCoordinator.hasGeelyMediaFocus

    /** 投屏前台监听媒体焦点恢复，回调可能来自音频线程。 */
    var onGeelyMediaFocusGained: (() -> Unit)?
        get() = audioFocusCoordinator.onGeelyMediaFocusGained
        set(value) { audioFocusCoordinator.onGeelyMediaFocusGained = value }

    /** 语音、来电和通话期间由原厂处理 OK。暂停时允许没有媒体流，便于下一次按键恢复。 */
    fun allowsWheelMediaKey(): Boolean {
        if (microphoneUplinks.isNotEmpty() || synchronized(audioModeLock) { communicationModeStream != null }) return false
        if (audioRenderers.values.any { it.format.audioType in listOf("telephony", "speechrecognition") }) return false
        return when (runCatching { audioManager?.mode }.getOrNull()) {
            AudioManager.MODE_NORMAL, 14 /* H53 MODE_CARPLAYAUDIO */ -> true
            else -> false
        }
    }

    /** Retarget the readiness listener (e.g. when a new Activity adopts a running session). */
    fun setMainVideoReadyListener(listener: (() -> Unit)?) { mainVideoReadyListener = listener }

    @Volatile private var mainStreamObserver: MainStreamObserver? = null

    /** Timing only. Belongs to the connection, not to an Activity: an adopting Activity leaves it alone. */
    fun setMainStreamObserver(observer: MainStreamObserver?) { mainStreamObserver = observer }

    /** The current main stream's epoch once it has rendered a picture, else null. Same test as [mainVideoReady]. */
    fun readyMainStreamEpoch(): Int? = synchronized(mainReadyLock) { mainStreamEpoch.takeIf { mainReadyEpoch == it } }

    private fun bumpMainStreamEpoch(): Int = synchronized(mainReadyLock) { ++mainStreamEpoch }

    /** Called from a main decoder on each real picture render, carrying the epoch current when that
     * decoder was created. Every main stream setup/end bumps the sink epoch AND drops the old decoder
     * (see [onScreenStreamActive]); a render whose epoch no longer matches the sink epoch is from a
     * superseded decoder and is rejected, so only the current stream's own render marks it ready, once. */
    private fun notifyMainPictureRendered(epoch: Int) {
        val submittedNs = synchronized(mainReadyLock) {
            if (epoch != mainStreamEpoch || mainReadyEpoch == epoch) return
            // Capture before publishing readiness. A view callback may run before the observer below.
            val now = System.nanoTime()
            mainReadyEpoch = epoch
            now
        }
        mainStreamObserver?.onMainFirstPicture(epoch, submittedNs)
        mainVideoReadyListener?.invoke()
    }
    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val videoDecoders = ConcurrentHashMap<Int, VideoDecoder>()
    private val mediaAudioTypes = mutableSetOf<AudioStreamId>()
    private val audioRenderers = ConcurrentHashMap<AudioStreamId, AudioRenderer>()
    private val microphoneUplinks = ConcurrentHashMap<AudioStreamId, MicrophoneUplink>()
    private val audioModeLock = Any()
    private var communicationModeStream: AudioStreamId? = null
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private val pendingVideoCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val videoRecoveryHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val videoDiagnosticHandlers = ConcurrentHashMap<Int, (String) -> Unit>()
    private val recoveryPending = AtomicBoolean(false)
    // Extra decoders draw the same stream on other surfaces, such as the centre card.
    private val mirrorLock = Any()
    private val mirrorSurfaces = HashMap<Pair<Int, String>, Surface>()
    private val mirrorDecoders = HashMap<Pair<Int, String>, VideoDecoder>()
    private val lastVideoConfig = ConcurrentHashMap<Int, Pair<VideoCodec, ByteArray>>()
    private val recoveryExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-video-recovery").apply { isDaemon = true }
    }

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        videoRecoveryHandlers[type] = handler
    }

    override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        videoDiagnosticHandlers[type] = handler
    }

    private fun requestVideoRecovery(type: Int) {
        if (!recoveryPending.compareAndSet(false, true)) return
        try {
            recoveryExecutor.execute {
                try { videoRecoveryHandlers[type]?.invoke() }
                catch (error: Exception) { Log.w("xcertplay-usb", "Video keyframe request failed", error) }
                finally { recoveryPending.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { recoveryPending.set(false) }
    }

    fun setSurface(type: Int, surface: Surface) {
        surfaces[type] = surface
        videoDecoders[type]?.setSurface(surface)
    }

    fun clearSurface(type: Int, surface: Surface) {
        if (surfaces.remove(type, surface)) videoDecoders[type]?.setSurface(null)
    }

    /** Cumulative picture submissions to the main Surface for this sink. */
    fun mainScreenSubmittedFrameCount(): Long = mainScreenSubmittedFrames.get()

    /**
     * Also decodes stream [type] onto [surface] with its own decoder, one per [key], which
     * starts at the next keyframe it asks for; null stops it. The stream's own surface is not affected.
     */
    fun setMirrorSurface(type: Int, key: String, surface: Surface?) {
        val id = type to key
        synchronized(mirrorLock) {
            mirrorDecoders.remove(id)?.close()
            if (surface == null) {
                mirrorSurfaces.remove(id)
                return
            }
            mirrorSurfaces[id] = surface
            if (performance.videoQueue) {
                // Initialize only this new C mirror before exposing it to receive callbacks.
                // Its empty queue can accept the already-validated CSD without a UI-side
                // budget failure, and other mirrors need no duplicate configuration jobs.
                val replacement = newVideoDecoder(type, surface, " stream=$type mirror=$key")
                lastVideoConfig[type]?.let { (codec, data) -> replacement.configure(codec, data) }
                mirrorDecoders[id] = replacement
                return
            }
        }
        lastVideoConfig[type]?.let { (codec, data) -> mirrorDecoders(type).forEach { it.configure(codec, data) } }
    }

    private fun mirrorDecoders(type: Int): List<VideoDecoder> = synchronized(mirrorLock) {
        if (mirrorSurfaces.isEmpty()) return emptyList()
        mirrorSurfaces.filterKeys { it.first == type }.map { (id, surface) ->
            mirrorDecoders.getOrPut(id) { newVideoDecoder(type, surface, " stream=$type mirror=${id.second}") }
        }
    }

    fun setScreenStreamActiveChangedListener(listener: ((Int, Boolean) -> Unit)?) {
        synchronized(screenStateLock) {
            screenStreamActiveChanged = listener
            activeScreenTypes.forEach { listener?.invoke(it, true) }
        }
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        pendingVideoCodec[type] = codec
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        val codec = pendingVideoCodec[type] ?: VideoCodec.H264
        videoDecoder(type).configure(codec, codecData)
        // Retain only accepted CSD: a rejected over-budget config must not be replayed by UI setup.
        lastVideoConfig[type] = codec to codecData
        mirrorDecoders(type).forEach { it.configure(codec, codecData) }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        videoDecoder(type).submit(naluBytes)
        mirrorDecoders(type).forEach { it.submit(naluBytes) }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, receivedNs: Long) {
        videoDecoder(type).submit(naluBytes, receivedNs)
        mirrorDecoders(type).forEach { it.submit(naluBytes, receivedNs) }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, trace: VideoFrameTrace) {
        // Preserve the B submit-time origin and give mirrors the unchanged path.
        videoDecoder(type).submit(naluBytes, trace = trace)
        mirrorDecoders(type).forEach { it.submit(naluBytes) }
    }

    override fun onVideoDiscontinuity(type: Int, reason: String) {
        videoDecoder(type).resync(reason)
        mirrorDecoders(type).forEach { it.resync(reason) }
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        // Advance the main readiness epoch on EVERY main stream setup/end (including a replacement
        // whose old stream close may not emit active=false), so the next stream must render its own
        // picture before the projection is revealed. On a setup (active=true) also drop the superseded
        // decoder so the replacement stream's fresh config rebuilds a decoder bound to the new epoch;
        // the old decoder's late output is then rejected by notifyMainPictureRendered.
        if (type == MAIN_SCREEN_STREAM_TYPE) {
            val epoch = bumpMainStreamEpoch()
            if (active) {
                videoDecoders.remove(type)?.close()
                // On the caller's thread (the session that set the stream up), before any of its pictures.
                mainStreamObserver?.onMainStreamBegin(epoch)
            }
        }
        if (!active) {
            videoRecoveryHandlers.remove(type)
            videoDiagnosticHandlers.remove(type)
            videoDecoders.remove(type)?.close()
            synchronized(mirrorLock) {
                mirrorDecoders.keys.filter { it.first == type }.forEach { mirrorDecoders.remove(it)?.close() }
            }
            lastVideoConfig.remove(type)
            pendingVideoCodec.remove(type)
        }
        synchronized(screenStateLock) {
            if (active) activeScreenTypes.add(type) else activeScreenTypes.remove(type)
            screenStreamActiveChanged?.invoke(type, active)
        }
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        audioRenderer(id, format).start()
        if (format.audioType == "media") updateMediaAudio(id, true)
    }

    override fun audioPlaybackPositionSource(id: AudioStreamId): (() -> AudioPlaybackPosition?)? =
        audioRenderers[id]?.playbackPositionSource()

    override fun onAudioFeedbackDiagnostic(message: String) = onAudioDiagnostic(message)

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        audioRenderer(id, format).submit(rtp, sample)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        audioRenderers.remove(id)?.close()
        updateMediaAudio(id, false)
    }

    private fun updateMediaAudio(id: AudioStreamId, active: Boolean) {
        val (before, after) = synchronized(mediaAudioTypes) {
            val before = mediaAudioTypes.isNotEmpty()
            if (active) mediaAudioTypes.add(id) else mediaAudioTypes.remove(id)
            before to mediaAudioTypes.isNotEmpty()
        }
        if (before != after) onMediaAudioChanged(after)
    }

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        // This callback runs on the downlink thread; microphone failures must not stop playback.
        try {
            if (config.audioType == "telephony") enterCommunicationMode(id)
            val uplink = microphoneUplinks.getOrPutCompat(id) { MicrophoneUplink(config, onAudioDiagnostic) }
            if (!uplink.start()) {
                microphoneUplinks.remove(id, uplink)
                restoreAudioMode(id)
            }
        } catch (error: Exception) {
            Log.e("xcertplay-usb", "microphone start failed stream=$id", error)
            MicrophoneCaptureStats.reportStartFailure(config, error, onAudioDiagnostic)
            onMicrophoneStopped(id)
        }
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        try {
            microphoneUplinks.remove(id)?.close()
        } finally {
            restoreAudioMode(id)
        }
    }

    private fun enterCommunicationMode(id: AudioStreamId) {
        val manager = audioManager ?: return
        synchronized(audioModeLock) {
            if (communicationModeStream != null) return
            // Select the HAL communication path before AudioRecord is created.
            savedAudioMode = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            communicationModeStream = id
            Log.i("xcertplay-usb", "audio mode $savedAudioMode -> ${manager.mode} for telephony stream=$id")
        }
    }

    private fun restoreAudioMode(id: AudioStreamId?) {
        val manager = audioManager ?: return
        synchronized(audioModeLock) {
            val active = communicationModeStream ?: return
            if (id != null && id != active) return
            communicationModeStream = null
            try {
                manager.mode = savedAudioMode
                Log.i("xcertplay-usb", "audio mode restored to ${manager.mode}")
            } catch (error: RuntimeException) {
                Log.w("xcertplay-usb", "could not restore audio mode $savedAudioMode", error)
            }
        }
    }

    fun close() {
        synchronized(screenStateLock) {
            activeScreenTypes.forEach { screenStreamActiveChanged?.invoke(it, false) }
            activeScreenTypes.clear()
            screenStreamActiveChanged = null
        }
        videoDecoders.values.forEach(VideoDecoder::close)
        videoDecoders.clear()
        synchronized(mirrorLock) {
            mirrorDecoders.values.forEach(VideoDecoder::close)
            mirrorDecoders.clear()
            mirrorSurfaces.clear()
        }
        videoRecoveryHandlers.clear()
        videoDiagnosticHandlers.clear()
        recoveryExecutor.shutdownNow()
        audioRenderers.values.forEach(AudioRenderer::close)
        audioRenderers.clear()
        val hadMedia = synchronized(mediaAudioTypes) { mediaAudioTypes.isNotEmpty().also { mediaAudioTypes.clear() } }
        if (hadMedia) onMediaAudioChanged(false)
        try {
            microphoneUplinks.values.forEach(MicrophoneUplink::close)
        } finally {
            microphoneUplinks.clear()
            restoreAudioMode(null)
        }
    }

    private fun videoDecoder(type: Int): VideoDecoder =
        videoDecoders.getOrPutCompat(type) { newVideoDecoder(type, surfaces[type] ?: defaultSurface) }

    private fun newVideoDecoder(type: Int, surface: Surface?, statsLabel: String? = null) = VideoDecoder(
        type,
        surface,
        videoWidth,
        videoHeight,
        preferSoftwareHevcDecoder,
        requestKeyFrame = { requestVideoRecovery(type) },
        report = decoderDiagnostics(type, statsLabel),
        statsLabel = statsLabel,
        performance = performance,
        traceDirectory = if (performance.stage == "B" && type == MAIN_SCREEN_STREAM_TYPE && statsLabel == null)
            appContext?.let { File(it.getExternalFilesDir(null) ?: it.filesDir, "frame-trace") } else null,
        submittedFrameCounter = mainScreenSubmittedFrames.takeIf {
            type == MAIN_SCREEN_STREAM_TYPE && statsLabel == null
        },
        onMainPictureRendered = mainRenderCallback(type, statsLabel),
        // The main screen only: the HUD and mirror outputs keep showing the newest picture of a pass.
        displayPeriodNs = if (type == MAIN_SCREEN_STREAM_TYPE && statsLabel == null) mainDisplayPeriodNs else 0L,
    )

    /** A late decoder must never tell its successor that a picture was rendered. Mirrors share the
     * stream type but do not render on the primary surface. Keep ordinary diagnostics as before. */
    private fun decoderDiagnostics(type: Int, statsLabel: String?): (String) -> Unit {
        val owner = videoDiagnosticHandlers[type]
        return { message ->
            if (message != "first frame rendered") videoDiagnosticHandlers[type]?.invoke(message)
            else if (statsLabel == null && videoDiagnosticHandlers[type] === owner) owner?.invoke(message)
        }
    }

    /** Readiness notify for the main screen stream only, bound to the sink epoch current at decoder
     * creation; a superseded decoder's late output is rejected by [notifyMainPictureRendered]. */
    private fun mainRenderCallback(type: Int, statsLabel: String?): (() -> Unit)? {
        if (type != MAIN_SCREEN_STREAM_TYPE || statsLabel != null) return null
        val epoch = synchronized(mainReadyLock) { mainStreamEpoch }
        return { notifyMainPictureRendered(epoch) }
    }

    @Synchronized
    private fun audioRenderer(id: AudioStreamId, format: AudioFormat): AudioRenderer {
        val existing = audioRenderers[id]
        if (existing?.format == format) return existing
        existing?.close()
        return AudioRenderer(
            format,
            advancedAudioChannelMapping,
            audioFocusEnabled || geelyAudio != null,
            mediaChannel,
            navigationChannel,
            audioFocusCoordinator,
            navigationStreamType,
            mediaBufferMillis,
            onAudioDiagnostic,
            geelyAudio,
            geelyNavigationAlert,
            h53WirelessAacEnabled,
        ).also {
            it.audibleFeedback = audibleAudioFeedback // before start(): the renderer has no track yet
            audioRenderers[id] = it
        }
    }
}

/** Serial MediaCodec video decoder: one worker owns configure and frame feeding. */
private class VideoDecoder(
    streamType: Int,
    surface: Surface?,
    private val width: Int,
    private val height: Int,
    private val preferSoftwareHevcDecoder: Boolean,
    private val requestKeyFrame: () -> Unit,
    private val report: (String) -> Unit,
    statsLabel: String? = null,
    private val performance: com.shilapi.xcertplay.compat.GeelyMediaOptions,
    traceDirectory: File? = null,
    private val submittedFrameCounter: AtomicLong? = null,
    private val onMainPictureRendered: (() -> Unit)? = null,
    displayPeriodNs: Long = 0L,
) : Closeable {
    // Diagnostic I/O and formatting stay off receive/decode/UI threads.
    private val traceLog = traceDirectory?.takeIf { RuntimeDiagnostics.enabled() }?.let { directory ->
        FrameTraceLog(File(directory, "frames-${android.os.Process.myPid()}-${System.nanoTime()}.csv"),
            status = { Log.i("DiPlay-FrameTrace", it) }).let { if (it.start()) it else null }
    }
    private val traceIndex = traceLog?.let { log ->
        FrameTraceIndex { stage, frame, pts, now -> log.event(stage, frame, pts, now) }
    }
    private val queue = VideoDecodeQueue(
        maxFrames = if (performance.videoQueue) 10 else 60,
        maxBytes = if (performance.videoQueue) 4 * 1024 * 1024 else 8 * 1024 * 1024,
        boundedControls = performance.videoQueue,
        onTraceDrop = { trace, reason -> traceLog?.event(reason, trace) },
    )
    private val outputGate = if (performance.videoQueue) VideoOutputGate() else null
    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    private var outputSurface: Surface? = surface
    private var lastConfig: VideoJob.Config? = null
    private var renderedFrameLogged = false
    private var submittedFrameLogged = false
    private var duplicateConfigLogged = false
    private val referenceChain = VideoReferenceChain()
    // B keeps its 60-frame queue: recovery is independent of C's receive-queue experiment.
    private val recoveryPolicy = VideoRecoveryPolicy(
        performance.stage == "B" || performance.softVideoRecovery,
        monitorProgress = performance.stage == "B",
    )
    private var lastKeyFrameRequestNs = 0L
    // The main screen keeps the historical log format; other screens are labelled.
    private val stats = VideoStats(statsLabel ?: if (streamType == MAIN_SCREEN_STREAM_TYPE) "" else " stream=$streamType")
    private val pipeline = VideoPipelineStats(report = { report(it) })
    // Output selection remains scoped to the B hardware candidate.
    private val latestDecodedOutput = performance.stage == "B"
    // Worker-owned. Off (period 0) leaves the pass showing only its newest picture.
    private val pacing = VideoOutputPacing(if (latestDecodedOutput) displayPeriodNs else 0L)
    // The predecessor the policy has just allowed. It is counted by what its release then does, because the
    // render gate below (recovery boundary, surface, shutdown) can still refuse it.
    private var allowedPredecessorPtsUs = NO_PREDECESSOR
    private val keepPredecessor: ((Long) -> Boolean)? = if (!pacing.enabled) null else { presentationTimeUs ->
        pacing.mayShowPredecessor(System.nanoTime(), presentationTimeUs).also { if (it) allowedPredecessorPtsUs = presentationTimeUs }
    }
    init { pipeline.pacePeriodMicros = pacing.periodMicros }
    // Only the carplay-video worker drains the codec; reuse its output metadata across polls.
    private val outputInfo = MediaCodec.BufferInfo()
    private val thread = Thread(::run, "carplay-video").apply { isDaemon = true; start() }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.offer(VideoJob.Config(codec, codecData))
    }

    fun submit(nalus: ByteArray, receivedNs: Long = System.nanoTime(), trace: VideoFrameTrace? = null) {
        if (!running) return
        stats.onReceived(nalus.size)
        // Both C queues use the original receive timestamp for the 250 ms stale-frame check.
        // Codec input/output waits after this check are measured separately, not a latency guarantee.
        trace?.let { traceLog?.event("enqueue", it, timeNs = receivedNs) }
        queue.offer(VideoJob.Frame(nalus, receivedNs, trace))
    }

    fun resync(reason: String) {
        queue.offer(VideoJob.Resync(reason))
    }

    fun setSurface(surface: Surface?) {
        queue.offer(VideoJob.SurfaceChanged(surface))
    }

    override fun close() {
        running = false
        outputGate?.close()
        queue.close()
        thread.interrupt()
    }

    private fun run() {
        com.shilapi.xcertplay.compat.GeelyMediaPerformance.configureVideoThread(performance.urgentVideo, report)
        try {
            while (running) {
                val job = queue.poll(5)
                try {
                    when (job) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> {
                            job.trace?.let { traceLog?.event("dequeue", it) }
                            pipeline.record(VideoPipelineStats.Stage.QUEUE_AGE, System.nanoTime() - job.receivedNs)
                            if (System.nanoTime() - job.receivedNs > MAX_FRAME_AGE_NS) {
                                job.trace?.let { traceLog?.event("stale_drop", it) }
                                val catchUp = if (performance.stage == "B" && lastConfig?.codec == VideoCodec.H264) {
                                    queue.takeFreshH264KeyFrame(System.nanoTime(), MAX_FRAME_AGE_NS)
                                } else null
                                if (catchUp == null) {
                                    queue.discardFrames()
                                    recover("video backlog exceeded 250 ms", referenceGap = true)
                                } else {
                                    catchUp.frame.trace?.let { traceLog?.event("dequeue_catchup", it) }
                                    recover("video backlog; queued IDR available, discarded=${catchUp.discarded + 1}",
                                        referenceGap = true)
                                    feed(catchUp.frame)
                                }
                            } else feed(job)
                        }
                        is VideoJob.SurfaceChanged -> changeSurface(job.surface)
                        is VideoJob.Resync -> recover(job.reason, referenceGap = true)
                        null -> Unit
                    }
                    decoder?.let(::drainOutput)
                    if (recoveryPolicy.disableIfOutputTimedOut(System.nanoTime())) {
                        recover("soft recovery keyframe produced no output within 1000 ms; disabled for this stream")
                    } else if (recoveryPolicy.consumeOutputStall(System.nanoTime())) {
                        recover("accepted at least 30 video inputs without output for 1500 ms", referenceGap = true)
                    }
                    stats.logIfDue()?.let(report)
                    pipeline.flush()
                    if (referenceChain.needsKeyFrame && lastConfig != null && outputSurface != null) requestKeyFrameIfDue()
                } catch (error: Exception) {
                    (job as? VideoJob.Frame)?.trace?.let { traceLog?.event("job_error", it) }
                    if (running) Log.e(TAG, "video decoder job failed: ${job?.javaClass?.simpleName}", error)
                    if (running) report("decoder error ${error.javaClass.simpleName}; waiting for keyframe")
                    recoveryPolicy.onDecoderFailure()
                    releaseDecoder()
                    referenceChain.reset()
                    requestKeyFrameIfDue()
                }
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } finally {
            pipeline.flush(ended = true)
            releaseDecoder()
            traceLog?.close()
        }
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            if (!duplicateConfigLogged) {
                duplicateConfigLogged = true
                Log.i(TAG, "video decoder config unchanged; keeping existing decoder")
            }
            return
        }
        lastConfig = config
        duplicateConfigLogged = false
        releaseDecoder()
        referenceChain.reset()
        val surface = outputSurface ?: return
        val codec = config.codec
        val codecData = config.codecData
        val mime = if (codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC
        val csd = if (codec == VideoCodec.H265) {
            MediaCodecSupport.hevcCodecSpecificData(codecData).takeIf { it.isNotEmpty() }
                ?.let { listOf(it) } ?: emptyList()
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            listOfNotNull(
                sps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
                pps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
            )
        }
        // Some vendor decoders (e.g. MediaTek c2.mtk.avc.decoder) reject the tuned
        // parameters with BAD_VALUE. Fall back to a minimal format, then to software.
        val attempts = listOf(
            DecoderAttempt(codecName = null, tuned = true),
            DecoderAttempt(codecName = null, tuned = false),
        ) + softwareDecoderName(mime)?.let { listOf(DecoderAttempt(it, tuned = false)) }.orEmpty()
        var next: MediaCodec? = null
        for (attempt in attempts) {
            next = tryConfigure(mime, csd, surface, attempt)
            if (next != null) break
        }
        if (next == null) {
            report("decoder configuration failed mime=$mime size=${width}x$height")
        }
        decoder = next
        renderedFrameLogged = false
        submittedFrameLogged = false
        if (next != null) {
            report("decoder=${next.name} mime=$mime size=${width}x$height")
            Log.i(
                TAG,
                "video decoder configured name=${next.name} mime=$mime size=${width}x$height",
            )
        }
    }

    private data class DecoderAttempt(val codecName: String?, val tuned: Boolean)

    private fun buildFormat(mime: String, csd: List<ByteArray>, tuned: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(mime, width, height).apply {
            if (tuned) {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            csd.forEachIndexed { index, bytes -> setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
        }

    private fun tryConfigure(
        mime: String,
        csd: List<ByteArray>,
        surface: Surface,
        attempt: DecoderAttempt,
    ): MediaCodec? {
        var candidate: MediaCodec? = null
        return try {
            val format = buildFormat(mime, csd, attempt.tuned)
            val codec = attempt.codecName?.let { MediaCodec.createByCodecName(it) } ?: createDecoder(mime)
            candidate = codec
            if (attempt.tuned && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                codec.codecInfo.getCapabilitiesForType(mime).isFeatureSupported("low-latency")) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            codec.configure(format, surface, null, 0)
            codec.start()
            codec
        } catch (error: Exception) {
            runCatching { candidate?.release() }
            Log.w(
                TAG,
                "video decoder configure failed name=${attempt.codecName ?: "default"} " +
                    "tuned=${attempt.tuned} mime=$mime size=${width}x$height",
                error,
            )
            null
        }
    }

    private fun softwareDecoderName(mime: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes
        }?.name
    }

    private fun createDecoder(mime: String): MediaCodec {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
            preferSoftwareHevcDecoder
        ) {
            val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
                !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes
            }
            if (software != null) {
                try {
                    return MediaCodec.createByCodecName(software.name)
                } catch (error: Exception) {
                    Log.w(TAG, "software HEVC decoder unavailable name=${software.name}", error)
                }
            }
        }
        return MediaCodec.createDecoderByType(mime)
    }

    private fun changeSurface(surface: Surface?) {
        if (outputSurface === surface) return
        recoveryPolicy.onDecoderChanged()
        outputSurface = surface
        if (surface == null) {
            releaseDecoder()
            Log.i(TAG, "video decoder detached from surface")
            return
        }
        val codec = decoder
        if (codec != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                codec.setOutputSurface(surface)
                Log.i(TAG, "video decoder output surface updated")
                return
            } catch (error: Exception) {
                Log.w(TAG, "video decoder output surface update failed; reconfiguring", error)
            }
        }
        releaseDecoder()
        lastConfig?.let(::configureDecoder)
    }

    private fun feed(frame: VideoJob.Frame) {
        val nalus = frame.nalus
        val annexB = MediaCodecSupport.toAnnexB(nalus)
        val config = lastConfig ?: run { traceDrop(frame, "no_config"); return }
        if (outputSurface == null) { traceDrop(frame, "no_surface"); return }
        if (annexB.isEmpty()) { traceDrop(frame, "invalid_frame"); recover("invalid video access unit"); return }
        if (!referenceChain.accepts(annexB, config.codec)) {
            traceDrop(frame, "waiting_keyframe")
            if (recoveryPolicy.reportKeyFrameWaitIfDue(System.nanoTime())) {
                report("recovery wait=keyframe-input; dependent frames continue for 5000 ms; codec failure unproven")
            }
            requestKeyFrameIfDue()
            return
        }
        if (decoder == null) configureDecoder(config)
        val codec = decoder ?: run { traceDrop(frame, "no_decoder"); return }
        if (!submittedFrameLogged) {
            submittedFrameLogged = true
            Log.i(
                TAG,
                "video decoder first input avcc=${nalus.size} annexB=${annexB.size} " +
                    "head=${annexB.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }}",
            )
        }
        val inputWaitStarted = System.nanoTime()
        frame.trace?.let { traceLog?.event("input_wait", it, timeNs = inputWaitStarted) }
        val index = VideoInputPump.acquire(
            running = { running }, drain = { drainOutput(codec) },
            // Keep output service opportunities frequent on B without a zero-timeout busy loop.
            dequeue = { codec.dequeueInputBuffer(if (performance.stage == "B") 1_000L else INPUT_TIMEOUT_US) },
        )
        // Includes output draining while input is unavailable; OUTPUT_* timings expose that work.
        pipeline.record(VideoPipelineStats.Stage.INPUT_WAIT, System.nanoTime() - inputWaitStarted)
        if (index < 0) { traceDrop(frame, "input_stalled"); recover("video decoder input stalled"); return }
        val copyStarted = System.nanoTime()
        frame.trace?.let { traceLog?.event("input_ready", it, timeNs = copyStarted) }
        val input = checkNotNull(inputBufferAt(codec, index)) { "Decoder input buffer unavailable" }
        input.clear()
        if (annexB.size <= input.remaining()) {
            input.put(annexB)
            val queuedNs = System.nanoTime()
            pipeline.record(VideoPipelineStats.Stage.INPUT_COPY, queuedNs - copyStarted)
            val presentationTimeUs = queuedNs / 1000
            frame.trace?.let { traceLog?.event("input_copy_done", it, presentationTimeUs, queuedNs) }
            codec.queueInputBuffer(index, 0, annexB.size, presentationTimeUs, 0)
            val inputQueuedNs = System.nanoTime()
            frame.trace?.let { traceIndex?.input(presentationTimeUs, it, inputQueuedNs) }
            pipeline.input(presentationTimeUs, frame.receivedNs)
            recoveryPolicy.onInputQueued(queuedNs)
            pipeline.record(VideoPipelineStats.Stage.INPUT_SUBMIT, System.nanoTime() - queuedNs)
            if (referenceChain.needsKeyFrame) {
                recoveryPolicy.onKeyFrameQueued(presentationTimeUs, queuedNs)
            }
            referenceChain.onQueued()
            if (submittedFrameCounter != null && config.codec == VideoCodec.H264 && RuntimeDiagnostics.enabled()) {
                LimitFrameSampler.offer(frame, annexB, config.codecData, width, height)
            }
        } else {
            traceDrop(frame, "codec_capacity")
            recover("video frame exceeded codec input capacity")
            return
        }
        drainOutput(codec)
    }

    private fun traceDrop(frame: VideoJob.Frame, reason: String) {
        frame.trace?.let { traceLog?.event(reason, it) }
    }

    private fun recover(reason: String, referenceGap: Boolean = false) {
        val action = recoveryPolicy.begin(referenceGap, decoder != null)
        if (action == VideoRecoveryPolicy.Action.ALREADY_WAITING) {
            referenceChain.reset()
            requestKeyFrameIfDue()
            return
        }
        Log.w(TAG, "Video recovery: $reason; waiting for keyframe")
        stats.onRecovery()
        report("recovery: $reason; waiting for keyframe")
        if (action == VideoRecoveryPolicy.Action.KEEP_DECODER) {
            report("recovery strategy=keep-decoder; suppressing old output until a new keyframe")
        } else {
            // Recreate with codec-specific data: flush can discard CSD before the first output.
            releaseDecoder()
        }
        referenceChain.reset()
        requestKeyFrameIfDue()
    }

    private fun requestKeyFrameIfDue() {
        val now = System.nanoTime()
        if (lastKeyFrameRequestNs != 0L && now - lastKeyFrameRequestNs < 1_000_000_000L) return
        lastKeyFrameRequestNs = now
        requestKeyFrame()
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = outputInfo
        val batch = if (latestDecodedOutput) VideoOutputBatch(keepPredecessor) { index, pts, flags, bytes, render ->
            releaseVideoOutput(codec, index, pts, flags, render, bytes)
        } else null
        var outputs = 0
        var completed = false
        try {
            while (running) {
                val pollStarted = System.nanoTime()
                val index = codec.dequeueOutputBuffer(info, 0)
                val outputAtNs = System.nanoTime()
                pipeline.record(VideoPipelineStats.Stage.OUTPUT_POLL, outputAtNs - pollStarted)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        completed = true
                        return
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> logOutputFormat(codec.outputFormat)
                    index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    index >= 0 -> {
                        val configuration = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (!configuration && !(ended && info.size == 0)) {
                            traceIndex?.output(info.presentationTimeUs, outputAtNs)
                            pipeline.record(VideoPipelineStats.Stage.CODEC_AGE,
                                outputAtNs - info.presentationTimeUs * 1000)
                        }
                        if (batch == null) {
                            releaseVideoOutput(codec, index, info.presentationTimeUs, info.flags, true, info.size)
                        } else if (configuration || (ended && info.size == 0)) {
                            // Empty EOS/configuration buffers must not replace the last real picture.
                            releaseVideoOutput(codec, index, info.presentationTimeUs, info.flags, false, info.size)
                        } else if (batch.offer(index, info.presentationTimeUs, info.flags, info.size)) {
                            pipeline.superseded()
                        }
                        outputs++
                        // Bound a burst so a continuously productive decoder cannot postpone display
                        // indefinitely. No timed dequeue or extra sleep is introduced to collect a batch.
                        if (ended || (batch != null && outputs >= 8)) {
                            completed = true
                            return
                        }
                    }
                    else -> {
                        completed = true
                        return
                    }
                }
            }
        } finally {
            if (batch?.finish(completed && running) == true) pipeline.superseded()
        }
    }

    private fun releaseVideoOutput(
        codec: MediaCodec,
        index: Int,
        presentationTimeUs: Long,
        flags: Int,
        requested: Boolean,
        bytes: Int,
    ) {
        val requestRender = requested && running && outputSurface != null && recoveryPolicy.canRender(presentationTimeUs)
        // Cleared before the codec call: a release that throws is counted as nothing.
        val allowedPredecessor = requested && presentationTimeUs == allowedPredecessorPtsUs
        if (allowedPredecessor) allowedPredecessorPtsUs = NO_PREDECESSOR
        val started = System.nanoTime()
        val render = outputGate?.release(requestRender) { codec.releaseOutputBuffer(index, it) }
            ?: requestRender.also { codec.releaseOutputBuffer(index, it) }
        val submittedNs = System.nanoTime()
        pipeline.record(VideoPipelineStats.Stage.OUTPUT_RELEASE, submittedNs - started)
        val picture = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
            !(flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && bytes == 0)
        if (picture) {
            // Cumulative diagnostic (unchanged) + per-epoch main readiness notify. Inside `if (picture)`
            // so a codec-config output cannot mark readiness; the sink gates to once per epoch.
            if (render) {
                submittedFrameCounter?.incrementAndGet()
                onMainPictureRendered?.invoke()
            }
            traceIndex?.release(presentationTimeUs, render, submittedNs,
                if (requested) "output_rejected" else "not_requested")
            pipeline.output(render)
            // Shown ahead of the newest picture, or returned unrendered behind it after all.
            if (allowedPredecessor) { if (render) pipeline.paced() else pipeline.superseded() }
            pipeline.released(presentationTimeUs, render, submittedNs)
        }
        if (render) {
            if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) recoveryPolicy.onRendered()
            stats.onRendered()
            pacing.onRendered(submittedNs)
        }
        if (render && !renderedFrameLogged) {
            renderedFrameLogged = true
            report("first frame rendered")
            Log.i(TAG, "video decoder rendered first frame bytes=$bytes")
        }
    }

    private fun logOutputFormat(format: MediaFormat) {
        report("output format requested=${width}x${height} " +
            "coded=${format.intOrNull(MediaFormat.KEY_WIDTH)}x${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
            "crop=${format.intOrNull("crop-left")},${format.intOrNull("crop-top")}," +
            "${format.intOrNull("crop-right")},${format.intOrNull("crop-bottom")} " +
            "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
            "color=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)}/${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)}/${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}")
        Log.i(
            TAG,
            "video decoder output format " +
                "size=${format.intOrNull(MediaFormat.KEY_WIDTH)}x" +
                "${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
                "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} " +
                "slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
                "standard=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)} " +
                "range=${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)} " +
                "transfer=${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}",
        )
    }

    @Synchronized
    private fun releaseDecoder() {
        recoveryPolicy.onDecoderChanged()
        pipeline.decoderChanged()
        traceIndex?.reset(System.nanoTime())
        val codec = decoder
        decoder = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MAX_INPUT_SIZE = 8 * 1024 * 1024
        const val INPUT_TIMEOUT_US = 10_000L
        const val MAX_FRAME_AGE_NS = 250_000_000L
        const val NO_PREDECESSOR = Long.MIN_VALUE
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}

private fun MediaFormat.intOrNull(key: String): Int? =
    if (!containsKey(key)) {
        null
    } else {
        try {
            getInteger(key)
        } catch (_: Exception) {
            null
        }
    }

internal fun usesH53WirelessAac(enabled: Boolean, format: AudioFormat): Boolean =
    enabled && format.codec == AudioCodecKind.AAC_LC && format.payloadType == 102 &&
        format.audioType == "media" && format.channels == 2 && format.sampleRate in listOf(44_100, 48_000)

/** Decodes AAC-LC/Opus to PCM and plays it, or plays wired LPCM directly. */
private class AudioRenderer(
    val format: AudioFormat,
    private val advancedAudioChannelMapping: Boolean,
    private val audioFocusEnabled: Boolean,
    private val mediaChannel: Int,
    private val navigationChannel: Int,
    private val audioFocusCoordinator: AudioFocusCoordinator,
    private val navigationStreamType: Int,
    private val mediaBufferMillis: Int,
    private val report: (String) -> Unit,
    private val geelyAudio: GeelyAudioCapabilities?,
    private val geelyNavigationAlert: Boolean,
    h53WirelessAacEnabled: Boolean,
) : Closeable {
    private data class AudioPacket(val rtp: ByteArray, val sample: Int, val receivedNs: Long = 0L)

    // AudioAttributes is API 21; an Any field keeps the Android 4.3 verifier away from it.
    private var trackAttributes: Any? = null
    private var legacyTrackStreamType = AudioManager.STREAM_MUSIC
    private var mappedChannel: AudioChannel? = null
    private val queue = LinkedBlockingQueue<AudioPacket>(MAX_QUEUED_PACKETS)
    private val h53WirelessAac = usesH53WirelessAac(h53WirelessAacEnabled, format)
    private val playbackClock = if (h53WirelessAac) PlaybackHeadRtpClock(format.sampleRate) else null
    /** The monotonic time the playback clock is told; replaceable so a test can hold it still. */
    @Volatile internal var monotonicNanos: () -> Long = System::nanoTime
    /** False reports the raw playback head to the phone (the earlier behaviour); set before [start]. */
    @Volatile var audibleFeedback = true
    // Written under the playback clock's lock (track creation, feedback reads); read by the PCM writer.
    @Volatile private var outputLatency = OutputPathLatency.OFF
    // Only the audio worker uses this storage; writePcm completes before the next packet.
    private val aacDiagnostics = if (h53WirelessAac && RuntimeDiagnostics.enabled()) {
        AacDecodeDiagnostics(inspectSamples = false)
    } else null
    // Same renderer-thread lifetime as the codec; USB keeps its existing drain path.
    private var wirelessCodecOutputInfo: MediaCodec.BufferInfo? = null
    private val pcmScratch = PcmScratchBuffer()
    @Volatile private var running = true
    @Volatile private var started = false
    private var codec: MediaCodec? = null
    private var softwareOpus: LegacyOpusDecoder? = null
    @Volatile private var track: AudioTrack? = null
    private var pcm = ByteArray(64 * 1024)
    private var playbackStarted = false
    private var prebufferBytes = 0
    private var startThresholdBytes = 0
    private var aacStartup: H53AacStartup? = null
    private var startupPrefixFrames = 0
    private var initialTrackFrames = -1
    private var fadeApplied = false
    private var droppedPacketsLogged = false
    private var firstAacPayloadLogged = false
    private var firstOpusShortPacketLogged = false
    private var firstInputQueuedLogged = false
    private var inputQueued = 0
    private var inputDropped = 0
    private var outputBuffers = 0
    private var firstPcmLogged = false
    private val packetsReceived = AtomicInteger()
    private val packetsDropped = AtomicInteger()
    private val lastArrivalNs = AtomicLong()
    private val maxArrivalGapMs = AtomicLong()
    private val frameBytes = if (format.channels >= 2) 4 else 2
    private var totalWrittenFrames = 0L
    private var writtenFramesThisWindow = 0L
    private var writeErrorsThisWindow = 0
    private var lastWriteErrorCode: Int? = null
    private var zeroWritesThisWindow = 0
    private var partialWritesThisWindow = 0
    private var lastPlaybackHeadFrames: Long? = null
    private var maxWriteMs = 0L
    private var statsWindowStartNs = 0L
    private var statsLastUnderruns = 0
    private var bytesPerSecond = 0
    private val bufferProgress = AudioBufferProgress(if (format.channels >= 2) 4 else 2)
    private var underrunsAtPlaybackStart = 0
    private var lastPcmWriteNs = 0L
    private var rebufferCount = 0
    private var rebufferStartedNs: Long? = null
    private val thread = Thread(::run, "carplay-audio").apply { isDaemon = true }

    fun start() {
        if (started) return
        started = true
        thread.start()
    }

    fun playbackPositionSource(): (() -> AudioPlaybackPosition?)? {
        val clock = playbackClock ?: return null
        return {
            synchronized(clock) {
                // Track release detaches under the same lock. Writes do not hold this lock.
                var sampledAtNs = 0L
                track?.let {
                    // Re-read with every feedback (about every two seconds): the output can be rerouted.
                    outputLatency = outputPathLatency(it)
                    val head = it.playbackHeadPosition
                    sampledAtNs = monotonicNanos()
                    clock.advance(head, outputLatency.frames, sampledAtNs)
                } ?: run { sampledAtNs = monotonicNanos() }
                val latency = outputLatency
                clock.rtpSample()?.let {
                    AudioPlaybackPosition(it, clock.playedFrames, sampledAtNs, aacDiagnostics?.streamId,
                        latency.frames, latency.note)
                }
            }
        }
    }

    /** Once per new track, before any PCM is written to it: the platform's figure for the path below it. */
    private fun measureOutputPath(built: AudioTrack) {
        val clock = playbackClock ?: return
        synchronized(clock) { outputLatency = outputPathLatency(built) }
    }

    /** The frame count of the native track behind [track] as it is now. */
    private fun trackFrames(track: AudioTrack): Int =
        PortableAudio.bufferSizeInFrames(track).takeIf { it > 0 } ?: PortableAudio.legacyBufferCapacityFrames(track)

    /**
     * The platform's total and the track's frame count have to describe the same native track. The platform
     * can rebuild that track under the same AudioTrack object with a larger buffer and a correspondingly
     * larger total, so the frame count is read again with every total, and on both sides of it.
     */
    private fun outputPathLatency(track: AudioTrack): OutputPathLatency {
        if (!audibleFeedback) return OutputPathLatency.OFF
        repeat(2) {
            val frames = trackFrames(track)
            val total = PortableAudio.reportedLatencyMillis(track)
            if (trackFrames(track) == frames) return OutputPathLatency.of(total, frames, format.sampleRate)
        }
        return OutputPathLatency(0, "buffer_changing")
    }

    fun submit(rtp: ByteArray, sample: Int) {
        if (started) {
            if (RuntimeDiagnostics.enabled()) packetsReceived.incrementAndGet()
            val now = System.nanoTime()
            val previous = lastArrivalNs.getAndSet(now)
            if (RuntimeDiagnostics.enabled() && previous != 0L) {
                // AtomicLong.accumulateAndGet is API 24; use compareAndSet on older Android.
                val gap = (now - previous) / 1_000_000L
                var current = maxArrivalGapMs.get()
                while (gap > current && !maxArrivalGapMs.compareAndSet(current, gap)) {
                    current = maxArrivalGapMs.get()
                }
            }
        }
        if (!started || !queue.offer(AudioPacket(rtp, sample,
                if (h53WirelessAac) System.nanoTime() else 0L))) {
            if (started) packetsDropped.incrementAndGet()
            if (started && !droppedPacketsLogged) {
                droppedPacketsLogged = true
                Log.w(TAG, "audio queue full; dropping newest packets to bound latency")
                report("Audio: queue full audioType=${format.audioType}")
            }
        }
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun run() {
        try {
            when (format.codec) {
                AudioCodecKind.AAC_LC -> configureCodec(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> {
                    if (Build.VERSION.SDK_INT < 21) {
                        softwareOpus = LegacyOpusDecoder(format.sampleRate, format.channels, report)
                        report("Audio: software Opus initialized sdk=${Build.VERSION.SDK_INT} " +
                            "rate=${format.sampleRate} channels=${format.channels}")
                    } else {
                        configureCodec(MediaFormat.MIMETYPE_AUDIO_OPUS)
                    }
                }
                AudioCodecKind.LPCM -> Unit
            }
            createTrack()
            requestAudioFocus()
            while (running) {
                // Decode available packets immediately. The PCM track owns the startup buffer.
                queue.poll(AUDIO_POLL_MILLIS, TimeUnit.MILLISECONDS)?.let(::handle)
                // Output becomes ready asynchronously, including after the last packet of a burst.
                // Waiting for the next UDP packet can strand decoded sound for hundreds of ms.
                codec?.let(::drainCodec)
                maintainPlaybackBuffer()
                logStatsIfDue()
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } catch (error: Exception) {
            if (running) {
                reportAac { "event=renderer_failed phase=${aacDiagnostics?.phase} " +
                    "error=${error.javaClass.simpleName} message=${error.message}" }
                Log.e(TAG, "audio renderer worker failed", error)
                report("Audio: renderer failed audioType=${format.audioType} error=${error.javaClass.simpleName}")
            }
        } finally {
            runCatching { logStatsIfDue(force = true) }
            release()
        }
    }

    private fun configureCodec(mime: String) {
        aacDiagnostics?.phase = "configure"
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(opusCodecDelay()))
                setByteBuffer("csd-2", ByteBuffer.wrap(opusSeekPreRoll()))
            }
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            Log.i(
                TAG,
                "audio AAC config rate=${format.sampleRate} channels=${format.channels} " +
                    "csd0=${aacAudioSpecificConfig().toHexString()}",
            )
        }
        codec = try {
            MediaCodec.createDecoderByType(mime).also {
                it.configure(mediaFormat, null, null, 0)
                it.start()
                Log.i(TAG, "audio decoder configured mime=$mime name=${it.name}")
                reportAac { "event=configured decoder=${it.name} mime=$mime " +
                    "rate=${format.sampleRate} channels=${format.channels} adts=true " +
                    "csd0=${aacAudioSpecificConfig().toHexString()} " +
                    "inputPacking=direct-adts outputOwnership=release-before-write outputInfo=reused" }
            }
        } catch (error: Exception) {
            Log.e(TAG, "audio decoder configuration failed mime=$mime", error)
            reportAac { "event=configure_failed error=${error.javaClass.simpleName} message=${error.message}" }
            null
        }
    }

    private fun createTrack() {
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val channelMask = if (format.channels >= 2) AndroidAudioFormat.CHANNEL_OUT_STEREO
        else AndroidAudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioTrack buffer size unavailable rate=${format.sampleRate} channels=${format.channels}")
            return
        }
        val selection = mappedSelection()
        mappedChannel = selection.channel
        val streamOverride = channelOverride(selection.channel, format.audioType)
        val plan = MediaAudioBuffer.plan(selection.channel == AudioChannel.MEDIA,
            format.sampleRate, format.channels, minBuffer, mediaBufferMillis, h53WirelessAac = h53WirelessAac)
        bytesPerSecond = format.sampleRate * frameBytes
        legacyTrackStreamType = AudioStreamRouting.legacyStreamType(selection.channel, streamOverride)
        trackAttributes = if (modernAudioSupported) {
            ModernAudio.attributes(usageFor(selection.channel), contentTypeFor(selection.contentType), streamOverride)
        } else {
            null
        }
        val built: AudioTrack
        var routeLabel: String
        if (!modernAudioSupported) {
            // API 18 only supports the legacy stream-type AudioTrack constructor.
            @Suppress("DEPRECATION")
            fun legacyTrack() = AudioTrack(legacyTrackStreamType, format.sampleRate, channelMask,
                encoding, plan.trackBufferBytes, AudioTrack.MODE_STREAM)
            built = if (geelyAudio == null) legacyTrack() else LegacyAudioFallback.build(
                createLegacy = { legacyTrack() },
                isInitialized = { it.state == AudioTrack.STATE_INITIALIZED },
                release = { it.release() },
                createFallback = {
                    report("Audio: H52 stream=$legacyTrackStreamType unavailable; falling back to MUSIC=3")
                    legacyTrackStreamType = AudioManager.STREAM_MUSIC
                    legacyTrack()
                },
            )
            routeLabel = "streamType=$legacyTrackStreamType(legacy)"
        } else if (streamOverride == null) {
            routeLabel = "usage"
            built = buildUsageTrack(selection, encoding, channelMask, plan.trackBufferBytes)
        } else {
            val streamType = streamOverride
            routeLabel = "streamType=$streamType"
            built = LegacyAudioFallback.build(
                createLegacy = {
                    @Suppress("DEPRECATION")
                    AudioTrack(streamType, format.sampleRate, channelMask, encoding,
                        plan.trackBufferBytes, AudioTrack.MODE_STREAM)
                },
                isInitialized = { it.state == AudioTrack.STATE_INITIALIZED },
                release = { it.release() },
                createFallback = {
                    routeLabel = "streamType=$streamType(fallback=usage)"
                    Log.w(TAG, "streamType=$streamType rejected by this ROM; falling back to usage-based track")
                    buildUsageTrack(selection, encoding, channelMask, plan.trackBufferBytes)
                },
            )
        }
        track = built
        val measuredFrames = if (h53WirelessAac) trackFrames(built) else -1
        initialTrackFrames = measuredFrames
        measureOutputPath(built)
        val capacityBytes = (measuredFrames.takeIf { it > 0 && it <= Int.MAX_VALUE / frameBytes }?.times(frameBytes)
            ?: PortableAudio.bufferSizeInFrames(built).takeIf { it > 0 }?.times(frameBytes)
            ?: PortableAudio.bufferSizeBytes(built)).coerceAtLeast(minBuffer)
        startThresholdBytes = MediaAudioBuffer.startBytesFor(plan.startBytes, capacityBytes, PREBUFFER_WRITE_CHUNK_BYTES)
        if (h53WirelessAac) {
            aacStartup = H53AacStartup.create(h53WirelessAac, Build.VERSION.SDK_INT,
                mappedChannel == AudioChannel.MEDIA, format.sampleRate, mediaBufferMillis,
                measuredFrames, startThresholdBytes)
        }
        reportAac { "event=track_plan configuredMs=$mediaBufferMillis " +
            "minMs=${minBuffer * 1000L / bytesPerSecond} capacityMs=${capacityBytes * 1000L / bytesPerSecond} " +
            "startMs=${startThresholdBytes * 1000L / bytesPerSecond} " +
            "requestedCapacityMs=${plan.trackBufferBytes * 1000L / bytesPerSecond} " +
            "requestedTrackBytes=${plan.trackBufferBytes} measuredTrackFrames=$measuredFrames " +
            "capacityKnown=${measuredFrames > 0} thresholdBytes=$startThresholdBytes rate=${format.sampleRate} " +
            "gapPrime=${aacStartup != null} " +
            "outputLatencyFrames=${outputLatency.frames} outputLatency=${outputLatency.note}" }
        if (h53WirelessAac) {
            report("Audio: wireless PCM buffer requestedTrackBytes=${plan.trackBufferBytes} " +
                "measuredTrackFrames=$measuredFrames capacityKnown=${measuredFrames > 0} " +
                "capacityFallbackBytes=${if (measuredFrames > 0) 0 else capacityBytes} " +
                "headOnlyRecovery=true")
        }
        report("Audio: ready audioType=${format.audioType} codec=${format.codec} " +
            "rate=${format.sampleRate} channels=${format.channels} " +
            "route=$routeLabel " +
            "bufferMs=${capacityBytes * 1000L / bytesPerSecond} startMs=${startThresholdBytes * 1000L / bytesPerSecond}")
        Log.i(
            TAG,
            "audio track prepared type=${format.payloadType} audioType=${format.audioType} " +
                "codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "route=$routeLabel " +
                "buffer=${capacityBytes * 1000L / bytesPerSecond}ms start=${startThresholdBytes * 1000L / bytesPerSecond}",
        )
        Log.i(
            TAG,
            "audio route type=${format.payloadType} audioType=${format.audioType} " +
                "mode=${if (advancedAudioChannelMapping) AudioChannelMappingMode.AUTOMOTIVE_BUS else AudioChannelMappingMode.MOBILE_COMPATIBLE} " +
                "channel=${selection.channel} usage=${usageFor(selection.channel)} " +
                "contentType=${contentTypeFor(selection.contentType)} " +
                "streamOverride=$streamOverride " +
                "focus=${if (audioFocusEnabled || geelyAudio != null) "on" else "off"}",
        )
    }

    /** Null selects usage routing; a stream number, including 0, is an explicit legacy route. */
    private fun channelOverride(channel: AudioChannel, audioType: String): Int? = AudioStreamRouting.override(
        channel = channel,
        audioType = audioType,
        geelyAudio = geelyAudio,
        separateGeelyAlerts = geelyNavigationAlert,
        mediaChannel = mediaChannel,
        navigationChannel = navigationChannel,
    )

    @RequiresApi(Build.VERSION_CODES.M)
    private fun audioAttributesFor(
        selection: AudioChannelSelection,
        streamOverride: Int?,
    ): Any = ModernAudio.attributes(usageFor(selection.channel), contentTypeFor(selection.contentType), streamOverride)

    private fun mappedSelection(): AudioChannelSelection {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
        )
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun buildUsageTrack(
        selection: AudioChannelSelection,
        encoding: Int,
        channelMask: Int,
        bufferBytes: Int,
    ): AudioTrack = ModernAudio.usageTrack(
        attributes = audioAttributesFor(selection, null),
        encoding = encoding,
        sampleRate = format.sampleRate,
        channelMask = channelMask,
        bufferBytes = bufferBytes,
    )

    /**
     * Shares a sink-level focus request across all active non-navigation renderers.
     * Navigation guidance intentionally takes no focus: it overlays media without ducking it.
     */
    private fun requestAudioFocus() {
        val channel = mappedChannel ?: return
        if (channel == AudioChannel.NAVIGATION && geelyAudio == null) {
            Log.i(TAG, "audio focus skipped channel=NAVIGATION; overlays without ducking")
            return
        }
        val currentTrack = track ?: return
        val attributes = trackAttributes
        if (attributes == null && !modernAudioSupported) {
            audioFocusCoordinator.acquireLegacy(currentTrack, channel, legacyTrackStreamType)
        } else {
            audioFocusCoordinator.acquire(currentTrack, channel, attributes, legacyTrackStreamType)
        }
    }

    private fun abandonAudioFocus() {
        track?.let(audioFocusCoordinator::release)
    }

    private fun streamType(): Int {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
            navigationStreamType = navigationStreamType,
        ).streamType
    }

    private fun aacAudioSpecificConfig(): ByteArray {
        val frequencyIndex = MediaCodecSupport.aacFrequencyIndex(format.sampleRate)
        val value = (AAC_OBJECT_TYPE_LC shl 11) or
            (frequencyIndex shl 7) or
            (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private fun usageFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> 1 // USAGE_MEDIA
        AudioChannel.PHONE -> 2 // USAGE_VOICE_COMMUNICATION
        AudioChannel.ASSISTANT -> 16 // USAGE_ASSISTANT
        AudioChannel.NAVIGATION -> 12 // USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    }

    private fun contentTypeFor(contentType: AudioContentType): Int = when (contentType) {
        AudioContentType.MUSIC -> 2 // CONTENT_TYPE_MUSIC
        AudioContentType.SPEECH -> 1 // CONTENT_TYPE_SPEECH
    }

    /** Minimal OpusHead CSD for the mono 48 kHz stream CarPlay negotiates. */
    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = format.sampleRate.toByte()
        head[13] = (format.sampleRate ushr 8).toByte()
        head[14] = (format.sampleRate ushr 16).toByte()
        head[15] = (format.sampleRate ushr 24).toByte()
        return head
    }

    private fun opusCodecDelay(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_CODEC_DELAY_NANOS)
            .array()

    private fun opusSeekPreRoll(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_SEEK_PRE_ROLL_NANOS)
            .array()

    private fun handle(packet: AudioPacket) {
        val rtp = packet.rtp
        val timestampUs = sampleTimestampUs(packet.sample)
        when (format.codec) {
            AudioCodecKind.LPCM -> writePcm(pcmScratch.copySwapped(rtp, 12), length = rtp.size - 12)
            AudioCodecKind.AAC_LC -> {
                if (h53WirelessAac) {
                    val length = rtp.size - 12
                    aacStartup?.received(packet.receivedNs)
                    aacDiagnostics?.accessUnit(length.coerceAtLeast(0), packet.receivedNs)
                    if (length > 0) {
                        if (RuntimeDiagnostics.enabled() && (!firstAacPayloadLogged)) {
                            firstAacPayloadLogged = true
                            Log.i(TAG, "audio AAC access unit bytes=$length " +
                                "head=${rtp.copyOfRange(12, 12 + minOf(length, 16)).toHexString()}")
                        }
                        feedCodec(rtp, timestampUs, offset = 12, length = length, wrapAdts = true)
                    }
                    return
                }
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                aacDiagnostics?.accessUnit(accessUnit.size, packet.receivedNs)
                if (accessUnit.isNotEmpty()) {
                    if (RuntimeDiagnostics.enabled() && (!firstAacPayloadLogged)) {
                        firstAacPayloadLogged = true
                        Log.i(
                            TAG,
                            "audio AAC access unit bytes=${accessUnit.size} " +
                                "head=${accessUnit.copyOf(minOf(accessUnit.size, 16)).toHexString()}",
                        )
                    }
                    feedCodec(
                        MediaCodecSupport.adtsFrame(accessUnit, format.sampleRate, format.channels),
                        timestampUs,
                    )
                }
            }
            AudioCodecKind.OPUS -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                val software = softwareOpus
                if (software != null) {
                    // Valid Opus DTX/short packets must reach the decoder, including 1..3 bytes.
                    val bytes = software.decode(accessUnit)
                    if (bytes > 0) {
                        outputBuffers++
                        writePcm(software.pcm, 0, bytes)
                    } else if (accessUnit.isNotEmpty()) {
                        inputDropped++
                    }
                    return
                }
                if (accessUnit.size < MIN_OPUS_PACKET_BYTES) {
                    if (RuntimeDiagnostics.enabled() && (!firstOpusShortPacketLogged)) {
                        firstOpusShortPacketLogged = true
                        Log.i(
                            TAG,
                            "audio Opus skipping short packet bytes=${accessUnit.size} " +
                                "head=${accessUnit.toHexString()}",
                        )
                    }
                    return
                }
                feedCodec(accessUnit, timestampUs)
            }
        }
    }

    private fun sampleTimestampUs(sample: Int): Long =
        (sample.toLong() and 0xffff_ffffL) * 1_000_000L / format.sampleRate

    private fun feedCodec(
        payload: ByteArray,
        presentationTimeUs: Long,
        offset: Int = 0,
        length: Int = payload.size,
        wrapAdts: Boolean = false,
    ) {
        val codec = codec ?: run {
            aacDiagnostics?.noCodec()
            return
        }
        aacDiagnostics?.phase = "dequeue_input"
        val waitStarted = if (aacDiagnostics != null) System.nanoTime() else 0L
        var index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        aacDiagnostics?.inputDequeued(index, System.nanoTime() - waitStarted)
        if (index < 0 && h53WirelessAac) {
            // A ready output can pin an input slot. Return it and retry this unit once,
            // without a second blocking wait or reordering the following access units.
            drainCodec(codec)
            if (!running) return
            aacDiagnostics?.phase = "dequeue_input"
            index = codec.dequeueInputBuffer(0)
        }
        if (index < 0) {
            inputDropped++
            if (inputDropped == 1) {
                Log.w(
                    TAG,
                    "audio decoder input unavailable codec=${format.codec} " +
                        "queued=$inputQueued dropped=$inputDropped",
                )
            }
            return
        }
        val input = inputBufferAt(codec, index) ?: run {
            aacDiagnostics?.inputMissing()
            return
        }
        input.clear()
        val queuedBytes = if (wrapAdts) {
            MediaCodecSupport.writeAdtsFrame(input, payload, offset, length, format.sampleRate, format.channels)
        } else if (payload.size <= input.remaining()) {
            input.put(payload)
            payload.size
        } else 0
        if (queuedBytes > 0 || (!wrapAdts && payload.isEmpty())) {
            aacDiagnostics?.phase = "queue_input"
            val queueStarted = if (aacDiagnostics != null) System.nanoTime() else 0L
            // Copy the first encoded header before queueInputBuffer transfers ownership.
            val firstHead = if (RuntimeDiagnostics.enabled() && !firstInputQueuedLogged && wrapAdts) {
                ByteArray(minOf(queuedBytes, 16)) { input.get(it) }.toHexString()
            } else null
            codec.queueInputBuffer(index, 0, queuedBytes, presentationTimeUs, 0)
            aacDiagnostics?.queued(presentationTimeUs, System.nanoTime() - queueStarted)
            inputQueued++
            if (RuntimeDiagnostics.enabled() && (!firstInputQueuedLogged)) {
                firstInputQueuedLogged = true
                Log.i(
                    TAG,
                    "audio decoder first input codec=${format.codec} bytes=$queuedBytes " +
                        "head=${firstHead ?: payload.copyOf(minOf(payload.size, 16)).toHexString()}",
                )
            }
        } else {
            aacDiagnostics?.oversize()
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            inputDropped++
        }
        // The worker drains immediately after handle(), including after a burst ends. A second
        // empty native poll per unit is redundant on the H53 wireless path.
        if (!h53WirelessAac) drainCodec(codec)
    }

    private fun drainCodec(codec: MediaCodec) {
        val info = if (h53WirelessAac) {
            wirelessCodecOutputInfo ?: MediaCodec.BufferInfo().also { wirelessCodecOutputInfo = it }
        } else MediaCodec.BufferInfo()
        while (running) {
            aacDiagnostics?.phase = "dequeue_output"
            val pollStarted = if (aacDiagnostics != null) System.nanoTime() else 0L
            val index = codec.dequeueOutputBuffer(info, 0)
            aacDiagnostics?.outputPolled(index == MediaCodec.INFO_TRY_AGAIN_LATER, System.nanoTime() - pollStarted)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (aacDiagnostics != null) {
                        reportAac { "event=output_format format=${runCatching { codec.outputFormat.toString() }.getOrDefault("unavailable")} " +
                            "expectedRate=${format.sampleRate} expectedChannels=${format.channels}" }
                    }
                }
                index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                index >= 0 -> {
                    val size = info.size
                    if (size == 0) aacDiagnostics?.emptyOutput()
                    if (size > 0) {
                        outputBuffers++
                        if (RuntimeDiagnostics.enabled() && (outputBuffers == 1 || outputBuffers % DECODED_BUFFER_LOG_INTERVAL == 0)) {
                            Log.i(
                                TAG,
                                "audio decoder output codec=${format.codec} " +
                                    "buffers=$outputBuffers bytes=$size " +
                                    "queued=$inputQueued dropped=$inputDropped",
                            )
                        }
                    }
                    if (h53WirelessAac) {
                        var copied = false
                        try {
                            if (size > 0) {
                                val output = outputBufferAt(codec, index)
                                if (output != null) {
                                    if (size > pcm.size) pcm = ByteArray(size)
                                    output.position(info.offset)
                                    output.limit(info.offset + size)
                                    output.get(pcm, 0, size)
                                    copied = true
                                } else aacDiagnostics?.outputMissing()
                            }
                        } finally {
                            // PCM is now renderer-owned. Return the codec buffer before the
                            // diagnostic scan and blocking AudioTrack.write, even if copying fails.
                            codec.releaseOutputBuffer(index, false)
                        }
                        if (copied) {
                            val ptsUs = info.presentationTimeUs
                            aacDiagnostics?.pcm(pcm, 0, size, ptsUs)
                            writePcm(pcm, 0, size, rtpSample = PlaybackHeadRtpClock.sampleFromPts(ptsUs, format.sampleRate))
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                        continue
                    }
                    if (size > 0) {
                        val output = outputBufferAt(codec, index)
                        if (output != null) {
                            if (size > pcm.size) pcm = ByteArray(size)
                            output.position(info.offset)
                            output.limit(info.offset + size)
                            output.get(pcm, 0, size)
                            aacDiagnostics?.pcm(pcm, 0, size, info.presentationTimeUs)
                            writePcm(pcm, 0, size)
                        } else {
                            aacDiagnostics?.outputMissing()
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size, rtpSample: Long? = null) {
        if (track == null) return
        if (RuntimeDiagnostics.enabled() && (!firstPcmLogged && length > 0)) {
            firstPcmLogged = true
            val end = minOf(data.size, offset + minOf(length, 16))
            Log.i(
                TAG,
                "audio first PCM type=${format.payloadType} bytes=$length " +
                    "head=${data.copyOfRange(offset, end).toHexString()}",
            )
        }
        if (!fadeApplied) {
            applyFadeIn(data, offset, length)
            fadeApplied = true
        }
        aacStartup?.let { startup ->
            if (rtpSample != null && startup.hold(data, offset, length, rtpSample, monotonicNanos())) return
            aacStartup = null
            startup.drain(false, ::writeStartupBlock)
        }
        writeTrack(data, offset, length, rtpSample)
    }

    private fun writeStartupBlock(data: ByteArray, offset: Int, length: Int, rtpSample: Long?) {
        writeTrack(data, offset, length, rtpSample, startup = true)
    }

    private fun writeTrack(data: ByteArray, offset: Int, length: Int, rtpSample: Long?, startup: Boolean = false) {
        val track = track ?: return
        var written = 0
        var retry = startup
        while (written < length && running) {
            val writeLength = if (playbackStarted) {
                length - written
            } else {
                minOf(length - written, PREBUFFER_WRITE_CHUNK_BYTES)
            }
            val writeStarted = if (RuntimeDiagnostics.enabled()) System.nanoTime() else 0L
            aacDiagnostics?.phase = "track_write"
            val count = PortableAudio.writeBlocking(track, data, offset + written, writeLength)
            if (RuntimeDiagnostics.enabled()) {
                maxWriteMs = maxOf(maxWriteMs, (System.nanoTime() - writeStarted) / 1_000_000L)
            }
            if (count <= 0) {
                if (count < 0) {
                    writeErrorsThisWindow++
                    lastWriteErrorCode = count
                } else {
                    zeroWritesThisWindow++
                }
                if (retry) {
                    retry = false
                    continue
                }
                break
            }
            if (count < writeLength) partialWritesThisWindow++
            val framesWritten = count / frameBytes
            if (startup && rtpSample == null) startupPrefixFrames += framesWritten
            val clock = playbackClock
            if (clock != null && rtpSample != null && framesWritten > 0) {
                synchronized(clock) {
                    if (clock.recordWrite(totalWrittenFrames, framesWritten, rtpSample + written / frameBytes)) {
                        clock.advance(track.playbackHeadPosition, outputLatency.frames, monotonicNanos())
                    }
                }
            }
            written += count
            totalWrittenFrames += framesWritten
            writtenFramesThisWindow += framesWritten
            bufferProgress.written(count)
            lastPcmWriteNs = System.nanoTime()
            aacDiagnostics?.onTrackWrite(totalWrittenFrames, lastPcmWriteNs)
            if (!playbackStarted) {
                prebufferBytes += count
                if (prebufferBytes >= startThresholdBytes) {
                    startPlayback(track)
                    Log.i(TAG, "audio playback started type=${format.payloadType}")
                }
            }
        }
    }

    private fun startPlayback(track: AudioTrack) {
        underrunsAtPlaybackStart = PortableAudio.underrunCount(track)
        aacDiagnostics?.onPlayRequest(initialTrackFrames)
        track.play()
        playbackStarted = true
        reportAac {
            val now = System.nanoTime()
            val refillMs = rebufferStartedNs?.let { (now - it) / 1_000_000L } ?: -1
            rebufferStartedNs = null
            "event=track_play playState=${track.playState} prebufferBytes=$prebufferBytes " +
                "thresholdBytes=$startThresholdBytes writtenFrames=$totalWrittenFrames rebuffers=$rebufferCount " +
                "startupPrefixFrames=$startupPrefixFrames " +
                "sampledAtNs=$now refillMs=$refillMs queue=${queue.size} " + aacDiagnostics?.startupTiming().orEmpty()
        }
    }

    private fun maintainPlaybackBuffer() {
        val track = track ?: return
        aacStartup?.let { startup ->
            if (!running || !queue.isEmpty()) return
            val now = monotonicNanos()
            val prime = startup.readyInGap(now, lastArrivalNs.get())
            if (!prime && !startup.passThroughDue(now, BUFFER_TAIL_WAIT_NS)) return
            aacStartup = null
            startup.drain(prime, ::writeStartupBlock)
            // The existing tail wait has already elapsed while this short clip was staged.
            if (!prime && running && !playbackStarted && prebufferBytes > 0) startPlayback(track)
        }
        val observedHead = track.playbackHeadPosition
        aacDiagnostics?.observeStartup(observedHead, startupPrefixFrames, outputLatency.frames)?.let { line ->
            reportAac { line }
        }
        if (bufferProgress.shouldRebuffer(mappedChannel == AudioChannel.MEDIA, playbackStarted,
                PortableAudio.underrunCount(track) > underrunsAtPlaybackStart, queue.isEmpty(),
                observedHead, allowHeadOnly = h53WirelessAac)) {
            // The hardware buffer has actually drained. Pause without flushing or discarding PCM,
            // then use the configured start threshold again when music resumes.
            track.pause()
            // Tell the clock when the head stopped: what the mixer took before this still comes out.
            playbackClock?.let { clock ->
                synchronized(clock) { clock.advance(track.playbackHeadPosition, outputLatency.frames, monotonicNanos()) }
            }
            playbackStarted = false
            prebufferBytes = 0
            rebufferCount++
            if (h53WirelessAac) {
                val headFrames = track.playbackHeadPosition
                reportAac {
                    val now = System.nanoTime()
                    val lastRx = lastArrivalNs.get()
                    rebufferStartedNs = now
                    "event=rebuffer_begin sampledAtNs=$now rebuffers=$rebufferCount " +
                        "playbackHeadFrames=${headFrames.toLong() and 0xffff_ffffL} totalWrittenFrames=$totalWrittenFrames " +
                        "queue=${queue.size} sinceRxMs=${if (lastRx == 0L) -1 else (now - lastRx) / 1_000_000L} " +
                        "maxRxGapMs=${maxArrivalGapMs.get()}"
                }
                report("Audio: wireless PCM buffer depleted rebuffers=$rebufferCount " +
                    "headFrames=$headFrames writtenFrames=$totalWrittenFrames")
            }
        }
        // A short final burst may never reach the start threshold. Play it after a bounded wait.
        if (!playbackStarted && prebufferBytes > 0 && queue.isEmpty() &&
            System.nanoTime() - lastPcmWriteNs >= BUFFER_TAIL_WAIT_NS) {
            startPlayback(track)
        }
    }

    // Persist counters even during packet starvation, and flush before disconnect releases the track.
    private fun logStatsIfDue(force: Boolean = false) {
        if (!RuntimeDiagnostics.enabled()) return
        val now = System.nanoTime()
        if (statsWindowStartNs == 0L) statsWindowStartNs = now
        if (!force && now - statsWindowStartNs < STATS_WINDOW_NS) return
        val underruns = track?.let { PortableAudio.underrunCount(it) } ?: 0
        val lastRx = lastArrivalNs.get()
        val currentTrack = track
        val playbackHeadFrames = currentTrack?.playbackHeadPosition
            ?.toLong()?.and(0xffff_ffffL)
        val playbackAdvanceFrames = playbackHeadFrames?.let { current ->
            val previous = lastPlaybackHeadFrames
            lastPlaybackHeadFrames = current
            previous?.let { (current - it) and 0xffff_ffffL }
        }
        val queuedFrames = playbackHeadFrames?.let { (totalWrittenFrames - it).coerceAtLeast(0L) }
        val received = packetsReceived.getAndSet(0)
        val dropped = packetsDropped.getAndSet(0)
        val maxRxGap = maxArrivalGapMs.getAndSet(0)
        val line = "audio stats audioType=${format.audioType} channel=$mappedChannel " +
            "routeType=${currentTrack?.let { PortableAudio.routedDeviceType(it) } ?: -1} codec=${format.codec} " +
            "decoder=${if (softwareOpus != null) "software-opus" else if (codec != null) "MediaCodec" else "pcm"} " +
            "trackState=${currentTrack?.state ?: -1} playState=${currentTrack?.playState ?: -1} " +
            "sampleRate=${currentTrack?.sampleRate ?: format.sampleRate} " +
            "trackBufferFrames=${currentTrack?.let { PortableAudio.bufferSizeInFrames(it) } ?: -1} " +
            "rx=$received dropped=$dropped underruns=+${underruns - statsLastUnderruns} queue=${queue.size} " +
            "playing=$playbackStarted maxGapMs=$maxRxGap " +
            "sinceRxMs=${if (lastRx == 0L) -1 else (now - lastRx) / 1_000_000L} maxWriteMs=$maxWriteMs " +
            "writtenFrames=$writtenFramesThisWindow totalWrittenFrames=$totalWrittenFrames " +
            "playbackHeadFrames=${playbackHeadFrames ?: -1} playbackAdvanceFrames=${playbackAdvanceFrames ?: -1} " +
            "estimatedQueuedFrames=${queuedFrames ?: -1} writeErrors=$writeErrorsThisWindow " +
            "lastWriteError=${lastWriteErrorCode ?: "none"} zeroWrites=$zeroWritesThisWindow " +
            "partialWrites=$partialWritesThisWindow " +
            "decoderDroppedTotal=$inputDropped outputBuffersTotal=$outputBuffers rebuffers=$rebufferCount ended=$force"
        Log.i(STATS_TAG, line)
        report(line)
        aacDiagnostics?.let {
            reportAac { "event=window sampledAtNs=$now ${it.snapshot()} codecReady=${codec != null} " +
                "queue=${queue.size} playState=${currentTrack?.playState ?: -1} " +
                "pcmQueuedMs=${queuedFrames?.let { frames -> frames * 1000L / format.sampleRate } ?: -1} " +
                "sinceRxMs=${if (lastRx == 0L) -1 else (now - lastRx) / 1_000_000L} " +
                "rx=$received dropped=$dropped maxRxGapMs=$maxRxGap rebuffers=$rebufferCount " +
                "totalWrittenFrames=$totalWrittenFrames playbackHeadFrames=${playbackHeadFrames ?: -1} " +
                "estimatedQueuedFrames=${queuedFrames ?: -1} " +
                "writtenFrames=$writtenFramesThisWindow playbackAdvanceFrames=${playbackAdvanceFrames ?: -1} " +
                "maxWriteMs=$maxWriteMs writeErrors=$writeErrorsThisWindow zeroWrites=$zeroWritesThisWindow " +
                "partialWrites=$partialWritesThisWindow underrunCounterAvailable=${Build.VERSION.SDK_INT >= 24} ended=$force" }
        }
        statsLastUnderruns = underruns
        maxWriteMs = 0L
        writtenFramesThisWindow = 0L
        writeErrorsThisWindow = 0
        lastWriteErrorCode = null
        zeroWritesThisWindow = 0
        partialWritesThisWindow = 0
        statsWindowStartNs = now
    }

    private inline fun reportAac(message: () -> String) {
        val diagnostic = aacDiagnostics ?: return
        val startedNs = System.nanoTime()
        try {
            val line = "AAC: stream=${diagnostic.streamId} ${message()}"
            Log.i("DiPlay-AAC", line)
            report(line)
        } finally {
            // No extra log call here. The next existing five-second summary carries this cost.
            diagnostic.logEmitted(System.nanoTime() - startedNs)
        }
    }

    private fun applyFadeIn(data: ByteArray, offset: Int, length: Int) {
        val samples = (length - length % 2) / 2
        val fadeSamples = minOf(samples, maxOf(1, format.sampleRate / 100))
        for (index in 0 until fadeSamples) {
            val position = offset + index * 2
            val sample = (data[position].toInt() and 0xff) or (data[position + 1].toInt() shl 8)
            val scaled = (sample.toLong() * (index + 1) / fadeSamples).toInt()
            data[position] = scaled.toByte()
            data[position + 1] = (scaled shr 8).toByte()
        }
    }

    @Synchronized
    private fun release() {
        // Instance state is owned by this renderer only; a new stream starts with a new decoder.
        softwareOpus = null
        abandonAudioFocus()
        val codec = codec
        this.codec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
        val track = synchronized(playbackClock ?: this) { this.track.also { this.track = null } }
        if (track != null) {
            try {
                track.pause()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.flush()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val AAC_OBJECT_TYPE_LC = 2
        const val MIN_OPUS_PACKET_BYTES = 4
        const val OPUS_CODEC_DELAY_NANOS = 6_500_000L
        const val OPUS_SEEK_PRE_ROLL_NANOS = 80_000_000L
        const val INPUT_TIMEOUT_US = 10_000L
        const val AUDIO_POLL_MILLIS = 10L
        const val BUFFER_TAIL_WAIT_NS = 500_000_000L
        // Holds a burst after a Wi-Fi gap (~4 s of AAC) instead of dropping it.
        const val MAX_QUEUED_PACKETS = 192
        const val PREBUFFER_WRITE_CHUNK_BYTES = 2 * 1024
        const val STATS_TAG = "DiPlay-AudioStats"
        const val STATS_WINDOW_NS = 5_000_000_000L
        const val DECODED_BUFFER_LOG_INTERVAL = 50
    }
}
