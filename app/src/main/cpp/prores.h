#pragma once
// Packs what the graphics chip made of a picture into Apple ProRes (SMPTE RDD 36) and into ProRes RAW, which has no public
// description: this follows what FFmpeg's decoder reads. The graphics chip does the cosine transform, this the rest, on several cores.

#include <algorithm>
#include <atomic>
#include <bit>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

namespace prores {

/** Coefficients are rounded a little towards zero: with half of them being noise that saves bits which others need more. */
constexpr float ROUND = 0.42f;

constexpr uint8_t SCAN[64] = {
    0, 1, 8, 9, 2, 3, 10, 11, 16, 17, 24, 25, 18, 19, 26, 27, 4, 5, 12, 20, 13, 6, 7, 14, 21, 28, 29, 22, 15, 23, 30, 31,
    32, 33, 40, 48, 41, 34, 35, 42, 49, 56, 57, 50, 43, 36, 37, 44, 51, 58, 59, 52, 45, 38, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};
constexpr uint8_t RAW_SCAN[64] = {
    0, 8, 1, 9, 16, 24, 17, 25, 2, 10, 3, 11, 18, 26, 19, 27, 32, 40, 33, 34, 41, 48, 56, 49, 42, 35, 43, 50, 57, 58, 51, 59,
    4, 12, 5, 6, 13, 20, 28, 21, 14, 7, 15, 22, 29, 36, 44, 37, 30, 23, 31, 38, 45, 52, 60, 53, 46, 39, 47, 54, 61, 62, 55, 63};

constexpr uint8_t LT[64] = {
    4, 5, 6, 7, 9, 11, 13, 15, 5, 5, 7, 8, 11, 13, 15, 17, 6, 7, 9, 11, 13, 15, 15, 17, 7, 7, 9, 11, 13, 15, 17, 19,
    7, 9, 11, 13, 14, 16, 19, 23, 9, 11, 13, 14, 16, 19, 23, 29, 9, 11, 13, 15, 17, 21, 28, 35, 11, 13, 16, 17, 21, 28, 35, 41};
constexpr uint8_t STANDARD[64] = {
    4, 4, 5, 5, 6, 7, 7, 9, 4, 4, 5, 6, 7, 7, 9, 9, 5, 5, 6, 7, 7, 9, 9, 10, 5, 5, 6, 7, 7, 9, 9, 10,
    5, 6, 7, 7, 8, 9, 10, 12, 6, 7, 7, 8, 9, 10, 12, 15, 6, 7, 7, 9, 10, 11, 14, 17, 7, 7, 9, 10, 11, 14, 17, 21};
constexpr uint8_t HQ[64] = {
    4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 5,
    4, 4, 4, 4, 4, 4, 5, 5, 4, 4, 4, 4, 4, 5, 5, 6, 4, 4, 4, 4, 5, 5, 6, 7, 4, 4, 4, 4, 5, 6, 7, 7};

/** In the order the app has them. */
enum class Kind { LT, STANDARD, HQ, FULL, RAW };
constexpr const char *TAGS[] = {"apcs", "apcn", "apch", "ap4h", "aprn"};

/** Parts of a line of blocks that are packed by themselves: 8 macroblocks, and fewer at the end where they don't fit. For RAW up to 16. */
struct Part { int first, count; };
inline std::vector<Part> parts(int blocks, int most) {
    std::vector<Part> all;
    for (int x = 0; x < blocks; x += all.back().count) {
        while (most > blocks - x) most /= 2;
        all.push_back({x, most});
    }
    return all;
}

class Bits {
public:
    explicit Bits(uint8_t *to) : from(to), at(to) {}

    void put(uint64_t value, int count) {
        // At most 56 at once, so that they always fit beside the 7 that may be waiting.
        if (count > 56) { add(value >> 32, count - 32); value &= 0xffffffff; count = 32; }
        add(value, count);
    }

