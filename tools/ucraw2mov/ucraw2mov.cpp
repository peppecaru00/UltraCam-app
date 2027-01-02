// UCRAW converter: turns .ucraw clips into log movies, developed by the same code as on the phone. It needs a graphics card with OpenCL and ffmpeg, in the
// PATH or next to this program. Every movie lands next to its clip and nothing is ever overwritten.
// Without a window, for scripts and the test (check_ucraw2mov.py):
//   ucraw2mov --log O-Log2 --codec "ProRes 422 HQ" --denoise 0 clip.ucraw [more...]
//   ucraw2mov --drive clip.ucraw [more...]     shows them as CinemaDNG folders until its input ends
// Build here with:
//   windres window.rc -O coff window.o
//   g++ -std=c++20 -O3 -s -Wall -Wextra -static -municode -mwindows -I ../../app/src/main/cpp -isystem "C:/Program Files (x86)/WinFsp/inc" ucraw2mov.cpp ../../app/src/main/cpp/developer.cpp ../../app/src/main/cpp/craw/*.cpp window.o -ld2d1 -ld3d11 -ldwrite -ld3dcompiler_47 -ldwmapi -luuid -loleacc -lole32 -loleaut32 -lcomdlg32 -lshell32 -o ucraw2mov.exe
#define _WIN32_WINNT 0x0A00 // Windows 10
#include "../clips.h"
#include "colour.h"
#include "developer.h"

#include <atomic>
#include <condition_variable>
#include <fstream>
#include <functional>
#include <map>
#include <mutex>
#include <thread>

#include <windows.h>

constexpr const wchar_t *CREDITS_LINK = L"https://github.com/matthew777777/CinematicRAWStudio-Spec";

/** The light that fills the sensor, as SENSOR_WHITE in OLog2.kt. */
constexpr double SENSOR_WHITE = 1.95;

struct Codec { const char *name, *arguments; };
// ffmpeg has two ProRes encoders; prores_ks takes three times as long for the same quality.
constexpr Codec CODECS[] = {
    {"ProRes 422 HQ", "-c:v prores_aw -profile:v 3 -vendor apl0 -pix_fmt yuv422p10le"},
    {"ProRes 422", "-c:v prores_aw -profile:v 2 -vendor apl0 -pix_fmt yuv422p10le"},
    {"ProRes 422 LT", "-c:v prores_aw -profile:v 1 -vendor apl0 -pix_fmt yuv422p10le"},
    {"ProRes 4444", "-c:v prores_aw -profile:v 4 -vendor apl0 -pix_fmt yuv444p10le"},
    {"DNxHR HQX", "-c:v dnxhd -profile:v dnxhr_hqx -pix_fmt yuv422p10le"},
    {"HEVC 10-bit", "-c:v libx265 -preset fast -crf 12 -x265-params log-level=error -tag:v hvc1 -pix_fmt yuv420p10le"},
    {"H.264", "-c:v libx264 -preset fast -crf 12 -pix_fmt yuv420p"},
};

struct Wanted { const Log *log = &LOGS[0]; const Codec *codec = &CODECS[0]; int denoise = 0; };

/** One picture of the clip, or an empty one that is damaged. */
struct Raw { std::vector<uint16_t> pixels; std::vector<uint8_t> header; };

/** Reads a clip's pictures on several threads and gives them out in turn. */
class Reader {
    const fs::path clip;
    const std::vector<ucraw::Place> &frames;
    const ucraw::Frame like;
    /** So many pictures at a time: to start ffmpeg for each would take longer than what it does. */
    const size_t group;
    std::mutex lock;
    std::condition_variable changed;
    std::map<size_t, std::vector<Raw>> ready;
    size_t taken = 0, given = 0;
    bool over = false;
    std::vector<std::thread> workers;

    std::vector<Raw> load(File &file, size_t from) {
        std::vector<Raw> all(std::min(group, frames.size() - from));
        std::vector<uint8_t> coded;
        std::vector<Raw *> waiting;
        ucraw::Loaded loaded;
        for (size_t i = 0; i < all.size(); i++) {
            Raw &raw = all[i];
            if (!ucraw::loadPicture(file, from + i, [&](size_t n) { return frames[n].at; }, loaded, raw.header) || !sameKind(loaded.frame, like)) continue;
            raw.pixels.reserve(size_t(like.width) * like.height);
            if (isApv(like)) {
                coded.insert(coded.end(), loaded.picture, loaded.picture + loaded.pictureBytes);
                waiting.push_back(&raw);
            } else if (!ucraw::unpack(loaded, adder(raw))) raw.pixels.clear();
        }
        const size_t decoded = waiting.empty() ? 0 : decode(coded, from, like, waiting.size(), [&](size_t i, const ucraw::Planes &planes) {
            if (!ucraw::gather(planes, like, adder(*waiting[i]))) waiting[i]->pixels.clear();
        });
        for (size_t i = decoded; i < waiting.size(); i++) waiting[i]->pixels.clear();
        return all;
    }
    std::function<void(const uint16_t *)> adder(Raw &raw) { return [&raw, width = like.width](const uint16_t *row) { raw.pixels.insert(raw.pixels.end(), row, row + width); }; }

