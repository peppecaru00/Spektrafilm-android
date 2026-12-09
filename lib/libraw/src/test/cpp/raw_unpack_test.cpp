// Host test for raw_unpack.h:  g++ -O2 -std=c++17 -I../../main/cpp raw_unpack_test.cpp && ./a.out
// RAW10 round trip, and the quad-Bayer remosaic against the Bayer frame of the same scene: it
// must beat what the binned 12 MP frame can give at that size (each quad block's mean), beat
// the per-colour interpolation (remosaicNear) clearly on grey edges and fine lines, and never
// push a pixel next to a clipped highlight above white.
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
    sfraw::remosaicQuad(quadRaw.data(), W, H, cfa, gain, black, 1023, out.data());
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

    // Grey slanted edges and fine lines (a sharp lens on a 50 MP sensor), white-balanced grey.
    {
        auto grey = [](int y, int x) {
            const double t = x * std::sin(0.09) + y * std::cos(0.09);
            double v = std::fmod(t, 40.0) < 20 ? 700 : 120;                                    // slanted edges
            if (y > 200) v = std::sin(2 * 3.14159265358979 * (x * 0.95 + y * 0.31) / 3.2) > 0 ? 650 : 150;  // fine lines
            return v;
        };
        std::vector<uint16_t> q(W * H), t(W * H), o(W * H), near(W * H);
        std::mt19937 rng2(7);
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const int qc = cfa[((y >> 1) & 1) * 2 + ((x >> 1) & 1)], bc = cfa[(y & 1) * 2 + (x & 1)];
                const float n = std::normal_distribution<float>(0, 2)(rng2);
                q[y * W + x] = static_cast<uint16_t>(std::clamp(static_cast<float>(grey(y, x)) / gain[qc] + 64 + n, 0.0f, 1023.0f));
                t[y * W + x] = static_cast<uint16_t>(grey(y, x) / gain[bc] + 64);
            }
        sfraw::remosaicQuad(q.data(), W, H, cfa, gain, black, 1023, o.data());
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x)
                near[y * W + x] = static_cast<uint16_t>(std::lround(sfraw::remosaicNear(q.data(), W, H, y, x, cfa, gain, black)));
        double eNew = 0, eOld = 0;
        int m = 0;
        for (int y = 8; y < H - 8; ++y)
            for (int x = 8; x < W - 8; ++x) {
                const size_t i = static_cast<size_t>(y) * W + x;
                if (cfa[(y & 1) * 2 + (x & 1)] == cfa[((y >> 1) & 1) * 2 + ((x >> 1) & 1)]) continue;  // kept as is
                eNew += (o[i] - t[i]) * double(o[i] - t[i]);
                eOld += (near[i] - t[i]) * double(near[i] - t[i]);
                ++m;
            }
        const double rNew = std::sqrt(eNew / m), rOld = std::sqrt(eOld / m);
        std::fprintf(stderr, "grey edges+lines: rms %.1f vs per-colour %.1f (ratio %.2f)\n", rNew, rOld, rNew / rOld);
        assert(rNew < 0.75 * rOld);
    }
    // A clipped highlight: nothing around it goes above white, and the clipped block stays clipped.
    {
        std::vector<uint16_t> q(W * H, 300), o(W * H);
        for (int y = 100; y < 140; ++y)
            for (int x = 200; x < 260; ++x) q[y * W + x] = 1023;
        sfraw::remosaicQuad(q.data(), W, H, cfa, gain, black, 1023, o.data());
        int over = 0, inside = 0;
        for (int i = 0; i < W * H; ++i) over += o[i] > 1023;
        for (int y = 104; y < 136; ++y)
            for (int x = 204; x < 256; ++x) inside += o[y * W + x] < 1023;
        std::fprintf(stderr, "clip: %d px above white, %d unclipped inside the highlight\n", over, inside);
        assert(over == 0 && inside == 0);
    }
    // Pure noise around black (a dark room): every colour stays centred on black. Clamping the
    // below-black half of the noise to black lifted the shadows, and white balance tinted them purple.
    {
        std::vector<uint16_t> q(W * H), o(W * H);
        uint32_t seed = 12345;
        auto gauss = [&] {  // sum of 12 uniforms - 6: unit variance
            float s = 0;
            for (int k = 0; k < 12; ++k) { seed = seed * 1664525u + 1013904223u; s += (seed >> 8) / 16777216.0f; }
            return s - 6;
        };
        for (int i = 0; i < W * H; ++i) {
            const int y = i / W, x = i % W;
            q[i] = static_cast<uint16_t>(std::lround(black[(y & 1) * 2 + (x & 1)] + 3.0f * gauss()));
        }
        sfraw::remosaicQuad(q.data(), W, H, cfa, gain, black, 1023, o.data());
        double sum[3] = {0, 0, 0};
        int n[3] = {0, 0, 0};
        for (int y = 8; y < H - 8; ++y)
            for (int x = 8; x < W - 8; ++x) {
                const int c = cfa[(y & 1) * 2 + (x & 1)];
                sum[c] += o[y * W + x] - black[(y & 1) * 2 + (x & 1)];
                ++n[c];
            }
        std::fprintf(stderr, "noise at black: mean offset R %.3f G %.3f B %.3f DN\n", sum[0] / n[0], sum[1] / n[1], sum[2] / n[2]);
        for (int c = 0; c < 3; ++c) assert(std::fabs(sum[c] / n[c]) < 0.1);
    }
    std::puts("ok");
}
