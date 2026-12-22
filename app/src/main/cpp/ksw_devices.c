// SPDX-License-Identifier: AGPL-3.0-or-later
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/i2c-dev.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <termios.h>
#include <unistd.h>

// One bus and one address, on purpose not parameters: nothing here can reach another device.
#define MFI_BUS "/dev/i2c-5"
#define MFI_ADDRESS 0x11
#define I2C_MAJOR 89
#define I2C_MINOR 5
#define PTY "/dev/zj_bt_serial"
#define MAX_TRANSFER 4096

#define JNI(name) Java_com_andrerinas_openheadunit_connection_carplaynative_ksw_KswNative_##name

// A descriptor or -errno. Plain I2C_SLAVE: an address that a kernel driver owns fails with EBUSY and stays untouched.
JNIEXPORT jint JNICALL JNI(i2cOpen)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    int fd = open(MFI_BUS, O_RDWR | O_CLOEXEC);
    if (fd < 0) return -errno;
    struct stat st;
    int err = 0;
    if (fstat(fd, &st) != 0) err = errno;
    else if (!S_ISCHR(st.st_mode) || major(st.st_rdev) != I2C_MAJOR || minor(st.st_rdev) != I2C_MINOR) err = ENODEV;
    else if (ioctl(fd, I2C_SLAVE, MFI_ADDRESS) < 0) err = errno;
    if (err == 0) return fd;
    close(fd);
    return -err;
}

static jbyteArray to_array(JNIEnv *env, const jbyte *data, ssize_t n) {
    jbyteArray out = (*env)->NewByteArray(env, (jsize)n);
    if (out != NULL && n > 0) (*env)->SetByteArrayRegion(env, out, 0, (jsize)n, data);
    return out;
}

// I2C transactions are message-atomic: retry only EINTR and fail immediately on any short write
// so a partial transfer never launches a bogus second I2C write starting mid-buffer.
static jboolean i2c_write_exact(JNIEnv *env, jint fd, jbyteArray data) {
    jbyte buf[MAX_TRANSFER];
    jsize n = (*env)->GetArrayLength(env, data);
    if (n < 1 || n > MAX_TRANSFER) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, data, 0, n, buf);
    ssize_t r;
    do {
        r = write(fd, buf, (size_t)n);
    } while (r < 0 && errno == EINTR);
    return r == n ? JNI_TRUE : JNI_FALSE;
}

static jboolean pty_write_all(JNIEnv *env, jint fd, jbyteArray data) {
    jbyte buf[MAX_TRANSFER];
    jsize n = (*env)->GetArrayLength(env, data);
    if (n < 1 || n > MAX_TRANSFER) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, data, 0, n, buf);
    jsize written = 0;
    while (written < n) {
        ssize_t r = write(fd, buf + written, (size_t)(n - written));
        if (r < 0) {
            if (errno == EINTR) continue;
            return JNI_FALSE;
        }
        if (r == 0) return JNI_FALSE;
        written += (jsize)r;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI(i2cWrite)(JNIEnv *env, jobject self, jint fd, jbyteArray data) {
    (void)self;
    return i2c_write_exact(env, fd, data);
}

// Null when the chip does not acknowledge.
JNIEXPORT jbyteArray JNICALL JNI(i2cRead)(JNIEnv *env, jobject self, jint fd, jint count) {
    (void)self;
    jbyte buf[MAX_TRANSFER];
    if (count < 1 || count > MAX_TRANSFER) return NULL;
    ssize_t r;
    do {
        r = read(fd, buf, (size_t)count);
    } while (r < 0 && errno == EINTR);
    if (r != count) return NULL;
    return to_array(env, buf, count);
}

// A descriptor or -errno. A pty in its default mode echoes the module's own output back to it as commands, so it is
// made raw at once. It is left raw: every program that talks to the module needs it so.
JNIEXPORT jint JNICALL JNI(ptyOpen)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    int fd = open(PTY, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (fd < 0) return -errno;
    struct stat st;
    if (fstat(fd, &st) != 0) {
        int err = errno;
        close(fd);
        return -err;
    }
    if (!S_ISCHR(st.st_mode)) {
        close(fd);
        return -ENODEV;
    }
    struct termios mode;
    if (tcgetattr(fd, &mode) == 0) {
        cfmakeraw(&mode);
        if (tcsetattr(fd, TCSANOW, &mode) == 0) return fd;
    }
    int err = errno;
    close(fd);
    return -err;
}

// Bytes, an empty array on timeout, or null when the other side is gone.
JNIEXPORT jbyteArray JNICALL JNI(ptyRead)(JNIEnv *env, jobject self, jint fd, jint ms) {
    (void)self;
    struct pollfd p = {.fd = fd, .events = POLLIN, .revents = 0};
    int r = poll(&p, 1, ms);
    if (r == 0 || (r < 0 && errno == EINTR)) return to_array(env, NULL, 0);
    if (r < 0) return NULL;
    jbyte buf[1024];
    ssize_t n = read(fd, buf, sizeof buf);
    if (n < 0 && (errno == EINTR || errno == EAGAIN)) return to_array(env, NULL, 0);
    return n <= 0 ? NULL : to_array(env, buf, n);
}

JNIEXPORT jboolean JNICALL JNI(ptyWrite)(JNIEnv *env, jobject self, jint fd, jbyteArray data) {
    (void)self;
    return pty_write_all(env, fd, data);
}

JNIEXPORT void JNICALL JNI(fdClose)(JNIEnv *env, jobject self, jint fd) {
    (void)env; (void)self;
    close(fd);
}
