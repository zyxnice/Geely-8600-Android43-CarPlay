# Vendored JmDNS 3.6.3

JmDNS 3.6.3 is built from the official sources jar
(`org.jmdns:jmdns:3.6.3:jmdns-3.6.3-sources.jar`) and kept in this module so the Android
compatibility work is reviewable as source rather than as an opaque artifact. The upstream licence is
Apache License 2.0 and is retained verbatim at
`src/main/resources/META-INF/LICENSE`; `docs/THIRD_PARTY_NOTICES.md` already lists JmDNS.

Only the classes under `javax/jmdns/**` are changed. Most changes exist because Android 4.3
(API 18) lacks the API involved and leave mDNS behaviour as upstream. The exceptions are listed
under "Functional change" and "Timing and lookup changes" below; the second group changes how long
two local waits take, not what is sent on the wire.

## Functional change

| File | Change | Reason |
|---|---|---|
| `impl/JmDNSImpl.openMulticastSocket` | `MulticastSocket` is created unbound, `setReuseAddress(true)` is applied, then it is bound | `new MulticastSocket(SocketAddress)` binds *before* address reuse can be enabled, so the bind fails with `EADDRINUSE` whenever Android's own `mdnsd` already holds UDP 5353. Group selection, interface binding, `joinGroup`, TTL, `closeMulticastSocket` and error recovery are unchanged. |

## Timing and lookup changes (2026-12-10)

These were made to shorten the wireless CarPlay bring-up and teardown. They are measured on a
development host only; see `docs/aegis/work/2026-12-08-app-performance/90-evidence.md`.

| File | Change | Reason and effect |
|---|---|---|
| `impl/JmDNSImpl.closeMulticastSocket` | After closing the socket, the wait for the listener thread to end is `Thread.join(1000)` in a loop instead of `wait(1000)` on the JmDNS monitor in a loop | Upstream waits on the monitor "expecting notification", but nothing in the library notifies that monitor when the listener ends, so a close that finds the listener still alive at that point (every one measured) sits out a full second while the thread ends within milliseconds. `join` is woken by the thread's own termination. The loop still leaves only when the listener thread is dead, and re-checks at the same one-second interval. Upstream avoided `join` because the joining thread once held a lock the listener needed; neither caller of this method (`close()`, `__recover()`) holds the JmDNS monitor or the IO lock at this point. |
| `impl/HostInfo.newHostInfo` | When the caller supplies a non-empty name, the name comparison that calls `InetAddress.getHostName()` is skipped | The supplied name was kept whichever way that comparison went, so the reverse lookup behind `getHostName()` could not change the result; for an address built from numeric text it is a blocking resolver call. With no name, or an empty one, the code runs as upstream, lookup included. |

Nothing sent on the wire changes. In particular the goodbye (TTL 0) rounds sent by `close()` keep
upstream's pacing of one second (`ANNOUNCE_WAIT_INTERVAL`), as RFC 6762 section 6 requires between
multicasts of the same record, so a close still takes about two seconds. A shorter spacing was
tried and withdrawn for that reason. Probing and announcing also keep upstream's one-second pacing,
so a newly created responder answers for its service about five seconds after creation.

## Local diagnostics

`impl/H52MdnsDiagnostics` (added earlier for the H52 work, not part of upstream) logs a one-line
summary of the first twelve packets in each direction; it is called from `impl/SocketListener` and
`impl/JmDNSImpl.send` and does not change what is sent or handled.

## API-level compatibility

These are mechanical substitutions with identical semantics; they exist because the corresponding
API postdates Android 4.3.

| File | Upstream API | API level | Replacement |
|---|---|---|---|
| `impl/DNSEntry`, `impl/DNSRecord`, `impl/util/ByteWrangler` | `java.nio.charset.StandardCharsets.UTF_8` | 19 | `Charset.forName("UTF-8")` |
| `impl/DNSRecord` | `java.util.Objects.equals` | 19 | private `nullSafeEquals` with the same null-safe behaviour |
| `impl/DNSCache` | `Collection.removeIf` | 24 | `Iterator.remove` filtering loop |
| `impl/DNSIncoming` | `Map.forEach` | 24 | `entrySet` loop |
| `impl/ServiceInfoImpl` | `Map.getOrDefault` | 24 | `containsKey ? get : default`, so a present key holding `null` still yields `null` as upstream does |
| `impl/SocketListener` | `Stream.anyMatch` | 24 | `for` loop; an empty question list still means "not unique" |

`ConcurrentMap.putIfAbsent` / `replace` are *not* touched: they are original interface methods
available since API 1, and replacing them would change the atomicity they provide.
