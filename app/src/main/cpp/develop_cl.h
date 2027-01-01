// First half of developer.cpp's program for the graphics chip: from RAW to colours in the clip's curve.
#pragma once

inline const char *const kDevelop = R"(
// RAW columns are worked on side by side, so every pattern below is fixed when this is compiled.
#if SCALE == 1
typedef float4 Columns; typedef float8 Row;
#define LOAD(p) convert_float8(vload8(0, p))
#define REACH 3
#define SPAN 8
#define LEFT2(v) v.s0123
#define LEFT(v) v.s1234
#define MIDDLE(v) v.s2345
#define RIGHT(v) v.s3456
#define RIGHT2(v) v.s4567
#define EVEN_ODD(a, b) (float8)(b, a, b, a, b, a, b, a)
#define PICK(even, odd) (Columns)(odd.s0, even.s1, odd.s2, even.s3)
#else
typedef float8 Columns; typedef float16 Row;
#define LOAD(p) convert_float16(vload16(0, p))
#define REACH 4
#define SPAN 16
#define LEFT2(v) v.s01234567
#define LEFT(v) v.s12345678
#define MIDDLE(v) v.s23456789
#define RIGHT(v) v.s3456789a
#define RIGHT2(v) v.s456789ab
#define EVEN_ODD(a, b) (float16)(a, b, a, b, a, b, a, b, a, b, a, b, a, b, a, b)
#define PICK(even, odd) (Columns)(even.s0, odd.s1, even.s2, odd.s3, even.s4, odd.s5, even.s6, odd.s7)
#endif
#if RED_X == 0
#define RED_OTHER(a, b) EVEN_ODD(a, b)
#define PICK_RED(red, other) PICK(red, other)
#else
#define RED_OTHER(a, b) EVEN_ODD(b, a)
#define PICK_RED(red, other) PICK(other, red)
#endif

typedef struct { Columns r, g, b; } Colours;
#if SCALE == 1
#define TOTAL(v) dot((v).lo + (v).hi, (float4)(1.0f))
#else
#define TOTAL(v) dot((v).lo.lo + (v).lo.hi + (v).hi.lo + (v).hi.hi, (float4)(1.0f))
#endif

constant sampler_t smooth = CLK_NORMALIZED_COORDS_TRUE | CLK_ADDRESS_CLAMP_TO_EDGE | CLK_FILTER_LINEAR;

// The 5x5 filters of Malvar, He and Cutler (2004). The three colours are already white balanced, so grey detail is
// equal in all of them and each can take it from its neighbours.
Colours demosaic(Row up2, Row up, Row here, Row down, Row down2, bool redRow) {
    const Columns c = MIDDLE(here), ns = MIDDLE(up) + MIDDLE(down), we = LEFT(here) + RIGHT(here);
    const Columns nn = MIDDLE(up2) + MIDDLE(down2), ww = LEFT2(here) + RIGHT2(here);
    const Columns corners = LEFT(up) + RIGHT(up) + LEFT(down) + RIGHT(down);
    const Columns green = 0.5f * c + 0.25f * (ns + we) - 0.125f * (nn + ww);
    const Columns opposite = 0.75f * c + 0.25f * corners - 0.1875f * (nn + ww);
    const Columns beside = 0.625f * c + 0.5f * we - 0.125f * (corners + ww) + 0.0625f * nn;
    const Columns above = 0.625f * c + 0.5f * ns - 0.125f * (corners + nn) + 0.0625f * ww;
    Colours out;
    if (redRow) { out.r = PICK_RED(c, beside); out.g = PICK_RED(green, c); out.b = PICK_RED(opposite, above); }
    else { out.r = PICK_RED(above, opposite); out.g = PICK_RED(c, green); out.b = PICK_RED(beside, c); }
    return out;
}

