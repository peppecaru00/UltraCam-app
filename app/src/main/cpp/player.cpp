#include "player.h"

#include <android/hardware_buffer_jni.h>
#include <jni.h>
#include <memory>
#include <sys/resource.h>

/** Leaves two cores for the interface and the sound. */
static constexpr int kThreads = 6;

/** 0 when the file isn't one of ours. [curve] has Player::CURVE values. The file stays open for as long as this is used. */
extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_clips_ProresReader_open(JNIEnv *env, jobject, jint file, jfloatArray curve) {
    float values[prores::Player::CURVE];
    if (env->GetArrayLength(curve) != prores::Player::CURVE) return 0;
    env->GetFloatArrayRegion(curve, 0, prores::Player::CURVE, values);
    // Its threads start with the priority of this one. With an ordinary one a RAW picture takes 3 % longer, more while other apps are busy.
    const int before = getpriority(PRIO_PROCESS, 0);
    setpriority(PRIO_PROCESS, 0, -8);
    auto player = std::make_unique<prores::Player>(file, kThreads, values);
    setpriority(PRIO_PROCESS, 0, before);
    return player->open() ? reinterpret_cast<jlong>(player.release()) : 0;
}

/** In the order of ProresPictures. */
extern "C" JNIEXPORT jintArray JNICALL Java_com_ultracam_clips_ProresReader_facts(JNIEnv *env, jobject, jlong player) {
    const auto &f = reinterpret_cast<prores::Player *>(player)->facts;
    const jint all[] = {f.width, f.height, f.rotation, f.fps, f.kind, f.frames, f.milliseconds, f.across, f.down, f.wide, f.sound};
    const jintArray out = env->NewIntArray(std::size(all));
    env->SetIntArrayRegion(out, 0, std::size(all), all);
    return out;
}

extern "C" JNIEXPORT jint JNICALL Java_com_ultracam_clips_ProresReader_frameAt(JNIEnv *, jobject, jlong player, jlong ms) { return reinterpret_cast<prores::Player *>(player)->frameAt(ms); }

/** False when the picture is damaged. */
extern "C" JNIEXPORT jboolean JNICALL Java_com_ultracam_clips_ProresReader_draw(JNIEnv *env, jobject, jlong player, jint frame, jobject into) {
    auto *it = reinterpret_cast<prores::Player *>(player);
    AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, into);
    AHardwareBuffer_Desc about;
    AHardwareBuffer_describe(buffer, &about);
    void *to;
    if (int(about.width) < it->facts.across || int(about.height) < it->facts.down || AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &to)) return false;
    const bool good = it->draw(frame, static_cast<uint8_t *>(to), size_t(about.stride) * 4);
    AHardwareBuffer_unlock(buffer, nullptr);
    return good;
}

/** Fills the direct buffer [into] as Player::values does. */
extern "C" JNIEXPORT jboolean JNICALL Java_com_ultracam_clips_ProresReader_values(JNIEnv *env, jobject, jlong player, jint frame, jobject into) {
    auto *it = reinterpret_cast<prores::Player *>(player);
    return env->GetDirectBufferCapacity(into) >= jlong(it->facts.width) * it->facts.height * 4 && it->values(frame, static_cast<uint16_t *>(env->GetDirectBufferAddress(into)));
}

extern "C" JNIEXPORT jlong JNICALL Java_com_ultracam_clips_ProresReader_timeOf(JNIEnv *, jobject, jlong player, jint frame) { return reinterpret_cast<prores::Player *>(player)->timeOf(frame); }

/** Where the sound starts in the file and how many samples it has. */
extern "C" JNIEXPORT jlongArray JNICALL Java_com_ultracam_clips_ProresReader_sound(JNIEnv *env, jobject, jlong player) {
    const auto [at, samples] = reinterpret_cast<prores::Player *>(player)->sound;
    const jlong all[] = {jlong(at), jlong(samples)};
    const jlongArray out = env->NewLongArray(2);
    env->SetLongArrayRegion(out, 0, 2, all);
    return out;
}

extern "C" JNIEXPORT void JNICALL Java_com_ultracam_clips_ProresReader_close(JNIEnv *, jobject, jlong player) { delete reinterpret_cast<prores::Player *>(player); }
