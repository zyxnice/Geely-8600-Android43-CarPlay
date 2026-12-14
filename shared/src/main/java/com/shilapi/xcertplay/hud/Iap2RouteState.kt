package com.shilapi.xcertplay.hud

/** Raw Apple navigation vocabulary. Distances are metres, durations seconds, arrival Unix seconds. */
internal data class Iap2RouteManeuver(
    val distanceMeters: Int,
    val type: Int,
    /** Apple driving side: 0 right-hand traffic, 1 left-hand traffic. */
    val drivingSide: Int,
    val road: String,
    val remainingSeconds: Long?,
    val remainingMeters: Long?,
    val arrivalEpochSeconds: Long?,
    /** False until this active maneuver has its own distance; legacy BYD callers ignore this flag. */
    val distanceKnown: Boolean,
    /** False when the phone did not explicitly supply the maneuver's traffic side. */
    val drivingSideKnown: Boolean,
    /** Monotonic time of this maneuver's last distance update; absent means no fresh distance. */
    val distanceUpdatedNanos: Long? = null,
)

internal enum class Iap2RouteChange { NONE, GUIDANCE, CLEAR }

/** One control channel's incremental route state; vendor encoding belongs in the output adapter. */
internal class Iap2RouteState(private val nanoTime: () -> Long = System::nanoTime) {
    private data class Maneuver(val type: Int, val drivingSide: Int, val afterRoad: String, val sideKnown: Boolean)

    private val maneuvers = mutableMapOf<Int, Maneuver>()
    var routeActive = false
        private set
    private var activeIndex = -1
    private var distanceMeters = 0
    private var distanceKnown = false
    private var lastDistanceUpdateNs: Long? = null
    private var currentRoad = ""
    private var arrivalEpochSeconds: Long? = null
    private var remainingSeconds: Long? = null
    private var remainingMeters: Long? = null
    private var emptyListSinceNs: Long? = null
    private var lastRouteUpdateNs: Long? = null
    private var distanceFieldsReceived = 0L
    private var distanceFieldsApplied = 0L
    private var emptyListDistanceSkips = 0L
    private var malformedFrames = 0L
    private var lastParse = "none"
    /** Frozen complete old maneuver, never combined with the pending index's incremental fields. */
    private var geelyHandoffSnapshot: Iap2RouteManeuver? = null
    /** First index change owns the deadline; consecutive incomplete indices cannot extend it. */
    private var geelyHandoffStartedNs: Long? = null

    /** Counts describe this decoder instance, including rejected frames; ticks never increment them. */
    fun diagnostics(): String = "distanceSeen=$distanceFieldsReceived distanceApplied=$distanceFieldsApplied " +
        "emptyListDistanceSkips=$emptyListDistanceSkips malformed=$malformedFrames lastParse=$lastParse " +
        "routeUpdatedNs=$lastRouteUpdateNs distanceUpdatedNs=$lastDistanceUpdateNs activeIndex=$activeIndex " +
        "handoffStartedNs=$geelyHandoffStartedNs handoffHeld=${geelyHandoffSnapshot != null}"

    fun accept(messageId: Int, payload: ByteArray): Iap2RouteChange {
        if (!validTlvs(payload)) {
            malformedFrames++
            lastParse = "malformed"
            return Iap2RouteChange.NONE
        }
        return when (messageId) {
            ROUTE_GUIDANCE_UPDATE -> parseRouteUpdate(payload)
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> parseManeuverUpdate(payload)
            else -> Iap2RouteChange.NONE
        }
    }

    fun current(): Iap2RouteManeuver? = snapshot(retainDistance = false)