#if CURVE == 1
// logC3 in Curves.kt, with the logarithm to base 2. Noise below -0.017 is cut off at 0, as ARRI's own full range does.
float4 code(float4 light) {
    const float4 upper = 0.07441161f * native_log2(5.555556f * max(light, 0.010591f) + 0.052272f) + 0.385537f;
    return clamp(select(5.367655f * light + 0.092809f, upper, isgreater(light, (float4)(0.010591f))), 0.0f, 1.0f);
}
#else
// The upper part starts where the lower one ends, like oLog2 in OLog2.kt. Above 8 it bends, like record() in Curves.kt.
float4 code(float4 light) {
    light = select(light, 12.0f - 4.0f * native_exp((8.0f - light) * 0.25f), isgreater(light, (float4)(8.0f)));
    const float4 upper = max(0.08550479f * native_log2(max(light, 0.006f) + 0.00964052f) + 0.69336945f, 0.18418888f);
    const float4 low = max(light + 0.05641088f, 0.0f);
    return min(select(47.28711236f * low * low, upper, isgreaterequal(light, (float4)(0.006f))), 1.0f);
}
#endif

// BT.2020
#define KR 0.2627f
#define KB 0.0593f

// Two pixels and the one before them (r, g, b hold one colour of all three): two brightness values and one colour,
// which sits on the first of the two and so is taken evenly from both sides of it. Returns the mean of the two.
float put(write_only image2d_t luma, write_only image2d_t chroma, int2 at, float4 r, float4 g, float4 b, float most, float3 light, float3 toRed, float3 toGreen, float3 toBlue, float3 lost) {
    // Green fills the sensor first, at 1. Red and blue go on up to [most], and tell how bright green would have been.
    r = min(r, most); b = min(b, most);
    g = mix(g, clamp(0.5f * (r + b), min(g, most), most), smoothstep(0.92f, 1.0f, g));
    // Where all are full the colour is lost. Lens shading differs a little between them and would give it one.
    const float4 full = smoothstep(0.92f * most, most, min(r, min(g, b)));
    const float even = max(light.x, max(light.y, light.z));
    r *= mix((float4)(light.x), (float4)(even), full); g *= mix((float4)(light.y), (float4)(even), full); b *= mix((float4)(light.z), (float4)(even), full);
    const float4 red = code(toRed.x * r + toRed.y * g + toRed.z * b) + lost.x, green = code(toGreen.x * r + toGreen.y * g + toGreen.z * b) + lost.y,
           blue = code(toBlue.x * r + toBlue.y * g + toBlue.z * b) + lost.z;
    const float4 y = KR * red + (1 - KR - KB) * green + KB * blue, middle = (float4)(0.25f, 0.5f, 0.25f, 0.0f);
    const float2 colour = (float2)(dot(blue - y, middle) / (2 - 2 * KB), dot(red - y, middle) / (2 - 2 * KR));
    write_imagef(luma, at, (float4)(y.s1, 0.0f, 0.0f, 1.0f));
    write_imagef(luma, at + (int2)(1, 0), (float4)(y.s2, 0.0f, 0.0f, 1.0f));
    write_imagef(chroma, (int2)(at.x / 2, at.y), (float4)(colour + 0.5f, 0.0f, 1.0f));
    return 0.5f * (y.s1 + y.s2);
}

// What is left of the noise of a sensor value after developing.
#ifdef GLANCE
#define REST ((float3)(5.0f, 3.0f, 5.0f) / (SCALE * SCALE))
#else
#define REST (SCALE == 1 ? 0.67f : 0.36f)
#endif

