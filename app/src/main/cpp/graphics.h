// What the programs for the graphics chip have in common: the way to it, and pictures shared with it without a copy.
#pragma once

#include "developer.h"
#include "opencl.h"

#include <array>
#include <atomic>
#include <cstdio>
#include <map>
#include <mutex>
#include <optional>
#include <unistd.h>
#include <unordered_map>

/** A picture buffer as the graphics chip sees it. Strides and offset in values, for RGBA in pixels. */
struct Shared { cl::Memory memory = nullptr; int stride = 0, chromaStart = 0, chromaStride = 0, width = 0, height = 0; };

/**
 * What everything that works on the graphics chip shares. Building a program keeps the chip from all other work for a sixth of a second, and new memory for one
 * picture takes 13 ms: both would lose pictures whenever a lens is started beside the one that films.
 */
class Chip {
public:
    /** One for work that lets everyone else use the chip first, one for all other. They stay as long as the app. */
    static Chip &get(bool patient) {
        static Chip chips[2];
        return chips[patient];
    }

    /** Where built programs are kept from one start of the app to the next. */
    static std::string &folder() {
        static std::string path;
        return path;
    }

    /** Null, or what is missing. */
    const char *open([[maybe_unused]] bool patient) {
        const std::lock_guard lock(building);
        if (context) return nullptr;
        if (!api.load()) return "the phone gives apps no OpenCL";
        cl::Int e;
        std::vector<intptr_t> hints;
#ifdef __ANDROID__
        cl::Platform platform;
        if (api.clGetPlatformIDs(1, &platform, nullptr) || api.clGetDeviceIDs(platform, cl::kGpu, 1, &device, nullptr)) return "no graphics chip";
        const std::string extensions = about(cl::kDeviceExtensions);
        if (extensions.find("cl_qcom_android_ahardwarebuffer_host_ptr") == std::string::npos) return "the graphics chip can't share pictures";
        // Without this one the chip starts slowly, and at 60 fps one of a clip's first pictures is lost.
        if (extensions.find("cl_qcom_perf_hint") != std::string::npos) hints.insert(hints.end(), {cl::kContextPerfHint, cl::kPerfHintHigh});
        // The camera uses the chip too, and silently drops RAW pictures when it has to wait for us. At 30 fps there is time to
        // let it go first. At 60 there isn't, but [OpenCl::run] lets it in between. Both together are worse than either.
        if (patient && extensions.find("cl_qcom_priority_hint") != std::string::npos) hints.insert(hints.end(), {cl::kContextPriorityHint, cl::kPriorityLow});
#else
        // A graphics card before what is in the processor.
        cl::Platform all[8];
        cl::Uint platforms = 0;
        if (api.clGetPlatformIDs(8, all, &platforms)) platforms = 0;
        for (cl::Uint i = 0, best = 2; i < std::min(platforms, 8u); i++) {
            cl::Device some[8];
            cl::Uint devices = 0, shares = 1;
            if (api.clGetDeviceIDs(all[i], cl::kGpu, 8, some, &devices)) continue;
            for (cl::Uint k = 0; k < std::min(devices, 8u); k++) {
                api.clGetDeviceInfo(some[k], cl::kSharesMemory, sizeof shares, &shares, nullptr);
                if (shares < best) best = shares, device = some[k];
            }
        }
        if (!device) return "no graphics chip with OpenCL";
#endif
        hints.push_back(0);
        return (context = api.clCreateContext(hints.size() > 1 ? hints.data() : nullptr, 1, &device, nullptr, nullptr, &e)) ? nullptr : "no context";
    }

    /** Null and [problem] when it can't be built. It belongs to the chip. */
    cl::Program program(const char *source, const std::string &options, const char *&problem) {
        const std::lock_guard lock(building);
        const std::string whole = options + source;
        if (const auto known = programs.find(whole); known != programs.end()) return known->second;
        // Another driver needs another one, and so does every change here.
        uint64_t name = 0xcbf29ce484222325;
        for (const char c : whole + about(cl::kDriverVersion)) name = (name ^ uint8_t(c)) * 0x100000001b3;
        const std::string file = folder().empty() ? "" : folder() + "/" + std::to_string(name) + ".cl";
        const bool old = about(cl::kDeviceVersion).starts_with("OpenCL 2"); // no phone's
        const std::string build = (old ? "-cl-std=CL2.0 -cl-mad-enable" : "-cl-std=CL3.0 -cl-mad-enable") + options;
        if (cl::Program kept = load(file, build)) return programs[whole] = kept;
        cl::Int e;
        cl::Program made = api.clCreateProgramWithSource(context, 1, &source, nullptr, &e);
        if (!made) { problem = "no program"; return nullptr; }
        if (api.clBuildProgram(made, 1, &device, build.c_str(), nullptr, nullptr)) {
            static char text[4096];
            api.clGetProgramBuildInfo(made, device, cl::kBuildLog, sizeof text - 1, text, nullptr);
            api.clReleaseProgram(made);
            problem = text;
            return nullptr;
        }
        keep(made, file);
        return programs[whole] = made;
    }

