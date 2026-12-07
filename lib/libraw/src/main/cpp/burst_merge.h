/*
 * Spektrafilm for Android — multi-frame RAW merge (HDR+-style, spatial domain). GPLv3.
 *
 * Merges a burst of Bayer frames into one Bayer frame: no demosaic, no sharpening, no
 * spatial denoise, so the result is still a RAW. The frames may differ in exposure (a
 * bracket): each is scaled by its gain to the output exposure, clipped samples are left out
 * and the rest weighted by their noise, so long frames carry the shadows and short ones the
 * highlights. Steps:
 *  1. reference = the sharpest of the reference candidates (default: the first three);
 *  2. tile alignment, coarse to fine, on a pyramid of 2x2-quad grey images at the output
 *     exposure (even Bayer shifts only, so every sample keeps its CFA colour);
 *  3. per tile, each frame is weighted by how well it matches the reference beyond the
 *     expected noise (moving things fall back to the reference); per pixel, samples far
 *     outside the noise of the anchor (the reference, or where it clips the longest
 *     unclipped frame) are dropped, and the rest averaged by inverse noise variance;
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
    // Bracketing (all optional; empty = same exposure, the noise model above for every frame).
    std::vector<float> gain;            // per frame: output exposure / frame exposure (<= 1 for longer frames)
    std::vector<float> frameNoiseS, frameNoiseO;  // per frame noise model, e.g. a different ISO
    std::vector<int> refCandidates;     // frames the reference is picked from
    // Per frame black levels, 4 each (CFA order as [black]); empty = [black] for every frame. A
    // bracket's long frames sit a little higher (dark current): one shared black would leave them an
    // offset that white balance turns into a magenta veil in the merged shadows.
    std::vector<float> frameBlack;
    float clip = 0;                     // raw value treated as clipped (0 = 0.98 of white)
};

struct Result {
    int reference = 0;
    float meanFrames = 1;  // average effective number of frames merged
    std::vector<float> gain;  // per frame, as merged: measured against the reference for a bracket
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

/**
 * Level 0: the mean of each 2x2 Bayer quad, above [black], times [gain], each sample capped at
 * [cap] (capping the mean instead would let one clipped colour bend a quad below the cap, and
 * a long and a short frame would then disagree there).
 */
