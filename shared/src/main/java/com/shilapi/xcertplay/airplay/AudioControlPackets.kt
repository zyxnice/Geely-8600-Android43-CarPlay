package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.forensics.PhoneClockSnapshot

/**
 * Reads what the phone sends to an audio stream's control port. It only observes: nothing here
 * moves, delays or drops audio, and nothing is sent back.
 *
 * The receiver plays a media stream by arrival plus a prebuffer and tells the phone where playback
 * is; it has never looked at when the phone expects a sample to be heard. Public AirPlay receivers
 * read that expectation from a 20-byte packet with payload type 212: an RTP sample at offset 4, a
 * 64-bit time on the phone's clock at offset 8 and a second RTP sample at offset 16. Whether this
 * iPhone sends that packet over CarPlay, and what its two samples mean, is not known yet. So the
 * first packets of every kind are also returned as hex, to be checked against a real log before any
 * figure derived here is trusted.
 */
internal class AudioControlPackets {
    /** One time announcement, as read from the wire. RTP samples are unsigned 32-bit values. */
    class Announcement(
        val rtpSample: Long,
        /** The time paired with [rtpSample], in nanoseconds on the clock the timing port follows. */
        val phoneNs: Long,
        val secondRtpSample: Long,
        /** Local monotonic time of arrival. */
        val receivedNs: Long,
    )

    class Snapshot(val packets: Int, val announcements: Int, val latest: Announcement?)

    @Volatile private var current = Snapshot(0, 0, null)
    // Touched only by the thread that reads the control port.
    private val seenByKind = IntArray(KINDS + 1)
    private var rawLines = 0

    fun snapshot(): Snapshot = current

    /**
     * Takes one datagram. Returns a line for the log while the packet is among the first of its
     * kind on this stream, otherwise null: at most [RAW_LINES_PER_KIND] per kind and
     * [RAW_LINES_PER_STREAM] in total, each with at most [RAW_HEAD_BYTES] bytes of the packet.
     */
    fun onDatagram(data: ByteArray, length: Int, receivedNs: Long): String? {
        val size = length.coerceIn(0, data.size)
        val kind = if (size >= 2) data[1].toInt() and 0x7f else KINDS
        val announcement = if (kind == TIME_ANNOUNCEMENT && size >= TIME_ANNOUNCEMENT_BYTES) {
            Announcement(u32(data, 4), ntpNanos(data, 8), u32(data, 16), receivedNs)
        } else null
        val before = current
        current = Snapshot(
            before.packets + 1,
            before.announcements + if (announcement != null) 1 else 0,
            announcement ?: before.latest,
        )
        val seen = ++seenByKind[kind]
        if (seen > RAW_LINES_PER_KIND || rawLines >= RAW_LINES_PER_STREAM) return null
        rawLines++
        val head = StringBuilder(2 * RAW_HEAD_BYTES)
        for (index in 0 until minOf(size, RAW_HEAD_BYTES)) {
            val value = data[index].toInt() and 0xff
            head.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        // "Hex=" keeps the whole line out of exported reports (DiagnosticRedactor); it stays in logcat.
        return "event=control_packet payloadType=${if (size >= 2) (data[1].toInt() and 0xff).toString() else "none"} " +
            "seen=$seen bytes=$size receivedAtNs=$receivedNs headHex=$head" +
            (announcement?.let {
                " announcedRtpSample=${it.rtpSample} announcedPhoneNs=${it.phoneNs} " +
                    "announcedSecondRtpSample=${it.secondRtpSample}"
            } ?: "")
    }

    companion object {
        /** Payload type 212 with the marker bit cleared. */
        private const val TIME_ANNOUNCEMENT = 0x54
        private const val TIME_ANNOUNCEMENT_BYTES = 20
        private const val KINDS = 128
        const val RAW_LINES_PER_KIND = 2
        const val RAW_LINES_PER_STREAM = 12
        const val RAW_HEAD_BYTES = 32
        private val HEX = "0123456789abcdef".toCharArray()

        /**
         * The part of a feedback diagnostic line that says what the phone announced and how far the
         * sample reported to the phone is from it at [nowNs].
         *
         * `announcedAheadOfFeedbackMs` is the announced sample carried forward to now on the phone's
         * clock, minus [feedbackSample]. It is a measurement only. Reading it needs
         * `announcedSecondAheadMs` from a real log: if the second sample leads the first by the
         * negotiated latency, the first is the sample due now and a receiver on the phone's schedule
         * shows about zero; if they are equal, the first is the sample being sent and the same
         * receiver shows about the negotiated latency.
         */
        fun describe(snapshot: Snapshot, feedbackSample: Long, sampleRate: Int, nowNs: Long, clock: PhoneClockSnapshot): String {
            val counts = " controlPackets=${snapshot.packets} timeAnnouncements=${snapshot.announcements}"
            val latest = snapshot.latest ?: return counts
            if (sampleRate <= 0) return counts
            val secondAheadMs = (latest.secondRtpSample - latest.rtpSample).toInt() * 1000L / sampleRate
            // The derived figures come first: report files keep only the start of a long line.
            val derived = if (clock.synced) {
                val sinceAnnouncedNs = nowNs + clock.offsetNs - latest.phoneNs
                val announcedNow = latest.rtpSample + Math.round(sinceAnnouncedNs / 1e9 * sampleRate)
                "announcedAheadOfFeedbackMs=${(announcedNow - feedbackSample).toInt() * 1000L / sampleRate} " +
                    "announcedSecondAheadMs=$secondAheadMs phoneClock=synced phoneClockRttUs=${clock.rttNs / 1000L} " +
                    // Arrival minus the announced time: about the network delay when both use one clock.
                    "announcedRxLagUs=${(latest.receivedNs + clock.offsetNs - latest.phoneNs) / 1000L}"
            } else {
                // Before the first timing exchange the session clock is the wall clock, not the phone's.
                "announcedAheadOfFeedbackMs=unknown announcedSecondAheadMs=$secondAheadMs phoneClock=unsynced"
            }
            return "$counts $derived announcedAgeMs=${(nowNs - latest.receivedNs) / 1_000_000L} " +
                "announcedRtpSample=${latest.rtpSample} announcedPhoneNs=${latest.phoneNs} " +
                "announcedSecondRtpSample=${latest.secondRtpSample}"
        }

        private fun u32(source: ByteArray, offset: Int): Long =
            ((source[offset].toLong() and 0xff) shl 24) or ((source[offset + 1].toLong() and 0xff) shl 16) or
                ((source[offset + 2].toLong() and 0xff) shl 8) or (source[offset + 3].toLong() and 0xff)

        /** 32.32 fixed-point seconds to nanoseconds; 2^32 s is about 4.3e18 ns, inside a Long. */
        private fun ntpNanos(source: ByteArray, offset: Int): Long =
            u32(source, offset) * 1_000_000_000L + ((u32(source, offset + 4) * 1_000_000_000L) ushr 32)
    }
}
