#ifndef LEGACY_TUN_POLL_H
#define LEGACY_TUN_POLL_H

#include <errno.h>
#include <poll.h>

/* Caller owns fd for the entire call. 1=readable, 0=timeout/interrupted, negative=errno. */
static int tun_poll_readable(int fd, int timeout_ms) {
    if (fd < 0) return -EBADF;
    if (timeout_ms < 1 || timeout_ms > 1000) return -EINVAL;
    struct pollfd item = { .fd = fd, .events = POLLIN, .revents = 0 };
    int result = poll(&item, 1, timeout_ms);
    if (result < 0) return errno == EINTR ? 0 : -errno;
    if (result == 0) return 0;
    if (item.revents & POLLNVAL) return -EBADF;
    if (item.revents & POLLERR) return -EIO;
    if (item.revents & POLLIN) return 1;
    if (item.revents & POLLHUP) return -EPIPE;
    return 0;
}
#endif