    void work() {
        File file(clip, false);
        std::unique_lock hold(lock);
        while (true) {
            changed.wait(hold, [&] { return over || taken < given + (workers.size() + 2) * group; });
            const size_t from = taken;
            if (over || from >= frames.size()) return;
            taken += group;
            hold.unlock();
            std::vector<Raw> all;
            try {
                if (file) all = load(file, from);
            } catch (const std::exception &) { all.clear(); }
            all.resize(std::min(group, frames.size() - from));
            hold.lock();
            ready[from] = std::move(all);
            changed.notify_all();
        }
    }

public:
    Reader(fs::path path, const std::vector<ucraw::Place> &all, const ucraw::Frame &kind) : clip(std::move(path)), frames(all), like(kind), group(isApv(kind) ? 4 : 1) {
        const std::lock_guard hold(lock); // until all are there
        for (unsigned i = 0; i < std::clamp(std::thread::hardware_concurrency() / 2, 1u, isApv(kind) ? 4u : 8u); i++) workers.emplace_back([this] { work(); });
    }
    ~Reader() {
        {
            const std::lock_guard hold(lock);
            over = true;
        }
        changed.notify_all();
        for (auto &worker : workers) worker.join();
    }
    /** The next [group] pictures, or fewer at the end. */
    std::vector<Raw> next() {
        std::unique_lock hold(lock);
        changed.wait(hold, [&] { return ready.count(given); });
        std::vector<Raw> all = std::move(ready.extract(given).mapped());
        given += group;
        changed.notify_all();
        return all;
    }
};

/** Everything for Developer::develop but the pixels. The map stays [about]'s. */
static Look lookOf(const Facts &about, const Log &log) {
    const auto [grey, toBt2020] = coloursOf(about);
    const Matrix matrix = (log.toXyz.inverse() * BT2020 * toBt2020).balanced();
    Look look{};
    look.stride = look.rawWidth = about.width;
    look.rawHeight = about.height;
    look.black = float(about.black);
    look.white = float(about.white);
    const double most = std::max({grey[0], grey[1], grey[2]});
    for (size_t i = 0; i < 3; i++) look.gains[i] = float(most / grey[i]);
    for (size_t i = 0; i < 9; i++) look.matrix[i] = float(matrix.m[i]);
    look.peak = float(SENSOR_WHITE * about.lift);
    if (about.noise) for (size_t i = 0; i < 2; i++) look.noise[i] = float((*about.noise)[i]);
    look.moved[0] = look.moved[1] = NAN;
    look.light = std::isnan(about.exposure) ? 0 : float(about.exposure);
    look.mapWidth = about.mapWidth; look.mapHeight = about.mapHeight; look.map = about.map.data();
    look.mapTop = about.top; look.mapRows = about.sensorRows;
    return look;
}

/** The last line of what ffmpeg said. */
static std::string lastLine(const fs::path &file) {
    std::string said, line;
    if (FILE *f = _wfopen(file.c_str(), L"rb")) {
        char part[4096];
        for (size_t n; (n = fread(part, 1, sizeof part, f)) > 0;) said.append(part, n);
        fclose(f);
    }
    for (size_t at = 0, end; at < said.size(); at = end + 1) {
        end = std::min(said.find_first_of("\r\n", at), said.size());
        if (end > at) line = said.substr(at, end - at);
    }
    return line.empty() ? "ffmpeg stopped." : line;
}

