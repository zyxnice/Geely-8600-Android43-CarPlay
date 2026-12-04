/*
 * Host test for the portable header-only capture core.
 *   cc -std=c99 -Wall -Wextra -Werror -fsanitize=address,undefined -I shared/src/main/jni \
 *      shared/src/main/jni/forensics_capture.c shared/src/test/native/forensics_capture_test.c \
 *      -o /tmp/forensics_capture_test && /tmp/forensics_capture_test /tmp/fx-capture-test
 * Writes ring-A.pcap / ring-B.pcap into the given directory (empty or absent) for an external
 * `tcpdump -r` format check.
 */
#include "forensics_capture.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int failures;
#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, #cond); failures++; } } while (0)

/* --- minimal classic-BPF interpreter for the opcodes the filter may use --------------------- */
static uint32_t run_bpf(const fx_bpf_insn *program, int count, uint16_t protocol, int *ok) {
    uint32_t a = 0;
    *ok = 1;
    for (int pc = 0; pc < count; pc++) {
        const fx_bpf_insn *insn = &program[pc];
        switch (insn->code) {
            case 0x20: /* ld [k] (word, absolute) */
                if (insn->k == (uint32_t) (FX_SKF_AD_OFF + FX_SKF_AD_PROTOCOL)) a = protocol;
                else { *ok = 0; return 0; } /* filter must not read packet bytes */
                break;
            case 0x15: /* jeq #k */
                pc += a == insn->k ? insn->jt : insn->jf;
                break;
            case 0x06: /* ret #k */
                return insn->k;
            default:
                *ok = 0;
                return 0;
        }
    }
    *ok = 0; /* fell off the end: invalid program */
    return 0;
}

static void test_filter(void) {
    fx_bpf_insn program[8];
    int count = fx_filter_program(program, 8);
    CHECK(count > 0 && count <= 8);
    CHECK(fx_filter_program(program, 2) == -EINVAL);
    int ok;
    CHECK(run_bpf(program, count, 0x0800, &ok) == FX_SNAP && ok);
    CHECK(run_bpf(program, count, 0x86dd, &ok) == FX_SNAP && ok);
    CHECK(run_bpf(program, count, 0x0806, &ok) == 0 && ok);  /* ARP dropped */
    CHECK(run_bpf(program, count, 0x888e, &ok) == 0 && ok);  /* EAPOL dropped */
    for (int index = 0; index < count; index++) { /* every jump stays inside the program */
        if ((program[index].code & 0x07) == 0x05) {
            CHECK(index + 1 + program[index].jt < count);
            CHECK(index + 1 + program[index].jf < count);
        }
    }
}

/* --- packet builders ------------------------------------------------------------------------ */
static size_t ipv4(uint8_t *p, int ihl_words, int protocol, size_t total, int fragment_offset) {
    memset(p, 0, (size_t) ihl_words * 4);
    p[0] = (uint8_t) (0x40 | ihl_words);
    p[2] = (uint8_t) (total >> 8);
    p[3] = (uint8_t) total;
    p[6] = (uint8_t) ((fragment_offset >> 8) & 0x1f);
    p[7] = (uint8_t) fragment_offset;
    p[8] = 64;
    p[9] = (uint8_t) protocol;
    return (size_t) ihl_words * 4;
}

static size_t ipv6(uint8_t *p, int next, size_t payload) {
    memset(p, 0, 40);
    p[0] = 0x60;
    p[4] = (uint8_t) (payload >> 8);
    p[5] = (uint8_t) payload;
    p[6] = (uint8_t) next;
    p[7] = 64;
    return 40;
}

static size_t tcp(uint8_t *p, int data_offset_words) {
    memset(p, 0, (size_t) (data_offset_words < 5 ? 20 : data_offset_words * 4));
    p[12] = (uint8_t) (data_offset_words << 4);
    return (size_t) (data_offset_words < 5 ? 20 : data_offset_words * 4);
}

static void fill_payload(uint8_t *p, size_t length) { memset(p, 0xEE, length); }

static fx_header parse(const uint8_t *p, size_t caplen, size_t wire, uint16_t ethertype) {
    fx_header header;
    fx_header_parse(p, caplen, wire, ethertype, &header);
    return header;
}

static int contains_payload(const uint8_t *p, size_t keep) {
    for (size_t index = 0; index < keep; index++) if (p[index] == 0xEE) return 1;
    return 0;
}

