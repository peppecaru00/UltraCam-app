#pragma once
// Shows the ProRes and ProRes RAW movies that movie.h writes, because Android can't. Large ones come out at half their size.
// shortcut: only reads what prores.h packs, so no interlaced pictures and no transparency. Add them to play movies from elsewhere.
// shortcut: RAW in open gate only gets to about 25 pictures a second on the CPH2841. If that isn't enough, use Blocks<4> for RAW too while it plays.

#include "prores.h"

#include <array>
#include <memory>

#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif

namespace prores {

/** Not for several threads at once, except for [frameAt]. */
class Player {
public:
    /** From light to the values of a log curve, for RAW: 32 for each doubling of the light + 1/16, from 1/64 to 32. */
    static constexpr int CURVE = 11 * 32 + 1;

    /** [across] and [down] are the size of what [draw] makes, upright. The others are as in the file. */
    struct Facts { int width, height, rotation, fps, kind, frames, milliseconds, across, down; bool wide, sound; };
    Facts facts{};

    Player(int file, int threads, const float *curve) : file(file), curve(curve, curve + CURVE), crew(threads) {}

    /** False when it isn't one of ours. */
    bool open() {
        std::vector<uint8_t> moov;
        for (uint64_t at = 0;;) {
            const auto head = bytes(at, 16);
            if (head.size() < 16) return false;
            const uint64_t size = be(&head[0], 4) == 1 ? uint64_t(be(&head[8], 4)) << 32 | be(&head[12], 4) : be(&head[0], 4);
            if (size < 8) return false;
            if (!memcmp(&head[4], "moov", 4)) { if (size > (64u << 20)) return false; moov = bytes(at + 8, size - 8); break; }
            at += size;
        }
        const Span all = {moov.data(), moov.size()}, track = inside(all, "trak"), media = inside(track, "mdia"), table = inside(inside(media, "minf"), "stbl");
        const Span head = inside(track, "tkhd"), clock = inside(media, "mdhd"), about = inside(table, "stsd"), steps = inside(table, "stts"), lengths = inside(table, "stsz"), from = inside(table, "co64");
        if (head.size < 76 || clock.size < 20 || about.size < 94 || steps.size < 8 || lengths.size < 12 || from.size < 8) return false;
        while (facts.kind < 5 && memcmp(about.at + 12, TAGS[facts.kind], 4)) facts.kind++;
        rate = be(clock.at + 12, 4);
        const size_t count = be(lengths.at + 8, 4), rows = be(steps.at + 4, 4);
        if (facts.kind == 5 || rate < 1000 || !count || be(from.at + 4, 4) != count || lengths.size < 12 + 4 * count || from.size < 8 + 8 * count || steps.size < 8 + 8 * rows) return false;
        uint64_t time = 0;
        for (size_t i = 0; i < rows; i++) for (uint32_t n = be(steps.at + 8 + 8 * i, 4); n && starts.size() < count; n--) { starts.push_back(time); time += be(steps.at + 12 + 8 * i, 4); }
        if (starts.size() < count) return false;
        for (size_t i = 0; i < count; i++) places.push_back({uint64_t(be(from.at + 8 + 8 * i, 4)) << 32 | be(from.at + 12 + 8 * i, 4), be(lengths.at + 12 + 4 * i, 4)});
        const int cosine = int(be(head.at + 40, 4)) >> 16, sine = int(be(head.at + 44, 4)) >> 16;
        facts.rotation = cosine > 0 ? 0 : cosine < 0 ? 180 : sine > 0 ? 90 : 270;
        facts.width = int(be(about.at + 40, 2)); facts.height = int(be(about.at + 42, 2));
        if (facts.width < 16 || facts.height < 16 || facts.width > 8192 || facts.height > 8192) return false;
        facts.fps = int(rate / 1000); facts.frames = int(count); facts.milliseconds = int(time * 1000 / rate);
        const Span colours = inside({about.at + 94, about.size - 94}, "colr");
        facts.wide = colours.size >= 6 && be(colours.at + 4, 2) == 9;
        const Span heard = inside(all, "trak", 1), samples = inside(inside(inside(heard, "mdia"), "minf"), "stbl"), pieces = inside(samples, "co64"), counts = inside(samples, "stsz");
        facts.sound = heard.size;
        if (pieces.size >= 16 && counts.size >= 12) sound = {uint64_t(be(pieces.at + 8, 4)) << 32 | be(pieces.at + 12, 4), be(counts.at + 8, 4)};
        half = facts.kind == 4 || facts.width > 2048;
        const int w = half ? facts.width / 2 : facts.width, h = half ? facts.height / 2 : facts.height;
        facts.across = facts.rotation % 180 ? h : w; facts.down = facts.rotation % 180 ? w : h;
        return true;
    }