    /** The last byte is filled with zeros. Returns how many bytes there are. Up to 8 behind them were written over. */
    size_t end() const { return size_t(at - from) + (waiting > 0); }

private:
    void add(uint64_t value, int count) {
        held = held << count | value; waiting += count;
        // Always written, also what isn't a whole byte yet: a processor that has to guess whether there is something to write takes longer.
        const uint64_t word = __builtin_bswap64(held << (64 - waiting));
        memcpy(at, &word, 8);
        at += waiting >> 3; waiting &= 7;
    }

    uint8_t *from, *at;
    uint64_t held = 0;
    int waiting = 0;
};

struct Word { uint32_t bits; int count; };

/** Small values as so many zeros and [rice] bits, larger ones with as many zeros as they need. */
inline Word word(uint32_t value, int zeros, int exp, int rice) {
    const uint32_t limit = uint32_t(zeros + 1) << rice;
    if (value < limit) return {1u << rice | (value & ((1u << rice) - 1)), 1 + rice + int(value >> rice)};
    const uint32_t rest = value - limit + (1u << exp);
    const int length = std::bit_width(rest);
    return {rest, 2 * length - exp + zeros};
}

/** Words for the most common values, ready to use. */
template <int Books, int Values> struct Table {
    Word words[Books][Values];
    uint16_t books[Books];
    /** [Raw]: a book is three hexadecimal digits: zeros, exp and rice. Otherwise they are packed into a byte. */
    Table(const uint16_t (&given)[Books], bool raw) {
        for (int b = 0; b < Books; b++) {
            books[b] = raw ? given[b] : uint16_t((given[b] & 3) << 8 | (given[b] >> 2 & 7) << 4 | given[b] >> 5);
            for (uint32_t v = 0; v < Values; v++) words[b][v] = make(b, v);
        }
    }
    Word make(int book, uint32_t value) const { return word(value, books[book] >> 8, books[book] >> 4 & 15, books[book] & 15); }
    Word operator()(int book, uint32_t value) const { return value < Values ? words[book][value] : make(book, value); }
};

/** Runs [count] pieces of work on all threads, the caller's too. */
class Crew {
public:
    explicit Crew(int size) { for (int i = 1; i < size; i++) threads.emplace_back([this] { serve(); }); }
    ~Crew() {
        { std::lock_guard lock(mutex); over = true; }
        start.notify_all();
        for (auto &t : threads) t.join();
    }
    void run(int count, const std::function<void(int)> &piece) {
        { std::lock_guard lock(mutex); work = &piece; total = count; next = 0; busy = int(threads.size()); round++; }
        start.notify_all();
        help();
        std::unique_lock lock(mutex);
        done.wait(lock, [this] { return busy == 0; });
    }

private:
    void help() { for (int i; (i = next++) < total;) (*work)(i); }
    void serve() {
        for (int seen = 0;;) {
            std::unique_lock lock(mutex);
            start.wait(lock, [&] { return over || round != seen; });
            if (over) return;
            seen = round;
            lock.unlock();
            help();
            lock.lock();
            if (--busy == 0) done.notify_one();
        }
    }
    std::vector<std::thread> threads;
    std::mutex mutex;
    std::condition_variable start, done;
    const std::function<void(int)> *work = nullptr;
    std::atomic<int> next = 0;
    int total = 0, busy = 0, round = 0;
    bool over = false;
};

struct Colours { uint8_t primaries, transfer, matrix; };

/**
 * What a ProRes RAW picture says about itself. [matrix] is from balanced camera colours to CIE XYZ. The variance of a value x between 0 and 1
 * is [noise] * x + [floor].
 */
struct RawLook { float red, blue, matrix[9], gain; uint16_t kelvin; float noise = 1e-4f, floor = 1e-6f; };

struct Bytes { const uint8_t *data; size_t size; };

/**
 * One clip. Coefficients come as 16-bit numbers. For ProRes they are 8 times those of an orthonormal transform of values from -256 to 256,
 * for RAW an eighth of one of values from -32768 to 32767. They lie in the order they are packed in: part by part, for each its
 * components one after another, and in those the first coefficient of every block, then the second of every block and so on.
 */
class Encoder {
public:
    Encoder(int width, int height, Kind kind, int fps, Colours colours, size_t target, int threads)
        : width(width), height(height), kind(kind), fps(fps), colours(colours), target(target), crew(threads),
          across((width + 15) / 16), lines((height + 15) / 16), row(parts(across, kind == Kind::RAW ? 16 : 8)), found(size_t(lines)) {
        const uint8_t *weights = kind == Kind::LT ? LT : kind == Kind::STANDARD ? STANDARD : HQ;
        for (int i = 0; i < 64; i++) weight[i] = kind == Kind::RAW ? 1 : weights[SCAN[i]];
        for (Line &line : found) { line.bytes.resize(row.size() * MOST); line.sizes.resize(row.size()); }
    }

