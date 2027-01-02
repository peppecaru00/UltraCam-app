#include "clean_cl.h"
#include "develop_cl.h"
#include "developer.h"
#include "graphics.h"
#include "prores_cl.h"

#include <algorithm>
#include <array>
#include <cmath>
#ifdef __ANDROID__
#include <android/hardware_buffer_jni.h>
#include <jni.h>
#else
struct __fp16 { _Float16 value; __fp16(float from) : value(static_cast<_Float16>(from)) {} };
#endif
#include <utility>

namespace {

/** A picture in the clip's curve: brightness for every pixel, colour for every second one of a line. */
struct Picture { cl::Memory luma = nullptr, chroma = nullptr; };

class OpenClDeveloper : public Developer, private OpenCl {
public:
    explicit OpenClDeveloper(Shape s) : shape(std::move(s)), width(shape.width), height(shape.height), scale(shape.scale) {}

    ~OpenClDeveloper() override {
        looked();
        if (queue) api.clFinish(queue); // somebody else gets the memory
        if (map) api.clReleaseMemObject(map);
        if (chip) for (const Picture &p : lent) { chip->giveBack(p.luma, kLuma, size_t(width), size_t(height)); chip->giveBack(p.chroma, kChroma, size_t(width) / 2, size_t(height)); }
        for (const cl::Memory memory : memories) api.clReleaseMemObject(memory);
        for (const auto &s : slots.all) if (s->memory) api.clReleaseMemObject(s->memory);
        for (const cl::Kernel work : {taking, bright, tinted, give, halve, shrink, search, refine, polish, agree, settle, blend, gather, calm, compare, raise, calmer, ease, look}) if (work) api.clReleaseKernel(work);
    }

    const char *prepare() {
        const auto define = [](const char *name, auto value) { return std::string(" -D") + name + "=" + std::to_string(value); };
        const std::string source = std::string(kDevelop) + kClean + (packs() ? proresSource(false) : "");
        if (const char *problem = OpenCl::prepare(source.c_str(), shape.glance ? "glance" : "develop", define("SCALE", scale) + define("RED_X", shape.redX) + define("RED_Y", shape.redY) +
            define("CURVE", shape.curve) + define("LAYOUT", int(shape.layout)) + define("TURN", shape.turn) + (shape.mirrored ? " -DMIRRORED" : "") + (shape.follow() ? " -DFOLLOW" + define("REACH_FAR", shape.patient ? 7 : 4) : "") + (shape.glance ? " -DGLANCE" : "") + (quick() ? " -DQUICK" : "") + (shape.clean ? define("CLEAN", shape.clean) + define("STRENGTH", shape.strength) : "") +
            (shape.table.empty() ? "" : define("LOOK", shape.tablePoints)) + (packs() ? define("ACROSS", shape.outWidth / 16) + define("HEIGHT", shape.outHeight) + define("BLOCKS", blocks()) : ""), shape.patient)) return problem;
        cl::Int e;
        const auto find = [&](cl::Kernel &work, const char *name) { return (work = api.clCreateKernel(program, name, &e)) != nullptr; };
        if (!find(give, "give") || !find(look, "peek")) return "no kernel";
        if (packs()) {
            if (shape.outWidth % 16 || !find(bright, "brightness8") || !find(tinted, "colours8")) return "no kernel";
            std::vector<cl::Int4> where;
            for (const prores::Part p : prores::parts(shape.outWidth / 16, 8)) for (int i = 0; i < p.count; i++) where.push_back({{p.first, p.count, 0, 0}});
            if (!(places = keep(api.clCreateBuffer(context, cl::kReadOnly | cl::kCopyHostPointer, sizeof(cl::Int4) * where.size(), where.data(), &e)))) return "no memory";
            if (!(plane = keep(api.clCreateBuffer(context, cl::kReadWrite, size_t(shape.outWidth) * size_t(shape.outHeight) * 4, nullptr, &e)))) return "no memory";
            for (const auto &s : slots.all) if (!(s->memory = api.clCreateBuffer(context, cl::kReadWrite | cl::kAllocateHostPointer, packedBytes(), nullptr, &e))) return "no memory";
        }
        if (!shape.table.empty()) {
            std::vector<__fp16> points(shape.table.begin(), shape.table.end()); // which the chip reads much faster between points
            const cl::ImageFormat format = {cl::kRgba, cl::kHalf};
            cl::ImageDesc cube = {}; cube.type = cl::kImage3d; cube.width = cube.height = cube.depth = size_t(shape.tablePoints);
            if (!(table = keep(api.clCreateImage(context, cl::kReadOnly | cl::kCopyHostPointer, &format, &cube, points.data(), &e)))) return "no memory for the look";
        }
        if ((shape.clean || !shape.ahead) && !picture(fresh)) return "no memory";
        if (quick()) {
            if (!find(halve, "halve") || !find(gather, "gather") || !find(calmer, "calmer") || !find(ease, "ease")) return "no kernel";
            if (!(traces[0].half = image(cl::kR, cl::kUnorm16, up(2), down(2))) || !(traces[0].quarter = image(cl::kR, cl::kUnorm16, up(4), down(4))) || !(part = image(cl::kRg, cl::kHalf, up(4), down(4)))) return "no memory";
            for (cl::Memory *m : {&rough[0], &rough[1], &rough[2], &trembles, &rest}) if (!(*m = image(cl::kRgba, cl::kHalf, up(4), down(4)))) return "no memory";
        }
        if (!shape.follow()) return nullptr;
        if (!find(halve, "halve") || !find(shrink, "shrink") || !find(search, "search") || !find(refine, "refine") || !find(polish, "polish") || (shape.clean && (!find(agree, "agree") || !find(settle, "settle") || !find(blend, "blend")))) return "no kernel";
        pictures.resize(size_t(shape.ahead) + 2);
        if (shape.later) missing = int(pictures.size());
        else for (Picture &p : pictures) if (!picture(p)) return "no memory";
        for (Traces &h : traces) { // What is read between points for every pixel has half floats: the chip is faster with them.
            if ((shape.clean && (!(h.ages = image(cl::kR, cl::kUnorm8, width / 2, height)) || !(h.settled = image(cl::kRgba, cl::kHalf, up(16), down(16))))) || !(h.half = image(cl::kR, cl::kUnorm16, up(2), down(2))) || !(h.quarter = image(cl::kR, cl::kUnorm16, up(4), down(4))) ||
                !(h.sixteenth = image(cl::kR, cl::kUnorm16, up(16), down(16)))) return "no memory";
        }
        if (!(coarse = image(cl::kRgba, cl::kFloat, up(64), down(64))) || !(finer = image(cl::kRgba, cl::kFloat, up(32), down(32))) ||
            !(field = image(cl::kRgba, cl::kFloat, up(16), down(16))) || (shape.clean && (!(agreed = image(cl::kRgba, cl::kFloat, up(64), down(64))) || !(fits = image(cl::kR, cl::kUnorm8, up(16), down(16)))))) return "no memory";
        if (!find(gather, "gather")) return "no kernel";
        for (cl::Memory *m : {&rough[0], &trembles}) if (!(*m = image(cl::kRgba, cl::kHalf, up(4), down(4)))) return "no memory";
        if (shape.clean) {
            if ((twice() && !find(calm, "calm")) || !find(compare, "compare") || !find(raise, "raise")) return "no kernel";
            for (cl::Memory *m : {&rough[1], &rough[2], &seen, &lift, &drift, &traces[0].calm, &traces[1].calm, &traces[0].seen, &traces[1].seen, &traces[0].few, &traces[1].few}) if (!(*m = image(cl::kRgba, cl::kHalf, up(4), down(4)))) return "no memory";
        }
        moves.resize(size_t(up(16)) * size_t(down(16)));
        return nullptr;
    }

