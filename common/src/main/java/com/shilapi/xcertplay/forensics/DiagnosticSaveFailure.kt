package com.shilapi.xcertplay.forensics

import java.io.IOException

/**
 * Why a diagnostic report (or an optional capture output) was not saved, as the user can act on it.
 * Decided at the place that refuses, never parsed back out of a message.
 */
enum class DiagnosticSaveFailure {
    /** The volume or the app's directory on it cannot be used or read yet. */
    STORAGE_NOT_READY,
    /** The free-space floor would be crossed. */
    LOW_SPACE,
    /** Existing diagnostic data already fills the diagnostic budget. */
    LIMIT_REACHED,
    /** The single disk worker is occupied (an incident is being recorded) or its queue is full. */
    BUSY,
    /** This generation is still starting or already stopping. */
    TRY_LATER,
    /** No budget owner is running in this process. */
    NOT_RUNNING,
    /** Anything else, including a failed write after admission. */
    OTHER,
}

/** An [IOException] for every existing caller; [failure] is for the two report entries. [message] keeps the detail for logs. */
class DiagnosticSaveException(val failure: DiagnosticSaveFailure, detail: String, cause: Throwable? = null) : IOException(detail, cause) {
    companion object {
        fun failureOf(error: Throwable?): DiagnosticSaveFailure = (error as? DiagnosticSaveException)?.failure ?: DiagnosticSaveFailure.OTHER
    }
}
