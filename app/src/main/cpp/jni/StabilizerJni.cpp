#include <jni.h>

#include <cmath>
#include <ctime>

#include "geometry/Stabilizer.h"

// Gyro video stabilisation (geometry/Stabilizer.h), driven by video/StabilizerSensor.kt.
extern "C" JNIEXPORT void JNICALL Java_com_rawr_camera_video_NativeStabilizer_setEnabled(JNIEnv*, jobject,
                                                                                       jboolean enabled) {
    const bool on = enabled == JNI_TRUE;
    if (rawrcam::geometry::stabilizerEnabled().exchange(on, std::memory_order_relaxed) != on)
        rawrcam::geometry::stabilizerTrack().clear();
}

extern "C" JNIEXPORT void JNICALL Java_com_rawr_camera_video_NativeStabilizer_setLevelHorizon(JNIEnv*, jobject,
                                                                                            jboolean enabled) {
    rawrcam::geometry::stabilizerLevelHorizon().store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL Java_com_rawr_camera_video_NativeStabilizer_push(JNIEnv*, jobject, jlong timeNs,
                                                                                 jfloat pitch, jfloat yaw,
                                                                                 jfloat roll, jfloat rawPitch,
                                                                                 jfloat rawYaw, jfloat rawRoll) {
    if (!std::isfinite(pitch) || !std::isfinite(yaw) || !std::isfinite(roll) || !std::isfinite(rawPitch) ||
        !std::isfinite(rawYaw) || !std::isfinite(rawRoll))
        return;
    rawrcam::geometry::stabilizerTrack().push({int64_t(timeNs), float(pitch), float(yaw), float(roll), float(rawPitch),
                                               float(rawYaw), float(rawRoll)});
}

// Rawr 17U fork: the stabilisation was applied to a recorded frame in the last half second.
extern "C" JNIEXPORT jboolean JNICALL Java_com_rawr_camera_video_NativeStabilizer_applied(JNIEnv*, jobject) {
    const int64_t last = rawrcam::geometry::stabilizerAppliedNs().load(std::memory_order_relaxed);
    if (last == 0) return JNI_FALSE;
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    const int64_t age = int64_t(now.tv_sec) * 1'000'000'000 + now.tv_nsec - last;
    return age >= 0 && age < 500'000'000 ? JNI_TRUE : JNI_FALSE;
}

// Room of the current recording as angles {x, y, roll} (radians); zeros when there is none.
extern "C" JNIEXPORT jfloatArray JNICALL Java_com_rawr_camera_video_NativeStabilizer_room(JNIEnv* env, jobject) {
    const jfloat values[3] = {rawrcam::geometry::stabilizerRoomX().load(std::memory_order_relaxed),
                              rawrcam::geometry::stabilizerRoomY().load(std::memory_order_relaxed),
                              rawrcam::geometry::stabilizerRoomRoll().load(std::memory_order_relaxed)};
    jfloatArray out = env->NewFloatArray(3);
    if (out) env->SetFloatArrayRegion(out, 0, 3, values);
    return out;
}
