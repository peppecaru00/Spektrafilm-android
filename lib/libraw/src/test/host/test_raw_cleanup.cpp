// Host contract for the opt-in RAW clean-up steps in raw_cleanup.h (#259). GPLv3.
#include "raw_cleanup.h"

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

namespace {

int failures = 0;

void check(bool ok, const char* what) {
    if (!ok) {
        std::printf("FAIL %s\n", what);
        ++failures;
    } else {
        std::printf("ok   %s\n", what);
    }
}

// The denoiser's own luma: chroma NR must leave it untouched.
float luma(const float* px) { return 0.25f * px[0] + 0.5f * px[1] + 0.25f * px[2]; }

void hotPixels() {
    using spectrafilm::cleanup::correctHotPixelsBayer;
    constexpr int w = 32, h = 24;
    constexpr std::size_t pitch = 40;  // padded rows, like LibRaw's raw_pitch
    const unsigned black = 512, maximum = 16383;
    std::vector<std::uint16_t> flat(pitch * h, 0xBEEF);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            flat[y * pitch + x] = static_cast<std::uint16_t>(black + 1000 + ((x & 1) + (y & 1)) * 200);
        }
    }

    auto mosaic = flat;
    check(correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum) == 0 &&
              mosaic == flat,
          "flat Bayer mosaic is unchanged");

    mosaic[11 * pitch + 13] = 16000;
    const long fixed = correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum);
    check(fixed == 1, "one stuck photosite is corrected");
    check(mosaic == flat, "stuck photosite takes its same-colour neighbours' median");

    // A genuine highlight spread over its same-colour neighbours is kept.
    mosaic = flat;
    for (int dy = -2; dy <= 2; dy += 2) {
        for (int dx = -2; dx <= 2; dx += 2) mosaic[(11 + dy) * pitch + 13 + dx] = 9000;
    }
    mosaic[11 * pitch + 13] = 16000;
    auto spread = mosaic;
    check(correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum) == 0 &&
              mosaic == spread,
          "spread highlight is not treated as a hot pixel");

    // Below the floor nothing changes, however large the ratio.
    mosaic = flat;
    for (auto& v : mosaic) v = static_cast<std::uint16_t>(black);
    mosaic[11 * pitch + 13] = static_cast<std::uint16_t>(black + 300);
    spread = mosaic;
    check(correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum) == 0 &&
              mosaic == spread,
          "dim isolated sample below the floor is kept");

    // Padding past the row width is never read or written.
    mosaic = flat;
    mosaic[11 * pitch + 13] = 16000;
    correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum);
    bool paddingIntact = true;
    for (int y = 0; y < h; ++y) {
        for (std::size_t x = w; x < pitch; ++x) paddingIntact &= mosaic[y * pitch + x] == 0xBEEF;
    }
    check(paddingIntact, "row padding is untouched");

    std::atomic<bool> cancel{true};
    mosaic = flat;
    check(correctHotPixelsBayer(mosaic.data(), w, h, pitch, black, maximum, &cancel) == -1,
          "cancelled hot-pixel pass reports -1");
    check(correctHotPixelsBayer(mosaic.data(), w, h, pitch, maximum, black) == 0,
          "frame without usable range is a no-op");
}

// Flat grey-ish colour plus independent per-channel noise, so all chroma variance is noise.
std::vector<float> noisyImage(int w, int h) {
    std::mt19937 rng(259);
    std::normal_distribution<float> noise(0.0f, 0.04f);
    std::vector<float> rgb(static_cast<std::size_t>(w) * h * 3U);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float* px = &rgb[(static_cast<std::size_t>(y) * w + x) * 3U];
            const float base = 0.4f;
            px[0] = base * 0.9f + noise(rng);
            px[1] = base + noise(rng);
            px[2] = base * 1.1f + noise(rng);
        }
    }
    return rgb;
}

double chromaVariance(const std::vector<float>& rgb) {
    double sum = 0.0, sq = 0.0;
    const std::size_t n = rgb.size() / 3U;
    for (std::size_t p = 0; p < n; ++p) {
        const float d = rgb[p * 3U] - rgb[p * 3U + 2U];
        sum += d;
        sq += static_cast<double>(d) * d;
    }
    const double mean = sum / static_cast<double>(n);
    return sq / static_cast<double>(n) - mean * mean;
}

double lumaVariance(const std::vector<float>& rgb) {
    double sum = 0.0, sq = 0.0;
    const std::size_t n = rgb.size() / 3U;
    for (std::size_t p = 0; p < n; ++p) {
        const float l = luma(&rgb[p * 3U]);
        sum += l;
        sq += static_cast<double>(l) * l;
    }
    const double mean = sum / static_cast<double>(n);
    return sq / static_cast<double>(n) - mean * mean;
}

