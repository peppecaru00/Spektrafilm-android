/*
 * Spektrafilm for Android — full-resolution RAW helpers: RAW10 unpack and quad-Bayer remosaic.
 * Header-only so the host tests build it without Android. GPLv3.
 */
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <thread>
#include <vector>

namespace sfraw {

/** Run [fn](y0, y1) over [0, h) rows on the available cores. */
template <class F>
inline void parallelRows(int h, F fn) {
    const int n = std::max(1, std::min<int>(8, static_cast<int>(std::thread::hardware_concurrency())));
    std::vector<std::thread> pool;
    for (int t = 0; t < n; ++t) pool.emplace_back([=] { fn(h * t / n, h * (t + 1) / n); });
    for (auto& th : pool) th.join();
}

/** Android RAW10 (4 pixels in 5 bytes, the 5th holding each one's low 2 bits) to 16-bit. */
inline void unpackRaw10(const uint8_t* src, int rowStride, int w, int h, uint16_t* dst) {
    parallelRows(h, [=](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* s = src + static_cast<size_t>(y) * rowStride;
            uint16_t* d = dst + static_cast<size_t>(y) * w;
            for (int x = 0; x + 3 < w; x += 4, s += 5) {
                const uint8_t lo = s[4];
                d[x] = static_cast<uint16_t>((s[0] << 2) | (lo & 3));
                d[x + 1] = static_cast<uint16_t>((s[1] << 2) | ((lo >> 2) & 3));
                d[x + 2] = static_cast<uint16_t>((s[2] << 2) | ((lo >> 4) & 3));
                d[x + 3] = static_cast<uint16_t>((s[3] << 2) | ((lo >> 6) & 3));
            }
        }
    });
}

/**
 * One pixel of the quad-Bayer to Bayer conversion from its own neighbourhood only: that colour's
 * quad samples within 2 pixels, weighted by distance and by how close each one, white-balanced
 * by [gain], is to the pixel's own value. Half the colour resolution (jagged edges), but it only
 * ever repeats real samples, so [remosaicQuad] uses it next to clipped pixels.
 */
inline float remosaicNear(const uint16_t* src, int w, int h, int y, int x, const int cfa[4], const float gain[3],
                          const float black[4]) {
    auto quad = [&](int yy, int xx) { return cfa[((yy >> 1) & 1) * 2 + ((xx >> 1) & 1)]; };
    auto blk = [&](int yy, int xx) { return black[(yy & 1) * 2 + (xx & 1)]; };
    const int want = cfa[(y & 1) * 2 + (x & 1)], have = quad(y, x);
    // Signed throughout: clamping the below-black half of the noise would lift (and tint) the shadows.
    const float self = gain[have] * (src[static_cast<size_t>(y) * w + x] - blk(y, x));
    // Noise-sized tolerance: about two shot-noise sigmas in DN, plus a floor.
    const float tol = 2.0f * std::sqrt(std::max(self, 1.0f)) + 2.0f;
    float sum = 0, wsum = 0;
    for (int dy = -2; dy <= 2; ++dy) {
        const int yy = std::clamp(y + dy, 0, h - 1);
        for (int dx = -2; dx <= 2; ++dx) {
            const int xx = std::clamp(x + dx, 0, w - 1);
            if (quad(yy, xx) != want) continue;
            const float v = src[static_cast<size_t>(yy) * w + xx] - blk(yy, xx);
            const float wt = 1.0f / ((dy * dy + dx * dx) * (tol + std::fabs(gain[want] * v - self)));
            sum += wt * v;
            wsum += wt;
        }
    }
    return (wsum > 0 ? sum / wsum : 0.0f) + blk(y, x);
}

/**
 * Quad-Bayer (each colour a 2x2 block) to Bayer, in the same colour order [cfa] (colour index
 * 0 R, 1 G, 2 B at position (y&1)*2+(x&1); the quad's blocks follow it at half the rate).
 *
 * Every pixel keeps its own detail; only its colour is swapped. The colour comes from the
 * binned frame (each 2x2 block's mean: a regular Bayer at half size), demosaiced (Malvar) into
 * R-G and B-G, median-filtered 5x5 (that removes the false colour a demosaic leaves along
 * edges), and interpolated back up. A pixel that needs colour c then gets, white-balanced by
 * [gain], its own value - (have - G) + (c - G). Grey edges and fine lines come out at full
 * resolution instead of the stair-steps a per-colour interpolation leaves. Pixels within 2 of
 * a clipped one ([white] or above) use [remosaicNear] instead: a clipped value has no colour.
 */