    /** Geely keeps a known distance for the same live maneuver; route loss and empty-list rules still apply. */
    fun currentForGeely(): Iap2RouteManeuver? {
        val current = snapshot(retainDistance = true)
        if (current != null && current.distanceKnown && current.drivingSideKnown) {
            geelyHandoffSnapshot = null
            geelyHandoffStartedNs = null
            return current
        }
        val started = geelyHandoffStartedNs ?: return current
        val now = nanoTime()
        val routeFresh = routeActive && lastRouteUpdateNs?.let { now - it < STALE_ROUTE_NS } == true
        val listFresh = emptyListSinceNs?.let { now - it < EMPTY_LIST_HIDE_NS } != false
        if (routeFresh && listFresh && now - started in 0 until GEELY_HANDOFF_NS) {
            return geelyHandoffSnapshot ?: current
        }
        geelyHandoffSnapshot = null
        return current
    }

    private fun snapshot(retainDistance: Boolean): Iap2RouteManeuver? {
        val maneuver = activeManeuver() ?: return null
        return Iap2RouteManeuver(distanceMeters, maneuver.type, maneuver.drivingSide,
            roadFor(maneuver), remainingSeconds, remainingMeters, arrivalEpochSeconds,
            distanceKnown && lastDistanceUpdateNs?.let { retainDistance || nanoTime() - it < STALE_ROUTE_NS } == true,
            maneuver.sideKnown, lastDistanceUpdateNs)
    }

    fun clear(): Boolean {
        val wasActive = routeActive
        routeActive = false
        activeIndex = -1
        distanceMeters = 0
        distanceKnown = false
        lastDistanceUpdateNs = null
        currentRoad = ""
        arrivalEpochSeconds = null
        remainingSeconds = null
        remainingMeters = null
        emptyListSinceNs = null
        lastRouteUpdateNs = null
        maneuvers.clear()
        geelyHandoffSnapshot = null
        geelyHandoffStartedNs = null
        return wasActive
    }

    private fun activeManeuver(): Maneuver? {
        if (!routeActive || activeIndex < 0) return null
        val updated = lastRouteUpdateNs ?: return null
        if (nanoTime() - updated >= STALE_ROUTE_NS) return null
        val emptySince = emptyListSinceNs
        if (emptySince != null && nanoTime() - emptySince >= EMPTY_LIST_HIDE_NS) return null
        return maneuvers[activeIndex]
    }

    // The road the driver turns onto is what the next instruction is about; fall back to the current one.
    private fun roadFor(maneuver: Maneuver): String = maneuver.afterRoad.ifEmpty { currentRoad }

    private fun parseRouteUpdate(data: ByteArray): Iap2RouteChange {
        // Capture before any route TLV mutates road/totals. Only Geely reads this frozen snapshot.
        val previousGeely = currentForGeely()
        // A resumed stream cannot revive a distance from before a full route timeout.
        if (lastRouteUpdateNs?.let { nanoTime() - it >= STALE_ROUTE_NS } == true) distanceKnown = false
        lastRouteUpdateNs = nanoTime()
        var state: Int? = null
        var distance: Long? = null
        var firstManeuver: Int? = null
        var listPresent = false
        forEachTlv(data) { type, value, valueLength ->
            when {
                type == 0x01 && valueLength >= 1 -> state = data[value].toInt() and 0xff
                type == 0x03 -> currentRoad = utf8(data, value, valueLength)
                type == 0x05 && valueLength >= 8 -> arrivalEpochSeconds = u64(data, value).takeIf { it > 0 }
                type == 0x06 && valueLength >= 8 -> remainingSeconds = u64(data, value).takeIf { it >= 0 }
                type == 0x07 && valueLength >= 4 -> remainingMeters = u32(data, value)
                type == 0x0a && valueLength >= 4 -> {
                    distance = u32(data, value)
                    distanceFieldsReceived++
                }
                type == 0x0d -> {
                    listPresent = true
                    if (valueLength >= 2) firstManeuver = u16(data, value)
                }
            }
        }

        lastParse = "route(state=$state,list=$listPresent,index=$firstManeuver,distance=$distance)"

        // Only NoRouteSet (0) and Arrived (2) end the route.
        if (state == 0 || state == 2) {
            return if (clear()) Iap2RouteChange.CLEAR else Iap2RouteChange.NONE
        }
        // The iPhone briefly sends an empty current list every few seconds and while rerouting. Keep the last
        // maneuver (and the cached 0x5202 details, which are never resent) and hide it only if the list stays
        // empty; the bridges' 1 s tick clears the outputs once current() turns null.
        if (listPresent && firstManeuver == null) {
            if (distance != null) emptyListDistanceSkips++
            if (emptyListSinceNs == null) emptyListSinceNs = nanoTime()
            return Iap2RouteChange.NONE
        }
        if (firstManeuver != null) emptyListSinceNs = null
        if (state != null) routeActive = true
        if (firstManeuver != null) {
            if (activeIndex != firstManeuver) {
                if (geelyHandoffStartedNs == null && previousGeely?.distanceKnown == true &&
                    previousGeely.drivingSideKnown) {
                    geelyHandoffSnapshot = previousGeely
                    geelyHandoffStartedNs = nanoTime()
                }
                distanceKnown = false
            }
            activeIndex = firstManeuver!!
            routeActive = true
        }
        if (distance != null) {
            distanceFieldsApplied++
            distanceMeters = distance!!.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            distanceKnown = activeIndex >= 0 && distance!! <= Int.MAX_VALUE
            lastDistanceUpdateNs = nanoTime()
        }
        return if (current() != null) Iap2RouteChange.GUIDANCE else Iap2RouteChange.NONE
    }

