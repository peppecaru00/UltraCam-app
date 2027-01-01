// Plain C++ stand-in for the few NEON intrinsics dng_writer.h uses, so the PC test runs that very code path.
// Semantics from the Arm intrinsics reference: TBL gives 0 for an index past 15, USHL shifts right when negative.
#pragma once
#include <cstdint>
#include <cstring>

struct uint8x16_t { uint8_t v[16]; };
struct int8x16_t { int8_t v[16]; };

inline uint8x16_t vld1q_u8(const uint8_t *p) { uint8x16_t r; memcpy(r.v, p, 16); return r; }
inline int8x16_t vld1q_s8(const int8_t *p) { int8x16_t r; memcpy(r.v, p, 16); return r; }
inline void vst1q_u8(uint8_t *p, uint8x16_t a) { memcpy(p, a.v, 16); }

template <class F> inline uint8x16_t each(F f) {
    uint8x16_t r;
    for (int i = 0; i < 16; i++) r.v[i] = uint8_t(f(i));
    return r;
}
inline uint8x16_t vandq_u8(uint8x16_t a, uint8x16_t b) { return each([&](int i) { return a.v[i] & b.v[i]; }); }
inline uint8x16_t vorrq_u8(uint8x16_t a, uint8x16_t b) { return each([&](int i) { return a.v[i] | b.v[i]; }); }
inline uint8x16_t vqtbl1q_u8(uint8x16_t t, uint8x16_t i) { return each([&](int n) { return i.v[n] < 16 ? t.v[i.v[n]] : 0; }); }
inline uint8x16_t vshlq_u8(uint8x16_t a, int8x16_t s) {
    return each([&](int i) { return s.v[i] >= 0 ? a.v[i] << s.v[i] : a.v[i] >> -s.v[i]; });
}
