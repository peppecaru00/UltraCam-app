// Writes a movie with prores.h and movie.h from plain pictures, on the PC run by check_prores.py.
//   prores_test kind width height fps rotation pictures.raw sound.raw out.mov bytesPerPicture
// Pictures are 16-bit: brightness and half the colours (Cb, Cr) for kinds 0 to 2, all of them for 3, and one RGGB plane for 4.
// The transform here is the plain formula, to judge the graphics chip's by.
#include "movie.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <string>

using namespace prores;

namespace {

double cosines[8][8];

/** Of [get](x, y), in the order of [scan], every [step]th of [to]. */
template <class F> void transform(F get, double scale, const uint8_t *scan, int step, int16_t *to) {
    double half[8][8];
    for (int y = 0; y < 8; y++) for (int u = 0; u < 8; u++) { half[y][u] = 0; for (int x = 0; x < 8; x++) half[y][u] += get(x, y) * cosines[u][x]; }
    double all[64];
    for (int v = 0; v < 8; v++) for (int u = 0; u < 8; u++) { double sum = 0; for (int y = 0; y < 8; y++) sum += half[y][u] * cosines[v][y]; all[v * 8 + u] = sum; }
    for (int i = 0; i < 64; i++) to[i * step] = int16_t(std::lround(std::clamp(all[scan[i]] * scale, -32768.0, 32767.0)));
}

/** The opposite of the curve FFmpeg undoes. */
double bent(double v) {
    const double points[9] = {0, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
    int i = 0;
    while (i < 7 && v >= points[i + 1]) i++;
    return 8192 * (i + (v - points[i]) / (points[i + 1] - points[i]));
}

std::vector<uint16_t> read(const char *name) {
    std::vector<uint16_t> all;
    if (FILE *f = fopen(name, "rb")) { fseek(f, 0, SEEK_END); all.resize(size_t(ftell(f)) / 2); rewind(f); if (fread(all.data(), 2, all.size(), f) != all.size()) all.clear(); fclose(f); }
    return all;
}

}

int main(int, char **a) {
    for (int u = 0; u < 8; u++) for (int x = 0; x < 8; x++) cosines[u][x] = (u ? 0.5 : std::sqrt(0.125)) * std::cos((2 * x + 1) * u * 3.14159265358979323846 / 16);
    const Kind kind = Kind(atoi(a[1]));
    const int width = atoi(a[2]), height = atoi(a[3]), fps = atoi(a[4]), across = (width + 15) / 16, lines = (height + 15) / 16;
    const auto pictures = read(a[6]), sound = read(a[7]);
    const Colours colours = {9, 2, 9};
    Encoder encoder(width, height, kind, fps, colours, size_t(atoll(a[9])), getenv("THREADS") ? atoi(getenv("THREADS")) : 8);
#ifdef _WIN32
    const int file = _open(a[8], _O_RDWR | _O_CREAT | _O_TRUNC | _O_BINARY, 0666);
#else
    const int file = open(a[8], O_RDWR | O_CREAT | O_TRUNC, 0666);
#endif
    movie::Writer writer(file);
    const bool raw = kind == Kind::RAW, full = kind == Kind::FULL;
    const size_t one = size_t(width) * size_t(height) * (raw ? 1 : full ? 3 : 2);
    const auto row = parts(across, raw ? 16 : 8);
    std::vector<int16_t> values(encoder.coefficients());
    double spent = 0; int count = 0;
    for (size_t from = 0; from + one <= pictures.size(); from += one) {
        const uint16_t *luma = pictures.data() + from, *cb = luma + width * height, *cr = cb + width * height / (full ? 1 : 2);
        const int half = full ? width : width / 2;
        for (int y = 0; y < lines; y++) for (const Part p : row) {
            int16_t *to = values.data() + (size_t(y) * size_t(across) + size_t(p.first)) * size_t(encoder.blocks()) * 64;
            if (raw) {
                const int place[4][2] = {{0, 1}, {1, 0}, {1, 1}, {0, 0}}; // x and y of the colours in the order they are packed
                for (int c = 0; c < 4; c++, to += p.count * 64) for (int b = 0; b < p.count; b++) transform([&](int i, int j) {
                    const int x = std::min((p.first + b) * 16 + i * 2, width - 2) + place[c][0], line = std::min(y * 16 + j * 2, height - 2) + place[c][1];
                    return bent(luma[line * width + x]) - 32768;
                }, 0.125, RAW_SCAN, p.count, to + b);
                continue;
            }
            for (int c = 0; c < 3; c++) {
                const uint16_t *plane = c == 0 ? luma : c == 1 ? cb : cr;
                const int w = c ? half : width, wide = c && !full ? 1 : 2, n = p.count * wide * 2;
                for (int b = 0; b < n; b++) {
                    const int m = b / (2 * wide), k = b % (2 * wide);
                    // Two blocks above two others, but the full colours go down first.
                    const int right = wide == 1 ? 0 : c ? k / 2 : k % 2, down = wide == 1 ? k : c ? k % 2 : k / 2;
                    transform([&](int i, int j) {
                        return plane[std::min(y * 16 + down * 8 + j, height - 1) * w + std::min((p.first + m) * 8 * wide + right * 8 + i, w - 1)] / 128.0 - 256;
                    }, 8, SCAN, n, to + b);
                }
                to += n * 64;
            }
        }
        // LOOK: gains for red and blue, 9 numbers of the matrix, brightness, temperature, and the noise's two numbers.
        float v[15] = {2, 1.5f, 1, 0, 0, 0, 1, 0, 0, 0, 1, 1, 5600, 1e-4f, 1e-6f};
        if (const char *text = getenv("LOOK")) for (float &one : v) { char *end; one = strtof(text, &end); text = end; }
        prores::RawLook look = {v[0], v[1], {}, v[11], uint16_t(v[12]), v[13], v[14]};
        std::copy(v + 2, v + 11, look.matrix);
        // REPEAT is for measuring: more often than once, so that finding the first scale doesn't count.
        const int repeat = getenv("REPEAT") ? atoi(getenv("REPEAT")) : 0;
        encoder.encode(values.data(), look);
        const auto start = std::chrono::steady_clock::now();
        for (int i = 0; i < repeat; i++) encoder.encode(values.data(), look);
        if (repeat) spent += std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count() / repeat;
        const auto &pieces = encoder.encode(values.data(), look);
        writer.picture(pieces, count++ == 2 ? 2 : 1); // as if one were lost
    }
    writer.sound(reinterpret_cast<const uint8_t *>(sound.data()), sound.size() * 2);
    const bool good = writer.finish({width, height, fps, atoi(a[5]), TAGS[int(kind)], "Apple ProRes", full ? 32 : 24, colours});
    printf("%d pictures, %.1f ms each to pack again%s\n", count, spent * 1000 / count, good ? "" : ", NOT SAVED");
    return !good;
}
