#pragma once
// Writes a QuickTime movie of pictures that each stand alone, with the sound behind all of them.
// shortcut: nothing is interleaved, which only matters for playing from slow disks. Interleave it if that stutters.

#include "prores.h"

#ifdef _WIN32
#include <io.h>
#else
#include <climits>
#include <sys/uio.h>
#include <unistd.h>
#endif

namespace movie {

struct Track { int width, height, fps, rotation; const char *tag, *name; int depth; prores::Colours colours; };

class Writer {
public:
    /** Takes the file as it is, open for writing and empty, and leaves it open. */
    explicit Writer(int file) : file(file) {
        Box b;
        b.box("ftyp", [&] { b.text("qt  "); b.put(0x20050300, 4); b.text("qt  "); });
        b.put(1, 4); b.text("mdat"); b.put(0, 8); // the length comes at the end
        write({{b.data.data(), b.data.size()}});
    }

    bool good() const { return fine; }
    uint64_t size() const { return at; }

    /** [steps] is how many pictures after the one before it comes: more than 1 where some were lost. */
    void picture(const std::vector<prores::Bytes> &pieces, uint32_t steps) {
        const uint64_t from = at;
        write(pieces);
        if (!fine) { at = from; return; }
        if (!sizes.empty()) durations.push_back(std::max(1u, steps));
        places.push_back(from); sizes.push_back(uint32_t(at - from));
    }

    /** 16-bit stereo sound at 48 kHz. */
    void sound(const uint8_t *data, size_t size) {
        if (!soundSize) soundAt = at;
        const uint64_t from = at;
        write({{data, size}});
        if (fine) soundSize += size; else at = from;
    }

    /** Completes the file, after which nothing else may be written. False when it couldn't be. What was cut off when the storage got full makes room for the index. */
    bool finish(const Track &t) {
        if (sizes.empty()) return false;
#ifndef _WIN32
        if (!fine) fine = !ftruncate(file, off_t(at)) && lseek(file, off_t(at), SEEK_SET) == off_t(at);
#endif
        durations.push_back(1);
        const uint64_t media = at - MEDIA;
        Box b;
        b.box("moov", [&] {
            uint64_t steps = 0;
            for (const uint32_t d : durations) steps += d;
            const uint32_t rate = uint32_t(t.fps) * STEP, frames = uint32_t(soundSize / 4);
            const uint32_t length = uint32_t(steps * STEP), heard = uint32_t(uint64_t(frames) * rate / 48000);
            b.box("mvhd", [&] { b.put(0, 12); b.put(rate, 4); b.put(std::max(length, heard), 4); b.put(0x10000, 4); b.put(0x100, 2); b.put(0, 10); matrix(b, 0, 0, 0); b.put(0, 24); b.put(3, 4); });
            b.box("trak", [&] {
                b.box("tkhd", [&] { b.put(15, 4); b.put(0, 8); b.put(1, 4); b.put(0, 4); b.put(length, 4); b.put(0, 16); matrix(b, t.rotation, t.width, t.height); b.put(uint64_t(t.width) << 16, 4); b.put(uint64_t(t.height) << 16, 4); });
                b.box("mdia", [&] {
                    b.box("mdhd", [&] { b.put(0, 12); b.put(rate, 4); b.put(length, 4); b.put(0x7fff, 2); b.put(0, 2); });
                    handler(b, "mhlr", "vide");
                    b.box("minf", [&] {
                        b.box("vmhd", [&] { b.put(1, 4); b.put(0x40, 2); b.put(0x8000, 2); b.put(0x8000, 2); b.put(0x8000, 2); });
                        inside(b);
                        b.box("stbl", [&] { pictures(b, t); });
                    });
                });
            });
            if (frames) b.box("trak", [&] {
                b.box("tkhd", [&] { b.put(15, 4); b.put(0, 8); b.put(2, 4); b.put(0, 4); b.put(heard, 4); b.put(0, 12); b.put(0x100, 2); b.put(0, 2); matrix(b, 0, 0, 0); b.put(0, 8); });
                b.box("mdia", [&] {
                    b.box("mdhd", [&] { b.put(0, 12); b.put(48000, 4); b.put(frames, 4); b.put(0x7fff, 2); b.put(0, 2); });
                    handler(b, "mhlr", "soun");
                    b.box("minf", [&] {
                        b.box("smhd", [&] { b.put(0, 8); });
                        inside(b);
                        b.box("stbl", [&] { heardAs(b, frames); });
                    });
                });
            });
        });
        write({{b.data.data(), b.data.size()}});
        uint8_t length[8];
        for (int i = 0; i < 8; i++) length[i] = uint8_t(media >> (56 - 8 * i));
#ifdef _WIN32
        if (_lseeki64(file, MEDIA + 8, SEEK_SET) < 0 || _write(file, length, 8) != 8) fine = false;
#else
        if (pwrite(file, length, 8, MEDIA + 8) != 8) fine = false;
#endif
        return fine;
    }

private:
    /** Where the media data starts, behind the file type. */
    static constexpr int MEDIA = 20;
    /** Parts of a second for each picture, in the movie's clock. */
    static constexpr uint32_t STEP = 1000;

    struct Box {
        std::vector<uint8_t> data;
        void put(uint64_t v, int bytes) { while (bytes--) data.push_back(bytes < 8 ? uint8_t(v >> 8 * bytes) : 0); }
        void text(const char *t) { data.insert(data.end(), t, t + 4); }
        template <class F> void box(const char *name, F content) {
            const size_t from = data.size();
            put(0, 4); text(name); content();
            for (int i = 0; i < 4; i++) data[from + size_t(i)] = uint8_t((data.size() - from) >> (24 - 8 * i));
        }
    };

