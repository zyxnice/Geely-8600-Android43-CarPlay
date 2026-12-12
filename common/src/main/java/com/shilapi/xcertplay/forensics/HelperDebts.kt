package com.shilapi.xcertplay.forensics

import java.io.File

/**
 * Owner of every external helper output whose writer is not confirmed gone (this process's unconfirmed
 * calls and leftovers of earlier app processes). Leftovers are restored as store DEBTS ([ForensicsStore.adoptDebt],
 * never refused) by [restore], which the runtime runs BEFORE any new allocation (emergency log, black box,
 * capture, incidents); every later reservation then fails closed while the debts are outstanding.
 */
class HelperDebts(
    private val store: ForensicsStore,
    private val privileged: () -> PrivilegedEvidence?,
    private val bootId: () -> String?,
    private val elapsed: () -> Long,
    private val monotonic: () -> Long,
) {
    class Entry(val directory: File, val claimFile: File, val hold: Reservation?, val phase: String,
                val inProcess: Boolean, val notBeforeNs: Long, val claim: HelperClaim?)

    private val lock = Any()
    private val entries = ArrayList<Entry>()

    val count: Int get() = synchronized(lock) { entries.size }
    fun names(): List<String> = synchronized(lock) { entries.map { it.directory.name } }

    fun add(entry: Entry) = synchronized(lock) { entries += entry }

    /**
     * Evidence that the writer cannot write any more:
     * - /proc has no process carrying its token (works across app restarts; UNKNOWN is not "gone");
     * - in this process: the OEM call returned (and, after a transport failure, the hard deadline passed);
     * - its claim is from another boot (a reboot killed it);
     * - liveness unknown, same boot: the helper's own hard deadline (elapsed realtime) has passed.
     * The app's in-memory flight state is NEVER used for writers of an earlier app process.
     */
    fun writerGone(entry: Entry): Boolean {
        val helper = privileged()
        val alive = helper?.writerAlive(entry.directory.name)
        if (alive == false) return true
        if (entry.inProcess && helper?.writerIdle() == true && monotonic() >= entry.notBeforeNs) return true
        if (entry.inProcess) return false
        val claim = entry.claim ?: return false
        val boot = bootId()
        if (claim.boot != null && boot != null && claim.boot != boot) return true
        return alive == null && claim.boot != null && claim.boot == boot && elapsed() > claim.deadlineElapsedMs
    }

    /** Deletes outputs whose writer is confirmed gone and releases their budget; returns log lines. */
    fun release(): List<String> {
        val ready = synchronized(lock) { entries.filter { writerGone(it) } }
        ready.forEach {
            FileSafety.deleteOwned(it.directory)
            it.claimFile.delete()
            it.hold?.release()
        }
        synchronized(lock) { entries.removeAll(ready) }
        return ready.map { "HELPER_OUTPUT_RELEASED_AFTER_WRITER_EXIT ${it.directory.name} phase=${it.phase}" }
    }

    /**
     * Startup, before any allocation: helper outputs and claims left by an earlier app process. A writer that
     * is confirmed gone is removed; otherwise its claimed maximum is adopted as a debt (nothing is deleted
     * early, nothing new can be granted beyond the cap). Returns log lines for the emergency log.
     */
    fun restore(): List<String> {
        val log = ArrayList<String>()
        val tokens = store.helperOut.listFiles().orEmpty().filter { !FileSafety.isSymlink(it) }.mapNotNull { file ->
            when {
                OwnedNames.helperOutput.matches(file.name) -> file.name
                OwnedNames.helperClaim.matches(file.name) -> file.name.removeSuffix(".claim")
                else -> null
            }
        }.toSortedSet()
        val known = synchronized(lock) { entries.map { it.directory.name }.toSet() }
        for (token in tokens) {
            if (token in known) continue
            val directory = File(store.helperOut, token)
            val claimFile = File(store.helperOut, "$token.claim")
            val claim = HelperClaim.read(claimFile)
            val candidate = Entry(directory, claimFile, null, "leftover", false, 0L, claim)
            if (writerGone(candidate)) {
                FileSafety.deleteOwned(directory)
                claimFile.delete()
                log += "HELPER_OUTPUT_LEFTOVER_REMOVED $token claim=${claim?.text()?.replace('\n', ' ') ?: "none"}"
                continue
            }
            val maxBytes = (claim?.maxBytes ?: HELPER_MAX_BYTES) + ((claim?.maxFiles ?: HELPER_MAX_FILES) + 2) * store.blockBytes
            val debt = store.adoptDebt(maxBytes, listOf(directory, claimFile), "helper:leftover")
            add(Entry(directory, claimFile, debt, "leftover", false, 0L, claim))
            log += "HELPER_OUTPUT_LEFTOVER_ADOPTED_AS_DEBT $token bytes=$maxBytes overLimit=${store.describe(store::overLimitBytes)}"
        }
        return log
    }
}
