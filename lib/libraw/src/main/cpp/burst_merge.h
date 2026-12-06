/*
 * Spektrafilm for Android — multi-frame RAW merge (HDR+-style, spatial domain). GPLv3.
 *
 * Merges a burst of same-exposure Bayer frames into one Bayer frame: no demosaic, no
 * sharpening, no spatial denoise, so the result is still a RAW. Steps:
 *  1. reference = the sharpest of the first three frames;
 *  2. tile alignment, coarse to fine, on a pyramid of 2x2-quad grey images (even Bayer
 *     shifts only, so every sample keeps its CFA colour);
 *  3. per tile, each frame is weighted by how well it matches the reference beyond the
 *     expected noise (moving things fall back to the reference), and single pixels far
 *     outside the noise are dropped;
 *  4. overlapping tiles are blended with raised-cosine windows that sum to one.
 * Header-only and free of JNI so it builds and tests on a desktop compiler.
 */
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

namespace sfburst {

/** One RAW_SENSOR frame: 16-bit Bayer samples in native byte order. */
struct Frame {
    const uint8_t* data;
    int rowStrideBytes;
};

struct Params {
    int width = 0, height = 0;  // even
    float black[4] = {0, 0, 0, 0};  // per CFA position (x & 1) + 2 * (y & 1)
    float white = 1023;
    // DNG/Camera2 noise model: variance = S * x + O, x normalised to 0..1 above black.
    float noiseS = 1e-4f, noiseO = 1e-6f;
    int outShift = 0;  // output is scaled by 2^outShift (black and white too)
    int threads = 4;
};

struct Result {
    int reference = 0;
    float meanFrames = 1;  // average effective number of frames merged
};

namespace detail {

constexpr int kTile = 16;         // alignment tile, grey pixels
constexpr int kMergeStride = 8;   // merge grid stride, grey pixels (half a tile)
constexpr int kLevels = 4;        // grey pyramid levels (1, 1/2, 1/4, 1/8)
constexpr float kTileC = 2.0f;    // tile mismatch tolerance, in noise variances
constexpr float kPixelK = 3.0f;   // per-pixel rejection, in noise sigmas

inline uint16_t sample(const Frame& f, int x, int y) {
    uint16_t v;
    std::memcpy(&v, f.data + static_cast<size_t>(y) * f.rowStrideBytes + static_cast<size_t>(x) * 2, 2);
    return v;
}

struct Img {
    int w = 0, h = 0;
    std::vector<float> p;
    float at(int x, int y) const {
        x = std::clamp(x, 0, w - 1);
        y = std::clamp(y, 0, h - 1);
        return p[static_cast<size_t>(y) * w + x];
    }
    const float* row(int y) const { return p.data() + static_cast<size_t>(y) * w; }
};

/** Level 0: the mean of each 2x2 Bayer quad. */
inline Img greyOf(const Frame& f, int W, int H) {
    Img g;
    g.w = W / 2;
    g.h = H / 2;
    g.p.resize(static_cast<size_t>(g.w) * g.h);
    for (int y = 0; y < g.h; ++y) {
        for (int x = 0; x < g.w; ++x) {
            const int bx = 2 * x, by = 2 * y;
            g.p[static_cast<size_t>(y) * g.w + x] = 0.25f * (sample(f, bx, by) + sample(f, bx + 1, by) +
                                                             sample(f, bx, by + 1) + sample(f, bx + 1, by + 1));
        }
    }
    return g;
}

inline Img half(const Img& s) {
    Img d;
    d.w = std::max(1, s.w / 2);
    d.h = std::max(1, s.h / 2);
    d.p.resize(static_cast<size_t>(d.w) * d.h);
    for (int y = 0; y < d.h; ++y)
        for (int x = 0; x < d.w; ++x)
            d.p[static_cast<size_t>(y) * d.w + x] =
                0.25f * (s.at(2 * x, 2 * y) + s.at(2 * x + 1, 2 * y) + s.at(2 * x, 2 * y + 1) + s.at(2 * x + 1, 2 * y + 1));
    return d;
}

inline std::vector<Img> pyramid(const Frame& f, int W, int H) {
    std::vector<Img> pyr;
    pyr.push_back(greyOf(f, W, H));
    for (int l = 1; l < kLevels; ++l) pyr.push_back(half(pyr.back()));
    return pyr;
}

/** Sum of absolute differences of a kTile square at (ox,oy) in ref vs (ox+dx,oy+dy) in alt. */
inline float sad(const Img& ref, const Img& alt, int ox, int oy, int dx, int dy) {
    float s = 0;
    const bool inside = ox >= 0 && oy >= 0 && ox + kTile <= ref.w && oy + kTile <= ref.h &&
                        ox + dx >= 0 && oy + dy >= 0 && ox + dx + kTile <= alt.w && oy + dy + kTile <= alt.h;
    if (inside) {
        for (int y = 0; y < kTile; ++y) {
            const float* r = ref.row(oy + y) + ox;
            const float* a = alt.row(oy + dy + y) + ox + dx;
            for (int x = 0; x < kTile; ++x) s += std::fabs(a[x] - r[x]);
        }
    } else {
        for (int y = 0; y < kTile; ++y)
            for (int x = 0; x < kTile; ++x) s += std::fabs(alt.at(ox + dx + x, oy + dy + y) - ref.at(ox + x, oy + y));
    }
    return s;
}

inline void search(const Img& ref, const Img& alt, int ox, int oy, int gx, int gy, int r, int& bx, int& by) {
    // Start at the guess so ties keep it (no drift on flat tiles).
    float best = sad(ref, alt, ox, oy, gx, gy);
    bx = gx;
    by = gy;
    for (int dy = -r; dy <= r; ++dy)
        for (int dx = -r; dx <= r; ++dx) {
            if (dx == 0 && dy == 0) continue;
            const float c = sad(ref, alt, ox, oy, gx + dx, gy + dy);
            if (c < best) { best = c; bx = gx + dx; by = gy + dy; }
        }
}

/**
 * Displacement (grey pixels) of [alt] against [ref] for every merge-grid tile: tile (i,j)
 * has its grey origin at (i*8-8, j*8-8). Coarse levels use non-overlapping tiles.
 */
inline void align(const std::vector<Img>& ref, const std::vector<Img>& alt, int nx, int ny, std::vector<int>& out) {
    std::vector<int> prev;  // (dx,dy) per tile at the coarser level
    int pnx = 0, pny = 0;
    for (int l = kLevels - 1; l >= 1; --l) {
        const Img& r = ref[l];
        const int tnx = (r.w + kTile - 1) / kTile, tny = (r.h + kTile - 1) / kTile;
        std::vector<int> cur(static_cast<size_t>(tnx) * tny * 2);
        for (int ty = 0; ty < tny; ++ty)
            for (int tx = 0; tx < tnx; ++tx) {
                int gx = 0, gy = 0;
                if (!prev.empty()) {
                    const int px = std::clamp((tx * kTile + kTile / 2) / 2 / kTile, 0, pnx - 1);
                    const int py = std::clamp((ty * kTile + kTile / 2) / 2 / kTile, 0, pny - 1);
                    gx = 2 * prev[(static_cast<size_t>(py) * pnx + px) * 2];
                    gy = 2 * prev[(static_cast<size_t>(py) * pnx + px) * 2 + 1];
                }
                int bx, by;
                search(r, alt[l], tx * kTile, ty * kTile, gx, gy, l == kLevels - 1 ? 4 : 2, bx, by);
                cur[(static_cast<size_t>(ty) * tnx + tx) * 2] = bx;
                cur[(static_cast<size_t>(ty) * tnx + tx) * 2 + 1] = by;
            }
        prev.swap(cur);
        pnx = tnx;
        pny = tny;
    }
    out.assign(static_cast<size_t>(nx) * ny * 2, 0);
    for (int j = 0; j < ny; ++j)
        for (int i = 0; i < nx; ++i) {
            const int ox = i * kMergeStride - kMergeStride, oy = j * kMergeStride - kMergeStride;
            const int px = std::clamp((ox + kTile / 2) / 2 / kTile, 0, pnx - 1);
            const int py = std::clamp((oy + kTile / 2) / 2 / kTile, 0, pny - 1);
            int bx, by;
            search(ref[0], alt[0], ox, oy, 2 * prev[(static_cast<size_t>(py) * pnx + px) * 2],
                   2 * prev[(static_cast<size_t>(py) * pnx + px) * 2 + 1], 2, bx, by);
            out[(static_cast<size_t>(j) * nx + i) * 2] = bx;
            out[(static_cast<size_t>(j) * nx + i) * 2 + 1] = by;
        }
}

/** Mean absolute horizontal grey gradient on every 4th quad row: higher = sharper. */
inline double sharpness(const Frame& f, int W, int H) {
    double s = 0;
    for (int y = 0; y + 1 < H; y += 8) {
        float prev = -1;
        for (int x = 0; x + 1 < W; x += 2) {
            const float g = sample(f, x, y) + sample(f, x + 1, y) + sample(f, x, y + 1) + sample(f, x + 1, y + 1);
            if (prev >= 0) s += std::fabs(g - prev);
            prev = g;
        }
    }
    return s;
}

template <class F>
inline void parallelFor(int n, int threads, F&& fn) {
    threads = std::max(1, std::min(threads, n));
    if (threads == 1) {
        for (int i = 0; i < n; ++i) fn(i);
        return;
    }
    std::atomic<int> next{0};
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; ++t)
        pool.emplace_back([&] {
            for (int i = next++; i < n; i = next++) fn(i);
        });
    for (auto& th : pool) th.join();
}

}  // namespace detail

