// Host test for a bracketed burst_merge:  g++ -O2 -std=c++17 -I../../main/cpp burst_bracket_test.cpp && ./a.out
// 3 short frames (gain 1) + 5 long ones at +2 EV (gain 1/4) of a scene brighter than white.
// Checks: highlights the long frames clip come back from the short ones, shadows are cleaner
// than the short frames alone, no step at the long frames' clip point, and no ghost.
#include "burst_merge.h"
#include <cassert>
#include <cstdio>
#include <random>

static float scene(int x, int y) {  // in short-frame DN above black; long frames see 4x
    float v = 6 + 5 * std::sin(x / 11.0f) * std::sin(y / 7.0f) + 4;     // deep shadows
    if (x > 320) v = 40 + 800 * (x - 320) / 320.0f;                       // ramp through the long clip
    if (y < 60 && x > 500) v = 850;                                       // a bright lamp
    if (y >= 420 && x > 560) v = 3000;                                    // clips in every frame
    return v;
}

int main() {
    const int W = 640, H = 480, N = 8, NS = 3;
    const float black = 64, white = 1023, range = white - black;
    const float S = 3e-4f, O = 4e-6f;
    const int shifts[N][2] = {{0, 0}, {2, 0}, {-2, 2}, {4, -2}, {0, 2}, {-4, 0}, {2, 4}, {-2, -4}};
    std::mt19937 rng(7);
    std::vector<std::vector<uint16_t>> data(N, std::vector<uint16_t>(W * H));
    std::vector<float> gain(N);
    for (int f = 0; f < N; ++f) {
        const float expo = f < NS ? 1.0f : 4.0f;
        gain[f] = 1.0f / expo;
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                float v = scene(x + shifts[f][0], y + shifts[f][1]) * expo;
                if (f == 1 && x >= 100 && x < 160 && y >= 300 && y < 360) v = 600;  // moving object
                const float sd = std::sqrt(S * range * v + O * range * range);
                v += std::normal_distribution<float>(0, sd)(rng);
                data[f][y * W + x] = static_cast<uint16_t>(std::clamp(std::round(v + black), 0.0f, white));
            }
    }
    std::vector<sfburst::Frame> frames;
    for (auto& d : data) frames.push_back({reinterpret_cast<const uint8_t*>(d.data()), W * 2});
    sfburst::Params p;
    p.width = W; p.height = H; p.white = white;
    for (float& b : p.black) b = black;
    p.noiseS = S; p.noiseO = O; p.outShift = 6;
    p.gain = gain;
    for (int f = NS; f < N; ++f) p.refCandidates.push_back(f);
    std::vector<uint16_t> out(W * H);
    const auto res = sfburst::merge(frames, p, out.data());
    const int r = res.reference;
    assert(r >= NS);

    double eShadow = 0, eShort = 0, eHigh = 0, eGhost = 0, maxStep = 0;
    int ns = 0, nh = 0, ng = 0;
    std::vector<float> colMean(W, 0);
    for (int y = 80; y < H - 40; ++y)
        for (int x = 40; x < W - 40; ++x) {
            const float truth = scene(x + shifts[r][0], y + shifts[r][1]);
            const float merged = out[y * W + x] / 64.0f - black;
            if (x < 300) {
                const float single = data[2][(y + shifts[r][1] - shifts[2][1]) * W + x + shifts[r][0] - shifts[2][0]] - black;
                const bool moving = x + shifts[r][0] - shifts[1][0] >= 100 && x + shifts[r][0] - shifts[1][0] < 160 &&
                                    y + shifts[r][1] - shifts[1][1] >= 300 && y + shifts[r][1] - shifts[1][1] < 360;
                if (moving) { eGhost += std::fabs(merged - truth); ++ng; continue; }
                eShadow += (merged - truth) * (merged - truth);
                eShort += (single - truth) * (single - truth);
                ++ns;
            } else if (truth > 300 && truth < 900) {  // long frames clip here (4 * 300 > 959), short ones do not
                eHigh += std::fabs(merged - truth) / truth;
                ++nh;
            }
            colMean[x] += merged - truth;
        }
    // Long frames clip at 4 * truth = 0.98 * 1023 - 64, truth ~235, x ~ 398: compare the mean
    // bias of bands just below and above (a seam would show as a jump between them).
    auto band = [&](int a, int b) { double m = 0; for (int x = a; x < b; ++x) m += colMean[x]; return m / (b - a) / (H - 120); };
    const double below = band(360, 392), above = band(404, 436);
    maxStep = std::fabs(above - below);
    std::fprintf(stderr, "bias below clip %.2f above %.2f\n", below, above);
    const double rmsShadow = std::sqrt(eShadow / ns), rmsShort = std::sqrt(eShort / ns);
    std::fprintf(stderr, "ref=%d shadows rms merged=%.2f short-only=%.2f ratio=%.2f | highlight rel err=%.3f | seam=%.2f | ghost=%.2f\n",
                r, rmsShadow, rmsShort, rmsShadow / rmsShort, eHigh / nh, maxStep, eGhost / ng);
    assert(rmsShadow < 0.35 * rmsShort);  // 5 long frames at 4x light: ~1/sqrt(5*16)..1/sqrt(5*4)
    assert(eHigh / nh < 0.03);            // highlights recovered, not stuck at the long clip
    assert(maxStep < 1.0);                // no seam where the long frames clip (truth ~235 there)
    assert(eGhost / ng < 2 * rmsShort);   // the moving square is rejected
    for (int y = 430; y < 470; ++y)       // clipped everywhere stays at white, never a mid-tone
        for (int x = 580; x < 620; ++x) assert(out[y * W + x] >= (white - 1) * 64);
    std::puts("ok");
}