    /** Blocks of all components in a macroblock. */
    int blocks() const { return kind == Kind::FULL ? 12 : kind == Kind::RAW ? 4 : 8; }
    size_t coefficients() const { return size_t(across) * size_t(lines) * size_t(blocks()) * 64; }

    /** The complete picture in pieces, valid until the next call. */
    const std::vector<Bytes> &encode(const int16_t *coefficients, const RawLook &look = {}) {
        // By how much the size changes with the scale depends on the picture, so the first one of a clip takes a few attempts.
        given = look;
        for (int attempt = 0;; attempt++) {
            if (kind == Kind::RAW) {
                // The step has to fit into a byte, so with strong noise the weights take a part of it.
                int all = 1;
                while (roughest * scale > float(240 * all) && all < 64) all *= 2;
                std::fill(weight, weight + 64, uint8_t(all));
                roughest = 0;
            }
            crew.run(lines, [&](int y) { line(coefficients, y); });
            size_t size = 0;
            for (const Line &l : found) { size += l.size; roughest = std::max(roughest, l.roughest); }
            const float over = float(size) / float(target), used = scale;
            scale = std::clamp(scale * std::pow(over, kind == Kind::RAW ? 1.6f : 1.2f), least, kind == Kind::RAW ? 4.0f : 120.0f);
            const bool fits = over < (pictures ? 1.35f : 1.06f) && (pictures || over > 0.94f || used <= least);
            if (fits || attempt == (pictures ? 1 : 5) || scale == used) break;
        }
        pictures++;
        header(look);
        return all;
    }

private:
    /** More than a part ever needs: 6144 coefficients of at most 5 bytes. */
    static constexpr size_t MOST = 32768;

    struct Line { std::vector<uint8_t> bytes; std::vector<uint16_t> sizes; size_t size; float roughest; };

    void line(const int16_t *from, int y) {
        Line &to = found[size_t(y)];
        to.size = 0; to.roughest = 0;
        for (size_t i = 0; i < row.size(); i++) {
            const int16_t *part = from + (size_t(y) * size_t(across) + size_t(row[i].first)) * size_t(blocks()) * 64;
            // Between two whole numbers some parts get the one and some the other, evenly spread.
            const float spread = float(((uint32_t(y) * 7919 + uint32_t(i) * 2654435769u) >> 7) % 1024) / 1024;
            int q = int(scale + spread);
            if (kind == Kind::RAW) {
                const float rough = roughness(part, row[i].count);
                to.roughest = std::max(to.roughest, rough);
                // Older versions of FFmpeg halve it before they use it, so it is even.
                q = std::clamp(2 * int(scale * rough / float(2 * weight[0]) + spread), 2, 254);
            }
            uint8_t *at = to.bytes.data() + to.size;
            const size_t size = kind == Kind::RAW ? tile(part, row[i].count, q, at) : slice(part, row[i].count, q, at);
            to.sizes[i] = uint16_t(size);
            to.size += size;
        }
    }