/** Marks the finished movie as turned clockwise by [degrees]. ffmpeg itself would have to copy it for that. */
static bool turn(const fs::path &movie, int degrees, int width, int height) {
    std::fstream file(movie, std::ios::in | std::ios::out | std::ios::binary);
    const auto number = [&](int bytes) {
        uint64_t value = 0;
        while (bytes--) value = value << 8 | uint8_t(file.get());
        return value;
    };
    // The picture is the first track.
    uint64_t at = 0;
    for (const std::string wanted : {"moov", "trak", "tkhd"}) {
        while (true) {
            file.seekg(std::streamoff(at));
            uint64_t size = number(4), head = 8;
            char type[5] = {};
            file.read(type, 4);
            if (size == 1) size = number(8), head = 16;
            if (!file || size < head) return false;
            if (type == wanted) {
                at += head;
                break;
            }
            at += size;
        }
    }
    file.seekg(std::streamoff(at));
    at += number(1) ? 52 : 40; // the matrix, after times that are longer in newer files
    const int c = degrees == 0 ? 1 : degrees == 180 ? -1 : 0, s = degrees == 90 ? 1 : degrees == 270 ? -1 : 0;
    const int matrix[9] = {c << 16, s << 16, 0, -s * 65536, c << 16, 0, (c < 0 ? width : s > 0 ? height : 0) << 16, (c < 0 ? height : s < 0 ? width : 0) << 16, 1 << 30};
    file.seekp(std::streamoff(at));
    for (const int value : matrix) for (int shift = 24; shift >= 0; shift -= 8) file.put(char(unsigned(value) >> shift));
    return bool(file.flush());
}

/** The first picture that isn't damaged, and which one it is. */
static size_t firstPicture(File &file, const std::vector<ucraw::Place> &frames, ucraw::Loaded &loaded, std::vector<uint8_t> &header) {
    size_t good = 0;
    while (!ucraw::loadPicture(file, good, [&](size_t n) { return frames[n].at; }, loaded, header)) if (++good == frames.size()) throw std::runtime_error("all frames are damaged.");
    return good;
}

/** What the gallery shows of a clip: its first picture, upright and on an ordinary screen, blue, green, red and nothing. Without [pixels] when this PC can't develop it. */
struct Glimpse {
    std::string format;
    int seconds = 0, width = 0, height = 0;
    std::vector<uint8_t> pixels;
};

static Glimpse glimpse(const fs::path &clip) {
    File file(clip, false);
    if (!file) throw std::runtime_error("can't be opened.");
    ucraw::Contents contents;
    if (const char *why = ucraw::open(file, fs::file_size(clip), contents)) throw std::runtime_error(why);
    ucraw::Loaded first;
    std::vector<uint8_t> header;
    firstPicture(file, contents.frames, first, header);
    const ucraw::Frame like = first.frame;
    const Facts about(header);
    Glimpse seen{"UCRAW " + std::to_string(like.bits) + "-bit", int(contents.frames.size()) / about.fps, 0, 0, {}};
    std::vector<uint16_t> raw;
    const auto add = [&](const uint16_t *row) { raw.insert(raw.end(), row, row + like.width); };
    if (isApv(like)) {
        // Not in the current folder, which belongs to the clip that is converted meanwhile.
        decode({first.picture, first.picture + first.pictureBytes}, GetCurrentProcessId(), like, 1, [&](size_t, const ucraw::Planes &planes) { ucraw::gather(planes, like, add); }, fs::temp_directory_path());
    } else ucraw::unpack(first, add);
    const int width = about.width / 2 & -2, height = about.height / 2 & -2, red = int(std::find(about.pattern.begin(), about.pattern.end(), 0) - about.pattern.begin());
    if (raw.size() != size_t(like.width) * like.height || about.width != int(like.width) || about.height != int(like.height) || red > 3) return seen;
    std::string problem;
    const auto developer = Developer::create({width, height, width, height, 2, false, red % 2, red / 2, SCREEN.curve, Layout::P210, 0, false, 0, 1, 0, false, true, tableOf(SCREEN), TABLE_POINTS}, problem);
    std::vector<uint16_t> picture(size_t(width) * size_t(height) * 2);
    if (!developer || developer->develop(nullptr, raw.data(), raw.size() * 2, lookOf(about, SCREEN)) || developer->read(0, picture.data())) return seen;

    // The mean of every block, so that nothing fine flickers from clip to clip.
    const int block = std::max(std::min(width, height) / 360, 1), columns = width / block, rows = height / block;
    const bool sideways = about.rotation % 180 != 0;
    seen.width = sideways ? rows : columns;
    seen.height = sideways ? columns : rows;
    seen.pixels.resize(size_t(columns) * size_t(rows) * 4);
    const uint16_t *const luma = picture.data(), *const chroma = luma + size_t(width) * size_t(height);
    for (int row = 0; row < rows; row++) for (int column = 0; column < columns; column++) {
        float sum[3] = {};
        for (int y = row * block; y < (row + 1) * block; y++) for (int x = column * block; x < (column + 1) * block; x++) {
            const size_t line = size_t(y) * size_t(width);
            sum[0] += luma[line + size_t(x)];
            for (size_t i = 0; i < 2; i++) sum[i + 1] += chroma[line + size_t(x & -2) + i];
        }
        const float each = 1.0f / float(block * block * 64), y = (sum[0] * each - 64) / 876, b = (sum[1] * each - 512) / 896, r = (sum[2] * each - 512) / 896;
        const int across = about.rotation == 90 ? rows - 1 - row : about.rotation == 180 ? columns - 1 - column : about.rotation == 270 ? row : column;
        const int down = about.rotation == 90 ? column : about.rotation == 180 ? rows - 1 - row : about.rotation == 270 ? columns - 1 - column : row;
        uint8_t *const pixel = &seen.pixels[(size_t(down) * size_t(seen.width) + size_t(across)) * 4];
        const float colours[3] = {y + 1.8556f * b, y - 0.1873f * b - 0.4681f * r, y + 1.5748f * r};
        for (int i = 0; i < 3; i++) pixel[i] = uint8_t(std::lround(std::clamp(colours[i], 0.0f, 1.0f) * 255));
    }
    return seen;
}

