/*
 * Header-only capture core (see forensics_capture.h). C99, API-18 bionic compatible.
 */
#define _GNU_SOURCE 1 /* setresuid/setresgid/setgroups/openat/pread under -std=c99 */
#include "forensics_capture.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static uint16_t be16(const uint8_t *p) { return (uint16_t) ((p[0] << 8) | p[1]); }

static void put_be16(uint8_t *p, uint16_t value) {
    p[0] = (uint8_t) (value >> 8);
    p[1] = (uint8_t) value;
}

static void put_le32(uint8_t *p, uint32_t value) {
    p[0] = (uint8_t) value;
    p[1] = (uint8_t) (value >> 8);
    p[2] = (uint8_t) (value >> 16);
    p[3] = (uint8_t) (value >> 24);
}

static size_t min_size(size_t a, size_t b) { return a < b ? a : b; }

static void set(fx_header *out, int status, size_t keep) {
    out->status = status;
    out->keep = keep;
}

/* Transport header at `off`; `avail` = captured bytes inside the IP-declared `end`. */
static void transport(const uint8_t *p, size_t off, size_t avail, size_t end, int protocol, fx_header *out) {
    out->l4_protocol = protocol;
    out->l4_offset = (long) off;
    size_t fixed;
    switch (protocol) {
        case 6: { /* TCP */
            if (end < off + 20) { set(out, FX_HDR_INVALID, off); return; }
            if (avail < off + 13) { set(out, FX_HDR_TRUNCATED, avail); return; }
            size_t data_offset = (size_t) (p[off + 12] >> 4) * 4u;
            if (data_offset < 20 || off + data_offset > end) { set(out, FX_HDR_INVALID, min_size(avail, off + 20)); return; }
            if (avail < off + data_offset) { set(out, FX_HDR_TRUNCATED, avail); return; }
            set(out, FX_HDR_OK, off + data_offset);
            return;
        }
        case 17: /* UDP */
        case 1:  /* ICMP */
        case 58: /* ICMPv6 */
            fixed = 8;
            break;
        default: /* unknown transport: network header only */
            set(out, FX_HDR_OK, off);
            return;
    }
    if (end < off + fixed) { set(out, FX_HDR_INVALID, off); return; }
    if (avail < off + fixed) { set(out, FX_HDR_TRUNCATED, avail); return; }
    set(out, FX_HDR_OK, off + fixed);
}

static void parse_ipv4(const uint8_t *p, size_t caplen, size_t wirelen, fx_header *out) {
    if (caplen < 1 || (p[0] >> 4) != 4) { set(out, FX_HDR_INVALID, 0); return; }
    if (caplen < 20) { set(out, wirelen > caplen ? FX_HDR_TRUNCATED : FX_HDR_INVALID, caplen); return; }
    size_t ihl = (size_t) (p[0] & 0x0f) * 4u;
    size_t total = be16(p + 2);
    out->l4_protocol = p[9];
    if (ihl < 20 || total < ihl) { set(out, FX_HDR_INVALID, 20); return; }
    size_t avail = min_size(caplen, total);
    if (avail < ihl) { set(out, FX_HDR_TRUNCATED, avail); return; }
    if ((be16(p + 6) & 0x1fff) != 0) { /* non-first fragment: no transport header */
        out->fragment = 1;
        set(out, FX_HDR_OK, ihl);
        return;
    }
    transport(p, ihl, avail, total, p[9], out);
}

