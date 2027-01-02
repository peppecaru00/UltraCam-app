// What the programs for the graphics chip have in common: the way to it, and pictures shared with it without a copy.
#pragma once

#include "developer.h"
#include "opencl.h"

#include <optional>
#include <unordered_map>

/** A picture buffer as the graphics chip sees it. Strides and offset in values, for RGBA in pixels. */
struct Shared { cl::Memory memory = nullptr; int stride = 0, chromaStart = 0, chromaStride = 0, width = 0, height = 0; };

class OpenCl {
protected:
    ~OpenCl() {
        for (auto &[id, shared] : buffers) api.clReleaseMemObject(shared.memory);
        if (kernel) api.clReleaseKernel(kernel);
        if (program) api.clReleaseProgram(program);
        if (queue) api.clReleaseCommandQueue(queue);
        if (context) api.clReleaseContext(context);
    }

    /** Null, or what is missing. [patient] lets everyone else use the chip first. */
    const char *prepare(const char *source, const char *name, const std::string &options, bool patient = false) {
        strips = !patient;
        if (!api.load()) return "the phone gives apps no OpenCL";
        cl::Platform platform;
        if (api.clGetPlatformIDs(1, &platform, nullptr) || api.clGetDeviceIDs(platform, cl::kGpu, 1, &device, nullptr)) return "no graphics chip";
        size_t size = 0;
        api.clGetDeviceInfo(device, cl::kDeviceExtensions, 0, nullptr, &size);
        std::string extensions(size, ' ');
        api.clGetDeviceInfo(device, cl::kDeviceExtensions, size, extensions.data(), nullptr);
        if (extensions.find("cl_qcom_android_ahardwarebuffer_host_ptr") == std::string::npos) return "the graphics chip can't share pictures";
        cl::Int e;
        std::vector<intptr_t> hints;
        // Without this one the chip starts slowly, and at 60 fps one of a clip's first pictures is lost.
        if (extensions.find("cl_qcom_perf_hint") != std::string::npos) hints.insert(hints.end(), {cl::kContextPerfHint, cl::kPerfHintHigh});
        // The camera uses the chip too, and silently drops RAW pictures when it has to wait for us. At 30 fps there is time to
        // let it go first. At 60 there isn't, but [run] lets it in between. Both together are worse than either.
        if (patient && extensions.find("cl_qcom_priority_hint") != std::string::npos) hints.insert(hints.end(), {cl::kContextPriorityHint, cl::kPriorityLow});
        hints.push_back(0);
        if (!(context = api.clCreateContext(hints.size() > 1 ? hints.data() : nullptr, 1, &device, nullptr, nullptr, &e))) return "no context";
        if (!(queue = api.clCreateCommandQueueWithProperties(context, device, nullptr, &e))) return "no queue";
        if (!(program = api.clCreateProgramWithSource(context, 1, &source, nullptr, &e))) return "no program";
        if (api.clBuildProgram(program, 1, &device, ("-cl-std=CL3.0 -cl-mad-enable" + options).c_str(), nullptr, nullptr)) {
            static char text[4096];
            api.clGetProgramBuildInfo(program, device, cl::kBuildLog, sizeof text - 1, text, nullptr);
            return text;
        }
        return (kernel = api.clCreateKernel(program, name, &e)) ? nullptr : "no kernel";
    }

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
        shared.memory = api.clCreateBuffer(context, (layout ? cl::kWriteOnly : cl::kReadOnly) | cl::kUseHostPointer | cl::kExtendedHostPointer, 0, &host, &e);
        return shared.memory ? &(buffers[id] = shared) : nullptr;
    }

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
