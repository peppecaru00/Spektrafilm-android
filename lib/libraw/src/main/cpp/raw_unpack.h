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
 * Quad-Bayer (each colour a 2x2 block) to Bayer, in the same colour order [cfa] (colour index
 * 0 R, 1 G, 2 B at position (y&1)*2+(x&1); the quad's blocks follow it at half the rate).
 * A pixel already of its Bayer colour is kept; the others are taken from that colour's quad
 * samples within 2 pixels, weighted by distance and by how close each one, white-balanced by
 * [gain], is to the pixel's own (white-balanced) value, so an edge is not averaged across.
 */
inline void remosaicQuad(const uint16_t* src, int w, int h, const int cfa[4], const float gain[3],
                         const float black[4], uint16_t* dst) {
    auto bayer = [&](int y, int x) { return cfa[(y & 1) * 2 + (x & 1)]; };
    auto quad = [&](int y, int x) { return cfa[((y >> 1) & 1) * 2 + ((x >> 1) & 1)]; };
    auto blk = [&](int y, int x) { return black[(y & 1) * 2 + (x & 1)]; };
    parallelRows(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t i = static_cast<size_t>(y) * w + x;
                const int want = bayer(y, x), have = quad(y, x);
                if (want == have) { dst[i] = src[i]; continue; }
                const float self = gain[have] * std::max(0.0f, src[i] - blk(y, x));
                // Noise-sized tolerance: about two shot-noise sigmas in DN, plus a floor.
                const float tol = 2.0f * std::sqrt(std::max(self, 1.0f)) + 2.0f;
                float sum = 0, wsum = 0;
                for (int dy = -2; dy <= 2; ++dy) {
                    const int yy = std::clamp(y + dy, 0, h - 1);
                    for (int dx = -2; dx <= 2; ++dx) {
                        const int xx = std::clamp(x + dx, 0, w - 1);
                        if (quad(yy, xx) != want) continue;
                        const float v = std::max(0.0f, src[static_cast<size_t>(yy) * w + xx] - blk(yy, xx));
                        const float wt = 1.0f / ((dy * dy + dx * dx) * (tol + std::fabs(gain[want] * v - self)));
                        sum += wt * v;
                        wsum += wt;
                    }
                }
                const float out = (wsum > 0 ? sum / wsum : 0.0f) + blk(y, x);
                dst[i] = static_cast<uint16_t>(std::clamp(std::lround(out), 0L, 65535L));
            }
        }
    });
}

}  // namespace sfraw
