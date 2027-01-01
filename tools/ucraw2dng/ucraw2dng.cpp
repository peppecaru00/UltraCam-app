// Turns .ucraw clips into the CinemaDNG folders the app would have recorded: numbered DNG files and a WAV file, in a
// folder with the clip's name next to it. Never overwrites anything. The format is described in ucraw.h. For clips that
// weren't compressed without loss it needs ffmpeg, version 8 or newer.
// Build here with:
//   g++ -std=c++17 -O3 -Wall -Wextra -static -municode -I ../../app/src/main/cpp ucraw2dng.cpp -o ucraw2dng.exe
#include "ucraw.h"

#include <atomic>
#include <cstdio>
#include <filesystem>
#include <mutex>
#include <new>
#include <string>
#include <system_error>
#include <thread>
#ifdef _WIN32
#include <windows.h>
#endif

namespace fs = std::filesystem;

/** A file that is closed at the end, for more than 2 GB and any name. */
class File {
    FILE *f;
public:
    File(const fs::path &path, bool create) {
#ifdef _WIN32
        f = _wfopen(path.c_str(), create ? L"wbx" : L"rb");
#else
        f = fopen(path.c_str(), create ? "wbx" : "rb");
#endif
    }
    ~File() { if (f) fclose(f); }
    File(const File &) = delete;
    explicit operator bool() const { return f; }

    bool read(uint64_t at, void *to, size_t bytes) {
#ifdef _WIN32
        return _fseeki64(f, int64_t(at), SEEK_SET) == 0 && fread(to, 1, bytes, f) == bytes;
#else
        return fseeko(f, off_t(at), SEEK_SET) == 0 && fread(to, 1, bytes, f) == bytes;
#endif
    }
    bool write(const void *from, size_t bytes) { return fwrite(from, 1, bytes, f) == bytes; }
    bool close() {
        const bool good = fclose(f) == 0;
        f = nullptr;
        return good;
    }
};

/** A file that could not be completed is removed. */
static bool save(const fs::path &path, const uint8_t *data, size_t bytes) {
    File out(path, true);
    if (!out) return false;
    if (out.write(data, bytes) && out.close()) return true;
    out.close();
    std::error_code ignored;
    fs::remove(path, ignored);
    return false;
}

enum class Sound { NONE, GOOD, DAMAGED, NOT_SAVED };

static Sound saveSound(File &file, const ucraw::Place &place, const fs::path &path) {
    File out(path, true);
    if (!out) return Sound::NOT_SAVED;
    std::vector<uint8_t> block(1 << 20);
    uint64_t sum = ucraw::checksum(reinterpret_cast<const uint8_t *>(&place.head), sizeof place.head), at = place.at + sizeof place.head, stored;
    for (uint64_t left = place.head.bytes; left > 0;) {
        const size_t part = size_t(std::min<uint64_t>(left, block.size())), whole = size_t(ucraw::aligned(part));
        if (!file.read(at, block.data(), whole)) return Sound::DAMAGED;
        if (!out.write(block.data(), part)) return Sound::NOT_SAVED;
        sum = ucraw::checksum(block.data(), whole, sum);
        at += whole;
        left -= part;
    }
    if (!out.close()) return Sound::NOT_SAVED;
    return file.read(at, &stored, 8) && stored == sum ? Sound::GOOD : Sound::DAMAGED;
}

/**
 * Has ffmpeg decode [pictures] and calls [use] with each. It runs in the clip's new folder, so no name of the user's
 * gets into the command. [group] is different for each call. Returns how many came out.
 */
