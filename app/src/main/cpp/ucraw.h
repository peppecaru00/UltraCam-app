// The UCRAW format (.ucraw): one RAW clip in one file, with its sound and compressed, normally without any loss. Written by the app
// and read by tools/ucraw2dng. Free of JNI, so that and the PC test can compile it.
//
// Numbers are little-endian and every part starts at a multiple of 8 bytes, with zeros before it where needed.
//   file   "UCRAW\0\0\0", the version as 64 bits, then chunks. Whatever stopped a recording, all chunks before that are good.
//   chunk  Chunk, its payload, then checksum() of all that as 64 bits. Readers skip a type they don't know.
//   FRAM   Frame, the DNG header without the zeros at its end, the picture. No picture means the same one as in the chunk
//          before: it stands in for a frame the camera lost. A CinemaDNG file is the header, zeros up to
//          Frame::pixelsAt, and the pixels as packWideRow() packs them.
//   WAVE   the sound as a complete WAV file.
//   GCSV   how the phone moved, as a complete .gcsv file, which Gyroflow reads.
//   INDX   where each chunk before this one starts, then where this one starts, 64 bits each. The last chunk; a file
//          without it was cut off.
//
// Frame::compression 0 is the one without loss. There a picture goes row by row, each filled up to a multiple of 16 pixels. The even and the odd columns are separate, so
// that all neighbours have the same colour. Each pixel is predicted as
//     (left + (above + aboveRight + 1) / 2 + 1) / 2
// where above is two rows up. Above the first two rows everything is 0, left of a row is the first pixel above, and
// right of it is the last pixel above. The difference to that, modulo 2^bits and with its sign moved to the lowest bit
// (0, -1, 1, -2, 2 are stored as 0 to 4), goes into blocks of 8 with as many bits as the largest one needs.
// A row starts with these numbers of bits, 4 bits per block, and then has the blocks, 8 numbers of n bits in n bytes,
// the first one lowest. Even and odd columns take turns, even ones first (and in the lower 4 bits).
// No block needs more bits than the pixels have, so even noise grows by no more than half a bit per pixel.
//
// Compression 3 has no loss either: a smaller picture for about twice the work. It is a frame of CRAW Dense, codec 5 of Cinematic RAW Studio by
// matthew777777, without its own checksum: https://github.com/matthew777777/CinematicRAWStudio-Spec, chapters 3.1 to 3.3 and 3.10. See craw/NOTICE.
//
// 1 and 2 are one access unit of APV, as the phone's encoder writes it: a 10-bit 4:2:2 picture whose
// samples are the RAW pixels in another order, see Coded. codeValues() has the RAW value of each of its 1024 codes.
#pragma once

#include "craw/Dense.h"
#include "dng_writer.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <memory>
#include <vector>

