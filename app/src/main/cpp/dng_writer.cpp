#include "dng_writer.h"

#include <jni.h>
#include <memory>
#include <new>

#if defined(__ARM_NEON) && !defined(NDEBUG)
#include <android/log.h>
#include <atomic>
#include <cstring>
#include <vector>

// Debug builds compare the first frame of the first clip with the plain C++ path, which is the one tested on the PC.
static void checkNeonOnce(const uint8_t *src, size_t stride, const uint8_t *packed, size_t rowBytes, size_t height) {
    static std::atomic<bool> checked{false};
    if (checked.exchange(true)) return;
    std::vector<uint8_t> row(rowBytes);
    for (size_t y = 0; y < height; y++) {
        packRowPortable(src + y * stride, row.data(), rowBytes);
        if (memcmp(row.data(), packed + y * rowBytes, rowBytes) != 0) {
            __android_log_print(ANDROID_LOG_ERROR, "RawRecorder", "NEON SELF-CHECK FAILED at row %zu: RAW frames are wrong", y);
            return;
        }
    }
    __android_log_print(ANDROID_LOG_INFO, "RawRecorder", "NEON self-check passed (%zu rows)", height);
}
#endif

const uint8_t *firstRow(JNIEnv *env, jobject pixels, jint stride, jint width, jint top, jint height, jint bits) {
    const auto *src = static_cast<const uint8_t *>(env->GetDirectBufferAddress(pixels));
    const int64_t sourceBytes = bits == 10 ? int64_t(width) * 10 / 8 : int64_t(width) * 2;
    if (!src || (bits != 10 && bits != 12 && bits != 14) || width <= 0 || width % 4 || height <= 0 || top < 0 || stride < sourceBytes ||
        int64_t(stride) * (int64_t(top) + height - 1) + sourceBytes > env->GetDirectBufferCapacity(pixels)) {
        return nullptr;
    }
    return src + size_t(top) * size_t(stride);
}

/** Returns 0 or an errno value. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_DngWriter_write(JNIEnv *env, jobject, jstring path, jbyteArray header, jobject pixels,
                                      jint stride, jint width, jint top, jint height, jint bits) {
    const uint8_t *src = firstRow(env, pixels, stride, width, top, height, bits);
    if (!src) return EINVAL;
    const int64_t rowBytes = int64_t(width) * bits / 8;

    // One buffer per writer thread, freed when the thread ends with the clip.
    thread_local std::unique_ptr<uint8_t[]> out;
    thread_local size_t outBytes = 0;
    const jsize headerBytes = env->GetArrayLength(header);
    const size_t needed = size_t(headerBytes) + size_t(rowBytes) * size_t(height);
    if (outBytes < needed) {
        out.reset(new (std::nothrow) uint8_t[needed]);
        outBytes = out ? needed : 0;
        if (!out) return ENOMEM;
    }
    env->GetByteArrayRegion(header, 0, headerBytes, reinterpret_cast<jbyte *>(out.get()));

    const char *file = env->GetStringUTFChars(path, nullptr);
    if (!file) {
        env->ExceptionClear();
        return ENOMEM;
    }
    const int error = writeDng(file, out.get(), size_t(headerBytes), src, size_t(stride), size_t(width), size_t(height), bits);
    env->ReleaseStringUTFChars(path, file);
#if defined(__ARM_NEON) && !defined(NDEBUG)
    if (bits == 10) checkNeonOnce(src, size_t(stride), out.get() + headerBytes, size_t(rowBytes), size_t(height));
#endif
    return error;
}