    /**
     * How strong the sensor's own noise is in a RAW tile's coefficients. The curve makes it 16 times as large in the shadows and smaller
     * than it is in bright places, so with the same steps for all tiles the shadows would get most of the bits. Goes by the average,
     * but not further than twice the block with the least, or that would show steps.
     */
    float roughness(const int16_t *from, int count) const {
        float sum = 0, least = 1e9f;
        for (int c = 0; c < 4; c++) for (int b = 0; b < count; b++) {
            const int code = from[c * count * 64 + b] + 32768, part = code >> 13;
            const float wide = part ? float(256 << part) : 512, value = (part ? wide : 0) + wide * float(code & 8191) / 8192;
            const float steps = 1024 * 65279 / wide * std::sqrt(given.noise * std::max(value - 256, 0.0f) / 65279 + given.floor);
            sum += 1 / (steps * steps);
            least = std::min(least, steps);
        }
        return std::min(std::sqrt(float(4 * count) / sum), 2 * least);
    }

    /** Divides by the weights and [q], position by position. */
    void quantize(const int16_t *from, int blocks, int q, int16_t *to) const {
        for (int i = 0; i < 64; i++, from += blocks, to += blocks) {
            const uint32_t step = uint32_t(weight[i]) * uint32_t(q), factor = step == 1 ? 65536 : (65536 + step / 2) / step, half = uint32_t(65536 * (i ? ROUND : 0.5f));
            for (int b = 0; b < blocks; b++) {
                const int32_t v = from[b], sign = v >> 31;
                const int32_t level = int32_t((uint32_t((v ^ sign) - sign) * factor + half) >> 16);
                to[b] = int16_t((level ^ sign) - sign);
            }
        }
    }

    /** A bit for each of 64 values, set where it isn't zero. */
    static uint64_t filled(const int16_t *values) {
        typedef int16_t Eight __attribute__((vector_size(16)));
        typedef int8_t Bytes __attribute__((vector_size(8)));
        uint64_t all = 0;
        for (int i = 0; i < 8; i++) {
            Eight v;
            memcpy(&v, values + 8 * i, 16);
            const Bytes there = __builtin_convertvector(v != 0, Bytes); // all bits of a byte, or none
            uint64_t bytes;
            memcpy(&bytes, &there, 8);
            all |= ((bytes & 0x8040201008040201) * 0x0101010101010101 >> 56) << (8 * i);
        }
        return all;
    }

    size_t slice(const int16_t *from, int count, int q, uint8_t *to) const {
        const int luma = 4 * count, chroma = kind == Kind::FULL ? luma : 2 * count;
        uint8_t *at = to + 6;
        size_t sizes[3];
        for (int c = 0; c < 3; c++) {
            const int n = c ? chroma : luma;
            at += sizes[c] = plane(from, n, q, at);
            from += n * 64;
        }
        to[0] = 6 << 3; to[1] = uint8_t(q);
        for (int i = 0; i < 2; i++) { to[2 + 2 * i] = uint8_t(sizes[i] >> 8); to[3 + 2 * i] = uint8_t(sizes[i]); }
        return size_t(at - to);
    }

    static uint32_t fold(int32_t v) { return uint32_t(v) << 1 ^ uint32_t(v >> 31); }

    size_t plane(const int16_t *from, int blocks, int q, uint8_t *to) const {
        static const Table<7, 64> firsts({0x04, 0x28, 0x28, 0x4D, 0x4D, 0x70, 0x70}, false);
        static const Table<16, 64> runs({0x06, 0x06, 0x05, 0x05, 0x04, 0x29, 0x29, 0x29, 0x29, 0x28, 0x28, 0x28, 0x28, 0x28, 0x28, 0x4C}, false);
        static const Table<10, 64> levels({0x04, 0x0A, 0x05, 0x06, 0x04, 0x28, 0x28, 0x28, 0x28, 0x4C}, false);
        alignas(16) int16_t values[32 * 64];
        quantize(from, blocks, q, values);
        Bits bits(to);
        const auto put = [&](Word w) { bits.put(w.bits, w.count); };
        put(word(fold(values[0]), 0, 6, 5));
        int32_t sign = 0;
        uint32_t code = 5;
        for (int b = 1; b < blocks; b++) {
            const int32_t step = values[b] - values[b - 1];
            const uint32_t next = fold((step ^ sign) - sign);
            put(firsts(int(std::min(code, 6u)), next));
            code = next;
            sign = step >> 31;
        }
        int last = blocks - 1, run = 4, level = 2;
        // Without the first of every block, of which there are at most 32.
        uint64_t there = filled(values) & ~uint64_t(0) << blocks;
        for (int from = 0; from < blocks * 64; there = (from += 64) < blocks * 64 ? filled(values + from) : 0) for (; there; there &= there - 1) {
            const int i = from + std::countr_zero(there), zeros = i - last - 1;
            const int32_t v = values[i], size = std::abs(v);
            if ((zeros | size) < 64) { // nearly always, and then both words and the sign fit into one
                const Word a = runs.words[run][zeros], b = levels.words[level][size - 1];
                bits.put((uint64_t(a.bits) << b.count | b.bits) << 1 | uint64_t(v < 0), a.count + b.count + 1);
            } else { put(runs(run, uint32_t(zeros))); put(levels(level, uint32_t(size - 1))); bits.put(v < 0, 1); }
            run = std::min(zeros, 15); level = std::min(size, 9); last = i;
        }
        return bits.end();
    }