    private fun parseManeuverUpdate(data: ByteArray): Iap2RouteChange {
        lastParse = "maneuver"
        var index: Int? = null
        var type: Int? = null
        var drivingSide: Int? = null
        var afterRoad = ""
        forEachTlv(data) { id, value, valueLength ->
            when {
                id == 0x01 && valueLength >= 2 -> index = u16(data, value)
                id == 0x03 && valueLength >= 1 -> type = data[value].toInt() and 0xff
                id == 0x04 -> afterRoad = utf8(data, value, valueLength)
                id == 0x08 && valueLength >= 1 -> drivingSide = data[value].toInt() and 0xff
            }
        }
        if (index != null && type != null) {
            // Preserve the historical BYD default, while exposing missing evidence to new adapters.
            maneuvers[index!!] = Maneuver(type!!, drivingSide ?: 0, afterRoad, drivingSide != null)
        }
        return if (current() != null) Iap2RouteChange.GUIDANCE else Iap2RouteChange.NONE
    }

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private fun u64(data: ByteArray, offset: Int): Long = (u32(data, offset) shl 32) or u32(data, offset + 4)

    // iAP2 utf8 parameters are NUL-terminated.
    private fun utf8(data: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && data[end] != 0.toByte()) end++
        return String(data, offset, end - offset, Charsets.UTF_8).trim()
    }

    companion object {
        const val ROUTE_GUIDANCE_UPDATE = 0x5201
        const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202
        private const val TLV_HEADER_BYTES = 4
        private const val STALE_ROUTE_NS = 30_000_000_000L
        private const val EMPTY_LIST_HIDE_NS = 3_000_000_000L
        private const val GEELY_HANDOFF_NS = 1_000_000_000L

        /** Both the decoder and the independent field sampler reject an entire truncated message. */
        internal fun validTlvs(data: ByteArray): Boolean {
            var offset = 0
            while (offset < data.size) {
                if (data.size - offset < TLV_HEADER_BYTES) return false
                val length = u16(data, offset)
                if (length < TLV_HEADER_BYTES || length > data.size - offset) return false
                offset += length
            }
            return true
        }

        /** Call only after validTlvs has checked this message, including the last field. */
        internal inline fun forEachTlv(data: ByteArray, block: (Int, Int, Int) -> Unit) {
            var offset = 0
            while (offset < data.size) {
                val length = u16(data, offset)
                block(u16(data, offset + 2), offset + TLV_HEADER_BYTES, length - TLV_HEADER_BYTES)
                offset += length
            }
        }

        private fun u16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
    }
}
