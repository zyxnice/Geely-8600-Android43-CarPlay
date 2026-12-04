/*
 * Linux-only, root-only integration test of the REAL capture loop (fx_capture_run) on loopback:
 * AF_PACKET + the generated cBPF filter + PACKET_AUXDATA + privilege drop + numbered segments + status.
 * Loopback traffic only (no external network, no vehicle). Not API18/bionic/vehicle acceptance.
 *
 *   cc -std=c99 -Wall -Wextra -Werror -I shared/src/main/jni shared/src/main/jni/forensics_capture.c \
 *      shared/src/test/native/forensics_capture_linux_test.c -o /tmp/fx_linux && sudo /tmp/fx_linux
 *
 * Checks: target TCP (port P) written in both directions incl. SYN/FIN; UDP to P, TCP to another port
 * never written; original length of a 1000-byte-payload segment = IP total length (auxdata), not 192;
 * status.txt ends EXITED with the nonce; nothing in the segments beyond headers.
 */
#define _GNU_SOURCE 1
#include "forensics_capture.h"

#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static int failures;
#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, #cond); failures++; } } while (0)

static const char *NONCE = "0123456789abcdef0123456789abcdef";
static const uint16_t PORT = 47000;
static const uint16_t OTHER = 47001;
static const int APP_UID = 10999;

static void sleep_ms(int ms) { struct timespec t = {ms / 1000, (long) (ms % 1000) * 1000000L}; nanosleep(&t, NULL); }

static void write_lease(const char *path, int counter) {
    char text[64];
    int length = snprintf(text, sizeof(text), "%s %019d\n", NONCE, counter);
    int fd = open(path, O_WRONLY | O_CREAT, 0600);
    if (fd >= 0) { if (pwrite(fd, text, (size_t) length, 0) != length) perror("lease"); close(fd); }
}