namespace ucraw {

static_assert(__BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__, "the format is written as it lies in memory");

struct FileStart {
    char magic[8] = "UCRAW";
    uint64_t version = 1;
};

struct Chunk {
    char type[4];
    uint32_t number;   // of the frame in the clip, from 0
    uint64_t bytes;    // of the payload
    int64_t timeNs;    // when the sensor started the frame, on its own clock
};

struct Frame {
    uint32_t width, height, bits;
    uint32_t headerBytes, pixelsAt;
    uint16_t compression = 0;
    uint16_t firstGreen = 0; // which column of the first row is green, 0 or 1; only for APV
};

constexpr uint16_t LOSSLESS = 0, FINE = 1, SMALL = 2, DENSE = 3; // Frame::compression
constexpr bool isApv(const Frame &f) { return f.compression == FINE || f.compression == SMALL; }

constexpr size_t CHECK_BYTES = 8;
/** Packing and unpacking move whole words and may touch this much behind the end. */
constexpr size_t SLACK = 16;

constexpr uint64_t aligned(uint64_t bytes) { return (bytes + 7) & ~uint64_t(7); }

/** Finds damage, not forgery. [bytes] is a multiple of 8; long data can go in parts, each with the [sum] of the one before. */
inline uint64_t checksum(const uint8_t *data, size_t bytes, uint64_t sum = 0x5543524157) {
    for (size_t i = 0; i < bytes; i += 8) {
        uint64_t word;
        memcpy(&word, data + i, 8);
        sum = (sum ^ word) * 0x9E3779B97F4A7C15;
    }
    return sum;
}

// region Pictures

/** The even or the odd columns of one row, with a neighbour on each side. */
class Line {
    std::vector<uint16_t> pixels;
public:
    explicit Line(size_t count) : pixels(count + 2) {}
    uint16_t *data() { return pixels.data() + 1; }
    const uint16_t *data() const { return pixels.data() + 1; }
};

/** 8 numbers of up to 14 bits. Returns how many bytes they took, which is also how many bits each of them has. */
inline unsigned packBlock(const uint16_t *v, uint8_t *out) {
    uint64_t a, b;
    memcpy(&a, v, 8);
    memcpy(&b, v + 4, 8);
    uint64_t any = a | b;
    any |= any >> 32;
    any = (any | any >> 16) & 0xFFFF;
    const unsigned n = any ? 64 - unsigned(__builtin_clzll(any)) : 0;
    // Pushes four numbers together, first in pairs, then the two pairs.
    const auto join = [n](uint64_t w) {
        w = (w & 0x0000FFFF0000FFFF) | (w & 0xFFFF0000FFFF0000) >> (16 - n);
        return (w & 0xFFFFFFFF) | w >> 32 << 2 * n;
    };
    a = join(a);
    b = join(b);
    a |= b << 4 * n;
    b = b >> 1 >> (63 - 4 * n);
    memcpy(out, &a, 8);
    memcpy(out + 8, &b, 8);
    return n;
}

inline void unpackBlock(const uint8_t *in, unsigned n, uint16_t *v) {
    uint64_t a, b;
    memcpy(&a, in, 8);
    memcpy(&b, in + n / 2, 8);
    b >>= n % 2 * 4;
    const uint64_t one = (uint64_t(1) << n) - 1, two = (uint64_t(1) << 2 * n) - 1;
    const auto split = [=](uint64_t w) {
        w = (w & two) | (w >> 2 * n & two) << 32;
        return (w & (one | one << 32)) | (w >> n & (one | one << 32)) << 16;
    };
    a = split(a);
    b = split(b);
    memcpy(v, &a, 8);
    memcpy(v + 4, &b, 8);
}

/** RAW10 as in packRowPortable, to one number per pixel. */
inline void spreadRaw10(const uint8_t *src, uint16_t *dst, size_t width) {
    for (size_t x = 0; x < width; x += 4, src += 5, dst += 4) {
        uint32_t high;
        memcpy(&high, src, 4);
        uint64_t v = (high | uint64_t(high) << 16) & 0x0000FFFF0000FFFF;
        v = (v | v << 8) & 0x00FF00FF00FF00FF;
        const uint64_t low = src[4];
        v = v << 2 | ((low | low << 14 | low << 28 | low << 42) & 0x0003000300030003);
        memcpy(dst, &v, 8);
    }
}

// This and the loop over a line in packPicture() are kept so simple that the compiler makes NEON code of them.
inline void splitColumns(const uint8_t *row, uint16_t *__restrict even, uint16_t *__restrict odd, size_t pairs, uint16_t mask) {
    for (size_t i = 0; i < pairs; i++) {
        uint16_t pair[2];
        memcpy(pair, row + 4 * i, 4);
        even[i] = pair[0] & mask;
        odd[i] = pair[1] & mask;
    }
}

constexpr size_t wholeBlocks(size_t width) { return (width + 15) / 16 * 16; }

constexpr size_t mostPictureBytes(size_t width, size_t height, int bits) {
    return height * (wholeBlocks(width) / 16 + wholeBlocks(width) * size_t(bits) / 8);
}

/**
 * Packs [height] rows of [width] pixels, a multiple of 4, from [src], which is RAW10 when [bits] is 10 and RAW16 when it
 * is 12 or 14. [out] needs room for mostPictureBytes() and SLACK. Returns the size.
 */
inline size_t packPicture(const uint8_t *src, size_t stride, size_t width, size_t height, int bits, uint8_t *out) {
    const size_t wide = wholeBlocks(width), half = wide / 2;
    const uint16_t mask = uint16_t((1 << bits) - 1);
    std::vector<uint16_t> spread(width);
    // By odd or even row, then column. After each row the new lines become the ones above.
    Line above[2][2] = {{Line(half), Line(half)}, {Line(half), Line(half)}}, fresh[2] = {Line(half), Line(half)};
    std::vector<uint16_t> packed[2] = {std::vector<uint16_t>(half), std::vector<uint16_t>(half)};

    uint8_t *const start = out;
    for (size_t y = 0; y < height; y++, src += stride) {
        const uint8_t *row = src;
        if (bits == 10) {
            spreadRaw10(src, spread.data(), width);
            row = reinterpret_cast<const uint8_t *>(spread.data());
        }
        splitColumns(row, fresh[0].data(), fresh[1].data(), width / 2, mask);
        for (size_t c = 0; c < 2; c++) {
            uint16_t *line = fresh[c].data();
            const uint16_t *up = above[y % 2][c].data();
            for (size_t i = width / 2; i <= half; i++) line[i] = line[i - 1];
            line[-1] = up[0];
            uint16_t *__restrict to = packed[c].data();
            for (size_t i = 0; i < half; i++) {
                const uint16_t above2 = uint16_t((up[i] + up[i + 1] + 1) >> 1);
                const uint16_t expected = uint16_t((line[i - 1] + above2 + 1) >> 1);
                const auto difference = int16_t(uint16_t(line[i] - expected) << (16 - bits));  // drops what is beyond the bits
                to[i] = uint16_t(difference >> 15 ^ difference >> (15 - bits));
            }
            std::swap(above[y % 2][c], fresh[c]);
        }
        uint8_t *sizes = out;
        out += wide / 16;
        for (size_t i = 0; i < half; i += 8) {
            const unsigned even = packBlock(&packed[0][i], out);
            out += even;
            const unsigned odd = packBlock(&packed[1][i], out);
            out += odd;
            *sizes++ = uint8_t(even | odd << 4);
        }
    }
    return size_t(out - start);
}

/**
 * Calls [row] with the pixels of every row, first row first. Returns false as soon as [in] can't be a picture of this
 * size; SLACK bytes behind its end must be readable.
 */
template <class Row>
bool unpackPicture(const uint8_t *in, size_t bytes, size_t width, size_t height, int bits, Row &&row) {
    const size_t wide = wholeBlocks(width), half = wide / 2;
    const uint8_t *const end = in + bytes;
    const auto mask = uint16_t((1 << bits) - 1);
    Line above[2][2] = {{Line(half), Line(half)}, {Line(half), Line(half)}};
    std::vector<uint16_t> packed[2] = {std::vector<uint16_t>(half), std::vector<uint16_t>(half)}, whole(wide);

    for (size_t y = 0; y < height; y++) {
        if (size_t(end - in) < wide / 16) return false;
        const uint8_t *sizes = in;
        in += wide / 16;
        for (size_t i = 0; i < half; i += 8) {
            const unsigned even = *sizes & 15, odd = *sizes >> 4;
            sizes++;
            if (even > unsigned(bits) || odd > unsigned(bits) || size_t(end - in) < even + odd) return false;
            unpackBlock(in, even, &packed[0][i]);
            unpackBlock(in + even, odd, &packed[1][i]);
            in += even + odd;
        }
        uint16_t *const line[2] = {above[y % 2][0].data(), above[y % 2][1].data()};
        uint16_t left[2] = {line[0][0], line[1][0]};
        for (size_t i = 0; i < half; i++) {
            for (size_t c = 0; c < 2; c++) {
                const unsigned v = packed[c][i], above2 = (line[c][i] + line[c][i + 1] + 1u) >> 1;
                left[c] = uint16_t(((v >> 1 ^ (0u - (v & 1))) + ((left[c] + above2 + 1) >> 1)) & mask);
                line[c][i] = whole[2 * i + c] = left[c];
            }
        }
        for (uint16_t *l : line) l[half] = l[half - 1];
        row(whole.data());
    }
    return in == end;
}

// endregion

// region Dense pictures

/** Pixels on each side of a tile. */
constexpr uint32_t TILE = 256;

/** What CRAW has before the tiles. Behind it is where each of them starts and where the last one ends, 32 bits each, counted from the first tile. */
struct DenseStart {
    uint8_t codec = 5, bits, pattern; // RGGB, GRBG, GBRG, BGGR
    uint8_t flags = 1;                // there is no checksum
    uint32_t width, height;
    uint16_t tile = TILE / 2, rice;   // the first guess how much neighbours differ
    uint32_t sum = 0, tiles;
};

constexpr uint32_t tiles(const Frame &f) { return ((f.width + TILE - 1) / TILE) * ((f.height + TILE - 1) / TILE); }

/** A tile that packing wouldn't make smaller has its bare pixels. */
constexpr size_t storedBytes(size_t width, size_t height) { return 1 + width * height * 2; }

inline size_t mostDenseBytes(const Frame &f) {
    return sizeof(DenseStart) + (tiles(f) + 1) * 4 + tiles(f) + size_t(f.width) * f.height * 2 + craw::detail::denseBound(TILE / 2, TILE / 2);
}

/** Packs a picture of even height as [packPicture] does. [out] needs room for mostDenseBytes(). Returns the size. */
inline size_t packDense(const uint8_t *src, size_t stride, const Frame &f, int pattern, uint8_t *out) {
    const DenseStart start{.bits = uint8_t(f.bits), .pattern = uint8_t(pattern), .width = f.width, .height = f.height, .rice = uint16_t(64 << (f.bits - 10)), .tiles = tiles(f)};
    memcpy(out, &start, sizeof start);
    uint8_t *place = out + sizeof start, *const first = place + (start.tiles + 1) * 4, *to = first;
    const auto mask = uint16_t((1 << f.bits) - 1);
    std::vector<uint16_t> pixels(TILE * TILE);
    const auto mark = [&] {
        const auto at = uint32_t(to - first);
        memcpy(place, &at, 4);
        place += 4;
    };
    for (uint32_t top = 0; top < f.height; top += TILE) {
        for (uint32_t left = 0; left < f.width; left += TILE) {
            const uint32_t width = std::min(TILE, f.width - left), height = std::min(TILE, f.height - top);
            for (uint32_t y = 0; y < height; y++) {
                const uint8_t *row = src + (top + y) * stride;
                uint16_t *__restrict line = &pixels[y * TILE];
                if (f.bits == 10) {
                    spreadRaw10(row + left / 4 * 5, line, width);
                    continue;
                }
                memcpy(line, row + left * 2, width * 2);
                for (uint32_t x = 0; x < width; x++) line[x] &= mask;
            }
            mark();
            uint16_t most = 0;
            const size_t bytes = craw::detail::denseEncodeTile({pixels.data(), TILE, int(f.bits), pattern, start.rice, 0, 0, width / 2, height / 2}, to, most);
            if (bytes && bytes < storedBytes(width, height)) {
                to += bytes;
                continue;
            }
            *to++ = 1;
            for (uint32_t cell = 0; cell < 4; cell++) {
                for (uint32_t y = cell / 2; y < height; y += 2) for (uint32_t x = cell % 2; x < width; x += 2, to += 2) memcpy(to, &pixels[y * TILE + x], 2);
            }
        }
    }
    mark();
    return size_t(to - out);
}

/** Puts the picture into [out], rows without gaps. False when [in] can't be a picture like [f]. */
inline bool unpackDense(const uint8_t *in, size_t bytes, const Frame &f, uint16_t *out) {
    DenseStart start;
    const size_t before = sizeof start + (size_t(tiles(f)) + 1) * 4;
    if (bytes < before || f.height % 2) return false;
    memcpy(&start, in, sizeof start);
    if (start.codec != 5 || start.bits != f.bits || start.pattern > 3 || start.width != f.width || start.height != f.height || start.tile != TILE / 2 || start.tiles != tiles(f)) return false;
    const auto mask = uint16_t((1 << f.bits) - 1);
    const uint8_t *const first = in + before;
    uint32_t n = 0;
    for (uint32_t top = 0; top < f.height; top += TILE) {
        for (uint32_t left = 0; left < f.width; left += TILE, n++) {
            const uint32_t width = std::min(TILE, f.width - left), height = std::min(TILE, f.height - top);
            uint32_t at[2];
            memcpy(at, in + sizeof start + n * 4, sizeof at);
            if (at[0] >= at[1] || at[1] > bytes - before) return false;
            const uint8_t *tile = first + at[0];
            const size_t size = at[1] - at[0];
            uint16_t *to = out + size_t(top) * f.width + left;
            if (*tile == 0) {
                if (craw::detail::denseDecodeTile(tile, size, int(f.bits), start.pattern, start.rice, width / 2, height / 2, to, f.width)) return false;
                continue;
            }
            if (*tile++ != 1 || size != storedBytes(width, height)) return false;
            for (uint32_t cell = 0; cell < 4; cell++) {
                for (uint32_t y = cell / 2; y < height; y += 2) for (uint32_t x = cell % 2; x < width; x += 2, tile += 2) {
                    uint16_t value;
                    memcpy(&value, tile, 2);
                    to[size_t(y) * f.width + x] = value & mask;
                }
            }
        }
    }
    return true;
}

// endregion

// region Writing. Everything returns an errno value: sizes and places are never negative, errors always are.

/** Fills the space up to the next multiple of 8 and adds the checksum. Returns the size with both. */
inline size_t seal(uint8_t *chunk, size_t bytes) {
    memset(chunk + bytes, 0, aligned(bytes) - bytes);
    bytes = aligned(bytes);
    const uint64_t sum = checksum(chunk, bytes);
    memcpy(chunk + bytes, &sum, CHECK_BYTES);
    return bytes + CHECK_BYTES;
}

inline size_t mostFrameBytes(const Frame &f) {
    return sizeof(Chunk) + sizeof(Frame) + aligned(f.pixelsAt) + (f.compression == DENSE ? mostDenseBytes(f) : mostPictureBytes(f.width, f.height, int(f.bits))) + 8 + CHECK_BYTES + SLACK;
}

/**
 * Puts a FRAM chunk into [out], which has room for mostFrameBytes(), and returns its size. [src] is null for a repeated picture. An APV picture is [stride] bytes long.
 * Only DENSE needs the [pattern] of the colours, see DenseStart.
 */
inline size_t packFrame(uint8_t *out, uint32_t number, int64_t timeNs, Frame f, const uint8_t *header, const uint8_t *src, size_t stride, int pattern = 0) {
    f.headerBytes = f.pixelsAt;
    while (f.headerBytes > 0 && header[f.headerBytes - 1] == 0) f.headerBytes--;
    size_t bytes = sizeof(Chunk) + sizeof f;
    memcpy(out + sizeof(Chunk), &f, sizeof f);
    memcpy(out + bytes, header, f.headerBytes);
    memset(out + bytes + f.headerBytes, 0, aligned(f.headerBytes) - f.headerBytes);
    bytes += aligned(f.headerBytes);
    if (src && isApv(f)) memcpy(out + bytes, src, stride), bytes += stride;
    else if (src && f.compression == DENSE) bytes += packDense(src, stride, f, pattern, out + bytes);
    else if (src) bytes += packPicture(src, stride, f.width, f.height, int(f.bits), out + bytes);
    const Chunk head{{'F', 'R', 'A', 'M'}, number, bytes - sizeof(Chunk), timeNs};
    memcpy(out, &head, sizeof head);
    return seal(out, bytes);
}

/** Takes back what was written since [at], so that the file still ends with a complete chunk. */
inline int64_t undo(int fd, int64_t at, int error) {
    if (ftruncate64(fd, at) != 0 || lseek64(fd, at, SEEK_SET) < 0) return -EIO;
    return -error;
}

/** Returns where in the file [data] went. */
inline int64_t append(int fd, const void *data, size_t bytes) {
    const int64_t at = lseek64(fd, 0, SEEK_CUR);
    if (at < 0) return -errno;
    const int error = writeAll(fd, static_cast<const uint8_t *>(data), bytes);
    return error ? undo(fd, at, error) : at;
}

/** Copies the WAV file open as [wav] into a WAVE chunk and returns where that is. */
inline int64_t appendSound(int fd, int wav) {
    const int64_t at = lseek64(fd, 0, SEEK_CUR), size = lseek64(wav, 0, SEEK_END);
    if (at < 0 || size < 0 || lseek64(wav, 0, SEEK_SET) < 0) return -errno;
    std::vector<uint8_t> block(1 << 20);
    const Chunk head{{'W', 'A', 'V', 'E'}, 0, uint64_t(size), 0};
    memcpy(block.data(), &head, sizeof head);
    size_t filled = sizeof head;
    uint64_t sum = checksum(nullptr, 0);
    for (int64_t left = size; left > 0 || filled > 0;) {
        while (left > 0 && filled < block.size()) {
            const auto n = read(wav, block.data() + filled, unsigned(std::min(int64_t(block.size() - filled), left)));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return undo(fd, at, n ? errno : EIO);
            filled += size_t(n);
            left -= n;
        }
        memset(block.data() + filled, 0, aligned(filled) - filled);
        filled = aligned(filled);
        sum = checksum(block.data(), filled, sum);
        if (const int error = writeAll(fd, block.data(), filled)) return undo(fd, at, error);
        filled = 0;
    }
    if (const int error = writeAll(fd, reinterpret_cast<const uint8_t *>(&sum), CHECK_BYTES)) return undo(fd, at, error);
    return at;
}

/** Adds a chunk that is small enough to be put together in memory, and returns where it is. */
inline int64_t appendSmall(int fd, const char (&type)[5], const void *data, size_t bytes) {
    Chunk head{{}, 0, bytes, 0};
    memcpy(head.type, type, sizeof head.type);
    const auto *start = reinterpret_cast<const uint8_t *>(&head), *from = static_cast<const uint8_t *>(data);
    std::vector<uint8_t> chunk(start, start + sizeof head);
    chunk.insert(chunk.end(), from, from + bytes);
    chunk.resize(sizeof head + aligned(bytes) + CHECK_BYTES);
    return append(fd, chunk.data(), seal(chunk.data(), sizeof head + bytes));
}

/** Ends the file. [places] is where each chunk is. */
inline int64_t appendIndex(int fd, const int64_t *places, size_t count) {
    const int64_t at = lseek64(fd, 0, SEEK_CUR);
    if (at < 0) return -errno;
    std::vector<int64_t> all(places, places + count);
    all.push_back(at);
    return appendSmall(fd, "INDX", all.data(), all.size() * 8);
}

// endregion

// region APV pictures

/**
 * How the RAW picture lies in the 4:2:2 one. Brightness: the green pixels of each row. The first colour: the other
 * pixels of the even rows, the left half of them above the right half. The second colour: the same of the odd rows.
 * So neighbours stay neighbours. APV works in blocks of 16, which the last pixels are repeated for.
 */
struct Coded {
    uint32_t width, height;
    explicit Coded(const Frame &f) : width((f.width / 2 + 15) / 16 * 16), height((f.height / 2 + 15) / 16 * 32) {}
};

/**
 * The noise of a sensor grows with the root of the light, so on this scale it is about the same everywhere (at the
 * lowest ISO about 2 of the 1024 codes). With light = RAW value in 10-bit units - 64, which is black:
 *     code = (sign(light) * (sqrt(|light| + 1) - 1) + CODE_BLACK) * CODE_SCALE
 */
constexpr double CODE_BLACK = 7.0622577483, CODE_SCALE = 1023 / (30 + CODE_BLACK);

inline std::array<uint16_t, 1024> codeValues(int bits) {
    std::array<uint16_t, 1024> values;
    for (int code = 0; code < 1024; code++) {
        const double root = code / CODE_SCALE - CODE_BLACK, size = (std::abs(root) + 1) * (std::abs(root) + 1) - 1;
        values[size_t(code)] = uint16_t(std::clamp<long>(std::lround((std::copysign(size, root) + 64) * (1 << (bits - 10))), 0, (1 << bits) - 1));
    }
    return values;
}

/** A decoded picture. Strides are in samples, [step] is from one colour sample to the next, [shift] how far up the 10 bits are. */
struct Planes { const uint16_t *luma, *first, *second; size_t lumaStride, colourStride, step; int shift; };

/** Calls [row] with the pixels of one RAW row after the other. */
template <class Row> bool gather(const Planes &from, const Frame &f, Row &&row) {
    const auto values = codeValues(int(f.bits));
    const auto value = [&](uint16_t sample) { return values[(sample >> from.shift) & 1023]; };
    const size_t half = f.width / 4, below = Coded(f).height / 2;
    std::vector<uint16_t> pixels(f.width);
    for (size_t y = 0; y < f.height; y++) {
        const uint16_t *greens = from.luma + y * from.lumaStride, *left = (y % 2 ? from.second : from.first) + y / 2 * from.colourStride;
        uint16_t *green = pixels.data() + (y + f.firstGreen) % 2, *other = pixels.data() + (y + f.firstGreen + 1) % 2;
        for (size_t x = 0; x < half * 2; x++) green[x * 2] = value(greens[x]);
        for (size_t x = 0; x < half; x++) other[x * 2] = value(left[x * from.step]);
        for (size_t x = 0; x < half; x++) other[(half + x) * 2] = value(left[(below * from.colourStride) + x * from.step]);
        row(pixels.data());
    }
    return true;
}

// endregion

// region Reading. File is anything with bool read(uint64_t at, void *to, size_t bytes). Nothing in a file is trusted.

constexpr uint64_t CHUNK_EXTRA = sizeof(Chunk) + CHECK_BYTES;
// Far more than any phone's sensor has. Keeps damaged numbers from asking for absurd amounts of memory.
constexpr uint32_t MOST_PIXELS = 100'000'000, MOST_HEADER = 1 << 20;
constexpr uint64_t MOST_CHUNK = 2 * MOST_PIXELS + MOST_HEADER;

struct Place {
    uint64_t at = 0;
    Chunk head{};
    bool is(const char *type) const { return memcmp(head.type, type, 4) == 0; }
};

struct Contents {
    std::vector<Place> frames;
    Place sound, motion;    // at 0 when there is none
    bool complete = false;  // false when the end is missing
};

/** Reads the start of a chunk, if there can be a complete one. */
template <class File> bool find(File &file, uint64_t size, uint64_t at, Place &found) {
    found.at = at;
    return at % 8 == 0 && at <= size && size - at >= CHUNK_EXTRA && file.read(at, &found.head, sizeof(Chunk)) &&
           found.head.bytes <= size - at - CHUNK_EXTRA && aligned(found.head.bytes) <= size - at - CHUNK_EXTRA;
}

/** Reads a whole chunk with SLACK behind it. False when it is damaged. */
template <class File> bool load(File &file, uint64_t at, Chunk &head, std::vector<uint8_t> &chunk) {
    if (!file.read(at, &head, sizeof head) || head.bytes > MOST_CHUNK) return false;
    const size_t bytes = sizeof head + size_t(aligned(head.bytes));
    try {
        chunk.resize(bytes + CHECK_BYTES + SLACK);
    } catch (const std::bad_alloc &) {
        return false;
    }
    uint64_t sum;
    if (!file.read(at, chunk.data(), bytes + CHECK_BYTES)) return false;
    memcpy(&sum, &chunk[bytes], sizeof sum);
    return sum == checksum(chunk.data(), bytes) && memcmp(chunk.data(), &head, sizeof head) == 0;
}

/** Where the index says the chunks are. False when there is none, because the recording was cut off, or when it is damaged. */
template <class File> bool readIndex(File &file, uint64_t size, std::vector<Place> &places) {
    uint64_t at;
    Place index;
    std::vector<uint8_t> chunk;
    if (size < 16 || !file.read(size - 16, &at, 8) || !find(file, size, at, index) || !index.is("INDX") ||
        index.head.bytes % 8 || !load(file, at, index.head, chunk)) return false;
    for (size_t i = 0; i + 8 < index.head.bytes; i += 8) {
        Place place;
        memcpy(&at, &chunk[sizeof(Chunk) + i], 8);
        if (find(file, size, at, place)) places.push_back(place);
    }
    return true;
}

/** Finds the chunks from one to the next, up to the last complete one. */
template <class File> void walk(File &file, uint64_t size, std::vector<Place> &places) {
    const auto isType = [](const char *type) { return std::all_of(type, type + 4, [](char c) { return c >= 'A' && c <= 'Z'; }); };
    Place place;
    for (uint64_t at = sizeof(FileStart); find(file, size, at, place) && isType(place.head.type); at += CHUNK_EXTRA + aligned(place.head.bytes)) {
        places.push_back(place);
    }
}

/** Returns null, or what is wrong with the file. */
template <class File> const char *open(File &file, uint64_t size, Contents &contents) {
    FileStart start;
    const FileStart ours;
    if (size < sizeof start || !file.read(0, &start, sizeof start) || memcmp(start.magic, ours.magic, sizeof ours.magic) != 0) return "is not a UCRAW clip.";
    if (start.version != ours.version) return "was made by a newer version of UltraCam.";
    std::vector<Place> places;
    contents.complete = readIndex(file, size, places);
    if (!contents.complete) walk(file, size, places);
    for (const Place &place : places) {
        if (place.is("FRAM")) contents.frames.push_back(place);
        if (place.is("WAVE")) contents.sound = place;
        if (place.is("GCSV")) contents.motion = place;
    }
    return contents.frames.empty() ? "has no complete frame." : nullptr;
}

/** A FRAM chunk in memory. */
struct Loaded {
    std::vector<uint8_t> chunk;
    Frame frame{};
    const uint8_t *header = nullptr, *picture = nullptr;
    size_t pictureBytes = 0;
};

/** False when the chunk is damaged or its numbers make no sense. */
template <class File> bool loadFrame(File &file, uint64_t at, Loaded &to) {
    Chunk head;
    Frame &f = to.frame;
    if (!load(file, at, head, to.chunk) || memcmp(head.type, "FRAM", 4) != 0 || head.bytes < sizeof f) return false;
    memcpy(&f, &to.chunk[sizeof head], sizeof f);
    const uint64_t before = sizeof f + aligned(f.headerBytes);
    if (f.width == 0 || f.width % 4 || f.height == 0 || uint64_t(f.width) * f.height > MOST_PIXELS || (f.bits != 10 && f.bits != 12 && f.bits != 14) ||
        (isApv(f) && (f.width % 16 || f.height % 2 || f.firstGreen > 1)) || f.headerBytes > f.pixelsAt || f.pixelsAt > MOST_HEADER || before > head.bytes) return false;
    to.header = &to.chunk[sizeof head + sizeof f];
    to.picture = &to.chunk[sizeof head + before];
    to.pictureBytes = size_t(head.bytes - before);
    return true;
}

inline bool sameKind(const Frame &a, const Frame &b) {
    return a.width == b.width && a.height == b.height && a.bits == b.bits && a.compression == b.compression && a.firstGreen == b.firstGreen;
}

/**
 * Loads a frame for its picture. When it has none of its own, that is in one of the frames before it; [at] tells where
 * each frame's chunk is. [header] gets the whole DNG header of the frame itself.
 */
template <class File, class At> bool loadPicture(File &file, size_t number, At &&at, Loaded &to, std::vector<uint8_t> &header) {
    if (!loadFrame(file, at(number), to)) return false;
    const Frame wanted = to.frame;
    header.assign(to.header, to.header + wanted.headerBytes);
    header.resize(wanted.pixelsAt);
    while (to.pictureBytes == 0) {
        if (number-- == 0 || !loadFrame(file, at(number), to) || !sameKind(to.frame, wanted)) return false;
    }
    return true;
}

/** Appends the pixels to [dng], which already has the header, the way a CinemaDNG file has them. [rows] calls what it is given with each row. */
template <class Rows> bool appendPixels(const Frame &f, std::vector<uint8_t> &dng, Rows &&rows) {
    const size_t start = dng.size(), rowBytes = size_t(f.width) * f.bits / 8;
    dng.resize(start + rowBytes * f.height);
    uint8_t *to = &dng[start];
    return rows([&](const uint16_t *row) {
        const auto *pixels = reinterpret_cast<const uint8_t *>(row);
        if (f.bits == 10) packWideRow<10>(pixels, to, f.width);
        else if (f.bits == 12) packWideRow<12>(pixels, to, f.width);
        else packWideRow<14>(pixels, to, f.width);
        to += rowBytes;
    });
}

/** Calls [row] with the pixels of every row of a picture that was compressed without loss. False when it is damaged or another kind. */
template <class Row> bool unpack(const Loaded &from, Row &&row) {
    const Frame &f = from.frame;
    if (f.compression == LOSSLESS) return unpackPicture(from.picture, from.pictureBytes, f.width, f.height, int(f.bits), row);
    if (f.compression != DENSE) return false;
    const std::unique_ptr<uint16_t[]> pixels(new uint16_t[size_t(f.width) * f.height]);
    if (!unpackDense(from.picture, from.pictureBytes, f, pixels.get())) return false;
    for (size_t y = 0; y < f.height; y++) row(&pixels[y * f.width]);
    return true;
}

/** The same for a picture that was compressed without loss. */
inline bool appendPixels(const Loaded &from, std::vector<uint8_t> &dng) {
    return appendPixels(from.frame, dng, [&](auto &&row) { return unpack(from, row); });
}

// endregion

}  // namespace ucraw
