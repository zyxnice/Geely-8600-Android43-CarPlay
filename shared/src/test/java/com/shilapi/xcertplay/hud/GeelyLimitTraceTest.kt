// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.hud.NavigationTestFrames.fields
import com.shilapi.xcertplay.hud.NavigationTestFrames.route
import com.shilapi.xcertplay.hud.NavigationTestFrames.tlv
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.*
import org.junit.Test

class GeelyLimitTraceTest {
    private var now = 10L
    private val reports = mutableListOf<GeelyNavigationReport>()
    private val trace = GeelyLimitTrace(reports::add)
    private val capture = GeelyNavigationFields({}).also { it.limits = trace }
    private val observer = GeelyNavigationObserver({}, capture) { now }
    private val token = observer.beginChannel()
    private fun prompt(text: String) = Iap2Frame(0x5202, tlv(2, *text.toByteArray().map { it.toInt() }.toIntArray()))
    private fun end() = observer.accept(token, Iap2Frame(0x5201, tlv(1, 0)))

    @Test fun separateHintsWithoutRawText() {
        observer.accept(token, route())
        observer.accept(token, prompt("华宁路，当前道路限速60km/h，前方电子眼限速40，限速50 mph"))
        observer.accept(token, prompt("红灯倒计时60秒，实际车速80km/h，测速距离120米，限速300"))
        end()
        val lines = reports.single().lines.joinToString("\n")
        assertTrue(lines.contains("hint=road value=60 unit=kmh"))
        assertTrue(lines.contains("hint=camera value=40 unit=unknown"))
        assertTrue(lines.contains("hint=unspecified value=50 unit=mph"))
        assertFalse(lines.contains("华宁路"))
        assertEquals(3, Regex("hint=").findAll(lines).count())
    }

    @Test fun earlyPromptMustBeFreshAndFromTheSameRoute() {
        observer.accept(token, prompt("电子眼限速40"))
        now += 5_000_000_000L
        observer.accept(token, prompt("道路限速50"))
        end()
        observer.accept(token, prompt("道路限速60"))
        observer.pause()
        observer.resume()
        observer.accept(token, prompt("电子眼限速80"))
        observer.accept(token, route())
        end()
        val hint = reports.single().lines.single { "hint=" in it }
        assertTrue(hint.contains("hint=camera value=80 unit=unknown early=1"))
    }

    @Test fun preservesWidthZeroAndTimingWithoutMislabelingLaneCodesOrDistances() {
        observer.accept(token, Iap2Frame(0x5201, fields(tlv(1, 1), tlv(14, 0, 60),
            tlv(30, 0, 0, 0, 0, 0, 0, 2, 88), tlv(31, 0), tlv(32, 0, 0, 20, 30))))
        observer.accept(token, Iap2Frame(0x5204, tlv(30, 80)))
        observer.accept(token, Iap2Frame(0x5202, fields(tlv(5, 0, 0, 0, 40), tlv(11, 40))))
        observer.accept(token, Iap2Frame(0x5201, tlv(31, 100) + byteArrayOf(3)))
        end()
        val lines = reports.single().lines.joinToString("\n")
        assertTrue(lines.contains("ns=10 msg=5201 field=30/8 rawNumber=600"))
        assertTrue(lines.contains("field=31/1 rawNumber=0"))
        assertTrue(lines.contains("field=32/4 opaque"))
        assertTrue(lines.contains("msg=5204 field=30/1 laneShape"))
        assertTrue(lines.contains("msg=5202 field=11/1 rawNumber=40"))
        assertTrue(lines.contains("malformed=5201"))
        assertEquals(3, Regex("rawNumber=").findAll(lines).count())
        assertFalse(lines.contains("hint="))
    }

    @Test fun routeEndPauseHandoffAndTimeoutsIsolateVisualHistory() {
        end()
        assertTrue(reports.isEmpty())
        observer.accept(token, route())
        val old = LimitVisualWindow.active(now)!!
        assertNull(LimitVisualWindow.active(now - 1))
        assertNull(LimitVisualWindow.active(now + 10_000_000_000L))
        old.sampled(now, 100, listOf("not permitted", "90,42,30," + "a".repeat(96)))
        observer.pause()
        assertNull(LimitVisualWindow.active(now))
        observer.resume()
        observer.accept(token, route())
        old.sampled(now, 200, emptyList())
        LimitVisualWindow.active(now)!!.unavailable(now, LimitVisualWindow.Stage.LAYOUT)
        observer.beginChannel()
        assertFalse(observer.accept(token, route()))
        assertEquals(listOf("limit-pause", "limit-handoff"), reports.map { it.reason })
        assertTrue(reports[0].lines.last().contains("signs=1"))
        assertFalse(reports[0].lines.last().contains("permitted"))
        assertTrue(reports[1].lines.last().endsWith("unavailable stage=LAYOUT"))
        assertNull(LimitVisualWindow.active(now))
    }

    @Test fun hourLongGuidanceCheckpointsBeforeEnd() {
        repeat(3600) {
            observer.accept(token, route())
            now += 1_000_000_000L
            observer.tick()
        }
        assertEquals(30, reports.size)
        end()
        end()
        assertEquals(31, reports.size)
        assertEquals("limit-routeEnd", reports.last().reason)
        assertEquals(3600, reports.sumOf { it.lines.count { line -> "state=1" in line } })
        assertTrue(reports.all { it.droppedLines == 0 && it.lines.sumOf(String::length) < 65536 })
    }
}
