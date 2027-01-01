// player_test movie.mov out.ppm [frame] [repeat]: writes what player.h shows of a movie, for check_prores.py. RAW gets a square root as its curve.
#include "player.h"

#include <chrono>
#include <cstdio>
#include <fcntl.h>

int main(int n, char **a) {
#ifdef _WIN32
    const int file = _open(a[1], _O_RDONLY | _O_BINARY);
#else
    const int file = open(a[1], O_RDONLY);
#endif
    float curve[prores::Player::CURVE];
    for (int i = 0; i < prores::Player::CURVE; i++) curve[i] = std::sqrt(std::max(std::bit_cast<float>(0x3c800000 + (i << 18)) - 0.0625f, 0.0f));
    prores::Player player(file, 6, curve);
    if (!player.open()) { puts("not ours"); return 1; }
    const auto &f = player.facts;
    std::vector<uint8_t> all(size_t(f.across) * size_t(f.down) * 4);
    const int repeat = n > 4 ? atoi(a[4]) : 1;
    const auto from = std::chrono::steady_clock::now();
    bool good = true;
    for (int i = 0; i < repeat; i++) good &= player.draw(n > 3 ? atoi(a[3]) : 0, all.data(), size_t(f.across) * 4);
    const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - from).count() / repeat;
    if (repeat > 1) printf("%.1f ms each, ", ms);
    printf("%d x %d turned %d, %d fps, kind %d, %d pictures in %d ms, %s, %s, the last one at %d%s\n", f.width, f.height, f.rotation, f.fps, f.kind, f.frames, f.milliseconds,
           f.wide ? "BT.2020" : "Rec.709", f.sound ? "sound" : "silent", player.frameAt(f.milliseconds), good ? "" : ", DAMAGED");
    if (f.kind < 4) {
        std::vector<uint16_t> codes(size_t(f.width) * size_t(f.height) * 2);
        good &= player.values(n > 3 ? atoi(a[3]) : 0, codes.data());
        FILE *values = fopen((std::string(a[2]) + ".values").c_str(), "wb");
        fwrite(codes.data(), 2, codes.size(), values);
        fclose(values);
    }
    FILE *out = fopen(a[2], "wb");
    fprintf(out, "P6 %d %d 255\n", f.across, f.down);
    for (size_t i = 0; i < all.size(); i += 4) fwrite(&all[i], 1, 3, out);
    return fclose(out) || !good;
}
