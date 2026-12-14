package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.hud.NavigationTestFrames.fields
import com.shilapi.xcertplay.hud.NavigationTestFrames.maneuver
import com.shilapi.xcertplay.hud.NavigationTestFrames.route
import com.shilapi.xcertplay.hud.NavigationTestFrames.tlv
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.*
import org.junit.Test

class GeelyNavigationFieldsTest {
    private var now = 5_000_000_000L
    private val lines = mutableListOf<String>()
    private val reports = mutableListOf<GeelyNavigationReport>()
    private val capture = GeelyNavigationFields(lines::add, reports::add)
    private val observer = GeelyNavigationObserver({}, capture) { now }
    private val channel = observer.beginChannel(7)
    private fun update(vararg values: ByteArray) =
        Iap2Frame(Iap2RouteState.ROUTE_GUIDANCE_UPDATE, fields(*values))

    @Test fun `no file for ready or repeated idle and one per completed route without a disconnect`() {
        observer.accept(channel, update(tlv(1, 0)))
        observer.pause()
        observer.resume()
        assertTrue(reports.isEmpty())
        for ((ordinal, end) in listOf(0, 2).withIndex()) {
            observer.accept(channel, update(tlv(1, 1), tlv(31, 40 + ordinal)))
            now += 3_000_000_000L
            observer.tick()
            assertEquals(ordinal, reports.size)
            observer.accept(channel, update(tlv(1, end)))
            assertEquals(ordinal + 1, reports.size)
            observer.accept(channel, update(tlv(1, end)))
        }
        observer.close()
        assertEquals(listOf("routeEnd", "routeEnd"), reports.map { it.reason })
        assertTrue(reports.first().lines.any { "31/1=40@" in it })
        assertTrue(reports.last().lines.any { "31/1=41@" in it })
        assertTrue(reports.last().lines.none { "31/1=40@" in it })
    }

    @Test fun `idle end repeats never leak into a new report even with an early maneuver`() {
        for (gap in listOf(0L, 3_000_000_000L)) {
            observer.accept(channel, route())
            observer.accept(channel, update(tlv(1, 0)))
            val before = reports.size
            observer.accept(channel, update(tlv(1, 0), tlv(31, 40)))
            observer.accept(channel, maneuver())
            observer.accept(channel, update(tlv(1, 2), tlv(31, 40)))
            now += gap
            observer.accept(channel, update(tlv(1, 1), tlv(31, 60)))
            observer.accept(channel, update(tlv(1, 2)))
            assertEquals(before + 1, reports.size)
            assertTrue(lines.any { "31/1=40@" in it })
            val saved = reports.last().lines
            assertTrue(saved.any { "msg=5202" in it })
            assertTrue(saved.none { "40@" in it })
            assertTrue(saved.any { "31/1=60@" in it })
        }
    }

    @Test fun `an interrupted active route survives a tick and each segment is reported only once`() {
        observer.accept(channel, route())
        now += 3_000_000_000L
        observer.tick()
        observer.pause()
        observer.pause()
        observer.resume()
        observer.accept(channel, route())
        val next = observer.beginChannel(8)
        assertFalse(observer.accept(channel, update(tlv(1, 0))))
        observer.accept(next, route())
        observer.close()
        observer.close()
        assertEquals(listOf("pause", "handoff", "close"), reports.map { it.reason })
        assertTrue(reports.first().lines.single().contains("reason=periodic"))
        assertTrue(reports[1].lines.single().contains("channel=7 "))
        assertTrue(reports.last().lines.single().contains("channel=8 "))
    }

    @Test fun `long guidance keeps bounded recent pages including the final change`() {
        observer.accept(channel, route())
        repeat(4500) {
            now += 2_100_000_000L
            observer.accept(channel, update(tlv(31, 40)))
        }
        observer.accept(channel, update(tlv(31, 60), tlv(1, 2)))
        val report = reports.single()
        assertTrue(lines.sumOf { it.length + 1 } > 512 * 1024)
        assertTrue(report.droppedLines > 0)
        assertTrue(report.lines.sumOf { it.length + 1 } <= 512 * 1024)
        assertEquals(lines.size - 1, report.droppedLines + report.lines.size)
        assertTrue(report.lines.last().contains(">60@"))
        assertTrue(report.lines.last().contains("reason=routeEnd"))
    }

    @Test fun `one window counts repeats and records changes using receive time, not dispatch time`() {
        val start = now
        now += 1_900_000_000L
        observer.accept(channel, update(tlv(31, 0, 40)), start)
        observer.accept(channel, update(tlv(31, 0, 40)), start + 10_000_000L)
        observer.accept(channel, update(tlv(31, 0, 60)), start + 120_000_000L)
        observer.accept(channel, update(tlv(31, 255, 255)), start + 800_000_000L)
        observer.tick()
        assertEquals(1, lines.size)
        now += 100_000_000L
        observer.tick()
        assertEquals(2, lines.size)
        assertTrue(lines.last().contains("fromMs=0 toMs=800 frames=4"))
        assertTrue(lines.last().contains("31/2=40@0>60@120>?@800#4~2"))
        repeat(200) { observer.tick() }
        assertEquals(2, lines.size)
    }

