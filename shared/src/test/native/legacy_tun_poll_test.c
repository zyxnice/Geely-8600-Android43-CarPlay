#include <assert.h>
#include <stdio.h>
#include <unistd.h>
#include "../../main/jni/legacy_tun_poll.h"

int main(void) {
    int channel[2];
    assert(pipe(channel) == 0);
    assert(tun_poll_readable(channel[0], 5) == 0);
    assert(tun_poll_readable(-1, 5) == -EBADF);
    assert(tun_poll_readable(channel[0], 0) == -EINVAL);
    assert(tun_poll_readable(channel[0], 1001) == -EINVAL);
    int owned = dup(channel[0]);
    assert(owned >= 0);
    close(channel[0]);
    assert(write(channel[1], "x", 1) == 1);
    assert(tun_poll_readable(owned, 5) == 1);
    close(channel[1]);
    /* Read pending bytes before reporting HUP. */
    assert(tun_poll_readable(owned, 5) == 1);
    char value;
    assert(read(owned, &value, 1) == 1 && value == 'x');
    assert(tun_poll_readable(owned, 5) == -EPIPE);
    close(owned);
    assert(tun_poll_readable(owned, 5) == -EBADF);
    puts("PASS: timeout, readable, validation, duplicated ownership, pending HUP, closed fd");
    return 0;
}
