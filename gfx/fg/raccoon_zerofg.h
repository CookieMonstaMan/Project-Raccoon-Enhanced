#pragma once
#include <vulkan/vulkan.h>
#include <memory>
#include <functional>
#include <vector>

// Called only while DXVK owns its submission queue lock. The caller must keep
// the extension chain alive until Drain. Call Drain outside the queue lock.
class RaccoonZeroFG {
public:
  // Number of ZeroFG GPU contexts / host frame slots (2 or 3).
  static unsigned ContextCount();
  RaccoonZeroFG(VkInstance instance, VkPhysicalDevice physical, VkDevice device,
      VkQueue queue, uint32_t family, PFN_vkGetInstanceProcAddr loader,
      uint32_t apiVersion, bool sync2, bool extended, bool presentFences);
  ~RaccoonZeroFG();
  // presentTimingMode: 0 synthetic anchor, 1 VK_EXT_present_timing, 2 VK_GOOGLE_display_timing.
  // presentTimingStages: stages the swapchain surface supports (VkPresentStageFlagsEXT bits).
  bool Configure(VkSwapchainKHR chain, VkExtent2D extent, VkFormat format,
      const std::vector<VkImage>& images, VkExtent2D sourceExtent = {},
      uint32_t preTransform = 0x1u, uint32_t currentTransform = 0x1u,
      int presentTimingMode = 0, uint32_t presentTimingStages = 0);
  // False means no Vulkan work was submitted and DXVK must present normally.
  bool Present(const VkPresentInfoKHR& info, uint32_t imageIndex, VkResult& result);
  void EnableAsync(std::function<void(bool)> lock);
  // all=false drains the oldest pending frame; all=true drains every pending frame.
  VkResult Drain(bool all = false);
  static bool Requested();
  static bool RefreshAvailable();
  // Final cumulative telemetry summary (called from the shutdown hook before _exit).
  static void EmitFinalStats();
private:
  struct Impl;
  std::unique_ptr<Impl> p;
};
