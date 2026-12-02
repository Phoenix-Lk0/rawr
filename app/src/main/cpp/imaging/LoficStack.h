#pragma once
#include <algorithm>
#include <array>
#include <cstdlib>
#include <sys/system_properties.h>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace rawrcam::imaging {
// Rawr 17U fork, LOFIC multi-frame: several Long/Short pairs of the "1x LOFIC" lens, taken at one exposure, stacked
// into one pair with less noise. Anton Tretiakov's (@designation_zero) suggestion: the Long and the Short stacked with
// the same alignment. Each frame is aligned to the reference (the steadiest one) on the Long - one shift for the
// whole frame, then one per tile around it, in whole Bayer cells so every pixel keeps its colour - and averaged with
// it where the two agree within the noise; where they do not (something moved, or the shift is off by a pixel) the
// reference stands alone. The Long/Short merge then runs on the averaged pair as it does on one frame.
//
// Self-contained (no part of the app's multi-frame merge). Values are black-subtracted: Long -1024..15359, Short
// -64..959. Rawr 17U fork: the black is per Bayer channel (B, G1, G2, R) and values under it stay negative, as in
// LoficMerge / LoficBlack.kt (debug.rawr.lofic_black_long / _short override the defaults).
class LoficStack {
   public:
    static constexpr int kLongBlack = 1024, kShortBlack = 64, kLongClip = 15359, kShortClip = 959;
    static constexpr int kTileCells = 32;    // tile side, in Bayer cells (64 pixels)
    static constexpr int kTileSearch = 3;    // cells searched around the frame's shift, each way
    static constexpr int kCoarse = 16;       // coarse level: cells per sample
    static constexpr int kCoarseSearch = 8;  // coarse samples searched each way (128 cells, 256 pixels)
    static constexpr int kFieldFactor = 4;   // the shift field is found on a picture this many times smaller
    static constexpr int kFieldTile = 32;    // field tile side, in those samples (128 cells, 256 pixels)
    static constexpr int kFieldSearch = 6;   // samples searched around the frame's shift (24 cells, 48 pixels)

    LoficStack(uint32_t width, uint32_t rows) : width_(width & ~3u), rows_(rows & ~1u) {
        readBlack("debug.rawr.lofic_black_long", kLongBlack, longBlack_);
        readBlack("debug.rawr.lofic_black_short", kShortBlack, shortBlack_);
    }

    [[nodiscard]] uint32_t width() const noexcept { return width_; }
    [[nodiscard]] uint32_t rows() const noexcept { return rows_; }
    [[nodiscard]] size_t frames() const noexcept { return frames_.size(); }

    // One pair: packed MIPI RAW14 (7 bytes per 4 pixels) and RAW10 (5 bytes per 4 pixels), rows back to back.
    void add(const uint8_t* longPacked, size_t longBytes, const uint8_t* shortPacked, size_t shortBytes) {
        if (longBytes < size_t(rows_) * (width_ / 4u) * 7u || shortBytes < size_t(rows_) * (width_ / 4u) * 5u) return;
        Frame f;
        f.l.reset(new int16_t[size_t(width_) * rows_]);
        f.s.reset(new int16_t[size_t(width_) * rows_]);
        const size_t longRow = size_t(width_ / 4u) * 7u, shortRow = size_t(width_ / 4u) * 5u;
        parallelRows(rows_, [&](uint32_t y0, uint32_t y1) {
            for (uint32_t y = y0; y < y1; ++y) {
                const uint8_t* lp = longPacked + size_t(y) * longRow;
                const uint8_t* sp = shortPacked + size_t(y) * shortRow;
                int16_t* lo = f.l.get() + size_t(y) * width_;
                int16_t* so = f.s.get() + size_t(y) * width_;
                const int* lb = longBlack_.data() + ((y & 1u) << 1);
                const int* sb = shortBlack_.data() + ((y & 1u) << 1);
                for (uint32_t x = 0; x < width_; x += 4, lp += 7, sp += 5) {
                    const uint32_t lsb = uint32_t(lp[4]) | (uint32_t(lp[5]) << 8) | (uint32_t(lp[6]) << 16);
                    for (uint32_t i = 0; i < 4; ++i) {
                        const int lv = int((uint32_t(lp[i]) << 6) | ((lsb >> (6u * i)) & 63u)) - lb[i & 1u];
                        const int sv = int((uint32_t(sp[i]) << 2) | ((uint32_t(sp[4]) >> (2u * i)) & 3u)) - sb[i & 1u];
                        lo[x + i] = int16_t(std::clamp(lv, -kLongBlack, kLongClip));
                        so[x + i] = int16_t(std::clamp(sv, -kShortBlack, kShortClip));
                    }
                }
            }
        });
        frames_.push_back(std::move(f));
    }

