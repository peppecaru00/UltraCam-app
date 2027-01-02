// Turns .ucraw clips into the CinemaDNG folders the app would have recorded: numbered DNG files, a WAV file and how the phone
// moved (for Gyroflow), in a folder with the clip's name next to it. Never overwrites anything. The format is described in ucraw.h. For clips that
// weren't compressed without loss it needs ffmpeg, version 8 or newer.
// Build here with:
//   g++ -std=c++20 -O3 -Wall -Wextra -static -municode -I ../../app/src/main/cpp ucraw2dng.cpp ../../app/src/main/cpp/craw/*.cpp -o ucraw2dng.exe
#include "../clips.h"

#include <atomic>
#include <mutex>
#include <new>
#include <thread>

/** Returns whether everything in the clip was converted. */
static bool convert(const fs::path &clip) {
    const std::string name = text(clip.filename());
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
    const bool coded = std::any_of(frames.begin(), frames.end(), [&](const ucraw::Place &place) { return ucraw::loadFrame(file, place.at, first); }) && isApv(first.frame);
    if (coded && !decodesApv()) return stop("needs ffmpeg 8 or newer, because the phone's APV encoder made the clip smaller. Get it from ffmpeg.org and put ffmpeg.exe next to this program.");

    const fs::path folder = fs::path(clip).replace_extension();
    if (!fs::create_directory(folder, error)) {
        return stop(fs::exists(folder, error) ? "skipped, because the folder " + text(folder.filename()) + " exists already." : "can't create a folder next to it.");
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
    fs::current_path(before); // Windows can't remove the folder it is in
    puts("");

    fs::path target = folder / folder.filename();
    const Part sound = savePart(file, contents.sound, target += ".wav"), motion = savePart(file, contents.motion, fs::path(target).replace_extension(".gcsv"));
    if (done == 0) {
        fs::remove(target, error);
        fs::remove(target.replace_extension(".gcsv"), error);
        fs::remove(folder, error);
    }
    if (done + damaged < frames.size() || sound == Part::NOT_SAVED || motion == Part::NOT_SAVED) {
        return stop("could not be saved completely. Is the disk full? Delete the folder before the next try.");
    }
    if (!contents.complete) stop("the recording was cut off, or the file wasn't copied completely. This is everything up to there.");
    if (damaged) stop(std::to_string(damaged) + " damaged frames were left out.");
    if (sound == Part::DAMAGED) stop("a part of the sound is damaged.");
    if (motion == Part::DAMAGED) stop("the motion data is damaged.");
    if (sound == Part::NONE) stop("there is no sound in the file." + std::string(contents.complete ? "" : " It may still be on the phone, in Android/data/com.ultracam/files."));
    return contents.complete && done == frames.size() && sound != Part::DAMAGED && motion != Part::DAMAGED;
}

static int run(const std::vector<fs::path> &clips) {
    if (clips.empty()) puts("Drop .ucraw clips onto this program, or run: ucraw2dng clip.ucraw [more...]\nEach becomes a CinemaDNG folder next to it.");
    bool good = !clips.empty();
    for (const fs::path &clip : clips) {
        try {
            good &= convert(fs::absolute(clip));
        } catch (const std::exception &e) {
            printf("%s: %s\n", text(clip.filename()).c_str(), e.what());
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
