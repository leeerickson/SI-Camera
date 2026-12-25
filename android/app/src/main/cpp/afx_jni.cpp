// SI Audio Fixer for SI Camera: a thin JNI wrapper around the plugin's own engine.
#include <jni.h>
#include <cstring>
#include <vector>
#include "AudioFixerDSP.hpp"

namespace {
struct Fixer {
    afx::AudioFixerEngine engine;
    std::vector<float> outL, outR;
};

// Flush denormals to zero, as the plugins do on desktop, so dying tails stay fast.
inline void flushDenormals() {
#if defined(__aarch64__)
    uint64_t fpcr;
    asm volatile("mrs %0, fpcr" : "=r"(fpcr));
    asm volatile("msr fpcr, %0" :: "r"(fpcr | (1ull << 24)));
#endif
}
}

extern "C" {

JNIEXPORT jlong JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nCreate(JNIEnv*, jclass, jdouble fs) {
    auto* f = new Fixer();
    f->engine.setSampleRate(fs);
    return reinterpret_cast<jlong>(f);
}

JNIEXPORT void JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nRelease(JNIEnv*, jclass, jlong h) {
    delete reinterpret_cast<Fixer*>(h);
}

JNIEXPORT void JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nReset(JNIEnv*, jclass, jlong h) {
    reinterpret_cast<Fixer*>(h)->engine.reset();
}

JNIEXPORT void JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nSet(JNIEnv*, jclass, jlong h, jint i, jfloat v) {
    if (i >= 0 && static_cast<uint32_t>(i) < kParamCount) reinterpret_cast<Fixer*>(h)->engine.setParam(static_cast<uint32_t>(i), v);
}

JNIEXPORT jint JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nIndex(JNIEnv* env, jclass, jstring sym) {
    const char* s = env->GetStringUTFChars(sym, nullptr);
    jint found = -1;
    for (uint32_t i = 0; i < kParamCount; ++i) {
        const ParamInfo p = getParamInfo(i);
        if (p.symbol && std::strcmp(p.symbol, s) == 0) { found = static_cast<jint>(i); break; }
    }
    env->ReleaseStringUTFChars(sym, s);
    return found;
}

JNIEXPORT jfloat JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nDefault(JNIEnv*, jclass, jint i) {
    return (i >= 0 && static_cast<uint32_t>(i) < kParamCount) ? getParamInfo(static_cast<uint32_t>(i)).def : 0.f;
}

JNIEXPORT jint JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nCount(JNIEnv*, jclass) {
    return static_cast<jint>(kParamCount);
}

/** Processes [n] stereo samples in place. */
JNIEXPORT void JNICALL Java_com_streamingidiot_sicamera_AudioFixer_nProcess(JNIEnv* env, jclass, jlong h, jfloatArray l, jfloatArray r, jint n) {
    auto* f = reinterpret_cast<Fixer*>(h);
    flushDenormals();
    if (f->outL.size() < static_cast<size_t>(n)) { f->outL.resize(n); f->outR.resize(n); }
    jfloat* L = env->GetFloatArrayElements(l, nullptr);
    jfloat* R = env->GetFloatArrayElements(r, nullptr);
    f->engine.process(L, R, f->outL.data(), f->outR.data(), static_cast<uint32_t>(n));
    std::memcpy(L, f->outL.data(), sizeof(float) * n);
    std::memcpy(R, f->outR.data(), sizeof(float) * n);
    env->ReleaseFloatArrayElements(l, L, 0);
    env->ReleaseFloatArrayElements(r, R, 0);
}

}
