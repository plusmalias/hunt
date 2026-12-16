// Gap-free HackRF bulk receive over Android's usbfs fd (UsbDeviceConnection.getFileDescriptor()).
// Keeps N bulk-IN URBs queued so the HackRF's small FIFO never overflows between reads (one blocking
// bulkTransfer at a time lost ~7-13% of samples at 20 Msps on a Pixel 9 Pro). Same idea as libusb/libhackrf
// async transfers, without the dependency.
//
// Threading contract (avoids the teardown race that crashed Android's UsbRequest queue in Hunt):
//   * nRead is called by ONE reader thread only, and it is the only thread that reaps URBs.
//   * nCancel (any thread) only marks the stream stopping and discards the queued URBs; the reader keeps
//     reaping until every URB is back, then nRead returns -1 and the reader calls nFree.
// Control transfers (tuning, gains) keep using UsbDeviceConnection.controlTransfer (synchronous, not URBs).
#include <jni.h>
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>

typedef struct {
    int fd, ep, n, bufsz;
    volatile int stopping;
    int inflight;
    struct usbdevfs_urb *urbs;
    uint8_t *mem;
} Rx;

static int submit(Rx *rx, int i) {
    struct usbdevfs_urb *u = &rx->urbs[i];
    memset(u, 0, sizeof(*u));
    u->type = USBDEVFS_URB_TYPE_BULK;
    u->endpoint = (unsigned char) rx->ep;
    u->buffer = rx->mem + (size_t) i * rx->bufsz;
    u->buffer_length = rx->bufsz;
    u->usercontext = (void *) (intptr_t) i;
    if (ioctl(rx->fd, USBDEVFS_SUBMITURB, u) < 0) return -errno;
    rx->inflight++;
    return 0;
}

JNIEXPORT jlong JNICALL Java_com_hunt_app_UsbRxNative_nStart(JNIEnv *env, jclass cls, jint fd, jint ep, jint n, jint bufsz) {
    Rx *rx = (Rx *) calloc(1, sizeof(Rx));
    if (!rx) return 0;
    rx->fd = fd; rx->ep = ep; rx->n = n; rx->bufsz = bufsz;
    rx->urbs = (struct usbdevfs_urb *) calloc((size_t) n, sizeof(struct usbdevfs_urb));
    rx->mem = (uint8_t *) malloc((size_t) n * bufsz);
    if (!rx->urbs || !rx->mem) { free(rx->urbs); free(rx->mem); free(rx); return 0; }
    for (int i = 0; i < n; i++) {
        if (submit(rx, i) < 0) {
            // Could not queue: discard what was queued, reap it, give up (Kotlin falls back to blocking reads).
            for (int k = 0; k < n; k++) ioctl(fd, USBDEVFS_DISCARDURB, &rx->urbs[k]);
            for (int tries = 0; rx->inflight > 0 && tries < 200; tries++) {
                struct usbdevfs_urb *u = NULL;
                if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &u) == 0) rx->inflight--;
                else { struct timespec ts = {0, 5 * 1000000}; nanosleep(&ts, NULL); }
            }
            free(rx->urbs); free(rx->mem); free(rx);
            return 0;
        }
    }
    return (jlong) (intptr_t) rx;
}

/** Blocks for the next completed transfer, copies it into out; returns bytes, 0 for an empty/short-error URB, -1 when finished, < -1 = -errno. */
JNIEXPORT jint JNICALL Java_com_hunt_app_UsbRxNative_nRead(JNIEnv *env, jclass cls, jlong h, jbyteArray out) {
    Rx *rx = (Rx *) (intptr_t) h;
    for (;;) {
        if (rx->inflight == 0) return -1;
        struct usbdevfs_urb *u = NULL;
        if (ioctl(rx->fd, USBDEVFS_REAPURB, &u) < 0) {
            int e = errno;
            if (e == EINTR) continue;
            // Device gone (ENODEV) or fd closed: nothing more will complete.
            rx->inflight = 0;
            return -e < -1 ? -e : -2;
        }
        rx->inflight--;
        const int i = (int) (intptr_t) u->usercontext;
        const int len = u->actual_length;
        const int status = u->status;
        if (rx->stopping) continue;                     // drain: keep reaping until every URB is back
        jint copied = 0;
        if (status == 0 && len > 0) {
            jsize cap = (*env)->GetArrayLength(env, out);
            copied = len < cap ? len : cap;
            (*env)->SetByteArrayRegion(env, out, 0, copied, (const jbyte *) u->buffer);
        }
        int r = submit(rx, i);
        if (r < 0) { rx->stopping = 1; for (int k = 0; k < rx->n; k++) ioctl(rx->fd, USBDEVFS_DISCARDURB, &rx->urbs[k]); }
        if (status != 0 && status != -EREMOTEIO && copied == 0) {
            if (status == -ENODEV || status == -ESHUTDOWN || status == -EPROTO) {
                rx->stopping = 1;
                for (int k = 0; k < rx->n; k++) ioctl(rx->fd, USBDEVFS_DISCARDURB, &rx->urbs[k]);
                return status;
            }
        }
        return copied;
    }
}

/** Any thread: stop the stream. The reader's nRead drains the queue and returns -1. */
JNIEXPORT void JNICALL Java_com_hunt_app_UsbRxNative_nCancel(JNIEnv *env, jclass cls, jlong h) {
    Rx *rx = (Rx *) (intptr_t) h;
    rx->stopping = 1;
    for (int k = 0; k < rx->n; k++) ioctl(rx->fd, USBDEVFS_DISCARDURB, &rx->urbs[k]);
}

/** Reader thread only, after nRead returned < 0. */
JNIEXPORT void JNICALL Java_com_hunt_app_UsbRxNative_nFree(JNIEnv *env, jclass cls, jlong h) {
    Rx *rx = (Rx *) (intptr_t) h;
    // Anything still queued (e.g. reader gave up on ENODEV) must not be freed under the kernel.
    for (int tries = 0; rx->inflight > 0 && tries < 100; tries++) {
        struct usbdevfs_urb *u = NULL;
        if (ioctl(rx->fd, USBDEVFS_REAPURBNDELAY, &u) == 0) rx->inflight--;
        else if (errno == ENODEV) break;
        else { struct timespec ts = {0, 5 * 1000000}; nanosleep(&ts, NULL); }
    }
    if (rx->inflight > 0) return;                       // leak rather than free memory the kernel may still write
    free(rx->urbs); free(rx->mem); free(rx);
}
