// The part of OpenCL 3.0 that developer.cpp uses. The NDK has neither its headers nor a library to link with, and so for a PC it is the same.
#pragma once

#include <cstddef>
#include <cstdint>
#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif
#include <type_traits>

struct _cl_platform_id; struct _cl_device_id; struct _cl_context; struct _cl_command_queue; struct _cl_mem; struct _cl_program;
struct _cl_kernel; struct _cl_event;

namespace cl {

using Platform = _cl_platform_id *; using Device = _cl_device_id *; using Context = _cl_context *; using Queue = _cl_command_queue *;
using Memory = _cl_mem *; using Program = _cl_program *; using Kernel = _cl_kernel *; using Event = _cl_event *;
using Int = int32_t; using Uint = uint32_t; using Float = float; using Flags = uint64_t;

struct Int2 { Int s[2]; };
struct alignas(16) Int4 { Int s[4]; };
struct Float2 { float s[2]; };
struct alignas(16) Float4 { float s[4]; }; // float3 has the same size
struct ImageFormat { Uint order, type; };
struct ImageDesc { Uint type; size_t width, height, depth, arraySize, rowPitch, slicePitch; Uint mipLevels, samples; Memory buffer; };

constexpr Flags kGpu = 1 << 2, kReadWrite = 1 << 0, kWriteOnly = 1 << 1, kReadOnly = 1 << 2, kUseHostPointer = 1 << 3, kAllocateHostPointer = 1 << 4, kCopyHostPointer = 1 << 5;
constexpr Flags kMapRead = 1 << 0;
constexpr Uint kDeviceExtensions = 0x1030, kDriverVersion = 0x102D, kDeviceVersion = 0x102F, kSharesMemory = 0x1035, kBinarySizes = 0x1165, kBinaries = 0x1166, kBuildLog = 0x1183, kR = 0x10B0, kRg = 0x10B2, kRgba = 0x10B5, kUnorm8 = 0x10D2, kUnorm16 = 0x10D3, kHalf = 0x10DD, kFloat = 0x10DE, kImage2d = 0x10F1, kImage3d = 0x10F2;
constexpr intptr_t kContextPerfHint = 0x40C2, kPerfHintHigh = 0x40C3; // cl_qcom_perf_hint
constexpr intptr_t kContextPriorityHint = 0x40C9, kPriorityLow = 0x40CC; // cl_qcom_priority_hint

// Qualcomm's cl_qcom_android_ahardwarebuffer_host_ptr: a buffer made of an AHardwareBuffer's memory.
constexpr Flags kExtendedHostPointer = 1 << 29;
constexpr Uint kHardwareBuffer = 0x4119, kWriteBack = 0x40A5;
struct SharedPicture { Uint kind, cachePolicy; void *buffer; };

struct Library {
    Int (*clGetPlatformIDs)(Uint, Platform *, Uint *);
    Int (*clGetDeviceIDs)(Platform, Flags, Uint, Device *, Uint *);
    Int (*clGetDeviceInfo)(Device, Uint, size_t, void *, size_t *);
    Context (*clCreateContext)(const intptr_t *, Uint, const Device *, void (*)(const char *, const void *, size_t, void *), void *, Int *);
    Int (*clReleaseContext)(Context);
    Queue (*clCreateCommandQueueWithProperties)(Context, Device, const Flags *, Int *);
    Int (*clReleaseCommandQueue)(Queue);
    Program (*clCreateProgramWithSource)(Context, Uint, const char **, const size_t *, Int *);
    Program (*clCreateProgramWithBinary)(Context, Uint, const Device *, const size_t *, const unsigned char **, Int *, Int *);
    Int (*clGetProgramInfo)(Program, Uint, size_t, void *, size_t *);
    Int (*clBuildProgram)(Program, Uint, const Device *, const char *, void (*)(Program, void *), void *);
    Int (*clGetProgramBuildInfo)(Program, Device, Uint, size_t, void *, size_t *);
    Int (*clReleaseProgram)(Program);
    Kernel (*clCreateKernel)(Program, const char *, Int *);
    Int (*clReleaseKernel)(Kernel);
    Int (*clSetKernelArg)(Kernel, Uint, size_t, const void *);
    Memory (*clCreateBuffer)(Context, Flags, size_t, void *, Int *);
    Memory (*clCreateImage)(Context, Flags, const ImageFormat *, const ImageDesc *, void *, Int *);
    Int (*clReleaseMemObject)(Memory);
    Int (*clEnqueueWriteBuffer)(Queue, Memory, Uint, size_t, size_t, const void *, Uint, const Event *, Event *);
    Int (*clEnqueueWriteImage)(Queue, Memory, Uint, const size_t *, const size_t *, size_t, size_t, const void *, Uint, const Event *, Event *);
    Int (*clEnqueueReadImage)(Queue, Memory, Uint, const size_t *, const size_t *, size_t, size_t, void *, Uint, const Event *, Event *);
    Int (*clEnqueueNDRangeKernel)(Queue, Kernel, Uint, const size_t *, const size_t *, const size_t *, Uint, const Event *, Event *);
    void *(*clEnqueueMapBuffer)(Queue, Memory, Uint, Flags, size_t, size_t, Uint, const Event *, Event *, Int *);
    Int (*clEnqueueUnmapMemObject)(Queue, Memory, void *, Uint, const Event *, Event *);
    Int (*clEnqueueMarkerWithWaitList)(Queue, Uint, const Event *, Event *);
    Int (*clWaitForEvents)(Uint, const Event *);
    Int (*clReleaseEvent)(Event);
    Int (*clFlush)(Queue);
    Int (*clFinish)(Queue);

    bool load() {
#ifdef _WIN32
        const HMODULE library = LoadLibraryA("OpenCL.dll");
        const auto dlsym = [](HMODULE from, const char *name) { return reinterpret_cast<void *>(GetProcAddress(from, name)); };
#else
        void *library = dlopen("libOpenCL.so", RTLD_NOW);
#endif
        const auto find = [&](auto &function, const char *name) {
            return library && (function = reinterpret_cast<std::decay_t<decltype(function)>>(dlsym(library, name)));
        };
#define FIND(name) find(name, #name)
        return FIND(clGetPlatformIDs) && FIND(clGetDeviceIDs) && FIND(clGetDeviceInfo) && FIND(clCreateContext) && FIND(clReleaseContext) &&
            FIND(clCreateCommandQueueWithProperties) && FIND(clReleaseCommandQueue) && FIND(clCreateProgramWithSource) && FIND(clCreateProgramWithBinary) && FIND(clGetProgramInfo) &&
            FIND(clBuildProgram) && FIND(clGetProgramBuildInfo) && FIND(clReleaseProgram) && FIND(clCreateKernel) && FIND(clReleaseKernel) &&
            FIND(clSetKernelArg) && FIND(clCreateBuffer) && FIND(clCreateImage) && FIND(clReleaseMemObject) && FIND(clEnqueueWriteBuffer) && FIND(clEnqueueWriteImage) && FIND(clEnqueueReadImage) &&
            FIND(clEnqueueMapBuffer) && FIND(clEnqueueUnmapMemObject) && FIND(clEnqueueNDRangeKernel) && FIND(clEnqueueMarkerWithWaitList) && FIND(clWaitForEvents) && FIND(clReleaseEvent) && FIND(clFlush) && FIND(clFinish);
#undef FIND
    }
};

}