    int frameAt(int64_t milliseconds) const {
        const auto next = std::upper_bound(starts.begin(), starts.end(), uint64_t(std::max<int64_t>(milliseconds, 0)) * rate / 1000);
        return int(next - starts.begin()) - 1;
    }

    /** When a picture is shown, in microseconds. */
    int64_t timeOf(int frame) const { return int64_t(starts[size_t(std::clamp(frame, 0, facts.frames - 1))] * 1000000 / rate); }

    /** Where the first sample of the sound is in the file, or 0, and how many there are. They follow each other without gaps, 16 bits each for left and right. */
    std::pair<uint64_t, uint32_t> sound{};

    /**
     * Fills [to] with the values of the file in all their size and not turned: 10 bits at the top of 16, first the brightness and then blue and red in turn, for every second pixel.
     * Not for RAW. False when the picture is damaged.
     */
    bool values(int frame, uint16_t *to) {
        if (facts.kind == 4 || !load(frame)) return false;
        codes = to;
        const bool good = video<8>();
        codes = nullptr;
        return good;
    }

    /** Fills [to] with RGBA of 8 bits each. [stride] is in bytes. RAW gets the log curve and the colours of BT.2020. False when the picture is damaged. */
    bool draw(int frame, uint8_t *to, size_t stride) {
        if (!load(frame)) return false;
        const long w = facts.rotation % 180 ? facts.down : facts.across, h = facts.rotation % 180 ? facts.across : facts.down, row = long(stride);
        switch (facts.rotation) {
            case 0: out = {to, 4, row, w, h}; break;
            case 90: out = {to + (h - 1) * 4, row, -4, w, h}; break;
            case 180: out = {to + (h - 1) * row + (w - 1) * 4, -4, -row, w, h}; break;
            default: out = {to + (w - 1) * row, -row, 4, w, h};
        }
        return facts.kind == 4 ? sensor() : half ? video<4>() : video<8>();
    }

private:
    /** False when there is no such [picture] in the file. */
    bool load(int frame) {
        if (frame < 0 || frame >= facts.frames) return false;
        const auto [at, size] = places[size_t(frame)];
        if (size < 300 || size > (64u << 20)) return false;
        bytes(at, size, picture);
        return picture.size() >= size && int(be(&picture[16], 2)) == facts.width && int(be(&picture[18], 2)) == facts.height;
    }

    static uint32_t be(const uint8_t *p, int n) { uint32_t v = 0; while (n--) v = v << 8 | *p++; return v; }
    static float real(const uint8_t *p) { return std::bit_cast<float>(be(p, 4)); }

    struct Span { const uint8_t *at = nullptr; size_t size = 0; };
    /** What the box called [name] holds, the first one of those in [in] or the one after [skip] others. */
    static Span inside(Span in, const char *name, int skip = 0) {
        while (in.size >= 8) {
            const size_t size = be(in.at, 4);
            if (size < 8 || size > in.size) break;
            if (!memcmp(in.at + 4, name, 4) && !skip--) return {in.at + 8, size - 8};
            in.at += size; in.size -= size;
        }
        return {};
    }

