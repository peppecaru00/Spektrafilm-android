// Spektrafilm for Android — DNG OpcodeList3 WarpRectilinear (opcode 1): lens distortion
// correction after demosaic. GPLv3.
//
// LibRaw reads a DNG's opcode lists but never applies them. A WarpRectilinear says, for every
// pixel of the corrected image, where to sample the uncorrected one: relative to the optical
// centre (cx, cy in 0..1 of the image) and with r the distance normalised so the farthest
// corner is 1,
//   src = c + d * (k0 + k1 r^2 + k2 r^4 + k3 r^6) + tangential(kt0, kt1),
// per plane (one set may serve all). Header-only so the host tests build it without Android.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

namespace dngwarp {

struct Warp {
    bool valid = false;
    double cx = 0.5, cy = 0.5;
    double k[4] = {1, 0, 0, 0};
    double kt[2] = {0, 0};
};

inline uint32_t be32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
}

inline double beDouble(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) v = (v << 8) | p[i];
    double d;
    std::memcpy(&d, &v, 8);
    return d;
}

/** The first WarpRectilinear of an opcode list (always big-endian), its plane 0 terms. */
inline Warp parse(const uint8_t* list, size_t len) {
    Warp w;
    if (list == nullptr || len < 4) return w;
    const uint32_t n = be32(list);
    size_t p = 4;
    for (uint32_t i = 0; i < n && p + 16 <= len; ++i) {
        const uint32_t id = be32(list + p), size = be32(list + p + 12);
        const size_t q = p + 16;
        if (size > len - q) break;
        if (id == 1 && size >= 4) {
            const uint32_t planes = be32(list + q);
            if (planes >= 1 && planes <= 4 && size >= 4 + planes * 48 + 16) {
                for (int k = 0; k < 4; ++k) w.k[k] = beDouble(list + q + 4 + 8 * k);
                w.kt[0] = beDouble(list + q + 4 + 32);
                w.kt[1] = beDouble(list + q + 4 + 40);
                w.cx = beDouble(list + q + 4 + planes * 48);
                w.cy = beDouble(list + q + 4 + planes * 48 + 8);
                bool finite = std::isfinite(w.cx) && std::isfinite(w.cy) && std::isfinite(w.kt[0]) && std::isfinite(w.kt[1]);
                for (double k : w.k) finite = finite && std::isfinite(k);
                w.valid = finite && w.k[0] > 0.5 && w.k[0] < 2 && w.cx > -1 && w.cx < 2 && w.cy > -1 && w.cy < 2;
            }
            return w;
        }
        p = q + size;
    }
    return w;
}

/** Whether [w] moves no pixel of a [width] x [height] image by more than a tenth of one. */
inline bool isIdentity(const Warp& w, int width, int height) {
    if (!w.valid) return true;
    const double px = w.cx * width, py = w.cy * height;
    double m = 0;
    for (double x : {0.0, double(width)})
        for (double y : {0.0, double(height)}) m = std::max(m, std::hypot(x - px, y - py));
    for (int i = 0; i <= 20; ++i) {
        const double r = i / 20.0, r2 = r * r;
        const double f = w.k[0] + w.k[1] * r2 + w.k[2] * r2 * r2 + w.k[3] * r2 * r2 * r2;
        if (std::fabs((f - 1) * r * m) > 0.1) return false;
    }
    return std::fabs(w.kt[0]) * m < 0.05 && std::fabs(w.kt[1]) * m < 0.05;
}

/** Where [w] samples the source for pixel centre (x, y) of a [width] x [height] image. */
struct Mapper {
    const Warp& w;
    double px, py, m;
    Mapper(const Warp& warp, int width, int height) : w(warp), px(warp.cx * width), py(warp.cy * height), m(0) {
        for (double x : {0.0, double(width)})
            for (double y : {0.0, double(height)}) m = std::max(m, std::hypot(x - px, y - py));
    }
    void operator()(double x, double y, double& sx, double& sy) const {
        const double nx = (x - px) / m, ny = (y - py) / m, r2 = nx * nx + ny * ny;
        const double f = w.k[0] + w.k[1] * r2 + w.k[2] * r2 * r2 + w.k[3] * r2 * r2 * r2;
        sx = px + m * (nx * f + 2 * w.kt[0] * nx * ny + w.kt[1] * (r2 + 2 * nx * nx));
        sy = py + m * (ny * f + w.kt[0] * (r2 + 2 * ny * ny) + 2 * w.kt[1] * nx * ny);
    }
};

