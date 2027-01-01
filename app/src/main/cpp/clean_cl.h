// Second half of developer.cpp's program: finds how the picture moved since the one before, takes the noise out along that
// movement, and stores the result the way the encoder or the screen wants it.
#pragma once

inline const char *const kClean = R"(
constant sampler_t exact = CLK_NORMALIZED_COORDS_FALSE | CLK_ADDRESS_CLAMP_TO_EDGE | CLK_FILTER_NEAREST;
constant sampler_t between = CLK_NORMALIZED_COORDS_FALSE | CLK_ADDRESS_CLAMP_TO_EDGE | CLK_FILTER_LINEAR;

// Keys' cubic, which keeps details where a pixel comes from between others. The four corners hardly count and are left out.
// A cleaned picture is read like this again and again, so a little sharper than Catmull-Rom, whose -0.5 would blur it.
#define KEYS -0.6f
float cubic(read_only image2d_t in, float2 at) {
    const float2 whole = floor(at - 0.5f) + 0.5f, f = at - whole;
    const float2 g = 1.0f - f, before = KEYS * f * g * g, one = 1.0f + f * f * ((KEYS + 2.0f) * f - (KEYS + 3.0f)), two = 1.0f + g * g * ((KEYS + 2.0f) * g - (KEYS + 3.0f)), after = KEYS * g * f * f;
    const float2 middle = one + two, place = whole + two / middle, first = whole - 1.0f, last = whole + 2.0f;
    const float up = middle.x * before.y, left = before.x * middle.y, here = middle.x * middle.y, right = after.x * middle.y, down = middle.x * after.y;
    return (read_imagef(in, between, (float2)(place.x, first.y)).x * up + read_imagef(in, between, (float2)(first.x, place.y)).x * left + read_imagef(in, between, place).x * here +
            read_imagef(in, between, (float2)(last.x, place.y)).x * right + read_imagef(in, between, (float2)(place.x, last.y)).x * down) / (up + left + here + right + down);
}

#if defined(FOLLOW) || defined(QUICK)
// Half as wide and as high.
kernel void halve(read_only image2d_t in, write_only image2d_t out) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    write_imagef(out, at, read_imagef(in, between, convert_float2(at) * 2.0f + 1.0f));
}
#endif

#ifdef FOLLOW
// A quarter as wide and as high.
kernel void shrink(read_only image2d_t in, write_only image2d_t out) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 corner = convert_float2(at) * 4.0f;
    const float sum = read_imagef(in, between, corner + (float2)(1, 1)).x + read_imagef(in, between, corner + (float2)(3, 1)).x +
                      read_imagef(in, between, corner + (float2)(1, 3)).x + read_imagef(in, between, corner + (float2)(3, 3)).x;
    write_imagef(out, at, (float4)(0.25f * sum, 0.0f, 0.0f, 1.0f));
}

// All three searches give where a block was before, less where it is now, in pixels of the whole picture. [brighter] is what
// the exposure alone added to the code since then, [guess] how most of the picture moved lately. Noise makes some places look
// a little better than others, so another one has to be better by a part of the difference.
#define BETTER 0.78f
// So what is where the best one is can't be better, and needn't be looked at. Most blocks move like those around them.
#define SAME(a, b) all(isequal(a, b))

// Every place up to 16 * REACH_FAR pixels from the guess, for blocks of 64 in a picture of a sixteenth. Above 30 fps nothing gets as far from one to
// the next. Here the guess is the gyroscope's if there is one, because a long lens moves the picture several times as far even in a slow pan.
kernel void search(read_only image2d_t now, read_only image2d_t old, write_only image2d_t field, float brighter, float2 guess) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1)), from = at * 4 - 2;
    // Every second pixel, like the black fields of a chessboard.
    float4 own[8];
#define FOUR(in, p) (float4)(read_imagef(in, exact, p).x, read_imagef(in, exact, p + (int2)(2, 0)).x, read_imagef(in, exact, p + (int2)(4, 0)).x, read_imagef(in, exact, p + (int2)(6, 0)).x)
    for (int i = 0; i < 8; i++) { const int2 p = from + (int2)(i & 1, i); own[i] = FOUR(now, p) - brighter; }
    float least = MAXFLOAT;
    int2 best = 0;
    const int2 middle = convert_int2_rte(guess / 16.0f);
    for (int dy = middle.y - REACH_FAR; dy <= middle.y + REACH_FAR; dy++) for (int dx = middle.x - REACH_FAR; dx <= middle.x + REACH_FAR; dx++) {
        float sum = 0.005f * fast_length((float2)(dx, dy) - guess / 16.0f); // where nothing can be told apart, all moves alike
        for (int i = 0; i < 8; i++) { const int2 p = from + (int2)((i & 1) + dx, i + dy); sum += dot(fabs(own[i] - FOUR(old, p)), (float4)(1.0f)); }
        if (sum < least) { least = sum; best = (int2)(dx, dy); }
    }
    write_imagef(field, at, (float4)(convert_float2(best) * 16.0f, 0.0f, 1.0f));
}

// The nearest four of a field with blocks twice as large.
#define NEAREST(k) read_imagef(field, exact, at / 2 + ((k) & 1 ? (int2)(at.x & 1 ? 1 : -1, 0) : 0) + ((k) & 2 ? (int2)(0, at.y & 1 ? 1 : -1) : 0)).xy

// How far COUNT x COUNT places, STEP apart, differ from what was [off] away.
float unlike(read_only image2d_t now, read_only image2d_t old, float2 from, float2 off, float brighter, int count, float step) {
    float sum = 0.0f;
    for (int y = 0; y < count; y++) for (int x = 0; x < count; x++) {
        const float2 p = from + (float2)(x, y) * step;
        sum += fabs(read_imagef(now, between, p).x - brighter - read_imagef(old, between, p + off).x);
    }
    return sum;
}