inline Img greyOf(const Frame& f, int W, int H, float black = 0, float gain = 1, float cap = 1e30f) {
    Img g;
    g.w = W / 2;
    g.h = H / 2;
    g.p.resize(static_cast<size_t>(g.w) * g.h);
    for (int y = 0; y < g.h; ++y) {
        for (int x = 0; x < g.w; ++x) {
            const int bx = 2 * x, by = 2 * y;
            auto v = [&](int sx, int sy) { return std::min(cap, gain * (sample(f, sx, sy) - black)); };
            g.p[static_cast<size_t>(y) * g.w + x] = 0.25f * (v(bx, by) + v(bx + 1, by) + v(bx, by + 1) + v(bx + 1, by + 1));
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

inline std::vector<Img> pyramid(const Frame& f, int W, int H, float black = 0, float gain = 1, float cap = 1e30f) {
    std::vector<Img> pyr;
    pyr.push_back(greyOf(f, W, H, black, gain, cap));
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

/**
 * Where [ref] (grey capped at [cap]) is mostly at the cap, a tile has nothing to match on:
 * give it the median displacement of the tiles that do (handheld motion is mostly global).
 */
inline void fillCapped(const Img& ref, float cap, int nx, int ny, std::vector<int>& d) {
    std::vector<char> flat(static_cast<size_t>(nx) * ny);
    std::vector<int> vx, vy;
    for (int j = 0; j < ny; ++j)
        for (int i = 0; i < nx; ++i) {
            const int ox = i * kMergeStride - kMergeStride, oy = j * kMergeStride - kMergeStride;
            int capped = 0, n = 0;
            for (int y = std::max(oy, 0); y < std::min(oy + kTile, ref.h); ++y)
                for (int x = std::max(ox, 0); x < std::min(ox + kTile, ref.w); ++x, ++n)
                    if (ref.p[static_cast<size_t>(y) * ref.w + x] >= cap) ++capped;
            const size_t t = static_cast<size_t>(j) * nx + i;
            flat[t] = n == 0 || capped * 10 > n * 3;
            if (!flat[t]) { vx.push_back(d[t * 2]); vy.push_back(d[t * 2 + 1]); }
        }
    int mx = 0, my = 0;
    if (!vx.empty()) {
        std::nth_element(vx.begin(), vx.begin() + vx.size() / 2, vx.end());
        std::nth_element(vy.begin(), vy.begin() + vy.size() / 2, vy.end());
        mx = vx[vx.size() / 2];
        my = vy[vy.size() / 2];
    }
    for (size_t t = 0; t < flat.size(); ++t)
        if (flat[t]) { d[t * 2] = mx; d[t * 2 + 1] = my; }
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
    std::vector<float> g(N, 1.0f), nS(N, p.noiseS), nO(N, p.noiseO);
    for (int f = 0; f < N; ++f) {
        if (static_cast<int>(p.gain.size()) == N) g[f] = p.gain[f];
        if (static_cast<int>(p.frameNoiseS.size()) == N) nS[f] = p.frameNoiseS[f];
        if (static_cast<int>(p.frameNoiseO.size()) == N) nO[f] = p.frameNoiseO[f];
    }
    const bool perFrameBlack = static_cast<int>(p.frameBlack.size()) == 4 * N;
    auto bk = [&](int f, int x, int y) {
        const int c = (x & 1) + 2 * (y & 1);
        return perFrameBlack ? p.frameBlack[static_cast<size_t>(f) * 4 + c] : p.black[c];
    };
    const float blackMean = 0.25f * (p.black[0] + p.black[1] + p.black[2] + p.black[3]);
    const float range = std::max(1.0f, p.white - blackMean);
    const float clip = (p.clip > 0 ? p.clip : 0.98f * p.white);
    // Longest exposure first: where the reference clips, the first unclipped of these anchors.
    std::vector<int> order(N);
    for (int f = 0; f < N; ++f) order[f] = f;
    std::stable_sort(order.begin(), order.end(), [&](int a, int b) { return g[a] < g[b]; });

    // 1. Reference: the sharpest candidate (the shutter press shakes the first frames).
    std::vector<int> cands = p.refCandidates;
    if (cands.empty())
        for (int i = 0; i < std::min(N, 3); ++i) cands.push_back(i);
    double bestSharp = -1;
    for (int i : cands) {
        if (i < 0 || i >= N) continue;
        const double sh = sharpness(frames[i], W, H) * g[i];
        if (sh > bestSharp) { bestSharp = sh; res.reference = i; }
    }
    const int ref = res.reference;

    // 1b. A bracket's reported exposures are not exact (the sensor's gain steps are not the
    // nominal ISO), and a few percent off between the long frames (shadows) and the short ones
    // (highlights) tints whatever is merged from both. So measure each other exposure against
    // the reference: the median ratio on a blurred grey (handheld motion averages out) where
    // both are well inside their range.
    const float clipAboveRaw = std::max(1.0f, clip - blackMean);
    {
        std::vector<Img> refPyrRaw;
        std::vector<char> measuredGroup(N, 0);
        for (int f = 0; f < N; ++f) {
            if (measuredGroup[f] || g[f] == g[ref]) continue;
            const float nominal = g[f];
            for (int k = 0; k < N; ++k) measuredGroup[k] |= g[k] == nominal;
            if (refPyrRaw.empty()) refPyrRaw = pyramid(frames[ref], W, H, blackMean, 1.0f, clipAboveRaw);
            const std::vector<Img> fp = pyramid(frames[f], W, H, blackMean, 1.0f, clipAboveRaw);
            const Img& a = refPyrRaw[kLevels - 1];
            const Img& b = fp[kLevels - 1];
            std::vector<float> ratios;
            for (size_t i = 0; i < a.p.size(); ++i) {
                const float lo = 0.03f * clipAboveRaw, hi = 0.7f * clipAboveRaw;
                if (a.p[i] > lo && a.p[i] < hi && b.p[i] > lo && b.p[i] < hi) ratios.push_back(a.p[i] / b.p[i]);
            }
            if (ratios.size() < 200) continue;
            std::nth_element(ratios.begin(), ratios.begin() + ratios.size() / 2, ratios.end());
            const float measured = g[ref] * ratios[ratios.size() / 2];
            if (!(measured > 0.5f * nominal && measured < 2.0f * nominal)) continue;  // implausible: keep the nominal
            for (int k = 0; k < N; ++k)
                if (g[k] == nominal) g[k] = measured;
        }
    }
    res.gain = g;

    // 2. Alignment, one frame per worker. Frames of the reference's exposure align to it
    // directly. Each other exposure aligns through a lead frame: the lead to the reference on
    // grey images capped where the brighter of the two clips (above that they cannot match),
    // the rest of its group to the lead at their own exposure, where everything matches.
    const int nx = (W / 2 - 1) / kMergeStride + 2, ny = (H / 2 - 1) / kMergeStride + 2;
    const std::vector<Img> refPyr = pyramid(frames[ref], W, H, blackMean, g[ref]);
    std::vector<std::vector<int>> disp(N);
    disp[ref].assign(static_cast<size_t>(nx) * ny * 2, 0);
    std::vector<int> lead(N, ref);
    for (int f = 0; f < N; ++f) {
        if (g[f] == g[ref]) continue;
        for (int k = 0; k < f; ++k)
            if (g[k] == g[f]) { lead[f] = lead[k] == ref ? k : lead[k]; break; }
        if (lead[f] == ref) lead[f] = f;  // first of its exposure: the group's lead
    }
    std::vector<int> leads, members;
    for (int f = 0; f < N; ++f) {
        if (f == ref) continue;
        (lead[f] == f || lead[f] == ref ? leads : members).push_back(f);
    }
    const float clipAbove = std::max(1.0f, clip - blackMean);
    parallelFor(static_cast<int>(leads.size()), p.threads, [&](int k) {
        const int i = leads[k];
        if (g[i] == g[ref]) {
            align(refPyr, pyramid(frames[i], W, H, blackMean, g[i]), nx, ny, disp[i]);
        } else {
            const float cap = clipAbove * std::min(g[i], g[ref]);
            const std::vector<Img> refCapped = pyramid(frames[ref], W, H, blackMean, g[ref], cap);
            align(refCapped, pyramid(frames[i], W, H, blackMean, g[i], cap), nx, ny, disp[i]);
            fillCapped(refCapped[0], cap * 0.98f, nx, ny, disp[i]);
        }
    });
    parallelFor(static_cast<int>(members.size()), p.threads, [&](int k) {
        const int i = members[k], l = lead[i];
        std::vector<int> toLead;
        align(pyramid(frames[l], W, H), pyramid(frames[i], W, H), nx, ny, toLead);
        disp[i].resize(toLead.size());
        for (size_t t = 0; t < toLead.size(); ++t) disp[i][t] = disp[l][t] + toLead[t];
    });

    // 3+4. Merge tiles (32x32 Bayer, stride 16) into a float accumulator, at the output exposure.
    constexpr int T = 2 * kTile, S = 2 * kMergeStride;
    float win[T];
    for (int k = 0; k < T; ++k) win[k] = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * (k + 0.5f) / T);
    // Variance at the output exposure of frame f's sample for a scene value x (output units).
    auto varOf = [&](int f, float x) {
        const float v = std::max(x, 0.0f) / g[f];
        return std::max(g[f] * g[f] * (nS[f] * range * v + nO[f] * range * range), 1e-3f);
    };
    // A frame fades out as the scene nears its clip: over 10% of the range, ending 4 noise
    // sigmas below the clip so its noise never reaches it. Judged from a first estimate of
    // the scene, not the sample itself (that would favour low noise and bias the result).
    const float fadeLen = 0.1f * std::max(1.0f, clip - blackMean);
    std::vector<float> fadeEnd(N);
    for (int f = 0; f < N; ++f) {
        const float atClip = std::max(clip - blackMean, 0.0f);
        fadeEnd[f] = clip - 4.0f * std::sqrt(nS[f] * range * atClip + nO[f] * range * range);
    }

    std::vector<float> acc(static_cast<size_t>(W) * H, 0.0f);
    std::vector<double> rowFrames(ny, 0.0);
    // Even tile rows, then odd ones: rows of one parity never overlap, so no two threads
    // write the same accumulator pixel.
    for (int parity = 0; parity < 2; ++parity) {
        const int rows = (ny - parity + 1) / 2;
        parallelFor(rows, p.threads, [&](int r) {
            const int j = 2 * r + parity;
            std::vector<float> wTile(N), xs(N), fade(N);
            std::vector<int> sx(N), sy(N);
            std::vector<char> ok(N);
            for (int i = 0; i < nx; ++i) {
                const int ox = i * S - S, oy = j * S - S;
                const int x0 = std::max(ox, 0), x1 = std::min(ox + T, W);
                const int y0 = std::max(oy, 0), y1 = std::min(oy + T, H);
                if (x0 >= x1 || y0 >= y1) continue;
                // Tile weights: mismatch beyond the noise of two frames lowers a frame's say.
                double refMean = 0;
                int refN = 0;
                for (int y = y0; y < y1; ++y)
                    for (int x = x0; x < x1; ++x) {
                        const uint16_t v = sample(frames[ref], x, y);
                        if (v >= clip) continue;
                        refMean += g[ref] * (v - bk(ref, x, y));
                        ++refN;
                    }
                refMean = refN ? refMean / refN : 0;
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
                            const uint16_t a = sample(frames[f], ax, ay), rv = sample(frames[ref], x, y);
                            if (a >= clip || rv >= clip) continue;
                            const float d = g[f] * (a - bk(f, x, y)) - g[ref] * (rv - bk(ref, x, y));
                            d2 += d * d;
                            ++n;
                        }
                    }
                    // Too few shared unclipped samples to judge: trust the per-pixel check.
                    if (n < 16) { wTile[f] = 1; frameSum += 1; continue; }
                    const float pairVar = varOf(f, static_cast<float>(refMean)) + varOf(ref, static_cast<float>(refMean));
                    const float excess = std::max(0.0f, static_cast<float>(d2 / n) - pairVar);
                    wTile[f] = 1.0f / (1.0f + excess / (kTileC * pairVar));
                    frameSum += wTile[f];
                }
                rowFrames[j] += frameSum;
                for (int y = y0; y < y1; ++y) {
                    const float wy = win[y - oy];
                    for (int x = x0; x < x1; ++x) {
                        const float black = bk(ref, x, y);  // the output's, as the DNG declares it
                        int fallback = -1;  // the longest unclipped frame, even one the tile check dropped
                        for (int f = 0; f < N; ++f) {
                            // Past the border (a displacement points outside), the nearest sample of the same colour.
                            int ax = x + sx[f], ay = y + sy[f];
                            while (ax < 0) ax += 2;
                            while (ax >= W) ax -= 2;
                            while (ay < 0) ay += 2;
                            while (ay >= H) ay -= 2;
                            ok[f] = 0;
                            // A frame is used for all four colours of a quad or none: where it clips one,
                            // the colours would otherwise come from frames up to a pixel apart (alignment
                            // moves whole quads) and fringe at every sharp edge.
                            const int qx = ax & ~1, qy = ay & ~1;
                            if (sample(frames[f], qx, qy) >= clip || sample(frames[f], qx + 1, qy) >= clip ||
                                sample(frames[f], qx, qy + 1) >= clip || sample(frames[f], qx + 1, qy + 1) >= clip)
                                continue;
                            xs[f] = g[f] * (sample(frames[f], ax, ay) - bk(f, x, y));
                            ok[f] = wTile[f] >= 1e-3f ? 1 : 2;
                        }
                        for (int k = 0; fallback < 0 && k < N; ++k)
                            if (ok[order[k]]) fallback = order[k];
                        for (int f = 0; f < N; ++f) ok[f] = ok[f] == 1;
                        // Anchor: the reference, or where it clips the longest unclipped frame.
                        int anchor = ok[ref] ? ref : -1;
                        for (int k = 0; anchor < 0 && k < N; ++k)
                            if (ok[order[k]]) anchor = order[k];
                        float merged;
                        if (anchor < 0 && fallback >= 0) {
                            // Unclipped only in frames the tile check dropped (they moved against the
                            // reference here): the longest of them, rather than a clip that is not there.
                            merged = xs[fallback];
                        } else if (anchor < 0) {
                            // Clipped everywhere: write full white so the decoder sees a clip (scaled by a
                            // long frame's gain it would pass as a mid-tone, and WB would tint it magenta).
                            merged = p.white - black;
                        } else {
                            const float rv = xs[anchor], rVar = varOf(anchor, rv);
                            float sum = 0, wsum = 0;
                            for (int f = 0; f < N; ++f) {
                                fade[f] = 0;
                                if (!ok[f]) continue;
                                const float var = varOf(f, rv);
                                if (f != anchor && (xs[f] - rv) * (xs[f] - rv) > kPixelK * kPixelK * (var + rVar)) continue;
                                fade[f] = wTile[f] / var;  // kept: its weight before fading
                                sum += fade[f] * xs[f];
                                wsum += fade[f];
                            }
                            const float first = wsum > 0 ? sum / wsum : rv;
                            sum = wsum = 0;
                            for (int f = 0; f < N; ++f) {
                                if (fade[f] <= 0) continue;
                                const float w = fade[f] * std::clamp((fadeEnd[f] - (first / g[f] + bk(f, x, y))) / fadeLen, 0.0f, 1.0f);
                                sum += w * xs[f];
                                wsum += w;
                            }
                            merged = wsum > 0 ? sum / wsum : first;
                        }
                        acc[static_cast<size_t>(y) * W + x] += wy * win[x - ox] * merged;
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
            const float v = (acc[static_cast<size_t>(y) * W + x] + bk(ref, x, y)) * scale;
            out[static_cast<size_t>(y) * W + x] = static_cast<uint16_t>(std::clamp(std::lround(v), 0L, 65535L));
        }
    return res;
}

}  // namespace sfburst