static void parse_ipv6(const uint8_t *p, size_t caplen, size_t wirelen, fx_header *out) {
    if (caplen >= 1 && (p[0] >> 4) != 6) { set(out, FX_HDR_INVALID, 0); return; }
    if (caplen < 40) { set(out, wirelen > caplen ? FX_HDR_TRUNCATED : FX_HDR_INVALID, caplen); return; }
    size_t payload = be16(p + 4);
    int next = p[6];
    /* Payload length 0 is only meaningful with a hop-by-hop jumbo option: then trust the wire length. */
    size_t end = payload == 0 && next == 0 ? wirelen : 40 + payload;
    size_t avail = min_size(caplen, end);
    size_t off = 40;
    for (int count = 0; count < 8; count++) {
        size_t length;
        out->l4_protocol = next;
        switch (next) {
            case 0:  /* hop-by-hop */
            case 43: /* routing */
            case 60: /* destination options */
            case 51: /* AH */
                if (end < off + 2) { set(out, FX_HDR_INVALID, off); return; }
                if (avail < off + 2) { set(out, FX_HDR_TRUNCATED, avail); return; }
                length = next == 51 ? ((size_t) p[off + 1] + 2u) * 4u : ((size_t) p[off + 1] + 1u) * 8u;
                if (end < off + length) { set(out, FX_HDR_INVALID, off); return; }
                if (avail < off + length) { set(out, FX_HDR_TRUNCATED, avail); return; }
                next = p[off];
                off += length;
                continue;
            case 44: { /* fragment */
                if (end < off + 8) { set(out, FX_HDR_INVALID, off); return; }
                if (avail < off + 8) { set(out, FX_HDR_TRUNCATED, avail); return; }
                int following = p[off];
                int offset = be16(p + off + 2) & 0xfff8;
                off += 8;
                if (offset != 0) {
                    out->fragment = 1;
                    out->l4_protocol = following;
                    set(out, FX_HDR_OK, off);
                    return;
                }
                next = following;
                continue;
            }
            case 50: /* ESP: SPI + sequence; the rest is encrypted payload */
                if (end < off + 8) { set(out, FX_HDR_INVALID, off); return; }
                if (avail < off + 8) { set(out, FX_HDR_TRUNCATED, avail); return; }
                set(out, FX_HDR_OK, off + 8);
                return;
            case 59: /* no next header */
                set(out, FX_HDR_OK, off);
                return;
            default:
                transport(p, off, avail, end, next, out);
                return;
        }
    }
    set(out, FX_HDR_INVALID, off); /* extension chain longer than 8 headers */
}

void fx_header_parse(const uint8_t *packet, size_t caplen, size_t wirelen, uint16_t ethertype, fx_header *out) {
    out->keep = 0;
    out->status = FX_HDR_NON_IP;
    out->l4_protocol = -1;
    out->fragment = 0;
    out->l4_offset = -1;
    if (packet == NULL) return;
    if (caplen > wirelen) caplen = wirelen;
    if (ethertype == 0x0800) parse_ipv4(packet, caplen, wirelen, out);
    else if (ethertype == 0x86dd) parse_ipv6(packet, caplen, wirelen, out);
    if (out->keep > caplen) out->keep = caplen; /* invariant, independent of the branches above */
}


int fx_target_match(const uint8_t *l3, size_t caplen, uint16_t ethertype, const fx_header *header, uint16_t port) {
    if (ethertype == 0x8100 || ethertype == 0x88a8) return FX_TARGET_VLAN;
    if (ethertype != 0x0800 && ethertype != 0x86dd) return FX_TARGET_NON_IP;
    if (header->fragment) return FX_TARGET_FRAGMENT;
    if (header->l4_protocol < 0) return FX_TARGET_UNPARSED;
    if (header->l4_protocol != 6) return FX_TARGET_NOT_TCP;
    if (header->l4_offset < 0 || (size_t) header->l4_offset + 4 > caplen) return FX_TARGET_UNPARSED;
    uint16_t source = be16(l3 + header->l4_offset);
    uint16_t destination = be16(l3 + header->l4_offset + 2);
    return source == port || destination == port ? FX_TARGET_YES : FX_TARGET_OTHER_PORT;
}

int fx_packet_lengths(long received, size_t buffer_size, int have_aux, uint32_t aux_len, const uint8_t *l3,
                      uint16_t ethertype, size_t *caplen, size_t *origlen) {
    size_t captured = received <= 0 ? 0 : ((size_t) received < buffer_size ? (size_t) received : buffer_size);
    *caplen = captured;
    if (have_aux && aux_len > 0 && aux_len >= captured) {
        *origlen = aux_len;
        return FX_ORIG_AUXDATA;
    }
    size_t declared = 0;
    if (ethertype == 0x0800 && captured >= 4 && (l3[0] >> 4) == 4) declared = be16(l3 + 2);
    else if (ethertype == 0x86dd && captured >= 6 && (l3[0] >> 4) == 6 && be16(l3 + 4) != 0) declared = 40u + be16(l3 + 4);
    if (declared >= captured && declared > 0) {
        *origlen = declared;
        return FX_ORIG_IP_DECLARED;
    }
    *origlen = captured;
    return FX_ORIG_CAPTURED_ONLY;
}

