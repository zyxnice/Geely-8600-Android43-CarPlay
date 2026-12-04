#include "forensics_socket.h"

#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

void (*fx_test_after_dup)(int original_fd, int pinned_fd) = 0;

static int normalize(const struct sockaddr_storage *storage, uint8_t out[16], int *port) {
    memset(out, 0, 16);
    if (storage->ss_family == AF_INET) {
        const struct sockaddr_in *in4 = (const struct sockaddr_in *) storage;
        out[10] = 0xff;
        out[11] = 0xff;
        memcpy(out + 12, &in4->sin_addr, 4);
        *port = ntohs(in4->sin_port);
        return 0;
    }
    if (storage->ss_family == AF_INET6) {
        const struct sockaddr_in6 *in6 = (const struct sockaddr_in6 *) storage;
        memcpy(out, &in6->sin6_addr, 16);
        *port = ntohs(in6->sin6_port);
        return 0;
    }
    return FX_FAMILY_UNSUPPORTED;
}

int fx_identity_of(int fd, struct fx_identity *out, int actual[4]) {
    int type = 0;
    socklen_t type_length = sizeof(type);
    struct sockaddr_storage local;
    struct sockaddr_storage remote;
    socklen_t local_length = sizeof(local);
    socklen_t remote_length = sizeof(remote);
    actual[0] = actual[1] = actual[2] = actual[3] = -1;
    if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &type_length) != 0) return -errno;
    actual[1] = type;
    if (type != SOCK_STREAM) return FX_NOT_STREAM;
    memset(&local, 0, sizeof(local));
    memset(&remote, 0, sizeof(remote));
    if (getsockname(fd, (struct sockaddr *) &local, &local_length) != 0) return -errno;
    if (getpeername(fd, (struct sockaddr *) &remote, &remote_length) != 0) return -errno;
    actual[0] = local.ss_family;
    if (local.ss_family != remote.ss_family) return FX_FAMILY_UNSUPPORTED;
    int result = normalize(&local, out->local_address, &out->local_port);
    if (result != 0) return result;
    result = normalize(&remote, out->remote_address, &out->remote_port);
    if (result != 0) return result;
    actual[2] = out->local_port;
    actual[3] = out->remote_port;
    return 0;
}

int fx_sample(int fd, const struct fx_identity *expected, uint8_t *tcp_info, int tcp_info_capacity, int actual[4]) {
    actual[0] = actual[1] = actual[2] = actual[3] = -1;
    if (fd < 0 || expected == 0 || tcp_info == 0 || tcp_info_capacity <= 0) return -EINVAL;
    int pinned = dup(fd);
    if (pinned < 0) return -errno;
    if (fx_test_after_dup) fx_test_after_dup(fd, pinned);

    struct fx_identity current;
    int result = fx_identity_of(pinned, &current, actual);
    if (result == 0) {
        if (current.local_port != expected->local_port || current.remote_port != expected->remote_port ||
            memcmp(current.local_address, expected->local_address, 16) != 0 ||
            memcmp(current.remote_address, expected->remote_address, 16) != 0) {
            result = FX_IDENTITY_MISMATCH;
        }
    }
    if (result == 0) {
#ifdef TCP_INFO
        socklen_t length = (socklen_t) tcp_info_capacity;
        memset(tcp_info, 0, (size_t) tcp_info_capacity);
        if (getsockopt(pinned, IPPROTO_TCP, TCP_INFO, tcp_info, &length) != 0) result = -errno;
        else result = (int) length;
#else
        result = -ENOPROTOOPT;
#endif
    }
    int saved = errno;
    close(pinned);
    errno = saved;
    return result;
}
