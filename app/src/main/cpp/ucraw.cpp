#include "ucraw.h"

#include <jni.h>
#include <memory>
#include <new>
#include <string>

// dng_writer.cpp. Null when the picture doesn't lie in [pixels] like that.
const uint8_t *firstRow(JNIEnv *env, jobject pixels, jint stride, jint width, jint top, jint height, jint bits);

// One chunk per writer thread, freed when the thread ends with the clip.
static thread_local struct {
    std::unique_ptr<uint8_t[]> data;
    size_t room = 0, bytes = 0;
} chunk;

/** See packFrame(). Returns 0 or an errno value. */
static jint pack(JNIEnv *env, jint number, jlong timeNs, jbyteArray header, ucraw::Frame frame, const uint8_t *src, size_t stride, jint pattern = 0) {
    frame.pixelsAt = uint32_t(env->GetArrayLength(header));
    const size_t needed = ucraw::mostFrameBytes(frame) + (isApv(frame) ? stride : 0);
    if (chunk.room < needed) {
        chunk.data.reset(new (std::nothrow) uint8_t[needed]);
        chunk.room = chunk.data ? needed : 0;
        if (!chunk.data) return ENOMEM;
    }
    const auto headerBytes = env->GetByteArrayElements(header, nullptr);
    if (!headerBytes) {
        env->ExceptionClear();
        return ENOMEM;
    }
    chunk.bytes = ucraw::packFrame(chunk.data.get(), uint32_t(number), timeNs, frame, reinterpret_cast<const uint8_t *>(headerBytes), src, stride, pattern);
    env->ReleaseByteArrayElements(header, headerBytes, JNI_ABORT);
    return 0;
}

/** Leaves a frame in this thread's memory for append(). Without [pixels] it repeats the picture of the one before. Only DENSE needs the [pattern]. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_Ucraw_pack(JNIEnv *env, jobject, jint number, jlong timeNs, jbyteArray header, jobject pixels,
                                 jint stride, jint width, jint top, jint height, jint bits, jint compression, jint pattern) {
    const uint8_t *src = pixels ? firstRow(env, pixels, stride, width, top, height, bits) : nullptr;
    if (pixels && !src) return EINVAL;
    return pack(env, number, timeNs, header, {uint32_t(width), uint32_t(height), uint32_t(bits), 0, 0, uint16_t(compression)}, src, size_t(stride), pattern);
}

/** The same with a [picture] from the APV encoder, which goes from the buffer's position to its limit. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_Ucraw_packCoded(JNIEnv *env, jobject, jint number, jlong timeNs, jbyteArray header, jobject picture, jint position, jint bytes,
                                      jint width, jint height, jint bits, jint compression, jint firstGreen) {
    const auto *src = picture ? static_cast<const uint8_t *>(env->GetDirectBufferAddress(picture)) : nullptr;
    if (picture && (!src || bytes <= 0)) return EINVAL;
    ucraw::Frame frame{uint32_t(width), uint32_t(height), uint32_t(bits), 0, 0};
    frame.compression = uint16_t(compression);
    frame.firstGreen = uint16_t(firstGreen);
    return pack(env, number, timeNs, header, frame, src ? src + position : nullptr, size_t(bytes));
}

// The others return where in the file the new part starts, or a negative errno value.

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Ucraw_begin(JNIEnv *, jobject, jint file) {
    const ucraw::FileStart start;
    return ucraw::append(file, &start, sizeof start);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Ucraw_append(JNIEnv *, jobject, jint file) {
    return ucraw::append(file, chunk.data.get(), chunk.bytes);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Ucraw_appendSound(JNIEnv *, jobject, jint file, jint wav) {
    return ucraw::appendSound(file, wav);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Ucraw_appendMotion(JNIEnv *env, jobject, jint file, jbyteArray log) {
    std::vector<jbyte> copy(size_t(env->GetArrayLength(log)));
    env->GetByteArrayRegion(log, 0, jsize(copy.size()), copy.data());
    return ucraw::appendSmall(file, "GCSV", copy.data(), copy.size());
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Ucraw_appendIndex(JNIEnv *env, jobject, jint file, jlongArray places) {
    std::vector<int64_t> copy(size_t(env->GetArrayLength(places)));
    env->GetLongArrayRegion(places, 0, jsize(copy.size()), copy.data());
    return ucraw::appendIndex(file, copy.data(), copy.size());
}

// Reading. The place of every frame is kept in Kotlin, so nothing here has to be closed and any thread may read.

namespace {

struct Descriptor {
    int fd;
    bool read(uint64_t at, void *to, size_t bytes) const {
        for (auto *out = static_cast<uint8_t *>(to); bytes > 0;) {
            const auto n = pread64(fd, out, bytes, off64_t(at));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            out += n, at += uint64_t(n), bytes -= size_t(n);
        }
        return true;
    }
};

/** Loads the frame's header and the picture it shows. False when a part of that is damaged. */
bool loadPicture(JNIEnv *env, int file, jlongArray places, jint number, ucraw::Loaded &loaded, std::vector<uint8_t> &header) {
    Descriptor from{file};
    const auto at = [&](size_t i) {
        jlong place = 0;
        env->GetLongArrayRegion(places, jsize(i), 1, &place);
        return uint64_t(place);
    };
    return ucraw::loadPicture(from, size_t(number), at, loaded, header);
}