int fx_filter_program(fx_bpf_insn *out, int capacity, uint16_t port) {
    const fx_bpf_insn program[] = {
        /* 0 */ {0x20, 0, 0, (uint32_t) (FX_SKF_AD_OFF + FX_SKF_AD_PROTOCOL)}, /* ld proto (host order) */
        /* 1 */ {0x15, 3, 0, 0x0800},       /* IPv4 -> 5 */
        /* 2 */ {0x15, 13, 0, 0x86dd},      /* IPv6 -> 16 accept (user space filters) */
        /* 3 */ {0x15, 11, 0, 0x8100},      /* 802.1Q -> 15 count only */
        /* 4 */ {0x15, 10, 9, 0x88a8},      /* 802.1ad -> 15 count only, else 14 drop */
        /* 5 */ {0x30, 0, 0, 9},            /* ldb [9] protocol */
        /* 6 */ {0x15, 0, 7, 6},            /* TCP? else 14 drop */
        /* 7 */ {0x28, 0, 0, 6},            /* ldh [6] flags/fragment offset */
        /* 8 */ {0x45, 6, 0, 0x1fff},       /* non-first fragment -> 15 count only */
        /* 9 */ {0xb1, 0, 0, 0},            /* ldxb 4*([0]&0xf) */
        /* 10 */ {0x48, 0, 0, 0},           /* ldh [x+0] source port */
        /* 11 */ {0x15, 4, 0, port},        /* -> 16 accept */
        /* 12 */ {0x48, 0, 0, 2},           /* ldh [x+2] destination port */
        /* 13 */ {0x15, 2, 0, port},        /* -> 16 accept, else 14 drop */
        /* 14 */ {0x06, 0, 0, 0},           /* drop */
        /* 15 */ {0x06, 0, 0, FX_SNAP_COUNT_ONLY},
        /* 16 */ {0x06, 0, 0, FX_SNAP},
    };
    int count = (int) (sizeof(program) / sizeof(program[0]));
    if (out == NULL || capacity < count || port == 0) return -EINVAL;
    memcpy(out, program, sizeof(program));
    return count;
}

