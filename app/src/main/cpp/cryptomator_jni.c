#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define LOCAL(name) Java_com_lunaexplorer_app_storage_cryptomator_LocalVaultFd_##name

static char *path_bytes(JNIEnv *env, jbyteArray bytes) {
    jsize n = (*env)->GetArrayLength(env, bytes);
    char *path = calloc((size_t)n + 1, 1);
    if (!path) return NULL;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *)path);
    if (memchr(path, 0, n)) {
        free(path);
        errno = EINVAL;
        return NULL;
    }
    return path;
}

JNIEXPORT jint JNICALL LOCAL(directory)(JNIEnv *env, jobject self, jint parent, jbyteArray bytes) {
    char *path = path_bytes(env, bytes);
    if (!path) return -errno;
    int fd = openat(parent, path, O_DIRECTORY | O_NOFOLLOW | O_RDONLY | O_CLOEXEC);
    int result = fd < 0 ? -errno : fd;
    free(path);
    return result;
}

JNIEXPORT jint JNICALL LOCAL(regularFile)(JNIEnv *env, jobject self, jint parent, jbyteArray bytes) {
    char *name = path_bytes(env, bytes);
    if (!name) return -errno;
    int fd = openat(parent, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    int result = fd < 0 ? -errno : fd;
    if (fd >= 0) {
        struct stat st;
        if (fstat(fd, &st) < 0 || !S_ISREG(st.st_mode)) {
            close(fd);
            result = -EINVAL;
        }
    }
    free(name);
    return result;
}

JNIEXPORT jint JNICALL LOCAL(renameExclusive)(JNIEnv *env, jobject self, jint from, jbyteArray source, jint to, jbyteArray dest) {
    char *src = path_bytes(env, source);
    if (!src) return -errno;
    char *dst = path_bytes(env, dest);
    int result = dst ? syscall(SYS_renameat2, from, src, to, dst, 1 /* RENAME_NOREPLACE */) : -1;
    if (result < 0) result = -errno;
    free(src);
    free(dst);
    return result;
}

JNIEXPORT void JNICALL LOCAL(close)(JNIEnv *env, jobject self, jint fd) {
    close(fd);
}