// To the pixel, for blocks of 32 in a picture of a quarter.
kernel void refine(read_only image2d_t now, read_only image2d_t old, read_only image2d_t field, write_only image2d_t out, float brighter, float2 guess) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 from = convert_float2(at) * 8.0f - 1.0f;
    float2 best = guess / 4.0f;
    float least = unlike(now, old, from, best, brighter, 5, 2.5f) * BETTER;
    for (int k = 0; k < 5; k++) {
        const float2 other = k < 4 ? NEAREST(k) / 4.0f : (float2)(0.0f);
        if (SAME(other, best)) continue;
        const float sum = unlike(now, old, from, other, brighter, 5, 2.5f);
        if (sum < least) { least = sum * BETTER; best = other; }
    }
    for (int turn = 0; turn < 2; turn++) {
        const float2 middle = best;
        for (int k = 0; k < 9; k++) if (k != 4) {
            const float2 other = middle + (float2)(k % 3 - 1, k / 3 - 1);
            const float sum = unlike(now, old, from, other, brighter, 5, 2.5f);
            if (sum < least) { least = sum * BETTER; best = other; }
        }
        if (SAME(best, middle)) break; // the same places again
    }
    write_imagef(out, at, (float4)(best * 4.0f, 0.0f, 1.0f));
}

#endif

#if defined(FOLLOW) || defined(QUICK)
// The light of a code, code() backwards.
float4 lightOf(float4 y) {
#if CURVE == 1
    return select((y - 0.092809f) / 5.367655f, (native_exp2((y - 0.385537f) / 0.07441161f) - 0.052272f) / 5.555556f, isgreater(y, (float4)(0.149658f)));
#else
    return select(native_sqrt(max(y, 0.0f) / 47.28711236f) - 0.05641088f, native_exp2((y - 0.69336945f) / 0.08550479f) - 0.00964052f, isgreaterequal(y, (float4)(0.18418888f)));
#endif
}

// A picture of a quarter, colour and brightness, and how much noise there is: how much the brightness of a pixel [trembles], how much its colour, and
// how much code one more stop would add. That depends on the colour, too: where one of red, green and blue is dark it brings much more noise into
// the brightness than in something grey. The light of each varies by the light of all three times one of [shot], and by [floors].
kernel void gather(read_only image2d_t quarter, read_only image2d_t chroma, read_only image2d_t map, write_only image2d_t out, write_only image2d_t trembles, float4 mapPlace,
                   float3 shotRed, float3 shotGreen, float3 shotBlue, float3 floors) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 from = convert_float2(at) * (float2)(2.0f, 4.0f) + 1.0f;
    const float y = read_imagef(quarter, exact, at).x;
    const float2 colour = 0.5f * (read_imagef(chroma, between, from).xy + read_imagef(chroma, between, from + (float2)(0.0f, 2.0f)).xy);
    write_imagef(out, at, (float4)(colour, y, 1.0f));
    const float4 shades = read_imagef(map, smooth, mapPlace.xy + mapPlace.zw * (convert_float2(at) * 4.0f + 2.0f));
    const float shade = 0.5f * (shades.y + shades.z), red = y + (2 - 2 * KR) * (colour.y - 0.5f), blue = y + (2 - 2 * KB) * (colour.x - 0.5f);
    const float4 light = max(lightOf((float4)(red, (y - KR * red - KB * blue) / (1 - KR - KB), blue, y)), 0.0f);
    // In the shadows noise is so strong that the curve bends within it.
    const float3 varies = native_sqrt(3.0f * shade * ((float3)(dot(shotRed, light.xyz), dot(shotGreen, light.xyz), dot(shotBlue, light.xyz)) + shade * floors));
    const float4 far = (float4)(varies * 1.3477848f, light.w * 0.0352649f), near = (float4)(varies * 0.4283729f, 0.0f);
    const float4 a = code(light + far), b = code(light - (float4)(far.xyz, light.w * 0.0340637f)), c = code(light + near), e = code(light - near), d = a - b;
    const float3 mean = 0.0458759f * (a.xyz + b.xyz) + 0.4541241f * (c.xyz + e.xyz);
    const float3 v = max(0.0458759f * (a.xyz * a.xyz + b.xyz * b.xyz) + 0.4541241f * (c.xyz * c.xyz + e.xyz * e.xyz) - mean * mean, 1e-10f);
    write_imagef(trembles, at, (float4)(native_sqrt(dot(v, (float3)(KR * KR, (1 - KR - KB) * (1 - KR - KB), KB * KB))),
        native_sqrt(dot(v, (float3)(KR * KR, (1 - KR - KB) * (1 - KR - KB), (1 - KB) * (1 - KB)) / ((2 - 2 * KB) * (2 - 2 * KB)) + (float3)((1 - KR) * (1 - KR), (1 - KR - KB) * (1 - KR - KB), KB * KB) / ((2 - 2 * KR) * (2 - 2 * KR)))),
        10.0f * d.w, 1.0f));
}
#endif

