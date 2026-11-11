package com.shilapi.xcertplay.transport;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;

/** Reuses only fully consumed USB chunks; queued and partially read chunks remain exclusively owned. */
final class UsbReadChunkPool {
    static final int QUEUE_CAPACITY = 64;
    private final ArrayBlockingQueue<Chunk> available = new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    /** Copy exactly the completed USB request, without retaining its reusable direct buffer. */
    Chunk copyFrom(ByteBuffer source, int count) {
        if (count <= 0 || count > 16384 || count > source.remaining()) {
            throw new IllegalArgumentException("Invalid completed USB request length");
        }
        Chunk chunk = available.poll();
        if (chunk == null) chunk = new Chunk();
        if (chunk.bytes.length < count) chunk.bytes = new byte[count];
        source.get(chunk.bytes, 0, count);
        chunk.length = count;
        return chunk;
    }

    /** Called once after the consumer has copied the last byte, never while a chunk is queued. */
    void release(Chunk chunk) {
        chunk.length = 0;
        // Keep one completed queue burst (at most 1 MiB) per endpoint. Retaining only eight
        // discarded most arrays after a full queue drained, causing allocation on the next burst.
        available.offer(chunk);
    }

    static final class Chunk {
        byte[] bytes = new byte[0];
        int length;
        // Written by producer before publication, read once when consumer first takes this chunk.
        long completedNs;
    }
}