static int write_all(int fd, const uint8_t *data, size_t length) {
    while (length > 0) {
        ssize_t written = write(fd, data, length);
        if (written < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        if (written == 0) return -EIO;
        data += written;
        length -= (size_t) written;
    }
    return 0;
}

void fx_segment_name(char out[32], uint64_t sequence) {
    snprintf(out, 32, "seg-%010llu.pcap", (unsigned long long) sequence);
}

/* Creates segment `sequence` (never an existing file, never through a link) and applies retention. */
static int create_segment(fx_segments *segments) {
    char name[32];
    fx_segment_name(name, segments->sequence);
    int fd = openat(segments->directory, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return -errno;
    uint8_t header[FX_PCAP_GLOBAL_LEN];
    put_le32(header, 0xa1b2c3d4u);
    header[4] = 2; header[5] = 0; header[6] = 4; header[7] = 0; /* version 2.4 (LE) */
    put_le32(header + 8, 0);
    put_le32(header + 12, 0);
    put_le32(header + 16, FX_SLL_LEN + FX_SNAP);
    put_le32(header + 20, FX_LINKTYPE_LINUX_SLL);
    int result = write_all(fd, header, sizeof(header));
    if (result != 0) { close(fd); return result; }
    segments->fd = fd;
    segments->used = FX_PCAP_GLOBAL_LEN;
    if (segments->sequence >= segments->max_segments) {
        fx_segment_name(name, segments->sequence - segments->max_segments);
        if (unlinkat(segments->directory, name, 0) == 0) segments->removed++;
    }
    return 0;
}

static int rotate(fx_segments *segments) {
    if (segments->fd >= 0) close(segments->fd);
    segments->fd = -1;
    segments->sequence++;
    segments->rotations++;
    return create_segment(segments);
}

int fx_segments_open(fx_segments *segments, int directory_fd, size_t segment_limit, uint32_t max_segments) {
    if (segments == NULL || directory_fd < 0 || segment_limit < 4096 || max_segments < 2) return -EINVAL;
    memset(segments, 0, sizeof(*segments));
    segments->directory = directory_fd;
    segments->fd = -1;
    segments->segment_limit = segment_limit;
    segments->max_segments = max_segments;
    return create_segment(segments);
}

int fx_segments_write(fx_segments *segments, uint32_t seconds, uint32_t micros, const uint8_t sll[FX_SLL_LEN],
                      const uint8_t *l3, size_t keep, size_t origlen) {
    if (keep > FX_SNAP || keep > origlen) return -EINVAL;
    size_t record = FX_PCAP_RECORD_LEN + FX_SLL_LEN + keep;
    if (segments->fd < 0 || segments->used + record > segments->segment_limit) {
        int started = rotate(segments);
        if (started != 0) { segments->write_errors++; return started; }
    }
    uint8_t buffer[FX_PCAP_RECORD_LEN + FX_SLL_LEN + FX_SNAP];
    put_le32(buffer, seconds);
    put_le32(buffer + 4, micros);
    put_le32(buffer + 8, (uint32_t) (FX_SLL_LEN + keep));
    uint64_t original = (uint64_t) FX_SLL_LEN + origlen;
    put_le32(buffer + 12, original > 0xffffffffu ? 0xffffffffu : (uint32_t) original);
    memcpy(buffer + FX_PCAP_RECORD_LEN, sll, FX_SLL_LEN);
    if (keep > 0) memcpy(buffer + FX_PCAP_RECORD_LEN + FX_SLL_LEN, l3, keep);
    int result = write_all(segments->fd, buffer, record);
    if (result != 0) {
        /* A partial record may be on disk: abandon this segment so nothing is ever appended after it. */
        segments->write_errors++;
        close(segments->fd);
        segments->fd = -1;
        return result;
    }
    segments->used += record;
    segments->records++;
    return 0;
}

void fx_segments_close(fx_segments *segments) {
    if (segments->fd >= 0) close(segments->fd);
    segments->fd = -1;
}

void fx_sll_header(uint8_t out[FX_SLL_LEN], uint16_t pkttype, uint16_t hatype, uint16_t halen,
                   const uint8_t *address, uint16_t protocol) {
    memset(out, 0, FX_SLL_LEN);
    put_be16(out, pkttype);
    put_be16(out + 2, hatype);
    put_be16(out + 4, halen);
    if (address != NULL) memcpy(out + 6, address, halen > 8 ? 8 : halen);
    put_be16(out + 14, protocol);
}

int fx_lease_parse(const char *text, size_t length, const char *nonce, uint64_t *counter) {
    size_t nonce_length = strlen(nonce);
    if (nonce_length != 32 || length < nonce_length + 2 || memcmp(text, nonce, nonce_length) != 0 || text[nonce_length] != ' ')
        return 0;
    size_t index = nonce_length + 1;
    uint64_t value = 0;
    size_t digits = 0;
    while (index < length && text[index] >= '0' && text[index] <= '9') {
        if (++digits > 19) return 0;
        value = value * 10u + (uint64_t) (text[index] - '0');
        index++;
    }
    if (digits == 0) return 0;
    if (index < length && !(text[index] == '\n' && index + 1 == length)) return 0;
    *counter = value;
    return 1;
}

int fx_kernel_stats_describe(uint64_t reads_ok, uint64_t reads_failed, int last_errno, uint64_t packets, uint64_t drops,
                             char *out, size_t size) {
    if (reads_ok == 0 && reads_failed == 0)
        return snprintf(out, size, "kernel_stats=NOT_SAMPLED kernel_reads=0 kernel_packets=UNKNOWN kernel_drops=UNKNOWN");
    if (reads_ok == 0)
        return snprintf(out, size, "kernel_stats=ERROR:%d kernel_reads=0 kernel_read_failures=%llu kernel_packets=UNKNOWN kernel_drops=UNKNOWN",
                        last_errno, (unsigned long long) reads_failed);
    if (reads_failed > 0)
        return snprintf(out, size, "kernel_stats=PARTIAL:%d kernel_reads=%llu kernel_read_failures=%llu kernel_packets=%llu+ kernel_drops=%llu+",
                        last_errno, (unsigned long long) reads_ok, (unsigned long long) reads_failed,
                        (unsigned long long) packets, (unsigned long long) drops);
    return snprintf(out, size, "kernel_stats=OK kernel_reads=%llu kernel_packets=%llu kernel_drops=%llu",
                    (unsigned long long) reads_ok, (unsigned long long) packets, (unsigned long long) drops);
}

/* Bounded copy without strncpy (its fortified form is not in API-18 bionic). */
static void set_reason(char *reason, size_t size, const char *text) {
    if (reason == NULL || size == 0) return;
    size_t index = 0;
    while (index + 1 < size && text[index] != '\0') { reason[index] = text[index]; index++; }
    reason[index] = '\0';
}

#ifdef __linux__
#include <arpa/inet.h>
#include <grp.h>
#include <linux/filter.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <net/if.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <time.h>

typedef char fx_insn_layout_check[(sizeof(fx_bpf_insn) == sizeof(struct sock_filter)) ? 1 : -1];

#ifndef PACKET_AUXDATA
#define PACKET_AUXDATA 8
#endif
#define FX_CMSG_ALIGN(length) (((length) + sizeof(size_t) - 1) & ~(sizeof(size_t) - 1))
#define FX_DRAIN_MAX_PACKETS 4096
#define FX_DRAIN_MAX_MS 200

static uint64_t monotonic_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t) now.tv_sec * 1000u + (uint64_t) now.tv_nsec / 1000000u;
}