    void bytes(uint64_t at, size_t size, std::vector<uint8_t> &all) const {
        all.resize(size);
        size_t have = 0;
#ifdef _WIN32
        if (_lseeki64(file, int64_t(at), SEEK_SET) >= 0) for (int n; have < size && (n = ::read(file, all.data() + have, unsigned(size - have))) > 0;) have += size_t(n);
#else
        for (ssize_t n; have < size && (n = pread(file, all.data() + have, size - have, off_t(at + have))) > 0;) have += size_t(n);
#endif
        all.resize(have);
    }
    std::vector<uint8_t> bytes(uint64_t at, size_t size) const { std::vector<uint8_t> all; bytes(at, size, all); return all; }

    class Bits;
    static constexpr int QUICK = 10;
    /** How numbers are written. Most are short, so their first bits look them up, which is several times as fast as working them out. */
    struct Book {
        int zeros, exp, rice; bool sign;
        struct { int16_t value; uint8_t length; } quick[1 << QUICK];
        Book(int zeros, int exp, int rice, bool sign) : zeros(zeros), exp(exp), rice(rice), sign(sign) {
            for (int i = 0; i < 1 << QUICK; i++) {
                const uint8_t text[8] = {uint8_t(i >> (QUICK - 8)), uint8_t(i << (16 - QUICK))};
                Bits bits(text, 8);
                const int value = slow(bits);
                quick[i] = {int16_t(value), uint8_t(bits.place() <= QUICK ? bits.place() : 0)};
            }
        }
        int slow(Bits &bits) const {
            bool negative = false;
            const int v = int(bits.value(zeros, exp, rice, sign ? &negative : nullptr));
            return !sign ? v : negative ? -v - 1 : v + 1;
        }
    };
    /** Which book follows after which number. */
    template <size_t N> class Shelf {
    public:
        /** [codes] say how, in the way of ProRes when [packed], otherwise in that of ProRes RAW. */
        Shelf(const std::array<int, N> &codes, bool packed, bool sign) {
            for (size_t i = 0; i < N; i++) {
                size_t same = 0;
                while (codes[same] != codes[i]) same++;
                const int c = codes[i];
                if (same == i) books.push_back(packed ? std::make_unique<Book>(c & 3, c >> 2 & 7, c >> 5, sign) : std::make_unique<Book>(c >> 8, c >> 4 & 15, c & 15, sign));
                after[i] = same == i ? books.back().get() : after[same];
            }
        }
        const Book &operator[](int number) const { return *after[std::min(size_t(number), N - 1)]; }
    private:
        std::vector<std::unique_ptr<Book>> books;
        std::array<const Book *, N> after{};
    };

    /** Behind the end there are only zeros. */
    class Bits {
    public:
        Bits(const uint8_t *from, size_t size) : from(from), size(size * 8) {}
        size_t left() const { return at < size ? size - at : 0; }
        uint32_t get(int count) { const uint32_t v = count ? uint32_t(window() >> (64 - count)) : 0; at += size_t(count); return v; }
        /** The opposite of [word]. [negative] gets the bit behind it, which looking up both at once makes much faster. */
        uint32_t value(int zeros, int exp, int rice, bool *negative = nullptr) {
            uint64_t w = window();
            const int n = std::countl_zero(w);
            if (n > 24) { at = size; return 0; }
            const bool brief = n <= zeros;
            const int skip = brief ? n + 1 : n, count = brief ? rice : std::clamp(n + exp - zeros, 0, 31);
            w <<= skip;
            const uint32_t v = count ? uint32_t(w >> (64 - count)) : 0;
            at += size_t(skip + count + (negative != nullptr));
            if (negative) *negative = w << count >> 63;
            return brief ? uint32_t(n) << rice | v : v - (1u << exp) + (uint32_t(zeros + 1) << rice);
        }
        /** The next one of [book]: with a sign it is at least 1, without one at least 0. */
        int get(const Book &book) {
            const auto quick = book.quick[window() >> (64 - QUICK)];
            if (quick.length) { at += quick.length; return quick.value; }
            return book.slow(*this);
        }
        size_t place() const { return at; }
    private:
        /** The next 56 bits or more. */
        uint64_t window() const {
            uint64_t v = 0;
            if (at / 8 + 8 <= size / 8) memcpy(&v, from + at / 8, 8);
            else for (size_t i = at / 8; i < size / 8; i++) v |= uint64_t(from[i]) << 8 * (i - at / 8);
            return __builtin_bswap64(v) << at % 8;
        }
        const uint8_t *from; size_t size, at = 0;
    };