/**
 * Merge [frames] into [out] (dense width*height 16-bit samples, native byte order, scaled by
 * 2^outShift with the black level). Returns the reference frame and the mean frame count.
 */
inline Result merge(const std::vector<Frame>& frames, const Params& p, uint16_t* out) {
    using namespace detail;
    const int W = p.width, H = p.height, N = static_cast<int>(frames.size());
    Result res;

    // 1. Reference: the sharpest of the first three (the shutter press shakes the first).
    double bestSharp = -1;
    for (int i = 0; i < std::min(N, 3); ++i) {
        const double s = sharpness(frames[i], W, H);
        if (s > bestSharp) { bestSharp = s; res.reference = i; }
    }
    const int ref = res.reference;

    // 2. Alignment, one alternate frame per worker.
    const int nx = (W / 2 - 1) / kMergeStride + 2, ny = (H / 2 - 1) / kMergeStride + 2;
    const std::vector<Img> refPyr = pyramid(frames[ref], W, H);
    std::vector<std::vector<int>> disp(N);
    disp[ref].assign(static_cast<size_t>(nx) * ny * 2, 0);
    std::vector<int> alts;
    for (int i = 0; i < N; ++i)
        if (i != ref) alts.push_back(i);
    parallelFor(static_cast<int>(alts.size()), p.threads, [&](int k) {
        const int i = alts[k];
        align(refPyr, pyramid(frames[i], W, H), nx, ny, disp[i]);
    });

    // 3+4. Merge tiles (32x32 Bayer, stride 16) into a float accumulator.
    constexpr int T = 2 * kTile, S = 2 * kMergeStride;
    float win[T];
    for (int k = 0; k < T; ++k) win[k] = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * (k + 0.5f) / T);
    const float range = std::max(1.0f, p.white - 0.25f * (p.black[0] + p.black[1] + p.black[2] + p.black[3]));
    const float varS = p.noiseS * range, varO = p.noiseO * range * range;
    auto noiseVar = [&](float v) { return std::max(varS * std::max(v, 0.0f) + varO, 1e-3f); };

    std::vector<float> acc(static_cast<size_t>(W) * H, 0.0f);
    std::vector<double> rowFrames(ny, 0.0);
    // Even tile rows, then odd ones: rows of one parity never overlap, so no two threads
    // write the same accumulator pixel.
    for (int parity = 0; parity < 2; ++parity) {
        const int rows = (ny - parity + 1) / 2;
        parallelFor(rows, p.threads, [&](int r) {
            const int j = 2 * r + parity;
            std::vector<float> wTile(N);
            std::vector<int> sx(N), sy(N);
            for (int i = 0; i < nx; ++i) {
                const int ox = i * S - S, oy = j * S - S;
                const int x0 = std::max(ox, 0), x1 = std::min(ox + T, W);
                const int y0 = std::max(oy, 0), y1 = std::min(oy + T, H);
                if (x0 >= x1 || y0 >= y1) continue;
                // Tile weights: mismatch beyond the noise of two frames lowers a frame's say.
                double refMean = 0;
                for (int y = y0; y < y1; ++y)
                    for (int x = x0; x < x1; ++x) refMean += sample(frames[ref], x, y) - p.black[(x & 1) + 2 * (y & 1)];
                refMean /= static_cast<double>(x1 - x0) * (y1 - y0);
                const float tileVar = noiseVar(static_cast<float>(refMean));
                float frameSum = 1;
                for (int f = 0; f < N; ++f) {
                    sx[f] = 2 * disp[f][(static_cast<size_t>(j) * nx + i) * 2];
                    sy[f] = 2 * disp[f][(static_cast<size_t>(j) * nx + i) * 2 + 1];
                    if (f == ref) { wTile[f] = 1; continue; }
                    double d2 = 0;
                    int n = 0;
                    for (int y = y0; y < y1; ++y) {
                        const int ay = y + sy[f];
                        if (ay < 0 || ay >= H) continue;
                        for (int x = x0; x < x1; ++x) {
                            const int ax = x + sx[f];
                            if (ax < 0 || ax >= W) continue;
                            const float d = static_cast<float>(sample(frames[f], ax, ay)) - sample(frames[ref], x, y);
                            d2 += d * d;
                            ++n;
                        }
                    }
                    const float excess = n ? std::max(0.0f, static_cast<float>(d2 / n) - 2 * tileVar) : 1e30f;
                    wTile[f] = 1.0f / (1.0f + excess / (kTileC * tileVar));
                    frameSum += wTile[f];
                }
                rowFrames[j] += frameSum;
                for (int y = y0; y < y1; ++y) {
                    const float wy = win[y - oy];
                    for (int x = x0; x < x1; ++x) {
                        const float black = p.black[(x & 1) + 2 * (y & 1)];
                        const float rv = sample(frames[ref], x, y) - black;
                        const float limit2 = kPixelK * kPixelK * 2 * noiseVar(rv);
                        float sum = rv, wsum = 1;
                        for (int f = 0; f < N; ++f) {
                            if (f == ref || wTile[f] < 1e-3f) continue;
                            const int ax = x + sx[f], ay = y + sy[f];
                            if (ax < 0 || ax >= W || ay < 0 || ay >= H) continue;
                            const float av = sample(frames[f], ax, ay) - black;
                            if ((av - rv) * (av - rv) > limit2) continue;
                            sum += wTile[f] * av;
                            wsum += wTile[f];
                        }
                        acc[static_cast<size_t>(y) * W + x] += wy * win[x - ox] * (sum / wsum);
                    }
                }
            }
        });
    }
    double framesTotal = 0;
    for (double v : rowFrames) framesTotal += v;
    res.meanFrames = static_cast<float>(framesTotal / (static_cast<double>(nx) * ny));

    const float scale = static_cast<float>(1 << p.outShift);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x) {
            const float v = (acc[static_cast<size_t>(y) * W + x] + p.black[(x & 1) + 2 * (y & 1)]) * scale;
            out[static_cast<size_t>(y) * W + x] = static_cast<uint16_t>(std::clamp(std::lround(v), 0L, 65535L));
        }
    return res;
}

}  // namespace sfburst