    // Stacks every frame onto frame `reference`. gain = ISO / 50 (the Long's analog gain), for the noise the frames
    // are compared against. Returns a line for the log.
    std::string merge(size_t reference, float gain) {
        if (frames_.empty()) return "frames=0";
        reference = std::min(reference, frames_.size() - 1);
        const size_t n = size_t(width_) * rows_;
        sumL_.assign(n, 0.0f);
        sumS_.assign(n, 0.0f);
        weight_.assign(n, 1.0f);
        const Frame& ref = frames_[reference];
        for (size_t i = 0; i < n; ++i) {
            sumL_[i] = ref.l[i];
            sumS_[i] = ref.s[i];
        }
        const uint32_t cw = width_ / 2u, ch = rows_ / 2u;
        std::vector<float> refLuma(size_t(cw) * ch), luma(size_t(cw) * ch);
        cellLuma(ref, refLuma);
        const std::vector<float> refSmall = shrink(refLuma, int(cw), int(ch), kFieldFactor);
        std::string report = "frames=" + std::to_string(frames_.size()) + " reference=" + std::to_string(reference);
        double weightTotal = double(n);
        for (size_t fi = 0; fi < frames_.size(); ++fi) {
            if (fi == reference) continue;
            const Frame& f = frames_[fi];
            cellLuma(f, luma);
            int gx = 0, gy = 0;
            globalShift(refLuma, luma, cw, ch, gx, gy);
            const Field field = shiftField(refSmall, luma, cw, ch, gx, gy);
            const double added = mergeFrame(ref, f, refLuma, luma, cw, ch, field, gain);
            weightTotal += added;
            report += " [" + std::to_string(fi) + ": shift " + std::to_string(gx * 2) + "," + std::to_string(gy * 2) +
                      " px, used " + std::to_string(int(std::lround(100.0 * added / double(n)))) + "%]";
        }
        meanWeight_ = float(weightTotal / double(n));
        frames_.clear();  // the accumulators are all that is needed now
        merged_ = true;
        report += " meanFrames=" + std::to_string(std::lround(meanWeight_ * 100.0f) / 100.0);
        return report;
    }

    [[nodiscard]] bool merged() const noexcept { return merged_; }
    // Frames averaged per pixel, over the picture: what the noise variance is divided by.
    [[nodiscard]] float meanWeight() const noexcept { return meanWeight_; }

    // One row of the stacked pair, merged as LoficMerge.mergeRow does it: 1.0 = k x 959.
    void mergedRow(uint32_t y, float k, float rampLo, float rampHi, float* out) const {
        if (!merged_ || y >= rows_) return;
        const float scale = 1.0f / (k * float(kShortClip)), span = std::max(1.0f, rampHi - rampLo);
        const size_t o = size_t(y) * width_;
        for (uint32_t x = 0; x < width_; ++x) {
            const float inv = 1.0f / weight_[o + x];
            const float lv = sumL_[o + x] * inv, sv = sumS_[o + x] * inv;
            const float w = std::clamp((lv - rampLo) / span, 0.0f, 1.0f);
            out[x] = ((1.0f - w) * lv + w * k * sv) * scale;
        }
    }

