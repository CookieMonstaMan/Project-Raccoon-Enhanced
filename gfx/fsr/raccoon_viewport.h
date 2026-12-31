// Project Raccoon shared aspect-preserving viewport geometry. SPDX-License-Identifier: MIT
#pragma once
#include <vulkan/vulkan.h>
#include <cstdint>

// Unified centered dstRect used by the DXVK swapchain blitter, RaccoonFSR and ZeroFG.
// out/in extents are in swapchain image pixels. A 90/270-degree preTransform rotates the
// swapchain image relative to the display, so the centered rectangle is computed in display
// orientation and mapped back to image coordinates. With preTransform == IDENTITY (Android
// buffer already in display orientation) currentTransform is accounted for by the compositor
// and the rectangle stays in image coordinates.
struct RaccoonViewportRect {
  int32_t x = 0;
  int32_t y = 0;
  uint32_t width = 0;
  uint32_t height = 0;
};

static inline bool raccoon_transform_swaps_axes(uint32_t transform) {
  // VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR (0x2) / ROTATE_270_BIT_KHR (0x8)
  return (transform & 0xAu) != 0;
}

static inline RaccoonViewportRect raccoon_centered_aspect_rect(
    uint32_t outW, uint32_t outH, uint32_t inW, uint32_t inH,
    uint32_t preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
    uint32_t currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR) {
  RaccoonViewportRect r{};
  if (!outW || !outH) return r;
  if (!inW || !inH) { r.width = outW; r.height = outH; return r; }
  const bool preSwap = raccoon_transform_swaps_axes(preTransform);
  const bool curSwap = raccoon_transform_swaps_axes(currentTransform);
  const bool swap = preSwap && !curSwap;
  const uint32_t dispW = swap ? outH : outW;
  const uint32_t dispH = swap ? outW : outH;
  uint32_t w = dispW, h = dispH;
  if (uint64_t(dispW) * inH > uint64_t(dispH) * inW) {
    h = dispH;
    w = (uint32_t)(((uint64_t)dispH * inW + inH / 2u) / inH);
    if (!w) w = 1;
  } else if (uint64_t(dispW) * inH < uint64_t(dispH) * inW) {
    w = dispW;
    h = (uint32_t)(((uint64_t)dispW * inH + inW / 2u) / inW);
    if (!h) h = 1;
  }
  if (w > dispW) w = dispW;
  if (h > dispH) h = dispH;
  const int32_t x = int32_t((dispW - w) / 2u);
  const int32_t y = int32_t((dispH - h) / 2u);
  if (!swap) {
    r.x = x; r.y = y; r.width = w; r.height = h;
    return r;
  }
  // Display-space rect -> 90/270 pre-rotated image coordinates (centered rectangle transpose).
  r.x = y;
  r.y = int32_t(outH) - x - int32_t(w);
  r.width = h;
  r.height = w;
  return r;
}