    const char *develop(AHardwareBuffer *raw16, const void *pixels, size_t bytes, const Look &look) override {
        cl::Memory raw = nullptr;
        if (raw16) {
            const Shared *shared = share(raw16, {});
            if (!shared) return "a picture can't be shared with the graphics chip";
            if (look.rawWidth > shared->width || look.rawHeight > shared->height) return "the picture doesn't fit";
            raw = shared->memory;
        } else {
            if (look.stride < 1 || bytes / 2 / size_t(look.stride) < size_t(look.rawHeight)) return "the picture doesn't fit";
            if (!(raw = upload(pixels, bytes))) return "no memory for the picture";
        }
        if (look.stride < look.rawWidth || look.left < 0 || look.top < 0 || (look.left | look.top) & 1 ||
            look.left + width * scale > look.rawWidth || look.top + height * scale > look.rawHeight) return "the picture doesn't fit";
        if (!shading(look)) return "no memory for the lens shading";
        const float unit = 1 / (look.white - look.black);
        const cl::Float4 gains = {{look.gains[0] * unit, look.gains[1] * unit, look.gains[2] * unit, 0}};
        const cl::Float most = std::max(1.0f, std::min(look.gains[0], look.gains[2]));
        cl::Float4 rows[3] = {};
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) rows[r].s[c] = look.matrix[r * 3 + c] * look.peak;
        // Texture coordinates: the first and last points of the map lie on the edges, half a texel inside.
        const float sx = (look.mapWidth - 1) / float(look.rawWidth - 1) / look.mapWidth, sy = (look.mapHeight - 1) / float(look.mapRows - 1) / look.mapHeight;
        const cl::Float4 place = {{0.5f / look.mapWidth, 0.5f / look.mapHeight + look.mapTop * sy, sx, sy}};
        const cl::Int2 size = {{look.rawWidth, look.rawHeight}};
        cl::Float4 shot = {}, floors = {}; // of white balanced values
        for (int i = 0; i < 3; i++) { shot.s[i] = look.noise[0] * trust * trust * look.gains[i]; floors.s[i] = look.noise[1] * trust * trust * look.gains[i] * look.gains[i]; }
        if (!looked()) return "the graphics chip refused a picture";
        turn++;
        const Traces &old = traces[(turn + 1) % 2], &now = traces[turn % 2];
        if (shape.follow() && shape.later) for (const int back : {0, 1}) {
            Picture &p = pictures[size_t(turn + int(pictures.size()) - back) % pictures.size()];
            if (p.luma) continue;
            if (!picture(p)) return "no memory";
            missing--;
        }
        const Picture &before = done(1), &clean = done(0), &developed = shape.clean ? fresh : clean;
        cl::Int e = run<4>(kernel, size_t(width) / 2, shape.glance ? size_t(height) : size_t(height) * size_t(scale) / 2, raw, look.stride, size, developed.luma, developed.chroma, look.left, look.top, look.black, look.uneven, most,
                        gains, rows[0], rows[1], rows[2], map, place, shot, floors, shape.follow() ? now.half : developed.luma, shape.clean ? seen : developed.luma); // the last two are left alone unless they are needed
        if (shape.follow() && !e) {
            if (scale == 2) e = run(halve, up(2), down(2), developed.luma, now.half);
            e |= run(halve, up(4), down(4), now.half, now.quarter);
            e |= run(shrink, up(16), down(16), now.quarter, now.sixteenth);
            const cl::Float stops = look.light - light, brighter = stops * kCodePerStop[shape.curve];
            const cl::Int first = std::isnan(light) || std::fabs(stops) > 3;
            light = look.light;
            const Shakes shakes = shaking(look, place, shape.glance ? meanNoise(trust) : std::array{kNoise[scale - 1] * trust, kNoise[scale - 1] * trust, kNoise[scale - 1] * trust});
            const cl::Float2 most = guess(), about = std::isnan(look.moved[0]) ? most : cl::Float2{{look.moved[0], look.moved[1]}};
            e |= run(gather, up(4), down(4), now.quarter, developed.chroma, map, rough[0], trembles, shakes.place, shakes.shots[0], shakes.shots[1], shakes.shots[2], shakes.floor);
            if (!first) {
                learn();
                e |= run<4>(search, up(64), down(64), now.sixteenth, old.sixteenth, coarse, brighter, about);
                e |= run<1>(refine, up(32), down(32), now.quarter, old.quarter, coarse, finer, brighter, most);
                e |= run<1>(polish, up(16), down(16), now.half, old.half, finer, trembles, field, brighter);
                const size_t origin[3] = {}, region[3] = {up(16), down(16), 1};
                e |= api.clEnqueueReadImage(queue, field, 0, origin, region, 0, 0, moves.data(), 0, nullptr, &looking);
            } else std::fill(moves.begin(), moves.end(), cl::Float4{});
            if (shape.clean) {
                e |= run<4>(agree, up(64), down(64), field, agreed, most);
                e |= run<1>(settle, up(16), down(16), now.half, old.half, field, agreed, old.settled, now.settled, fits, brighter, first);
            }
            if (shape.clean) {
                if (twice()) e |= run(calm, up(4), down(4), rough[0], trembles, rough[1]);
                e |= run(compare, up(4), down(4), rough[twice()], rough[0], trembles, old.calm, now.settled, now.calm, rough[2], stops, first, old.few, now.few, drift);
                cl::Float4 then = {}; // what the light of the picture before would have been to the sensor now
                for (int i = 0; i < 3; i++) then.s[i] = first ? 1 : std::exp2(stops) * look.gains[i] * last.peak / (last.gains[i] * look.peak);
                last = {{look.gains[0], look.gains[1], look.gains[2]}, look.peak};
                e |= run(raise, up(4), down(4), now.calm, trembles, rough[2], now.settled, seen, old.seen, now.seen, lift, map, shakes.place, shot, floors, rows[0], rows[1], rows[2], then, first);
                e |= run<4>(blend, size_t(width) / 2, size_t(height), fresh.luma, fresh.chroma, before.luma, before.chroma, old.ages, now.settled, fits, trembles,
                            clean.luma, clean.chroma, now.ages, stops, first, rough[2], lift, drift);
            }
        }
        if (quick() && !e) {
            const Shakes shakes = shaking(look, place, meanNoise(1));
            const Traces &only = traces[0];
            e = run(halve, up(2), down(2), fresh.luma, only.half);
            e |= run(halve, up(4), down(4), only.half, only.quarter);
            e |= run(gather, up(4), down(4), only.quarter, fresh.chroma, map, rough[0], trembles, shakes.place, shakes.shots[0], shakes.shots[1], shakes.shots[2], shakes.floor);
            e |= run(calmer, up(4), down(4), rough[0], trembles, rough[1], cl::Int(1), cl::Float(1));
            e |= run(calmer, up(4), down(4), rough[1], trembles, rough[2], cl::Int(2), cl::Float(0.5f)); // there is less noise from step to step
            e |= run(calmer, up(4), down(4), rough[2], trembles, rough[1], cl::Int(5), cl::Float(0.3f));
            e |= run(ease, up(4), down(4), fresh.luma, fresh.chroma, rough[0], rough[1], trembles, part, rest);
        }
        // It must be done with [pixels] in any case.
        return (raw16 ? api.clFlush(queue) : api.clFinish(queue)) || e ? "the graphics chip refused a picture" : nullptr;
    }

