#include <jni.h>
#include "legacy_tun_poll.h"

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_network_LegacyTunPoll_readable(
    JNIEnv *env, jobject self, jint fd, jint timeout_ms) {
    (void)env;
    (void)self;
    return tun_poll_readable(fd, timeout_ms);
}