static void test_ipv4(void) {
    uint8_t p[512];
    /* IPv4 with options (24) + TCP with options (32) + 100 payload bytes */
    size_t off = ipv4(p, 6, 6, 24 + 32 + 100, 0);
    off += tcp(p + off, 8);
    fill_payload(p + off, 100);
    fx_header h = parse(p, FX_SNAP, 156, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 56 && h.l4_protocol == 6 && !h.fragment);
    CHECK(!contains_payload(p, h.keep));

    /* snapshot ends inside the TCP options */
    h = parse(p, 40, 156, 0x0800);
    CHECK(h.status == FX_HDR_TRUNCATED && h.keep == 40);

    /* bad IHL / total shorter than IHL / TCP data offset < 5 / data offset past total */
    ipv4(p, 5, 6, 60, 0); p[0] = 0x44;
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 20);
    ipv4(p, 6, 6, 20, 0);
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 20);
    off = ipv4(p, 5, 6, 60, 0); tcp(p + off, 4); fill_payload(p + off + 20, 20);
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 40 && !contains_payload(p, h.keep));
    off = ipv4(p, 5, 6, 44, 0); tcp(p + off, 8);
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 40);

    /* non-first fragment: only the IP header */
    off = ipv4(p, 5, 6, 120, 185); fill_payload(p + off, 100);
    h = parse(p, 120, 120, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 20 && h.fragment == 1);

    /* UDP and unknown transport (GRE) */
    off = ipv4(p, 5, 17, 20 + 8 + 50, 0); memset(p + off, 0, 8); fill_payload(p + off + 8, 50);
    h = parse(p, 78, 78, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 28 && !contains_payload(p, h.keep));
    off = ipv4(p, 5, 47, 20 + 50, 0); fill_payload(p + off, 50);
    h = parse(p, 70, 70, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 20 && h.l4_protocol == 47);

    /* link-layer padding beyond the IP total length is never kept */
    off = ipv4(p, 5, 6, 40, 0); tcp(p + off, 5); fill_payload(p + 40, 20);
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 40 && !contains_payload(p, h.keep));

    /* version mismatch and short packets */
    p[0] = 0x65;
    h = parse(p, 60, 60, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 0);
    ipv4(p, 5, 6, 40, 0);
    h = parse(p, 12, 12, 0x0800);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 12);
}

static void test_ipv6(void) {
    uint8_t p[512];
    size_t off = ipv6(p, 6, 20 + 64);
    off += tcp(p + off, 5);
    fill_payload(p + off, 64);
    fx_header h = parse(p, FX_SNAP, 124, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 60 && !contains_payload(p, h.keep));

    /* hop-by-hop (8) + destination options (16) + TCP (20) + payload */
    off = ipv6(p, 0, 8 + 16 + 20 + 30);
    p[off] = 60; p[off + 1] = 0; off += 8;
    p[off] = 6; p[off + 1] = 1; memset(p + off + 2, 0, 14); off += 16;
    off += tcp(p + off, 5);
    fill_payload(p + off, 30);
    h = parse(p, FX_SNAP, 40 + 74, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 84 && h.l4_protocol == 6 && !contains_payload(p, h.keep));

    /* first fragment carries UDP; a later fragment does not */
    off = ipv6(p, 44, 8 + 8 + 40);
    p[off] = 17; p[off + 2] = 0; p[off + 3] = 1; off += 8; /* offset 0, M flag */
    memset(p + off, 0, 8); off += 8; fill_payload(p + off, 40);
    h = parse(p, FX_SNAP, 96, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 56 && h.l4_protocol == 17 && !h.fragment);
    off = ipv6(p, 44, 8 + 40);
    p[off] = 17; p[off + 2] = 0x01; p[off + 3] = 0x00; off += 8; fill_payload(p + off, 40);
    h = parse(p, FX_SNAP, 88, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 48 && h.fragment == 1 && !contains_payload(p, h.keep));

    /* AH length uses 4-byte units + 2; ESP keeps SPI + sequence only */
    off = ipv6(p, 51, 24 + 8 + 10);
    p[off] = 17; p[off + 1] = 4; memset(p + off + 2, 0, 22); off += 24;
    memset(p + off, 0, 8); off += 8; fill_payload(p + off, 10);
    h = parse(p, FX_SNAP, 82, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 72 && !contains_payload(p, h.keep));
    off = ipv6(p, 50, 8 + 60);
    memset(p + off, 0, 8); fill_payload(p + off + 8, 60);
    h = parse(p, FX_SNAP, 108, 0x86dd);
    CHECK(h.status == FX_HDR_OK && h.keep == 48 && !contains_payload(p, h.keep));

    /* 9 chained extension headers -> INVALID; extension longer than the payload -> INVALID */
    off = ipv6(p, 60, 9 * 8 + 20);
    for (int index = 0; index < 9; index++) { p[off] = 60; p[off + 1] = 0; off += 8; }
    h = parse(p, FX_SNAP, 40 + 92, 0x86dd);
    CHECK(h.status == FX_HDR_INVALID && h.keep <= FX_SNAP);
    off = ipv6(p, 0, 8);
    p[off] = 6; p[off + 1] = 3; /* claims 32 bytes */
    h = parse(p, 48, 48, 0x86dd);
    CHECK(h.status == FX_HDR_INVALID && h.keep == 40);

    /* non-IP ethertype keeps nothing */
    h = parse(p, 60, 60, 0x0806);
    CHECK(h.status == FX_HDR_NON_IP && h.keep == 0);
}