    const char *take(const void *pixels, size_t bytes, int stride, int colours, bool halved) override {
        const int across = width * scale, lines = height * scale, tints = halved ? lines / 2 : lines;
        if (shape.follow() || scale > 2) return "it was made for something else";
        if (stride < across || colours < stride * lines || bytes / 2 < size_t(colours) + size_t(stride) * size_t(tints - 1) + size_t(across)) return "the picture doesn't fit";
        cl::Int e = 0;
        if (!taking && !(taking = api.clCreateKernel(program, "take", &e))) return "no kernel";
        const cl::Memory from = upload(pixels, bytes);
        if (!from) return "no memory for the picture";
        turn++;
        e = run(taking, size_t(width) / 2, size_t(height), from, stride, colours, tints, cl::Int(halved), fresh.luma, fresh.chroma);
        return api.clFinish(queue) || e ? "the graphics chip refused a picture" : nullptr;
    }

    void forget() override { light = NAN; }

    const char *wear(const std::vector<float> &look) override {
        if (!table || look.size() != shape.table.size()) return "incomplete look";
        const std::vector<__fp16> points(look.begin(), look.end());
        const size_t side = size_t(shape.tablePoints), origin[3] = {}, region[3] = {side, side, side};
        return api.clEnqueueWriteImage(queue, table, 1, origin, region, 0, 0, points.data(), 0, nullptr, nullptr) ? "no memory for the look" : nullptr;
    }

