// Host test:  g++ -O2 -std=c++17 -I../../main/cpp burst_bracket_colour_test.cpp && ./a.out
// A bracket whose long frames really got 15% more light than their nominal +2 EV (sensor gain
// steps are not the nominal ISO), of a warm wall with textured edges brightening through the
// point where the long frames clip green but not yet red or blue. The merge must keep the
// wall's colour across that point (no magenta) and keep the edges where they are (no ghost).
#include "burst_merge.h"
#include <cassert>
#include <cstdio>
#include <random>

static float scene(int x, int y, int c) {  // short-frame DN above black, colour c: 0 R 1 G 2 B
    const float tint[3] = {0.55f, 1.0f, 0.65f};
    float v = 20 + 420 * x / 640.0f;                                   // brightens left to right
    if ((x / 24) % 5 == 0) v *= 0.6f;                                  // vertical slats to align on
    if ((y / 16) % 4 == 0) v *= 0.8f;
    return v * tint[c];
}

int main() {
    const int W = 640, H = 480, N = 6, NS = 2;
    const float black = 64, white = 1023, range = white - black;
    const float S = 3e-4f, O = 4e-6f;
    const int cfa[4] = {2, 1, 1, 0};  // BGGR at (y&1)*2+(x&1)
    const int shifts[N][2] = {{0, 0}, {2, -2}, {4, 2}, {-2, 0}, {2, 2}, {0, -4}};
    std::mt19937 rng(11);
    std::vector<std::vector<uint16_t>> data(N, std::vector<uint16_t>(W * H));
    std::vector<float> gain(N);
    for (int f = 0; f < N; ++f) {
        const float expo = f < NS ? 1.0f : 4.0f * 1.15f;  // reported as exactly 4x
        gain[f] = f < NS ? 1.0f : 0.25f;
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const int c = cfa[(y & 1) * 2 + (x & 1)];
                float v = scene(x + shifts[f][0], y + shifts[f][1], c) * expo;
                v += std::normal_distribution<float>(0, std::sqrt(S * range * v + O * range * range))(rng);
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
    // Per column band: merged G/R and G/B against the scene's, on the reference's grid.
    double worst = 0, ghost = 0;
    int ng = 0;
    for (int band = 40; band + 32 <= W - 40; band += 32) {
        double m[3] = {0, 0, 0}, t[3] = {0, 0, 0};
        for (int y = 40; y < H - 40; ++y)
            for (int x = band; x < band + 32; ++x) {
                const int c = cfa[(y & 1) * 2 + (x & 1)];
                const float truth = scene(x + shifts[r][0], y + shifts[r][1], c) * 1.15f;  // at the reference's real light / 4
                const float merged = out[y * W + x] / 64.0f - black;
                m[c] += merged; t[c] += truth;
                if (c == 1) { ghost += std::fabs(merged - truth) / std::max(truth, 20.0f); ++ng; }
            }
        const double eR = std::fabs(std::log2((m[1] / m[0]) / (t[1] / t[0])));
        const double eB = std::fabs(std::log2((m[1] / m[2]) / (t[1] / t[2])));
        worst = std::max({worst, eR, eB});
    }
    std::fprintf(stderr, "ref=%d worst colour error %.3f EV, mean green error %.3f\n", r, worst, ghost / ng);
    assert(worst < 0.04);
    assert(ghost / ng < 0.08);
    std::puts("ok");
}
