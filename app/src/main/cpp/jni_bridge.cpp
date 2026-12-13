#include <jni.h>

#include <vector>

#include <android/log.h>

#include "miner.h"

// Metodos de `object NativeMiner` (com.btcminer.pixel.nativebridge): instancia (jobject), no estaticos.
#define JNI_FN(name) Java_com_btcminer_pixel_nativebridge_NativeMiner_##name

namespace {

bool read_bytes(JNIEnv *env, jbyteArray arr, std::vector<uint8_t> &out) {
    if (arr == nullptr) return false;
    jsize n = env->GetArrayLength(arr);
    out.resize((size_t)n);
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(out.data()));
    return !env->ExceptionCheck();
}

jbyteArray make_bytes(JNIEnv *env, const uint8_t *data, size_t n) {
    jbyteArray arr = env->NewByteArray((jsize)n);
    if (arr != nullptr && n > 0) env->SetByteArrayRegion(arr, 0, (jsize)n, reinterpret_cast<const jbyte *>(data));
    return arr;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL JNI_FN(hasShaExtension)(JNIEnv *, jobject) {
    return miner::has_sha_extension() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL JNI_FN(selfTest)(JNIEnv *, jobject) {
    return miner::self_test() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jdouble JNICALL JNI_FN(benchmark)(JNIEnv *, jobject, jint seconds) {
    return miner::benchmark(seconds);
}

JNIEXPORT void JNICALL JNI_FN(start)(JNIEnv *, jobject, jint threads, jlong cpuMask) {
    miner::start(threads, (uint64_t)cpuMask);
}

JNIEXPORT void JNICALL JNI_FN(stop)(JNIEnv *, jobject) { miner::stop(); }

JNIEXPORT void JNICALL JNI_FN(setJob)(JNIEnv *env, jobject, jlong generation, jbyteArray headers,
                                      jbyteArray shareTarget) {
    std::vector<uint8_t> h, t;
    if (!read_bytes(env, headers, h) || !read_bytes(env, shareTarget, t) || t.size() != 32) return;
    if (!miner::set_job((uint64_t)generation, h.data(), (int)h.size(), t.data()))
        __android_log_print(ANDROID_LOG_WARN, "btcminer", "setJob ignorado: headers=%d bytes no coincide con los hilos activos",
                           (int)h.size());
}

JNIEXPORT void JNICALL JNI_FN(setThreadHeader)(JNIEnv *env, jobject, jint thread, jlong generation,
                                               jbyteArray header76) {
    std::vector<uint8_t> h;
    if (!read_bytes(env, header76, h) || h.size() != (size_t)miner::kHeaderLen) return;
    miner::set_thread_header(thread, (uint64_t)generation, h.data());
}

JNIEXPORT void JNICALL JNI_FN(setPower)(JNIEnv *, jobject, jint activeThreads, jint dutyPercent) {
    miner::set_power(activeThreads, dutyPercent);
}

JNIEXPORT jlong JNICALL JNI_FN(totalHashes)(JNIEnv *, jobject) {
    return (jlong)miner::total_hashes();
}

JNIEXPORT jlong JNICALL JNI_FN(exhaustedMask)(JNIEnv *, jobject) {
    return (jlong)miner::exhausted_mask();
}

JNIEXPORT jlongArray JNICALL JNI_FN(pollShares)(JNIEnv *env, jobject) {
    std::vector<uint64_t> v;
    miner::poll_shares(v);
    jlongArray arr = env->NewLongArray((jsize)v.size());
    if (arr != nullptr && !v.empty())
        env->SetLongArrayRegion(arr, 0, (jsize)v.size(), reinterpret_cast<const jlong *>(v.data()));
    return arr;
}

JNIEXPORT jbyteArray JNICALL JNI_FN(pollSamples)(JNIEnv *env, jobject) {
    std::vector<uint8_t> v;
    miner::poll_samples(v);
    return make_bytes(env, v.data(), v.size());
}

JNIEXPORT jbyteArray JNICALL JNI_FN(bestHash)(JNIEnv *env, jobject) {
    uint8_t b[32];
    miner::best_hash(b);
    return make_bytes(env, b, 32);
}

} // extern "C"