    void reserve() override {
        chip->reserve(kLuma, size_t(width), size_t(height), missing);
        chip->reserve(kChroma, size_t(width) / 2, size_t(height), missing);
    }

    const std::vector<cl::Float4> &motion() override {
        looked();
        return moves;
    }

    cl::Event mark() override {
        cl::Event all = nullptr;
        return api.clEnqueueMarkerWithWaitList(queue, 0, nullptr, &all) || api.clFlush(queue) ? nullptr : all;
    }

    bool reached(cl::Event mark) override { return mark && !(api.clWaitForEvents(1, &mark) | api.clReleaseEvent(mark)); }

    const char *store(int back, AHardwareBuffer *picture, const float *warps, int count, bool plain, float covers) override {
        const Shared *out = share(picture, shape.layout);
        if (!out) return "a picture can't be shared with the graphics chip";
        return write(back, *out, warps, count, plain, covers);
    }

    const char *read(int back, uint16_t *into) override {
        const cl::Int w = shape.outWidth, h = shape.outHeight;
        const size_t bytes = size_t(w) * size_t(h) * 4;
        cl::Int e = 0;
        if (!plane && !(plane = keep(api.clCreateBuffer(context, cl::kReadWrite | cl::kAllocateHostPointer, bytes, nullptr, &e)))) return "no memory";
        if (const char *problem = write(back, {plane, w, w * h, w, w, h}, nullptr, 0)) return problem;
        void *mapped = api.clEnqueueMapBuffer(queue, plane, 1, cl::kMapRead, 0, bytes, 0, nullptr, nullptr, &e);
        if (e || !mapped) return "the graphics chip refused a picture";
        memcpy(into, mapped, bytes);
        return api.clEnqueueUnmapMemObject(queue, plane, mapped, 0, nullptr, nullptr) ? "the graphics chip refused a picture" : nullptr;
    }

    const char *peek(int back, const float *warps, int count, int w, int h, uint8_t *into) override {
        if (back < 0 || back > shape.ahead || back >= turn || (warps && (count < 1 || count > kMostWarps))) return "there is no picture yet";
        if (smallWidth != w || smallHeight != h) small = image(cl::kRgba, cl::kUnorm8, size_t(smallWidth = w), size_t(smallHeight = h));
        if (!small) return "no memory";
        const cl::Memory bends = bend(warps, count);
        if (!bends) return "no memory";
        const Picture &from = done(back);
        const cl::Int bands = warps ? count - 1 : 0, still = !warps;
        const cl::Float2 step = {{shape.outWidth / float(w), shape.outHeight / float(h)}};
        const cl::Int e = run(look, size_t(w), size_t(h), from.luma, from.chroma, bends, bands, bands / cl::Float(height), still, small, step);
        api.clReleaseMemObject(bends);
        const size_t origin[3] = {}, region[3] = {size_t(w), size_t(h), 1};
        return e || api.clEnqueueReadImage(queue, small, 1, origin, region, 0, 0, into, 0, nullptr, nullptr) ? "the graphics chip refused a picture" : nullptr;
    }

