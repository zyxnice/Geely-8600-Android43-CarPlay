package com.shilapi.xcertplay

import com.shilapi.xcertplay.compat.GeelyStockHotspotPolicy.Action
import org.junit.Assert.*
import org.junit.Test

class GeelyStockHotspotConsentTest {
    private fun ready() = GeelyStockHotspotConsent().apply {
        resume()
        attach()
    }
    @Test
    fun cancellationNeverProducesAnAction() {
        val gate = ready()
        val ticket = gate.offer(Action.ENABLE)!!
        gate.cancel(ticket)
        assertNull(gate.confirm(ticket))
    }
    @Test
    fun pauseResumeCannotReviveAnOldConfirmation() {
        val gate = ready()
        val ticket = gate.offer(Action.RESTORE)!!
        gate.pause()
        gate.resume()
        assertNull(gate.confirm(ticket))
    }
    @Test
    fun pageReplacementInvalidatesItsDialog() {
        val gate = ready()
        val ticket = gate.offer(Action.REBOOT)!!
        gate.detach()
        gate.attach()
        assertNull(gate.confirm(ticket))
    }
    @Test
    fun duplicatePositiveEventExecutesOnlyOnce() {
        val gate = ready()
        val ticket = gate.offer(Action.ENABLE)!!
        assertEquals(Action.ENABLE, gate.confirm(ticket))
        assertNull(gate.confirm(ticket))
    }
    @Test
    fun acceptedTransactionRemainsAcceptedAfterTheActivityStops() {
        val gate = ready()
        val ticket = gate.offer(Action.ENABLE)!!
        val accepted = gate.confirm(ticket)
        gate.pause()
        gate.detach()
        assertEquals(Action.ENABLE, accepted)
        assertNull(gate.confirm(ticket))
    }
    @Test
    fun aStaleCancelDoesNotCancelTheNewDialog() {
        val gate = ready()
        val first = gate.offer(Action.ENABLE)!!
        gate.cancel(first)
        val second = gate.offer(Action.RESTORE)!!
        gate.cancel(first)
        assertEquals(Action.RESTORE, gate.confirm(second))
    }
    @Test
    fun onlyAnAttachedResumedScreenCanOfferMaintenance() {
        val gate = GeelyStockHotspotConsent()
        assertNull(gate.offer(Action.ENABLE))
        gate.resume()
        assertNull(gate.offer(Action.ENABLE))
        gate.attach()
        assertNull(gate.offer(Action.STATUS))
        assertNotNull(gate.offer(Action.RESTORE))
    }
}
