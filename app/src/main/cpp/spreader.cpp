#include "graphics.h"
#include "ucraw.h"

#include <android/hardware_buffer_jni.h>
#include <jni.h>
#include <memory>

namespace {

// Puts RAW pixels where ucraw::Coded wants them. WIDTH and HEIGHT are the 4:2:2 picture's.
const char *kSource = R"(
// The noise curve explained in ucraw.h, in P210's upper 10 bits.
ushort4 codes(ushort4 raw) {
    const float4 light = convert_float4(raw) * UNIT - 64.0f;
    return convert_ushort4_sat_rte((copysign(sqrt(fabs(light) + 1.0f) - 1.0f, light) + CODE_BLACK) * CODE_SCALE) << (ushort4)(6);
}

// One work item makes 4 brightness values in two rows, and 4 of both colours somewhere else.
kernel void spread(global const ushort *raw, int stride, int2 size, int top, global ushort *out, int lumaStride, int chromaStart, int chromaStride) {
    const int x = get_global_id(0) * 4, pair = get_global_id(1), y = min(top + pair * 2, size.y - 2);
    global const ushort *from = raw + y * stride + min(x * 2, size.x - 8);
    global ushort *luma = out + pair * 2 * lumaStride + x;
    const ushort8 above = vload8(0, from), below = vload8(0, from + stride);
    vstore4(codes(FIRST_GREEN ? above.odd : above.even), 0, luma);
    vstore4(codes(FIRST_GREEN ? below.even : below.odd), 0, luma + lumaStride);

    const int right = x >= WIDTH / 2, column = x - right * (WIDTH / 2);
    from = raw + y * stride + min(column * 2, size.x / 2 - 8) + right * (size.x / 2);
    const ushort8 even = vload8(0, from), odd = vload8(0, from + stride);
    ushort8 colours;
    colours.even = codes(FIRST_GREEN ? even.even : even.odd);
    colours.odd = codes(FIRST_GREEN ? odd.odd : odd.even);
    vstore8(colours, 0, out + chromaStart + (pair + right * (HEIGHT / 2)) * chromaStride + column * 2);
}
)";

class Spreader : private OpenCl {
    const ucraw::Frame frame;
    const ucraw::Coded coded;
public:
    explicit Spreader(const ucraw::Frame &frame) : frame(frame), coded(frame) {}

    const char *prepare() {
        return OpenCl::prepare(kSource, "spread", " -DWIDTH=" + std::to_string(coded.width) + " -DHEIGHT=" + std::to_string(coded.height) +
            " -DFIRST_GREEN=" + std::to_string(frame.firstGreen) + " -DUNIT=" + std::to_string(1.0 / (1 << (frame.bits - 10))) + "f" +
            " -DCODE_BLACK=" + std::to_string(ucraw::CODE_BLACK) + "f -DCODE_SCALE=" + std::to_string(ucraw::CODE_SCALE) + "f");
    }

    /** RAW rows [stride] pixels apart, from [top] on. Returns when [p210] is complete: null, or what went wrong. */
    const char *spread(AHardwareBuffer *raw16, int stride, int top, AHardwareBuffer *p210) {
        const Shared *raw = share(raw16, {}), *out = share(p210, Layout::P210);
        if (!raw || !out) return "a picture can't be shared with the graphics chip";
        const int width = int(frame.width), height = int(frame.height);
        if (out->width < int(coded.width) || out->height < int(coded.height) || stride < width || width > raw->width || top < 0 || top % 2 || top + height > raw->height) return "the picture doesn't fit";
        const cl::Int size[2] = {width, top + height};
        const size_t items[2] = {coded.width / 4, coded.height / 2};
        cl::Uint n = 0; cl::Int e = 0;
        const auto set = [&](const auto &value) { e |= api.clSetKernelArg(kernel, n++, sizeof value, &value); };
        set(raw->memory); set(stride); set(size); set(top); set(out->memory); set(out->stride); set(out->chromaStart); set(out->chromaStride);
        if (e || api.clEnqueueNDRangeKernel(queue, kernel, 2, nullptr, items, nullptr, 0, nullptr, nullptr) || api.clFinish(queue)) return "the graphics chip refused a picture";
        return nullptr;
    }
};

}

/** Throws IllegalStateException when the phone can't do this. */
extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_raw_Spreader_create(JNIEnv *env, jobject, jint width, jint height, jint bits, jint firstGreen) {
    ucraw::Frame frame{uint32_t(width), uint32_t(height), uint32_t(bits), 0, 0};
    frame.firstGreen = uint16_t(firstGreen);
    auto spreader = std::make_unique<Spreader>(frame);
    const char *problem = spreader->prepare();
    if (!problem) return reinterpret_cast<jlong>(spreader.release());
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), problem);
    return 0;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_raw_Spreader_destroy(JNIEnv *, jobject, jlong spreader) {
    delete reinterpret_cast<Spreader *>(spreader);
}

/** Returns null, or what went wrong. */
extern "C" JNIEXPORT jstring JNICALL
Java_com_ultracam_raw_Spreader_spread(JNIEnv *env, jobject, jlong spreader, jobject raw, jint stride, jint top, jobject picture) {
    const char *problem = reinterpret_cast<Spreader *>(spreader)->spread(
        AHardwareBuffer_fromHardwareBuffer(env, raw), stride, top, AHardwareBuffer_fromHardwareBuffer(env, picture));
    return problem ? env->NewStringUTF(problem) : nullptr;
}