    /** Turns clockwise by [degrees], and moves the picture back to where it starts at the corner. */
    static void matrix(Box &b, int degrees, int width, int height) {
        const int turn = degrees / 90 % 4, c = turn == 0 ? 1 : turn == 2 ? -1 : 0, s = turn == 1 ? 1 : turn == 3 ? -1 : 0;
        const int x = turn == 1 ? height : turn == 2 ? width : 0, y = turn == 2 ? height : turn == 3 ? width : 0;
        for (const int v : {c, s, 0, -s, c, 0, x, y}) b.put(uint32_t(v) << 16, 4);
        b.put(0x40000000, 4);
    }

    static void handler(Box &b, const char *type, const char *of) {
        b.box("hdlr", [&] { b.put(0, 4); b.text(type); b.text(of); b.put(0, 12); b.put(0, 1); });
    }

    static void inside(Box &b) {
        handler(b, "dhlr", "alis");
        b.box("dinf", [&] { b.box("dref", [&] { b.put(0, 4); b.put(1, 4); b.box("alis", [&] { b.put(1, 4); }); }); });
    }

    static void table(Box &b, const char *name, const std::vector<std::pair<uint32_t, uint32_t>> &rows, uint32_t behind = 0) {
        b.box(name, [&] { b.put(0, 4); b.put(rows.size(), 4); for (auto &[x, y] : rows) { b.put(x, 4); b.put(y, 4); if (behind) b.put(behind, 4); } });
    }

    void pictures(Box &b, const Track &t) const {
        b.box("stsd", [&] { b.put(0, 4); b.put(1, 4); b.box(t.tag, [&] {
            b.put(0, 6); b.put(1, 2); b.put(0, 4); b.text("UCam"); b.put(0, 4); b.put(1023, 4);
            b.put(uint64_t(t.width), 2); b.put(uint64_t(t.height), 2); b.put(72 << 16, 4); b.put(72 << 16, 4); b.put(0, 4); b.put(1, 2);
            const size_t length = strlen(t.name);
            b.put(length, 1); for (size_t i = 0; i < 31; i++) b.put(i < length ? uint8_t(t.name[i]) : 0, 1);
            b.put(uint64_t(t.depth), 2); b.put(0xffff, 2);
            b.box("fiel", [&] { b.put(0x0100, 2); });
            b.box("colr", [&] { b.text("nclc"); b.put(t.colours.primaries, 2); b.put(t.colours.transfer, 2); b.put(t.colours.matrix, 2); });
            b.box("pasp", [&] { b.put(1, 4); b.put(1, 4); });
            b.put(0, 4);
        }); });
        std::vector<std::pair<uint32_t, uint32_t>> runs;
        for (const uint32_t d : durations) {
            if (runs.empty() || runs.back().second != d * STEP) runs.push_back({0, d * STEP});
            runs.back().first++;
        }
        table(b, "stts", runs);
        table(b, "stsc", {{1, 1}}, 1);
        b.box("stsz", [&] { b.put(0, 8); b.put(sizes.size(), 4); for (const uint32_t s : sizes) b.put(s, 4); });
        b.box("co64", [&] { b.put(0, 4); b.put(places.size(), 4); for (const uint64_t p : places) b.put(p, 8); });
    }

    void heardAs(Box &b, uint32_t frames) const {
        // In pieces of half a second, as most players read them.
        constexpr uint32_t PIECE = 24000;
        const uint32_t pieces = (frames + PIECE - 1) / PIECE, rest = frames - (pieces - 1) * PIECE;
        b.box("stsd", [&] { b.put(0, 4); b.put(1, 4); b.box("sowt", [&] { b.put(0, 6); b.put(1, 2); b.put(0, 8); b.put(2, 2); b.put(16, 2); b.put(0, 4); b.put(uint64_t(48000) << 16, 4); }); });
        table(b, "stts", {{frames, 1}});
        std::vector<std::pair<uint32_t, uint32_t>> groups;
        if (pieces > 1) groups.push_back({1, PIECE});
        if (pieces == 1 || rest != PIECE) groups.push_back({pieces, rest});
        table(b, "stsc", groups, 1);
        b.box("stsz", [&] { b.put(0, 4); b.put(1, 4); b.put(frames, 4); });
        b.box("co64", [&] { b.put(0, 4); b.put(pieces, 4); for (uint32_t i = 0; i < pieces; i++) b.put(soundAt + uint64_t(i) * PIECE * 4, 8); });
    }

    void write(const std::vector<prores::Bytes> &pieces) {
        for (const auto &p : pieces) at += p.size;
#ifdef _WIN32
        for (const auto &p : pieces) for (size_t i = 0; i < p.size && fine;) {
            const int n = _write(file, p.data + i, unsigned(std::min<size_t>(p.size - i, 1 << 30)));
            if (n <= 0) fine = false; else i += size_t(n);
        }
#else
        std::vector<iovec> left;
        for (const auto &p : pieces) if (p.size) left.push_back({const_cast<uint8_t *>(p.data), p.size});
        for (size_t i = 0; i < left.size() && fine;) {
            ssize_t n = writev(file, left.data() + i, int(std::min<size_t>(left.size() - i, IOV_MAX)));
            if (n <= 0) { fine = false; break; }
            while (i < left.size() && size_t(n) >= left[i].iov_len) n -= ssize_t(left[i++].iov_len);
            if (n) { left[i].iov_base = static_cast<char *>(left[i].iov_base) + n; left[i].iov_len -= size_t(n); }
        }
#endif
    }

    const int file;
    uint64_t at = 0, soundAt = 0, soundSize = 0;
    std::vector<uint64_t> places;
    std::vector<uint32_t> sizes, durations;
    bool fine = true;
};

}