    /** The lowest N x N coefficients of every block, which make a block of N x N pixels. */
    template <int N> struct Blocks {
        /** All that are used come before this place in the order of both scans. */
        static constexpr int USED = N * N;
        float low[32 * 64] = {};
        /** [count] is a power of two, [shift] which one. */
        const uint8_t *scan; const int count, shift; float weights[64];
        Blocks(const uint8_t *scan, const uint8_t *weight, int count, float scale) : scan(scan), count(count), shift(std::countr_zero(unsigned(count))) {
            for (int i = 0; i < 64; i++) weights[i] = float(weight ? weight[i] : 1) * scale;
        }
        void set(int i, int level) {
            const int place = scan[i >> shift];
            low[(i & (count - 1)) * 64 + place] = float(level) * weights[place];
        }
        /** N x N values with [stride] to [to]. */
        void values(int block, float *to, int stride) const {
            const float *f = &low[block * 64];
            const Waves<N> &waves = WAVES<N>;
            Row<N> half[N];
            for (int v = 0; v < N; v++) {
                Row<N> sum = {};
                for (int u = 0; u < N; u++) sum += f[v * 8 + u] * waves.of[u];
                half[v] = sum * (float(N) / 8);
            }
            for (int y = 0; y < N; y++) {
                Row<N> sum = {};
                for (int v = 0; v < N; v++) sum += half[v] * waves.of[v][y];
                memcpy(to + y * stride, &sum, sizeof sum);
            }
        }
    };
    typedef float Four __attribute__((vector_size(16)));
    typedef float Eight __attribute__((vector_size(32)));
    /** N numbers that the processor handles at once, which is several times as fast here. */
    template <int N> using Row = std::conditional_t<N == 8, Eight, Four>;
    template <int N> struct Waves {
        Row<N> of[N];
        Waves() { for (int u = 0; u < N; u++) for (int x = 0; x < N; x++) of[u][x] = float((u ? std::sqrt(2.0 / N) : std::sqrt(1.0 / N)) * std::cos((2 * x + 1) * u * 3.14159265358979 / (2 * N))); }
    };
    template <int N> static inline const Waves<N> WAVES;

    static int unfold(uint32_t v) { return int(v >> 1) ^ -int(v & 1); }

    template <int N> static void plane(Bits bits, Blocks<N> &to) {
        static const Shelf<7> FIRSTS({0x04, 0x28, 0x28, 0x4D, 0x4D, 0x70, 0x70}, true, false);
        static const Shelf<16> RUNS({0x06, 0x06, 0x05, 0x05, 0x04, 0x29, 0x29, 0x29, 0x29, 0x28, 0x28, 0x28, 0x28, 0x28, 0x28, 0x4C}, true, false);
        static const Shelf<10> LEVELS({0x04, 0x0A, 0x05, 0x06, 0x04, 0x28, 0x28, 0x28, 0x28, 0x4C}, true, true);
        int value = unfold(bits.value(0, 6, 5)), sign = 0, code = 5;
        to.set(0, value);
        for (int b = 1; b < to.count; b++) {
            code = bits.get(FIRSTS[code]);
            if (code) sign ^= -(code & 1); else sign = 0;
            value += (((code + 1) >> 1) ^ sign) - sign;
            to.set(b, value);
        }
        const int all = to.count * to.USED;
        int run = 4, level = 2;
        for (int i = to.count - 1; bits.left();) {
            run = bits.get(RUNS[run]);
            if (run >= all || (i += run + 1) >= all || !bits.left()) break;
            level = bits.get(LEVELS[std::abs(level)]);
            to.set(i, level);
        }
    }

