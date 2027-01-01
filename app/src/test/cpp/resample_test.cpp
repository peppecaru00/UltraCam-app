// PC test for resample.h:
//   g++ -std=c++17 -O2 -Wall -Wextra -Werror -static -I app/src/main/cpp app/src/test/cpp/resample_test.cpp -o resample_test.exe
#include "resample.h"

#include <cstdio>
#include <vector>

int main() {
    const struct { double hertz, stretch; } cases[] = {{1000, 0.9958}, {10000, 0.9958}, {10000, 1.0012}, {440, 1}};
    for (const auto &c : cases) {
        const auto tone = [&](double at) { return 20000 * std::sin(2 * 3.14159265358979323846 * c.hertz * at / 48000); };
        const int frames = 9600, wanted = 9500;
        std::vector<int16_t> sound(2 * frames), out(2 * wanted);
        for (int n = 0; n < frames; n++) sound[2 * n] = int16_t(std::lround(tone(n))), sound[2 * n + 1] = 1000;
        // In two parts, the way long recordings are done.
        resample(sound.data(), frames, c.stretch, 0, 4000, out.data());
        resample(sound.data(), frames, c.stretch, 4000, wanted - 4000, out.data() + 2 * 4000);
        double worst = 0;
        for (int n = 50; n < 9400; n++) {
            worst = std::max(worst, std::abs(tone(n / c.stretch) - out[2 * n]));
            if (out[2 * n + 1] != 1000) return printf("FAIL: channels mixed at %d\n", n), 1;
        }
        printf("%5.0f Hz stretched by %.4f: largest error %.1f of 20000\n", c.hertz, c.stretch, worst);
        if (worst > 40) return puts("FAIL"), 1;
    }
    puts("resampling OK");
}