static void traffic(void) {
    /* target: a TCP connection to PORT with a large segment both ways, then FIN */
    int listener = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in address;
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(PORT);
    CHECK(bind(listener, (struct sockaddr *) &address, sizeof(address)) == 0 && listen(listener, 1) == 0);
    int client = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(connect(client, (struct sockaddr *) &address, sizeof(address)) == 0);
    int server = accept(listener, NULL, NULL);
    char payload[1000];
    memset(payload, 0xEE, sizeof(payload));
    CHECK(send(client, payload, sizeof(payload), 0) == (ssize_t) sizeof(payload));
    CHECK(recv(server, payload, sizeof(payload), MSG_WAITALL) == (ssize_t) sizeof(payload));
    CHECK(send(server, payload, 100, 0) == 100);
    /* orderly close (FIN both ways): read everything first, half-close, read EOF */
    CHECK(recv(client, payload, 100, MSG_WAITALL) == 100);
    CHECK(shutdown(client, SHUT_WR) == 0);
    CHECK(recv(server, payload, sizeof(payload), 0) == 0);
    CHECK(shutdown(server, SHUT_WR) == 0);
    CHECK(recv(client, payload, sizeof(payload), 0) == 0);
    close(client); close(server);
    /* second target connection closed with unread data -> RST (also target traffic) */
    int reset_client = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(connect(reset_client, (struct sockaddr *) &address, sizeof(address)) == 0);
    int reset_server = accept(listener, NULL, NULL);
    CHECK(send(reset_server, payload, 100, 0) == 100);
    sleep_ms(50);
    close(reset_client); /* unread 100 bytes: the kernel answers with RST */
    sleep_ms(50);
    close(reset_server); close(listener);
    /* non-target: UDP to PORT, TCP to OTHER */
    int udp = socket(AF_INET, SOCK_DGRAM, 0);
    sendto(udp, payload, 300, 0, (struct sockaddr *) &address, sizeof(address));
    close(udp);
    int other_listener = socket(AF_INET, SOCK_STREAM, 0);
    setsockopt(other_listener, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    address.sin_port = htons(OTHER);
    bind(other_listener, (struct sockaddr *) &address, sizeof(address));
    listen(other_listener, 1);
    int other = socket(AF_INET, SOCK_STREAM, 0);
    if (connect(other, (struct sockaddr *) &address, sizeof(address)) == 0) send(other, payload, 500, 0);
    close(other); close(other_listener);
}

static uint32_t le32(const uint8_t *p) { return (uint32_t) p[0] | (uint32_t) p[1] << 8 | (uint32_t) p[2] << 16 | (uint32_t) p[3] << 24; }

int main(void) {
    if (geteuid() != 0) { printf("SKIP forensics_capture_linux_test (needs root)\n"); return 0; }
    char root[] = "/tmp/fx-linux-XXXXXX";
    CHECK(mkdtemp(root) != NULL);
    chmod(root, 0755);
    char directory[256], lease[256], status[300];
    snprintf(directory, sizeof(directory), "%s/capture-%s", root, NONCE);
    snprintf(lease, sizeof(lease), "%s/capture-%s.lease", root, NONCE);
    snprintf(status, sizeof(status), "%s/status.txt", directory);
    CHECK(mkdir(directory, 0700) == 0 && chown(directory, APP_UID, APP_UID) == 0);
    write_lease(lease, 1);
    CHECK(chown(lease, APP_UID, APP_UID) == 0);

    pid_t child = fork();
    if (child == 0) {
        fx_capture_config config;
        memset(&config, 0, sizeof(config));
        config.interface_name = "lo";
        config.directory = directory;
        config.lease_path = lease;
        config.nonce = NONCE;
        config.app_uid = APP_UID;
        config.control_port = PORT;
        config.segment_limit = 64 * 1024;
        config.max_segments = 4;
        config.lease_timeout_ms = 10000;
        config.max_lifetime_ms = 20000;
        char reason[64];
        int result = fx_capture_run(&config, reason, sizeof(reason));
        _exit(result == 0 ? 0 : 1);
    }
    for (int wait = 0; wait < 50; wait++) { /* RUNNING within 5 s */
        char text[1200] = {0};
        int fd = open(status, O_RDONLY);
        if (fd >= 0) { if (read(fd, text, sizeof(text) - 1) < 0) text[0] = 0; close(fd); }
        if (strncmp(text, "state=RUNNING", 13) == 0) break;
        if (strncmp(text, "state=FAILED", 12) == 0) { fprintf(stderr, "%s", text); CHECK(!"capture failed to start"); break; }
        sleep_ms(100);
    }
    traffic();
    sleep_ms(600);
    /* cancel: truncate the lease; the loop must exit within ~250 ms and write EXITED */
    CHECK(truncate(lease, 0) == 0);
    int code = -1;
    for (int wait = 0; wait < 40; wait++) {
        if (waitpid(child, &code, WNOHANG) == child) break;
        sleep_ms(50);
    }
    CHECK(WIFEXITED(code) && WEXITSTATUS(code) == 0);
    char text[1200] = {0};
    int fd = open(status, O_RDONLY);
    if (fd >= 0) { if (read(fd, text, sizeof(text) - 1) < 0) text[0] = 0; close(fd); }
    printf("%s", text);
    CHECK(strncmp(text, "state=EXITED", 12) == 0 && strstr(text, NONCE) != NULL && strstr(text, "auxdata=on") != NULL);
    /* a short (< 1 s) run still has a real kernel sample from the exit read; never a bare unsampled 0 */
    CHECK(strstr(text, "kernel_stats=OK kernel_reads=") != NULL && strstr(text, "kernel_packets=UNKNOWN") == NULL);

    /* walk all segments */
    int rst = 0;
    int target_records = 0, syn = 0, fin = 0, big = 0, payload_bytes = 0, wrong_port = 0; /* payload_bytes: records longer than headers */
    DIR *list = opendir(directory);
    struct dirent *entry;
    while (list && (entry = readdir(list)) != NULL) {
        if (strncmp(entry->d_name, "seg-", 4) != 0) continue;
        char path[600];
        snprintf(path, sizeof(path), "%s/%s", directory, entry->d_name);
        struct stat info;
        CHECK(stat(path, &info) == 0 && info.st_uid == (uid_t) APP_UID);
        static uint8_t data[1 << 17];
        int segment = open(path, O_RDONLY);
        ssize_t length = segment >= 0 ? read(segment, data, sizeof(data)) : -1;
        if (segment >= 0) close(segment);
        size_t off = FX_PCAP_GLOBAL_LEN;
        while (length > 0 && off + FX_PCAP_RECORD_LEN <= (size_t) length) {
            uint32_t incl = le32(data + off + 8), orig = le32(data + off + 12);
            const uint8_t *l3 = data + off + FX_PCAP_RECORD_LEN + FX_SLL_LEN;
            size_t ihl = (size_t) (l3[0] & 0x0f) * 4u;
            uint16_t total = (uint16_t) (l3[2] << 8 | l3[3]);
            uint16_t sport = (uint16_t) (l3[ihl] << 8 | l3[ihl + 1]), dport = (uint16_t) (l3[ihl + 2] << 8 | l3[ihl + 3]);
            uint8_t flags = l3[ihl + 13];
            target_records++;
            if (sport != PORT && dport != PORT) wrong_port++;
            if (l3[9] != 6) wrong_port++;
            if (flags & 0x02) syn++;
            if (flags & 0x01) fin++;
            if (flags & 0x04) rst++;
            CHECK(orig == FX_SLL_LEN + total); /* original IP length, not the 192-byte snap */
            if (total >= 1000) big++;
            size_t data_offset = (size_t) (l3[ihl + 12] >> 4) * 4u;
            if (incl != FX_SLL_LEN + ihl + data_offset) payload_bytes++; /* exactly IP + TCP header, never payload */
            off += FX_PCAP_RECORD_LEN + incl;
        }
    }
    if (list) closedir(list);
    printf("target_records=%d syn=%d fin=%d rst=%d big=%d wrong=%d payload_bytes=%d\n", target_records, syn, fin, rst, big, wrong_port, payload_bytes);
    CHECK(target_records >= 6 && syn >= 4 && fin >= 2 && rst >= 1 && big >= 1);
    CHECK(wrong_port == 0 && payload_bytes == 0);
    if (failures) { fprintf(stderr, "%d failure(s)\n", failures); return 1; }
    printf("PASS forensics_capture_linux_test\n");
    return 0;
}