/** Makes the movie in the folder it is called from and returns what should be said about it. Throws what went wrong. */
static std::string develop(const fs::path &clip, File &file, const ucraw::Contents &contents, const Wanted &wanted, const std::function<bool(size_t, size_t)> &step) {
    const auto &frames = contents.frames;
    ucraw::Loaded first;
    std::vector<uint8_t> header;
    firstPicture(file, frames, first, header);
    const ucraw::Frame like = first.frame;
    const Facts about(header);
    if (isApv(like) && !decodesApv()) throw std::runtime_error("needs ffmpeg 8 or newer, because the phone's APV encoder made the clip smaller. Get it from ffmpeg.org and put ffmpeg.exe next to this program.");
    if (about.width != int(like.width) || about.height != int(like.height)) throw std::runtime_error("the header is damaged.");

    std::string notes, problem;
    const auto note = [&](const std::string &what) { notes += (notes.empty() ? "" : " ") + what; };
    const bool cleans = wanted.denoise && about.noise;
    if (wanted.denoise && !about.noise) note("Recorded before clips said how much noise they have, so Denoise is off.");
    const int width = about.width, height = about.height & -2, red = int(std::find(about.pattern.begin(), about.pattern.end(), 0) - about.pattern.begin());
    if (red > 3) throw std::runtime_error("its colour filter isn't supported.");
    const Log &log = *wanted.log;
    const auto developer = Developer::create({width, height, width, height, 1, false, red % 2, red / 2, log.curve, Layout::P210, 0, false, cleans ? 2 : 0, std::max(wanted.denoise, 1), 0, false, true, tableOf(log), TABLE_POINTS}, problem);
    if (!developer) throw std::runtime_error("this PC can't develop RAW pictures: " + problem + ".");

    const Part sound = savePart(file, contents.sound, "sound.wav");
    if (sound == Part::NOT_SAVED) throw std::runtime_error("could not be saved. Is the disk full?");
    if (sound == Part::DAMAGED) note("A part of the sound is damaged.");
    if (!contents.complete) note("The recording was cut off, or the file wasn't copied completely. This is everything up to there.");
    const std::string colours = log.code ? "-color_range tv -color_primaries bt709 -color_trc bt709 -colorspace bt709 " : "-color_range tv -color_primaries bt2020 -color_trc unknown -colorspace bt2020nc ";
    Ffmpeg encoder("-f rawvideo -pix_fmt p210le " + colours + "-video_size " + std::to_string(width) + "x" + std::to_string(height) + " -framerate " + std::to_string(about.fps) +
        " -i - " + (sound == Part::NONE ? "" : "-i sound.wav -map 0:v -map 1:a -c:a copy ") + wanted.codec->arguments + " " + colours + "-metadata comment=\"" + log.name + "\" movie.mov", true, "messages.txt");
    if (!encoder.pipe) throw std::runtime_error("needs ffmpeg. Get it from ffmpeg.org and put ffmpeg.exe next to this program.");

    std::vector<uint16_t> picture(size_t(width) * size_t(height) * 2, 512 << 6);
    std::fill_n(picture.begin(), size_t(width) * size_t(height), uint16_t(64 << 6)); // black, in case the first one is damaged
    size_t damaged = 0;
    Reader reader(clip, frames, like);
    for (size_t done = 0; done < frames.size();) {
        for (const Raw &raw : reader.next()) {
            // A damaged picture becomes the one before it, so that the sound still fits.
            if (raw.pixels.size() != size_t(like.width) * like.height) damaged++;
            else {
                const Facts now(raw.header);
                const char *wrong = developer->develop(nullptr, raw.pixels.data(), raw.pixels.size() * 2, lookOf(now, log));
                if (!wrong) wrong = developer->read(0, picture.data());
                if (wrong) throw std::runtime_error(std::string("a picture couldn't be developed: ") + wrong + ".");
            }
            if (fwrite(picture.data(), 2, picture.size(), encoder.pipe) != picture.size()) {
                encoder.close();
                throw std::runtime_error(lastLine("messages.txt"));
            }
            done++;
        }
        if (!step(done, frames.size())) throw std::runtime_error("stopped.");
    }
    if (!encoder.close()) throw std::runtime_error(lastLine("messages.txt"));
    if (!turn("movie.mov", about.rotation, width, height)) note("It could not be marked as turned.");
    if (damaged) note(std::to_string(damaged) + " damaged frames were replaced by the one before.");
    return notes;
}

