package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class DiagnosticRedactorTest {
    @Test fun geelyUsbDiscoveryDiagnosticsSurviveWithoutWeakeningCredentialFilters() {
        val lines = listOf(
            "wired discovery 8600KernelDiscovery=true api=18 board=C3ALFUS display=06.03.08600.H53.00060",
            "wired discovery 8600KernelDiscovery=false api=18 board=C3ALFUS display=06.03.08600.H53.00060",
            "wired USB discovery kernelDiscovery=disabled framework=0",
            "wired USB discovery kernelDiscovery=enabled framework=0 sysfsApple=0 recovered=0 incomplete=0 reason=none",
            "wired USB discovery kernelDiscovery=enabled framework=0 sysfsApple=1 recovered=0 incomplete=1 reason=IOException",
            "wired USB discovery kernelDiscovery=enabled framework=0 sysfsApple=1 recovered=1 incomplete=0 reason=none",
            "wired USB discovery kernelDiscovery=enabled framework=0 sysfsApple=0 recovered=0 incomplete=1 reason=sysfs-list-unavailable",
        )
        for (line in lines) {
            val safe = DiagnosticRedactor.redact(line)
            assertNotNull(line, safe)
            // Numeric firmware versions may still be masked by the existing address filter.
            if (line.startsWith("wired USB discovery")) assertEquals(line, safe)
            else assertTrue(safe!!.contains("8600KernelDiscovery="))
        }
        for (field in listOf("pass", "password", "passphrase", "wifiPassword", "token", "payload")) {
            assertNull(field, DiagnosticRedactor.redact("${lines.first()} $field=secret"))
        }
    }

    @Test fun boundedMicrophoneStartFailureAndCaptureCountersSurviveRedaction() {
        val lines = listOf(
            "Microphone: start type=telephony source=VOICE_COMMUNICATION codec=OPUS rate=48000 channels=1 frameMs=20 routedDeviceType=15",
            "Microphone: failure type=speechrecognition source=VOICE_RECOGNITION codec=LPCM rate=16000 channels=1 frameMs=20 stage=READ error=none code=-3",
            "Microphone: stats type=telephony source=VOICE_COMMUNICATION codec=OPUS rate=48000 channels=1 frameMs=20 routedDeviceType=15 captureBytes=1920 reads=2 zeroReads=1 readErrors=0 readMaxMs=30 encodedFrames=1 emptyEncodedFrames=1 udpSent=2 sendErrors=1 sendGapMaxMs=30 ended=false",
        )
        for (line in lines) assertEquals(line, DiagnosticRedactor.redact(line))
        assertNull(DiagnosticRedactor.redact("Microphone: payload=private-audio"))
        assertFalse(DiagnosticRedactor.redact("Microphone: failure peer=192.168.49.1")!!.contains("192.168.49.1"))
    }

    @Test fun connectionTimingAndCachedServiceMetadataSurviveWithoutPersonalIdentifiers() {
        val lines = listOf(
            "CONNECTION_DIAGNOSTIC attempt=2 phase=CONTROL wired io final readCalls=105 writeCalls=50 readTimeouts=3 ends=0 failures=1 maxReadMs=909 maxWriteMs=1937",
            "CONNECTION_DIAGNOSTIC attempt=2 phase=WIRELESS Bluetooth snapshot point=after-failure enabled=true bondState=12 cachedServiceCount=5 cachedIap2Service=false",
            "CONNECTION_DIAGNOSTIC generation=2 restart teardownWaitCompleted=false elapsedMs=4000",
            "CONNECTION_DIAGNOSTIC attempt=2 phase=USB_DISCOVERY USB configuration ready=true configurationId=6 reenumerationAttempts=0 action=reuse-descriptors",
        )
        for (line in lines) assertEquals(line, DiagnosticRedactor.redact(line))
        assertNull(DiagnosticRedactor.redact("CONNECTION_DIAGNOSTIC attempt=2 payload=private-data"))
        assertFalse(DiagnosticRedactor.redact("CONNECTION_DIAGNOSTIC attempt=2 peer=192.168.49.1 id=0123456789abcdef0123456789abcdef")!!.contains("192.168.49.1"))
    }
    @Test fun savedDriveReportKeepsMediaPerformanceCounters() {
        val folder = Files.createTempDirectory("diplay-media-report").toFile()
        try {
            val audio = "audio stats audioType=media codec=AAC_LC rx=215 dropped=0 underruns=+3 queue=2 playing=true maxGapMs=420 sinceRxMs=10 maxWriteMs=22 decoderDroppedTotal=0 outputBuffersTotal=212 ended=true"
            val video = "Video: video stats rx=29.8fps shown=29.8fps maxGap=150ms kbps=4000 recoveries=0 touch2frame avg=85ms max=110ms n=3 touchSendMax=1ms"
            SessionLogFile(folder.resolve("diplay.log")).use {
                it.reset("started")
                it.append(audio)
                it.append(video)
            }
            val report = folder.resolve("diplay.log").readText()
            assertTrue(report.contains(audio))
            assertTrue(report.contains(video))
        } finally { folder.deleteRecursively() }
    }
    @Test fun payloadAndCredentialLinesNeverReachReports() {
        for (line in listOf("TRACE IAP2 tx key", "hotspot passphrase=secret", "token=secret", "certificate bytes=607", "rx body={phone: 'Jane'}", "ok\nsecret", "wifi ssid=Home", "wireless name=Jane Smith’s iPhone")) {
            assertNull(line, DiagnosticRedactor.redact(line))
        }
    }
    @Test fun controlPortPacketBytesStayOutOfReportsWhileTheTimelineFiguresSurvive() {
        // Raw bytes of what the phone sent to an audio control port: logcat only.
        assertNull(DiagnosticRedactor.redact("Audio control type=102 audioStream=7 audioType=media streamConnectionID=10407024132439559473 " +
            "localControlPort=51234 from=192.168.43.20:6001 event=control_packet payloadType=212 seen=1 bytes=20 " +
            "receivedAtNs=77 headHex=90d40007000003e8 announcedRtpSample=1000 announcedPhoneNs=1000000000 announcedSecondRtpSample=3000"))
        // The 52 feedback line as recorded on the vehicle, followed by the figures derived from an announcement.
        val line = "AAC: stream=e67fe9aac6 event=feedback_timing sampledAtNs=992664662785 rate=48000 firstRtpSample=0 " +
            "feedbackRtpSample=80896 negotiatedLatencyMs=1000 legacyRtpSample=80462 feedbackSource=playback_head " +
            "playbackHeadFrames=87552 streamConnectionID=10407024132439559473 latestReceivedRtpSample=112640 " +
            "rxAheadOfFeedbackMs=661 legacyAheadOfFeedbackMs=-9 outputLatencyFrames=7680 outputLatency=platform:160ms " +
            "audioStream=2147483647 controlPackets=12 timeAnnouncements=9 announcedAheadOfFeedbackMs=1012 announcedSecondAheadMs=1000 " +
            "phoneClock=synced phoneClockRttUs=1500 announcedRxLagUs=2000 announcedAgeMs=498 " +
            "announcedRtpSample=4294967295 announcedPhoneNs=4294967295999999999 announcedSecondRtpSample=4294967295"
        val kept = DiagnosticRedactor.redact(line)!!
        assertTrue(kept, kept.contains(" audioStream=2147483647 controlPackets=12 timeAnnouncements=9 announcedAheadOfFeedbackMs=1012 announcedSecondAheadMs=1000 phoneClock=synced "))
    }
    @Test fun stateTransitionsSurviveWithoutAddressesOrIdentifiers() {
        val line = DiagnosticRedactor.redact("connected peer=C0:A6:00:29:58:0A ip=192.168.31.71 id=0123456789abcdef0123456789abcdef ipv6=fe80::1234:5678:abcd:9%p2p0")!!
        assertTrue(line.contains("connected"))
        assertFalse(line.contains("C0:A6")); assertFalse(line.contains("192.168")); assertFalse(line.contains("012345")); assertFalse(line.contains("fe80"))
    }
    @Test fun logRotationIsBoundedAndRedactionHappensBeforeDisk() {
        val folder = Files.createTempDirectory("diplay-log-test").toFile()
        try {
            val log = SessionLogFile(folder.resolve("diplay.log"))
            log.reset("started")
            log.append("password=secret")
            repeat(1600) { log.append("connection state " + "x".repeat(690)) }
            log.append("CarPlay connected")
            log.close()
            assertTrue(folder.resolve("diplay.log").length() <= SessionLogFile.MAX_BYTES + 701)
            assertTrue(folder.resolve("previous.log").length() <= SessionLogFile.MAX_BYTES + 701)
            assertTrue(folder.resolve("diplay.log").readText().contains("CarPlay connected"))
            assertFalse(folder.listFiles()!!.any { it.readText().contains("secret") })
        } finally { folder.deleteRecursively() }
    }
    @Test fun failuresSurviveLaterSuccessfulSessionsAndOldestHistoryExpires() {
        val folder = Files.createTempDirectory("diplay-history-test").toFile()
        try {
            repeat(10) { session ->
                SessionLogFile(folder.resolve("diplay.log")).use {
                    it.reset("session=$session")
                    it.append(if (session == 3) "Wi-Fi P2P create rejected code=0" else "CarPlay connected")
                    it.append("password=secret")
                }
            }
            val history = SessionLogFile.REPORT_NAMES.map { folder.resolve(it).readText() }
            assertEquals(8, folder.listFiles()!!.size)
            assertTrue(history.first().contains("session=2"))
            assertTrue(history.last().contains("session=9"))
            assertTrue(history.any { it.contains("rejected code=0") })
            assertFalse(history.any { it.contains("secret") })
        } finally { folder.deleteRecursively() }
    }
    @Test fun safeWifiMetadataSurvivesWithoutWeakeningCredentialFilters() {
        val lines = listOf(
            "Wi-Fi P2P preflight wifiEnabled=true locationEnabled=false permissionGranted=true stationMHz=5180",
            "Wi-Fi P2P create mode=FIXED_2_GHZ frequencyMHz=2437",
            "Wi-Fi P2P create rejected code=0 reason=generic error",
            "Wi-Fi P2P ready mode=FIXED_2_GHZ band=2.4 GHz channel=6 frequencyMHz=2437",
            "Wi-Fi P2P channel requestedMHz=2437 actualMHz=2412 matched=false",
            "wireless hotspot backend=Wi-Fi P2P iface=p2p0 host=192.168.49.1 band=5 GHz channel=36 frequency=5180MHz",
        )
        for (line in lines) assertNotNull(line, DiagnosticRedactor.redact(line))
        assertFalse(DiagnosticRedactor.redact(lines.last())!!.contains("192.168.49.1"))
    }
}
