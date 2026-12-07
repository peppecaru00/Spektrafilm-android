// Host test:  g++ -O2 -std=c++17 -I../../main/cpp burst_bracket_edge_test.cpp && ./a.out
// A bright bluish sky over a dark sill, bracketed: the long frames clip the sky's green (not
// its red), and sit one pixel off the short ones (alignment moves whole quads, so that stays).
// Where a post the long frames saw is gone in the short ones, the tile check drops them. The merge must
// write no false white (clips that are not there) and no colour fringe along the sill.
#include "burst_merge.h"
#include <cassert>
#include <cstdio>
#include <random>

static float scene(float x, float y, int c, float sill) {  // short-frame DN above black
    const float sky[3] = {120, 330, 300};                    // the long frames (4x) clip G and B, not R
    if (y < sill + 0.08f * x) return sky[c];
    return 6.0f + 2 * c;
}

int main() {
    const int W = 512, H = 384, N = 4, NS = 2;
    const float black = 64, white = 1023, range = white - black;
    const float S = 3e-4f, O = 4e-6f;
    const int cfa[4] = {2, 1, 1, 0};
    std::mt19937 rng(5);
    std::vector<std::vector<uint16_t>> data(N, std::vector<uint16_t>(W * H));
    std::vector<float> gain(N);
    for (int f = 0; f < N; ++f) {
        const bool lng = f >= NS;
        const float expo = lng ? 4.0f : 1.0f;
        gain[f] = 1.0f / expo;
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const int c = cfa[(y & 1) * 2 + (x & 1)];
                // Long frames one pixel down; in the short ones the sill's left part sits 12 px lower.
                const float sill = 170.0f + (!lng && x < 160 ? 12.0f : 0.0f);
                float v = scene(x, y + (lng ? 1.0f : 0.0f), c, sill) * expo;
                // A dark post in front of the sky that only the long frames saw (it moved away):
                // around it the short frames mismatch the reference, which is clipped beside it.
                if (lng && x >= 100 && x < 124 && y < 150) v = 6.0f * expo;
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
    sfburst::merge(frames, p, out.data());
    // False whites: nothing in the scene clips in the short frames.
    int falseWhite = 0;
    for (int i = 0; i < W * H; ++i) falseWhite += out[i] >= (white - 1) * 64;
    // Fringe: along the sill (on the reference's grid: the long frames, one pixel down), each
    // colour's mean error against the scene, in units of that colour's sky value. A colour
    // taken a pixel off shows as one channel biased against the others at the edge.
    double err[3] = {0, 0, 0};
    int cnt[3] = {0, 0, 0};
    for (int y = 100; y < 300; ++y)
        for (int x = 200; x < W - 8; ++x) {
            const float edge = 170.0f + 0.08f * x - 1.0f;  // where the sill is in the reference
            if (std::fabs(y - edge) > 3) continue;
            const int c = cfa[(y & 1) * 2 + (x & 1)];
            const float sky[3] = {120, 330, 300};
            err[c] += (out[y * W + x] / 64.0f - black - scene(x, y + 1.0f, c, 170.0f)) / sky[c];
            ++cnt[c];
        }
    for (int c = 0; c < 3; ++c) err[c] /= cnt[c];
    const double worst = std::max({std::fabs(err[0] - err[1]), std::fabs(err[2] - err[1]), std::fabs(err[0] - err[2])});
    std::fprintf(stderr, "false white px %d, edge colour bias R %+.3f G %+.3f B %+.3f (spread %.3f)\n", falseWhite, err[0], err[1], err[2], worst);
    assert(falseWhite == 0);
    assert(worst < 0.05);
    std::puts("ok");
}