static void test_fuzz(void) {
    uint8_t p[FX_SNAP];
    uint32_t state = 12345;
    for (int round = 0; round < 300000; round++) {
        for (size_t index = 0; index < sizeof(p); index++) {
            state = state * 1103515245u + 12345u;
            p[index] = (uint8_t) (state >> 16);
        }
        if (round & 1) p[0] = (uint8_t) ((p[0] & 0x0f) | 0x40); else p[0] = (uint8_t) ((p[0] & 0x0f) | 0x60);
        size_t caplen = (state >> 8) % (FX_SNAP + 1);
        size_t wire = caplen + ((state >> 4) % 2000);
        uint16_t type = (round & 1) ? 0x0800 : 0x86dd;
        fx_header h = parse(p, caplen, wire, type);
        CHECK(h.keep <= caplen);
        if (h.status == FX_HDR_OK && type == 0x0800 && caplen >= 20 && h.keep > 0) {
            size_t total = ((size_t) p[2] << 8) | p[3];
            CHECK(h.keep <= total);
        }
        if (failures > 5) return;
    }
}

/* --- pcap ring ------------------------------------------------------------------------------ */
static uint32_t le32(const uint8_t *p) { return (uint32_t) p[0] | ((uint32_t) p[1] << 8) | ((uint32_t) p[2] << 16) | ((uint32_t) p[3] << 24); }

static size_t read_file(const char *path, uint8_t *buffer, size_t capacity) {
    FILE *file = fopen(path, "rb");
    if (file == NULL) return 0;
    size_t length = fread(buffer, 1, capacity, file);
    fclose(file);
    return length;
}

/* Walks a segment; returns the record count, -1 if malformed. Checks incl/orig lengths. */
static int walk(const uint8_t *data, size_t length, size_t expected_keep, size_t expected_wire) {
    if (length < FX_PCAP_GLOBAL_LEN || le32(data) != 0xa1b2c3d4u || le32(data + 20) != FX_LINKTYPE_LINUX_SLL
            || le32(data + 16) != FX_SLL_LEN + FX_SNAP) return -1;
    size_t off = FX_PCAP_GLOBAL_LEN;
    int count = 0;
    while (off < length) {
        if (off + FX_PCAP_RECORD_LEN > length) return -1;
        uint32_t incl = le32(data + off + 8), orig = le32(data + off + 12);
        if (incl != FX_SLL_LEN + expected_keep || orig != FX_SLL_LEN + expected_wire) return -1;
        off += FX_PCAP_RECORD_LEN + incl;
        if (off > length) return -1;
        count++;
    }
    return count;
}

