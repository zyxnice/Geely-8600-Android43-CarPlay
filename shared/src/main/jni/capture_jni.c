/*
 * JNI entry of the independent libdiplay_capture.so (loaded ONLY by the root capture helper, never by the app),
 * so a capture-only libc symbol can never prevent the app's TCP_INFO library from loading.
 */
#include <errno.h>
#include <jni.h>
#include <string.h>

#include "forensics_capture.h"

/*
 * Root helper capture loop (GeelyForensicsCapture, helper dex only). Runs until the lease is
 * cancelled/stale or the lifetime ends; `reason` receives the stop reason ([a-z_], NUL-terminated).
 */
JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_compat_GeelyForensicsCapture_nativeRun(
        JNIEnv *env, jclass clazz, jstring interface_name, jstring directory, jstring lease, jstring nonce,
        jint app_uid, jint control_port, jlong segment_bytes, jint max_segments, jlong lease_timeout_ms,
        jlong max_lifetime_ms, jbyteArray reason) {
    (void) clazz;
    if (interface_name == NULL || directory == NULL || lease == NULL || nonce == NULL || reason == NULL
            || segment_bytes <= 0 || lease_timeout_ms <= 0 || max_lifetime_ms <= 0
            || control_port <= 0 || control_port > 65535 || max_segments < 2) return FX_CAPTURE_BAD_CONFIG;
    jsize reason_size = (*env)->GetArrayLength(env, reason);
    if (reason_size <= 0 || reason_size > 256) return FX_CAPTURE_BAD_CONFIG;
    const char *interface_text = (*env)->GetStringUTFChars(env, interface_name, NULL);
    const char *directory_text = (*env)->GetStringUTFChars(env, directory, NULL);
    const char *lease_text = (*env)->GetStringUTFChars(env, lease, NULL);
    const char *nonce_text = (*env)->GetStringUTFChars(env, nonce, NULL);
    char reason_text[256];
    memset(reason_text, 0, sizeof(reason_text));
    int result = FX_CAPTURE_BAD_CONFIG;
    if (interface_text != NULL && directory_text != NULL && lease_text != NULL && nonce_text != NULL) {
        fx_capture_config config;
        memset(&config, 0, sizeof(config));
        config.interface_name = interface_text;
        config.directory = directory_text;
        config.lease_path = lease_text;
        config.nonce = nonce_text;
        config.app_uid = app_uid;
        config.segment_limit = (size_t) segment_bytes;
        config.control_port = (uint16_t) control_port;
        config.max_segments = (uint32_t) max_segments;
        config.lease_timeout_ms = (uint64_t) lease_timeout_ms;
        config.max_lifetime_ms = (uint64_t) max_lifetime_ms;
        result = fx_capture_run(&config, reason_text, (size_t) reason_size);
    }
    if (nonce_text != NULL) (*env)->ReleaseStringUTFChars(env, nonce, nonce_text);
    if (lease_text != NULL) (*env)->ReleaseStringUTFChars(env, lease, lease_text);
    if (directory_text != NULL) (*env)->ReleaseStringUTFChars(env, directory, directory_text);
    if (interface_text != NULL) (*env)->ReleaseStringUTFChars(env, interface_name, interface_text);
    jsize length = 0;
    while (length < reason_size - 1 && reason_text[length] != '\0') length++;
    (*env)->SetByteArrayRegion(env, reason, 0, length, (const jbyte *) reason_text);
    return result;
}
