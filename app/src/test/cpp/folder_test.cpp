// For check_ucraw.py: reads a clip as the mounted folder does and compares it with the files of ucraw2dng.
//   folder_test clip.ucraw folder
#include "../../../../tools/ucraw2mov/folder.h"

#include <atomic>
#include <chrono>
#include <random>

int wmain(int, wchar_t **argv) {
    try {
        Folder folder(argv[1]);
        const fs::path converted = argv[2];
        std::vector<std::vector<uint8_t>> expected;
        size_t damaged = 0;
        for (const Folder::Entry &entry : folder.files) {
            const fs::path path = converted / fs::path(std::u8string(entry.name.begin(), entry.name.end()));
            std::vector<uint8_t> bytes;
            if (!fs::exists(path)) damaged++; // only the converter leaves it out
            else {
                bytes.resize(fs::file_size(path));
                if (bytes.size() != entry.bytes || !File(path, false).read(0, bytes.data(), bytes.size())) return puts("another size"), 1;
            }
            expected.push_back(std::move(bytes));
        }
        const size_t others = size_t(std::distance(fs::directory_iterator(converted), {}));
        if (others != folder.files.size() - damaged) return puts("other files"), 1;

        // Once through as it plays, then eight at a time all over the place.
        std::atomic<bool> good{true};
        const auto check = [&](size_t which, uint64_t at, size_t bytes) {
            std::vector<uint8_t> got(bytes + 1, 0xA5);
            const auto &right = expected[which];
            const int n = folder.read(which, at, got.data(), bytes);
            if (right.empty()) { if (n != -1 && at < folder.files[which].bytes) good = false; return; }
            const size_t there = at < right.size() ? size_t(std::min<uint64_t>(bytes, right.size() - at)) : 0;
            if (n != int(there) || got[there] != 0xA5 || !std::equal(got.begin(), got.begin() + ptrdiff_t(there), right.begin() + ptrdiff_t(there ? at : 0))) good = false;
        };
        const auto start = std::chrono::steady_clock::now();
        uint64_t all = 0;
        for (size_t i = 0; i < expected.size(); i++) for (uint64_t at = 0; at < folder.files[i].bytes; at += 1 << 20) { check(i, at, 1 << 20); all++; }
        const double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        std::vector<std::thread> readers;
        for (unsigned t = 0; t < 8; t++) readers.emplace_back([&, t] {
            std::mt19937 chance(t);
            for (int i = 0; i < 100; i++) {
                const size_t which = chance() % expected.size();
                check(which, chance() % (folder.files[which].bytes + 50), chance() % 200'000);
            }
        });
        for (auto &reader : readers) reader.join();
        printf("%s, %zu damaged, %.0f files a second\n", good ? "the same" : "DIFFERENT", damaged, double(expected.size()) / seconds);
        return good ? 0 : 1;
    } catch (const std::exception &e) {
        puts(e.what());
        return 2;
    }
}
