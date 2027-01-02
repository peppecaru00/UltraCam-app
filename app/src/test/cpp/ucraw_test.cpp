// Test and benchmark for ucraw.h, on the PC run by check_ucraw.py.
//   ucraw_test                                  packs and unpacks all kinds of pictures, whole and damaged
//   ucraw_test clip out.ucraw folder sound.wav motion.gcsv compression picture...  writes a clip like the app does, and the DNG files it stands for
//   ucraw_test coded out.ucraw picture firstGreen apv...   writes a clip of APV pictures with the header of a picture
//   ucraw_test bench threads out.ucraw picture...          measures speeds; an empty out.ucraw leaves out the writing
// A picture is an uncompressed DNG file from the app.
#include "ucraw.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <string>
#include <thread>
#ifdef _WIN32
#include <windows.h>
#else
#include <sys/mman.h>
#endif

static unsigned randomBits(int bits) {
    static uint64_t state = 1;
    state = state * 6364136223846793005u + 1442695040888963407u;
    return unsigned(state >> 40) & ((1u << bits) - 1);
}

/** Memory that ends where the next byte can't be touched, so that reading or writing too far stops the test. */
class Edge {
    uint8_t *base;
    size_t whole;
public:
    uint8_t *data;
    explicit Edge(size_t bytes) : whole((bytes + 0xFFFF) / 0x10000 * 0x10000) {
#ifdef _WIN32
        base = static_cast<uint8_t *>(VirtualAlloc(nullptr, whole + 0x10000, MEM_RESERVE, PAGE_NOACCESS));
        VirtualAlloc(base, whole, MEM_COMMIT, PAGE_READWRITE);
#else
        base = static_cast<uint8_t *>(mmap(nullptr, whole + 0x10000, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
        mprotect(base, whole, PROT_READ | PROT_WRITE);
#endif
        data = base + whole - bytes;
    }
    ~Edge() {
#ifdef _WIN32
        VirtualFree(base, 0, MEM_RELEASE);
#else
        munmap(base, whole + 0x10000);
#endif
    }
    Edge(const Edge &) = delete;
};

struct Picture {
    size_t width, height, stride;
    int bits;
    std::vector<uint8_t> header, camera;  // the camera's own format
    std::vector<uint16_t> pixels;

    Picture(size_t w, size_t h, int b, size_t padding) : width(w), height(h), stride((b == 10 ? w * 10 / 8 : w * 2) + padding), bits(b), pixels(w * h) {}

    void fillCamera() {
        camera.assign(stride * height, 0xFF);  // bright padding, which must not matter
        for (size_t y = 0; y < height; y++) {
            for (size_t x = 0; x < width; x++) {
                const uint16_t v = pixels[y * width + x];
                uint8_t *row = &camera[y * stride];
                if (bits > 10) { memcpy(row + 2 * x, &v, 2); continue; }
                uint8_t *group = row + x / 4 * 5;
                const unsigned shift = x % 4 * 2;
                group[x % 4] = uint8_t(v >> 2);
                group[4] = uint8_t((group[4] & ~(3u << shift)) | (v & 3) << shift);
            }
        }
    }
};

static bool unpacksTo(const Picture &p, const uint8_t *packed, size_t bytes) {
    size_t y = 0;
    bool same = true;
    const bool whole = ucraw::unpackPicture(packed, bytes, p.width, p.height, p.bits, [&](const uint16_t *row) {
        same = same && memcmp(row, &p.pixels[y++ * p.width], p.width * 2) == 0;
    });
    return whole && same && y == p.height;
}

static int fail(const char *what, const Picture &p, const char *content) {
    printf("FAIL: %s, %zu x %zu, %d bits, %s\n", what, p.width, p.height, p.bits, content);
    return 1;
}

static constexpr struct { const char *name; uint16_t (*pixel)(size_t x, size_t y, int bits); } contents[] = {
    {"black", [](size_t, size_t, int) { return uint16_t(0); }},
    {"white", [](size_t, size_t, int bits) { return uint16_t((1 << bits) - 1); }},
    {"noise", [](size_t, size_t, int bits) { return uint16_t(randomBits(bits)); }},
    {"quiet noise", [](size_t, size_t, int) { return uint16_t(256 + randomBits(4)); }},
    {"extremes", [](size_t, size_t, int bits) { return uint16_t(randomBits(1) * ((1u << bits) - 1)); }},
    {"single bright pixels", [](size_t, size_t, int bits) { return uint16_t(randomBits(8) ? 64 : (1 << bits) - 1); }},
    {"checkerboard", [](size_t x, size_t y, int bits) { return uint16_t((x / 2 + y / 2) % 2 * ((1u << bits) - 1)); }},
    {"ramp", [](size_t x, size_t y, int bits) { return uint16_t((x * 7 + y * 131) & ((1u << bits) - 1)); }},
};

static ucraw::Frame frameOf(const Picture &p, int compression = 0) {
    return {uint32_t(p.width), uint32_t(p.height), uint32_t(p.bits), 0, uint32_t(p.header.size()), uint16_t(compression)};
}

/** The same for ucraw::DENSE, with every pattern, sizes around those of its tiles, and nothing it may touch behind the packed picture. */
static int checkDense() {
    size_t pictures = 0, damaged = 0, noticed = 0;
    double packed[3][2] = {};
    for (int bits = 10; bits <= 14; bits += 2) {
        for (size_t width : {4, 12, 20, 100, 256, 260, 512, 4080}) {
            for (size_t height : {2, 10, 256, 270}) {
                if (width > 512 && height > 10) continue;
                for (const auto &content : contents) {
                    const int pattern = int(pictures % 4);
                    Picture p(width, height, bits, 6);
                    for (size_t i = 0; i < p.pixels.size(); i++) p.pixels[i] = content.pixel(i % width, i / width, bits);
                    p.fillCamera();
                    const ucraw::Frame f = frameOf(p, ucraw::DENSE);
                    const size_t used = p.stride * (height - 1) + p.stride - 6;
                    Edge source(used), out(ucraw::mostDenseBytes(f));
                    memcpy(source.data, p.camera.data(), used);
                    const size_t bytes = ucraw::packDense(source.data, p.stride, f, pattern, out.data);
                    Edge exact(bytes), back(p.pixels.size() * 2);
                    memcpy(exact.data, out.data, bytes);
                    if (!ucraw::unpackDense(exact.data, bytes, f, reinterpret_cast<uint16_t *>(back.data)) || memcmp(back.data, p.pixels.data(), p.pixels.size() * 2)) return fail("dense round trip", p, content.name);
                    pictures++;
                    if (content.name[0] == 'q') {
                        std::vector<uint8_t> plain(ucraw::mostPictureBytes(width, height, bits) + ucraw::SLACK);
                        packed[bits / 2 - 5][0] += double(bytes), packed[bits / 2 - 5][1] += double(ucraw::packPicture(p.camera.data(), p.stride, width, height, bits, plain.data()));
                    }
                    for (int i = 0; i < 20; i++) {
                        const size_t left = i % 2 ? bytes : bytes * randomBits(16) / 65536;
                        Edge bad(left);
                        memcpy(bad.data, exact.data, left);
                        if (i % 2) for (unsigned n = 0; n <= randomBits(3); n++) bad.data[randomBits(20) % (i % 4 == 1 ? std::min<size_t>(bytes, 60) : bytes)] = uint8_t(randomBits(8));
                        const bool good = ucraw::unpackDense(bad.data, left, f, reinterpret_cast<uint16_t *>(back.data));
                        if (left < bytes && good) return fail("dense damage", p, content.name);
                        damaged++;
                        noticed += !good;
                    }
                }
            }
        }
    }
    printf("%zu dense pictures come back the same; %zu of %zu damaged ones don't look like pictures; quiet noise takes %.0f, %.0f and %.0f %% of the other way\n", pictures, noticed, damaged,
           100 * packed[0][0] / packed[0][1], 100 * packed[1][0] / packed[1][1], 100 * packed[2][0] / packed[2][1]);
    return 0;
}

static int checkPictures() {
    size_t pictures = 0, damaged = 0, noticed = 0;
    for (int bits = 10; bits <= 14; bits += 2) {
        for (size_t width : {4, 12, 16, 20, 100, 128, 4080, 4096}) {
            for (size_t height : {1, 2, 3, 10}) {
                for (const auto &content : contents) {
                    Picture p(width, height, bits, 6);
                    for (size_t i = 0; i < p.pixels.size(); i++) p.pixels[i] = content.pixel(i % width, i / width, bits);
                    p.fillCamera();
                    const size_t used = p.stride * (height - 1) + p.stride - 6, most = ucraw::mostPictureBytes(width, height, bits);
                    // Half a bit per pixel, and what fills a row up to 16 pixels.
                    if (most > (ucraw::wholeBlocks(width) * height * size_t(2 * bits + 1) + 15) / 16) return fail("bound", p, content.name);
                    Edge source(used), packed(most + ucraw::SLACK);
                    memcpy(source.data, p.camera.data(), used);
                    const size_t bytes = ucraw::packPicture(source.data, p.stride, width, height, bits, packed.data);
                    if (bytes > most) return fail("too big", p, content.name);
                    Edge exact(bytes + ucraw::SLACK);
                    memcpy(exact.data, packed.data, bytes);
                    memset(exact.data + bytes, 0xA5, ucraw::SLACK);
                    if (!unpacksTo(p, exact.data, bytes)) return fail("round trip", p, content.name);
                    pictures++;

                    // Cut off or changed anywhere it may give other pixels, but must neither crash nor read too far.
                    for (int i = 0; i < (width > 128 ? 3 : 40); i++) {
                        const size_t left = i % 2 ? bytes : bytes * randomBits(16) / 65536;
                        Edge bad(left + ucraw::SLACK);
                        memcpy(bad.data, exact.data, left);
                        memset(bad.data + left, 0xFF, ucraw::SLACK);
                        if (i % 2) for (unsigned n = 0; n <= randomBits(3); n++) bad.data[randomBits(20) % bytes] = uint8_t(randomBits(8));
                        size_t rows = 0;
                        const bool good = ucraw::unpackPicture(bad.data, left, width, height, bits, [&](const uint16_t *) { rows++; });
                        if (rows > height || (left < bytes && good)) return fail("damage", p, content.name);
                        damaged++;
                        noticed += !good;
                    }
                }
            }
        }
    }
    printf("%zu pictures come back the same; of %zu damaged ones %zu don't even look like pictures, the checksum has to find the rest\n", pictures, damaged, noticed);

    std::vector<uint8_t> data(4096);
    for (auto &b : data) b = uint8_t(randomBits(8));
    const uint64_t sum = ucraw::checksum(data.data(), data.size());
    if (ucraw::checksum(&data[1000], 3096, ucraw::checksum(data.data(), 1000)) != sum) return puts("FAIL: checksum in parts"), 1;
    for (size_t bit = 0; bit < data.size() * 8; bit++) {
        data[bit / 8] ^= 1 << bit % 8;
        if (ucraw::checksum(data.data(), data.size()) == sum) return puts("FAIL: checksum misses a changed bit"), 1;
        data[bit / 8] ^= 1 << bit % 8;
    }
    return 0;
}

static Picture readDng(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) perror(path), exit(1);
    std::vector<uint8_t> file;
    fseek(f, 0, SEEK_END);
    file.resize(size_t(ftell(f)));
    rewind(f);
    if (fread(file.data(), 1, file.size(), f) != file.size()) exit(1);
    fclose(f);
    uint32_t tag[4] = {};  // width, height, bits, where the pixels start
    const auto number = [&](size_t at) { uint32_t v; memcpy(&v, &file[at], 4); return v; };
    for (size_t at = 10; at < 10 + 12 * (number(8) & 0xFFFF); at += 12) {
        switch (number(at) & 0xFFFF) {
            case 256: tag[0] = number(at + 8); break;
            case 257: tag[1] = number(at + 8); break;
            case 258: tag[2] = number(at + 8) & 0xFFFF; break;
            case 273: tag[3] = number(at + 8); break;
        }
    }
    Picture p(tag[0], tag[1], int(tag[2]), 64);
    p.header.assign(file.begin(), file.begin() + tag[3]);
    const size_t rowBytes = p.width * tag[2] / 8;
    for (size_t y = 0; y < p.height; y++) {
        const uint8_t *row = &file[tag[3] + y * rowBytes];
        for (size_t x = 0; x < p.width; x++) {
            const size_t bit = x * tag[2];
            const unsigned three = unsigned(row[bit / 8]) << 16 | unsigned(row[bit / 8 + 1]) << 8 | (bit / 8 + 2 < rowBytes ? row[bit / 8 + 2] : 0);
            p.pixels[y * p.width + x] = uint16_t(three >> (24 - bit % 8 - tag[2]) & ((1u << tag[2]) - 1));
        }
    }
    p.fillCamera();
    return p;
}

static int64_t checked(int64_t place) {
    if (place < 0) printf("FAIL: writing: %s\n", strerror(int(-place))), exit(1);
    return place;
}

/** Every picture is followed by a repeated one, like after a lost frame. */
static int writeClip(const char *path, const std::string &folder, const char *sound, const std::string &motion, int compression, const std::vector<Picture> &pictures) {
    const int fd = open(path, O_RDWR | O_CREAT | O_EXCL | O_BINARY, 0660), wav = open(sound, O_RDONLY | O_BINARY);
    if (fd < 0 || wav < 0) return perror("open"), 1;
    const ucraw::FileStart start;
    checked(ucraw::append(fd, &start, sizeof start));
    std::vector<int64_t> places;
    uint32_t number = 0;
    for (const Picture &p : pictures) {
        const ucraw::Frame f = frameOf(p, compression);
        std::vector<uint8_t> chunk(ucraw::mostFrameBytes(f)), dng(p.header.size() + p.pixels.size() * size_t(p.bits) / 8);
        for (int copy = 0; copy < 2; copy++, number++) {
            std::vector<uint8_t> header = p.header;
            header[header.size() / 2 - 1] = uint8_t(number + 1);  // something that differs, like the time code
            const size_t bytes = ucraw::packFrame(chunk.data(), number, number * 16'666'667LL, f, header.data(), copy ? nullptr : p.camera.data(), p.stride, 3);
            places.push_back(checked(ucraw::append(fd, chunk.data(), bytes)));
            char name[16];
            snprintf(name, sizeof name, "_%06u.dng", number);
            memcpy(dng.data(), header.data(), header.size());
            if (const int error = writeDng((folder + name).c_str(), dng.data(), header.size(), p.camera.data(), p.stride, p.width, p.height, p.bits)) return printf("FAIL: %s\n", strerror(error)), 1;
        }
    }
    places.push_back(checked(ucraw::appendSmall(fd, "GCSV", motion.data(), motion.size())));
    places.push_back(checked(ucraw::appendSound(fd, wav)));
    checked(ucraw::appendIndex(fd, places.data(), places.size()));
    close(wav);
    return close(fd);
}

/** Pictures that another program coded; the last one is repeated. */
static int writeCoded(const char *path, const Picture &like, int firstGreen, char **files, int count) {
    const int fd = open(path, O_RDWR | O_CREAT | O_EXCL | O_BINARY, 0660);
    if (fd < 0) return perror("open"), 1;
    const ucraw::FileStart start;
    checked(ucraw::append(fd, &start, sizeof start));
    ucraw::Frame frame = frameOf(like);
    frame.compression = 1;
    frame.firstGreen = uint16_t(firstGreen);
    std::vector<int64_t> places;
    for (int i = 0; i <= count; i++) {
        std::vector<uint8_t> picture;
        if (FILE *f = i < count ? fopen(files[i], "rb") : nullptr) {
            for (int c; (c = fgetc(f)) != EOF;) picture.push_back(uint8_t(c));
            fclose(f);
        }
        std::vector<uint8_t> chunk(ucraw::mostFrameBytes(frame) + picture.size());
        const size_t bytes = ucraw::packFrame(chunk.data(), uint32_t(i), i, frame, like.header.data(), picture.empty() ? nullptr : picture.data(), picture.size());
        places.push_back(checked(ucraw::append(fd, chunk.data(), bytes)));
    }
    checked(ucraw::appendIndex(fd, places.data(), places.size()));
    return close(fd);
}

static int bench(int threads, const char *path, const std::vector<Picture> &pictures) {
    using Clock = std::chrono::steady_clock;
    const auto since = [](Clock::time_point t) { return std::chrono::duration<double>(Clock::now() - t).count(); };
    const Picture &first = pictures[0];
    const double megapixels = double(first.width * first.height) / 1e6, rawBytes = megapixels * 1e6 * first.bits / 8;
    const bool writes = *path;
    const int frames = writes ? 180 : 60 * threads;
    const int fd = writes ? open(path, O_RDWR | O_CREAT | O_TRUNC | O_BINARY, 0660) : -1;
    if (writes && fd < 0) return perror(path), 1;
    std::atomic<int> next{0};
    std::atomic<uint64_t> total{0}, sums{0};
    std::mutex lock;
    std::condition_variable turned;
    int turn = 0;
    double slowest = 0;
    const auto started = Clock::now();
    std::vector<std::thread> workers;
    for (int t = 0; t < threads; t++) {
        workers.emplace_back([&] {
            std::vector<uint8_t> chunk(ucraw::mostFrameBytes(frameOf(first)));
            for (int n; (n = next++) < frames;) {
                const Picture &p = pictures[size_t(n) % pictures.size()];
                const size_t bytes = ucraw::packFrame(chunk.data(), uint32_t(n), 0, frameOf(p), p.header.data(), p.camera.data(), p.stride);
                total += bytes;
                uint64_t sum;
                memcpy(&sum, &chunk[bytes - 8], 8);
                sums += sum;
                if (!writes) continue;
                std::unique_lock<std::mutex> hold(lock);
                turned.wait(hold, [&] { return turn == n; });
                const auto begun = Clock::now();
                checked(ucraw::append(fd, chunk.data(), bytes));
                slowest = std::max(slowest, since(begun));
                turn++;
                turned.notify_all();
            }
        });
    }
    for (auto &w : workers) w.join();
    const double cached = since(started);
    printf("%d threads, %d bits: %.0f Mpixel/s, %.1f frames/s, %.1f %% of %.0f MB/s, sum %016llx\n", threads, first.bits, megapixels * frames / cached,
           frames / cached, double(total) / frames / rawBytes * 100, rawBytes * frames / cached / 1e6, static_cast<unsigned long long>(sums));
    if (!writes) return 0;
#ifndef _WIN32
    fsync(fd);
#endif
    const double synced = since(started);
    printf("  wrote %.0f MB at %.0f MB/s, slowest frame %.0f ms; %.0f MB/s until it was all in storage\n", double(total) / 1e6, double(total) / 1e6 / cached,
           slowest * 1000, double(total) / 1e6 / synced);
    close(fd);
    return unlink(path);
}

int main(int argc, char **argv) {
    if (argc == 1) return checkPictures() || checkDense();
    const std::string mode = argv[1];
    if (mode == "coded" && argc > 5) return writeCoded(argv[2], readDng(argv[3]), atoi(argv[4]), argv + 5, argc - 5);
    std::vector<Picture> pictures;
    const int from = mode == "clip" ? 7 : 4;
    for (int i = from; i < argc; i++) pictures.push_back(readDng(argv[i]));
    if (pictures.empty()) return 2;
    if (mode == "clip") return writeClip(argv[2], argv[3], argv[4], argv[5], atoi(argv[6]), pictures);
    for (const Picture &p : pictures) {
        std::vector<uint8_t> packed(ucraw::mostPictureBytes(p.width, p.height, p.bits) + ucraw::SLACK);
        const size_t bytes = ucraw::packPicture(p.camera.data(), p.stride, p.width, p.height, p.bits, packed.data());
        const auto begun = std::chrono::steady_clock::now();
        if (!unpacksTo(p, packed.data(), bytes)) return fail("round trip", p, "a real picture");
        const double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - begun).count();
        printf("%d bits: %.1f %% of packed RAW, unpacked at %.0f Mpixel/s\n", p.bits, double(bytes) * 800 / double(p.width * p.height * size_t(p.bits)), double(p.width * p.height) / 1e6 / seconds);
    }
    return bench(atoi(argv[2]), argv[3], pictures);
}