    /** Memory for a picture that somebody else is done with, or new. */
    cl::Memory picture(const cl::ImageFormat &format, size_t width, size_t height) {
        {
            const std::lock_guard lock(sharing);
            if (auto &all = spare[{format.order, format.type, width, height}]; !all.empty()) {
                const cl::Memory memory = all.back();
                all.pop_back();
                return memory;
            }
        }
        cl::ImageDesc about = {}; about.type = cl::kImage2d; about.width = width; about.height = height;
        cl::Int e;
        return api.clCreateImage(context, cl::kReadWrite, &format, &about, nullptr, &e);
    }

    /** For whoever needs one next, as long as there is a clip. */
    void giveBack(cl::Memory memory, const cl::ImageFormat &format, size_t width, size_t height) {
        const std::lock_guard lock(sharing);
        if (memory && !films) api.clReleaseMemObject(memory);
        else if (memory) spare[{format.order, format.type, width, height}].push_back(memory);
    }

    /** Until there is memory for all that are [missing], a number that others make smaller meanwhile. */
    void reserve(const cl::ImageFormat &format, size_t width, size_t height, const std::atomic<int> &missing) {
        const std::array<size_t, 4> size = {format.order, format.type, width, height};
        films = true;
        while (true) {
            {
                const std::lock_guard lock(sharing);
                if (!films || int(spare[size].size()) >= missing) return;
            }
            cl::ImageDesc about = {}; about.type = cl::kImage2d; about.width = width; about.height = height;
            cl::Int e;
            const cl::Memory memory = api.clCreateImage(context, cl::kReadWrite, &format, &about, nullptr, &e);
            if (!memory) return;
            giveBack(memory, format, width, height);
        }
    }

    /** Pictures of a clip take hundreds of megabytes, so nobody keeps them without one. */
    void tidy() {
        const std::lock_guard lock(sharing);
        for (auto &[size, all] : spare) for (const cl::Memory memory : all) api.clReleaseMemObject(memory);
        spare.clear();
        films = false;
    }

    cl::Library api{};
    cl::Device device = nullptr;
    cl::Context context = nullptr;

private:
    std::string about(cl::Uint what) const {
        size_t size = 0;
        api.clGetDeviceInfo(device, what, 0, nullptr, &size);
        std::string text(size, ' ');
        api.clGetDeviceInfo(device, what, size, text.data(), nullptr);
        return text;
    }

    cl::Program load(const std::string &file, const std::string &build) const {
        FILE *in = file.empty() ? nullptr : fopen(file.c_str(), "rb");
        if (!in) return nullptr;
        std::vector<unsigned char> code;
        unsigned char part[65536];
        while (const size_t n = fread(part, 1, sizeof part, in)) code.insert(code.end(), part, part + n);
        fclose(in);
        const size_t size = code.size();
        const unsigned char *start = code.data();
        cl::Int state = 0, e = 0;
        cl::Program kept = size ? api.clCreateProgramWithBinary(context, 1, &device, &size, &start, &state, &e) : nullptr;
        if (kept && !state && !e && !api.clBuildProgram(kept, 1, &device, build.c_str(), nullptr, nullptr)) return kept;
        if (kept) api.clReleaseProgram(kept);
        return nullptr;
    }

    /** Only a complete file gets the name that is looked for. */
    void keep(cl::Program made, const std::string &file) const {
        size_t size = 0;
        if (file.empty() || api.clGetProgramInfo(made, cl::kBinarySizes, sizeof size, &size, nullptr) || !size) return;
        std::vector<unsigned char> code(size);
        unsigned char *start = code.data();
        if (api.clGetProgramInfo(made, cl::kBinaries, sizeof start, &start, nullptr)) return;
        const std::string half = file + ".new";
        FILE *out = fopen(half.c_str(), "wb");
        if (!out) return;
        const bool whole = fwrite(start, 1, size, out) == size;
        if (fclose(out) || !whole || rename(half.c_str(), file.c_str())) unlink(half.c_str());
    }

    /** Whoever needs a picture must not wait for a program. */
    std::mutex building, sharing;
    std::atomic<bool> films = false;
    std::map<std::string, cl::Program> programs;
    std::map<std::array<size_t, 4>, std::vector<cl::Memory>> spare;
};

class OpenCl {
protected:
    ~OpenCl() {
        for (auto &[id, shared] : buffers) api.clReleaseMemObject(shared.memory);
        if (kernel) api.clReleaseKernel(kernel);
        if (queue) api.clReleaseCommandQueue(queue);
    }

