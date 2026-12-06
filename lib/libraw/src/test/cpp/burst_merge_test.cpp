// Host test for burst_merge.h:  g++ -O2 -std=c++17 -I../../main/cpp burst_merge_test.cpp && ./a.out
// Synthetic Bayer scene, frames shifted by known even offsets with signal-dependent noise and a
// square that moves in one frame. Checks noise drops, detail survives and nothing ghosts.
#include "burst_merge.h"
#include <cassert>
#include <cstdio>
#include <random>

static float scene(int x, int y) {
    float v = 900 + 600 * std::sin(x / 9.0f) * std::cos(y / 13.0f);
    if ((x / 40 + y / 40) % 2) v += 700;  // hard edges
    return v;
}

int main() {
    const int W = 640, H = 480, N = 6;
    const float black = 64, white = 4095, range = white - black;
    const float S = 2e-4f, O = 2e-6f;
    const int shifts[N][2] = {{0, 0}, {2, 0}, {-4, 2}, {6, -4}, {-2, -6}, {4, 4}};
    std::mt19937 rng(1);
    std::vector<std::vector<uint16_t>> data(N, std::vector<uint16_t>(W * H));
    for (int f = 0; f < N; ++f)
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const int sx = x + shifts[f][0], sy = y + shifts[f][1];
                float v = scene(sx, sy);
                if (f == 3 && x >= 300 && x < 360 && y >= 200 && y < 260) v = 3500;  // moving object
                const float sd = std::sqrt(S * range * v + O * range * range);
                v += std::normal_distribution<float>(0, sd)(rng);
                data[f][y * W + x] = static_cast<uint16_t>(std::clamp(v + black, 0.0f, white));
            }
    std::vector<sfburst::Frame> frames;
    for (auto& d : data) frames.push_back({reinterpret_cast<const uint8_t*>(d.data()), W * 2});
    sfburst::Params p;
    p.width = W; p.height = H; p.white = white;
    for (float& b : p.black) b = black;
    p.noiseS = S; p.noiseO = O; p.outShift = 2;
    std::vector<uint16_t> out(W * H);
    const auto res = sfburst::merge(frames, p, out.data());

    const int r = res.reference;
    double eRef = 0, eOut = 0, eGhost = 0;
    int n = 0, ng = 0;
    for (int y = 40; y < H - 40; ++y)
        for (int x = 40; x < W - 40; ++x) {
            const float truth = scene(x + shifts[r][0], y + shifts[r][1]);
            const float merged = out[y * W + x] / 4.0f - black;
            const float single = data[r][y * W + x] - black;
            eRef += (single - truth) * (single - truth);
            eOut += (merged - truth) * (merged - truth);
            ++n;
            const int fx = x + shifts[r][0] - shifts[3][0], fy = y + shifts[r][1] - shifts[3][1];
            if (fx >= 300 && fx < 360 && fy >= 200 && fy < 260) { eGhost += std::fabs(merged - truth); ++ng; }
        }
    const double rmsRef = std::sqrt(eRef / n), rmsOut = std::sqrt(eOut / n), ghost = eGhost / ng;
    std::printf("ref=%d frames=%.2f rms single=%.1f merged=%.1f ratio=%.2f ghost=%.1f\n", r, res.meanFrames, rmsRef,
                rmsOut, rmsOut / rmsRef, ghost);
    assert(rmsOut < 0.6 * rmsRef);  // ~1/sqrt(6) = 0.41 ideal
    assert(res.meanFrames > 4.0f);
    assert(ghost < 0.5 * rmsRef);   // the square from frame 3 is rejected
    std::puts("ok");
}