// The curve takes more from a pixel that noise made darker than it gives to one that noise made brighter. So noise darkens the shadows, by almost
// half a stop at the highest ISO, and tints them, because red and blue have more of it. No mean of pixels or pictures brings that back. This is
// how much it is around a place: what the curve makes of the [mean] light less what it makes of it with noise, on average. A sensor value
// varies by [shot] times itself and [floors]; [left] of that is there after developing.
float3 darkened(float3 mean, float3 light, float3 shot, float3 floors, float3 left, float3 toRed, float3 toGreen, float3 toBlue) {
    const float3 varies = left * light * light * (shot * max(mean, 0.0f) + floors), lit = light * mean, here = (float3)(dot(toRed, lit), dot(toGreen, lit), dot(toBlue, lit));
    // Gauss and Hermite's four places stand for all that noise can do.
#define NOISY(to, at) dot(code(at + native_sqrt(dot(to * to, varies)) * (float4)(0.7419638f, -0.7419638f, 2.3344142f, -2.3344142f)), (float4)(0.4541241f, 0.4541241f, 0.0458759f, 0.0458759f))
    return code((float4)(here, 0.0f)).xyz - (float3)(NOISY(toRed, here.x), NOISY(toGreen, here.y), NOISY(toBlue, here.z));
}

// Past the edges the picture is mirrored around its last pixel, which keeps the colours in step.
int inside(int i, int size) { return i < 0 ? -i : i >= size ? 2 * (size - 1) - i : i; }

// The RAW values from (x, y) on.
Row values(global const ushort *raw, int stride, int2 size, int x, int y) {
    global const ushort *line = raw + inside(y, size.y) * stride;
    if (x >= 0 && x + SPAN <= size.x) return LOAD(line + x);
    ushort edge[SPAN];
    for (int i = 0; i < SPAN; i++) edge[i] = line[inside(x + i, size.x)];
    return LOAD(edge);
}

// One work item takes two RAW rows and makes two pixels of each, or two pixels of both when SCALE is 2.
kernel void develop(global const ushort *raw, int rawStride, int2 rawSize, write_only image2d_t luma, write_only image2d_t chroma,
                    int left, int top, float black, float uneven, float most, float3 gains, float3 toRed, float3 toGreen, float3 toBlue, read_only image2d_t map, float4 mapPlace, float3 shot, float3 floors, write_only image2d_t small, write_only image2d_t seen) {
    const int X = get_global_id(0) * 2, line = get_global_id(1) * 2, x = left + X * SCALE, y = top + line;
    const Row redGains = RED_OTHER(gains.x, gains.y), blueGains = RED_OTHER(gains.y, gains.z);
#define NUMBER(n) ((y - 2 + n) & 5)
#define ROW(n) (values(raw, rawStride, rawSize, x - REACH, y - 2 + n) - (black + uneven * ((NUMBER(n) == 0) - (NUMBER(n) == 4))))
#if RED_Y == 0
    const Row evenGains = redGains, oddGains = blueGains;
#else
    const Row evenGains = blueGains, oddGains = redGains;
#endif
    const Row v0 = ROW(0) * evenGains, v1 = ROW(1) * oddGains,
              v2 = ROW(2) * evenGains, v3 = ROW(3) * oddGains,
              v4 = ROW(4) * evenGains, v5 = ROW(5) * oddGains;
    const Colours a = demosaic(v0, v1, v2, v3, v4, RED_Y == 0), b = demosaic(v1, v2, v3, v4, v5, RED_Y == 1);

    const float4 shade = read_imagef(map, smooth, mapPlace.xy + mapPlace.zw * (float2)(x + SCALE, y + 1));
    const float3 light = (float3)(shade.x, 0.5f * (shade.y + shade.z), shade.w);
    const Row even = v0 + v2 + v4, odd = v1 + v3 + v5, isRed = RED_OTHER(1.0f, 0.0f), isBlue = 1.0f - isRed;
#if RED_Y == 0
    const float3 around = (float3)(TOTAL(even * isRed), 0.5f * (TOTAL(even * isBlue) + TOTAL(odd * isRed)), TOTAL(odd * isBlue)) / (1.5f * SPAN);
#else
    const float3 around = (float3)(TOTAL(odd * isRed), 0.5f * (TOTAL(odd * isBlue) + TOTAL(even * isRed)), TOTAL(even * isBlue)) / (1.5f * SPAN);
#endif
#ifdef CLEAN
    const float3 lost = 0.0f; // raise makes up for it when more is known
    if (!((X | line / SCALE) & 3)) write_imagef(seen, (int2)(X, line / SCALE) / 4, (float4)(around, 1.0f));
#else
    const float3 lost = darkened(around, light, shot, floors, REST, toRed, toGreen, toBlue);
#endif
#define PUT(row, r, g, b) put(luma, chroma, (int2)(X, row), r, g, b, most, light, toRed, toGreen, toBlue, lost)
#if SCALE == 1
    const float two = PUT(line, a.r, a.g, a.b) + PUT(line + 1, b.r, b.g, b.b);
#ifdef FOLLOW
    write_imagef(small, (int2)(X, line) / 2, (float4)(0.5f * two, 0.0f, 0.0f, 1.0f)); // the brightness at half the size
#endif
#else
    const Colours s = {a.r + b.r, a.g + b.g, a.b + b.b};
#define MEAN(v) (0.25f * (v.s0246 + v.s1357))
    PUT(line / 2, MEAN(s.r), MEAN(s.g), MEAN(s.b));
#endif
}