typedef struct {
    uint64_t packets, written, other_port, not_tcp, fragments, vlan, unparsed, non_ip;
    uint64_t orig_aux, orig_ip, orig_unknown, kernel_packets, kernel_drops, drained, truncated, invalid, lease_counter;
    uint64_t kernel_reads_ok, kernel_reads_failed;
    int kernel_last_errno;
    int aux_enabled;
} fx_stats;

static void write_status(int fd, const fx_capture_config *config, const char *state, const char *stage, int error,
                         const fx_stats *stats, const fx_segments *segments, uint64_t uptime_ms) {
    char kernel[200];
    fx_kernel_stats_describe(stats->kernel_reads_ok, stats->kernel_reads_failed, stats->kernel_last_errno,
                             stats->kernel_packets, stats->kernel_drops, kernel, sizeof(kernel));
    char text[1200];
    int length = snprintf(text, sizeof(text),
        "state=%s nonce=%s pid=%d stage=%s errno=%d port=%u packets=%llu written=%llu other_port=%llu not_tcp=%llu "
        "fragments=%llu vlan_unsupported=%llu unparsed=%llu non_ip=%llu orig_auxdata=%llu orig_ip_declared=%llu "
        "orig_unknown=%llu auxdata=%s %s drained=%llu hdr_truncated=%llu "
        "hdr_invalid=%llu segment=%llu rotations=%llu removed=%llu write_errors=%llu lease_counter=%llu uptime_ms=%llu "
        "segment_limit=%lu max_segments=%u snap=%u\n",
        state, config->nonce, (int) getpid(), stage, error, (unsigned) config->control_port,
        (unsigned long long) stats->packets, (unsigned long long) stats->written, (unsigned long long) stats->other_port,
        (unsigned long long) stats->not_tcp, (unsigned long long) stats->fragments, (unsigned long long) stats->vlan,
        (unsigned long long) stats->unparsed, (unsigned long long) stats->non_ip, (unsigned long long) stats->orig_aux,
        (unsigned long long) stats->orig_ip, (unsigned long long) stats->orig_unknown, stats->aux_enabled ? "on" : "off", kernel,
        (unsigned long long) stats->drained, (unsigned long long) stats->truncated, (unsigned long long) stats->invalid,
        (unsigned long long) (segments ? segments->sequence : 0), (unsigned long long) (segments ? segments->rotations : 0),
        (unsigned long long) (segments ? segments->removed : 0), (unsigned long long) (segments ? segments->write_errors : 0),
        (unsigned long long) stats->lease_counter, (unsigned long long) uptime_ms,
        (unsigned long) config->segment_limit, (unsigned) config->max_segments, FX_SNAP);
    if (fd < 0 || length <= 0) return;
    if ((size_t) length >= sizeof(text)) length = (int) sizeof(text) - 1;
    if (pwrite(fd, text, (size_t) length, 0) == length) (void) ftruncate(fd, length);
}

