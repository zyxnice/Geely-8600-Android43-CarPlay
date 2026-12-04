#ifndef DIPLAY_FORENSICS_CAPTURE_H
#define DIPLAY_FORENSICS_CAPTURE_H

#include <stddef.h>
#include <stdint.h>

/*
 * Header-only, TARGET-only packet capture (ADR-0016, S7). Portable parts (parser, target check,
 * lengths, filter program, segment writer) are host-tested; the AF_PACKET loop is Linux-only.
 *
 * Target: TCP whose car-side port is the AirPlay control listener port (either direction) on the
 * bound hotspot interface. IPv4 is filtered in the kernel; IPv6 (extension headers) is accepted by
 * the kernel and filtered in user space BEFORE anything is written. Nothing else reaches disk.
 *
 * The kernel copies at most FX_SNAP bytes; user space writes only up to the end of the last
 * recognized header. The record's original length comes from PACKET_AUXDATA tp_len (the length
 * before the filter trimmed the packet) - NOT from recvmsg(MSG_TRUNC), which returns the trimmed
 * length. Without auxdata the IP-declared length is used and counted as such.
 */

#define FX_SNAP 192u
#define FX_SNAP_COUNT_ONLY 64u
#define FX_SLL_LEN 16u
#define FX_LINKTYPE_LINUX_SLL 113u
#define FX_PCAP_GLOBAL_LEN 24u
#define FX_PCAP_RECORD_LEN 16u

/* Header parse outcome. */
enum {
    FX_HDR_OK = 0,        /* every header up to the transport header (or the stop point) is complete */
    FX_HDR_TRUNCATED = 1, /* the snapshot ended inside a header: `keep` = bytes captured */
    FX_HDR_INVALID = 2,   /* malformed: `keep` = the minimal fixed header that was present */
    FX_HDR_NON_IP = 3     /* not IPv4/IPv6: nothing beyond the link header is kept */
};

typedef struct {
    size_t keep;     /* bytes of the L3 buffer to write (never payload) */
    int status;      /* FX_HDR_* */
    int l4_protocol; /* final next-header value, -1 if unknown */
    int fragment;    /* 1 for a non-first fragment (no transport header present) */
    long l4_offset;  /* offset of the transport header in the L3 buffer, -1 if none/unknown */
} fx_header;

void fx_header_parse(const uint8_t *packet, size_t caplen, size_t wirelen, uint16_t ethertype, fx_header *out);

/* Target decision (user space, before writing). */
enum {
    FX_TARGET_YES = 0,
    FX_TARGET_OTHER_PORT = 1,   /* TCP, but neither port is the control port */
    FX_TARGET_NOT_TCP = 2,      /* UDP/ICMP/other transport (e.g. media) */
    FX_TARGET_FRAGMENT = 3,     /* non-first fragment: not attributable */
    FX_TARGET_UNPARSED = 4,     /* transport header not reached (truncated/invalid) */
    FX_TARGET_VLAN = 5,         /* tagged frame: UNSUPPORTED, counted as a gap */
    FX_TARGET_NON_IP = 6
};
int fx_target_match(const uint8_t *l3, size_t caplen, uint16_t ethertype, const fx_header *header, uint16_t port);

/* Length sources. */
enum { FX_ORIG_AUXDATA = 0, FX_ORIG_IP_DECLARED = 1, FX_ORIG_CAPTURED_ONLY = 2 };
/*
 * `received` is recvmsg()'s return (may exceed `buffer_size` with MSG_TRUNC); the parser may only read
 * `*caplen = min(received, buffer_size)` bytes. The original length is aux_len when present (and not
 * smaller than caplen), else the IP-declared length, else caplen (flagged). Returns FX_ORIG_*.
 */
int fx_packet_lengths(long received, size_t buffer_size, int have_aux, uint32_t aux_len, const uint8_t *l3,
                      uint16_t ethertype, size_t *caplen, size_t *origlen);

/* Classic BPF instruction (same layout as struct sock_filter). */
typedef struct {
    uint16_t code;
    uint8_t jt;
    uint8_t jf;
    uint32_t k;
} fx_bpf_insn;

#define FX_SKF_AD_OFF (-0x1000)
#define FX_SKF_AD_PROTOCOL 0