    /** Where the pictures go: a pixel to the right or down in the file is so many bytes away. */
    struct Out { uint8_t *to; long right, below, width, height; } out{};

    void put(int x, int y, int count, const float *r, const float *g, const float *b) const {
        if (y >= out.height) return;
        uint32_t line[256];
        const auto whole = [](float v) { return uint32_t(int(std::min(std::max(v, 0.0f), 1.0f) * 255 + 0.5f)); };
        for (int i = 0; i < count; i++) line[i] = whole(r[i]) | whole(g[i]) << 8 | whole(b[i]) << 16 | 0xff000000;
        uint8_t *to = out.to + x * out.right + y * out.below;
        for (int i = 0; i < count && x + i < out.width; i++, to += out.right) memcpy(to, &line[i], 4);
    }

    /** Calls [draw] with every part, its line and its bytes, on all threads. */
    template <class F> bool slices(const std::vector<Part> &row, int lines, size_t table, size_t least, F draw) {
        const size_t count = row.size() * size_t(lines);
        if (picture.size() < table + 2 * count) return false;
        std::vector<size_t> from(count + 1, table + 2 * count);
        for (size_t i = 0; i < count; i++) {
            const size_t size = be(&picture[table + 2 * i], 2);
            if (size < least) return false;
            from[i + 1] = from[i] + size;
        }
        if (from[count] > picture.size()) return false;
        crew.run(lines, [&](int y) { for (size_t i = 0; i < row.size(); i++) { const size_t n = size_t(y) * row.size() + i; draw(row[i], y, &picture[from[n]], from[n + 1] - from[n]); } });
        return true;
    }

    template <int N> bool video() {
        const uint8_t *p = picture.data();
        const bool full = facts.kind == 3;
        // A header of 148 bytes, no fields, no transparency, parts of up to 8 macroblocks.
        if (memcmp(p + 4, "icpf", 4) || be(p + 8, 2) != 148 || (p[20] & 0x4c) != (full ? 0x40 : 0) || p[25] & 15 || p[163] != 0x30) return false;
        const float red = facts.wide ? 0.2627f : 0.2126f, blue = facts.wide ? 0.0593f : 0.0722f;
        return slices(parts((facts.width + 15) / 16, 8), (facts.height + 15) / 16, 164, 6, [&](Part part, int y, const uint8_t *slice, size_t size) {
            const size_t a = be(slice + 2, 2), b = be(slice + 4, 2);
            if (6 + a + b > size) return;
            const size_t starts[4] = {6, 6 + a, 6 + a + b, size};
            constexpr int WIDE = 16 * N;
            float planes[3][2 * N * WIDE];
            for (int c = 0; c < 3; c++) {
                const bool narrow = c && !full;
                const int each = narrow ? 2 : 4;
                Blocks<N> blocks(SCAN, p + (c ? 92 : 28), part.count * each, float(slice[1]) / 8);
                plane(Bits(slice + starts[c], starts[c + 1] - starts[c]), blocks);
                for (int i = 0; i < blocks.count; i++) {
                    const int k = i % each, right = narrow ? 0 : c ? k / 2 : k % 2, down = narrow ? k : c ? k % 2 : k / 2;
                    float *to = &planes[c][down * N * WIDE + i / each * (narrow ? N : 2 * N) + right * N];
                    blocks.values(i, to, WIDE);
                }
            }
            const int across = part.count * 2 * N;
            if (codes) {
                const auto whole = [](float v) { return uint16_t(std::min(std::max(v, 0.0f), 1023.98f) * 64 + 0.5f); };
                for (int v = 0, row = y * 2 * N; v < 2 * N && row < facts.height; v++, row++) {
                    const float *l = &planes[0][v * WIDE];
                    uint16_t *light = codes + size_t(row) * size_t(facts.width) + part.first * 2 * N, *tint = light + size_t(facts.width) * size_t(facts.height);
                    const int most = std::min(across, facts.width - part.first * 2 * N);
                    for (int x = 0; x < most; x++) light[x] = whole((l[x] + 256) * 2);
                    for (int x = 0; x + 1 < most; x += 2) for (int c = 1; c < 3; c++) {
                        const float *t = &planes[c][v * WIDE];
                        // Of all the colours there are, the mean around the one that stays.
                        tint[x + c - 1] = whole(512 + 2 * (full ? (t[std::max(x - 1, 0)] + 2 * t[x] + t[x + 1]) / 4 : t[x / 2]));
                    }
                }
                return;
            }
            for (int v = 0; v < 2 * N; v++) {
                // Of the colours there is one for two pixels, at the left one.
                if (!full) for (int c = 1; c < 3; c++) {
                    float *line = &planes[c][v * WIDE];
                    for (int k = across / 2; k--;) { line[2 * k + 1] = (line[k] + (2 * k + 2 < across ? line[2 * k + 2] : line[k])) / 2; line[2 * k] = line[k]; }
                }
                const float *l = &planes[0][v * WIDE], *cb = &planes[1][v * WIDE], *cr = &planes[2][v * WIDE];
                float r[WIDE], g[WIDE], bl[WIDE];
                for (int x = 0; x < across; x++) {
                    const float light = ((l[x] + 256) * 2 - 64) / 876;
                    r[x] = light + 2 * (1 - red) * cr[x] * 2 / 896; bl[x] = light + 2 * (1 - blue) * cb[x] * 2 / 896;
                    g[x] = (light - red * r[x] - blue * bl[x]) / (1 - red - blue);
                }
                put(part.first * 2 * N, y * 2 * N + v, across, r, g, bl);
            }
        });
    }

