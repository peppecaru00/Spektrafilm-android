// SPDX-FileCopyrightText: 2026 Spektrafilm Android contributors
// SPDX-License-Identifier: GPL-3.0-only
//
// DNG OpcodeList2 GainMap (opcode 9) on the Bayer raw store.
//
// LibRaw reads a DNG's opcode lists but never applies them (only the Adobe DNG SDK
// does). Phone DNGs (Android DngCreator, Apple ProRAW) carry the lens-shading
// correction there as one GainMap per CFA channel, so without it every phone RAW
// shows the sensor's raw vignetting and colour shading that the gallery's renderer
// removes. Only GainMap is handled; other opcodes in the list are skipped.
#ifndef SPECTRAFILM_DNG_GAIN_MAP_H
#define SPECTRAFILM_DNG_GAIN_MAP_H

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace spectrafilm::gainmap {

struct RawStore {
    uint16_t* data;
    int pitch;          // in pixels
    int topMargin;      // ActiveArea offset inside the raw store
    int leftMargin;
    int width;          // active (stage-2) image size, the map's coordinate frame
    int height;
    unsigned maximum;
    // Black level for an active-image pixel.
    unsigned (*black)(const void* ctx, int row, int col);
    const void* blackCtx;
};

namespace detail {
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
inline float beFloat(const uint8_t* p) {
    const uint32_t v = be32(p);
    float f;
    std::memcpy(&f, &v, 4);
    return f;
}
}  // namespace detail

// Applies every GainMap in the opcode list. Returns how many were applied.
inline int applyOpcodeList2(const uint8_t* list, size_t len, const RawStore& s) {
    using namespace detail;
    if (list == nullptr || len < 4 || s.data == nullptr || s.width <= 0 || s.height <= 0) return 0;
    const uint32_t count = be32(list);
    size_t at = 4;
    int applied = 0;
    for (uint32_t n = 0; n < count && at + 16 <= len; ++n) {
        const uint32_t id = be32(list + at);
        const uint32_t bytes = be32(list + at + 12);
        const uint8_t* p = list + at + 16;
        at += 16;
        if (bytes > len - at) break;
        at += bytes;
        if (id != 9 || bytes < 76) continue;
        const int top = int(be32(p)), left = int(be32(p + 4));
        const int bottom = int(be32(p + 8)), right = int(be32(p + 12));
        const uint32_t plane = be32(p + 16);
        const int rowPitch = int(be32(p + 24)), colPitch = int(be32(p + 28));
        const uint32_t pointsV = be32(p + 32), pointsH = be32(p + 36);
        const double spacingV = beDouble(p + 40), spacingH = beDouble(p + 48);
        const double originV = beDouble(p + 56), originH = beDouble(p + 64);
        const uint32_t mapPlanes = be32(p + 72);
        if (plane != 0 || pointsV == 0 || pointsH == 0 || mapPlanes == 0 || rowPitch <= 0 || colPitch <= 0 ||
            !(spacingV > 0) || !(spacingH > 0) || pointsV > 4096 || pointsH > 4096 ||
            uint64_t(pointsV) * pointsH * mapPlanes * 4 > bytes - 76) {
            continue;
        }
        auto gainAt = [&](uint32_t v, uint32_t h) {
            return beFloat(p + 76 + (size_t(v) * pointsH + h) * mapPlanes * 4);
        };
        const int r0 = std::max(top, 0), r1 = std::min(bottom, s.height);
        const int c0 = std::max(left, 0), c1 = std::min(right, s.width);
        std::vector<float> rowGains(pointsH);
        for (int r = r0; r < r1; r += rowPitch) {
            const double fv = std::clamp(((r + 0.5) / s.height - originV) / spacingV, 0.0, double(pointsV - 1));
            const uint32_t v0 = uint32_t(fv), v1 = std::min(v0 + 1, pointsV - 1);
            const float tv = float(fv - v0);
            for (uint32_t h = 0; h < pointsH; ++h) {
                rowGains[h] = gainAt(v0, h) * (1 - tv) + gainAt(v1, h) * tv;
            }
            uint16_t* line = s.data + size_t(r + s.topMargin) * s.pitch + s.leftMargin;
            for (int c = c0; c < c1; c += colPitch) {
                const double fh = std::clamp(((c + 0.5) / s.width - originH) / spacingH, 0.0, double(pointsH - 1));
                const uint32_t h0 = uint32_t(fh), h1 = std::min(h0 + 1, pointsH - 1);
                const float th = float(fh - h0);
                const float gain = rowGains[h0] * (1 - th) + rowGains[h1] * th;
                const float black = float(s.black(s.blackCtx, r, c));
                const float v = line[c];
                if (v <= black) continue;
                const float out = black + (v - black) * gain;
                line[c] = uint16_t(std::min(out + 0.5f, float(std::min(s.maximum, 65535U))));
            }
        }
        ++applied;
    }
    return applied;
}

}  // namespace spectrafilm::gainmap

namespace spectrafilm::phonedng {

// Some phone HALs (seen on OPPO main cameras) write a placeholder ColorMatrix that
// makes the sensor look like linear sRGB already, so camera->sRGB comes out as the
// identity and the picture renders washed out. A real phone-sensor calibration (the
// same phone's 3x telephoto, D65) is a far better stand-in.
constexpr double kFallbackXyzToCam[3][3] = {
    {0.6956, -0.1730, -0.0533},
    {-0.5003, 1.3221, 0.1385},
    {-0.1352, 0.2733, 0.4148},
};
constexpr float kFallbackRgbCam[3][3] = {
    {1.804f, -0.511f, -0.293f},
    {-0.187f, 1.450f, -0.263f},
    {0.046f, -0.718f, 1.672f},
};

// True when camera->sRGB (LibRaw's rgb_cam) is the identity placeholder.
inline bool isPlaceholderRgbCam(const float rgbCam[3][4]) {
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 3; ++c)
            if (std::fabs(rgbCam[r][c] - (r == c ? 1.0f : 0.0f)) > 0.02f) return false;
    return true;
}

}  // namespace spectrafilm::phonedng

#endif  // SPECTRAFILM_DNG_GAIN_MAP_H
