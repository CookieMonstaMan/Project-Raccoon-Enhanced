// Project Raccoon FSR 1.0 output-layer upscaler. SPDX-License-Identifier: MIT
#pragma once
#include <vulkan/vulkan.h>
#include <cstdint>
#include <memory>

struct RaccoonFsrConfig {
  int mode = 0;            // 0 = Off, 1 = EASU, 2 = EASU + RCAS
  float rcasStops = 1.0f;  // Low=2.0, Medium=1.0, High=0.0 (0 = max sharpness)
  bool requested() const { return mode > 0; }
};

class RaccoonFSR {
public:
  RaccoonFSR();
  ~RaccoonFSR();
  RaccoonFSR(const RaccoonFSR&) = delete;
  RaccoonFSR& operator=(const RaccoonFSR&) = delete;

  static RaccoonFsrConfig Config();
  static bool Requested() { return Config().requested(); }
  static bool IsSupportedFormat(VkFormat format);

  // instance/physical/device must stay alive while RaccoonFSR is used.
  bool Init(VkInstance instance, VkPhysicalDevice physical, VkDevice device,
      PFN_vkGetInstanceProcAddr gipa, const char* label);
  bool Ready() const { return p != nullptr; }
  const RaccoonFsrConfig& GetConfig() const;

  // srcView is sampled as non-linear RGB at srcViewport inside a resource of
  // srcResourceExtent; offsets are in texels. outImage/outView must be
  // R8G8B8A8_UNORM with STORAGE usage and outExtent == outSize.
  bool Process(VkCommandBuffer cmd,
      VkImage srcImage, VkImageView srcView, VkFormat srcFormat,
      VkExtent2D srcResourceExtent, VkExtent2D srcViewport, VkImageLayout srcLayout,
      VkImage outImage, VkImageView outView, VkExtent2D outExtent);

private:
  struct Impl;
  std::unique_ptr<Impl> p;
};
