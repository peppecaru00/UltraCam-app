#pragma once
#include "prores.h"

#include <string>

/** Kernels that turn pictures into the coefficients prores::Encoder packs, in its order. */
inline std::string proresSource(bool raw) {
    // The picture is given in rows: s4.s7 is the coefficient that changes 4 times across and 7 times down.
    std::string scatter = "#define SCATTER(to, step) ";
    for (int i = 0; i < 64; i++) {
        const int place = (raw ? prores::RAW_SCAN : prores::SCAN)[i];
        scatter += "to[" + std::to_string(i) + "*(step)]=s" + std::to_string(place % 8) + ".s" + std::to_string(place / 8) + ";";
    }
    return scatter + R"(
#define ROWS float8 v0, v1, v2, v3, v4, v5, v6, v7
// The orthonormal cosine transform along the rows' numbers.
#define COSINES { \
    const float8 a0 = v0 + v7, a1 = v1 + v6, a2 = v2 + v5, a3 = v3 + v4, b0 = v0 - v7, b1 = v1 - v6, b2 = v2 - v5, b3 = v3 - v4; \
    const float8 c0 = a0 + a3, c1 = a1 + a2, d0 = a0 - a3, d1 = a1 - a2; \
    v0 = 0.35355339f * (c0 + c1); v4 = 0.35355339f * (c0 - c1); v2 = 0.46193977f * d0 + 0.19134172f * d1; v6 = 0.19134172f * d0 - 0.46193977f * d1; \
    v1 = 0.49039264f * b0 + 0.41573481f * b1 + 0.27778512f * b2 + 0.09754516f * b3; \
    v3 = 0.41573481f * b0 - 0.09754516f * b1 - 0.49039264f * b2 - 0.27778512f * b3; \
    v5 = 0.27778512f * b0 - 0.49039264f * b1 + 0.09754516f * b2 + 0.41573481f * b3; \
    v7 = 0.09754516f * b0 - 0.27778512f * b1 + 0.41573481f * b2 - 0.49039264f * b3; }
#define COLUMN(n) (float8)(v0.s##n, v1.s##n, v2.s##n, v3.s##n, v4.s##n, v5.s##n, v6.s##n, v7.s##n)
#define FLIP { const float8 t0 = COLUMN(0), t1 = COLUMN(1), t2 = COLUMN(2), t3 = COLUMN(3), t4 = COLUMN(4), t5 = COLUMN(5), t6 = COLUMN(6), t7 = COLUMN(7); \
    v0 = t0; v1 = t1; v2 = t2; v3 = t3; v4 = t4; v5 = t5; v6 = t6; v7 = t7; }
