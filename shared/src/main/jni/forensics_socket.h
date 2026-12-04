#ifndef DIPLAY_FORENSICS_SOCKET_H
#define DIPLAY_FORENSICS_SOCKET_H

#include <stdint.h>

/* Result codes beyond -errno (kept in sync with TcpInfoNative.kt). */
#define FX_IDENTITY_MISMATCH (-100001)
#define FX_NOT_STREAM (-100002)
#define FX_FAMILY_UNSUPPORTED (-100003)

/* Expected 4-tuple; addresses normalized to 16 bytes (IPv4 as ::ffff:a.b.c.d). */
struct fx_identity {
    uint8_t local_address[16];
    int local_port;
    uint8_t remote_address[16];
    int remote_port;
};

/*
 * Pinned identity check + TCP_INFO sample (read-only):
 *   pinned = dup(fd); verify SO_TYPE == SOCK_STREAM, family, local/remote normalized address+port on
 *   `pinned`; only then getsockopt(pinned, IPPROTO_TCP, TCP_INFO); close(pinned).
 * `fd` is never used again after dup, never closed, and no option is set on it.
 * actual[4] receives {family, sock_type, local_port, remote_port} of the pinned socket.
 * Returns the TCP_INFO length (>= 0), -errno, or an FX_* code. On hosts without TCP_INFO the
 * verification still runs and -ENOPROTOOPT is returned after a successful identity check.
 */
int fx_sample(int fd, const struct fx_identity *expected, uint8_t *tcp_info, int tcp_info_capacity, int actual[4]);

/* Normalized identity of `fd` (used by tests and by fx_sample); returns 0 or -errno/FX_*. */
int fx_identity_of(int fd, struct fx_identity *out, int actual[4]);

/* Test hook invoked between dup() and verification with (original_fd, pinned_fd); NULL normally. */
extern void (*fx_test_after_dup)(int original_fd, int pinned_fd);

#endif