   private:
    // Rawr 17U fork: per-channel blacks (B, G1, G2, R), from a "b,g1,g2,r" debug property or the default.
    static void readBlack(const char* key, int fallback, std::array<int, 4>& out) {
        out.fill(fallback);
        char value[PROP_VALUE_MAX] = {};
        if (__system_property_get(key, value) <= 0) return;
        std::array<int, 4> parsed{};
        const char* p = value;
        for (int i = 0; i < 4; ++i) {
            char* end = nullptr;
            const long v = std::strtol(p, &end, 10);
            if (end == p || v < fallback - 200 || v > fallback + 200) return;
            parsed[size_t(i)] = int(v);
            p = (*end == ',') ? end + 1 : end;
        }
        out = parsed;
    }
    std::array<int, 4> longBlack_{}, shortBlack_{};

    struct Frame {
        std::unique_ptr<int16_t[]> l, s;
    };

    template <typename Fn>
    static void parallelRows(uint32_t rows, Fn&& fn) {
        const uint32_t threads = std::clamp(std::thread::hardware_concurrency(), 1u, 8u);
        const uint32_t step = ((rows / threads) + 2u) & ~1u;
        std::vector<std::thread> pool;
        for (uint32_t y0 = 0; y0 < rows; y0 += step) pool.emplace_back([&fn, y0, y1 = std::min(rows, y0 + step)] { fn(y0, y1); });
        for (auto& t : pool) t.join();
    }

    // The Long summed over each Bayer cell (2x2): what the frames are aligned and compared on.
    void cellLuma(const Frame& f, std::vector<float>& out) const {
        const uint32_t cw = width_ / 2u, ch = rows_ / 2u;
        parallelRows(ch, [&](uint32_t y0, uint32_t y1) {
            for (uint32_t y = y0; y < y1; ++y) {
                const int16_t* a = f.l.get() + size_t(2u * y) * width_;
                const int16_t* b = a + width_;
                float* o = out.data() + size_t(y) * cw;
                for (uint32_t x = 0; x < cw; ++x) o[x] = float(a[2 * x]) + float(a[2 * x + 1]) + float(b[2 * x]) + float(b[2 * x + 1]);
            }
        });
    }

    // Mean absolute difference of b shifted by (dx, dy) against a, over a window; samples outside b are skipped.
    static double windowDifference(const float* a, const float* b, int w, int h, int x0, int y0, int x1, int y1, int dx,
                                   int dy, int step = 1) {
        double sum = 0.0;
        long count = 0;
        for (int y = y0; y < y1; y += step) {
            const int by = y + dy;
            if (by < 0 || by >= h) continue;
            const int xa = std::max(x0, -dx), xb = std::min(x1, w - dx);
            const float* ra = a + size_t(y) * w;
            const float* rb = b + size_t(by) * w;
            for (int x = xa; x < xb; x += step) {
                sum += std::fabs(ra[x] - rb[x + dx]);
                ++count;
            }
        }
        return count > 0 ? sum / double(count) : 1e30;
    }

    // A picture `factor` times smaller, each sample the mean of its block.
    static std::vector<float> shrink(const std::vector<float>& src, int w, int h, int factor) {
        const int sw = w / factor, sh = h / factor;
        std::vector<float> dst(size_t(sw) * sh);
        for (int y = 0; y < sh; ++y)
            for (int x = 0; x < sw; ++x) {
                double sum = 0.0;
                for (int j = 0; j < factor; ++j) {
                    const float* row = src.data() + size_t(y * factor + j) * w + size_t(x) * factor;
                    for (int i = 0; i < factor; ++i) sum += row[i];
                }
                dst[size_t(y) * sw + x] = float(sum / double(factor * factor));
            }
        return dst;
    }