/** What became of a clip: the movie's name, or what went wrong. */
struct Result { bool good; std::string text; };

/** [step] hears how many frames of how many are done, and returns false to stop. Changes the current folder meanwhile, so only one at a time. */
static Result convert(const fs::path &clip, const Wanted &wanted, const std::function<bool(size_t, size_t)> &step) {
    std::error_code error;
    const fs::path before = fs::current_path(error);
    fs::path work, movie;
    Result result{};
    try {
        const uint64_t size = fs::file_size(clip);
        File file(clip, false);
        if (!file) throw std::runtime_error("can't be opened.");
        ucraw::Contents contents;
        if (const char *why = ucraw::open(file, size, contents)) throw std::runtime_error(why);
        // The movie gets its name when it is complete; until then everything is in a folder of its own.
        for (int n = 1; movie.empty() || fs::exists(movie) || fs::exists(work); n++) {
            const fs::path name = clip.stem().wstring() + fs::path(wanted.log->suffix).wstring() + (n > 1 ? L"_" + std::to_wstring(n) : L"");
            movie = clip.parent_path() / (name.wstring() + L".mov");
            work = clip.parent_path() / (name.wstring() + L"~");
        }
        fs::create_directory(work);
        fs::current_path(work);
        const std::string notes = develop(clip, file, contents, wanted, step);
        fs::rename("movie.mov", movie);
        // Under this name Gyroflow finds it.
        const Part motion = savePart(file, contents.motion, fs::path(movie).replace_extension(L".gcsv"));
        result = {true, text(movie.filename()) + (notes.empty() ? "" : ". " + notes) + (motion == Part::DAMAGED ? " The motion data is damaged." : motion == Part::NOT_SAVED ? " The motion data could not be saved." : "")};
    } catch (const std::exception &e) {
        result = {false, e.what()};
    }
    fs::current_path(before, error); // Windows can't remove the folder it is in
    if (!work.empty()) fs::remove_all(work, error);
    return result;
}

#include "window.h"

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int show) {
    Wanted wanted;
    std::vector<fs::path> clips;
    bool silent = false, drive = false;
    for (int i = 1; i < __argc; i++) {
        const std::wstring word = __wargv[i];
        if (!word.starts_with(L"--")) {
            clips.push_back(fs::absolute(word));
            continue;
        }
        silent = true;
        if (word == L"--drive") {
            drive = true;
            continue;
        }
        const std::string value = i + 1 < __argc ? text(__wargv[++i]) : "";
        bool known = false;
        if (word == L"--log") for (const Log &log : LOGS) if (std::string(log.name).starts_with(value) && !value.empty() && !known) wanted.log = &log, known = true;
        if (word == L"--codec") for (const Codec &codec : CODECS) if (codec.name == value) wanted.codec = &codec, known = true;
        if (word == L"--denoise") for (int level = 0; level < 4; level++) if (value == std::to_string(level)) wanted.denoise = level, known = true;
        if (!known) return fprintf(stderr, "%s %s?\n", text(word).c_str(), value.c_str()), 2;
    }
    if (!silent) return Window::open(clips, show);
    bool good = !clips.empty();
    if (drive) {
        try {
            Drive shown;
            for (const auto &clip : clips) printf("%s\n", text(shown.add(clip)).c_str());
            puts("until the input ends");
            fflush(stdout);
            while (getchar() != EOF);
            return 0;
        } catch (const std::exception &e) {
            return puts(e.what()), 1;
        }
    }
    for (const auto &clip : clips) {
        const Result result = convert(clip, wanted, [](size_t, size_t) { return true; });
        printf("%s: %s\n", text(clip.filename()).c_str(), result.text.c_str());
        good &= result.good;
    }
    return good ? 0 : 1;
}
