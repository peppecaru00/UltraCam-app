// The CinemaDNG folder of a clip without the files: each DNG is made the moment somebody reads it, with the same bytes as ucraw2dng
// would give it. The idea is from craw_mount of Cinematic RAW Studio by matthew777777, this code is our own.
#pragma once

#include "../clips.h"

#include <condition_variable>
#include <cstring>
#include <deque>
#include <future>
#include <map>
#include <stdexcept>
#include <thread>

class Folder {
    using Dng = std::shared_ptr<const std::vector<uint8_t>>;
    /** So many pictures are made before they are asked for while a clip plays, and so much of them stays in memory for going back and forth. */
    static constexpr size_t AHEAD = 12;
    static constexpr uint64_t MEMORY = 1ull << 30;

    struct Kept { std::shared_future<Dng> dng; uint64_t used; };
    struct Job { size_t picture; std::promise<Dng> made; };

    const fs::path clip;
    File file;
    ucraw::Contents contents;
    std::mutex reading, lock;
    std::condition_variable changed;
    std::map<size_t, Kept> kept;
    std::deque<Job> jobs;
    uint64_t uses = 0;
    size_t most = 0;
    bool over = false;
    std::vector<std::thread> workers;

    Dng make(File &own, size_t n) const {
        auto dng = std::make_shared<std::vector<uint8_t>>();
        ucraw::Loaded loaded;
        dng->reserve(size_t(files[n].bytes));
        const bool good = ucraw::loadPicture(own, n, [&](size_t i) { return contents.frames[i].at; }, loaded, *dng) && ucraw::appendPixels(loaded, *dng) && dng->size() == files[n].bytes;
        return good ? dng : nullptr;
    }

    void work() {
        File own(clip, false);
        std::unique_lock hold(lock);
        while (true) {
            changed.wait(hold, [&] { return over || !jobs.empty(); });
            if (over) return;
            Job job = std::move(jobs.front());
            jobs.pop_front();
            hold.unlock();
            Dng dng;
            try {
                if (own) dng = make(own, job.picture);
            } catch (const std::bad_alloc &) {}
            job.made.set_value(std::move(dng));
            hold.lock();
        }
    }

    /** With [lock] held. */
    std::shared_future<Dng> ask(size_t n, bool now) {
        const auto [at, added] = kept.try_emplace(n);
        if (added) {
            Job job{n, {}};
            at->second.dng = job.made.get_future().share();
            if (now) jobs.push_front(std::move(job)); else jobs.push_back(std::move(job));
        } else if (now) {
            const auto waiting = std::find_if(jobs.begin(), jobs.end(), [&](const Job &job) { return job.picture == n; });
            if (waiting != jobs.end()) std::rotate(jobs.begin(), waiting, waiting + 1);
        }
        at->second.used = ++uses;
        return at->second.dng;
    }

    Dng picture(size_t n) {
        std::shared_future<Dng> wanted;
        {
            const std::lock_guard hold(lock);
            const bool plays = n > 0 && kept.count(n - 1);
            wanted = ask(n, true);
            if (plays) for (size_t i = n + 1; i <= n + AHEAD && i < contents.frames.size(); i++) ask(i, false);
            // One that is still being made can go too: whoever waits for it has it anyway.
            while (kept.size() > most) kept.erase(std::min_element(kept.begin(), kept.end(), [](const auto &a, const auto &b) { return a.second.used < b.second.used; }));
        }
        changed.notify_all();
        return wanted.get();
    }

public:
    struct Entry { std::string name; uint64_t bytes; };
    std::string name;
    /** The DNG files, then the sound and how the phone moved, if the clip has them. */
    std::vector<Entry> files;
    bool complete;

    /** Throws std::runtime_error when the clip can't be shown. */
    explicit Folder(const fs::path &clip) : clip(clip), file(clip, false), name(text(clip.stem())) {
        if (!file) throw std::runtime_error("can't be opened.");
        if (const char *why = ucraw::open(file, fs::file_size(clip), contents)) throw std::runtime_error(why);
        complete = contents.complete;
        for (const ucraw::Place &place : contents.frames) {
            ucraw::Frame f;
            if (!file.read(place.at + sizeof(ucraw::Chunk), &f, sizeof f)) throw std::runtime_error("can't be read.");
            // shortcut: one ffmpeg per picture is too slow for playing these, so they have to be converted. Decode them in groups if anybody misses that.
            if (isApv(f)) throw std::runtime_error("was recorded as Fine or Small and has to be converted with ucraw2dng.");
            char number[24];
            snprintf(number, sizeof number, "_%06u.dng", unsigned(place.head.number));
            files.push_back({name + number, uint64_t(f.pixelsAt) + uint64_t(f.width) * f.bits / 8 * f.height});
            most = std::max<size_t>(most, files.back().bytes);
        }
        most = std::max<size_t>(MEMORY / most, AHEAD * 2);
        if (contents.sound.at) files.push_back({name + ".wav", contents.sound.head.bytes});
        if (contents.motion.at) files.push_back({name + ".gcsv", contents.motion.head.bytes});
        for (unsigned i = 0; i < std::max(2u, std::thread::hardware_concurrency() / 2); i++) workers.emplace_back([this] { work(); });
    }
    ~Folder() {
        { const std::lock_guard hold(lock); over = true; }
        changed.notify_all();
        for (std::thread &worker : workers) worker.join();
    }

    /** From any thread. Returns how many bytes there were, or -1 when the file is damaged. */
    int read(size_t which, uint64_t at, void *to, size_t bytes) {
        const Entry &entry = files[which];
        if (at >= entry.bytes) return 0;
        bytes = size_t(std::min<uint64_t>({bytes, entry.bytes - at, INT_MAX}));
        if (which < contents.frames.size()) {
            const Dng dng = picture(which);
            if (!dng) return -1;
            memcpy(to, &(*dng)[size_t(at)], bytes);
        } else {
            const ucraw::Place &place = which == contents.frames.size() && contents.sound.at ? contents.sound : contents.motion;
            const std::lock_guard hold(reading);
            if (!file.read(place.at + sizeof(ucraw::Chunk) + at, to, bytes)) return -1;
        }
        return int(bytes);
    }
};
