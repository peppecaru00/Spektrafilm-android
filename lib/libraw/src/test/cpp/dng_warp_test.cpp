// Host test for dng_warp.h:  g++ -O2 -std=c++17 -I../../main/cpp dng_warp_test.cpp -pthread && ./a.out
// Parses a WarpRectilinear opcode list, and checks the banded in-place remap against a plain
// full-copy one, with an ultra-wide's correction (corners pulled ~10% toward the centre).
#include "dng_warp.h"
#include <cassert>
#include <cstdio>

static void putBe32(std::vector<uint8_t>& v, uint32_t x) {
    for (int i = 3; i >= 0; --i) v.push_back(uint8_t(x >> (8 * i)));
}
static void putBeDouble(std::vector<uint8_t>& v, double d) {
    uint64_t x;
    std::memcpy(&x, &d, 8);
    for (int i = 7; i >= 0; --i) v.push_back(uint8_t(x >> (8 * i)));
}

int main() {
    const double k[4] = {1.00511, -0.11178, 0.38439, -0.38175}, cx = 0.49155, cy = 0.48371;
    // An opcode list: a GainMap-like opcode to skip, then WarpRectilinear with one plane.
    std::vector<uint8_t> list;
    putBe32(list, 2);
    putBe32(list, 9); putBe32(list, 0x01030000); putBe32(list, 0); putBe32(list, 8);
    putBe32(list, 0); putBe32(list, 0);
    putBe32(list, 1); putBe32(list, 0x01030000); putBe32(list, 1); putBe32(list, 4 + 48 + 16);
    putBe32(list, 1);
    for (double v : k) putBeDouble(list, v);
    putBeDouble(list, 0); putBeDouble(list, 0);
    putBeDouble(list, cx); putBeDouble(list, cy);
    const dngwarp::Warp w = dngwarp::parse(list.data(), list.size());
    assert(w.valid && w.k[1] == k[1] && w.k[3] == k[3] && w.cx == cx && w.cy == cy);
    assert(!dngwarp::isIdentity(w, 1600, 1200));
    dngwarp::Warp id;
    id.valid = true;
    assert(dngwarp::isIdentity(id, 1600, 1200));

    const int W = 1600, H = 1200, C = 4;
    std::vector<uint16_t> img(size_t(W) * H * C);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x)
            for (int c = 0; c < C; ++c)
                img[(size_t(y) * W + x) * C + c] = uint16_t(((x / 16 + y / 16) % 2 ? 50000 : 2000) + 97 * c + (x * 7 + y * 3) % 500);
    // Reference: full copy, every pixel sampled with the same mapping.
    std::vector<uint16_t> ref(img.size());
    const dngwarp::Mapper map(w, W, H);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x) {
            double sx, sy;
            map(x + 0.5, y + 0.5, sx, sy);
            const double fx = std::clamp(sx - 0.5, 0.0, double(W - 1)), fy = std::clamp(sy - 0.5, 0.0, double(H - 1));
            const int x0 = std::min(int(fx), W - 2), y0 = std::min(int(fy), H - 2);
            const double ax = fx - x0, ay = fy - y0;
            for (int c = 0; c < C; ++c) {
                auto at = [&](int xx, int yy) { return double(img[(size_t(yy) * W + xx) * C + c]); };
                const double v = (at(x0, y0) * (1 - ax) + at(x0 + 1, y0) * ax) * (1 - ay) + (at(x0, y0 + 1) * (1 - ax) + at(x0 + 1, y0 + 1) * ax) * ay;
                ref[(size_t(y) * W + x) * C + c] = uint16_t(std::lround(std::clamp(v, 0.0, 65535.0)));
            }
        }
    std::vector<uint16_t> out = img;
    dngwarp::apply(out.data(), W, H, C, w, 4);
    long diff = 0;
    for (size_t i = 0; i < out.size(); ++i) diff += out[i] != ref[i];
    // The corner pixel samples from well inside the frame (the correction pulls corners in).
    double sx, sy;
    map(0.5, 0.5, sx, sy);
    std::fprintf(stderr, "differing samples %ld of %zu; corner (0,0) samples source (%.1f, %.1f)\n", diff, out.size(), sx, sy);
    assert(diff == 0);
    assert(sx > 40 && sy > 30);
    std::puts("ok");
}
