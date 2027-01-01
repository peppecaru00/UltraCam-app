// RAW repacking and DNG file writing, free of JNI so the PC test in src/test/cpp can compile it.
#pragma once

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>

#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

#ifndef O_BINARY
#define O_BINARY 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

// Android RAW10 is four bytes with the high 8 bits of each pixel, then a byte with their low bits, first pixel lowest.
// DNG wants the same 40 bits as one stream, highest bit first.
inline void packRowPortable(const uint8_t *src, uint8_t *dst, size_t bytes) {
    for (size_t i = 0; i + 5 <= bytes; i += 5, src += 5, dst += 5) {
        const uint8_t low = src[4];
        dst[0] = src[0];
        dst[1] = uint8_t(low << 6 | src[1] >> 2);
        dst[2] = uint8_t(src[1] << 6 | (low << 2 & 0x30) | src[2] >> 4);
        dst[3] = uint8_t(src[2] << 4 | (low >> 2 & 0x0C) | src[3] >> 6);
        dst[4] = uint8_t(src[3] << 2 | low >> 6);
    }
}

inline void packRow(const uint8_t *src, uint8_t *dst, size_t bytes) {
    size_t i = 0;
#ifdef __ARM_NEON
    // Three groups of five bytes at a time. Every output byte joins up to three pieces, one per table and shift pair
    // below; index 255 gives zero, a negative shift goes right.
    static const uint8_t pieceA[16] = {0, 1, 1, 2, 3, 5, 6, 6, 7, 8, 10, 11, 11, 12, 13, 255};
    static const int8_t shiftA[16] = {0, -2, 6, 4, 2, 0, -2, 6, 4, 2, 0, -2, 6, 4, 2, 0};
    static const uint8_t pieceB[16] = {255, 255, 2, 3, 255, 255, 255, 7, 8, 255, 255, 255, 12, 13, 255, 255};
    static const int8_t shiftB[16] = {0, 0, -4, -6, 0, 0, 0, -4, -6, 0, 0, 0, -4, -6, 0, 0};
    static const uint8_t pieceLow[16] = {255, 4, 4, 4, 4, 255, 9, 9, 9, 9, 255, 14, 14, 14, 14, 255};
    static const int8_t shiftLow[16] = {0, 6, 2, -2, -6, 0, 6, 2, -2, -6, 0, 6, 2, -2, -6, 0};
    static const uint8_t maskLow[16] = {0, 0xC0, 0x30, 0x0C, 3, 0, 0xC0, 0x30, 0x0C, 3, 0, 0xC0, 0x30, 0x0C, 3, 0};
    const uint8x16_t tableA = vld1q_u8(pieceA), tableB = vld1q_u8(pieceB), tableLow = vld1q_u8(pieceLow);
    const int8x16_t byA = vld1q_s8(shiftA), byB = vld1q_s8(shiftB), byLow = vld1q_s8(shiftLow);
    const uint8x16_t mask = vld1q_u8(maskLow);
    for (; i + 16 <= bytes; i += 15) {
        const uint8x16_t in = vld1q_u8(src + i);
        const uint8x16_t a = vshlq_u8(vqtbl1q_u8(in, tableA), byA);
        const uint8x16_t b = vshlq_u8(vqtbl1q_u8(in, tableB), byB);
        const uint8x16_t low = vandq_u8(vshlq_u8(vqtbl1q_u8(in, tableLow), byLow), mask);
        vst1q_u8(dst + i, vorrq_u8(vorrq_u8(a, b), low));
    }
#endif
    packRowPortable(src + i, dst + i, bytes - i);
}

// Android RAW16 is one 16-bit value per pixel, of which the sensor fills 12 or 14 bits. [width] is a multiple of 4.
template <int bits> void packWideRow(const uint8_t *src, uint8_t *dst, size_t width) {
    for (size_t x = 0; x < width; x += 4, src += 8, dst += bits / 2) {
        uint16_t v[4];
        memcpy(v, src, sizeof v);
        const uint64_t joined = (uint64_t(v[0]) << 3 * bits | uint64_t(v[1]) << 2 * bits | uint64_t(v[2]) << bits | v[3]) << (64 - 4 * bits);
        const uint64_t highestFirst = __builtin_bswap64(joined);
        memcpy(dst, &highestFirst, bits / 2);
    }
}

/** Returns 0 or an errno value. */
inline int writeAll(int fd, const uint8_t *data, size_t bytes) {
    while (bytes > 0) {
        const auto n = write(fd, data, bytes);
        if (n > 0) data += n, bytes -= size_t(n);
        else if (n == 0) return EIO;
        else if (errno != EINTR) return errno;
    }
    return 0;
}

/** Returns 0 or an errno value. Never replaces a file, and removes one that could not be completed. */
inline int saveFile(const char *path, const uint8_t *data, size_t bytes) {
    const int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_BINARY, 0660);
    if (fd < 0) return errno;
    // Through the page cache: Android's shared storage ignores O_DIRECT (measured on a CPH2841).
    int error = writeAll(fd, data, bytes);
    if (close(fd) != 0 && errno != EINTR && !error) error = errno;
    if (error) unlink(path);
    return error;
}

/**
 * Writes [headerBytes] bytes already at the start of [out], followed by [height] rows of [width] pixels from [src],
 * which is RAW10 when [bits] is 10 and RAW16 when it is 12 or 14.
 * Returns 0 or an errno value.
 */
inline int writeDng(const char *path, uint8_t *out, size_t headerBytes,
                    const uint8_t *src, size_t stride, size_t width, size_t height, int bits) {
    const size_t rowBytes = width * size_t(bits) / 8;
    for (size_t y = 0; y < height; y++) {
        const uint8_t *from = src + y * stride;
        uint8_t *to = out + headerBytes + y * rowBytes;
        if (bits == 10) packRow(from, to, rowBytes);
        else if (bits == 12) packWideRow<12>(from, to, width);
        else packWideRow<14>(from, to, width);
    }

    return saveFile(path, out, headerBytes + rowBytes * height);
}
