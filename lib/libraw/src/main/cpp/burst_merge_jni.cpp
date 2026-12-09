/*
 * Spektrafilm for Android — JNI bridge for the burst merge (burst_merge.h). GPLv3.
 */
#include <android/log.h>
#include <jni.h>

#include <cmath>

#include <cstdlib>
#include <thread>
#include <vector>

#include "burst_merge.h"
#include "raw_cleanup.h"

extern "C" JNIEXPORT jboolean JNICALL Java_com_spectrafilm_libraw_BurstMerge_nativeMerge(
    JNIEnv* env, jobject, jobjectArray frames, jintArray rowStrides, jint width, jint height, jfloatArray black,
    jfloat white, jfloat noiseS, jfloat noiseO, jint outShift, jobject out, jfloatArray result,
    jfloatArray gains, jfloatArray frameNoiseS, jfloatArray frameNoiseO, jintArray refCandidates,
    jfloatArray frameBlack) {
    const jsize n = env->GetArrayLength(frames);
    if (n < 1 || width < 2 || height < 2 || (width & 1) || (height & 1)) return JNI_FALSE;
    if (env->GetArrayLength(rowStrides) != n || env->GetArrayLength(black) != 4 || env->GetArrayLength(result) < 2)
        return JNI_FALSE;
    std::vector<jint> strides(n);
    env->GetIntArrayRegion(rowStrides, 0, n, strides.data());
    std::vector<sfburst::Frame> fr;
    for (jsize i = 0; i < n; ++i) {
        jobject buf = env->GetObjectArrayElement(frames, i);
        auto* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buf));
        const jlong cap = env->GetDirectBufferCapacity(buf);
        env->DeleteLocalRef(buf);
        // The last row may be unpadded, so it needs only width samples.
        if (!data || strides[i] < width * 2 ||
            cap < static_cast<jlong>(strides[i]) * (height - 1) + static_cast<jlong>(width) * 2)
            return JNI_FALSE;
        fr.push_back({data, strides[i]});
    }
    auto* dst = static_cast<uint16_t*>(env->GetDirectBufferAddress(out));
    if (!dst || env->GetDirectBufferCapacity(out) < static_cast<jlong>(width) * height * 2) return JNI_FALSE;
    sfburst::Params p;
    p.width = width;
    p.height = height;
    env->GetFloatArrayRegion(black, 0, 4, p.black);
    p.white = white;
    p.noiseS = noiseS;
    p.noiseO = noiseO;
    p.outShift = outShift;
    p.threads = static_cast<int>(std::max(1u, std::thread::hardware_concurrency()));
    // Optional per-frame arrays (a bracket); each must have one entry per frame.
    auto perFrame = [&](jfloatArray a, std::vector<float>& dst) {
        if (!a) return true;
        if (env->GetArrayLength(a) != n) return false;
        dst.resize(n);
        env->GetFloatArrayRegion(a, 0, n, dst.data());
        return true;
    };
    if (!perFrame(gains, p.gain) || !perFrame(frameNoiseS, p.frameNoiseS) || !perFrame(frameNoiseO, p.frameNoiseO))
        return JNI_FALSE;
    for (float gv : p.gain)
        if (!(gv > 0.0f && gv <= 1.0f)) return JNI_FALSE;
    if (frameBlack) {
        if (env->GetArrayLength(frameBlack) != 4 * n) return JNI_FALSE;
        p.frameBlack.resize(4 * n);
        env->GetFloatArrayRegion(frameBlack, 0, 4 * n, p.frameBlack.data());
    }
    if (refCandidates) {
        const jsize m = env->GetArrayLength(refCandidates);
        p.refCandidates.resize(m);
        env->GetIntArrayRegion(refCandidates, 0, m, p.refCandidates.data());
    }
    const sfburst::Result r = sfburst::merge(fr, p, dst);
    for (jsize i = 0; i < n && i < static_cast<jsize>(r.gain.size()); ++i)
        if (static_cast<size_t>(i) < p.gain.size() && r.gain[i] != p.gain[i])
            __android_log_print(ANDROID_LOG_INFO, "SFMERGE", "frame %d gain %.4f measured (nominal %.4f, %+.3f EV)", i,
                                r.gain[i], p.gain[i], std::log2(r.gain[i] / p.gain[i]));
    const jfloat res[2] = {static_cast<jfloat>(r.reference), r.meanFrames};
    env->SetFloatArrayRegion(result, 0, 2, res);
    return JNI_TRUE;
}

