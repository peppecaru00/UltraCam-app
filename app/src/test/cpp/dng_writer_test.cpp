// PC test for dng_writer.h, built and run by check_dng.py.
//   dng_writer_test                                                 checks both packing paths against the bit layout
//   dng_writer_test header.bin out.dng width fullHeight top height bits  writes one DNG from a synthetic frame
#include "dng_writer.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

// check_dng.py has the same formula.
static unsigned pixel(unsigned x, unsigned y, int bits) { return (x * 7 + y * 131 + x * y % 251) & ((1u << bits) - 1); }

static void putRaw10(uint8_t *row, unsigned x, unsigned value) {
    uint8_t *group = row + x / 4 * 5;
    const unsigned shift = x % 4 * 2;
    group[x % 4] = uint8_t(value >> 2);
    group[4] = uint8_t((group[4] & ~(3u << shift)) | (value & 3) << shift);
}

static unsigned getPacked(const uint8_t *row, unsigned x, unsigned bits = 10) {
    unsigned value = 0;
    for (unsigned bit = x * bits; bit < x * bits + bits; bit++) value = value << 1 | (row[bit / 8] >> (7 - bit % 8) & 1);
    return value;
}

static int checkPacking() {
    for (unsigned width = 4; width <= 256; width += 4) {
        const size_t bytes = width * 10 / 8;
        // Exact-size input and a guard after the output: the row end is where a vector loop goes wrong.
        std::vector<uint8_t> src(bytes), fast(bytes + 16, 0xA5), plain(bytes + 16, 0xA5);
        std::vector<unsigned> expected(width);
        for (unsigned x = 0; x < width; x++) putRaw10(src.data(), x, expected[x] = unsigned(rand()) & 1023);
        packRow(src.data(), fast.data(), bytes);
        packRowPortable(src.data(), plain.data(), bytes);
        for (unsigned x = 0; x < width; x++) {
            if (getPacked(plain.data(), x) != expected[x] || getPacked(fast.data(), x) != expected[x]) {
                printf("FAIL: width %u pixel %u\n", width, x);
                return 1;
            }
        }
        if (memcmp(fast.data(), plain.data(), bytes + 16) != 0) {
            printf("FAIL: width %u wrote past the row\n", width);
            return 1;
        }
    }
    for (unsigned bits = 12; bits <= 14; bits += 2) {
        std::vector<uint8_t> src(200), out(100 * bits / 8 + 16, 0xA5);
        std::vector<unsigned> expected(100);
        for (unsigned x = 0; x < 100; x++) {
            const auto value = uint16_t(expected[x] = unsigned(rand()) & ((1u << bits) - 1));
            memcpy(&src[x * 2], &value, 2);
        }
        if (bits == 12) packWideRow<12>(src.data(), out.data(), 100); else packWideRow<14>(src.data(), out.data(), 100);
        for (unsigned x = 0; x < 100; x++) if (getPacked(out.data(), x, bits) != expected[x]) return printf("FAIL: %u bits, pixel %u\n", bits, x), 1;
        for (size_t i = 100 * bits / 8; i < out.size(); i++) if (out[i] != 0xA5) return printf("FAIL: %u bits wrote past the row\n", bits), 1;
    }
#ifdef __ARM_NEON
    puts("packing: NEON code path (emulated intrinsics) and portable path agree with the bit layout");
#else
    puts("packing: portable path agrees with the bit layout");
#endif
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 1) return checkPacking();
    if (argc != 8) return 2;
    const unsigned width = unsigned(atoi(argv[3])), fullHeight = unsigned(atoi(argv[4]));
    const unsigned top = unsigned(atoi(argv[5])), height = unsigned(atoi(argv[6]));
    const int bits = atoi(argv[7]);
    const size_t rowBytes = width * unsigned(bits) / 8, stride = (bits == 10 ? rowBytes : width * 2) + 67;

    std::vector<uint8_t> frame(stride * fullHeight, 0xFF);  // bright padding would show up in the picture
    for (unsigned y = 0; y < fullHeight; y++)
        for (unsigned x = 0; x < width; x++) {
            const auto value = uint16_t(pixel(x, y, bits));
            if (bits == 10) putRaw10(&frame[y * stride], x, value); else memcpy(&frame[y * stride + x * 2], &value, 2);
        }

    FILE *f = fopen(argv[1], "rb");
    if (!f) return perror(argv[1]), 1;
    std::vector<uint8_t> out(1 << 16);
    const size_t headerBytes = fread(out.data(), 1, out.size(), f);
    fclose(f);
    out.resize(headerBytes + rowBytes * height);

    const int error = writeDng(argv[2], out.data(), headerBytes, &frame[top * stride], stride, width, height, bits);
    if (error) return printf("FAIL: %s: %s\n", argv[2], strerror(error)), 1;
    if (writeDng(argv[2], out.data(), headerBytes, &frame[top * stride], stride, width, height, bits) != EEXIST)
        return puts("FAIL: an existing frame was overwritten"), 1;
    return 0;
}