    static void bayer(Bits bits, Blocks<8> &to) {
        static const Shelf<13> FIRSTS({0x010, 0x021, 0x032, 0x033, 0x033, 0x033, 0x044, 0x044, 0x044, 0x044, 0x044, 0x044, 0x076}, false, false);
        static const Shelf<28> RUNS({0x200, 0x100, 0x000, 0x000, 0x211, 0x211, 0x111, 0x111, 0x011, 0x011, 0x021, 0x021, 0x222, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x022, 0x032, 0x032, 0x044}, false, false);
        // By the value before it. The last one, which no value leads to, is for the start.
        static const Shelf<17> COUNTS({0, 0x100, 0x111, 0x222, 0x222, 0x122, 0x122, 0x433, 0x433, 0x233, 0x233, 0x233, 0x233, 0x233, 0x233, 0x033, 0x042}, false, false);
        static const Shelf<96> LEVELS([] {
            constexpr int BOOKS[10] = {0x031, 0x000, 0x211, 0x111, 0x222, 0x122, 0x233, 0x133, 0x244, 0x355}, ENDS[10] = {1, 2, 3, 5, 8, 11, 19, 21, 43, 95};
            std::array<int, 96> all{};
            for (int i = 0, book = 0; i < 95; i++) { while (i >= ENDS[book]) book++; all[size_t(i)] = BOOKS[book]; }
            all[95] = 0x166;
            return all;
        }(), false, true);
        const int all = to.count * 64;
        int value = unfold(bits.value(2, 11, 12)), sign = 0, code = 0;
        to.set(0, value);
        for (int b = 1; b < to.count; b++) {
            code = b == 1 ? int(bits.value(0, 6, 4)) : bits.get(FIRSTS[(code + 1) >> 1]);
            sign ^= code & 1;
            const int step = sign ? -((code + 1) >> 1) : (code + 1) >> 1;
            sign = step < 0;
            to.set(b, value += step);
        }
        int size = 0, count = 16, run = 2;
        for (int i = to.count; i < all && bits.left();) {
            for (int n = bits.get(COUNTS[count]); n > 0 && i < all && bits.left(); n--) {
                const int level = bits.get(LEVELS[size]);
                size = std::abs(level);
                to.set(i++, level);
            }
            if (i >= all || !bits.left()) break;
            run = bits.get(RUNS[run]);
            // The value that ends a run of others is always zero, so it isn't counted.
            if (run >= all || (i += run + 1) >= all || !bits.left()) break;
            const int level = bits.get(LEVELS[size]);
            size = std::abs(level);
            to.set(i++, level);
            count = std::min(size, 15);
        }
    }