#ifdef FOLLOW
// To a fraction of a pixel, for blocks of 16 in a picture of a half: from the best of the nearest on along the slopes of the
// picture, as Lucas and Kanade do. Also gives how far a pixel still differs, measured by the noise it should have,
// and how well its details fix the block in every direction. (In the whole picture this would take four times as long, because the blocks' pixels are too far apart for the cache.)
kernel void polish(read_only image2d_t now, read_only image2d_t old, read_only image2d_t field, read_only image2d_t trembles, write_only image2d_t out, float brighter) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 from = convert_float2(at) * 8.0f + 0.5f;
    float2 best = NEAREST(0) / 2.0f;
    float least = unlike(now, old, from + 0.5f, best, brighter, 4, 2.0f) * BETTER;
    for (int k = 1; k < 5; k++) {
        const float2 other = k < 4 ? NEAREST(k) / 2.0f : (float2)(0.0f);
        if (SAME(other, best)) continue;
        const float sum = unlike(now, old, from + 0.5f, other, brighter, 4, 2.0f);
        if (sum < least) { least = sum * BETTER; best = other; }
    }
    float firm = 0.0f, error = 0.0f;
    for (int turn = 0; turn < 2; turn++) {
        float3 slopes = (float3)(3e-4f, 3e-4f, 0.0f); // enough to hold still what is only noise
        float2 pull = 0.0f, slope = 0.0f;
        float change = 0.0f;
        error = 0.0f;
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
            const float2 p = from + (float2)(x, y), q = p + best;
            const float here = read_imagef(now, exact, p).x, d = here - brighter - read_imagef(old, between, q).x;
            const float2 g = 0.5f * (float2)(read_imagef(old, between, q + (float2)(1, 0)).x - read_imagef(old, between, q - (float2)(1, 0)).x,
                                             read_imagef(old, between, q + (float2)(0, 1)).x - read_imagef(old, between, q - (float2)(0, 1)).x);
            error += fabs(d);
            slopes += (float3)(g * g, g.x * g.y);
            pull += g * d;
            slope += g;
            change += d;
        }
        // Lamps that flicker send stripes through the picture. How the block's brightness changed as a whole must not look like a movement.
        slopes -= (float3)(slope * slope, slope.x * slope.y) / 64.0f;
        pull -= slope * change / 64.0f;
        const float whole = slopes.x * slopes.y - slopes.z * slopes.z;
        best += clamp((float2)(slopes.y * pull.x - slopes.z * pull.y, slopes.x * pull.y - slopes.z * pull.x) / whole, -1.0f, 1.0f);
        firm = whole / (slopes.x + slopes.y);
    }
    best *= 2.0f;
    if (fast_length(best) < 0.2f) best = 0; // reading between pixels again and again would blur a picture that stands still
    const float2 corner = convert_float2(at) * 4.0f + 1.0f;
    const float noise = read_imagef(trembles, between, corner).x + read_imagef(trembles, between, corner + (float2)(2, 0)).x + read_imagef(trembles, between, corner + (float2)(0, 2)).x + read_imagef(trembles, between, corner + 2.0f).x;
    write_imagef(out, at, (float4)(best, error / (16 * noise), firm / 64));
}

#endif

#ifdef CLEAN
// In dim light a block alone follows its noise, by a pixel either way and sometimes far off, which would blur a picture that
// stands still. So a block moves as most of those around it do, or not at all when that is no more than chance. Where this
// fits clearly worse, something moves on its own, and the blocks that move like this one are asked.
// Every move reads between pixels and blurs a little, so a lens that only trembles is left alone: [out] also has what was
// ignored so far, less and less of the older part, and once that is as much as IGNORED pixels, squared, it is made up for.
#define IGNORED 0.12f
#define FORGET 0.9f
#define WORSE 1.3f
#define STILL 4.0f
#define VOTERS 25
#define LIKELIER 1.3f
// Movements this many pixels apart, squared, have nothing to do with each other.
#define APART 2.25f
// The mean of the blocks that move about like [off], and how many they are.
float3 vote(const float4 *around, int voters, float2 off) {
    float3 sum = 1e-9f * (float3)(off, 1.0f);
    for (int k = 0; k < voters; k++) { const float2 d = around[k].xy - off; sum += around[k].w * max(0.0f, 1.0f - dot(d, d) / APART) * (float3)(around[k].xy, 1.0f); }
    return (float3)(sum.xy / sum.z, sum.z);
}
// How the blocks around move, for every fourth one in each direction. [guess] is how most of the picture moved lately.
kernel void agree(read_only image2d_t field, write_only image2d_t out, float2 guess) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    float4 around[VOTERS];
    for (int k = 0; k < VOTERS; k++) around[k] = read_imagef(field, exact, at * 4 + 2 + (int2)(k % 5 - 2, k / 5 - 2) * 4);
    // What is likely anyway needs fewer votes.
    float3 most = vote(around, VOTERS, 0.0f);
    const float3 lately = vote(around, VOTERS, guess);
    if (lately.z > most.z) most = lately;
    float votes = most.z * LIKELIER;
    for (int k = 0; k < VOTERS; k++) { const float3 other = vote(around, VOTERS, around[k].xy); if (other.z > votes) { votes = other.z; most = other; } }
    most = vote(around, VOTERS, most.xy);
    float unsure = 0.0f;
    for (int k = 0; k < VOTERS; k++) { const float2 d = around[k].xy - most.xy; const float w = around[k].w * max(0.0f, 1.0f - dot(d, d) / APART); unsure += w * w * dot(d, d); }
    write_imagef(out, at, (float4)(dot(most.xy, most.xy) * most.z * most.z < STILL * unsure ? 0.0f : most.xy, 0.0f, 1.0f));
}
// Reading between pixels takes noise out of the old picture, which looks like a better fit. This makes up for it.
float fair(float2 off) {
    const float2 part = off - floor(off), calm = 1.0f - 2.0f * part * (1.0f - part);
    return native_rsqrt(1.0f + calm.x * calm.y);
}
// Through much noise single pixels can't tell that a block was found in the wrong place, and what moves would be torn apart. The whole block can:
// from here on it differs more than noise does, which is 0.57, and the old picture counts less, and from there on not at all. In dim light that takes
// a fifth of the error away from someone who runs, and leaves 1 % more noise in what stands still.
#define DOUBTFUL 0.7f
#define WRONG 0.95f
kernel void settle(read_only image2d_t now, read_only image2d_t old, read_only image2d_t field, read_only image2d_t agreed, read_only image2d_t ignored, write_only image2d_t out, write_only image2d_t fits, float brighter, int fresh) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    if (fresh) { write_imagef(out, at, 0.0f); write_imagef(fits, at, 1.0f); return; }
    const float2 from = convert_float2(at) * 8.0f + 0.5f, own = read_imagef(field, exact, at).xy, common = read_imagef(agreed, exact, at / 4).xy;
    float4 around[9];
    for (int k = 0; k < 9; k++) around[k] = read_imagef(field, exact, at + (int2)(k % 3 - 1, k / 3 - 1) * 3);
    const float2 near = vote(around, 9, vote(around, 9, own).xy).xy;
    // How well they fit, at every second pixel.
    float together = 0.0f, beside = 0.0f, alone = 0.0f;
    for (int y = 0; y < 8; y++) for (int x = y & 1; x < 8; x += 2) {
        const float2 p = from + (float2)(x, y);
        const float here = read_imagef(now, exact, p).x - brighter;
        together += fabs(here - read_imagef(old, between, p + common * 0.5f).x);
        beside += fabs(here - read_imagef(old, between, p + near * 0.5f).x);
        alone += fabs(here - read_imagef(old, between, p + own * 0.5f).x);
    }
    together *= fair(common * 0.5f); beside *= fair(near * 0.5f); alone *= fair(own * 0.5f);
    const float enough = WORSE * min(together, min(beside, alone));
    const float2 moved = together <= enough ? common : beside <= enough ? near : own;
    // polish has measured by the noise how much the block differs where it alone would go.
    const float differs = read_imagef(field, exact, at).z * (together <= enough ? together : beside <= enough ? beside : alone) / max(alone, 1e-6f);
    write_imagef(fits, at, 1.0f - smoothstep(DOUBTFUL, WRONG, differs));
    const float2 all = moved + FORGET * read_imagef(ignored, exact, at + convert_int2_rte(moved / 16.0f)).zw;
    write_imagef(out, at, dot(all, all) < IGNORED ? (float4)(0.0f, 0.0f, all) : (float4)(all, 0.0f, 0.0f));
}

