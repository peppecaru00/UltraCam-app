#include "clip.h"
#include "graphics.h"
#include "prores_cl.h"

#include <android/hardware_buffer_jni.h>
#include <jni.h>
#include <sys/resource.h>

namespace {

/** The phone has eight cores, of which the camera needs some. */
constexpr int kThreads = 6;
/** So many packed pictures can wait for the storage. */
constexpr size_t kPacked = 60;

void hurry() { setpriority(PRIO_PROCESS, 0, -8); }

}

Clip::Clip(int file, prores::Kind kind, movie::Track track, size_t pictureBytes)
    : kind(kind), track(track), encoder(track.width, track.height, kind, track.fps, track.colours, pictureBytes, kThreads), writer(file),
      packing([this] { pack(); }), writing([this] { write(); }) {}

Clip::~Clip() {
    { std::lock_guard lock(mutex); over = true; }
    changed.notify_all();
    if (packing.joinable()) packing.join();
    if (writing.joinable()) writing.join();
}

void Clip::add(Coefficients picture, uint32_t steps, const prores::RawLook &look) {
    { std::lock_guard lock(mutex); waiting.push_back({std::move(picture), steps, look}); }
    changed.notify_all();
}

void Clip::pack() {
    hurry();
    for (;;) {
        Waiting next;
        std::vector<uint8_t> bytes;
        {
            std::unique_lock lock(mutex);
            changed.wait(lock, [this] { return over || (!waiting.empty() && packed.size() < kPacked); });
            if (waiting.empty()) break;
            next = std::move(waiting.front());
            waiting.pop_front();
            if (!spare.empty()) { bytes = std::move(spare.back()); spare.pop_back(); }
        }
        const auto &pieces = encoder.encode(next.picture.values, next.look);
        next.picture.done.reset();
        bytes.clear();
        for (const auto &p : pieces) bytes.insert(bytes.end(), p.data, p.data + p.size);
        { std::lock_guard lock(mutex); packed.push_back({std::move(bytes), next.steps}); }
        changed.notify_all();
    }
    { std::lock_guard lock(mutex); allPacked = true; }
    changed.notify_all();
}

void Clip::write() {
    hurry();
    for (;;) {
        Packed next;
        {
            std::unique_lock lock(mutex);
            changed.wait(lock, [this] { return allPacked || !packed.empty(); });
            if (packed.empty()) return;
            next = std::move(packed.front());
            packed.pop_front();
        }
        changed.notify_all();
        writer.picture({{next.bytes.data(), next.bytes.size()}}, next.steps);
        if (writer.good()) written++;
        size = writer.good() ? int64_t(writer.size()) : -1;
        std::lock_guard lock(mutex);
        if (spare.size() < 4) spare.push_back(std::move(next.bytes));
    }
}

bool Clip::finish(int wav) {
    { std::lock_guard lock(mutex); over = true; }
    changed.notify_all();
    packing.join();
    writing.join();
    if (wav >= 0 && lseek(wav, 44, SEEK_SET) == 44) {
        std::vector<uint8_t> block(1 << 20);
        for (ssize_t n; (n = read(wav, block.data(), block.size())) > 0;) writer.sound(block.data(), size_t(n) & ~size_t(3));
    }
    return writer.finish(track);
}

namespace {

/** Turns the sensor's own pictures into coefficients for ProRes RAW. */
class RawTransformer : private OpenCl {
public:
    RawTransformer(int width, int height) : width(width), height(height), across((width + 15) / 16), lines((height + 15) / 16) {}

    ~RawTransformer() {
        for (const auto &s : slots.all) if (s->memory) api.clReleaseMemObject(s->memory);
        if (places) api.clReleaseMemObject(places);
        if (map) api.clReleaseMemObject(map);
    }

    const char *prepare() {
        if (const char *problem = OpenCl::prepare(proresSource(true).c_str(), "bayer", " -DACROSS=" + std::to_string(across))) return problem;
        std::vector<cl::Int4> where;
        for (const prores::Part p : prores::parts(across, 16)) for (int i = 0; i < p.count; i++) where.push_back({{p.first, p.count, 0, 0}});
        cl::Int e;
        places = api.clCreateBuffer(context, cl::kReadOnly | cl::kCopyHostPointer, sizeof(cl::Int4) * where.size(), where.data(), &e);
        for (const auto &s : slots.all) if (!(s->memory = api.clCreateBuffer(context, cl::kReadWrite | cl::kAllocateHostPointer, bytes(), nullptr, &e))) return "no memory";
        return places ? nullptr : "no memory";
    }