template <class Use> static size_t decode(const std::vector<uint8_t> &pictures, size_t group, const ucraw::Frame &f, size_t count, Use &&use) {
    const std::string file = "~" + std::to_string(group) + ".apv", command = "ffmpeg -v error -threads 1 -i " + file + " -f rawvideo -pix_fmt yuv422p10le -";
    const ucraw::Coded coded(f);
    const size_t luma = size_t(coded.width) * coded.height;
    std::vector<uint16_t> picture(luma * 2);
    size_t done = 0;
    if (!save(file, pictures.data(), pictures.size())) return 0;
#ifdef _WIN32
    FILE *out = _popen(command.c_str(), "rb");
#else
    FILE *out = popen(command.c_str(), "r");
#endif
    while (out && done < count && fread(picture.data(), 2, picture.size(), out) == picture.size()) {
        use(done++, ucraw::Planes{picture.data(), &picture[luma], &picture[luma + luma / 2], coded.width, coded.width / 2, 1, 0});
    }
#ifdef _WIN32
    if (out) _pclose(out);
#else
    if (out) pclose(out);
#endif
    std::error_code ignored;
    fs::remove(file, ignored);  // fails while another worker's ffmpeg lives, which has inherited it
    return done;
}

/** Returns whether everything in the clip was converted. */
static bool convert(const fs::path &clip) {
    const std::string name = clip.filename().u8string();
    const auto stop = [&](const std::string &why) {
        printf("%s: %s\n", name.c_str(), why.c_str());
        return false;
    };
    std::error_code error;
    const uint64_t size = fs::file_size(clip, error);
    File file(clip, false);
    if (error || !file) return stop("can't be opened.");
    ucraw::Contents contents;
    if (const char *problem = ucraw::open(file, size, contents)) return stop(problem);
    const auto &frames = contents.frames;

    ucraw::Loaded first;
    const bool coded = std::any_of(frames.begin(), frames.end(), [&](const ucraw::Place &place) { return ucraw::loadFrame(file, place.at, first); }) && first.frame.compression;
#ifdef _WIN32
    const char *check = "ffmpeg -v error -h decoder=apv 2>&1 | findstr /C:\"Decoder apv\" >nul";
#else
    const char *check = "ffmpeg -v error -h decoder=apv 2>&1 | grep -q 'Decoder apv'";
#endif
    if (coded && system(check) != 0) return stop("needs ffmpeg 8 or newer, because the phone's APV encoder made the clip smaller. Get it from ffmpeg.org and put ffmpeg.exe next to this program.");

    const fs::path folder = fs::path(clip).replace_extension();
    if (!fs::create_directory(folder, error)) {
        return stop(fs::exists(folder, error) ? "skipped, because the folder " + folder.filename().u8string() + " exists already." : "can't create a folder next to it.");
    }

    std::atomic<size_t> next{0}, done{0}, damaged{0};
    std::atomic<bool> full{false};
    std::mutex console;
    const size_t group = coded ? 8 : 1; // starting ffmpeg for every single frame would take longer than decoding it
    const auto work = [&] {
        File own(clip, false);
        ucraw::Loaded loaded;
        const auto finish = [&](size_t n, bool good, const std::vector<uint8_t> &dng) {
            char number[24];
            snprintf(number, sizeof number, "_%06u.dng", unsigned(frames[n].head.number));
            fs::path target = folder / folder.filename();
            target += number;
            if (!good) damaged++;
            else if (save(target, dng.data(), dng.size())) done++;
            else full = true;
            const std::lock_guard<std::mutex> hold(console);
            printf("\r%s: %zu of %zu frames", name.c_str(), size_t(done), frames.size());
            fflush(stdout);
        };
        for (size_t from; own && !full && (from = next.fetch_add(group)) < frames.size();) {
            std::vector<uint8_t> pictures;
            std::vector<std::pair<size_t, std::vector<uint8_t>>> waiting; // for ffmpeg: which frame, and its header
            for (size_t n = from; n < std::min(from + group, frames.size()); n++) {
                std::vector<uint8_t> dng;
                bool good = false;
                try {
                    good = ucraw::loadPicture(own, n, [&](size_t i) { return frames[i].at; }, loaded, dng) && (coded ? sameKind(loaded.frame, first.frame) : ucraw::appendPixels(loaded, dng));
                    if (good && coded) pictures.insert(pictures.end(), loaded.picture, loaded.picture + loaded.pictureBytes);
                } catch (const std::bad_alloc &) {
                    good = false;
                }
                if (good && coded) waiting.emplace_back(n, std::move(dng));
                else finish(n, good, dng);
            }
            const size_t decoded = waiting.empty() ? 0 : decode(pictures, from, first.frame, waiting.size(), [&](size_t i, const ucraw::Planes &planes) {
                auto &[n, dng] = waiting[i];
                finish(n, ucraw::appendPixels(first.frame, dng, [&](auto &&row) { return ucraw::gather(planes, first.frame, row); }), dng);
            });
            for (size_t i = decoded; i < waiting.size(); i++) finish(waiting[i].first, false, {});
        }
    };
    const fs::path before = fs::current_path();
    fs::current_path(folder);
    std::vector<std::thread> workers;
    const size_t threads = std::min<size_t>(std::max(1u, std::thread::hardware_concurrency()), frames.size());
    for (size_t i = 0; i < threads; i++) workers.emplace_back(work);
    for (auto &worker : workers) worker.join();
    for (size_t from = 0; coded && from < frames.size(); from += group) fs::remove("~" + std::to_string(from) + ".apv", error);
    fs::current_path(before); // Windows can't remove the folder it is in
    puts("");

    fs::path target = folder / folder.filename();
    const Sound sound = contents.sound.at == 0 ? Sound::NONE : saveSound(file, contents.sound, target += ".wav");
    if (done == 0) {
        fs::remove(target, error);
        fs::remove(folder, error);
    }
    if (done + damaged < frames.size() || sound == Sound::NOT_SAVED) {
        return stop("could not be saved completely. Is the disk full? Delete the folder before the next try.");
    }
    if (!contents.complete) stop("the recording was cut off, or the file wasn't copied completely. This is everything up to there.");
    if (damaged) stop(std::to_string(damaged) + " damaged frames were left out.");
    if (sound == Sound::DAMAGED) stop("a part of the sound is damaged.");
    if (sound == Sound::NONE) stop("there is no sound in the file." + std::string(contents.complete ? "" : " It may still be on the phone, in Android/data/com.ultracam/files."));
    return contents.complete && done == frames.size() && sound != Sound::DAMAGED;
}