#endif

#if defined(CLEAN) || defined(QUICK)
// Noise also makes blotches much larger than a pixel, mostly in colour, and those show most. In the picture of a quarter noise is much weaker than
// what is really there, so they can be told apart: the mean of 25 places, or 9 in the viewfinder, [apart] from each other, as far as they look alike. Brightness, which has
// the details, only takes from what is much the same, and [share] says how much of the noise there is still in it.
#ifdef QUICK
#define AROUND 1
#else
#define AROUND 2
#endif
float3 alike(read_only image2d_t in, int2 at, float2 noise, int apart, float share) {
    const float2 s = share * noise * noise + 1e-9f;
    const float light = 1.0f / (0.3f * s.x), guide = 1.0f / (5.0f * s.x), tint = 1.0f / (0.45f * s.y);
    const float3 own = read_imagef(in, exact, at).xyz;
    float3 sum = own;
    float2 all = 1.0f;
    for (int y = -AROUND; y <= AROUND; y++) for (int x = -AROUND; x <= AROUND; x++) if (x || y) {
        const float3 other = read_imagef(in, exact, at + (int2)(x, y) * apart).xyz, d = other - own;
        const float bright = d.z * d.z, colour = dot(d.xy, d.xy) * tint;
        const float2 w = native_exp(-(float2)(bright * guide + colour, bright * light + colour));
        sum += other * w.xxy;
        all += w;
    }
    return sum / all.xxy;
}
#endif

#ifdef QUICK
// The viewfinder has a quick filter of its own, from one picture alone. The picture of a quarter is made calm in three steps, and what is finer comes back only where
// there is more of it than noise makes, colour fully, brightness never below [KEEP]: without any grain it looks smeared. That is a line for every place, [part] of what is there plus [rest], which give() reads between points.
kernel void calmer(read_only image2d_t in, read_only image2d_t trembles, write_only image2d_t out, int apart, float share) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    write_imagef(out, at, (float4)(alike(in, at, read_imagef(trembles, exact, at).xy, apart, share), 1.0f));
}
// From how many times as much as noise on something is there, in brightness and in colour.
#define MORE (float2)(1.6f, 3.0f)
#define KEEP 0.5f
kernel void ease(read_only image2d_t luma, read_only image2d_t chroma, read_only image2d_t rough, read_only image2d_t calmed, read_only image2d_t trembles, write_only image2d_t part, write_only image2d_t rest) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float3 mean = read_imagef(rough, exact, at).xyz;
    const float2 noise = read_imagef(trembles, exact, at).xy;
    float2 varies = 1e-9f;
    for (int y = 0; y < 4; y++) for (int x = 0; x < 2; x++) {
        const int2 here = at * (int2)(2, 4) + (int2)(x, y), first = here * (int2)(2, 1);
        const float2 pair = (float2)(read_imagef(luma, exact, first).x, read_imagef(luma, exact, first + (int2)(1, 0)).x) - mean.z, colour = read_imagef(chroma, exact, here).xy - mean.xy;
        varies += (float2)(0.5f * dot(pair, pair), dot(colour, colour)) / 8.0f;
    }
    const float2 more = max(1.0f - MORE * noise * noise / varies, (float2)(KEEP, 0.0f));
    write_imagef(part, at, (float4)(more, 0.0f, 1.0f));
    write_imagef(rest, at, (float4)(read_imagef(calmed, exact, at).xyz - more.yyx * mean, 1.0f));
}
#endif