    /** [corner] is the first red pixel, [light] what brings the sensor's values to 16 bits. */
    const char *transform(AHardwareBuffer *raw16, int stride, int rows, cl::Int2 corner, cl::Float4 black, float light, const float *gains, int mapWidth, int mapHeight, Coefficients &into) {
        const Shared *raw = share(raw16, {});
        auto *slot = slots.free();
        if (!raw) return "a picture can't be shared with the graphics chip";
        if (!slot) return "the processor can't keep up";
        if (stride < width || rows > raw->height || corner.s[1] + height > rows + 1 || corner.s[0] + width > stride + 1) return "the picture doesn't fit";
        const cl::ImageFormat format = {cl::kRgba, cl::kFloat};
        cl::ImageDesc about = {}; about.type = cl::kImage2d; about.width = size_t(mapWidth); about.height = size_t(mapHeight);
        cl::Int e = 0;
        if (!map && !(map = api.clCreateImage(context, cl::kReadWrite, &format, &about, nullptr, &e))) return "no memory";
        const size_t origin[3] = {}, region[3] = {size_t(mapWidth), size_t(mapHeight), 1};
        e = api.clEnqueueWriteImage(queue, map, 1, origin, region, 0, 0, gains, 0, nullptr, nullptr);
        const cl::Float4 place = {{0.5f / mapWidth, 0.5f / mapHeight, (mapWidth - 1) / float(width - 1) / mapWidth, (mapHeight - 1) / float(rows - 1) / mapHeight}};
        const cl::Int2 size = {{width, rows}};
        if (slot->mapped) e |= api.clEnqueueUnmapMemObject(queue, slot->memory, const_cast<int16_t *>(slot->mapped), 0, nullptr, nullptr);
        slot->mapped = nullptr;
        e |= run(kernel, size_t(across), size_t(lines) * 4, raw->memory, stride, size, corner, black, light, map, place, places, slot->memory);
        if (!e) slot->mapped = static_cast<const int16_t *>(api.clEnqueueMapBuffer(queue, slot->memory, 1, cl::kMapRead, 0, bytes(), 0, nullptr, nullptr, &e));
        if (e || api.clFinish(queue) || !slot->mapped) return "the graphics chip refused a picture";
        into = slots.take(slot);
        return nullptr;
    }

private:
    size_t bytes() const { return size_t(across) * size_t(lines) * 512; }
    const int width, height, across, lines;
    cl::Memory places = nullptr, map = nullptr;
    Slots<cl::Memory> slots{4};
};

}

/** [colours]: primaries, transfer and matrix, as numbered for video. [pictureBytes] is how large a picture should get. */
extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_camera_Prores_open(JNIEnv *env, jobject, jint file, jint kind, jint width, jint height, jint fps, jint rotation, jintArray colours, jlong pictureBytes) {
    static constexpr const char *names[] = {"Apple ProRes 422 LT", "Apple ProRes 422", "Apple ProRes 422 HQ", "Apple ProRes 4444", "Apple ProRes RAW"};
    jint c[3];
    env->GetIntArrayRegion(colours, 0, 3, c);
    return reinterpret_cast<jlong>(new Clip(file, prores::Kind(kind), {width, height, fps, rotation, prores::TAGS[kind], names[kind], kind == 3 ? 32 : 24, {uint8_t(c[0]), uint8_t(c[1]), uint8_t(c[2])}}, size_t(pictureBytes)));
}

extern "C" JNIEXPORT jint JNICALL Java_com_ultracam_camera_Prores_frames(JNIEnv *, jobject, jlong clip) { return reinterpret_cast<Clip *>(clip)->frames(); }
extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_camera_Prores_bytes(JNIEnv *, jobject, jlong clip) { return reinterpret_cast<Clip *>(clip)->bytes(); }

/** Completes the file and forgets the clip. False when not all of it could be saved. */
extern "C" JNIEXPORT jboolean JNICALL Java_com_ultracam_camera_Prores_finish(JNIEnv *, jobject, jlong clip, jint wav) {
    const std::unique_ptr<Clip> it(reinterpret_cast<Clip *>(clip));
    return it->finish(wav);
}

/** Throws IllegalStateException when the phone can't do this. */
extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_camera_Prores_newTransformer(JNIEnv *env, jobject, jint width, jint height) {
    auto transformer = std::make_unique<RawTransformer>(width, height);
    const char *problem = transformer->prepare();
    if (!problem) return reinterpret_cast<jlong>(transformer.release());
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), problem);
    return 0;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_camera_Prores_deleteTransformer(JNIEnv *, jobject, jlong transformer) { delete reinterpret_cast<RawTransformer *>(transformer); }

/** [values]: black, what brings values to 16 bits, 2 white balance gains, 9 for the matrix, the brightness, the colour temperature, 2 numbers for the noise. Null, or what went wrong. */
extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_Prores_addRaw(JNIEnv *env, jobject, jlong transformer, jlong clip, jobject raw, jint stride, jint rows, jint left, jint top,
                                                                           jfloatArray values, jfloatArray map, jint mapWidth, jint mapHeight, jint steps) {
    float v[17];
    if (env->GetArrayLength(values) != 17 || mapWidth < 2 || mapHeight < 2 || env->GetArrayLength(map) != mapWidth * mapHeight * 4) return env->NewStringUTF("incomplete colour data");
    env->GetFloatArrayRegion(values, 0, 17, v);
    jfloat *gains = env->GetFloatArrayElements(map, nullptr);
    Coefficients picture;
    const char *problem = reinterpret_cast<RawTransformer *>(transformer)->transform(AHardwareBuffer_fromHardwareBuffer(env, raw), stride, rows, {{left, top}}, {{v[0], v[0], v[0], v[0]}}, v[1], gains, mapWidth, mapHeight, picture);
    env->ReleaseFloatArrayElements(map, gains, JNI_ABORT);
    if (problem) return env->NewStringUTF(problem);
    prores::RawLook look{v[2], v[3], {}, v[13], uint16_t(v[14]), std::max(v[15], 1e-7f), std::max(v[16], 1e-9f)};
    std::copy(v + 4, v + 13, look.matrix);
    reinterpret_cast<Clip *>(clip)->add(std::move(picture), uint32_t(steps), look);
    return nullptr;
}