    // The frame's shift against the reference, in cells, coarse to fine on averaged pictures (16x and 4x smaller,
    // then the cells themselves): each level looks around the one before, so a fine repeating pattern (a blind, a
    // fence) cannot pull the search onto its next period.
    static void globalShift(const std::vector<float>& ref, const std::vector<float>& frame, uint32_t cw, uint32_t ch,
                            int& outX, int& outY) {
        int fx = 0, fy = 0;
        for (const int factor : {kCoarse, 4, 1}) {
            const int reach = factor == kCoarse ? kCoarseSearch : 3;
            const int w = int(cw) / factor, h = int(ch) / factor;
            std::vector<float> smallA, smallB;
            if (factor > 1) {
                smallA = shrink(ref, int(cw), int(ch), factor);
                smallB = shrink(frame, int(cw), int(ch), factor);
            }
            const float* a = factor > 1 ? smallA.data() : ref.data();
            const float* b = factor > 1 ? smallB.data() : frame.data();
            const int margin = (kCoarseSearch * kCoarse) / factor + 4;
            const int step = factor == 1 ? 3 : 1;  // the full picture every third sample: plenty for one shift
            const int baseX = fx / factor, baseY = fy / factor;
            int bx = baseX, by = baseY;
            double best = 1e30;
            for (int dy = -reach; dy <= reach; ++dy)
                for (int dx = -reach; dx <= reach; ++dx) {
                    // A small pull towards the level before, so a flat scene does not wander.
                    const double d = windowDifference(a, b, w, h, margin, margin, w - margin, h - margin, baseX + dx,
                                                      baseY + dy, step) *
                                     (1.0 + 0.002 * (std::abs(dx) + std::abs(dy)));
                    if (d < best) {
                        best = d;
                        bx = baseX + dx;
                        by = baseY + dy;
                    }
                }
            fx = bx * factor;
            fy = by * factor;
        }
        outX = fx;
        outY = fy;
    }

    // The frame's shift over the picture, in cells: one per field tile, read between tile centres.
    struct Field {
        int tilesX = 0, tilesY = 0;
        std::vector<float> x, y;
        void at(float cx, float cy, int& outX, int& outY) const {
            const float span = float(kFieldTile * kFieldFactor);
            const float fx = std::clamp(cx / span - 0.5f, 0.0f, float(tilesX - 1));
            const float fy = std::clamp(cy / span - 0.5f, 0.0f, float(tilesY - 1));
            const int x0 = std::min(int(fx), tilesX - 1), y0 = std::min(int(fy), tilesY - 1);
            const int x1 = std::min(x0 + 1, tilesX - 1), y1 = std::min(y0 + 1, tilesY - 1);
            const float ax = fx - float(x0), ay = fy - float(y0);
            const auto mix = [&](const std::vector<float>& v) {
                const float top = v[size_t(y0) * tilesX + x0] * (1.0f - ax) + v[size_t(y0) * tilesX + x1] * ax;
                const float bottom = v[size_t(y1) * tilesX + x0] * (1.0f - ax) + v[size_t(y1) * tilesX + x1] * ax;
                return top * (1.0f - ay) + bottom * ay;
            };
            outX = int(std::lround(mix(x)));
            outY = int(std::lround(mix(y)));
        }
    };