/**
 * Remap [img] ([width] x [height] pixels of [channels] uint16 samples, rows packed) in place
 * through [w], bilinear; samples falling outside take the nearest edge pixel. The source rows
 * an output band reads lie within the warp's largest vertical shift of it, so only that
 * window of original rows is kept (a 50 MP image would otherwise need a second copy).
 */
inline void apply(uint16_t* img, int width, int height, int channels, const Warp& w, int threads = 0) {
    if (!w.valid || width < 2 || height < 2 || channels < 1) return;
    const Mapper map(w, width, height);
    if (map.m <= 0) return;
    // Largest vertical shift, sampled densely (it peaks at the corners and edges).
    double shift = 0;
    for (int j = 0; j <= 64; ++j)
        for (int i = 0; i <= 64; ++i) {
            double sx, sy;
            const double x = width * i / 64.0, y = height * j / 64.0;
            map(x, y, sx, sy);
            shift = std::max(shift, std::fabs(sy - y));
        }
    const int D = int(std::ceil(shift)) + 2;
    const int B = 256;  // output rows per band
    const size_t rowLen = size_t(width) * channels;
    const int cap = std::min(height, B + 2 * D + 1);
    std::vector<uint16_t> ring(size_t(cap) * rowLen);
    auto rowOf = [&](int y) { return ring.data() + size_t(y % cap) * rowLen; };
    int saved = 0;  // original rows [0, saved) have been copied (those within reach still are)
    const int n = threads > 0 ? threads : std::max(1, std::min(8, int(std::thread::hardware_concurrency())));
    for (int y0 = 0; y0 < height; y0 += B) {
        const int y1 = std::min(height, y0 + B);
        const int need = std::min(height, y1 + D);
        for (; saved < need; ++saved) std::memcpy(rowOf(saved), img + size_t(saved) * rowLen, rowLen * sizeof(uint16_t));
        const int lo = std::max(0, y0 - D), hi = need - 1;  // rows the ring holds now
        auto rows = [&](int r0, int r1) {
            for (int y = r0; y < r1; ++y) {
                uint16_t* out = img + size_t(y) * rowLen;
                for (int x = 0; x < width; ++x, out += channels) {
                    double sx, sy;
                    map(x + 0.5, y + 0.5, sx, sy);
                    const double fx = std::clamp(sx - 0.5, 0.0, double(width - 1));
                    const double fy = std::clamp(sy - 0.5, double(lo), double(hi));
                    const int x0 = std::min(int(fx), width - 2);
                    const int ya = std::min(int(fy), std::max(lo, hi - 1)), yb = std::min(ya + 1, hi);
                    const double ax = fx - x0, ay = fy - ya;
                    const uint16_t* a = rowOf(ya) + size_t(x0) * channels;
                    const uint16_t* b = rowOf(yb) + size_t(x0) * channels;
                    for (int c = 0; c < channels; ++c) {
                        const double v = (a[c] * (1 - ax) + a[c + channels] * ax) * (1 - ay) +
                                         (b[c] * (1 - ax) + b[c + channels] * ax) * ay;
                        out[c] = uint16_t(std::lround(std::clamp(v, 0.0, 65535.0)));
                    }
                }
            }
        };
        std::vector<std::thread> pool;
        for (int t = 0; t < n; ++t) pool.emplace_back(rows, y0 + (y1 - y0) * t / n, y0 + (y1 - y0) * (t + 1) / n);
        for (auto& th : pool) th.join();
    }
}

}  // namespace dngwarp
