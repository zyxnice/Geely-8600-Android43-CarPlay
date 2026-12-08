package com.shilapi.xcertplay.airplay

import java.io.File
import java.io.OutputStream

/** Optional diagnostic capability, bound to one storage-owner generation. Refusal never stops audio. */
fun interface AudioCaptureOutputProvider {
    /** Called once per setup, never on a packet callback. All buffers and revocation belong to the provider. */
    fun open(directory: File, streamType: Int, audioType: String, maxPayloadBytes: Long): AudioCaptureOutput?
}

/** Closing [stream] confirms that the provider's buffers cannot write after its reservation is released. */
data class AudioCaptureOutput(val file: File, val stream: OutputStream)
