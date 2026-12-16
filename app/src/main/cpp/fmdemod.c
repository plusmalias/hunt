// Native FM video demodulator: same algorithm as core FmVideoDemod.kt (reference, JVM-tested).
// HackRF signed 8-bit I/Q -> block DC removal -> polar discriminator (fast atan2) -> optional 2:1
// 31/21-tap luma low-pass at input rate -> keep every decim-th -> float composite video. Hot path of live FPV video; the Kotlin
// version runs ~0.5x real time at 20 Msps on a Pixel 9 Pro debug build, this one is several x faster.
#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define MAXT 64

typedef struct {
    int decim, nt, hp, accN;
    float taps[MAXT];
    float hist[2 * MAXT];
    float dcI, dcQ, pI, pQ, acc;
    float powerDb;
} St;

static inline float fast_atan2(float y, float x) {
    float ax = fabsf(x), ay = fabsf(y);
    float mx = ax > ay ? ax : ay;
    if (mx == 0.0f) return 0.0f;
    float mn = ax > ay ? ay : ax;
    float a = mn / mx, s = a * a;
    float r = ((-0.0464964749f * s + 0.15931422f) * s - 0.327622764f) * s * a + a;
    if (ay > ax) r = 1.5707964f - r;
    if (x < 0) r = 3.1415927f - r;
    return y < 0 ? -r : r;
}

JNIEXPORT jlong JNICALL Java_com_hunt_app_NativeFmDemod_nCreate(JNIEnv *env, jclass cls, jint decim, jfloatArray taps) {
    St *st = (St *) calloc(1, sizeof(St));
    if (!st) return 0;
    jsize n = (*env)->GetArrayLength(env, taps);
    if (n > MAXT) n = MAXT;
    st->nt = n;
    st->decim = decim < 1 ? 1 : decim;
    (*env)->GetFloatArrayRegion(env, taps, 0, n, st->taps);
    st->powerDb = -99.0f;
    return (jlong) (intptr_t) st;
}

JNIEXPORT void JNICALL Java_com_hunt_app_NativeFmDemod_nDestroy(JNIEnv *env, jclass cls, jlong h) {
    free((void *) (intptr_t) h);
}

JNIEXPORT void JNICALL Java_com_hunt_app_NativeFmDemod_nReset(JNIEnv *env, jclass cls, jlong h) {
    St *st = (St *) (intptr_t) h;
    memset(st->hist, 0, sizeof(st->hist));
    st->hp = 0; st->accN = 0; st->acc = 0; st->dcI = st->dcQ = st->pI = st->pQ = 0;
}

JNIEXPORT jfloat JNICALL Java_com_hunt_app_NativeFmDemod_nPower(JNIEnv *env, jclass cls, jlong h) {
    return ((St *) (intptr_t) h)->powerDb;
}

JNIEXPORT jint JNICALL Java_com_hunt_app_NativeFmDemod_nFeed(JNIEnv *env, jclass cls, jlong h, jbyteArray jiq, jint n, jfloatArray jout) {
    St *st = (St *) (intptr_t) h;
    const int m = n / 2;
    if (m <= 0) return 0;
    int8_t *iq = (int8_t *) (*env)->GetPrimitiveArrayCritical(env, jiq, NULL);
    float *out = (float *) (*env)->GetPrimitiveArrayCritical(env, jout, NULL);
    if (!iq || !out) {
        if (iq) (*env)->ReleasePrimitiveArrayCritical(env, jiq, iq, JNI_ABORT);
        if (out) (*env)->ReleasePrimitiveArrayCritical(env, jout, out, 0);
        return 0;
    }
    const float dI = st->dcI, dQ = st->dcQ;
    const int dec = st->decim, nt = st->nt;
    float lpI = st->pI, lpQ = st->pQ, a = st->acc;
    int an = st->accN, hp = st->hp, o = 0;
    int32_t sumI = 0, sumQ = 0;
    double pw = 0;
    float *hist = st->hist;
    const float *t = st->taps;
    for (int k = 0; k < m; k++) {
        const int ri = iq[2 * k], rq = iq[2 * k + 1];
        sumI += ri; sumQ += rq;
        const float i = ri - dI, q = rq - dQ;
        pw += i * i + q * q;
        const float re = i * lpI + q * lpQ;
        const float im = q * lpI - i * lpQ;
        lpI = i; lpQ = q;
        // Low-pass at the input rate before decimating (keeps the 6-6.5 MHz audio subcarrier out of luma).
        const float dphi = fast_atan2(im, re);
        hist[hp] = dphi; hist[hp + nt] = dphi;
        if (++hp == nt) hp = 0;
        if (++an == dec) {
            an = 0;
            const float *w = hist + hp;
            float y = 0;
            for (int j = 0; j < nt; j++) y += t[j] * w[j];
            out[o++] = y;
        }
    }
    st->pI = lpI; st->pQ = lpQ; st->acc = a; st->accN = an; st->hp = hp;
    st->dcI = 0.9f * st->dcI + 0.1f * ((float) sumI / m);
    st->dcQ = 0.9f * st->dcQ + 0.1f * ((float) sumQ / m);
    double mp = pw / m;
    if (mp < 1e-9) mp = 1e-9;
    st->powerDb = (float) (10.0 * log10(mp / (127.0 * 127.0)));
    (*env)->ReleasePrimitiveArrayCritical(env, jout, out, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, jiq, iq, JNI_ABORT);
    return o;
}