    const char *pack(int back, const float *warps, int count, Coefficients &into) override {
        auto *slot = slots.free();
        if (!packs()) return "it was made for something else";
        if (!slot) return "the processor can't keep up";
        const cl::Int w = shape.outWidth, h = shape.outHeight, colours = w * h;
        if (const char *problem = write(back, {plane, w, colours, w, w, h}, warps, count)) return problem;
        cl::Int e = 0;
        if (slot->mapped) e = api.clEnqueueUnmapMemObject(queue, slot->memory, const_cast<int16_t *>(slot->mapped), 0, nullptr, nullptr);
        slot->mapped = nullptr;
        const size_t rows = size_t(h + 15) / 16 * 2;
        e |= run(bright, size_t(w) / 8, rows, plane, w, colours, places, slot->memory);
        e |= run(tinted, size_t(w) / (shape.layout == Layout::PRORES ? 8 : 4), rows, plane, w, colours, places, slot->memory);
        if (!e) slot->mapped = static_cast<const int16_t *>(api.clEnqueueMapBuffer(queue, slot->memory, 1, cl::kMapRead, 0, packedBytes(), 0, nullptr, nullptr, &e));
        if (api.clFinish(queue) || e || !slot->mapped) return "the graphics chip refused a picture";
        into = slots.take(slot);
        return nullptr;
    }

private:
    /** Waits until [moves] is there. The rest of the picture can take longer. */
    bool looked() {
        const cl::Event last = std::exchange(looking, nullptr);
        return !last || reached(last);
    }
    /** Whether there is time to look for blotches twice. */
    bool twice() const { return shape.clean == 2; }
    bool packs() const { return shape.layout == Layout::PRORES || shape.layout == Layout::PRORES_FULL; }
    int blocks() const { return shape.layout == Layout::PRORES_FULL ? 12 : 8; }
    size_t packedBytes() const { return size_t(shape.outWidth) / 16 * (size_t(shape.outHeight + 15) / 16) * size_t(blocks()) * 128; }

    /** A new one for every picture: the chip looks at constants before their turn, and to wait for it would leave it without work. The chip keeps it as long as it needs it. */
    cl::Memory bend(const float *warps, int count) {
        cl::Float4 rows[3 * kMostWarps] = {};
        if (warps) for (int i = 0; i < 9 * count; i++) rows[i / 3].s[i % 3] = warps[i];
        cl::Int e;
        return api.clCreateBuffer(context, cl::kReadOnly | cl::kCopyHostPointer, sizeof rows, rows, &e);
    }

    /** Without waiting for the chip when only it goes on with the picture. */
    const char *write(int back, const Shared &to, const float *warps, int count, bool plain = false, cl::Float covers = 1) {
        const Shared *out = &to;
        const bool sideways = shape.turn % 2, screen = shape.layout == Layout::RGBA;
        const cl::Int w = shape.outWidth, h = shape.outHeight, still = !warps;
        if (back < 0 || back > shape.ahead || back >= turn || out->width < (sideways ? h : w) || out->height < (sideways ? w : h)) return "the picture doesn't fit";
        if (warps && (count < 1 || count > kMostWarps)) return "there are too many warps";
        const cl::Memory bends = bend(warps, count);
        if (!bends) return "no memory";
        cl::Int e = 0;
        const cl::Int bands = warps ? count - 1 : 0;
        const cl::Float bandsPerLine = bands / float(height);
        const Picture &from = done(back);
        const size_t across = size_t(!screen ? w / 2 : sideways ? h : w), lines = size_t(screen && sideways ? w : shape.layout == Layout::P210 || packs() || screen ? h : h / 2);
        // As tall as fits, because sideways that is along the picture's lines. At 1744 x 976 the chip's own choice takes 20 times as long.
        size_t tall = across % 8 ? 0 : 64;
        while (tall && lines % tall) tall -= 8;
        const auto start = [&](const auto &...last) {
            return screen ? runIn(8, tall, give, across, lines, from.luma, from.chroma, bends, bands, bandsPerLine, still, out->memory, out->stride, w, h, covers, last...)
                : run(give, across, lines, from.luma, from.chroma, bends, bands, bandsPerLine, still, out->memory, out->stride, out->chromaStart, out->chromaStride, covers, last...);
        };
        const auto eased = [&](const auto &...last) { return quick() ? start(last..., part, rest) : start(last...); };
        e |= table ? eased(table, cl::Int(plain)) : eased();
        api.clReleaseMemObject(bends);
        return api.clFlush(queue) || e ? "the graphics chip refused a picture" : nullptr;
    }

    bool picture(Picture &p) {
        p = {chip->picture(kLuma, size_t(width), size_t(height)), chip->picture(kChroma, size_t(width) / 2, size_t(height))};
        lent.push_back(p);
        return p.luma && p.chroma;
    }

    /** The finished picture [back] before the newest. */
    const Picture &done(int back) const { return shape.follow() ? pictures[size_t(turn + int(pictures.size()) - back) % pictures.size()] : fresh; }

    /** How the noise of the sensor's colours comes into the clip's, and where the lens shading of a picture is. */
    struct Shakes { cl::Float4 place, shots[3], floor; };

    /** A glance without the clip's own filter, which takes more time. */
    bool quick() const { return shape.glance && !shape.clean; }

    /** What a glance leaves of the noise: every pixel is the mean of scale * scale values, half of them green. */
    std::array<float, 3> meanNoise(float share) const { return {share * 2 / scale, share * std::sqrt(2.0f) / scale, share * 2 / scale}; }