/* One PACKET_STATISTICS read (the kernel resets its counters on each successful read). */
static void sample_kernel(int sock, fx_stats *stats) {
    if (sock < 0) return;
    struct tpacket_stats kernel;
    socklen_t size = sizeof(kernel);
    if (getsockopt(sock, SOL_PACKET, PACKET_STATISTICS, &kernel, &size) == 0) {
        stats->kernel_packets += kernel.tp_packets;
        stats->kernel_drops += kernel.tp_drops;
        stats->kernel_reads_ok++;
    } else {
        stats->kernel_reads_failed++;
        stats->kernel_last_errno = errno;
    }
}

static int drop_privileges(int uid) {
    if (setgroups(0, NULL) != 0) return -errno;
    if (setresgid((gid_t) uid, (gid_t) uid, (gid_t) uid) != 0) return -errno;
    if (setresuid((uid_t) uid, (uid_t) uid, (uid_t) uid) != 0) return -errno;
    if (getuid() != (uid_t) uid || geteuid() != (uid_t) uid || getgid() != (gid_t) uid || getegid() != (gid_t) uid)
        return FX_CAPTURE_DROP_FAILED;
    if (setuid(0) == 0) return FX_CAPTURE_DROP_FAILED; /* root must not be recoverable */
    return 0;
}