// The mean colour of the SCALE x SCALE values from (x, y) on.
float3 mean(global const ushort *raw, int stride, int x, int y, float black, float uneven, float3 gains) {
    float2 even = 0.0f, odd = 0.0f;
    for (int row = y; row < y + SCALE; row += 2) {
        const float dark = black + uneven * (((row & 5) == 0) - ((row & 5) == 4));
        for (int column = x; column < x + SCALE; column += 2) {
            even += convert_float2(vload2(0, raw + row * stride + column)) - dark;
            odd += convert_float2(vload2(0, raw + (row + 1) * stride + column)) - black;
        }
    }
#if RED_Y == 1
    const float2 swap = even; even = odd; odd = swap;
#endif
#if RED_X == 1
    even = even.yx; odd = odd.yx;
#endif
    return (float3)(even.x, 0.5f * (even.y + odd.x), odd.y) * gains * (4.0f / (SCALE * SCALE));
}

// For the viewfinder, in a fraction of the time: every pixel is only the mean of the values it covers. One work item makes two.
kernel void glance(global const ushort *raw, int rawStride, int2 rawSize, write_only image2d_t luma, write_only image2d_t chroma,
                   int left, int top, float black, float uneven, float most, float3 gains, float3 toRed, float3 toGreen, float3 toBlue, read_only image2d_t map, float4 mapPlace, float3 shot, float3 floors, write_only image2d_t small, write_only image2d_t seen) {
    const int X = get_global_id(0) * 2, line = get_global_id(1), x = left + X * SCALE, y = top + line * SCALE;
#define AT(column) mean(raw, rawStride, column, y, black, uneven, gains)
    const float3 before = AT(x < SCALE ? x : x - SCALE), first = AT(x), second = AT(x + SCALE);
    const float4 shade = read_imagef(map, smooth, mapPlace.xy + mapPlace.zw * (float2)(x + SCALE, y + SCALE / 2));
    const float3 light = (float3)(shade.x, 0.5f * (shade.y + shade.z), shade.w);
#ifdef CLEAN
    const float3 lost = 0.0f;
    if (!((X | line) & 3)) {
#define FROM(column, row) mean(raw, rawStride, x + (column) * SCALE, y + (row) * SCALE, black, uneven, gains)
        write_imagef(seen, (int2)(X, line) / 4, (float4)(0.25f * (first + FROM(2, 1) + FROM(0, 2) + FROM(2, 3)), 1.0f));
    }
#else
    const float3 lost = darkened((before + first + second) / 3.0f, light, shot, floors, REST, toRed, toGreen, toBlue);
#endif
    PUT(line, (float4)(before.x, first.x, second.x, 0.0f), (float4)(before.y, first.y, second.y, 0.0f), (float4)(before.z, first.z, second.z, 0.0f));
}
)";