    /** Null, or what is missing. [patient] lets everyone else use the chip first. */
    const char *prepare(const char *source, const char *name, const std::string &options, bool patient = false) {
        strips = !patient;
        chip = &Chip::get(patient);
        if (const char *problem = chip->open(patient)) return problem;
        api = chip->api; device = chip->device; context = chip->context;
        cl::Int e;
        if (!(queue = api.clCreateCommandQueueWithProperties(context, device, nullptr, &e))) return "no queue";
        const char *problem = nullptr;
        if (!(program = chip->program(source, options, problem))) return problem;
        return (kernel = api.clCreateKernel(program, name, &e)) ? nullptr : "no kernel";
    }

#ifdef __ANDROID__
    /** Without a [layout] it is a RAW picture. */
    const Shared *share(AHardwareBuffer *buffer, std::optional<Layout> layout) {
        uint64_t id;
        if (AHardwareBuffer_getId(buffer, &id)) return nullptr;
        if (const auto known = buffers.find(id); known != buffers.end()) return &known->second;
        AHardwareBuffer_Desc about;
        AHardwareBuffer_describe(buffer, &about);
        Shared shared{nullptr, int(about.stride), 0, 0, int(about.width), int(about.height)};
        if (layout && layout != Layout::RGBA) { // Only a CPU lock tells where the colour plane starts.
            const uint32_t unit = layout == Layout::NV12 ? 1 : 2;
            AHardwareBuffer_Planes at{};
            if (AHardwareBuffer_lockPlanes(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, nullptr, &at)) return nullptr;
            const bool fits = at.planeCount == 3 && at.planes[0].pixelStride == unit && at.planes[1].pixelStride == 2 * unit && at.planes[2].data == static_cast<char *>(at.planes[1].data) + unit;
            shared.stride = int(at.planes[0].rowStride / unit); shared.chromaStride = int(at.planes[1].rowStride / unit);
            shared.chromaStart = int((static_cast<char *>(at.planes[1].data) - static_cast<char *>(at.planes[0].data)) / unit);
            AHardwareBuffer_unlock(buffer, nullptr);
            if (!fits) return nullptr;
        }
        cl::SharedPicture host{cl::kHardwareBuffer, cl::kWriteBack, buffer};
        cl::Int e;
        shared.memory = api.clCreateBuffer(context, (layout ? cl::kReadWrite : cl::kReadOnly) | cl::kUseHostPointer | cl::kExtendedHostPointer, 0, &host, &e);
        return shared.memory ? &(buffers[id] = shared) : nullptr;
    }
#else
    const Shared *share(AHardwareBuffer *, std::optional<Layout>) { return nullptr; }
#endif

    /**
     * One work item for each of [width] x [height], with everything the kernel [work] takes. Groups of 16 x [Lines] suit
     * some much better than those the chip would choose, 0: a single line kernels that read a lot in places far apart, four lines those that
     * read and write several whole pictures, which then come out of the memory in fewer pieces.
     */
    template <size_t Lines = 0, typename... Arguments> cl::Int run(cl::Kernel work, size_t width, size_t height, const Arguments &...arguments) {
        return runIn(16, Lines, work, width, height, arguments...);
    }

    /** The same in groups of [across] x [lines], which have to fit into [width] x [height], or for no [lines] those that the chip would choose. */
    template <typename... Arguments> cl::Int runIn(size_t across, size_t lines, cl::Kernel work, size_t width, size_t height, const Arguments &...arguments) {
#ifndef __ANDROID__
        if (lines && (width % across || height % lines)) lines = 0; // not every PC's chip can leave groups incomplete
#endif
        cl::Uint n = 0; cl::Int e = 0;
        ((e |= api.clSetKernelArg(work, n++, sizeof arguments, &arguments)), ...);
        const size_t step = std::max<size_t>(16, lines), strip = strips ? std::max(step, kStrip / width / step * step) : height, group[2] = {across, lines};
        for (size_t top = 0; top < height && !e; top += strip) {
            const size_t from[2] = {0, top}, items[2] = {width, std::min(strip, height - top)};
            e = api.clEnqueueNDRangeKernel(queue, work, 2, from, items, lines ? group : nullptr, 0, nullptr, nullptr) | (strips ? api.clFlush(queue) : 0);
        }
        return e;
    }

    /** Work items, about four milliseconds. In smaller strips the viewfinder takes twice as long and more pictures are lost, in one piece more, too. */
    static constexpr size_t kStrip = 1 << 22;
    bool strips = true;

    /** The next three and [program] are the chip's. */
    Chip *chip = nullptr;
    cl::Library api{};
    cl::Device device = nullptr;
    cl::Context context = nullptr;
    cl::Queue queue = nullptr;
    cl::Program program = nullptr;
    cl::Kernel kernel = nullptr;

private:
    /** The camera and the encoder go round the same few buffers. */
    std::unordered_map<uint64_t, Shared> buffers;
};
