package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.transport.Iap2WirelessControlStage
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Timing of connection attempts, from the request to the first picture and the reveal of the projection.
 *
 * One [Attempt] is one request to connect. It belongs to the controller created for that request; the
 * controller's own wireless retry ends it and continues with a successor. An attempt that has ended drops
 * every later event. Picture events are attributed by the sink's main-stream epoch ([MainStreamTiming]),
 * so a previous stream's late or still visible picture cannot reach the next attempt.
 *
 * Events keep their first occurrence. Replacing MAIN resets the four picture marks before display. The lines carry fixed labels and numbers and nothing from
 * the peer: no address, no network name, no phone name, no protocol bytes. The clock must be monotonic;
 * the default [System.nanoTime] is, and exists on every API level (it does not advance in deep sleep, which
 * a head unit that is connecting does not enter).
 *
 * What the software can see ends at [Event.TEXTURE_FIRST_UPDATE] and [Event.REVEALED]: a view took a
 * picture, and the home panels were set hidden. Neither is a drawn frame; when the panel physically shows
 * that picture is not observable from here, and "displayed" below means only that both were seen.
 */
class ConnectionTimeline(
    private val clock: () -> Long = System::nanoTime,
    private val sink: (String) -> Unit,
) {
    enum class Trigger(val label: String) {
        USER("user"),
        AUTO_START("auto_start"),
        LAUNCH_INTENT("launch_intent"),
        USER_RETRY("user_retry"),
        RETRY_AFTER_LOSS("retry_after_loss"),
        INTERNAL_RETRY("internal_retry"),
        DISPLAY_CHANGE("display_change"),
        UNSPECIFIED("unspecified"),
    }

    enum class Outcome(val label: String) {
        /**
         * The home panels were set hidden and the view took a picture of the attempt's own main stream.
         * A software stand-in: not a measurement of what the panel shows, or when.
         */
        DISPLAYED("displayed"),
        FAILED("failed"),
        CANCELLED("cancelled"),
        /** Torn down to connect again; the next attempt names this one as its parent. */
        RESTARTED("restarted"),
        /** A newer request replaced this one before a controller was created for it. */
        SUPERSEDED("superseded"),
        /** The controller closed without the host having said why. */
        CLOSED("closed"),
        SHUTDOWN("shutdown"),
    }

    enum class Event(val label: String) {
        REQUEST("request"),
        DISPLAY_SIZE_READY("display_size_ready"),
        CONTROLLER_CREATED("ctl_created"),
        CONTROLLER_STARTED("ctl_started"),
        MFI_READY("mfi_ready"),
        HOTSPOT_BEGIN("hotspot_begin"),
        FACTORY_AP_BEGIN("factory_ap_begin"),
        FACTORY_AP_READY("factory_ap_ready"),
        INTERFACE_READY("interface_ready"),
        SERVICE_BIND_BEGIN("service_bind_begin"),
        SERVICE_BOUND("service_bound"),
        SERVICE_AVAILABLE("service_available"),
        DEVICE_READ_BEGIN("device_read_begin"),
        DEVICE_READ_END("device_read_end"),
        DEVICE_SELECTED("device_selected"),
        HOTSPOT_READY("hotspot_ready"),
        /** The AirPlay TCP listener is bound. */
        LISTENER_READY("listener_ready"),
        BONJOUR_BEGIN("bonjour_begin"),
        /** The responder's start call returned. Its probes and announcements continue in the background. */
        BONJOUR_STARTED("bonjour_started"),
        BT_BEGIN("bt_begin"),
        BT_CONNECTED("bt_connected"),
        IAP2_LINK("iap2_open"),
        IAP2_READY("iap2_ready"),
        IAP2_IDENTIFIED("iap2_identified"),
        IAP2_AUTHENTICATED("iap2_authenticated"),
        // Legacy enum names correspond to the CSM send call returning, not socket delivery.
        WIFI_CONFIG_SENT("wifi_config_queued"),
        START_SESSION_SENT("start_session_queued"),
        WIFI_CONFIG_WRITTEN("wifi_config_written"),
        START_SESSION_WRITTEN("start_session_written"),
        WIFI_CONFIG_WRITE_FAILED("wifi_config_write_failed"),
        START_SESSION_WRITE_FAILED("start_session_write_failed"),
        USB_DISCOVER("usb_discover"),
        USB_DATA_PATHS("usb_data_paths"),
        LOCKDOWN_PAIR("lockdown_pair"),
        CARKIT_CONNECT("carkit_connect"),
        NETWORK_ATTACH("network_attach"),
        IAP2_CONTROL("iap2_control"),
        /** First accepted control socket for this attempt. The peer may not complete setup. */
        AIRPLAY_TCP("airplay_tcp"),
        /** First request parsed on an AirPlay control connection. */
        AIRPLAY_FIRST_REQUEST("airplay_first_request"),
        /** RECORD: the AirPlay session is active. Not a picture. */
        AIRPLAY_RECORD("airplay_record"),
        IAP2_TUNNEL_READY("iap2_tunnel_ready"),
        /** Bluetooth bootstrap released after the tunnel took over. Not a picture. */
        HANDOFF_DONE("handoff_done"),
        MAIN_STREAM_BEGIN("main_stream_begin"),
        /** The current main stream's first decoded picture was released to the surface. */
        MAIN_FIRST_FRAME("main_first_frame"),
        /** First TextureView update while this attempt's stream has a picture: the view took a frame. */
        TEXTURE_FIRST_UPDATE("texture_first_update"),
        /**
         * The home panels were set hidden over this attempt's picture: recorded right after the visibility
         * change, on the UI thread. A view-state change; the frame without them is drawn later, unobserved.
         */
        REVEALED("revealed"),
    }

    /** Starts the record of one request. The caller ends whatever it replaces. */
    fun begin(trigger: Trigger, transport: String, hostGeneration: Int, parent: Int? = null): Attempt =
        Attempt(nextId.incrementAndGet(), trigger, clean(transport), hostGeneration, parent)

    inner class Attempt internal constructor(
        val id: Int,
        val trigger: Trigger,
        private val transport: String,
        private val hostGeneration: Int,
        private val parent: Int?,
        /** Only for the placeholder [successor] returns when the owner is gone: born ended, emits nothing. */
        ended: Outcome? = null,
    ) {
        private val startedNs = clock()
        private val marks = AtomicLongArray(Event.values().size).also { all ->
            for (index in 0 until all.length()) all.set(index, UNSET)
        }
        private val duplicates = AtomicInteger()
        private val droppedAfterEnd = AtomicInteger()
        @Volatile private var outcome: Outcome? = ended
        @Volatile private var bluetoothBackend: String? = null

        init {
            marks.set(Event.REQUEST.ordinal, 0)
            if (ended == null) emit(
                "event=${Event.REQUEST.label} tMs=0 trigger=${trigger.label} transport=$transport" +
                    (parent?.let { " parent=$it" } ?: ""),
            )
        }

        private var lossStartNs: Long? = null

        /** Preserve the initial observed loss across automatic retries including backoff. */
        @Synchronized fun recordLossStart(lossNs: Long) {
            if (isOpen && lossNs <= startedNs && lossStartNs == null) lossStartNs = lossNs
        }

        internal fun recordMfiStartup(validationMs: Long, reused: Boolean) {
            if (isOpen) emit("summary=bootstrap validationMs=$validationMs reused=${if (reused) 1 else 0}")
        }

        /** The last fragment was accepted by the transport, not necessarily received by the peer. */
        internal fun writeCompleted(stage: Iap2WirelessControlStage, queuedNs: Long, writtenNs: Long) {
            val event = stage.timingEvent() ?: return
            val config = event == Event.WIFI_CONFIG_SENT
            val written = if (config) Event.WIFI_CONFIG_WRITTEN else Event.START_SESSION_WRITTEN
            // The link worker can win the race with the sender returning from send().
            if (at(event) == null) markAt(event, queuedNs)
            if (markAt(written, writtenNs)) {
                val label = if (config) "wifi_config" else "start_session"
                val waitUs = (writtenNs - queuedNs).coerceAtLeast(0) / 1_000L
                emit("summary=write event=$label queueToWriteUs=$waitUs")
            }
        }

        internal fun writeFailed(stage: Iap2WirelessControlStage) {
            val event = stage.timingEvent() ?: return
            mark(if (event == Event.WIFI_CONFIG_SENT) Event.WIFI_CONFIG_WRITE_FAILED else Event.START_SESSION_WRITE_FAILED)
        }

        /** Durations before request, in the same monotonic clock domain. A warm host can predate boot delivery. */
        fun recordStartup(bootNs: Long?, hostNs: Long, homeNs: Long) {
            val fields = StringBuilder("summary=startup")
            fun lead(label: String, at: Long) {
                if (at > 0 && at <= startedNs) fields.append(" $label=" + (startedNs - at) / 1_000_000L)
            }
            bootNs?.let { lead("bootToRequestMs", it) }
            lead("hostToRequestMs", hostNs)
            if (homeNs >= hostNs) lead("homeToRequestMs", homeNs)
            if (isOpen && fields.contains(' ')) emit(fields.toString())
        }

        val isOpen: Boolean get() = outcome == null
        val endedAs: Outcome? get() = outcome

        /** Events repeated before the end, and events that arrived after it. For tests and the summary. */
        val duplicateCount: Int get() = duplicates.get()
        val droppedAfterEndCount: Int get() = droppedAfterEnd.get()

        /** Milliseconds from the request, or null when the event has not happened in this attempt. */
        fun at(event: Event): Long? = marks.get(event.ordinal).takeIf { it != UNSET }

        /** "Android" for a standard RFCOMM socket, "H52-ANW" for the vendor service. */
        fun bluetoothBackend(label: String) {
            if (isOpen) bluetoothBackend = clean(label)
        }

        /**
         * Records [event] once. Cheap when there is nothing to record, so it may be called for every frame:
         * a repeated or late event costs two volatile reads and a counter.
         */
        fun mark(event: Event): Boolean = markAt(event, null)

        // A replacement stream cannot inherit a partial picture from a previous epoch.
        internal fun beginPicture() = synchronized(this) {
            if (!isOpen) return@synchronized
            marks.set(Event.MAIN_STREAM_BEGIN.ordinal, UNSET)
            marks.set(Event.MAIN_FIRST_FRAME.ordinal, UNSET)
            marks.set(Event.TEXTURE_FIRST_UPDATE.ordinal, UNSET)
            marks.set(Event.REVEALED.ordinal, UNSET)
            mark(Event.MAIN_STREAM_BEGIN)
        }

        internal fun markAt(event: Event, sampledNs: Long?): Boolean {
            if (outcome != null) {
                droppedAfterEnd.incrementAndGet()
                return false
            }
            if (marks.get(event.ordinal) != UNSET) {
                duplicates.incrementAndGet()
                return false
            }
            synchronized(this) {
                if (outcome != null) {
                    droppedAfterEnd.incrementAndGet()
                    return false
                }
                if (marks.get(event.ordinal) != UNSET) {
                    duplicates.incrementAndGet()
                    return false
                }
                val atMs = elapsedMs(sampledNs ?: clock())
                marks.set(event.ordinal, atMs)
                val backend = bluetoothBackend.takeIf { event == Event.BT_BEGIN || event == Event.BT_CONNECTED }
                emit("event=${event.label} tMs=$atMs" + (backend?.let { " backend=$it" } ?: ""))
                // Decoder notification can be scheduled after both UI events. Keep the time actually
                // sampled at submission, and never turn callback scheduling lag into display latency.
                val revealed = marks.get(Event.REVEALED.ordinal)
                val texture = marks.get(Event.TEXTURE_FIRST_UPDATE.ordinal)
                if (revealed != UNSET && texture != UNSET && marks.get(Event.MAIN_FIRST_FRAME.ordinal) != UNSET) {
                    finish(Outcome.DISPLAYED, null, maxOf(revealed, texture))
                }
            }
            return true
        }

        /** Ends the attempt; the first end wins. [failureClass] is a class name, never a message. */
        fun end(result: Outcome, failureClass: String? = null): Boolean = synchronized(this) {
            if (outcome != null) return@synchronized false
            finish(result, failureClass, elapsedMs())
            true
        }

        /**
         * The same owner connecting again without a new request (the controller's own wireless restart).
         * An attempt its owner already gave up has no successor: the returned attempt is already ended.
         */
        fun successor(trigger: Trigger): Attempt {
            end(Outcome.RESTARTED)
            val ended = outcome
            if (ended != Outcome.RESTARTED && ended != Outcome.DISPLAYED && ended != Outcome.FAILED) {
                return Attempt(id, trigger, transport, hostGeneration, parent, ended = Outcome.CLOSED)
            }
            return Attempt(nextId.incrementAndGet(), trigger, transport, hostGeneration, id).also { next ->
                bluetoothBackend?.let(next::bluetoothBackend)
            }
        }

        private fun elapsedMs(now: Long = clock()): Long = ((now - startedNs) / 1_000_000L).coerceAtLeast(0)

        /** Caller holds the monitor. */
        private fun finish(result: Outcome, failureClass: String?, atMs: Long) {
            outcome = result
            val summary = StringBuilder("summary=end outcome=${result.label} totalMs=$atMs")
                .append(" trigger=${trigger.label} transport=$transport")
            parent?.let { summary.append(" parent=$it") }
            bluetoothBackend?.let { summary.append(" backend=$it") }
            at(Event.MAIN_FIRST_FRAME)?.let { summary.append(" firstFrameMs=$it") }
            at(Event.TEXTURE_FIRST_UPDATE)?.let { summary.append(" textureMs=$it") }
            at(Event.REVEALED)?.let { summary.append(" revealMs=$it") }
            if (duplicates.get() > 0) summary.append(" duplicates=${duplicates.get()}")
            failureClass?.let { summary.append(" failureClass=${clean(it)}") }
            emit(summary.toString())
            if (result == Outcome.DISPLAYED) lossStartNs?.let { loss ->
                val recoveryMs = (startedNs - loss) / 1_000_000L + atMs
                emit("summary=recovery lossToDisplayMs=$recoveryMs")
            }
            val ordered = Event.values().mapNotNull { event -> at(event)?.let { event to it } }
                .sortedWith(compareBy({ it.second }, { it.first.ordinal }))
            emitList("marks", ordered.map { "${it.first.label}+${it.second}" }, "")
            // Spans are differences between two marks. They overlap and leave gaps (the responder announces
            // while Bluetooth connects, the phone joins Wi-Fi while iAP2 continues), so they do not add up
            // to totalMs and must not be summed.
            val spans = SPANS.mapNotNull { span ->
                val from = at(span.from) ?: return@mapNotNull null
                val to = at(span.to) ?: return@mapNotNull null
                if (to < from) null else "${span.label}+${to - from}"
            }
            if (spans.isNotEmpty()) emitList("spans", spans, " overlap=1")
        }

        private fun emitList(kind: String, items: List<String>, flags: String) {
            val parts = mutableListOf<String>()
            var part = StringBuilder()
            for (item in items) {
                if (part.isNotEmpty() && part.length + item.length + 1 > MAX_LIST_CHARS) {
                    parts.add(part.toString())
                    part = StringBuilder()
                }
                if (part.isNotEmpty()) part.append(',')
                part.append(item)
            }
            if (part.isNotEmpty()) parts.add(part.toString())
            parts.forEachIndexed { index, body ->
                emit("summary=$kind part=${index + 1}of${parts.size}$flags $kind=$body")
            }
        }

        private fun emit(fields: String) {
            // Diagnostics must never change a connection.
            try {
                sink("$PREFIX attempt=$id gen=$hostGeneration $fields")
            } catch (_: Exception) {
            }
        }
    }

    private class Span(val label: String, val from: Event, val to: Event)

    companion object {
        const val PREFIX = "CONNECTION_TIMING"
        /** Keeps every line well inside the 400 characters the forensic connection ring retains. */
        internal const val MAX_LIST_CHARS = 280
        private const val UNSET = -1L
        private val nextId = AtomicInteger()

        private val SPANS = listOf(
            Span("request_to_start", Event.REQUEST, Event.CONTROLLER_STARTED),
            Span("mfi", Event.CONTROLLER_STARTED, Event.MFI_READY),
            Span("hotspot", Event.HOTSPOT_BEGIN, Event.HOTSPOT_READY),
            Span("factory_ap", Event.FACTORY_AP_BEGIN, Event.FACTORY_AP_READY),
            Span("interface", Event.FACTORY_AP_READY, Event.INTERFACE_READY),
            Span("selected_read", Event.DEVICE_READ_BEGIN, Event.DEVICE_READ_END),
            Span("service_bind", Event.SERVICE_BIND_BEGIN, Event.SERVICE_BOUND),
            Span("service_wait", Event.NETWORK_ATTACH, Event.SERVICE_AVAILABLE),
            Span("listener", Event.SERVICE_AVAILABLE, Event.LISTENER_READY),
            Span("tcp_to_request", Event.AIRPLAY_TCP, Event.AIRPLAY_FIRST_REQUEST),
            Span("bonjour_start", Event.BONJOUR_BEGIN, Event.BONJOUR_STARTED),
            Span("bt_connect", Event.BT_BEGIN, Event.BT_CONNECTED),
            Span("iap2_ready", Event.IAP2_LINK, Event.IAP2_READY),
            Span("iap2_auth", Event.IAP2_READY, Event.IAP2_AUTHENTICATED),
            // This includes discovery, association and control setup. It is not pure Wi-Fi join time.
            Span("config_to_request", Event.WIFI_CONFIG_WRITTEN, Event.AIRPLAY_FIRST_REQUEST),
            Span("airplay_setup", Event.AIRPLAY_FIRST_REQUEST, Event.MAIN_STREAM_BEGIN),
            Span("first_frame", Event.MAIN_STREAM_BEGIN, Event.MAIN_FIRST_FRAME),
            Span("reveal", Event.MAIN_FIRST_FRAME, Event.REVEALED),
        )

        /** Labels only: anything outside the diagnostic allowlist's value alphabet becomes '_'. */
        internal fun clean(value: String): String =
            value.take(48).replace(Regex("[^A-Za-z0-9_$-]"), "_").ifEmpty { "unknown" }
    }
}