/*
 * Capture filter for control port `port` (data-link-less SOCK_DGRAM view, offsets from the L3 header):
 * IPv4 TCP with sport or dport == port -> FX_SNAP; IPv4 non-first fragments -> FX_SNAP_COUNT_ONLY
 * (counted, never written); IPv6 -> FX_SNAP (user space filters); 802.1Q/802.1ad -> FX_SNAP_COUNT_ONLY
 * (counted as unsupported); everything else -> 0.
 */
int fx_filter_program(fx_bpf_insn *out, int capacity, uint16_t port);

/*
 * Append-only numbered segments `seg-<10 digits>.pcap` in a directory. A finished segment is never
 * modified again; the current one only grows. Rotation creates the next number (O_EXCL|O_NOFOLLOW)
 * and unlinks the oldest beyond `max_segments`. A reader that opened a segment keeps reading exactly
 * the bytes it planned even if the segment is unlinked afterwards; no in-place truncation exists.
 * A failed write abandons the current segment (rotation) so a torn record is never followed by more.
 */
typedef struct {
    int directory;
    int fd;
    uint64_t sequence;
    size_t segment_limit;
    uint32_t max_segments;
    size_t used;
    uint64_t records;
    uint64_t rotations;
    uint64_t write_errors;
    uint64_t removed;
} fx_segments;

int fx_segments_open(fx_segments *segments, int directory_fd, size_t segment_limit, uint32_t max_segments);
int fx_segments_write(fx_segments *segments, uint32_t seconds, uint32_t micros, const uint8_t sll[FX_SLL_LEN],
                      const uint8_t *l3, size_t keep, size_t origlen);
void fx_segments_close(fx_segments *segments);
void fx_segment_name(char out[32], uint64_t sequence);

/* Builds the 16-byte LINUX_SLL header (all fields big-endian). */
void fx_sll_header(uint8_t out[FX_SLL_LEN], uint16_t pkttype, uint16_t hatype, uint16_t halen,
                   const uint8_t *address, uint16_t protocol);

/*
 * Kernel PACKET_STATISTICS summary for status.txt. Counts are only reported as numbers when every read
 * succeeded: "kernel_stats=OK kernel_reads=N kernel_packets=P kernel_drops=D"; otherwise NOT_SAMPLED (no read
 * yet), ERROR:<errno> (no successful read) or PARTIAL:<errno> (some reads failed; totals are lower bounds,
 * printed with a "+" suffix). Never a plain 0 that could be mistaken for "confirmed no drops".
 */
int fx_kernel_stats_describe(uint64_t reads_ok, uint64_t reads_failed, int last_errno, uint64_t packets, uint64_t drops,
                             char *out, size_t size);

/* Lease: "<nonce> <counter>\n". Returns 1 valid (counter in *counter), 0 cancelled/mismatch. */
int fx_lease_parse(const char *text, size_t length, const char *nonce, uint64_t *counter);

typedef struct {
    const char *interface_name;
    const char *directory;      /* capture-<nonce> directory, owned by app_uid */
    const char *lease_path;
    const char *nonce;
    int app_uid;
    uint16_t control_port;
    size_t segment_limit;
    uint32_t max_segments;
    uint64_t lease_timeout_ms;  /* stop when the counter did not change for this long */
    uint64_t max_lifetime_ms;
} fx_capture_config;

/*
 * Linux. Order: open the app-owned directory (O_NOFOLLOW, owner check) and create `status.txt`
 * (O_EXCL|O_NOFOLLOW, fchown to app_uid) FIRST, so every later failure is recorded with its stage and
 * errno; then lease, packet socket + filter + auxdata + bind (bounded drain); then drop to app_uid
 * (setgroups(0), setresgid, setresuid; root not regainable); then segments. status.txt states:
 * STARTING -> RUNNING -> EXITED, or FAILED; every line carries nonce= and pid=.
 */
int fx_capture_run(const fx_capture_config *config, char *reason, size_t reason_size);

#define FX_CAPTURE_BAD_CONFIG (-200001)
#define FX_CAPTURE_DROP_FAILED (-200002)
#define FX_CAPTURE_OWNER (-200003)

#endif