inline void remosaicQuad(const uint16_t* src, int w, int h, const int cfa[4], const float gain[3],
                         const float black[4], float white, uint16_t* dst) {
    const int hw = w / 2, hh = h / 2;
    if (hw < 3 || hh < 3) {
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x)
                dst[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(std::clamp(
                    std::lround(remosaicNear(src, w, h, y, x, cfa, gain, black)), 0L, 65535L));
        return;
    }
    auto blk = [&](int y, int x) { return black[(y & 1) * 2 + (x & 1)]; };
    // 1. The binned frame, white-balanced: block (by, bx) has colour cfa at (by&1, bx&1).
    std::vector<float> bin(static_cast<size_t>(hw) * hh);
    parallelRows(hh, [&](int y0, int y1) {
        for (int by = y0; by < y1; ++by)
            for (int bx = 0; bx < hw; ++bx) {
                float s = 0;
                for (int k = 0; k < 4; ++k) {
                    const int y = 2 * by + (k >> 1), x = 2 * bx + (k & 1);
                    s += src[static_cast<size_t>(y) * w + x] - blk(y, x);  // signed: noise below black stays
                }
                bin[static_cast<size_t>(by) * hw + bx] = 0.25f * s * gain[cfa[(by & 1) * 2 + (bx & 1)]];
            }
    });
    // 2. Malvar-He-Cutler demosaic of it, kept as R-G and B-G.
    std::vector<float> dr(bin.size()), db(bin.size());
    auto B = [&](int y, int x) {  // mirrored borders
        y = y < 0 ? -y : (y >= hh ? 2 * hh - 2 - y : y);
        x = x < 0 ? -x : (x >= hw ? 2 * hw - 2 - x : x);
        return bin[static_cast<size_t>(y) * hw + x];
    };
    parallelRows(hh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
            for (int x = 0; x < hw; ++x) {
                const int c = cfa[(y & 1) * 2 + (x & 1)];
                const float v = B(y, x);
                const float cross = B(y - 1, x) + B(y + 1, x) + B(y, x - 1) + B(y, x + 1);
                const float axial = B(y - 2, x) + B(y + 2, x) + B(y, x - 2) + B(y, x + 2);
                const float diag = B(y - 1, x - 1) + B(y - 1, x + 1) + B(y + 1, x - 1) + B(y + 1, x + 1);
                float r, g, b;
                if (c == 1) {
                    g = v;
                    const float row = (5 * v + 4 * (B(y, x - 1) + B(y, x + 1)) - (B(y, x - 2) + B(y, x + 2)) - diag +
                                       0.5f * (B(y - 2, x) + B(y + 2, x))) / 8;
                    const float col = (5 * v + 4 * (B(y - 1, x) + B(y + 1, x)) - (B(y - 2, x) + B(y + 2, x)) - diag +
                                       0.5f * (B(y, x - 2) + B(y, x + 2))) / 8;
                    const bool redInRow = cfa[(y & 1) * 2 + ((x + 1) & 1)] == 0;
                    r = redInRow ? row : col;
                    b = redInRow ? col : row;
                } else {
                    g = (4 * v + 2 * cross - axial) / 8;
                    const float other = (6 * v + 2 * diag - 1.5f * axial) / 8;
                    r = c == 0 ? v : other;
                    b = c == 2 ? v : other;
                }
                dr[static_cast<size_t>(y) * hw + x] = r - g;
                db[static_cast<size_t>(y) * hw + x] = b - g;
            }
    });
    bin.clear();
    bin.shrink_to_fit();
    // 3. 5x5 median of each difference.
    auto median5 = [&](std::vector<float>& plane) {
        std::vector<float> out(plane.size());
        parallelRows(hh, [&](int y0, int y1) {
            float win[25];
            for (int y = y0; y < y1; ++y)
                for (int x = 0; x < hw; ++x) {
                    int n = 0;
                    for (int dy = -2; dy <= 2; ++dy)
                        for (int dx = -2; dx <= 2; ++dx)
                            win[n++] = plane[static_cast<size_t>(std::clamp(y + dy, 0, hh - 1)) * hw + std::clamp(x + dx, 0, hw - 1)];
                    std::nth_element(win, win + 12, win + 25);
                    out[static_cast<size_t>(y) * hw + x] = win[12];
                }
        });
        plane.swap(out);
    };
    median5(dr);
    median5(db);
    // 4. Each pixel: its own value with its colour swapped; half-size sample (bx, by) sits at
    // full-size (2bx + 0.5, 2by + 0.5).
    parallelRows(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy = std::clamp((y - 0.5f) / 2, 0.0f, hh - 1.0f);
            const int ya = std::min(static_cast<int>(fy), hh - 2);
            const float ay = fy - ya;
            for (int x = 0; x < w; ++x) {
                const size_t i = static_cast<size_t>(y) * w + x;
                const int want = cfa[(y & 1) * 2 + (x & 1)], have = cfa[((y >> 1) & 1) * 2 + ((x >> 1) & 1)];
                if (want == have) { dst[i] = src[i]; continue; }
                bool clipped = false;
                for (int dy = -2; dy <= 2 && !clipped; ++dy)
                    for (int dx = -2; dx <= 2; ++dx)
                        if (src[static_cast<size_t>(std::clamp(y + dy, 0, h - 1)) * w + std::clamp(x + dx, 0, w - 1)] >= white) { clipped = true; break; }
                float out;
                if (clipped) {
                    out = remosaicNear(src, w, h, y, x, cfa, gain, black);
                } else {
                    const float fx = std::clamp((x - 0.5f) / 2, 0.0f, hw - 1.0f);
                    const int xa = std::min(static_cast<int>(fx), hw - 2);
                    const float ax = fx - xa;
                    auto at = [&](const std::vector<float>& p) {
                        const float* r0 = &p[static_cast<size_t>(ya) * hw + xa];
                        const float* r1 = r0 + hw;
                        return (r0[0] * (1 - ax) + r0[1] * ax) * (1 - ay) + (r1[0] * (1 - ax) + r1[1] * ax) * ay;
                    };
                    auto diff = [&](int c) { return c == 0 ? at(dr) : (c == 2 ? at(db) : 0.0f); };
                    const float v = gain[have] * (src[i] - blk(y, x));
                    out = (v - diff(have) + diff(want)) / gain[want] + blk(y, x);
                }
                dst[i] = static_cast<uint16_t>(std::clamp(std::lround(out), 0L, 65535L));
            }
        }
    });
}

}  // namespace sfraw