    size_t tile(const int16_t *from, int count, int q, uint8_t *to) const {
        uint8_t *at = to + 8;
        size_t sizes[4];
        for (int c = 0; c < 4; c++, from += count * 64) at += sizes[c] = bayer(from, count, q, at);
        to[0] = 8 << 3; to[1] = uint8_t(q);
        for (int i = 0; i < 3; i++) { to[2 + 2 * i] = uint8_t(sizes[i] >> 8); to[3 + 2 * i] = uint8_t(sizes[i]); }
        memset(at, 0, 8); // which FFmpeg leaves out when it counts
        return size_t(at + 8 - to);
    }

    /** One of the four colours of a tile. The first position that is coded after some zeros says how many follow without any between them. */
    size_t bayer(const int16_t *from, int blocks, int q, uint8_t *to) const {
        static const Table<13, 64> firsts({0x010, 0x021, 0x032, 0x033, 0x033, 0x033, 0x044, 0x044, 0x044, 0x044, 0x044, 0x044, 0x076}, true);
        static const Table<28, 64> runs({0x200, 0x100, 0x000, 0x000, 0x211, 0x211, 0x111, 0x111, 0x011, 0x011, 0x021, 0x021, 0x222, 0x022,
            0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x032, 0x032, 0x044}, true);
        static const Table<16, 64> counts({0x100, 0x111, 0x222, 0x222, 0x122, 0x122, 0x433, 0x433, 0x233, 0x233, 0x233, 0x233, 0x233, 0x233, 0x033, 0x042}, true);
        static const Table<10, 128> levels({0x000, 0x211, 0x111, 0x222, 0x122, 0x233, 0x133, 0x244, 0x355, 0x166}, true);
        static const std::vector<uint8_t> book = [] {
            std::vector<uint8_t> b(95, 8);
            const int ends[] = {1, 2, 4, 7, 10, 18, 20, 42, 94, 95};
            for (int i = 0, k = 0; i < 95; i++) { if (i >= ends[k]) k++; b[size_t(i)] = uint8_t(k); }
            return b;
        }();
        alignas(16) int16_t values[16 * 64];
        const int all = blocks * 64;
        quantize(from, blocks, q, values);
        Bits bits(to);
        const auto put = [&](Word w) { bits.put(w.bits, w.count); };
        put(word(fold(values[0]), 2, 11, 12));
        int32_t sign = 0;
        for (uint32_t b = 1, code = 0; b < uint32_t(blocks); b++) {
            const int32_t step = values[b] - values[b - 1], next = step >> 31;
            code = [&, m = uint32_t(std::abs(step)), before = code] {
                const uint32_t v = m ? 2 * m - uint32_t(next != sign) : 0;
                put(b == 1 ? word(v, 0, 6, 4) : firsts(int(std::min((before + 1) >> 1, 12u)), v));
                return v;
            }();
            sign = next;
        }
        int end = all;
        while (end > blocks && !values[end - 1]) end--;
        int size = -1, count = 15;
        const auto level = [&](int v) {
            const uint32_t s = uint32_t(std::abs(v)) - 1;
            const Word w = size < 0 ? word(s, 0, 3, 1) : levels(book[size_t(size)], s);
            bits.put(uint64_t(w.bits) << 1 | uint64_t(v < 0), w.count + 1);
            size = int(std::min(s, 94u));
        };
        for (int i = blocks, run = 2; i < end;) {
            int full = i;
            while (full < end && values[full]) full++;
            put(counts(count, uint32_t(full - i)));
            while (i < full) level(values[i++]);
            if (i >= end) break;
            while (!values[full]) full++;
            const int zeros = full - i - 1;
            put(runs(run, uint32_t(zeros)));
            run = std::min(zeros, 27);
            level(values[full]);
            count = std::min(size, 14);
            i = full + 1;
        }
        return bits.end();
    }

