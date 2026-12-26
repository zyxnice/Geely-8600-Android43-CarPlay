// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.shilapi.xcertplay.hud.LimitVisualWindow
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** API 18 uses a direct Surface. Inspect an occasional independent picture, never request one. */
internal object LimitFrameSampler {
    private val busy = AtomicBoolean()
    @Volatile private var nextNs = Long.MIN_VALUE
    private val worker by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "diplay-limit-mask").apply { isDaemon = true }
        }
    }
    private val detector by lazy { LimitSignMask() }

    fun offer(frame: VideoJob.Frame, annexB: ByteArray, config: ByteArray, width: Int, height: Int) {
        val at = frame.receivedNs
        val target = LimitVisualWindow.active(at) ?: return
        target.sawAvc = true
        if (at < nextNs || busy.get() || !MediaCodecSupport.isH264KeyFrame(frame.nalus)) return
        target.sawIdr = true
        if (config.size >= 2 && config[0].toInt() == 1) target.profile = config[1].toInt() and 255
        if (annexB.size > 768 * 1024 || !busy.compareAndSet(false, true)) return
        nextNs = at + 4_000_000_000L
        try {
            // Both arrays belong to immutable video jobs. No UI, codec or file access on the caller.
            worker.execute {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    if (LimitVisualWindow.active(System.nanoTime()) !== target) return@execute
                    val started = System.nanoTime()
                    val signs = decode(config, annexB, width, height, target)
                    val elapsed = (System.nanoTime() - started) / 1_000_000L
                    target.sampled(at, elapsed, signs)
                    if (elapsed > 500) nextNs = at + 30_000_000_000L
                } catch (_: Exception) {
                    target.unavailable(at, target.stage)
                    nextNs = at + 60_000_000_000L
                } catch (_: OutOfMemoryError) {
                    nextNs = Long.MAX_VALUE
                    target.unavailable(at, LimitVisualWindow.Stage.MEMORY)
                } finally {
                    busy.set(false)
                }
            }
        } catch (_: RuntimeException) {
            nextNs = Long.MAX_VALUE
            busy.set(false)
        } catch (_: OutOfMemoryError) {
            nextNs = Long.MAX_VALUE
            busy.set(false)
        }
    }

    // Never contend for another hardware decoder. Missing software codec or unfamiliar layout
    // leaves the numeric trace intact and the report explicitly without visual evidence.
    @Suppress("DEPRECATION")
    private fun decode(config: ByteArray, picture: ByteArray, width: Int, height: Int,
                       target: LimitVisualWindow): List<String> {
        target.stage = LimitVisualWindow.Stage.CONFIG
        val (sps, pps) = MediaCodecSupport.avcParameterSets(config)
        require(sps.isNotEmpty() && pps.isNotEmpty())
        val start = byteArrayOf(0, 0, 0, 1)
        val format = MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(start + sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(start + pps))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, picture.size)
        }
        val codec = MediaCodec.createByCodecName("OMX.google.h264.decoder")
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            target.stage = LimitVisualWindow.Stage.INPUT
            val index = codec.dequeueInputBuffer(200_000L)
            check(index >= 0)
            val input = codec.inputBuffers[index]
            input.clear()
            input.put(picture)
            // Old SoftAVC may reconfigure output on the first picture. Keep EOS separate.
            codec.queueInputBuffer(index, 0, picture.size, 1, 0)
            val end = codec.dequeueInputBuffer(200_000L)
            if (end >= 0) codec.queueInputBuffer(end, 0, 0, 2, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            target.stage = LimitVisualWindow.Stage.OUTPUT
            val info = MediaCodec.BufferInfo()
            repeat(8) {
                val out = codec.dequeueOutputBuffer(info, 100_000L)
                if (out >= 0) {
                    try {
                        if (info.size == 0) return@repeat
                        target.stage = LimitVisualWindow.Stage.LAYOUT
                        val output = codec.outputFormat
                        check(output.getInteger(MediaFormat.KEY_COLOR_FORMAT) ==
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
                        val w = output.getInteger(MediaFormat.KEY_WIDTH)
                        val h = output.getInteger(MediaFormat.KEY_HEIGHT)
                        val stride = if (output.containsKey("stride")) output.getInteger("stride") else w
                        val rows = if (output.containsKey("slice-height")) output.getInteger("slice-height") else h
                        val buffer = codec.outputBuffers[out]
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        return detector.fromPlanar(buffer.slice(), w, h, stride, rows)
                    } finally {
                        codec.releaseOutputBuffer(out, false)
                    }
                }
            }
            error("No decoded picture")
        } finally {
            codec.release()
        }
    }
}
