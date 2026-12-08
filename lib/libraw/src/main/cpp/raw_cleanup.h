// Spektrafilm for Android -- opt-in RAW clean-up: hot pixels, luma and chroma noise (#259). GPLv3.
//
// Every step is off by default and, when off, leaves every decoded byte unchanged.
// Hot-pixel correction works on the Bayer mosaic before demosaic, where a stuck photosite
// is still one sample; after demosaic it would already be a coloured 3x3 blob. Luma and
// chroma noise reduction work on the final linear ProPhoto float image.
#ifndef SPECTRAFILM_RAW_CLEANUP_H
#define SPECTRAFILM_RAW_CLEANUP_H

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <thread>
#include <utility>
#include <vector>

namespace spectrafilm {
namespace cleanup {

inline bool cancelled(const std::atomic<bool>* flag) {
    return flag != nullptr && flag->load(std::memory_order_acquire);
}

// A photosite is hot when, above black, it is brighter than kHotFloor of the usable
// range AND more than kHotRatio times the brightest of its four same-colour neighbours
// (two photosites away in a 2x2 Bayer mosaic). Conservative on purpose: real point
// highlights are spread by the lens and the AA filter onto their same-colour neighbours,
// a stuck photosite is not. A hot photosite is replaced by the mean of the middle two of
// those four neighbours (their median), read from the uncorrected mosaic so that one
// correction can never feed the next.
constexpr float kHotFloor = 0.05f;
constexpr float kHotRatio = 4.0f;

// Returns the number of photosites corrected, or -1 if cancelled. `pitch` is in
// samples. `black` and `maximum` are code values; a frame without usable range is a no-op.
inline long correctHotPixelsBayer(std::uint16_t* mosaic, int width, int height,
                                  std::size_t pitch, unsigned black, unsigned maximum,
                                  const std::atomic<bool>* cancel = nullptr) {
    if (mosaic == nullptr || width < 5 || height < 5 || maximum <= black ||
        pitch < static_cast<std::size_t>(width)) {
        return 0;
    }
    const float range = static_cast<float>(maximum - black);
    const float floor = kHotFloor * range;
    const auto above = [black](std::uint16_t v) {
        return v > black ? static_cast<float>(v - black) : 0.0f;
    };
    std::vector<std::pair<std::size_t, std::uint16_t>> fixes;
    for (int y = 2; y < height - 2; ++y) {
        if (((y - 2) & 63) == 0 && cancelled(cancel)) return -1;
        const std::uint16_t* row = mosaic + static_cast<std::size_t>(y) * pitch;
        for (int x = 2; x < width - 2; ++x) {
            const float v = above(row[x]);
            if (v <= floor) continue;
            std::uint16_t n[4] = {
                row[x - 2], row[x + 2],
                row[static_cast<std::ptrdiff_t>(x) - static_cast<std::ptrdiff_t>(2 * pitch)],
                row[x + 2 * pitch],
            };
            const float brightest = above(std::max(std::max(n[0], n[1]),
                                                   std::max(n[2], n[3])));
            if (v <= kHotRatio * brightest) continue;
            std::sort(n, n + 4);
            const unsigned median = (static_cast<unsigned>(n[1]) + n[2] + 1U) / 2U;
            fixes.emplace_back(static_cast<std::size_t>(y) * pitch + x,
                               static_cast<std::uint16_t>(median));
        }
    }
    for (const auto& fix : fixes) mosaic[fix.first] = fix.second;
    return static_cast<long>(fixes.size());
}

// Noise reduction (luminance and colour), after the Lightroom/Capture One model: remove
// what looks like noise at each scale and keep what stands above it, instead of blurring.
// The final linear ProPhoto image is split into L = (R+2G+B)/4 and the colour differences
// a = R-G, b = B-G. Each is decomposed with an a-trous B3-spline wavelet (luma 4 scales,
// colour 6, since chroma noise is blotchy and coarse) and every detail coefficient is shrunk
// by a non-negative garrote at k * sigma, where sigma is the noise of that plane and scale
// at the pixel's local brightness, measured from the image itself (the flattest blocks of
// each brightness bin). So the strength means the same at any ISO and on any lens, and
// edges and texture well above the noise survive. 0 is an exact no-op for each plane.
constexpr int kLumaLevels = 4;
constexpr int kChromaLevels = 6;
constexpr int kNoiseBins = 16;      // local luma, 1 EV per bin, from 2^-14
constexpr float kNoiseBinLog0 = -14.0f;
constexpr int kNoiseBlock = 16;     // block edge for the noise statistics
constexpr int kDenoiseTile = 512;   // interior edge of a processing tile
// Threshold multiplier of sigma at strength 100.
constexpr float kLumaKAtFull = 3.0f;
constexpr float kChromaKAtFull = 6.0f;

// Rows/columns a decomposition of `levels` scales reads beyond a pixel.
constexpr int waveletReach(int levels) { return 2 * ((1 << levels) - 1); }
constexpr int kDenoiseHalo = waveletReach(kChromaLevels);

// One B3-spline smoothing [1 4 6 4 1]/16 with holes `step`, edges clamped. `tmp` is w*h.
inline void atrousSmooth(const float* in, float* out, float* tmp, int w, int h, int step) {
    const auto cl = [](int i, int n) { return i < 0 ? 0 : (i >= n ? n - 1 : i); };
    for (int y = 0; y < h; ++y) {
        const float* r = in + static_cast<std::size_t>(y) * w;
        float* o = tmp + static_cast<std::size_t>(y) * w;
        const int lo = std::min(2 * step, w), hi = std::max(lo, w - 2 * step);
        for (int x = 0; x < lo; ++x)
            o[x] = (r[cl(x - 2 * step, w)] + r[cl(x + 2 * step, w)] +
                    4.0f * (r[cl(x - step, w)] + r[cl(x + step, w)]) + 6.0f * r[x]) * 0.0625f;
        for (int x = lo; x < hi; ++x)
            o[x] = (r[x - 2 * step] + r[x + 2 * step] + 4.0f * (r[x - step] + r[x + step]) +
                    6.0f * r[x]) * 0.0625f;
        for (int x = hi; x < w; ++x)
            o[x] = (r[cl(x - 2 * step, w)] + r[cl(x + 2 * step, w)] +
                    4.0f * (r[cl(x - step, w)] + r[cl(x + step, w)]) + 6.0f * r[x]) * 0.0625f;
    }
    const std::size_t W = static_cast<std::size_t>(w);
    for (int y = 0; y < h; ++y) {
        const float* m2 = tmp + cl(y - 2 * step, h) * W;
        const float* m1 = tmp + cl(y - step, h) * W;
        const float* c0 = tmp + y * W;
        const float* p1 = tmp + cl(y + step, h) * W;
        const float* p2 = tmp + cl(y + 2 * step, h) * W;
        float* o = out + y * W;
        for (std::size_t x = 0; x < W; ++x)
            o[x] = (m2[x] + p2[x] + 4.0f * (m1[x] + p1[x]) + 6.0f * c0[x]) * 0.0625f;
    }
}

// Decomposes `plane` (overwritten) into `levels` scales: hook(level, cur, next) sees each
// approximation and the next coarser one (detail = cur - next); returns the coarse residual.
struct WaveletScratch {
    std::vector<float> next, tmp;
};
template <class Hook>
inline const float* waveletLevels(std::vector<float>& plane, int w, int h, int levels,
                                  WaveletScratch& s, Hook&& hook) {
    const std::size_t n = static_cast<std::size_t>(w) * h;
    s.next.resize(n);
    s.tmp.resize(n);
    for (int l = 0; l < levels; ++l) {
        atrousSmooth(plane.data(), s.next.data(), s.tmp.data(), w, h, 1 << l);
        hook(l, plane.data(), s.next.data());
        plane.swap(s.next);
    }
    return plane.data();
}

// Noise per plane (L, a, b), scale and brightness bin, in the plane's own units.
struct NoiseTable {
    float sigma[3][kChromaLevels][kNoiseBins] = {};
};

// Upper bound of noise at scale l relative to scale 0, luma and chroma (see measureNoise).
constexpr float kNoiseScaleRatio[2][kChromaLevels] = {
    {1.0f, 0.4f, 0.18f, 0.08f, 0.04f, 0.02f},
    {1.0f, 0.9f, 0.5f, 0.25f, 0.12f, 0.06f},
};

inline float noiseBinPos(float localLuma) {
    const float l = std::log2(std::max(localLuma, 1e-7f)) - kNoiseBinLog0;
    return std::clamp(l, 0.0f, static_cast<float>(kNoiseBins - 1));
}

// A tile: the region [rx0,rx1) x [ry0,ry1) of the image split into L, a, b planes, and
// the local brightness position of every pixel (L smoothed over ~6 px).
struct DenoiseTile {
    int w = 0, h = 0;
    std::vector<float> plane[3], binPos;
    WaveletScratch s;
    std::vector<float> acc;
};

inline void loadTile(const float* rgb, std::size_t imgW, int rx0, int ry0, int rx1, int ry1,
                     DenoiseTile& t) {
    t.w = rx1 - rx0;
    t.h = ry1 - ry0;
    const std::size_t n = static_cast<std::size_t>(t.w) * t.h;
    for (auto& p : t.plane) p.resize(n);
    for (int y = 0; y < t.h; ++y) {
        const float* row = rgb + (static_cast<std::size_t>(ry0 + y) * imgW + rx0) * 3U;
        for (int x = 0; x < t.w; ++x) {
            const float* px = row + static_cast<std::size_t>(x) * 3U;
            const std::size_t i = static_cast<std::size_t>(y) * t.w + x;
            t.plane[0][i] = 0.25f * px[0] + 0.5f * px[1] + 0.25f * px[2];
            t.plane[1][i] = px[0] - px[1];
            t.plane[2][i] = px[2] - px[1];
        }
    }
    std::vector<float> guide = t.plane[0];
    t.s.next.resize(n);
    t.s.tmp.resize(n);
    atrousSmooth(guide.data(), t.s.next.data(), t.s.tmp.data(), t.w, t.h, 1);
    atrousSmooth(t.s.next.data(), guide.data(), t.s.tmp.data(), t.w, t.h, 2);
    t.binPos.resize(n);
    for (std::size_t i = 0; i < n; ++i) t.binPos[i] = noiseBinPos(guide[i]);
}

// Measures the noise table on up to a 3x3 grid of sample tiles: per plane, scale and
// brightness bin, the 20th percentile of the mean |detail| of kNoiseBlock blocks (the
// flattest ones, where detail is noise), as a Gaussian sigma. Independent of how the
// image is later tiled, so a banded run equals a whole one.
inline NoiseTable measureNoise(const float* rgb, int width, int height) {
    std::vector<float> stats[3][kChromaLevels][kNoiseBins];
    const int nx = width > 3 * kDenoiseTile ? 3 : 1, ny = height > 3 * kDenoiseTile ? 3 : 1;
    DenoiseTile t;
    for (int gy = 0; gy < ny; ++gy) {
        for (int gx = 0; gx < nx; ++gx) {
            const int sw = nx == 1 ? width : kDenoiseTile, sh = ny == 1 ? height : kDenoiseTile;
            const int ix0 = nx == 1 ? 0 : (width * (2 * gx + 1)) / 6 - sw / 2;
            const int iy0 = ny == 1 ? 0 : (height * (2 * gy + 1)) / 6 - sh / 2;
            const int rx0 = std::max(0, ix0 - kDenoiseHalo), ry0 = std::max(0, iy0 - kDenoiseHalo);
            const int rx1 = std::min(width, ix0 + sw + kDenoiseHalo);
            const int ry1 = std::min(height, iy0 + sh + kDenoiseHalo);
            loadTile(rgb, static_cast<std::size_t>(width), rx0, ry0, rx1, ry1, t);
            const int bx0 = ix0 - rx0, by0 = iy0 - ry0;
            for (int c = 0; c < 3; ++c) {
                waveletLevels(t.plane[c], t.w, t.h, c == 0 ? kLumaLevels : kChromaLevels, t.s,
                              [&](int l, const float* cur, const float* next) {
                    for (int by = by0; by + kNoiseBlock <= by0 + sh; by += kNoiseBlock)
                        for (int bx = bx0; bx + kNoiseBlock <= bx0 + sw; bx += kNoiseBlock) {
                            double sum = 0, pos = 0;
                            for (int y = by; y < by + kNoiseBlock; ++y)
                                for (int x = bx; x < bx + kNoiseBlock; ++x) {
                                    const std::size_t i = static_cast<std::size_t>(y) * t.w + x;
                                    sum += std::fabs(cur[i] - next[i]);
                                    pos += t.binPos[i];
                                }
                            const double area = kNoiseBlock * kNoiseBlock;
                            if (sum / area < 1e-7) continue;  // clipped or synthetic flat: no noise to learn
                            const int bin = static_cast<int>(std::lround(pos / area));
                            stats[c][l][bin].push_back(static_cast<float>(sum / area));
                        }
                });
            }
        }
    }
    NoiseTable table;
    for (int c = 0; c < 3; ++c)
        for (int l = 0; l < kChromaLevels; ++l) {
            float* sig = table.sigma[c][l];
            std::vector<int> valid;
            for (int b = 0; b < kNoiseBins; ++b) {
                auto& v = stats[c][l][b];
                if (v.size() < 8) continue;
                const std::size_t k = v.size() / 5;
                std::nth_element(v.begin(), v.begin() + k, v.end());
                sig[b] = v[k] / 0.7979f;  // mean |x| of a Gaussian is 0.798 sigma
                valid.push_back(b);
            }
            for (int b = 0; b < kNoiseBins; ++b) {  // empty bins: the nearest measured one
                if (valid.empty() || sig[b] > 0.0f) continue;
                int best = valid[0];
                for (int v : valid)
                    if (std::abs(v - b) < std::abs(best - b)) best = v;
                sig[b] = sig[best];
            }
            // In textured photos the flattest blocks of a coarse scale or a bright bin can still
            // be texture. Noise cannot exceed: the finest scale's noise times its pure-noise ratio
            // for this scale (measured on demosaiced phone RAW, out of focus), nor 1.6x per EV more
            // than the bin below (shot noise grows 1.41x).
            if (l > 0)
                for (int b = 0; b < kNoiseBins; ++b)
                    sig[b] = std::min(sig[b], table.sigma[c][0][b] * kNoiseScaleRatio[c == 0 ? 0 : 1][l]);
            for (int b = 1; b < kNoiseBins; ++b)
                if (sig[b - 1] > 0.0f) sig[b] = std::min(sig[b], 1.6f * sig[b - 1]);
        }
    return table;
}

// Denoises one plane of a loaded tile in place: detail shrunk at k * sigma(scale, brightness).
inline void shrinkPlane(DenoiseTile& t, int c, int levels, float k, const NoiseTable& table) {
    const std::size_t n = static_cast<std::size_t>(t.w) * t.h;
    t.acc.assign(n, 0.0f);
    const float* coarse = waveletLevels(t.plane[c], t.w, t.h, levels, t.s,
                                        [&](int l, const float* cur, const float* next) {
        const float* sig = table.sigma[c][l];
        for (std::size_t i = 0; i < n; ++i) {
            const float d = cur[i] - next[i];
            const float p = t.binPos[i];
            const int b = std::min(static_cast<int>(p), kNoiseBins - 2);
            const float f = p - static_cast<float>(b);
            const float thr = k * (sig[b] + f * (sig[b + 1] - sig[b]));
            // Non-negative garrote: zero below the threshold, nearly untouched far above it.
            const float d2 = d * d, t2 = thr * thr;
            t.acc[i] += d2 > t2 ? d - t2 / d : 0.0f;
        }
    });
    for (std::size_t i = 0; i < n; ++i) t.acc[i] += coarse[i];
    t.plane[c].swap(t.acc);
}

// `lumaStrength` and `chromaStrength` are 0..100. Returns false if cancelled (the image may
// then be partly processed). `tile` exists for tests; production callers keep the default.
inline bool reduceNoise(float* rgb, int width, int height, float lumaStrength,
                        float chromaStrength, const std::atomic<bool>* cancel = nullptr,
                        int tile = kDenoiseTile) {
    const auto unit = [](float s) { return s > 0.0f ? std::min(s, 100.0f) / 100.0f : 0.0f; };
    const float kL = unit(lumaStrength) * kLumaKAtFull;
    const float kC = unit(chromaStrength) * kChromaKAtFull;
    if (rgb == nullptr || width <= 0 || height <= 0 || (kL <= 0.0f && kC <= 0.0f)) return true;
    tile = std::max(tile, kDenoiseHalo + 2);  // a band's halo reaches back one band only
    const NoiseTable table = measureNoise(rgb, width, height);
    if (cancelled(cancel)) return false;

    // Bands of `tile` rows, split into tiles across. A band's result waits in `out` until
    // the band is done (its tiles read each other's original pixels); its last kDenoiseHalo
    // rows wait one band more, in `stash`, since the next band reads them as its halo.
    const std::size_t W = static_cast<std::size_t>(width);
    std::vector<float> out, stash;
    int stashY0 = 0, stashRows = 0;
    const int threads = std::max(1, std::min(4, static_cast<int>(std::thread::hardware_concurrency())));
    std::vector<DenoiseTile> tiles(threads);
    for (int top = 0; top < height; top += tile) {
        const int bottom = std::min(height, top + tile);
        out.resize(static_cast<std::size_t>(bottom - top) * W * 3U);
        const int ntx = (width + tile - 1) / tile;
        std::atomic<int> next{0};
        std::atomic<bool> stop{false};
        const auto worker = [&](DenoiseTile& t) {
            for (int tx = next++; tx < ntx && !stop; tx = next++) {
                if (cancelled(cancel)) { stop = true; return; }
                const int x0 = tx * tile, x1 = std::min(width, x0 + tile);
                const int rx0 = std::max(0, x0 - kDenoiseHalo), rx1 = std::min(width, x1 + kDenoiseHalo);
                const int ry0 = std::max(0, top - kDenoiseHalo), ry1 = std::min(height, bottom + kDenoiseHalo);
                loadTile(rgb, W, rx0, ry0, rx1, ry1, t);
                if (kL > 0.0f) shrinkPlane(t, 0, kLumaLevels, kL, table);
                if (kC > 0.0f) {
                    shrinkPlane(t, 1, kChromaLevels, kC, table);
                    shrinkPlane(t, 2, kChromaLevels, kC, table);
                }
                for (int y = top; y < bottom; ++y)
                    for (int x = x0; x < x1; ++x) {
                        const std::size_t i = static_cast<std::size_t>(y - ry0) * t.w + (x - rx0);
                        const float a = t.plane[1][i], b = t.plane[2][i];
                        const float g = t.plane[0][i] - 0.25f * (a + b);
                        float* o = &out[(static_cast<std::size_t>(y - top) * W + x) * 3U];
                        o[0] = g + a;
                        o[1] = g;
                        o[2] = g + b;
                    }
            }
        };
        std::vector<std::thread> pool;
        for (int i = 1; i < std::min(threads, ntx); ++i) pool.emplace_back(worker, std::ref(tiles[i]));
        worker(tiles[0]);
        for (auto& th : pool) th.join();
        if (stop) return false;
        // The previous band's held rows have now been read for the last time.
        std::copy(stash.begin(), stash.begin() + static_cast<std::ptrdiff_t>(stashRows * W * 3U),
                  rgb + static_cast<std::size_t>(stashY0) * W * 3U);
        const int direct = bottom < height ? bottom - kDenoiseHalo : bottom;
        std::copy(out.begin(), out.begin() + static_cast<std::ptrdiff_t>((direct - top) * W * 3U),
                  rgb + static_cast<std::size_t>(top) * W * 3U);
        stashY0 = direct;
        stashRows = bottom - direct;
        stash.assign(out.begin() + static_cast<std::ptrdiff_t>((direct - top) * W * 3U), out.end());
    }
    return true;
}

}  // namespace cleanup
}  // namespace spectrafilm

#endif