    @Test fun `only unknown small integers are visible and message ids stay separate`() {
        observer.accept(channel, update(tlv(1, 1), tlv(3, 65), tlv(5, 0, 0, 0, 70),
            tlv(10, 0, 0, 0, 50), tlv(13, 0, 12), tlv(31, 0, 0, 0, 30),
            tlv(32, 65, 66), tlv(33, 65, 66, 67), tlv(34, 1, 2, 3, 4, 5), tlv(35)))
        observer.accept(channel, Iap2Frame(0x5202, fields(tlv(4, 90), tlv(31, 80))))
        observer.accept(channel, Iap2Frame(0x5001, tlv(31, 123)))
        observer.close()
        val route = lines.single { "msg=5201" in it }
        val turn = lines.single { "msg=5202" in it }
        assertTrue(route.endsWith("1/1#1~0 3/1#1~0 5/4#1~0 10/4#1~0 13/2#1~0 " +
            "31/4=30@0#1~0 32/2#1~0 33/3#1~0 34/5#1~0 35/0#1~0"))
        assertTrue(turn.endsWith("4/1#1~0 31/1=80@0#1~0"))
        assertFalse(lines.any { "123@" in it || "ABC" in it })
    }

    @Test fun `malformed suffix rejects the entire delta and a later valid delta survives`() {
        observer.accept(channel, update(tlv(19, 90), byteArrayOf(0, 9, 0, 2)))
        observer.accept(channel, update(byteArrayOf(0, 0, 0, 1)))
        observer.accept(channel, update(byteArrayOf(1)))
        observer.accept(channel, update(tlv(19, 50)))
        observer.pause()
        assertTrue(lines.last().contains("frames=4 malformed=3"))
        assertTrue(lines.last().endsWith("19/1=50@0#1~0"))
        assertFalse(lines.any { "90@" in it })
    }

    @Test fun `pause switch end and close delimit sample windows`() {
        observer.accept(channel, update(tlv(20, 30)))
        observer.pause()
        assertTrue("reason=pause" in lines.last())
        observer.accept(channel, update(tlv(20, 31)))
        observer.resume()
        observer.accept(channel, update(tlv(20, 32)))
        val next = observer.beginChannel(8)
        assertTrue(lines.any { "channel=7 " in it && "reason=handoff" in it && "32@" in it })
        assertFalse(observer.accept(channel, update(tlv(20, 33))))
        observer.accept(next, maneuver())
        observer.accept(next, route())
        observer.accept(next, update(tlv(1, 2)))
        assertTrue(lines.any { "channel=8 msg=5201" in it && "reason=routeEnd" in it })
        observer.accept(next, update(tlv(20, 34)))
        observer.close()
        assertFalse(observer.accept(next, update(tlv(20, 35))))
        assertTrue(lines.last().endsWith("20/1=34@0#1~0"))
        assertFalse(lines.any { "31@" in it || "33@" in it || "35@" in it })
    }

    @Test fun `a burst has bounded pages and reports dropped shapes and excess changes`() {
        repeat(80) { step ->
            val values = (100..150).map { tlv(it, 100 + step) }
            observer.accept(channel, update(*values.toTypedArray()))
            now += 1_000_000L
        }
        observer.close()
        val parts = lines.drop(1)
        assertTrue(parts.size in 2..8)
        parts.forEachIndexed { index, part ->
            assertTrue("startNs=5000000000 seq=1 " in part)
            assertTrue("part=${index + 1}/${parts.size} " in part)
        }
        assertTrue(parts.all { it.length < 670 && "frames=80" in it && "omitted=1520" in it })
        assertTrue(parts.first().contains("100/1=100@0>101@1>102@2>103@3#80~79"))
        assertTrue(parts.last().contains("131/1="))
        assertTrue(parts.none { "132/1=" in it })
    }

    @Test fun `reused channel numbers keep separate keys even without the ready line`() {
        observer.accept(channel, update(tlv(31, 60)))
        now += 3_000_000_000L
        observer.tick()
        observer.accept(channel, update(tlv(31, 40)))
        now += 100_000_000L
        observer.beginChannel(channel)
        observer.accept(channel, update(tlv(31, 50)))
        observer.close()
        val pages = lines.filter { "msg=5201" in it }
        assertEquals(3, pages.size)
        assertTrue("startNs=5000000000 seq=1 " in pages[0])
        assertTrue("startNs=5000000000 seq=2 " in pages[1])
        assertTrue("startNs=8100000000 seq=1 " in pages[2])
    }
}