    /** [left] is what developing leaves of the noise of red, green and blue. */
    Shakes shaking(const Look &look, const cl::Float4 &place, const std::array<float, 3> &left) const {
        // The map covers RAW pixels, of which the picture leaves out some at the edges.
        Shakes s = {{{place.s[0] + look.left * place.s[2], place.s[1] + look.top * place.s[3], place.s[2] * scale, place.s[3] * scale}}, {}, {}};
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) {
            const float part = left[size_t(c)] * look.matrix[r * 3 + c] * look.peak;
            s.shots[r].s[c] = part * part * look.gains[c] * look.noise[0] / look.peak;
            s.floor.s[r] += part * part * look.gains[c] * look.gains[c] * look.noise[1];
        }
        return s;
    }

    /** What else is needed of the picture before. */
    struct Traces { cl::Memory ages = nullptr, settled = nullptr, half = nullptr, quarter = nullptr, sixteenth = nullptr, calm = nullptr, seen = nullptr, few = nullptr; };

    /** How many blocks cover the picture, and some more: the chip splits the work into even groups, and with a number like 191 it can't. */
    static size_t blocks(int pixels, int block) { return size_t((pixels + block - 1) / block + 15) & ~size_t(15); }
    size_t up(int block) const { return blocks(width, block); }
    size_t down(int block) const { return blocks(height, block); }

    cl::Memory keep(cl::Memory memory) {
        if (memory) memories.push_back(memory);
        return memory;
    }

    cl::Memory image(cl::Uint order, cl::Uint type, size_t w, size_t h) {
        const cl::ImageFormat format = {order, type};
        cl::ImageDesc about = {}; about.type = cl::kImage2d; about.width = w; about.height = h;
        cl::Int e;
        return keep(api.clCreateImage(context, cl::kReadWrite, &format, &about, nullptr, &e));
    }

    cl::Memory upload(const void *pixels, size_t bytes) {
        cl::Int e;
        if (copyBytes != bytes) copy = keep(api.clCreateBuffer(context, cl::kReadOnly, copyBytes = bytes, nullptr, &e));
        return !copy || api.clEnqueueWriteBuffer(queue, copy, 0, 0, bytes, pixels, 0, nullptr, nullptr) ? nullptr : copy;
    }

    /** A new map whenever it changes, for the same reason as in [write]. */
    bool shading(const Look &look) {
        const std::vector<float> points(look.map, look.map + size_t(look.mapWidth) * size_t(look.mapHeight) * 4);
        if (map && mapWidth == look.mapWidth && points == mapped) return true;
        const cl::ImageFormat format = {cl::kRgba, cl::kFloat};
        cl::ImageDesc about = {}; about.type = cl::kImage2d; about.width = size_t(look.mapWidth); about.height = size_t(look.mapHeight);
        cl::Int e;
        if (map) api.clReleaseMemObject(map);
        map = api.clCreateImage(context, cl::kReadOnly | cl::kCopyHostPointer, &format, &about, const_cast<float *>(look.map), &e);
        mapWidth = look.mapWidth;
        mapped = points;
        return map;
    }

    /** O-Log2 and LogC3 above the darkest shadows. */
    static constexpr float kCodePerStop[2] = {0.08550479f, 0.07441161f};
    /** How much of the sensor's noise developing leaves at a scale of 1 and of 2, measured on pictures without movement. */
    static constexpr float kNoise[2] = {0.97f, 0.57f};

    /** How much a quarter of the blocks differs at most when there is nothing but noise. */
    static constexpr float kStill = 0.57f;
    /** The same for a glance, which leaves finer noise. */
    static constexpr float kStillGlance = 0.43f;
    /** From here on the details of a block fix its movement. */
    static constexpr float kFirm = 2e-5f;

    static constexpr cl::ImageFormat kLuma = {cl::kR, cl::kUnorm16}, kChroma = {cl::kRg, cl::kUnorm16};

    const Shape shape;
    const int width, height, scale;
    /** Only for [pack] and, the last one, [read]. */
    cl::Memory places = nullptr, plane = nullptr;
    Slots<cl::Memory> slots{4};
    cl::Kernel bright = nullptr, tinted = nullptr;
    /** Only for [take]. */
    cl::Kernel taking = nullptr;
    cl::Kernel give = nullptr, halve = nullptr, shrink = nullptr, search = nullptr, refine = nullptr, polish = nullptr, agree = nullptr, settle = nullptr, blend = nullptr, gather = nullptr, calm = nullptr, compare = nullptr, raise = nullptr, calmer = nullptr, ease = nullptr, look = nullptr;
    /** How most of the picture moved last time: the median of the blocks with details. */
    cl::Float2 guess() {
        cl::Float2 most{};
        std::vector<float> values;
        for (int axis = 0; axis < 2; axis++) {
            values.clear();
            for (size_t i = 0; i < moves.size(); i += 7) if (moves[i].s[3] > kFirm) values.push_back(moves[i].s[axis]);
            if (values.size() < 50) return {};
            std::nth_element(values.begin(), values.begin() + ptrdiff_t(values.size() / 2), values.end());
            most.s[axis] = values[values.size() / 2];
        }
        return most;
    }

    /** The camera's estimate of its noise is off by a different factor for every lens, so the blocks that differ least, which are the ones that show nothing else, correct it. */
    void learn() {
        const float still = shape.glance ? kStillGlance : kStill;
        std::vector<float> values;
        for (size_t i = 3; i < moves.size(); i += 7) if (moves[i].s[2] > 0.3f * still) values.push_back(moves[i].s[2]);
        if (values.size() < 200) return;
        std::nth_element(values.begin(), values.begin() + ptrdiff_t(values.size() / 4), values.end());
        trust = std::clamp(trust * std::pow(values[values.size() / 4] / still, learned ? 0.1f : 1.0f), 0.4f, 2.0f);
        learned = true;
    }

    /** Everything there is, to be released at the end, and what the chip gets back. */
    std::vector<cl::Memory> memories;
    std::vector<Picture> lent;
    /** So many of [pictures] have no memory yet. */
    std::atomic<int> missing = 0;
    cl::Memory table = nullptr, map = nullptr, copy = nullptr;
    int mapWidth = 0;
    std::vector<float> mapped;
    /** What [peek] made last. */
    cl::Memory small = nullptr;
    int smallWidth = 0, smallHeight = 0;
    size_t copyBytes = 0;
    Picture fresh;
    std::vector<Picture> pictures;
    Traces traces[2];
    int turn = 0;
    cl::Memory coarse = nullptr, finer = nullptr, field = nullptr, agreed = nullptr, fits = nullptr;
    /** The picture at a quarter of its size, what [calm] makes of it, and what [compare] changes. */
    cl::Memory rough[3] = {};
    /** The light at a quarter as the sensor saw it, what [raise] adds, and how the coarse light changed since the picture before. */
    cl::Memory seen = nullptr, lift = nullptr, drift = nullptr;
    /** How the picture before was made. */
    struct { float gains[3], peak; } last = {{1, 1, 1}, 1};
    /** How much noise there is in it. */
    cl::Memory trembles = nullptr;
    /** What the viewfinder shows: a part of what is there, and what is added. */
    cl::Memory part = nullptr, rest = nullptr;
    std::vector<cl::Float4> moves;
    /** Until it is reached the chip is still writing [moves]. */
    cl::Event looking = nullptr;
    /** How bright the picture before was made; NAN before the first one of a clip. */
    float light = NAN, trust = 1;
    bool learned = false;
};

}