#ifdef CLEAN
#if CLEAN == 2
kernel void calm(read_only image2d_t in, read_only image2d_t trembles, write_only image2d_t out) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    write_imagef(out, at, (float4)(alike(in, at, read_imagef(trembles, exact, at).xy, 1, 1.0f), 1.0f));
}
// Once more from farther away.
#define AWAY 3
#define SHARE 0.4f
#else // there is only time for once
#define AWAY 2
#define SHARE 1.0f
#endif
// [bands] is what was changed since [first], and whether it still looks like the picture before there: with so little noise that can be told much
// better than from single pixels.
// Coarse light and colour gain little from many pictures and would lag behind: when a street lamp sweeps past, no picture differs much from the one before, and
// the old light stays as stains. So [few] has the mean of a FEW, and by [drift] everything that is remembered goes along with it, unless the change is too large for that.
#define FEW 6.0f
kernel void compare(read_only image2d_t in, read_only image2d_t first, read_only image2d_t trembles, read_only image2d_t old, read_only image2d_t field, write_only image2d_t out, write_only image2d_t bands, float brighter, int fresh, read_only image2d_t few, write_only image2d_t newFew, write_only image2d_t drift) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float3 noise = read_imagef(trembles, exact, at).xyz, calmer = alike(in, at, noise.xy, AWAY, SHARE);
    const float2 here = convert_float2(at) + 0.5f;
    float3 d = 0.0f, lately = 0.0f;
    float age = 0.0f;
    if (!fresh) {
        const float2 there = here + 0.25f * read_imagef(field, between, here * 0.25f).xy;
        const float3 expected = calmer - (float3)(0.0f, 0.0f, noise.z * brighter);
        const float4 mean = read_imagef(few, between, there);
        d = expected - read_imagef(old, between, there).xyz;
        lately = expected - mean.xyz;
        age = mean.w;
    }
    const float differs = max(d.z * d.z / (0.15f * noise.x * noise.x + 1e-9f), dot(d.xy, d.xy) / (0.04f * noise.y * noise.y + 1e-9f));
    write_imagef(out, at, (float4)(calmer, 1.0f));
    write_imagef(bands, at, (float4)(calmer - read_imagef(first, exact, at).xyz, 1.0f - smoothstep(1.0f, 4.0f, differs)));
    const float drifts = max(lately.z * lately.z / (0.15f * noise.x * noise.x + 1e-9f), dot(lately.xy, lately.xy) / (0.04f * noise.y * noise.y + 1e-9f));
    age *= 1.0f - smoothstep(0.5f, 2.0f, drifts);
    const float share = 1.0f / (1.0f + age);
    write_imagef(newFew, at, (float4)(calmer - lately * (1.0f - share), min(age + 1.0f, FEW - 1.0f)));
    write_imagef(drift, at, (float4)(lately * share * (1.0f - smoothstep(4.0f, 16.0f, drifts)), 0.0f));
}

// Noise bends at the curve, see darkened, and how much is told from the light around. From the few pixels of one place that would bring blotches of its own,
// so [fresh], the light as the sensor saw it, is averaged first: over places that look alike in the [calm] picture, then over the pictures before.
#define FAR 4
#define WIDE (CLEAN == 2 ? 2 : 1)
kernel void raise(read_only image2d_t calm, read_only image2d_t trembles, read_only image2d_t bands, read_only image2d_t field, read_only image2d_t fresh, read_only image2d_t old, write_only image2d_t out, write_only image2d_t raised,
                  read_only image2d_t map, float4 mapPlace, float3 shot, float3 floors, float3 toRed, float3 toGreen, float3 toBlue, float3 brighter, int first) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 here = convert_float2(at) + 0.5f, noise = read_imagef(trembles, exact, at).xy;
    const float3 own = read_imagef(calm, exact, at).xyz;
    float4 sum = 0.0f;
    for (int y = -WIDE; y <= WIDE; y++) for (int x = -WIDE; x <= WIDE; x++) {
        const float3 d = read_imagef(calm, exact, at + (int2)(x, y) * FAR).xyz - own;
        sum += native_exp(-(d.z * d.z / (0.05f * noise.x * noise.x + 1e-9f) + dot(d.xy, d.xy) / (0.05f * noise.y * noise.y + 1e-9f))) * (float4)(read_imagef(fresh, exact, at + (int2)(x, y) * FAR).xyz, 1.0f);
    }
    const float4 before = read_imagef(old, between, here + 0.25f * read_imagef(field, between, here * 0.25f).xy);
    const float age = first ? 0.0f : before.w * read_imagef(bands, exact, at).w;
    const float3 mean = mix(before.xyz * brighter, sum.xyz / sum.w, 1.0f / (1.0f + age));
    write_imagef(out, at, (float4)(mean, min(age + 1.0f, FEW)));
    const float4 shades = read_imagef(map, smooth, mapPlace.xy + mapPlace.zw * (convert_float2(at) * 4.0f + 2.0f));
    const float3 light = (float3)(shades.x, 0.5f * (shades.y + shades.z), shades.w), lit = light * mean, varies = REST * light * light * (shot * max(mean, 0.0f) + floors);
    const float4 place = (float4)(dot(toRed, lit), dot(toGreen, lit), dot(toBlue, lit), 0.0f), far = native_sqrt((float4)(dot(toRed * toRed, varies), dot(toGreen * toGreen, varies), dot(toBlue * toBlue, varies), 0.0f));
    // darkened has four places for all that noise can do, which is too few for the strongest.
    float3 lost = code(place).xyz;
    for (int k = 0; k < 12; k++) { const float z = 0.5f * k - 2.75f; lost -= 0.1999580f * native_exp(-0.5f * z * z) * code(place + z * far).xyz; }
    const float y = dot(lost, (float3)(KR, 1 - KR - KB, KB));
    write_imagef(raised, at, (float4)((lost.z - y) / (2 - 2 * KB), (lost.x - y) / (2 - 2 * KR), y, 1.0f));
}

