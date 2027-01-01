#include "resample.h"

#include <jni.h>

extern "C" JNIEXPORT void JNICALL
Java_com_ultracam_raw_Resampler_resample(JNIEnv *env, jobject, jobject sound, jlong frames, jdouble stretch,
                                         jlong first, jint count, jobject out) {
    resample(static_cast<const int16_t *>(env->GetDirectBufferAddress(sound)), frames, stretch, first, count,
             static_cast<int16_t *>(env->GetDirectBufferAddress(out)));
}
