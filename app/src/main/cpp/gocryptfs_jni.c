#include <jni.h>
#include <errno.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include "libvault_go.h"

#define VAULT(name) Java_com_lunaexplorer_app_storage_gocryptfs_NativeVolume_##name

static void wipe(void *data, size_t count) {
    volatile unsigned char *p = data;
    while (count--) *p++ = 0;
}

static GoSlice borrow(JNIEnv *env, jbyteArray bytes) {
    const jsize size = (*env)->GetArrayLength(env, bytes);
    return (GoSlice){(*env)->GetByteArrayElements(env, bytes, NULL), size, size};
}

static GoString string_of(GoSlice slice) {
    return (GoString){slice.data, slice.len};
}

static void release(JNIEnv *env, jbyteArray bytes, GoSlice slice) {
    if (slice.data) (*env)->ReleaseByteArrayElements(env, bytes, slice.data, JNI_ABORT);
}

JNIEXPORT jlong JNICALL VAULT(mount)(JNIEnv *env, jobject self, jbyteArray path, jbyteArray password, jboolean create) {
    GoSlice dir = borrow(env, path);
    if (!dir.data) return -ENOMEM;
    GoSlice secret = borrow(env, password);
    jlong result = secret.data ? lv_mount(string_of(dir), secret, create) : -ENOMEM;
    if (secret.data) wipe(secret.data, secret.len);
    release(env, password, secret);
    release(env, path, dir);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(verifyPassword)(JNIEnv *env, jobject self, jlong h, jbyteArray password) {
    GoSlice secret = borrow(env, password);
    if (!secret.data) return -ENOMEM;
    jlong result = lv_verify_password(h, secret);
    wipe(secret.data, secret.len);
    release(env, password, secret);
    return result;
}

JNIEXPORT jboolean JNICALL VAULT(knownRename)(JNIEnv *env, jobject self, jlong h) {
    return lv_known_rename(h);
}

JNIEXPORT jbyteArray JNICALL VAULT(configContents)(JNIEnv *env, jobject self, jlong h) {
    jsize length = lv_config(h, (GoSlice){0});
    jbyteArray bytes = (*env)->NewByteArray(env, length);
    if (!bytes) return NULL;
    GoSlice output = borrow(env, bytes);
    if (!output.data) return NULL;
    lv_config(h, output);
    (*env)->ReleaseByteArrayElements(env, bytes, output.data, 0);
    return bytes;
}

JNIEXPORT jlong JNICALL VAULT(configDigest)(JNIEnv *env, jobject self, jbyteArray path, jbyteArray digest) {
    GoSlice dir = borrow(env, path);
    if (!dir.data) return -ENOMEM;
    jbyte output[32];
    jlong result = lv_config_digest(string_of(dir), (GoSlice){output, sizeof(output), sizeof(output)});
    release(env, path, dir);
    if (result == 0) (*env)->SetByteArrayRegion(env, digest, 0, sizeof(output), output);
    return result;
}

JNIEXPORT void JNICALL VAULT(lock)(JNIEnv *env, jobject self, jlong h) {
    lv_lock(h);
}

JNIEXPORT jlong JNICALL VAULT(stat)(JNIEnv *env, jobject self, jlong h, jbyteArray path, jlongArray attributes) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    long long values[7];
    jlong result = lv_stat(h, string_of(name), values);
    if (result == 0) {
        jlong output[7];
        for (int i = 0; i < 7; i++) output[i] = values[i];
        (*env)->SetLongArrayRegion(env, attributes, 0, 7, output);
    }
    release(env, path, name);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(openDirectory)(JNIEnv *env, jobject self, jlong h, jbyteArray path) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    jlong result = lv_opendir(h, string_of(name));
    release(env, path, name);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(readDirectory)(JNIEnv *env, jobject self, jlong h, jbyteArray bytes) {
    GoSlice output = borrow(env, bytes);
    if (!output.data) return -ENOMEM;
    jlong count = lv_readdir(h, output);
    (*env)->ReleaseByteArrayElements(env, bytes, output.data, count > 0 ? 0 : JNI_ABORT);
    return count;
}

JNIEXPORT jlong JNICALL VAULT(create)(JNIEnv *env, jobject self, jlong h, jbyteArray path, jboolean directory) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    jlong result = lv_create(h, string_of(name), directory);
    release(env, path, name);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(remove)(JNIEnv *env, jobject self, jlong h, jbyteArray path, jboolean directory) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    jlong result = lv_delete(h, string_of(name), directory);
    release(env, path, name);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(rename)(JNIEnv *env, jobject self, jlong h, jbyteArray path, jbyteArray target, jboolean replace) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    GoSlice dest = borrow(env, target);
    jlong result = dest.data ? lv_rename(h, string_of(name), string_of(dest), replace) : -ENOMEM;
    release(env, target, dest);
    release(env, path, name);
    return result;
}

JNIEXPORT jlong JNICALL VAULT(open)(JNIEnv *env, jobject self, jlong h, jbyteArray path, jboolean write, jlongArray size) {
    GoSlice name = borrow(env, path);
    if (!name.data) return -ENOMEM;
    long long length = 0;
    jlong result = lv_open(h, string_of(name), write, &length);
    release(env, path, name);
    if (result >= 0) {
        jlong value = length;
        (*env)->SetLongArrayRegion(env, size, 0, 1, &value);
    }
    return result;
}

JNIEXPORT jlong JNICALL VAULT(transfer)(JNIEnv *env, jobject self, jlong h, jbyteArray bytes, jint start, jint length,
                                       jlong offset, jboolean write) {
    if (start < 0 || length < 0 || length > 128 * 1024 || start > (*env)->GetArrayLength(env, bytes) - length)
        return -EINVAL;
    if (length == 0) return 0;
    void *data = malloc((size_t)length);
    if (!data) return -ENOMEM;
    if (write) (*env)->GetByteArrayRegion(env, bytes, start, length, data);
    jlong count = lv_io(h, (GoSlice){data, length, length}, offset, write);
    if (!write && count > 0) (*env)->SetByteArrayRegion(env, bytes, start, (jsize)count, data);
    wipe(data, (size_t)length);
    free(data);
    return count;
}

JNIEXPORT jlong JNICALL VAULT(close)(JNIEnv *env, jobject self, jlong h, jboolean write) {
    return lv_close(h, write);
}