// One work item takes two pixels with their colour. Each is averaged with what [old] made of it so far, unless that differs by
// more than noise can. [age] counts how many pictures are in that, up to MOST_PICTURES.
// With more TOLERANCE more counts as noise.
#if STRENGTH == 3
#define MOST_PICTURES 24.0f
#define TOLERANCE 1.55f
#else
#define MOST_PICTURES (STRENGTH == 1 ? 3.0f : 10.0f)
#define TOLERANCE 1.25f
#endif
// How many times more than noise alone would, from where on the old picture counts less and from where on not at all.
#if CLEAN == 2
#define SPOTS 4
#define LIKELY 2.2f
#define UNLIKELY 5.5f
#else // less sure, but much faster
#define SPOTS 2
#define LIKELY 4.0f
#define UNLIKELY 9.0f
#endif
kernel void blend(read_only image2d_t luma, read_only image2d_t chroma, read_only image2d_t oldLuma, read_only image2d_t oldChroma, read_only image2d_t ages, read_only image2d_t field, read_only image2d_t fits,
                  read_only image2d_t trembles, write_only image2d_t newLuma, write_only image2d_t newChroma, write_only image2d_t newAges, float brighter, int fresh, read_only image2d_t bands, read_only image2d_t raised, read_only image2d_t drift) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const int2 size = get_image_dim(luma);
    const float2 middle = (float2)(at.x * 2 + 1.0f, at.y + 0.5f);
    const float3 lift = read_imagef(raised, between, middle / 4.0f).xyz;
    const float2 pair = lift.z + (float2)(read_imagef(luma, exact, (int2)(at.x * 2, at.y)).x, read_imagef(luma, exact, (int2)(at.x * 2 + 1, at.y)).x);
    const float2 colour = lift.xy + read_imagef(chroma, exact, at).xy;

    // Around it, each the mean of four pixels.
    const float2 corners[4] = {(float2)(-1.0f, -1.5f), (float2)(1.0f, 1.5f), (float2)(1.0f, -1.5f), (float2)(-1.0f, 1.5f)};
    float around[SPOTS], mean = 0.5f * (pair.x + pair.y);
    for (int k = 0; k < SPOTS; k++) mean += around[k] = lift.z + read_imagef(luma, between, middle + corners[k]).x;
    mean /= SPOTS + 1;
    const float3 shaky = read_imagef(trembles, between, middle / 4.0f).xyz;
    const float sigma = max(shaky.x, 0.0004f), sigma2 = sigma * sigma;

    const float4 band = read_imagef(bands, between, middle / 4.0f);
    float2 colours = colour;
#if CLEAN == 2
    // Colour noise is coarser and shows most, so the colour is taken from a wider area first, where brightness and colour are alike.
    const float2 places[4] = {(float2)(-1.5f, -1.0f), (float2)(1.0f, -1.5f), (float2)(-1.0f, 1.5f), (float2)(1.5f, 1.0f)};
    const float tint = max(shaky.y, 0.0004f), tint2 = tint * tint;
    float weights = 1.0f;
    for (int k = 0; k < 4; k++) {
        const float2 d = lift.xy + read_imagef(chroma, between, convert_float2(at) + 0.5f + places[k]).xy - colour;
        const float bright = lift.z + read_imagef(luma, between, middle + places[k] * (float2)(2.0f, 1.0f)).x - mean;
        const float weight = 2.0f * native_exp(-(bright * bright / (8.0f * sigma2) + dot(d, d) / (6.0f * tint2)));
        colours += (colour + d) * weight; weights += weight;
    }
    colours /= weights;
#endif
    colours += band.xy;

    float age = 0.0f, known[SPOTS];
    for (int k = 0; k < SPOTS; k++) known[k] = 0.0f;
    float2 before = pair, colourBefore = colour;
    if (!fresh) {
        const float2 moved = read_imagef(field, between, middle / 16.0f).xy, there = middle + moved;
        if (there.x > 1.0f && there.y > 0.5f && there.x < size.x - 1.0f && there.y < size.y - 0.5f) {
            const float3 along = read_imagef(drift, between, middle / 4.0f).xyz;
            const float more = shaky.z * brighter + along.z;
            const bool still = moved.x == 0.0f && moved.y == 0.0f;
            const float2 one = (float2)(at.x * 2 + 0.5f, at.y + 0.5f) + moved;
            before = more + (still ? (float2)(read_imagef(oldLuma, exact, one).x, read_imagef(oldLuma, exact, one + (float2)(1, 0)).x) : (float2)(cubic(oldLuma, one), cubic(oldLuma, one + (float2)(1, 0))));
            colourBefore = along.xy + read_imagef(oldChroma, between, (float2)(at.x + 0.5f + moved.x * 0.5f, one.y)).xy;
            age = read_imagef(ages, between, (float2)(at.x + 0.5f + moved.x * 0.5f, one.y)).x * 255.0f;
            float off = 0.5f * (pair.x + pair.y - before.x - before.y);
            off *= off;
            for (int k = 0; k < SPOTS; k++) { const float o = more + read_imagef(oldLuma, between, there + corners[k]).x, d = around[k] - o; off += d * d; known[k] = o - 0.5f * (before.x + before.y); }
            // The mean of four pixels trembles half as much, and what is old already hardly does.
            const float unlikely = off / ((SPOTS + 1) * 0.25f * sigma2) / (1.0f + 1.0f / max(age, 1.0f));
            age *= (1.0f - smoothstep(LIKELY * TOLERANCE, UNLIKELY * TOLERANCE, unlikely)) * read_imagef(fits, between, middle / 16.0f).x * band.w;
        }
    }
    const float alone = 1.0f / (1.0f + age);
    float2 brightness = pair;
