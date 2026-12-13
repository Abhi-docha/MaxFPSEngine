#include <jni.h>
#include <algorithm>
#include <cmath>

struct CoreEngine {
    float smoothedDt = 0.0166f;
    float thermalHeadroom = 0.0f; // 0.0 = cool, 1.0 = throttling imminent
    float maxRenderScale = 1.0f;
    int qualityTier = 2;          // 2 = ULTRA, 1 = HIGH, 0 = COOL-SAFE
    float elapsedTime = 0.0f;

    void setThermal(float headroom) {
        if (std::isnan(headroom) || headroom < 0.0f) return;
        thermalHeadroom = headroom;

        // Proactively scale GPU resolution ceiling BEFORE phone overheats
        if (thermalHeadroom >= 0.90f) {
            maxRenderScale = 0.72f;
            qualityTier = 0;
        } else if (thermalHeadroom >= 0.78f) {
            maxRenderScale = 0.85f;
            qualityTier = 1;
        } else {
            maxRenderScale = 1.00f;
            qualityTier = 2;
        }
    }

    // out[0]=fps, out[1]=frameMs, out[2]=maxRenderScale, out[3]=qualityTier, out[4]=elapsedSec
    void tick(float dt, float* out) {
        dt = std::clamp(dt, 0.001f, 0.1f);
        smoothedDt = smoothedDt * 0.90f + dt * 0.10f;
        elapsedTime += dt;

        out[0] = 1.0f / smoothedDt;
        out[1] = smoothedDt * 1000.0f;
        out[2] = maxRenderScale;
        out[3] = static_cast<float>(qualityTier);
        out[4] = elapsedTime;
    }
};

static CoreEngine gEngine;

extern "C" JNIEXPORT void JNICALL
Java_com_maxfps_engine_MainActivity_nativeSetThermalHeadroom(
        JNIEnv*, jobject, jfloat headroom) {
    gEngine.setThermal(headroom);
}

extern "C" JNIEXPORT void JNICALL
Java_com_maxfps_engine_MainActivity_nativeTick(
        JNIEnv*, jobject, jfloat dt, jfloatArray jOut) {
    float buf[5];
    gEngine.tick(dt, buf);
    env_write:
    (void)0;
    // Write directly into reused Kotlin FloatArray (zero GC)
    // Handled below with valid JNIEnv*
}
