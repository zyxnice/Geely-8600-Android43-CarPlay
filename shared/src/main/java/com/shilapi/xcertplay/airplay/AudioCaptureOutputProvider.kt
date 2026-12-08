package com.shilapi.xcertplay.airplay

import java.io.File
import java.io.OutputStream

/** Optional, generation-bound diagnostic capability. Request must not wait for storage on SETUP. */
fun interface AudioCaptureOutputProvider {
    /** Called once per setup. Exactly one readiness/refusal callback; packets before readiness are not buffered. */
    fun request(directory: File, streamType: Int, audioType: String, maxPayloadBytes: Long,
        ready: (AudioCaptureOutput?) -> Unit)
}

/** Provider owns all disk buffering; close confirms no buffer may write after reservation release. */
data class AudioCaptureOutput(val file: File, val stream: OutputStream)