constexpr jint DAMAGED = -1;

}  // namespace

/** Whether the clip is complete, where its sound starts and how long that is, the same for how the phone moved, then the place and the time of each frame. Throws IOException. */
extern "C" JNIEXPORT jlongArray JNICALL Java_com_ultracam_raw_Ucraw_open(JNIEnv *env, jobject, jint file) {
    Descriptor from{file};
    ucraw::Contents contents;
    const int64_t size = lseek64(file, 0, SEEK_END);
    if (const char *problem = ucraw::open(from, uint64_t(size < 0 ? 0 : size), contents)) {
        env->ThrowNew(env->FindClass("java/io/IOException"), (std::string("The file ") + problem).c_str());
        return nullptr;
    }
    std::vector<jlong> all{contents.complete};
    for (const ucraw::Place &part : {contents.sound, contents.motion}) all.insert(all.end(), {part.at ? jlong(part.at + sizeof part.head) : 0, jlong(part.head.bytes)});
    for (const ucraw::Place &frame : contents.frames) all.insert(all.end(), {jlong(frame.at), frame.head.timeNs});
    const auto result = env->NewLongArray(jsize(all.size()));
    if (result) env->SetLongArrayRegion(result, 0, jsize(all.size()), all.data());
    return result;
}

/** Fills [about] with width, height, bits, compression and firstGreen and returns the DNG header. Null when the frame is damaged. */
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_ultracam_raw_Ucraw_header(JNIEnv *env, jobject, jint file, jlong place, jintArray about) {
    Descriptor from{file};
    ucraw::Loaded loaded;
    if (!ucraw::loadFrame(from, uint64_t(place), loaded)) return nullptr;
    const ucraw::Frame &f = loaded.frame;
    const jint numbers[] = {jint(f.width), jint(f.height), jint(f.bits), jint(f.compression), jint(f.firstGreen)};
    env->SetIntArrayRegion(about, 0, 5, numbers);
    const auto header = env->NewByteArray(jsize(f.pixelsAt));
    if (header) env->SetByteArrayRegion(header, 0, jsize(f.headerBytes), reinterpret_cast<const jbyte *>(loaded.header));
    return header;
}

/** RAW16 rows into [pixels]. Returns 0 or DAMAGED. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_Ucraw_read(JNIEnv *env, jobject, jint file, jlongArray places, jint number, jobject pixels, jint stride, jint width, jint height) {
    ucraw::Loaded loaded;
    std::vector<uint8_t> header;
    auto *to = static_cast<uint8_t *>(env->GetDirectBufferAddress(pixels));
    if (!loadPicture(env, file, places, number, loaded, header)) return DAMAGED;
    const ucraw::Frame &f = loaded.frame;
    if (int64_t(f.width) != width || int64_t(f.height) != height) return DAMAGED;
    if (!to || stride < width * 2 || int64_t(stride) * (height - 1) + width * 2 > env->GetDirectBufferCapacity(pixels)) return EINVAL;
    const bool good = ucraw::unpack(loaded, [&](const uint16_t *row) {
        memcpy(to, row, size_t(width) * 2);
        to += stride;
    });
    return good ? 0 : DAMAGED;
}

/** Returns 0, DAMAGED or an errno value. */
extern "C" JNIEXPORT jint JNICALL Java_com_ultracam_raw_Ucraw_writeDng(JNIEnv *env, jobject, jint file, jlongArray places, jint number, jstring path) {
    ucraw::Loaded loaded;
    std::vector<uint8_t> dng;
    if (!loadPicture(env, file, places, number, loaded, dng) || !ucraw::appendPixels(loaded, dng)) return DAMAGED;
    const char *name = env->GetStringUTFChars(path, nullptr);
    if (!name) return ENOMEM;
    const int error = saveFile(name, dng.data(), dng.size());
    env->ReleaseStringUTFChars(path, name);
    return error;
}

