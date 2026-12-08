package com.shilapi.xcertplay

import com.shilapi.xcertplay.compat.GeelyStockHotspotPolicy.Action

/** Main-thread confirmation ownership. Accepted root transactions retain their own lifecycle. */
internal class GeelyStockHotspotConsent {
    internal class Ticket(
        /** Fixed maintenance verb, never STATUS or a caller-selected command. */
        val action: Action,
        /** In-memory UI ownership generation; invalid after cancellation or lifecycle/page change. */
        internal val generation: Long,
    )

    private var resumed = false
    private var attached = false
    private var generation = 0L
    private var pending: Ticket? = null

    fun resume() {
        resumed = true
        invalidate()
    }
    fun pause() {
        resumed = false
        invalidate()
    }
    fun attach() {
        attached = true
        invalidate()
    }
    fun detach() {
        attached = false
        invalidate()
    }
    fun offer(action: Action): Ticket? {
        if (!resumed || !attached || pending != null || action == Action.STATUS) return null
        return Ticket(action, generation).also { pending = it }
    }
    fun confirm(ticket: Ticket): Action? {
        if (!resumed || !attached || pending !== ticket || ticket.generation != generation) return null
        pending = null
        generation++
        return ticket.action
    }
    fun cancel(ticket: Ticket) {
        if (pending === ticket) invalidate()
    }
    private fun invalidate() {
        pending = null
        generation++
    }
}
