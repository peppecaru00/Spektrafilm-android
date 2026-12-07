// Host test for raw_unpack.h:  g++ -O2 -std=c++17 -I../../main/cpp raw_unpack_test.cpp && ./a.out
// RAW10 round trip, and the quad-Bayer remosaic against the Bayer frame of the same scene: it
// must beat what the binned 12 MP frame can give at that size (each quad block's mean).
#include "raw_unpack.h"
#include <cassert>
#include <cstdio>
#include <random>

int main() {
    // RAW10 pack -> unpack round trip.
    {
        const int w = 8, h = 2, stride = 16;
        std::vector<uint16_t> v(w * h);
        std::vector<uint8_t> packed(stride * h, 0);
        for (int i = 0; i < w * h; ++i) v[i] = static_cast<uint16_t>((i * 97 + 13) % 1024);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; x += 4) {
                uint8_t* p = &packed[y * stride + x / 4 * 5];
                for (int k = 0; k < 4; ++k) {
                    p[k] = static_cast<uint8_t>(v[y * w + x + k] >> 2);
                    p[4] |= static_cast<uint8_t>((v[y * w + x + k] & 3) << (2 * k));
                }
            }
        std::vector<uint16_t> out(w * h);
        sfraw::unpackRaw10(packed.data(), stride, w, h, out.data());
        assert(out == v);
    }
    // Remosaic: a colour scene with fine stripes, edges and a gradient.
    const int W = 512, H = 384;
    const int cfa[4] = {2, 1, 1, 0};  // BGGR, as the X9U lenses
    const float black[4] = {64, 64, 64, 64}, gain[3] = {2.0f, 1.0f, 1.6f};
    auto scene = [](int y, int x, int c) {
        float v = 200 + 150 * std::sin(x * 0.9f) * (y > 100 && y < 200);           // ~3.5 px stripes
        if (x > 300) v = (y / 8 + x / 8) % 2 ? 700 : 120;                           // 8 px checker
        if (y > 260) v = 80 + x;                                                     // gradient
        const float tint[3] = {0.5f, 1.0f, 0.62f};
        return v * tint[c] + 64;
    };
    std::mt19937 rng(3);
    std::vector<uint16_t> quadRaw(W * H), truth(W * H), out(W * H);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x) {
            const int qc = cfa[((y >> 1) & 1) * 2 + ((x >> 1) & 1)], bc = cfa[(y & 1) * 2 + (x & 1)];
            const float n = std::normal_distribution<float>(0, 2)(rng);
            quadRaw[y * W + x] = static_cast<uint16_t>(std::clamp(scene(y, x, qc) + n, 0.0f, 1023.0f));
            truth[y * W + x] = static_cast<uint16_t>(scene(y, x, bc));
        }
    sfraw::remosaicQuad(quadRaw.data(), W, H, cfa, gain, black, out.data());
    // Baseline: the binned frame (each quad block's mean, that colour) at the Bayer site.
    double eR = 0, eB = 0;
    int n = 0;
    for (int y = 4; y < H - 4; ++y)
        for (int x = 4; x < W - 4; ++x) {
            const int bc = cfa[(y & 1) * 2 + (x & 1)];
            // The binned pixel of colour bc nearest this site: the quad block of that colour in this 4x4 tile.
            int by = y & ~3, bx = x & ~3;
            for (int k = 0; k < 4; ++k) if (cfa[k] == bc) { by += (k >> 1) * 2; bx += (k & 1) * 2; break; }
            const float binned = (quadRaw[by * W + bx] + quadRaw[by * W + bx + 1] + quadRaw[(by + 1) * W + bx] + quadRaw[(by + 1) * W + bx + 1]) / 4.0f;
            const float t = truth[y * W + x];
            eR += (out[y * W + x] - t) * (out[y * W + x] - t);
            eB += (binned - t) * (binned - t);
            ++n;
        }
    const double rmsR = std::sqrt(eR / n), rmsB = std::sqrt(eB / n);
    std::fprintf(stderr, "remosaic rms %.1f vs binned %.1f (ratio %.2f)\n", rmsR, rmsB, rmsR / rmsB);
    assert(rmsR < 0.8 * rmsB);
    std::puts("ok");
}
