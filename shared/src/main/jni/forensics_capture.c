/*
 * Header-only capture core (see forensics_capture.h). C99, API-18 bionic compatible.
 */
#define _GNU_SOURCE 1 /* setresuid/setresgid/setgroups/openat/pread under -std=c99 */
#include "forensics_capture.h"

#include <errno.h>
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
    if (packet == NULL) return;
    if (caplen > wirelen) caplen = wirelen;
    if (ethertype == 0x0800) parse_ipv4(packet, caplen, wirelen, out);
    else if (ethertype == 0x86dd) parse_ipv6(packet, caplen, wirelen, out);
    if (out->keep > caplen) out->keep = caplen; /* invariant, independent of the branches above */
}

int fx_filter_program(fx_bpf_insn *out, int capacity) {
    static const fx_bpf_insn program[] = {
        {0x20, 0, 0, (uint32_t) (FX_SKF_AD_OFF + FX_SKF_AD_PROTOCOL)}, /* ld  proto (ancillary, host order) */
        {0x15, 2, 0, 0x0800},                                         /* jeq IPv4 -> accept */
        {0x15, 1, 0, 0x86dd},                                         /* jeq IPv6 -> accept */
        {0x06, 0, 0, 0},                                              /* ret 0: drop */
        {0x06, 0, 0, FX_SNAP},                                        /* ret FX_SNAP: header-sized snapshot */
    };
    int count = (int) (sizeof(program) / sizeof(program[0]));
    if (out == NULL || capacity < count) return -EINVAL;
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

static int start_segment(fx_ring *ring) {
    int fd = ring->fd[ring->current];
    if (ftruncate(fd, 0) != 0) return -errno;
    if (lseek(fd, 0, SEEK_SET) < 0) return -errno;
    uint8_t header[FX_PCAP_GLOBAL_LEN];
    put_le32(header, 0xa1b2c3d4u);
    header[4] = 2; header[5] = 0; header[6] = 4; header[7] = 0; /* version 2.4 (LE) */
    put_le32(header + 8, 0);
    put_le32(header + 12, 0);
    put_le32(header + 16, FX_SLL_LEN + FX_SNAP);
    put_le32(header + 20, FX_LINKTYPE_LINUX_SLL);
    int result = write_all(fd, header, sizeof(header));
    if (result == 0) ring->used = FX_PCAP_GLOBAL_LEN;
    return result;
}

int fx_ring_open(fx_ring *ring, int fd_a, int fd_b, size_t segment_limit) {
    if (ring == NULL || fd_a < 0 || fd_b < 0 || segment_limit < 4096) return -EINVAL;
    memset(ring, 0, sizeof(*ring));
    ring->fd[0] = fd_a;
    ring->fd[1] = fd_b;
    ring->segment_limit = segment_limit;
    if (ftruncate(fd_b, 0) != 0) return -errno;
    return start_segment(ring);
}

int fx_ring_write(fx_ring *ring, uint32_t seconds, uint32_t micros, const uint8_t sll[FX_SLL_LEN],
                  const uint8_t *l3, size_t keep, size_t wirelen) {
    if (keep > FX_SNAP || keep > wirelen) return -EINVAL;
    size_t record = FX_PCAP_RECORD_LEN + FX_SLL_LEN + keep;
    if (ring->used + record > ring->segment_limit) {
        ring->current ^= 1;
        ring->rotations++;
        int started = start_segment(ring);
        if (started != 0) { ring->write_errors++; return started; }
    }
    uint8_t buffer[FX_PCAP_RECORD_LEN + FX_SLL_LEN + FX_SNAP];
    put_le32(buffer, seconds);
    put_le32(buffer + 4, micros);
    put_le32(buffer + 8, (uint32_t) (FX_SLL_LEN + keep));
    uint64_t original = (uint64_t) FX_SLL_LEN + wirelen;
    put_le32(buffer + 12, original > 0xffffffffu ? 0xffffffffu : (uint32_t) original);
    memcpy(buffer + FX_PCAP_RECORD_LEN, sll, FX_SLL_LEN);
    if (keep > 0) memcpy(buffer + FX_PCAP_RECORD_LEN + FX_SLL_LEN, l3, keep);
    int result = write_all(ring->fd[ring->current], buffer, record);
    if (result != 0) { ring->write_errors++; return result; }
    ring->used += record;
    ring->records++;
    return 0;
}

void fx_ring_close(fx_ring *ring) {
    for (int index = 0; index < 2; index++) {
        if (ring->fd[index] >= 0) close(ring->fd[index]);
        ring->fd[index] = -1;
    }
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

/* Bounded copy without strncpy (its fortified form is not in API-18 bionic). */
static void set_reason(char *reason, size_t size, const char *text) {
    if (reason == NULL || size == 0) return;
    size_t index = 0;
    while (index + 1 < size && text[index] != '\0') { reason[index] = text[index]; index++; }
    reason[index] = '\0';
}

#ifdef __linux__
#include <arpa/inet.h>
#include <fcntl.h>
#include <grp.h>
#include <linux/filter.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <net/if.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <time.h>

typedef char fx_insn_layout_check[(sizeof(fx_bpf_insn) == sizeof(struct sock_filter)) ? 1 : -1];

static uint64_t monotonic_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t) now.tv_sec * 1000u + (uint64_t) now.tv_nsec / 1000000u;
}