    // A hand turns the phone as well as moving it, so the shift is not the same across the picture (16 pixels of
    // difference from corner to corner between frames 0.3 s apart, measured). The shift of each 256-pixel tile around
    // the frame's own, found on a picture 4 times smaller; a tile that stands out from its neighbours (nothing to
    // hold on to, or something moving) takes their median.
    static Field shiftField(const std::vector<float>& refSmall, const std::vector<float>& luma, uint32_t cw,
                            uint32_t ch, int gx, int gy) {
        const int w = int(cw) / kFieldFactor, h = int(ch) / kFieldFactor;
        const std::vector<float> small = shrink(luma, int(cw), int(ch), kFieldFactor);
        Field field;
        field.tilesX = std::max(1, w / kFieldTile);
        field.tilesY = std::max(1, h / kFieldTile);
        const size_t count = size_t(field.tilesX) * field.tilesY;
        std::vector<float> rawX(count), rawY(count);
        const int baseX = int(std::lround(float(gx) / kFieldFactor)), baseY = int(std::lround(float(gy) / kFieldFactor));
        parallelTiles(field.tilesY, [&](int ty0, int ty1) {
            for (int ty = ty0; ty < ty1; ++ty)
                for (int tx = 0; tx < field.tilesX; ++tx) {
                    const int x0 = tx * kFieldTile, y0 = ty * kFieldTile;
                    int bx = baseX, by = baseY;
                    double best = 1e30;
                    for (int dy = -kFieldSearch; dy <= kFieldSearch; ++dy)
                        for (int dx = -kFieldSearch; dx <= kFieldSearch; ++dx) {
                            const double d = windowDifference(refSmall.data(), small.data(), w, h, x0, y0,
                                                              x0 + kFieldTile, y0 + kFieldTile, baseX + dx, baseY + dy) *
                                             (1.0 + 0.01 * (std::abs(dx) + std::abs(dy)));
                            if (d < best) {
                                best = d;
                                bx = baseX + dx;
                                by = baseY + dy;
                            }
                        }
                    rawX[size_t(ty) * field.tilesX + tx] = float(bx * kFieldFactor);
                    rawY[size_t(ty) * field.tilesX + tx] = float(by * kFieldFactor);
                }
        });
        field.x.resize(count);
        field.y.resize(count);
        for (int ty = 0; ty < field.tilesY; ++ty)
            for (int tx = 0; tx < field.tilesX; ++tx) {
                float nx[9], ny[9];
                int n = 0;
                for (int j = std::max(0, ty - 1); j <= std::min(field.tilesY - 1, ty + 1); ++j)
                    for (int i = std::max(0, tx - 1); i <= std::min(field.tilesX - 1, tx + 1); ++i) {
                        nx[n] = rawX[size_t(j) * field.tilesX + i];
                        ny[n] = rawY[size_t(j) * field.tilesX + i];
                        ++n;
                    }
                std::nth_element(nx, nx + n / 2, nx + n);
                std::nth_element(ny, ny + n / 2, ny + n);
                field.x[size_t(ty) * field.tilesX + tx] = nx[n / 2];
                field.y[size_t(ty) * field.tilesX + tx] = ny[n / 2];
            }
        return field;
    }

