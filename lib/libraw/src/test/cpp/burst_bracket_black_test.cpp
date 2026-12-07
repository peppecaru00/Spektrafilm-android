// Host test: a bracket whose long frames have a higher black (dark current) merges without an
// offset in the shadows when each frame's own black is given.
//   g++ -O2 -std=c++17 -I../../main/cpp burst_bracket_black_test.cpp && ./a.out
#include "burst_merge.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

int main() {
    const int W = 256, H = 192, N = 4;
    const float white = 1023, shortBlack = 63.9f, longBlack = 64.6f;
    const float truth = 2.0f;  // deep shadow, short-frame DN above black (long frames see 4x)
    std::mt19937 rng(3);
    std::vector<std::vector<uint16_t>> data(N, std::vector<uint16_t>(W * H));
    std::vector<float> gain(N), frameBlack(4 * N);
    for (int f = 0; f < N; ++f) {
        const bool isLong = f > 0;
        const float expo = isLong ? 4.0f : 1.0f, black = isLong ? longBlack : shortBlack;
        gain[f] = 1.0f / expo;
        for (int c = 0; c < 4; ++c) frameBlack[f * 4 + c] = black;
        for (int i = 0; i < W * H; ++i) {
            const float v = truth * expo + black + std::normal_distribution<float>(0, 1.5f)(rng);
            data[f][i] = static_cast<uint16_t>(std::clamp(std::round(v), 0.0f, white));
        }
    }
    std::vector<sfburst::Frame> frames;
    for (auto& d : data) frames.push_back({reinterpret_cast<const uint8_t*>(d.data()), W * 2});
    sfburst::Params p;
    p.width = W; p.height = H; p.white = white;
    for (float& b : p.black) b = shortBlack;  // the first frame's, as the app used to pass for all
    p.noiseS = 3e-4f; p.noiseO = 4e-6f; p.outShift = 6;
    p.gain = gain;
    p.refCandidates = {1, 2, 3};
    p.frameBlack = frameBlack;
    std::vector<uint16_t> out(W * H);
    const auto res = sfburst::merge(frames, p, out.data());
    // The output carries the reference's black (a long frame's), as the DNG declares it.
    const float outBlack = frameBlack[res.reference * 4];
    double sum = 0;
    for (int i = 0; i < W * H; ++i) sum += out[i] / 64.0 - outBlack;
    const double mean = sum / (W * H);
    std::printf("shadow mean %.3f (truth %.3f)\n", mean, truth);
    assert(std::fabs(mean - truth) < 0.05);
    // Without per-frame black the long frames' extra 0.7 DN (x1/4) would show as an offset.
    p.frameBlack.clear();
    sfburst::merge(frames, p, out.data());
    sum = 0;
    for (int i = 0; i < W * H; ++i) sum += out[i] / 64.0 - shortBlack;
    std::printf("shared black: shadow mean %.3f\n", sum / (W * H));
    assert(std::fabs(sum / (W * H) - truth) > 0.1);
    std::puts("ok");
}