static ucraw::Frame frameLike(JNIEnv *env, jintArray about) {
    jint n[5] = {};
    env->GetIntArrayRegion(about, 0, 5, n);
    ucraw::Frame frame{uint32_t(n[0]), uint32_t(n[1]), uint32_t(n[2]), 0, 0};
    frame.compression = uint16_t(n[3]);
    frame.firstGreen = uint16_t(n[4]);
    return frame;
}

/** Copies the APV picture of a frame into [to] and returns its size, or DAMAGED, also when the frame isn't like [about]. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_Ucraw_coded(JNIEnv *env, jobject, jint file, jlongArray places, jint number, jintArray about, jobject to) {
    ucraw::Loaded loaded;
    std::vector<uint8_t> header;
    void *out = env->GetDirectBufferAddress(to);
    if (!out || !loadPicture(env, file, places, number, loaded, header) || !ucraw::sameKind(loaded.frame, frameLike(env, about)) ||
        int64_t(loaded.pictureBytes) > env->GetDirectBufferCapacity(to)) return DAMAGED;
    memcpy(out, loaded.picture, loaded.pictureBytes);
    return jint(loaded.pictureBytes);
}

/** Puts a decoded P210 picture into [to] as RAW16 rows. Strides are in bytes. Returns 0 or an errno value. */
extern "C" JNIEXPORT jint JNICALL
Java_com_ultracam_raw_Ucraw_gather(JNIEnv *env, jobject, jobject luma, jint lumaStride, jobject colours, jint colourStride, jintArray about, jobject to, jint stride) {
    const ucraw::Frame f = frameLike(env, about);
    const ucraw::Coded coded(f);
    const auto *y = static_cast<const uint16_t *>(env->GetDirectBufferAddress(luma)), *c = static_cast<const uint16_t *>(env->GetDirectBufferAddress(colours));
    auto *out = static_cast<uint8_t *>(env->GetDirectBufferAddress(to));
    const auto holds = [&](jobject buffer, int64_t rowStride, int64_t rows, int64_t rowBytes) {
        return rowStride >= rowBytes && rowStride * (rows - 1) + rowBytes <= env->GetDirectBufferCapacity(buffer);
    };
    if (!y || !c || !out || !holds(luma, lumaStride, coded.height, f.width) || !holds(colours, colourStride, coded.height, f.width) ||
        !holds(to, stride, f.height, f.width * 2)) return EINVAL;
    ucraw::gather({y, c, c + 1, size_t(lumaStride) / 2, size_t(colourStride) / 2, 2, 6}, f, [&](const uint16_t *row) {
        memcpy(out, row, size_t(f.width) * 2);
        out += stride;
    });
    return 0;
}

/** Saves RAW16 rows without gaps as a DNG file. Returns 0 or an errno value. */
extern "C" JNIEXPORT jint JNICALL Java_com_ultracam_raw_Ucraw_saveDng(JNIEnv *env, jobject, jstring path, jbyteArray header, jobject pixels, jintArray about) {
    const ucraw::Frame f = frameLike(env, about);
    const auto *row = static_cast<const uint16_t *>(env->GetDirectBufferAddress(pixels));
    if (!row || env->GetDirectBufferCapacity(pixels) < int64_t(f.width) * f.height * 2) return EINVAL;
    std::vector<uint8_t> dng(size_t(env->GetArrayLength(header)));
    env->GetByteArrayRegion(header, 0, jsize(dng.size()), reinterpret_cast<jbyte *>(dng.data()));
    ucraw::appendPixels(f, dng, [&](auto &&use) {
        for (uint32_t y = 0; y < f.height; y++) use(row + size_t(y) * f.width);
        return true;
    });
    const char *name = env->GetStringUTFChars(path, nullptr);
    if (!name) return ENOMEM;
    const int error = saveFile(name, dng.data(), dng.size());
    env->ReleaseStringUTFChars(path, name);
    return error;
}
