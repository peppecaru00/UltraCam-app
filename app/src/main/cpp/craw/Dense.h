// SPDX-License-Identifier: Apache-2.0
// Codec 5, CRAW Dense, of Cinematic RAW Studio by matthew777777, see NOTICE.
// Changed for UltraCam: this is src/Dense.h of the encoder and src/Dense.h of the decoder in one file.
#pragma once

#include <cstddef>
#include <cstdint>

namespace craw::detail {

struct DenseTile {
    const uint16_t* raw;  // top-left sample of the whole frame
    size_t stride;        // samples
    int bitDepth, cfa;
    uint32_t riceInit;
    uint32_t tx, ty, tw, th;  // plane-space rectangle
};

// Upper bound of denseEncodeTile's output, including vector-store slack.
size_t denseBound(uint32_t tw, uint32_t th);

// Writes a coded (mode 0) tile and returns its size, or 0 when the tile must
// be stored instead. `maxSample` is raised to the largest raw sample seen.
size_t denseEncodeTile(const DenseTile& t, uint8_t* out, uint16_t& maxSample);

// Decodes a coded (mode 0) tile of `len` bytes, mode byte included, straight
// into the frame: `out` is the tile's top-left sample, `stride` in samples.
// Returns nullptr, or what is wrong with the tile.
const char* denseDecodeTile(const uint8_t* d, size_t len, int bitDepth, int cfa, uint32_t riceInit,
                            uint32_t tw, uint32_t th, uint16_t* out, size_t stride);

}  // namespace craw::detail
