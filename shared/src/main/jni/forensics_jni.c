/*
 * JNI entry points of the independent libdiplay_forensics.so. Nothing here is linked into, or changes,
 * the protected media/USB/hotspot/i2c libraries.
 */
#include <errno.h>
#include <jni.h>
#include <string.h>

#include "forensics_socket.h"

static int copy_address(JNIEnv *env, jbyteArray array, uint8_t out[16]) {
    if (array == NULL || (*env)->GetArrayLength(env, array) != 16) return -EINVAL;
    (*env)->GetByteArrayRegion(env, array, 0, 16, (jbyte *) out);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_forensics_TcpInfoNative_nativeSample(
        JNIEnv *env, jclass clazz, jint fd,
        jbyteArray expected_local, jint expected_local_port,
        jbyteArray expected_remote, jint expected_remote_port,
        jbyteArray tcp_info, jintArray actual) {
    (void) clazz;
    struct fx_identity expected;
    memset(&expected, 0, sizeof(expected));
    if (copy_address(env, expected_local, expected.local_address) != 0) return -EINVAL;
    if (copy_address(env, expected_remote, expected.remote_address) != 0) return -EINVAL;
    expected.local_port = expected_local_port;
    expected.remote_port = expected_remote_port;
    if (tcp_info == NULL || actual == NULL || (*env)->GetArrayLength(env, actual) < 4) return -EINVAL;

    jsize capacity = (*env)->GetArrayLength(env, tcp_info);
    if (capacity <= 0 || capacity > 1024) return -EINVAL;
    uint8_t buffer[1024];
    int identity[4];
    int result = fx_sample(fd, &expected, buffer, capacity, identity);
    if (result > 0) (*env)->SetByteArrayRegion(env, tcp_info, 0, result, (const jbyte *) buffer);
    (*env)->SetIntArrayRegion(env, actual, 0, 4, (const jint *) identity);
    return result;
}