std::unique_ptr<Developer> Developer::create(Shape shape, std::string &problem) {
    auto developer = std::make_unique<OpenClDeveloper>(std::move(shape));
    if (const char *text = developer->prepare()) { problem = text; return nullptr; }
    return developer;
}

#ifdef __ANDROID__
/** Throws IllegalStateException when the phone can't do this. */
extern "C" JNIEXPORT jlong JNICALL
Java_com_ultracam_camera_NativeDeveloper_create(JNIEnv *env, jobject, jint width, jint height, jint outWidth, jint outHeight, jint scale, jboolean glance, jint redX, jint redY, jint curve,
                                                jint layout, jint turn, jboolean mirrored, jint clean, jint strength, jint ahead, jboolean later, jboolean patient, jfloatArray table, jint tablePoints) {
    Shape shape{width, height, outWidth, outHeight, scale, bool(glance), redX, redY, curve, Layout(layout), turn, bool(mirrored), clean, strength, ahead, bool(later), bool(patient), {}, tablePoints};
    std::string problem;
    if (table) {
        shape.table.resize(size_t(env->GetArrayLength(table)));
        env->GetFloatArrayRegion(table, 0, jsize(shape.table.size()), shape.table.data());
        if (tablePoints < 2 || shape.table.size() != size_t(tablePoints) * size_t(tablePoints) * size_t(tablePoints) * 4) problem = "incomplete look";
    }
    if (auto developer = problem.empty() ? Developer::create(std::move(shape), problem) : nullptr) return reinterpret_cast<jlong>(developer.release());
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), problem.c_str());
    return 0;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_destroy(JNIEnv *, jobject, jlong developer) {
    delete reinterpret_cast<Developer *>(developer);
}

