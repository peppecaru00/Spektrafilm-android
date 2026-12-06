/*
 * Spektrafilm for Android — JNI bridge for the burst merge (burst_merge.h). GPLv3.
 */
#include <jni.h>

#include <thread>
#include <vector>

#include "burst_merge.h"

extern "C" JNIEXPORT jboolean JNICALL Java_com_spectrafilm_libraw_BurstMerge_nativeMerge(
    JNIEnv* env, jobject, jobjectArray frames, jintArray rowStrides, jint width, jint height, jfloatArray black,
    jfloat white, jfloat noiseS, jfloat noiseO, jint outShift, jobject out, jfloatArray result) {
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
    const sfburst::Result r = sfburst::merge(fr, p, dst);
    const jfloat res[2] = {static_cast<jfloat>(r.reference), r.meanFrames};
    env->SetFloatArrayRegion(result, 0, 2, res);
    return JNI_TRUE;
}