    // Adds one frame to the accumulators; returns the weight it added, summed over the pixels.
    double mergeFrame(const Frame& ref, const Frame& f, const std::vector<float>& refLuma, const std::vector<float>& luma,
                      uint32_t cw, uint32_t ch, const Field& field, float gain) {
        const int tilesX = int((cw + kTileCells - 1) / kTileCells), tilesY = int((ch + kTileCells - 1) / kTileCells);
        // Long noise, in DN^2: 0.43 x gain per DN of signal, and the read noise (0.45 + 0.45 x gain) squared; a cell
        // is four pixels. Short noise: 1 DN is about 480 electrons, read variance 0.52 (measured 29 Nov 2026).
        const float shot = 0.43f * gain, readSd = 0.45f + 0.45f * gain, read4 = 4.0f * readSd * readSd;
        std::vector<double> added(size_t(tilesY), 0.0);
        parallelTiles(tilesY, [&](int ty0, int ty1) {
            std::vector<float> ratio(size_t(kTileCells) * kTileCells);
            for (int ty = ty0; ty < ty1; ++ty)
                for (int tx = 0; tx < tilesX; ++tx) {
                    const int x0 = tx * kTileCells, y0 = ty * kTileCells;
                    const int x1 = std::min(int(cw), x0 + kTileCells), y1 = std::min(int(ch), y0 + kTileCells);
                    // The tile's own shift, around the field's here.
                    int gx = 0, gy = 0;
                    field.at(0.5f * float(x0 + x1), 0.5f * float(y0 + y1), gx, gy);
                    int sx = gx, sy = gy;
                    double best = 1e30;
                    for (int dy = -kTileSearch; dy <= kTileSearch; ++dy)
                        for (int dx = -kTileSearch; dx <= kTileSearch; ++dx) {
                            const double d = windowDifference(refLuma.data(), luma.data(), int(cw), int(ch), x0, y0, x1,
                                                              y1, gx + dx, gy + dy) *
                                             (1.0 + 0.01 * (std::abs(dx) + std::abs(dy)));
                            if (d < best) {
                                best = d;
                                sx = gx + dx;
                                sy = gy + dy;
                            }
                        }
                    // How far each cell is from the reference, against the noise two frames have between them.
                    const int tw = x1 - x0, th = y1 - y0;
                    for (int y = y0; y < y1; ++y)
                        for (int x = x0; x < x1; ++x) {
                            const int fx = x + sx, fy = y + sy;
                            float r = 1e9f;
                            if (fx >= 0 && fy >= 0 && fx < int(cw) && fy < int(ch)) {
                                const float a = refLuma[size_t(y) * cw + x], b = luma[size_t(fy) * cw + fx];
                                if (a < 4.0f * 13000.0f && b < 4.0f * 13000.0f) {
                                    const float d = b - a;
                                    r = d * d / (2.0f * (shot * std::max(a, 0.0f) + read4));
                                } else {
                                    // The Long is at its clip: compare the Short.
                                    const float sa = shortCell(ref, x, y), sb = shortCell(f, fx, fy);
                                    const float d = sb - sa;
                                    r = d * d / (2.0f * (std::max(sa, 0.0f) / 480.0f + 4.0f * 0.52f));
                                }
                            }
                            ratio[size_t(y - y0) * kTileCells + (x - x0)] = r;
                        }
                    for (int y = 0; y < th; ++y)
                        for (int x = 0; x < tw; ++x) {
                            // The mean over 3x3 cells: noise alone gives about 1, a real difference much more.
                            float sum = 0.0f;
                            int count = 0;
                            for (int j = std::max(0, y - 1); j <= std::min(th - 1, y + 1); ++j)
                                for (int i = std::max(0, x - 1); i <= std::min(tw - 1, x + 1); ++i) {
                                    sum += ratio[size_t(j) * kTileCells + i];
                                    ++count;
                                }
                            const float mean = sum / float(count);
                            const float w = std::clamp((4.0f - mean) / 2.0f, 0.0f, 1.0f);  // 1 up to 2, 0 from 4
                            if (w <= 0.0f) continue;
                            const int cx = x0 + x, cy = y0 + y, fx = cx + sx, fy = cy + sy;
                            for (int j = 0; j < 2; ++j) {
                                const size_t o = size_t(2 * cy + j) * width_ + size_t(2 * cx);
                                const size_t p = size_t(2 * fy + j) * width_ + size_t(2 * fx);
                                for (int i = 0; i < 2; ++i) {
                                    sumL_[o + i] += w * float(f.l[p + i]);
                                    sumS_[o + i] += w * float(f.s[p + i]);
                                    weight_[o + i] += w;
                                }
                            }
                            added[size_t(ty)] += 4.0 * w;
                        }
                }
        });
        double total = 0.0;
        for (double a : added) total += a;
        return total;
    }

    float shortCell(const Frame& f, int x, int y) const {
        const int16_t* a = f.s.get() + size_t(2 * y) * width_ + size_t(2 * x);
        return float(a[0]) + float(a[1]) + float(a[width_]) + float(a[width_ + 1]);
    }

    template <typename Fn>
    static void parallelTiles(int tilesY, Fn&& fn) {
        const int threads = int(std::clamp(std::thread::hardware_concurrency(), 1u, 8u));
        const int step = std::max(1, (tilesY + threads - 1) / threads);
        std::vector<std::thread> pool;
        for (int y0 = 0; y0 < tilesY; y0 += step) pool.emplace_back([&fn, y0, y1 = std::min(tilesY, y0 + step)] { fn(y0, y1); });
        for (auto& t : pool) t.join();
    }

    uint32_t width_, rows_;
    std::vector<Frame> frames_;
    std::vector<float> sumL_, sumS_, weight_;
    float meanWeight_ = 1.0f;
    bool merged_ = false;
};
}  // namespace rawrcam::imaging