typedef struct {
    uint64_t packets, written, kernel_packets, kernel_drops, truncated, invalid, non_ip, lease_counter;
} fx_stats;

static void write_status(int fd, const char *state, const char *reason, const fx_stats *stats, const fx_ring *ring,
                         uint64_t uptime_ms) {
    char text[512];
    int length = snprintf(text, sizeof(text),
        "state=%s reason=%s packets=%llu written=%llu kernel_packets=%llu kernel_drops=%llu rotations=%llu "
        "write_errors=%llu hdr_truncated=%llu hdr_invalid=%llu non_ip=%llu lease_counter=%llu uptime_ms=%llu "
        "segment_limit=%lu current=%c snap=%u\n",
        state, reason, (unsigned long long) stats->packets, (unsigned long long) stats->written,
        (unsigned long long) stats->kernel_packets, (unsigned long long) stats->kernel_drops,
        (unsigned long long) ring->rotations, (unsigned long long) ring->write_errors,
        (unsigned long long) stats->truncated, (unsigned long long) stats->invalid,
        (unsigned long long) stats->non_ip, (unsigned long long) stats->lease_counter,
        (unsigned long long) uptime_ms, (unsigned long) ring->segment_limit, ring->current == 0 ? 'A' : 'B', FX_SNAP);
    if (length <= 0) return;
    if ((size_t) length >= sizeof(text)) length = (int) sizeof(text) - 1;
    if (pwrite(fd, text, (size_t) length, 0) == length) (void) ftruncate(fd, length);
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
            || config->nonce == NULL || config->app_uid < 10000 || config->segment_limit < 4096
            || config->lease_timeout_ms == 0 || config->max_lifetime_ms == 0) {
        set_reason(reason, reason_size, "bad_config");
        return FX_CAPTURE_BAD_CONFIG;
    }
    unsigned int interface_index = if_nametoindex(config->interface_name);
    if (interface_index == 0) { set_reason(reason, reason_size, "no_interface"); return -ENODEV; }

    int result = 0;
    int sock = -1, directory = -1, lease = -1, segment_a = -1, segment_b = -1, status = -1;
    fx_ring ring;
    memset(&ring, 0, sizeof(ring));
    ring.fd[0] = ring.fd[1] = -1;
    fx_stats stats;
    memset(&stats, 0, sizeof(stats));

    sock = socket(AF_PACKET, SOCK_DGRAM, htons(ETH_P_ALL));
    if (sock < 0) { result = -errno; set_reason(reason, reason_size, "socket"); goto done; }
    (void) fcntl(sock, F_SETFD, FD_CLOEXEC);
    fx_bpf_insn program[8];
    int count = fx_filter_program(program, 8);
    struct sock_fprog filter;
    filter.len = (unsigned short) count;
    filter.filter = (struct sock_filter *) program;
    if (setsockopt(sock, SOL_SOCKET, SO_ATTACH_FILTER, &filter, sizeof(filter)) != 0) {
        result = -errno; set_reason(reason, reason_size, "filter"); goto done;
    }
    struct sockaddr_ll bind_address;
    memset(&bind_address, 0, sizeof(bind_address));
    bind_address.sll_family = AF_PACKET;
    bind_address.sll_protocol = htons(ETH_P_ALL);
    bind_address.sll_ifindex = (int) interface_index;
    if (bind(sock, (struct sockaddr *) &bind_address, sizeof(bind_address)) != 0) {
        result = -errno; set_reason(reason, reason_size, "bind"); goto done;
    }
    int on = 1;
    (void) setsockopt(sock, SOL_SOCKET, SO_TIMESTAMP, &on, sizeof(on)); /* our capture socket only */
    /* Discard anything queued before the filter/bind took effect. */
    {
        uint8_t scratch[64];
        while (recv(sock, scratch, sizeof(scratch), MSG_DONTWAIT) >= 0) { }
    }

    directory = open(config->directory, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
    lease = open(config->lease_path, O_RDONLY | O_NOFOLLOW);
    struct stat info;
    if (directory < 0 || fstat(directory, &info) != 0 || !S_ISDIR(info.st_mode) || info.st_uid != (uid_t) config->app_uid) {
        result = FX_CAPTURE_OWNER; set_reason(reason, reason_size, "directory_owner"); goto done;
    }
    if (lease < 0 || fstat(lease, &info) != 0 || !S_ISREG(info.st_mode) || info.st_uid != (uid_t) config->app_uid) {
        result = FX_CAPTURE_OWNER; set_reason(reason, reason_size, "lease_owner"); goto done;
    }
    (void) fcntl(directory, F_SETFD, FD_CLOEXEC);
    (void) fcntl(lease, F_SETFD, FD_CLOEXEC);

    result = drop_privileges(config->app_uid);
    if (result != 0) { set_reason(reason, reason_size, "drop_privileges"); goto done; }

    /* From here on everything runs as the app uid: files are the app's own. */
    segment_a = openat(directory, "ring-A.pcap", O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
    segment_b = openat(directory, "ring-B.pcap", O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
    status = openat(directory, "status.txt", O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
    if (segment_a < 0 || segment_b < 0 || status < 0) { result = -EACCES; set_reason(reason, reason_size, "output_open"); goto done; }
    result = fx_ring_open(&ring, segment_a, segment_b, config->segment_limit);
    segment_a = segment_b = -1; /* owned by the ring now */
    if (result != 0) { set_reason(reason, reason_size, "ring_open"); goto done; }

    uint64_t start = monotonic_ms();
    uint64_t last_change = start, last_lease_check = 0, last_status = 0;
    uint64_t last_counter = 0;
    int have_counter = 0;
    set_reason(reason, reason_size, "running");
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
            union { struct cmsghdr header; uint8_t data[CMSG_SPACE(sizeof(struct timeval))]; } control;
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
            ssize_t length = recvmsg(sock, &message, MSG_TRUNC | MSG_DONTWAIT);
            if (length < 0) break;
            stats.packets++;
            struct timeval stamp;
            int stamped = 0;
            /* Only SO_TIMESTAMP is enabled: inspect the first header (CMSG_NXTHDR needs __cmsg_nxthdr, API 21+). */
            struct cmsghdr *item = CMSG_FIRSTHDR(&message);
            if (item != NULL && item->cmsg_level == SOL_SOCKET && item->cmsg_type == SCM_TIMESTAMP
                    && item->cmsg_len >= CMSG_LEN(sizeof(stamp))) {
                memcpy(&stamp, CMSG_DATA(item), sizeof(stamp));
                stamped = 1;
            }
            if (!stamped) gettimeofday(&stamp, NULL);
            size_t wire = (size_t) length;
            size_t captured = wire < FX_SNAP ? wire : FX_SNAP;
            uint16_t protocol = ntohs(from.sll_protocol);
            fx_header header;
            fx_header_parse(packet, captured, wire, protocol, &header);
            if (header.status == FX_HDR_TRUNCATED) stats.truncated++;
            else if (header.status == FX_HDR_INVALID) stats.invalid++;
            else if (header.status == FX_HDR_NON_IP) stats.non_ip++;
            uint8_t sll[FX_SLL_LEN];
            fx_sll_header(sll, from.sll_pkttype, from.sll_hatype, from.sll_halen, from.sll_addr, protocol);
            if (fx_ring_write(&ring, (uint32_t) stamp.tv_sec, (uint32_t) stamp.tv_usec, sll, packet, header.keep, wire) == 0)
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
            struct tpacket_stats kernel;
            socklen_t size = sizeof(kernel);
            if (getsockopt(sock, SOL_PACKET, PACKET_STATISTICS, &kernel, &size) == 0) {
                stats.kernel_packets += kernel.tp_packets; /* reading resets the kernel counters */
                stats.kernel_drops += kernel.tp_drops;
            }
            write_status(status, "RUNNING", "running", &stats, &ring, now - start);
        }
    }
    write_status(status, "STOPPED", reason, &stats, &ring, monotonic_ms() - start);

done:
    fx_ring_close(&ring);
    if (segment_a >= 0) close(segment_a);
    if (segment_b >= 0) close(segment_b);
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