/** From [raw], or else from the direct buffer [pixels]. [values]: black, white, 3 gains, 9 for the matrix, peak, 2 for the noise, light, uneven, 2 for where it was. Returns null, or what went wrong. */
extern "C" JNIEXPORT jstring JNICALL
Java_com_ultracam_camera_NativeDeveloper_develop(JNIEnv *env, jobject, jlong developer, jobject raw, jobject pixels, jint stride, jint left, jint top,
                                                 jfloatArray values, jint mapWidth, jint mapHeight, jfloatArray map, jint mapTop, jint mapRows, jint rawWidth, jint rawHeight) {
    if (env->GetArrayLength(values) != 21 || mapWidth < 2 || mapHeight < 2 || mapRows < 2 || env->GetArrayLength(map) != mapWidth * mapHeight * 4) return env->NewStringUTF("incomplete colour data");
    Look look{};
    look.left = left; look.top = top; look.stride = stride;
    float v[21];
    env->GetFloatArrayRegion(values, 0, 21, v);
    look.black = v[0]; look.white = v[1]; look.peak = v[14];
    for (int i = 0; i < 3; i++) look.gains[i] = v[2 + i];
    for (int i = 0; i < 9; i++) look.matrix[i] = v[5 + i];
    look.noise[0] = v[15]; look.noise[1] = v[16]; look.light = v[17]; look.uneven = v[18]; look.moved[0] = v[19]; look.moved[1] = v[20];
    jfloat *points = env->GetFloatArrayElements(map, nullptr);
    look.mapWidth = mapWidth; look.mapHeight = mapHeight; look.map = points;
    look.rawWidth = rawWidth; look.rawHeight = rawHeight;
    look.mapTop = mapTop; look.mapRows = mapRows;
    const char *problem = reinterpret_cast<Developer *>(developer)->develop(
        raw ? AHardwareBuffer_fromHardwareBuffer(env, raw) : nullptr, raw ? nullptr : env->GetDirectBufferAddress(pixels), raw ? 0 : size_t(env->GetDirectBufferCapacity(pixels)), look);
    env->ReleaseFloatArrayElements(map, points, JNI_ABORT);
    return problem ? env->NewStringUTF(problem) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_NativeDeveloper_wear(JNIEnv *env, jobject, jlong developer, jfloatArray table) {
    std::vector<float> look(size_t(env->GetArrayLength(table)));
    env->GetFloatArrayRegion(table, 0, jsize(look.size()), look.data());
    const char *problem = reinterpret_cast<Developer *>(developer)->wear(look);
    return problem ? env->NewStringUTF(problem) : nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_reserve(JNIEnv *, jobject, jlong developer) {
    reinterpret_cast<Developer *>(developer)->reserve();
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_tidy(JNIEnv *, jobject) {
    for (const bool patient : {false, true}) Chip::get(patient).tidy();
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_keepIn(JNIEnv *env, jobject, jstring folder) {
    const char *path = env->GetStringUTFChars(folder, nullptr);
    Chip::folder() = path;
    env->ReleaseStringUTFChars(folder, path);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_camera_NativeDeveloper_mark(JNIEnv *, jobject, jlong developer) {
    return reinterpret_cast<jlong>(reinterpret_cast<Developer *>(developer)->mark());
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_ultracam_camera_NativeDeveloper_reached(JNIEnv *, jobject, jlong developer, jlong mark) {
    return reinterpret_cast<Developer *>(developer)->reached(reinterpret_cast<cl::Event>(mark));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ultracam_camera_NativeDeveloper_take(JNIEnv *env, jobject, jlong developer, jobject pixels, jint stride, jint colours, jboolean halved) {
    const char *problem = reinterpret_cast<Developer *>(developer)->take(env->GetDirectBufferAddress(pixels), size_t(env->GetDirectBufferCapacity(pixels)), stride, colours, halved);
    return problem ? env->NewStringUTF(problem) : nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_forget(JNIEnv *, jobject, jlong developer) {
    reinterpret_cast<Developer *>(developer)->forget();
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_NativeDeveloper_motion(JNIEnv *env, jobject, jlong developer, jfloatArray into) {
    const auto &moves = reinterpret_cast<Developer *>(developer)->motion();
    env->SetFloatArrayRegion(into, 0, std::min(env->GetArrayLength(into), jsize(moves.size() * 4)), reinterpret_cast<const jfloat *>(moves.data()));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_NativeDeveloper_store(JNIEnv *env, jobject, jlong developer, jint back, jobject picture, jfloatArray warps, jboolean plain, jfloat share) {
    float w[9 * kMostWarps];
    const jsize count = warps ? env->GetArrayLength(warps) : 0;
    if (warps) env->GetFloatArrayRegion(warps, 0, std::min(count, jsize(std::size(w))), w);
    const char *problem = reinterpret_cast<Developer *>(developer)->store(back, AHardwareBuffer_fromHardwareBuffer(env, picture), warps ? w : nullptr, count / 9, plain, share);
    return problem ? env->NewStringUTF(problem) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_NativeDeveloper_peek(JNIEnv *env, jobject, jlong developer, jint back, jfloatArray warps, jint width, jint height, jbyteArray into) {
    if (width < 1 || height < 1 || env->GetArrayLength(into) != width * height * 4) return env->NewStringUTF("the picture doesn't fit");
    float w[9 * kMostWarps];
    const jsize count = warps ? env->GetArrayLength(warps) : 0;
    if (warps) env->GetFloatArrayRegion(warps, 0, std::min(count, jsize(std::size(w))), w);
    std::vector<uint8_t> pixels(size_t(width) * size_t(height) * 4);
    if (const char *problem = reinterpret_cast<Developer *>(developer)->peek(back, warps ? w : nullptr, count / 9, width, height, pixels.data())) return env->NewStringUTF(problem);
    env->SetByteArrayRegion(into, 0, jsize(pixels.size()), reinterpret_cast<const jbyte *>(pixels.data()));
    return nullptr;
}

/** Adds the developed picture [back] before the newest to [clip], [steps] pictures after the one before it. Null, or what went wrong. */
extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_NativeDeveloper_pack(JNIEnv *env, jobject, jlong developer, jint back, jlong clip, jint steps, jfloatArray warps) {
    float w[9 * kMostWarps];
    const jsize count = warps ? env->GetArrayLength(warps) : 0;
    if (warps) env->GetFloatArrayRegion(warps, 0, std::min(count, jsize(std::size(w))), w);
    Coefficients picture;
    if (const char *problem = reinterpret_cast<Developer *>(developer)->pack(back, warps ? w : nullptr, count / 9, picture)) return env->NewStringUTF(problem);
    reinterpret_cast<Clip *>(clip)->add(std::move(picture), uint32_t(steps), {});
    return nullptr;
}
#endif