static void test_ring(const char *directory) {
    mkdir(directory, 0700);
    char path_a[512], path_b[512];
    snprintf(path_a, sizeof(path_a), "%s/ring-A.pcap", directory);
    snprintf(path_b, sizeof(path_b), "%s/ring-B.pcap", directory);
    int a = open(path_a, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    int b = open(path_b, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    CHECK(a >= 0 && b >= 0);
    fx_ring ring;
    CHECK(fx_ring_open(&ring, a, b, 100) == -EINVAL);
    CHECK(fx_ring_open(&ring, a, b, 4096) == 0);

    uint8_t packet[512];
    size_t off = ipv4(packet, 5, 6, 20 + 20 + 1400, 0);
    off += tcp(packet + off, 5);
    fill_payload(packet + off, 150);
    fx_header h = parse(packet, FX_SNAP, 1440, 0x0800);
    CHECK(h.status == FX_HDR_OK && h.keep == 40);
    uint8_t mac[8] = {1, 2, 3, 4, 5, 6, 0, 0};
    uint8_t sll[FX_SLL_LEN];
    fx_sll_header(sll, 4, 1, 6, mac, 0x0800);
    CHECK(sll[0] == 0 && sll[1] == 4 && sll[3] == 1 && sll[5] == 6 && sll[6] == 1 && sll[11] == 6 && sll[14] == 0x08 && sll[15] == 0);
    CHECK(fx_ring_write(&ring, 1, 2, sll, packet, FX_SNAP + 1, 2000) == -EINVAL);
    CHECK(fx_ring_write(&ring, 1, 2, sll, packet, 50, 40) == -EINVAL); /* keep > wire */
    int written = 0;
    for (int index = 0; index < 120; index++)
        if (fx_ring_write(&ring, 1700000000u + (uint32_t) index, 0, sll, packet, h.keep, 1440) == 0) written++;
    CHECK(written == 120);
    CHECK(ring.rotations >= 2);
    CHECK(ring.write_errors == 0);
    fx_ring_close(&ring);

    static uint8_t data[8192];
    size_t length_a = read_file(path_a, data, sizeof(data));
    CHECK(length_a <= 4096);
    int records_a = walk(data, length_a, 40, 1440);
    CHECK(records_a >= 0);
    for (size_t index = 0; index < length_a; index++) if (data[index] == 0xEE) { CHECK(!"payload byte on disk"); break; }
    size_t length_b = read_file(path_b, data, sizeof(data));
    CHECK(length_b <= 4096);
    int records_b = walk(data, length_b, 40, 1440);
    CHECK(records_b >= 0);
    /* each segment holds (4096-24)/(16+16+40)=56 records; 120 = 56 + 56 + 8: latest two segments kept */
    CHECK(records_a + records_b == 56 + 8);
}

static void test_lease(void) {
    const char *nonce = "0123456789abcdef0123456789abcdef";
    uint64_t counter = 0;
    char text[128];
    snprintf(text, sizeof(text), "%s 42\n", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 1 && counter == 42);
    snprintf(text, sizeof(text), "%s 7", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 1 && counter == 7);
    snprintf(text, sizeof(text), "%s \n", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 0);
    snprintf(text, sizeof(text), "%s 42x", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 0);
    snprintf(text, sizeof(text), "%s 42\n\n", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 0);
    snprintf(text, sizeof(text), "ffffffffffffffffffffffffffffffff 42\n");
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 0);
    CHECK(fx_lease_parse("", 0, nonce, &counter) == 0); /* truncated by the app = cancelled */
    snprintf(text, sizeof(text), "%s 12345678901234567890\n", nonce);
    CHECK(fx_lease_parse(text, strlen(text), nonce, &counter) == 0); /* > 19 digits */
}

static void test_capture_entry_on_host(void) {
    char reason[64];
#ifdef __linux__
    fx_capture_config config;
    memset(&config, 0, sizeof(config));
    CHECK(fx_capture_run(&config, reason, sizeof(reason)) == FX_CAPTURE_BAD_CONFIG);
    CHECK(strcmp(reason, "bad_config") == 0);
#else
    CHECK(fx_capture_run(NULL, reason, sizeof(reason)) == -ENOSYS);
    CHECK(strcmp(reason, "unsupported_platform") == 0);
#endif
}

int main(int argc, char **argv) {
    test_filter();
    test_ipv4();
    test_ipv6();
    test_fuzz();
    test_ring(argc > 1 ? argv[1] : "/tmp/fx-capture-test");
    test_lease();
    test_capture_entry_on_host();
    if (failures != 0) {
        fprintf(stderr, "%d failure(s)\n", failures);
        return 1;
    }
    printf("PASS forensics_capture_test\n");
    return 0;
}
