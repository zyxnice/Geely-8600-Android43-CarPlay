#ifndef DIPLAY_FORENSICS_CAPTURE_H
#define DIPLAY_FORENSICS_CAPTURE_H

#include <stddef.h>
#include <stdint.h>

/*
 * Header-only packet capture (ADR-0016, S7). Portable parts (parser, filter program, pcap ring) are
 * host-tested; the AF_PACKET loop is Linux-only.
 *
 * The kernel filter returns at most FX_SNAP bytes per packet (so payload beyond FX_SNAP never leaves
 * the kernel); user space then parses the headers and writes ONLY the bytes up to the end of the last
 * recognized header. Payload bytes are never written to disk. The record's original length is the
 * full wire (L3) length reported by recvmsg(MSG_TRUNC).
 */

#define FX_SNAP 192u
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
} fx_header;

/*
 * Parses an L3 packet (`ethertype` from sockaddr_ll, host order). `caplen` bytes are available,
 * `wirelen` is the original length. Validates IPv4 version/IHL/total length/fragment offset,
 * IPv6 version/payload length and extension headers (hop-by-hop, routing, fragment, destination
 * options, AH; ESP and no-next-header stop), TCP data offset, UDP/ICMP/ICMPv6 fixed headers.
 * Always: out->keep <= caplen and out->keep <= the IP-declared length.
 */
void fx_header_parse(const uint8_t *packet, size_t caplen, size_t wirelen, uint16_t ethertype, fx_header *out);

/* Classic BPF instruction (same layout as struct sock_filter). */
typedef struct {
    uint16_t code;
    uint8_t jt;
    uint8_t jf;
    uint32_t k;
} fx_bpf_insn;

#define FX_SKF_AD_OFF (-0x1000)
#define FX_SKF_AD_PROTOCOL 0

/* Writes the capture filter (accept IPv4/IPv6 truncated to FX_SNAP, drop everything else). */
int fx_filter_program(fx_bpf_insn *out, int capacity);

/* Two-segment pcap ring: A and B alternate, each at most `segment_limit` bytes. */
typedef struct {
    int fd[2];
    int current;
    size_t segment_limit;
    size_t used;
    uint64_t records;
    uint64_t rotations;
    uint64_t write_errors;
} fx_ring;

/* Takes ownership of two already-open, empty, writable files; writes the first global header. */
int fx_ring_open(fx_ring *ring, int fd_a, int fd_b, size_t segment_limit);
/* Appends one record; rotates (truncating the other segment) when it would not fit. */
int fx_ring_write(fx_ring *ring, uint32_t seconds, uint32_t micros, const uint8_t sll[FX_SLL_LEN],
                  const uint8_t *l3, size_t keep, size_t wirelen);
void fx_ring_close(fx_ring *ring);

/* Builds the 16-byte LINUX_SLL header (all fields big-endian). */
void fx_sll_header(uint8_t out[FX_SLL_LEN], uint16_t pkttype, uint16_t hatype, uint16_t halen,
                   const uint8_t *address, uint16_t protocol);

/* Lease: "<nonce> <counter>\n". Returns 1 valid (counter in *counter), 0 cancelled/mismatch. */
int fx_lease_parse(const char *text, size_t length, const char *nonce, uint64_t *counter);

typedef struct {
    const char *interface_name;
    const char *directory;      /* capture-<nonce> directory, owned by app_uid */
    const char *lease_path;
    const char *nonce;
    int app_uid;
    size_t segment_limit;
    uint64_t lease_timeout_ms;  /* stop when the counter did not change for this long */
    uint64_t max_lifetime_ms;
} fx_capture_config;

/*
 * Linux: opens the packet socket + filter as root, binds the interface, then drops to app_uid
 * (setgroups(0), setresgid, setresuid; verifies root cannot be regained) BEFORE opening any output
 * file (openat on an O_NOFOLLOW directory fd, O_NOFOLLOW files). Loops until the lease is cancelled
 * or stale or the lifetime ends; writes `status.txt` about once per second. Returns 0 or -errno /
 * a negative FX_CAPTURE_* code; `reason` receives a short [a-z_] stop reason.
 */
int fx_capture_run(const fx_capture_config *config, char *reason, size_t reason_size);

#define FX_CAPTURE_BAD_CONFIG (-200001)
#define FX_CAPTURE_DROP_FAILED (-200002)
#define FX_CAPTURE_OWNER (-200003)

#endif