void chroma(int w, int h, const char* label) {
    using spectrafilm::cleanup::reduceNoise;
    const auto original = noisyImage(w, h);

    auto image = original;
    check(reduceNoise(image.data(), w, h, 0.0f, 0.0f) && image == original,
          "strength 0 is an exact no-op");
    check(reduceNoise(image.data(), w, h, -5.0f, -5.0f) && image == original,
          "negative strength is a no-op");
    check(reduceNoise(image.data(), w, h, std::nanf(""), std::nanf("")) && image == original,
          "NaN strength is a no-op");

    image = original;
    check(reduceNoise(image.data(), w, h, 0.0f, 100.0f), label);
    float worstLuma = 0.0f;
    bool finite = true;
    for (std::size_t p = 0; p < image.size() / 3U; ++p) {
        worstLuma = std::max(worstLuma, std::fabs(luma(&image[p * 3U]) - luma(&original[p * 3U])));
        for (int c = 0; c < 3; ++c) finite &= std::isfinite(image[p * 3U + c]);
    }
    std::printf("     luma max_abs %.3g, chroma variance %.4g -> %.4g\n", worstLuma,
                chromaVariance(original), chromaVariance(image));
    check(finite, "chroma NR output is finite");
    check(worstLuma < 1e-5f, "chroma NR preserves each pixel's luminance");
    check(chromaVariance(image) < 0.25 * chromaVariance(original),
          "chroma NR cuts chroma noise variance by more than 4x");

    image = original;
    reduceNoise(image.data(), w, h, 100.0f, 0.0f);
    std::printf("     luma variance %.4g -> %.4g\n", lumaVariance(original), lumaVariance(image));
    check(lumaVariance(image) < 0.25 * lumaVariance(original),
          "luma NR cuts luma noise variance by more than 4x");

    std::atomic<bool> cancel{true};
    image = original;
    check(!reduceNoise(image.data(), w, h, 100.0f, 100.0f, &cancel),
          "cancelled NR reports false");
}

}  // namespace

void edgeKept() {
    using spectrafilm::cleanup::reduceNoise;
    // A vertical colour step (R-G jumps by 0.5, ~9x its noise) on heavy noise: both denoisers
    // at strength 50 must keep it sharp (no smear, no colour bleed). At 100 it spreads ~4 px,
    // as colour edges near the threshold do in any threshold denoiser.
    constexpr int w = 400, h = 300;
    auto image = noisyImage(w, h);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            float* px = &image[(static_cast<std::size_t>(y) * w + x) * 3U];
            const bool right = x >= w / 2;
            px[0] += right ? 0.35f : -0.05f;
            px[1] += right ? -0.05f : 0.05f;
        }
    reduceNoise(image.data(), w, h, 50.0f, 50.0f);
    const auto colMean = [&](int x, int c) {
        double s = 0.0;
        for (int y = 0; y < h; ++y) s += image[(static_cast<std::size_t>(y) * w + x) * 3U + c];
        return s / h;
    };
    // Two pixels either side of the step are already at (nearly) their side's level.
    const double rStep = colMean(w / 2 + 2, 0) - colMean(w / 2 - 3, 0);
    const double gStep = colMean(w / 2 + 2, 1) - colMean(w / 2 - 3, 1);
    std::printf("     step 2 px either side: R %.3f (0.40), G %.3f (-0.10)\n", rStep, gStep);
    check(rStep > 0.36 && gStep < -0.08, "strength-50 NR keeps a sharp colour edge");
}

void banding() {
    using spectrafilm::cleanup::reduceNoise;
    // Tiled processing must equal one whole-image pass: the halo carries every pixel that
    // can influence a tile's interior, and later bands read original pixels.
    constexpr int w = 600, h = 917;
    const auto original = noisyImage(w, h);
    bool same = true;
    for (float strength : {5.0f, 40.0f, 100.0f}) {
        auto whole = original;
        auto banded = original;
        reduceNoise(whole.data(), w, h, strength, strength, nullptr, 4096);
        reduceNoise(banded.data(), w, h, strength, strength, nullptr, 130);
        for (std::size_t i = 0; i < whole.size(); ++i) {
            same &= std::fabs(whole[i] - banded[i]) < 2e-6f;
        }
    }
    check(same, "tiled NR matches a whole-image pass");
}

void lightTouch() {
    using spectrafilm::cleanup::reduceNoise;
    constexpr int w = 2000, h = 1300;
    const auto original = noisyImage(w, h);
    auto image = original;
    reduceNoise(image.data(), w, h, 1.0f, 1.0f);
    const double kept = chromaVariance(image) / chromaVariance(original);
    std::printf("     strength 1 on %dx%d keeps %.3f of chroma variance\n", w, h, kept);
    check(kept > 0.9, "strength 1 keeps over 90% of chroma variance");
}

int main() {
    banding();
    edgeKept();
    lightTouch();
    hotPixels();
    chroma(640, 427, "NR on a preview-sized frame");
    chroma(2000, 1300, "NR on a frame larger than one band");
    if (failures != 0) {
        std::printf("%d failure(s)\n", failures);
        return EXIT_FAILURE;
    }
    std::printf("all raw clean-up checks passed\n");
    return EXIT_SUCCESS;
}
