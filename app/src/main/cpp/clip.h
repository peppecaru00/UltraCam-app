#pragma once
#include "movie.h"

#include <deque>
#include <memory>
#include <optional>
#include <unistd.h>

/** What the graphics chip made of a picture. [done] gives its memory back. */
struct Coefficients {
    const int16_t *values = nullptr;
    std::shared_ptr<void> done;
};

/** Memory for a few pictures that the chip writes and the processor reads. */
template <class Memory> class Slots {
public:
    struct Slot { Memory memory{}; const int16_t *mapped = nullptr; std::atomic<bool> busy = false; };
    explicit Slots(int count) { for (int i = 0; i < count; i++) all.push_back(std::make_unique<Slot>()); }
    /** Waits for the processor when it is behind; meanwhile pictures wait in the camera's queue. */
    Slot *free() const {
        for (int i = 0; i < 1000; i++) {
            for (const auto &s : all) if (!s->busy) return s.get();
            usleep(1000);
        }
        return nullptr;
    }
    static Coefficients take(Slot *slot) {
        slot->busy = true;
        return {slot->mapped, std::shared_ptr<void>(slot, [](void *s) { static_cast<Slot *>(s)->busy = false; })};
    }
    std::vector<std::unique_ptr<Slot>> all;
};

/** A ProRes movie being recorded: one thread packs, another writes, so that a slow moment of the storage loses nothing. */
class Clip {
public:
    Clip(int file, prores::Kind kind, movie::Track track, size_t pictureBytes);
    ~Clip();
    /** [steps] as in movie::Writer. */
    void add(Coefficients picture, uint32_t steps, const prores::RawLook &look);
    int frames() const { return written; }
    /** Negative after an error. */
    int64_t bytes() const { return size; }
    /** Writes what is waiting, then the sound in the WAV file [wav] if there is one. False when something couldn't be written. Nothing may be added any more. */
    bool finish(int wav);
    const prores::Kind kind;
    const movie::Track track;

private:
    struct Waiting { Coefficients picture; uint32_t steps; prores::RawLook look; };
    struct Packed { std::vector<uint8_t> bytes; uint32_t steps; };
    void pack();
    void write();
    prores::Encoder encoder;
    movie::Writer writer;
    std::mutex mutex;
    std::condition_variable changed;
    std::deque<Waiting> waiting;
    std::deque<Packed> packed;
    /** To use again: new memory costs more than filling it. */
    std::vector<std::vector<uint8_t>> spare;
    bool over = false, allPacked = false;
    std::atomic<int> written = 0;
    std::atomic<int64_t> size = 0;
    std::thread packing, writing;
};
