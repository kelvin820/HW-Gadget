/* JNI: one decoder per handle, for Codec.kt. SBC (self-describing frames, back to back) or LC3 (10 ms frames,
 * 16 or 24 kHz, a fixed size per stream). */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "lc3.h"
#include "sbc.h"

#define TYPE_SBC 1
#define TYPE_LC3 19

typedef struct {
    int type, rate;
    sbc_t sbc;
    lc3_decoder_t lc3;
    lc3_decoder_mem_48k_t mem;
} dec_t;

JNIEXPORT jlong JNICALL Java_com_hwgadget_debug_Codec_nativeOpen(JNIEnv *env, jclass c, jint type, jint rate,
                                                                jint frame_us) {
    dec_t *d = calloc(1, sizeof(*d));
    if (!d) return 0;
    d->type = type;
    d->rate = rate;
    if (type == TYPE_SBC) {
        sbc_reset(&d->sbc);
    } else if (type == TYPE_LC3) {
        d->lc3 = lc3_setup_decoder(frame_us, rate, 0, &d->mem);
        if (!d->lc3) { free(d); return 0; }
    } else {
        free(d);
        return 0;
    }
    return (jlong)(intptr_t)d;
}

JNIEXPORT void JNICALL Java_com_hwgadget_debug_Codec_nativeClose(JNIEnv *env, jclass c, jlong h) {
    free((void *)(intptr_t)h);
}

/* in[off, off+len) -> out from 0; returns samples written, -1 on a bad stream. LC3: exactly one frame of len bytes
 * (len 0 conceals a lost one). SBC: every whole frame in the range. */
JNIEXPORT jint JNICALL Java_com_hwgadget_debug_Codec_nativeDecode(JNIEnv *env, jclass c, jlong h, jbyteArray in,
                                                                 jint off, jint len, jshortArray out) {
    dec_t *d = (dec_t *)(intptr_t)h;
    if (!d) return -1;
    jint cap = (*env)->GetArrayLength(env, out);
    jbyte *ib = in ? (*env)->GetByteArrayElements(env, in, NULL) : NULL;
    jshort *ob = (*env)->GetShortArrayElements(env, out, NULL);
    int n = -1;
    if (d->type == TYPE_LC3) {
        int fs = d->rate / 100;
        if (fs <= cap) {
            int r = lc3_decode(d->lc3, len > 0 ? (const void *)(ib + off) : NULL, len, LC3_PCM_FORMAT_S16, ob, 1);
            n = r < 0 ? -1 : fs;
        }
    } else {
        const unsigned char *p = (const unsigned char *)ib + off;
        int u = 0, o = 0;
        while (len - u >= SBC_PROBE_SIZE) {
            struct sbc_frame f;
            if (sbc_probe(p + u, &f)) break;
            int fsz = (int)sbc_get_frame_size(&f), ns = f.nblocks * f.nsubbands;
            if (fsz <= 0 || len - u < fsz || o + ns > cap) break;
            if (sbc_decode(&d->sbc, p + u, fsz, &f, ob + o, 1, NULL, 0)) break;
            o += ns;
            u += fsz;
        }
        n = o;
    }
    (*env)->ReleaseShortArrayElements(env, out, ob, 0);
    if (ib) (*env)->ReleaseByteArrayElements(env, in, ib, JNI_ABORT);
    return n;
}

/* ---- LC3 encoder (the box speaker's stream: 10 ms frames, mono) ---- */

typedef struct {
    int rate;
    lc3_encoder_t lc3;
    lc3_encoder_mem_48k_t mem;
} enc_t;

JNIEXPORT jlong JNICALL Java_com_hwgadget_debug_Lc3Encoder_nativeOpen(JNIEnv *env, jclass c, jint rate) {
    enc_t *e = calloc(1, sizeof(*e));
    if (!e) return 0;
    e->rate = rate;
    e->lc3 = lc3_setup_encoder(10000, rate, 0, &e->mem);
    if (!e->lc3) { free(e); return 0; }
    return (jlong)(intptr_t)e;
}

JNIEXPORT void JNICALL Java_com_hwgadget_debug_Lc3Encoder_nativeClose(JNIEnv *env, jclass c, jlong h) {
    free((void *)(intptr_t)h);
}

/* One frame: pcm[off, off + rate/100) -> out[0, nbytes). 0 on success, -1 on bad arguments. */
JNIEXPORT jint JNICALL Java_com_hwgadget_debug_Lc3Encoder_nativeEncode(JNIEnv *env, jclass c, jlong h,
                                                                      jshortArray pcm, jint off, jint nbytes,
                                                                      jbyteArray out) {
    enc_t *e = (enc_t *)(intptr_t)h;
    if (!e) return -1;
    int fs = e->rate / 100;
    if (off < 0 || off + fs > (*env)->GetArrayLength(env, pcm) || nbytes > (*env)->GetArrayLength(env, out)) return -1;
    jshort *pb = (*env)->GetShortArrayElements(env, pcm, NULL);
    jbyte *ob = (*env)->GetByteArrayElements(env, out, NULL);
    int r = lc3_encode(e->lc3, LC3_PCM_FORMAT_S16, pb + off, 1, nbytes, ob);
    (*env)->ReleaseShortArrayElements(env, pcm, pb, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, out, ob, 0);
    return r;
}