    float curved(float light) const {
        const uint32_t bits = std::bit_cast<uint32_t>(std::min(std::max(light + 0.0625f, 0.015625f), 31.99f)) - 0x3c800000;
        const float *c = &curve[bits >> 18];
        return c[0] + (c[1] - c[0]) * float(bits & 0x3ffff) / 0x40000;
    }

    bool sensor() {
        const uint8_t *p = picture.data();
        const size_t length = be(p + 8, 2);
        if (memcmp(p + 4, "prrf", 4) || length < 72 || length > 200) return false;
        // From the bent values of the file to light, where 1 fills the sensor.
        if (straight.empty()) for (int i = 0; i < 4096; i++) {
            const float c = float(i * 16 + 8), size = c < 8192 ? 512 : float(256 << (int(c) >> 13));
            straight.push_back(((c < 8192 ? 0 : size) + size * (c / 8192 - std::floor(c / 8192)) - 256) / 65279);
        }
        const auto light = [&](float v) { return straight[size_t(std::clamp(int(v) + 32768, 0, 65535)) >> 4]; };
        const float red = real(p + 28), blue = real(p + 32), gain = real(p + 72), weight = be(p + 78, 2) & 1 ? float(p[80]) : 1;
        static constexpr float WIDE[9] = {1.7166512f, -0.3556708f, -0.2533663f, -0.6666844f, 1.6164812f, 0.0157685f, 0.0176399f, -0.0427706f, 0.9421031f};
        float m[9] = {};
        for (int i = 0; i < 9; i++) for (int k = 0; k < 3; k++) m[i] += WIDE[i / 3 * 3 + k] * real(p + 36 + 4 * (k * 3 + i % 3)) * gain;
        return slices(parts((facts.width + 15) / 16, 16), (facts.height + 15) / 16, 8 + length, 8, [&](Part part, int y, const uint8_t *slice, size_t size) {
            float planes[4][8 * 128];
            size_t start = 8;
            for (size_t c = 0; c < 4; c++) {
                const size_t some = c < 3 ? be(slice + 2 + 2 * c, 2) : size - start;
                if (start + some > size) return;
                Blocks<8> blocks(RAW_SCAN, nullptr, part.count, float(slice[1]) * weight * 8);
                bayer(Bits(slice + start, some), blocks);
                for (int b = 0; b < part.count; b++) blocks.values(b, &planes[c][b * 8], 128);
                start += some;
            }
            for (int v = 0; v < 8; v++) {
                float out[3][128];
                for (int x = 0; x < part.count * 8; x++) {
                    const int i = v * 128 + x;
                    // Where green is full the others count as full too, or lamps would turn pink.
                    const float r = std::min(red * light(planes[3][i]), 1.0f), g = (light(planes[0][i]) + light(planes[1][i])) / 2, b = std::min(blue * light(planes[2][i]), 1.0f);
                    for (int k = 0; k < 3; k++) out[k][x] = curved(m[k * 3] * r + m[k * 3 + 1] * g + m[k * 3 + 2] * b);
                }
                put(part.first * 8, y * 8 + v, part.count * 8, out[0], out[1], out[2]);
            }
        });
    }

    const int file;
    const std::vector<float> curve;
    Crew crew;
    /** What [values] fills. */
    uint16_t *codes = nullptr;
    uint32_t rate = 0;
    bool half = false;
    std::vector<uint64_t> starts;
    std::vector<std::pair<uint64_t, size_t>> places;
    std::vector<uint8_t> picture;
    std::vector<float> straight;
};

}