#if CLEAN == 2 && STRENGTH > 1
    // Where nothing is known from before, the neighbours have to do.
    if (alone > 0.2f) {
        float2 sum = pair, all = 1.0f;
        for (int k = 0; k < 4; k++) { const float2 d = around[k] - pair, w = native_exp(-d * d / (30.0f * sigma2)); sum += around[k] * w; all += w; }
        brightness = mix(pair, sum / all, (float2)(alone));
    }
#endif
#if STRENGTH == 3
    // The pictures before show what is a detail here. Where they show none the neighbours, each the mean of four, take the grain out of this one.
    if (alone <= 0.2f) {
        float2 sum = pair;
        float all = 1.0f;
        for (int k = 0; k < SPOTS; k++) { const float w = 4.0f * native_exp(-known[k] * known[k] / (1.5f * sigma2 * alone)); sum += w * around[k]; all += w; }
        brightness = sum / all;
    }
    brightness += band.z;
#else
    brightness += alone * band.z;
#endif
    write_imagef(newLuma, (int2)(at.x * 2, at.y), (float4)(mix(before.x, brightness.x, alone), 0, 0, 1));
    write_imagef(newLuma, (int2)(at.x * 2 + 1, at.y), (float4)(mix(before.y, brightness.y, alone), 0, 0, 1));
    write_imagef(newChroma, at, (float4)(mix(colourBefore, colours, alone), 0, 1));
    write_imagef(newAges, at, (float4)(min(age + 1.0f, MOST_PICTURES - 1.0f) / 255.0f, 0, 0, 1));
}
#endif

// A picture that a decoder gives, see Developer::take. A colour sits on the first of its two pixels and, when two lines share it, between them.
kernel void take(global const ushort *in, int stride, int colours, int tints, int halved, write_only image2d_t luma, write_only image2d_t chroma) {
    const int x = get_global_id(0) * 2, y = get_global_id(1);
    for (int i = 0; i < 2; i++) {
        float light = 0;
        for (int v = 0; v < SCALE; v++) for (int u = 0; u < SCALE; u++) light += in[(y * SCALE + v) * stride + (x + i) * SCALE + u];
        write_imagef(luma, (int2)(x + i, y), (float4)((light / (64.0f * SCALE * SCALE) - 64.0f) / 876.0f, 0, 0, 1));
    }
    const float at = clamp((y + 0.5f) * SCALE / (halved ? 2 : 1) - 0.5f, 0.0f, tints - 1.0f);
    const int above = (int)at, below = min(above + 1, tints - 1);
    const float2 tint = mix(convert_float2(vload2(0, in + colours + above * stride + x * SCALE)), convert_float2(vload2(0, in + colours + below * stride + x * SCALE)), at - above);
    write_imagef(chroma, (int2)(x / 2, y), (float4)((tint / 64.0f - 512.0f) / 896.0f + 0.5f, 0, 1));
}

// From here on it is stored. [warp] leads from the middle of a stored pixel to the place in the picture it shows. There is one
// for the whole picture, or one for each edge of the [bands] of lines it was read in, because the camera turned meanwhile.
#if LAYOUT == 2
typedef uchar Out;
#define LUMA(v) convert_uchar2_sat_rte(16.0f + 219.0f * (v))
#define CHROMA(v) convert_uchar2_sat_rte(128.0f + 224.0f * (v))
#else
typedef ushort Out;
#if LAYOUT > 3
// To be transformed, so with all 16 bits.
#define LUMA(v) convert_ushort2_sat_rte(4096.0f + 56064.0f * (v))
#define CHROMA(v) convert_ushort2_sat_rte(32768.0f + 57344.0f * (v))
#else
#define LUMA(v) (convert_ushort2_sat_rte(64.0f + 876.0f * (v)) << (ushort)6)
#define CHROMA(v) (convert_ushort2_sat_rte(512.0f + 896.0f * (v)) << (ushort)6)
#endif
#endif
#if LAYOUT == 2
#define ROUNDED convert_uchar2_sat_rte
#else
#define ROUNDED convert_ushort2_sat_rte
#endif
// Covers only a [share] of what is stored there already.
#define KEEP(v, p) vstore2(share < 1.0f ? ROUNDED(mix(convert_float2(vload2(0, p)), convert_float2(v), share)) : (v), 0, p)
typedef struct { float4 x, y, w; } Warp;
#define GIVEN read_only image2d_t luma, read_only image2d_t chroma, constant float4 *warps __attribute__((max_constant_size(27 * 16))), int bands, float bandsPerLine, int still
#define PLANES read_only image2d_t luma, read_only image2d_t chroma, Warp warp, int still
#define PASS luma, chroma, warp, still

float2 source(float2 at, Warp warp, int still) {
    const float4 v = (float4)(at, 1.0f, 0.0f);
    return still ? at : (float2)(dot(warp.x, v), dot(warp.y, v)) / dot(warp.w, v);
}
Warp warpAt(float2 at, constant float4 *warps, int bands, float bandsPerLine) {
    Warp warp = {warps[0], warps[1], warps[2]};
    if (bands) {
        // The middle one is close enough to find the band.
        constant float4 *middle = warps + bands / 2 * 3;
        const Warp guess = {middle[0], middle[1], middle[2]};
        const float line = clamp(source(at, guess, 0).y * bandsPerLine, 0.0f, bands - 0.001f);
        const int band = (int)line;
        constant float4 *edge = warps + band * 3;
        warp.x = mix(edge[0], edge[3], line - band); warp.y = mix(edge[1], edge[4], line - band); warp.w = mix(edge[2], edge[5], line - band);
    }
    return warp;
}
float brightness(PLANES, float2 at) { return still ? read_imagef(luma, exact, at).x : cubic(luma, source(at, warp, still)); }
// A colour sits on the first of its two pixels.
float2 tint(PLANES, float2 at) { const float2 p = source(at, warp, still); return read_imagef(chroma, between, (float2)(p.x * 0.5f + 0.25f, p.y)).xy - 0.5f; }