static int run(const std::vector<fs::path> &clips) {
    if (clips.empty()) puts("Drop .ucraw clips onto this program, or run: ucraw2dng clip.ucraw [more...]\nEach becomes a CinemaDNG folder next to it.");
    bool good = !clips.empty();
    for (const fs::path &clip : clips) {
        try {
            good &= convert(fs::absolute(clip));
        } catch (const std::exception &e) {
            printf("%s: %s\n", clip.filename().u8string().c_str(), e.what());
            good = false;
        }
    }
    return good ? 0 : 1;
}

#ifdef _WIN32
int wmain(int argc, wchar_t **argv) {
    const UINT before = GetConsoleOutputCP();
    SetConsoleOutputCP(CP_UTF8);
    wchar_t self[32768], path[32768] = L"";
    GetModuleFileNameW(nullptr, self, 32768);
    GetEnvironmentVariableW(L"PATH", path, 32768);
    _wputenv_s(L"PATH", (fs::path(self).parent_path().wstring() + L";" + path).c_str()); // for an ffmpeg.exe next to this program
    const int result = run({argv + 1, argv + argc});
    SetConsoleOutputCP(before);
    DWORD processes[2];
    if (GetConsoleProcessList(processes, 2) == 1) {  // started from the Explorer, where the window would close at once
        puts("Press Enter to close.");
        getchar();
    }
    return result;
}
#else
int main(int argc, char **argv) { return run({argv + 1, argv + argc}); }
#endif