/**
 * Which attempt each main-screen stream of one media sink belongs to.
 *
 * A controller's own retry keeps the media engine and the sink and replaces only the attempt, so neither
 * "the attempt this sink was created for" nor "the controller's attempt right now" says whose picture the
 * sink is showing: the previous stream stays up, and keeps being drawn, until its session is closed. The
 * sink numbers its main streams (an epoch per setup and per end). The owner of a stream is fixed here when
 * the stream is set up, by the party that knows which session asked for it, and every later picture event
 * is looked up by the epoch it carries.
 */
class MainStreamTiming {
    private val lock = Any()
    private var settingUp: ConnectionTimeline.Attempt? = null
    // UI and decoder callbacks never acquire the setup lock across media setup.
    private class Stream(val epoch: Int, val owner: ConnectionTimeline.Attempt?)
    @Volatile private var current: Stream? = null

    /**
     * Runs [block], the media handler's main-screen setup for one session, as [attempt]'s: the stream the
     * sink begins on this thread meanwhile belongs to it. Null for a session whose run was superseded; its
     * stream then belongs to no record. Setups are serialized; the sink reports the begin synchronously.
     */
    fun <T> setup(attempt: ConnectionTimeline.Attempt?, block: () -> T): T = synchronized(lock) {
        settingUp = attempt
        try {
            block()
        } finally {
            settingUp = null
        }
    }

