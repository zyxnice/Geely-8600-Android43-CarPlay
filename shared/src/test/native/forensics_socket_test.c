/*
 * Host test for forensics_socket.c with REAL descriptors (loopback TCP).
 * Build/run (macOS/Linux):
 *   cc -std=c99 -Wall -Wextra -Werror -I shared/src/main/jni \
 *      shared/src/main/jni/forensics_socket.c shared/src/test/native/forensics_socket_test.c \
 *      -o /tmp/forensics_socket_test && /tmp/forensics_socket_test
 */
#include "forensics_socket.h"

#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int failures = 0;
#define CHECK(condition, message) do { if (!(condition)) { fprintf(stderr, "FAIL %s (line %d)\n", message, __LINE__); failures++; } else { printf("ok   %s\n", message); } } while (0)

static int listener(int *port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in address;
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = 0;
    if (bind(fd, (struct sockaddr *) &address, sizeof(address)) != 0 || listen(fd, 4) != 0) { perror("listen"); exit(2); }
    socklen_t length = sizeof(address);
    getsockname(fd, (struct sockaddr *) &address, &length);
    *port = ntohs(address.sin_port);
    return fd;
}

/* Returns the accepted (server-side) fd of a fresh loopback connection; client fd in *client. */
static int connection(int *client, int *listen_fd) {
    int port = 0;
    *listen_fd = listener(&port);
    *client = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in address;
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons((uint16_t) port);
    if (connect(*client, (struct sockaddr *) &address, sizeof(address)) != 0) { perror("connect"); exit(2); }
    return accept(*listen_fd, 0, 0);
}

/* Connects a new client to an existing listener; the client takes the lowest free descriptor. */
static int connect_to(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in address;
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons((uint16_t) port);
    if (connect(fd, (struct sockaddr *) &address, sizeof(address)) != 0) { perror("connect"); exit(2); }
    return fd;
}

static int expect_ok(int result) {
    /* Linux returns the TCP_INFO length; hosts without TCP_INFO return -ENOPROTOOPT after identity passed. */
    return result > 0 || result == -ENOPROTOOPT;
}

/* Hook state for the pinned-reuse test. */
static int hook_reused_fd = -1;
static int hook_listen_port = 0;
static void close_and_reuse(int original_fd, int pinned_fd) {
    (void) pinned_fd;
    close(original_fd);
    /* POSIX: lowest free descriptor, so the new connected client reuses the original number. */
    hook_reused_fd = connect_to(hook_listen_port);
}

int main(void) {
    uint8_t info[256];
    int actual[4];

    int client, listen_fd;
    int server = connection(&client, &listen_fd);
    struct fx_identity identity;
    CHECK(fx_identity_of(server, &identity, actual) == 0, "identity of a connected socket");
    CHECK(identity.local_address[10] == 0xff && identity.local_address[12] == 127, "IPv4 normalized to v4-mapped");

    CHECK(expect_ok(fx_sample(server, &identity, info, sizeof(info), actual)), "matching identity is sampled");

    struct fx_identity other_ip = identity;
    other_ip.local_address[15] = 2; /* 127.0.0.2: same ports, different IP */
    CHECK(fx_sample(server, &other_ip, info, sizeof(info), actual) == FX_IDENTITY_MISMATCH, "same ports, different local IP rejected");
    struct fx_identity other_remote = identity;
    other_remote.remote_address[15] = 9;
    CHECK(fx_sample(server, &other_remote, info, sizeof(info), actual) == FX_IDENTITY_MISMATCH, "same ports, different remote IP rejected");

    /* Close and reuse the integer BEFORE sampling: the number now names another socket. */
    int reuse_port = 0;
    int reuse_listen = listener(&reuse_port);
    (void) reuse_listen;
    int number = server;
    close(server);
    int reused = connect_to(reuse_port);
    CHECK(reused == number, "descriptor number reused (test precondition)");
    CHECK(fx_sample(number, &identity, info, sizeof(info), actual) == FX_IDENTITY_MISMATCH, "reused descriptor number rejected");

    /* Close and reuse AFTER the pin: sampling stays on the pinned original socket. */
    int client2, listen2;
    int original = connection(&client2, &listen2);
    struct fx_identity original_identity;
    fx_identity_of(original, &original_identity, actual);
    int hook_listen = listener(&hook_listen_port);
    (void) hook_listen;
    fx_test_after_dup = close_and_reuse;
    int pinned_result = fx_sample(original, &original_identity, info, sizeof(info), actual);
    fx_test_after_dup = 0;
    CHECK(hook_reused_fd == original, "hook reused the original number while pinned");
    CHECK(expect_ok(pinned_result) && actual[2] == original_identity.local_port && actual[3] == original_identity.remote_port,
          "pinned sample measured the original socket, not the reused number");

    /*
     * Evidence for the previous two-call contract (endpoints(fd) then tcpInfo(fd) on the bare number):
     * with the same close/reuse between the calls it would have measured a different socket.
     */
    int client3, listen3;
    int legacy = connection(&client3, &listen3);
    struct fx_identity legacy_identity;
    fx_identity_of(legacy, &legacy_identity, actual);
    int legacy_ports_ok = actual[2] == legacy_identity.local_port; /* "endpoints" step passes */
    hook_listen_port = 0;
    int legacy_listen = listener(&hook_listen_port);
    (void) legacy_listen;
    close(legacy);
    int legacy_reused = connect_to(hook_listen_port);
    struct fx_identity measured;
    fx_identity_of(legacy_reused, &measured, actual); /* the "tcpInfo(fd)" step reads this socket */
    CHECK(legacy_ports_ok && legacy_reused == legacy &&
          (measured.local_port != legacy_identity.local_port || measured.remote_port != legacy_identity.remote_port),
          "old two-call contract would measure the reused socket (defect reproduced)");
    CHECK(fx_sample(legacy_reused, &legacy_identity, info, sizeof(info), actual) == FX_IDENTITY_MISMATCH,
          "pinned single call rejects the same interleaving");

    int udp = socket(AF_INET, SOCK_DGRAM, 0);
    CHECK(fx_sample(udp, &identity, info, sizeof(info), actual) == FX_NOT_STREAM, "datagram socket rejected");
    CHECK(fx_sample(9999, &identity, info, sizeof(info), actual) == -EBADF, "closed descriptor reported EBADF");

    printf(failures ? "FAILED %d\n" : "PASS\n", failures);
    return failures ? 1 : 0;
}