int fx_capture_run(const fx_capture_config *config, char *reason, size_t reason_size) {
    set_reason(reason, reason_size, "starting");
    if (config == NULL || config->interface_name == NULL || config->directory == NULL || config->lease_path == NULL
            || config->nonce == NULL || config->app_uid < 10000 || config->segment_limit < 4096 || config->max_segments < 2
            || config->control_port == 0 || config->lease_timeout_ms == 0 || config->max_lifetime_ms == 0) {
        set_reason(reason, reason_size, "bad_config");
        return FX_CAPTURE_BAD_CONFIG;
    }
    int result = 0;
    int sock = -1, directory = -1, lease = -1, status = -1;
    const char *stage = "open";
    fx_segments segments;
    memset(&segments, 0, sizeof(segments));
    segments.fd = -1;
    int segments_open = 0;
    fx_stats stats;
    memset(&stats, 0, sizeof(stats));
    uint64_t start = monotonic_ms();
    struct stat info;

    directory = open(config->directory, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
    if (directory < 0 || fstat(directory, &info) != 0 || !S_ISDIR(info.st_mode) || info.st_uid != (uid_t) config->app_uid) {
        set_reason(reason, reason_size, "directory_owner");
        result = FX_CAPTURE_OWNER;
        goto done; /* not our directory: nothing may be written into it */
    }
    (void) fcntl(directory, F_SETFD, FD_CLOEXEC);
    /* Status first (exclusive, no link following, handed to the app uid), so every later failure is visible. */
    status = openat(directory, "status.txt", O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (status < 0 || fchown(status, (uid_t) config->app_uid, (gid_t) config->app_uid) != 0) {
        set_reason(reason, reason_size, "status_create");
        result = status < 0 ? -errno : -EPERM;
        if (status >= 0) { close(status); status = -1; }
        goto done;
    }
    write_status(status, config, "STARTING", stage, 0, &stats, NULL, 0);

    stage = "lease";
    lease = open(config->lease_path, O_RDONLY | O_NOFOLLOW);
    if (lease < 0 || fstat(lease, &info) != 0 || !S_ISREG(info.st_mode) || info.st_uid != (uid_t) config->app_uid) {
        result = lease < 0 ? -errno : FX_CAPTURE_OWNER;
        goto failed;
    }
    (void) fcntl(lease, F_SETFD, FD_CLOEXEC);

    stage = "interface";
    unsigned int interface_index = if_nametoindex(config->interface_name);
    if (interface_index == 0) { result = -ENODEV; goto failed; }

    stage = "socket";
    sock = socket(AF_PACKET, SOCK_DGRAM, htons(ETH_P_ALL));
    if (sock < 0) { result = -errno; goto failed; }
    (void) fcntl(sock, F_SETFD, FD_CLOEXEC);
    stage = "filter";
    fx_bpf_insn program[24];
    int count = fx_filter_program(program, 24, config->control_port);
    struct sock_fprog filter;
    filter.len = (unsigned short) count;
    filter.filter = (struct sock_filter *) program;
    if (count <= 0 || setsockopt(sock, SOL_SOCKET, SO_ATTACH_FILTER, &filter, sizeof(filter)) != 0) { result = -errno; goto failed; }
    int on = 1;
    /* Original (pre-filter) length; without it the IP-declared length is used and counted. */
    stats.aux_enabled = setsockopt(sock, SOL_PACKET, PACKET_AUXDATA, &on, sizeof(on)) == 0;
    (void) setsockopt(sock, SOL_SOCKET, SO_TIMESTAMP, &on, sizeof(on)); /* our capture socket only */
    stage = "bind";
    struct sockaddr_ll bind_address;
    memset(&bind_address, 0, sizeof(bind_address));
    bind_address.sll_family = AF_PACKET;
    bind_address.sll_protocol = htons(ETH_P_ALL);
    bind_address.sll_ifindex = (int) interface_index;
    if (bind(sock, (struct sockaddr *) &bind_address, sizeof(bind_address)) != 0) { result = -errno; goto failed; }
    /* Discard what was queued before the filter/bind took effect: bounded by count and time. */
    {
        uint8_t scratch[64];
        uint64_t drain_end = monotonic_ms() + FX_DRAIN_MAX_MS;
        while (stats.drained < FX_DRAIN_MAX_PACKETS && monotonic_ms() < drain_end
                && recv(sock, scratch, sizeof(scratch), MSG_DONTWAIT) >= 0) stats.drained++;
    }

    stage = "drop_privileges";
    result = drop_privileges(config->app_uid);
    if (result != 0) goto failed;

    /* From here on everything runs as the app uid. */
    stage = "segments";
    result = fx_segments_open(&segments, directory, config->segment_limit, config->max_segments);
    if (result != 0) goto failed;
    segments_open = 1;

    stage = "running";
    write_status(status, config, "RUNNING", stage, 0, &stats, &segments, monotonic_ms() - start);
    set_reason(reason, reason_size, "running");
    uint64_t last_change = monotonic_ms(), last_lease_check = 0, last_status = monotonic_ms();
    uint64_t last_counter = 0;
    int have_counter = 0;
    for (;;) {
        struct pollfd wait;
        wait.fd = sock;
        wait.events = POLLIN;
        wait.revents = 0;
        int ready = poll(&wait, 1, 250);
        if (ready < 0 && errno != EINTR) { result = -errno; set_reason(reason, reason_size, "poll"); break; }
        for (int budget = 0; ready > 0 && budget < 512; budget++) {
            uint8_t packet[FX_SNAP];
            struct sockaddr_ll from;
            union {
                struct cmsghdr header;
                uint8_t data[CMSG_SPACE(sizeof(struct timeval)) + CMSG_SPACE(sizeof(struct tpacket_auxdata)) + 64];
            } control;
            struct iovec vector;
            vector.iov_base = packet;
            vector.iov_len = sizeof(packet);
            struct msghdr message;
            memset(&message, 0, sizeof(message));
            message.msg_name = &from;
            message.msg_namelen = sizeof(from);
            message.msg_iov = &vector;
            message.msg_iovlen = 1;
            message.msg_control = &control;
            message.msg_controllen = sizeof(control);
            ssize_t received = recvmsg(sock, &message, MSG_TRUNC | MSG_DONTWAIT);
            if (received < 0) break;
            stats.packets++;
            struct timeval stamp;
            int stamped = 0, have_aux = 0;
            uint32_t aux_len = 0;
            /* Manual cmsg walk (CMSG_NXTHDR needs __cmsg_nxthdr, API 21+). */
            size_t offset = 0, total = message.msg_controllen;
            while (offset + sizeof(struct cmsghdr) <= total) {
                struct cmsghdr *item = (struct cmsghdr *) (control.data + offset);
                if (item->cmsg_len < sizeof(struct cmsghdr) || offset + item->cmsg_len > total) break;
                if (item->cmsg_level == SOL_SOCKET && item->cmsg_type == SCM_TIMESTAMP && item->cmsg_len >= CMSG_LEN(sizeof(stamp))) {
                    memcpy(&stamp, CMSG_DATA(item), sizeof(stamp));
                    stamped = 1;
                } else if (item->cmsg_level == SOL_PACKET && item->cmsg_type == PACKET_AUXDATA
                        && item->cmsg_len >= CMSG_LEN(sizeof(struct tpacket_auxdata))) {
                    struct tpacket_auxdata aux;
                    memcpy(&aux, CMSG_DATA(item), sizeof(aux));
                    aux_len = aux.tp_len;
                    have_aux = 1;
                }
                offset += FX_CMSG_ALIGN(item->cmsg_len);
            }
            if (!stamped) gettimeofday(&stamp, NULL);
            uint16_t protocol = ntohs(from.sll_protocol);
            size_t caplen = 0, origlen = 0;
            int source = fx_packet_lengths((long) received, sizeof(packet), have_aux, aux_len, packet, protocol, &caplen, &origlen);
            if (source == FX_ORIG_AUXDATA) stats.orig_aux++;
            else if (source == FX_ORIG_IP_DECLARED) stats.orig_ip++;
            else stats.orig_unknown++;
            fx_header header;
            fx_header_parse(packet, caplen, origlen, protocol, &header);
            int target = fx_target_match(packet, caplen, protocol, &header, config->control_port);
            if (target != FX_TARGET_YES) {
                if (target == FX_TARGET_OTHER_PORT) stats.other_port++;
                else if (target == FX_TARGET_NOT_TCP) stats.not_tcp++;
                else if (target == FX_TARGET_FRAGMENT) stats.fragments++;
                else if (target == FX_TARGET_VLAN) stats.vlan++;
                else if (target == FX_TARGET_UNPARSED) stats.unparsed++;
                else stats.non_ip++;
                continue; /* never written */
            }
            if (header.status == FX_HDR_TRUNCATED) stats.truncated++;
            else if (header.status == FX_HDR_INVALID) stats.invalid++;
            uint8_t sll[FX_SLL_LEN];
            fx_sll_header(sll, from.sll_pkttype, from.sll_hatype, from.sll_halen, from.sll_addr, protocol);
            if (fx_segments_write(&segments, (uint32_t) stamp.tv_sec, (uint32_t) stamp.tv_usec, sll, packet, header.keep, origlen) == 0)
                stats.written++;
        }
        uint64_t now = monotonic_ms();
        if (now - last_lease_check >= 250) {
            last_lease_check = now;
            char text[80];
            ssize_t read_length = pread(lease, text, sizeof(text), 0);
            uint64_t counter = 0;
            if (read_length <= 0 || !fx_lease_parse(text, (size_t) read_length, config->nonce, &counter)) {
                set_reason(reason, reason_size, "cancelled");
                break;
            }
            if (!have_counter || counter != last_counter) {
                have_counter = 1;
                last_counter = counter;
                last_change = now;
                stats.lease_counter = counter;
            }
            if (now - last_change > config->lease_timeout_ms) { set_reason(reason, reason_size, "lease_expired"); break; }
            if (now - start > config->max_lifetime_ms) { set_reason(reason, reason_size, "lifetime"); break; }
        }
        if (now - last_status >= 1000) {
            last_status = now;
            sample_kernel(sock, &stats);
            write_status(status, config, "RUNNING", "running", 0, &stats, &segments, now - start);
        }
    }
    if (segments_open) fx_segments_close(&segments);
    sample_kernel(sock, &stats); /* final bounded read: short runs are counted too */
    write_status(status, config, "EXITED", reason, result < 0 ? -result : 0, &stats, &segments, monotonic_ms() - start);
    goto done;

failed:
    set_reason(reason, reason_size, stage);
    sample_kernel(sock, &stats);
    write_status(status, config, "FAILED", stage, result < 0 ? -result : result, &stats, segments_open ? &segments : NULL,
                 monotonic_ms() - start);
    if (segments_open) fx_segments_close(&segments);
done:
    if (status >= 0) close(status);
    if (lease >= 0) close(lease);
    if (directory >= 0) close(directory);
    if (sock >= 0) close(sock);
    return result;
}
#else
int fx_capture_run(const fx_capture_config *config, char *reason, size_t reason_size) {
    (void) config;
    set_reason(reason, reason_size, "unsupported_platform");
    return -ENOSYS;
}
#endif