    /** From the sink: a main stream began as [epoch]. Outside [setup] it has no known owner. */
    fun streamBegan(epoch: Int) = synchronized(lock) {
        val next = Stream(epoch, settingUp)
        val attempt = next.owner
        if (attempt == null) {
            current = next
        } else synchronized(attempt) {
            attempt.beginPicture()
            current = next
        }
    }

    fun firstPicture(epoch: Int, submittedNs: Long? = null) {
        record(epoch, ConnectionTimeline.Event.MAIN_FIRST_FRAME, submittedNs)
    }

    fun viewEvent(epoch: Int, event: ConnectionTimeline.Event) {
        if (current?.owner?.isOpen == true) record(epoch, event, null)
    }

    private fun record(epoch: Int, event: ConnectionTimeline.Event, submittedNs: Long?) {
        val stream = current ?: return
        val attempt = stream.owner ?: return
        if (stream.epoch != epoch) return
        synchronized(attempt) {
            if (stream === current) attempt.markAt(event, submittedNs)
        }
    }

    internal fun attemptOf(epoch: Int) = current?.takeIf { it.epoch == epoch }?.owner
}

/** The worker-side moment a status is reported, for the statuses that are steps of a connection. */
internal fun CarPlayStatus.timingEvent(): ConnectionTimeline.Event? = when (this) {
    CarPlayStatus.MfiReady -> ConnectionTimeline.Event.MFI_READY
    CarPlayStatus.StartingHotspot -> ConnectionTimeline.Event.HOTSPOT_BEGIN
    is CarPlayStatus.HotspotReady -> ConnectionTimeline.Event.HOTSPOT_READY
    CarPlayStatus.WirelessIdentified -> ConnectionTimeline.Event.IAP2_IDENTIFIED
    CarPlayStatus.WirelessAuthenticated -> ConnectionTimeline.Event.IAP2_AUTHENTICATED
    CarPlayStatus.WirelessActive -> ConnectionTimeline.Event.HANDOFF_DONE
    CarPlayStatus.DiscoveringIphone -> ConnectionTimeline.Event.USB_DISCOVER
    CarPlayStatus.OpeningDataPaths -> ConnectionTimeline.Event.USB_DATA_PATHS
    CarPlayStatus.Pairing -> ConnectionTimeline.Event.LOCKDOWN_PAIR
    CarPlayStatus.ConnectingControl -> ConnectionTimeline.Event.CARKIT_CONNECT
    CarPlayStatus.AttachingNetwork -> ConnectionTimeline.Event.NETWORK_ATTACH
    CarPlayStatus.RunningControl -> ConnectionTimeline.Event.IAP2_CONTROL
    else -> null
}

internal fun Iap2WirelessControlStage.timingEvent(): ConnectionTimeline.Event? = when (this) {
    Iap2WirelessControlStage.WIFI_CONFIG_SENT,
    Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT -> ConnectionTimeline.Event.WIFI_CONFIG_SENT
    Iap2WirelessControlStage.CARPLAY_START_SENT -> ConnectionTimeline.Event.START_SESSION_SENT
    else -> null
}