float3 rgb(float light, float2 colour) {
    const float red = light + (2 - 2 * KR) * colour.y, blue = light + (2 - 2 * KB) * colour.x;
    return (float3)(red, (light - KR * red - KB * blue) / (1 - KR - KB), blue);
}
#ifdef LOOK
// Texture coordinates again: the first and last points of the table are the lowest and highest code. A look is made for BT.709.
#define TABLE , read_only image3d_t table, int plain
float3 through(read_only image3d_t table, float3 colour) { return read_imagef(table, smooth, (float4)(colour * ((LOOK - 1.0f) / LOOK) + 0.5f / LOOK, 0.0f)).xyz; }
float3 looked(PLANES, read_only image3d_t table, int plain, float2 at) {
    const float3 colour = rgb(brightness(PASS, at), tint(PASS, at));
    return plain ? colour : through(table, colour);
}
float luma709(float3 c) { return dot(c, (float3)(0.2126f, 0.7152f, 0.0722f)); }
float2 chroma709(float3 c) { const float y = luma709(c); return (float2)((c.z - y) / 1.8556f, (c.x - y) / 1.5748f); }
#else
#define TABLE
#endif

#ifdef QUICK
#define EASED , read_only image2d_t part, read_only image2d_t rest
#else
#define EASED
#endif

#if LAYOUT != 3
// One work item stores two pixels of one line, or of two where these share their colour.
#define LINES (LAYOUT == 0 || LAYOUT > 3 ? 1 : 2)
kernel void give(GIVEN, global Out *out, int stride, int chromaStart, int chromaStride, float share TABLE) {
    const int x = get_global_id(0) * 2, y = get_global_id(1) * LINES;
    const Warp warp = warpAt((float2)(x + 1, y + 0.5f * LINES), warps, bands, bandsPerLine);
    float2 colour = 0;
    for (int line = 0; line < LINES; line++) {
        const float2 at = (float2)(x + 0.5f, y + line + 0.5f);
#ifdef LOOK
        const float3 a = looked(PASS, table, plain, at), b = looked(PASS, table, plain, at + (float2)(1, 0));
        const float2 pair = (float2)(luma709(a), luma709(b));
        colour += chroma709(a); // whose colour is an even mean over its neighbours already
#else
        const float2 pair = (float2)(brightness(PASS, at), brightness(PASS, at + (float2)(1, 0)));
#endif
        KEEP(LUMA(pair), out + (y + line) * stride + x);
    }
#ifdef LOOK
    colour /= LINES;
#else
    colour = tint(PASS, (float2)(x + 0.5f, y + 0.5f * LINES));
#endif
    KEEP(CHROMA(colour), out + chromaStart + y / LINES * chromaStride + x);
}
#else
// For the screen, on its way turned clockwise TURN times by 90 degrees and then, if MIRRORED, as in a mirror.
kernel void give(GIVEN, global uchar4 *out, int stride, int width, int height, float share TABLE EASED) {
    // Line by line of what is stored: sideways it takes the memory more than twice as long.
    const int column = get_global_id(0), row = get_global_id(1);
#ifdef MIRRORED
    const int across = (TURN % 2 ? height : width) - 1 - column;
#else
    const int across = column;
#endif
#if TURN == 0
    const int x = across, y = row;
#elif TURN == 1
    const int x = row, y = height - 1 - across;
#elif TURN == 2
    const int x = width - 1 - across, y = height - 1 - row;
#else
    const int x = width - 1 - row, y = across;
#endif
    const float2 at = (float2)(x + 0.5f, y + 0.5f);
    const Warp warp = warpAt(at, warps, bands, bandsPerLine);
#ifdef QUICK
    const float2 from = source(at, warp, still) * 0.25f;
    const float2 more = read_imagef(part, between, from).xy;
    const float3 other = read_imagef(rest, between, from).xyz;
    float3 colour = rgb(more.x * brightness(PASS, at) + other.z, more.y * (tint(PASS, at) + 0.5f) + other.xy - 0.5f);
#ifdef LOOK
    if (!plain) colour = through(table, colour);
#endif
#elif defined(LOOK)
    const float3 colour = looked(PASS, table, plain, at);
#else
    const float3 colour = rgb(brightness(PASS, at), tint(PASS, at));
#endif
    global uchar4 *place = out + row * stride + column;
    const float4 value = (float4)(colour, 1.0f) * 255.0f;
    *place = convert_uchar4_sat_rte(share < 1.0f ? mix(convert_float4(*place), value, share) : value);
}
#endif

// The same picture much smaller, in the curve's own colours, to compare it with another lens'. Every pixel is the mean of nine places in the [step] it covers.
kernel void peek(GIVEN, write_only image2d_t out, float2 step) {
    const int2 at = (int2)(get_global_id(0), get_global_id(1));
    const float2 corner = convert_float2(at) * step;
    const Warp warp = warpAt(corner + 0.5f * step, warps, bands, bandsPerLine);
    float3 sum = 0.0f;
    for (int k = 0; k < 9; k++) {
        const float2 p = source(corner + step * (convert_float2((int2)(k % 3, k / 3)) + 0.5f) / 3.0f, warp, still);
        sum += rgb(read_imagef(luma, between, p).x, read_imagef(chroma, between, (float2)(p.x * 0.5f + 0.25f, p.y)).xy - 0.5f);
    }
    write_imagef(out, at, (float4)(sum / 9.0f, 1.0f));
}
)";