#define STORE(to, step, scale) { COSINES FLIP COSINES \
    const short8 s0 = convert_short8_sat_rte(v0 * scale), s1 = convert_short8_sat_rte(v1 * scale), s2 = convert_short8_sat_rte(v2 * scale), s3 = convert_short8_sat_rte(v3 * scale), \
        s4 = convert_short8_sat_rte(v4 * scale), s5 = convert_short8_sat_rte(v5 * scale), s6 = convert_short8_sat_rte(v6 * scale), s7 = convert_short8_sat_rte(v7 * scale); \
    SCATTER(to, step) }
)" + (raw ? R"(
constant sampler_t smooth = CLK_NORMALIZED_COORDS_TRUE | CLK_ADDRESS_CLAMP_TO_EDGE | CLK_FILTER_LINEAR;

// The opposite of the curve a decoder undoes: 16 steps for each of the darkest values, and half as many each time they double.
float8 bent(float8 v) {
    v = clamp(v, 0.0f, 65535.0f);
    return select(v * 16.0f, 8192.0f + convert_float8(as_int8(v) - as_int(512.0f)) * (8192.0f / 8388608.0f), isgreaterequal(v, (float8)(512.0f))) - 32768.0f;
}

// One work item takes one colour of 16 x 16 pixels. [size] is of the filled part of the RAW buffer, [light] what brings its values to 16 bits.
kernel void bayer(global const ushort *raw, int stride, int2 size, int2 corner, float4 black, float light, read_only image2d_t map, float4 mapPlace,
                  global const int4 *parts, global short *out) {
    const int block = get_global_id(0), line = get_global_id(1) / 4, colour = get_global_id(1) % 4;
    const int right = colour == 1 || colour == 2, down = colour == 0 || colour == 2; // green, green, blue, red, as they are packed
    const int odd = corner.x & 1, x = min(corner.x - odd + block * 16, (size.x - 16 - odd) & ~1) + odd, y = corner.y + line * 16 + down;
    const int4 part = parts[block];
#define SHADE(i, j) dot(read_imagef(map, smooth, mapPlace.xy + mapPlace.zw * (float2)(x + i, y + j)), pick)
    const float4 pick = colour == 3 ? (float4)(1, 0, 0, 0) : colour == 2 ? (float4)(0, 0, 0, 1) : (float4)(0, 0.5f, 0.5f, 0);
    const float a = SHADE(0, 0), b = SHADE(16, 0), c = SHADE(0, 16), d = SHADE(16, 16), dark = black.x;
    const float8 across = (float8)(0, 1, 2, 3, 4, 5, 6, 7) * 0.125f + 0.0625f * right, above = a + (b - a) * across, below = c + (d - c) * across;
    ROWS;
#define LOAD(n) { const int at = min(y + 2 * n, size.y - 2 + ((y + size.y) & 1)); const ushort16 v = vload16(0, raw + at * stride + x); \
        v##n = bent((convert_float8(right ? v.odd : v.even) - dark) * mix(above, below, (n * 2 + down) * 0.0625f) * light + 256.0f); }
    LOAD(0) LOAD(1) LOAD(2) LOAD(3) LOAD(4) LOAD(5) LOAD(6) LOAD(7)
    global short *to = out + (line * ACROSS + part.x) * 256 + colour * part.y * 64 + block - part.x;
    STORE(to, part.y, 0.125f)
}
)" : R"(
#define PLANE global const ushort *plane, int stride, int chromaStart, global const int4 *parts, global short *out
#define LINE(n) min(y + n, HEIGHT - 1) * stride
#define EACH(LOAD) LOAD(0) LOAD(1) LOAD(2) LOAD(3) LOAD(4) LOAD(5) LOAD(6) LOAD(7)

kernel void brightness8(PLANE) {
    const int column = get_global_id(0), row = get_global_id(1), y = row * 8;
    const int4 part = parts[column / 2];
    ROWS;
#define LOAD(n) v##n = convert_float8(vload8(column, plane + LINE(n))) * (1 / 128.0f) - 256.0f;
    EACH(LOAD)
#undef LOAD
    global short *to = out + (row / 2 * ACROSS + part.x) * BLOCKS * 64 + (column / 2 - part.x) * 4 + row % 2 * 2 + column % 2;
    STORE(to, part.y * 4, 8.0f)
}

// Every second work item takes the other colour of the same place.
kernel void colours8(PLANE) {
    const int item = get_global_id(0), red = item % 2, column = item / 2, row = get_global_id(1), y = row * 8;
    plane += chromaStart;
    ROWS;
#if BLOCKS == 8
    const int4 part = parts[column];
#define LOAD(n) { const ushort16 v = vload16(column, plane + LINE(n)); v##n = convert_float8(red ? v.odd : v.even) * (1 / 128.0f) - 256.0f; }
    EACH(LOAD)
    global short *to = out + (row / 2 * ACROSS + part.x) * 512 + (4 + 2 * red) * part.y * 64 + (column - part.x) * 2 + row % 2;
    STORE(to, part.y * 2, 8.0f)
#else
    // Between two colours that were measured lies their mean.
    const int4 part = parts[column / 2];
    const bool last = column == ACROSS * 2 - 1;
#define LOAD(n) { const ushort16 two = vload16(0, plane + LINE(n) + column * 8 - 8 * last); const ushort8 v = red ? two.odd : two.even; \
        const float4 here = convert_float4(last ? v.hi : v.lo); const float next = last ? here.s3 : convert_float(v.s4); \
        v##n.even = here; v##n.odd = 0.5f * (here + (float4)(here.s123, next)); v##n = v##n * (1 / 128.0f) - 256.0f; }
    EACH(LOAD)
    global short *to = out + (row / 2 * ACROSS + part.x) * 768 + (4 + 4 * red) * part.y * 64 + (column / 2 - part.x) * 4 + column % 2 * 2 + row % 2;
    STORE(to, part.y * 4, 8.0f)
#endif
}
)");
}
