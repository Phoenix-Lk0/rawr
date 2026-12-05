#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace rawrcam::video {
// Colour description written by the rewrite (ISO/IEC 23091-2 code points). LOG: unspecified primaries and transfer.
// Rawr 17U fork: HLG video says BT.2020 primaries (9) and HLG (18), with the encoder's BT.709 matrix kept.
struct LogColour {
    uint8_t primaries = 2;
    uint8_t transfer = 2;
};
inline constexpr LogColour kHlgColour{9, 18};
// The recorder's transfer label for HLG (LutTransfer.Hlg in the app).
inline bool isHlgTransfer(const char* label) noexcept {
    return label && label[0] == 'H' && label[1] == 'L' && label[2] == 'G' && label[3] == 0;
}

// Post-encode signalling only: unspecified gamut/transfer (2/2), BT.709
// YCbCr matrix (1), limited range. Throws on malformed/unsupported SPS.
std::vector<uint8_t> logHevcSps(const uint8_t* nal, size_t size, LogColour colour = {});
// Handles Android Annex B CSD/access units and four-byte length-prefixed
// samples. All SPSs (including repeated headers) are rewritten; other NALs
// remain byte-identical. requireSps is true for encoder codec configuration.
std::vector<uint8_t> logHevcAccessUnit(const uint8_t* data, size_t size, bool requireSps = false,
                                       LogColour colour = {});
}  // namespace rawrcam::video