#include "raw_unpack.h"

/** RAW10 [src] (rowStride bytes per row) into dense 16-bit [dst]; false on a bad buffer. */
extern "C" JNIEXPORT jboolean JNICALL Java_com_spectrafilm_libraw_RawUnpack_nativeUnpackRaw10(
        JNIEnv* env, jclass, jobject src, jint rowStride, jint w, jint h, jobject dst) {
    auto* s = static_cast<const uint8_t*>(env->GetDirectBufferAddress(src));
    auto* d = static_cast<uint16_t*>(env->GetDirectBufferAddress(dst));
    if (!s || !d || w <= 0 || h <= 0 || w % 4 != 0 || rowStride < w * 5 / 4 ||
        env->GetDirectBufferCapacity(src) < static_cast<jlong>(rowStride) * (h - 1) + w * 5 / 4 ||
        env->GetDirectBufferCapacity(dst) < static_cast<jlong>(w) * h * 2) return JNI_FALSE;
    sfraw::unpackRaw10(s, rowStride, w, h, d);
    return JNI_TRUE;
}

/** Quad-Bayer [src] to Bayer [dst] (both dense 16-bit, w x h); [cfa] 4 colour indices, [gain] 3, [black] 4, [white] the clip level. */
extern "C" JNIEXPORT jboolean JNICALL Java_com_spectrafilm_libraw_RawUnpack_nativeRemosaicQuad(
        JNIEnv* env, jclass, jobject src, jint w, jint h, jintArray cfa, jfloatArray gain, jfloatArray black, jfloat white, jobject dst) {
    auto* s = static_cast<const uint16_t*>(env->GetDirectBufferAddress(src));
    auto* d = static_cast<uint16_t*>(env->GetDirectBufferAddress(dst));
    const jlong need = static_cast<jlong>(w) * h * 2;
    if (!s || !d || s == d || w <= 0 || h <= 0 || env->GetDirectBufferCapacity(src) < need ||
        env->GetDirectBufferCapacity(dst) < need || env->GetArrayLength(cfa) != 4 ||
        env->GetArrayLength(gain) != 3 || env->GetArrayLength(black) != 4) return JNI_FALSE;
    jint c[4]; jfloat g[3], b[4];
    env->GetIntArrayRegion(cfa, 0, 4, c);
    env->GetFloatArrayRegion(gain, 0, 3, g);
    env->GetFloatArrayRegion(black, 0, 4, b);
    for (jint v : c) if (v < 0 || v > 2) return JNI_FALSE;
    const int ci[4] = {c[0], c[1], c[2], c[3]};
    sfraw::remosaicQuad(s, w, h, ci, g, b, white, d);
    return JNI_TRUE;
}

// Full-resolution frames are ~100 MB each: kept off the Java heap (direct buffers count against it on ART).
extern "C" JNIEXPORT jobject JNICALL Java_com_spectrafilm_libraw_RawUnpack_nativeAlloc(JNIEnv* env, jclass, jlong bytes) {
    if (bytes <= 0) return nullptr;
    void* p = calloc(1, static_cast<size_t>(bytes));
    return p ? env->NewDirectByteBuffer(p, bytes) : nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_com_spectrafilm_libraw_RawUnpack_nativeFree(JNIEnv* env, jclass, jobject buf) {
    free(env->GetDirectBufferAddress(buf));
}

// A decoded linear RGB float image, in place: RAW exposure gain, then the wavelet noise
// reduction, the same two steps (same order) the decoder runs after LibRaw.
extern "C" JNIEXPORT jboolean JNICALL Java_com_spectrafilm_libraw_RawUnpack_nativeDevelopBase(
        JNIEnv* env, jclass, jobject buf, jint w, jint h, jfloat gain, jfloat luma, jfloat chroma) {
    auto* p = static_cast<float*>(env->GetDirectBufferAddress(buf));
    const size_t n = static_cast<size_t>(w) * static_cast<size_t>(h) * 3U;
    if (p == nullptr || w <= 0 || h <= 0 || env->GetDirectBufferCapacity(buf) < static_cast<jlong>(n * sizeof(float)))
        return JNI_FALSE;
    if (gain != 1.0f)
        for (size_t i = 0; i < n; ++i) p[i] *= gain;
    return spectrafilm::cleanup::reduceNoise(p, w, h, luma, chroma) ? JNI_TRUE : JNI_FALSE;
}
