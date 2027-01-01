// Sound resampling, free of JNI so the PC test in src/test/cpp can compile it.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

/**
 * Writes frames [first] until [first] + [count] of 16-bit stereo [sound], [frames] long, played [stretch] times slower.
 * Windowed sinc over 32 frames, meant for stretches within a few percent of 1.
 */
inline void resample(const int16_t *sound, int64_t frames, double stretch, int64_t first, int64_t count, int16_t *out) {
    constexpr int reach = 16;
    constexpr double pi = 3.14159265358979323846;
    for (int64_t n = first; n < first + count; n++) {
        const double at = double(n) / stretch;
        const auto base = int64_t(std::floor(at));
        const double fraction = at - double(base);
        const double sine = std::sin(pi * fraction) / pi;
        double sum = 0, left = 0, right = 0;
        for (int i = 1 - reach; i <= reach; i++) {
            const double distance = fraction - i;
            const double window = 1 - distance / reach * (distance / reach);
            const double sinc = std::abs(distance) < 1e-9 ? 1 : (i % 2 ? -sine : sine) / distance;
            const double weight = sinc * window * window;
            const int16_t *frame = sound + 2 * std::clamp<int64_t>(base + i, 0, frames - 1);
            sum += weight;
            left += weight * frame[0];
            right += weight * frame[1];
        }
        for (const double value : {left / sum, right / sum}) *out++ = int16_t(std::lround(std::clamp(value, -32768.0, 32767.0)));
    }
}