    void header(const RawLook &look) {
        head.clear();
        const auto put = [&](uint64_t v, int bytes) { while (bytes--) head.push_back(uint8_t(v >> 8 * bytes)); };
        const auto text = [&](const char *t) { head.insert(head.end(), t, t + 4); };
        const auto real = [&](float v) { put(std::bit_cast<uint32_t>(v), 4); };
        const size_t count = row.size() * size_t(lines);
        size_t data = 2 * count;
        for (const Line &l : found) data += l.size;
        if (kind == Kind::RAW) {
            const bool weighted = weight[0] != 1;
            const uint64_t length = weighted ? 72 + 64 : 72;
            put(8 + length + data, 4); text("prrf");
            put(length, 2); put(0, 1); put(1, 1); text("UCam");
            put(uint64_t(width), 2); put(uint64_t(height), 2); put(0, 4); // nothing cropped
            put(0, 2); put(65535 - 256, 2); // RGGB, and white is all a value can be
            real(look.red); real(look.blue);
            for (const float v : look.matrix) real(v);
            real(look.gain); put(look.kelvin, 2);
            put(4 << 1 | weighted, 2); // tiles of up to 16 blocks, and the usual curve
            if (weighted) head.insert(head.end(), weight, weight + 64);
        } else {
            const int rate = fps == 24 ? 2 : fps == 25 ? 3 : fps == 30 ? 5 : fps == 50 ? 6 : fps == 60 ? 8 : fps == 120 ? 11 : 0;
            const uint8_t *weights = kind == Kind::LT ? LT : kind == Kind::STANDARD ? STANDARD : HQ;
            put(8 + 148 + 8 + data, 4); text("icpf");
            put(148, 2); put(kind == Kind::FULL, 2); text("UCam");
            put(uint64_t(width), 2); put(uint64_t(height), 2);
            put(kind == Kind::FULL ? 0xC0 : 0x80, 1); put(uint64_t(rate), 1);
            put(colours.primaries, 1); put(colours.transfer, 1); put(colours.matrix, 1);
            put(0, 2); put(3, 1); // no transparency, weights for brightness and colour
            for (int i = 0; i < 2; i++) head.insert(head.end(), weights, weights + 64);
            put(8 << 3, 1); put(8 + data, 4); put(count, 2); put(3 << 4, 1);
        }
        for (const Line &l : found) for (const uint16_t s : l.sizes) put(s, 2);
        all.clear();
        all.push_back({head.data(), head.size()});
        for (const Line &l : found) all.push_back({l.bytes.data(), l.size});
    }

    const int width, height;
    const Kind kind;
    const int fps;
    const Colours colours;
    /** Bytes of a picture. */
    const size_t target;
    Crew crew;
    const int across, lines;
    const std::vector<Part> row;
    std::vector<Line> found;
    std::vector<uint8_t> head;
    std::vector<Bytes> all;
    uint8_t weight[64];
    /** For RAW in parts of the noise. */
    const float least = kind == Kind::RAW ? 0.02f : 1;
    float scale = kind == Kind::RAW ? 0.7f : 2;
    /** For RAW: the picture's, and the most [roughness] of the picture before. */
    RawLook given{};
    float roughest = 0;
    int pictures = 0;
};

}
