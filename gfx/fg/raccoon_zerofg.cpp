// Project Raccoon inline ZeroFG integration. SPDX-License-Identifier: MIT
#include "raccoon_zerofg.h"
#include "zerofg_inline_present_thread.h"
#include "raccoon_fsr.h"
#include "raccoon_viewport.h"
#include "frame_hist.h"
#include "thermal_probe.h"
#include <zerofg/zerofg.h>
#include <zerofg/inline_pacer.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#ifdef __ANDROID__
#include <android/log.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#define FGLOG(...) __android_log_print(ANDROID_LOG_INFO, "RaccoonZeroFG", __VA_ARGS__)
#else
#define FGLOG(...) std::fprintf(stderr, __VA_ARGS__)
#endif

static std::atomic<unsigned long> g_generatedPresented{0};
extern "C" __attribute__((visibility("default"))) unsigned long hp_zerofg_generated_count() {
  return g_generatedPresented.load(std::memory_order_relaxed);
}
// Set only after ZeroFG initialized successfully with a 1280x720 work extent
// and its internal FSR upscaler is ready. The DXVK blitter must only switch to
// the raw 720p stage when this is true; otherwise it keeps the normal full-frame
// FSR/bilinear path (never leaving a 720p frame in the corner).
static std::atomic<bool> g_rawReady{false};
extern "C" __attribute__((visibility("default"))) int hp_zerofg_raw_ready(void) {
  return g_rawReady.load(std::memory_order_acquire) ? 1 : 0;
}

namespace {
RaccoonZeroFG* g_activeZeroFg = nullptr;
// Last stats-final line captured when the ZeroFG object is destroyed before the shutdown hook.
std::string g_finalStatsLine;

uint64_t nowNs() {
  return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(
      std::chrono::steady_clock::now().time_since_epoch()).count());
}
struct Picture { VkImage image{}; VkDeviceMemory memory{}; VkImageView view{}; };

enum class ControlMode : unsigned { Adaptive = 0, Priority = 1 };

struct WindowStats {
  uint64_t real = 0, generated = 0, attempts = 0;
  uint64_t skipOverload = 0, skipAcquire = 0, skipPlan = 0, skipHistory = 0, skipDeadline = 0, skipThermal = 0;
  uint64_t planCountSkips = 0, planPhaseSkips = 0;
  uint64_t interpolationErrors = 0, presentErrors = 0;
  double genMsSum = 0.0, fsrMsSum = 0.0;
  uint64_t genMsCount = 0, fsrMsCount = 0;
  double acquireMsSum = 0.0;
  uint64_t acquireCount = 0;
  void reset() { *this = WindowStats{}; }
};
}

unsigned RaccoonZeroFG::ContextCount() {
  const char* c = std::getenv("RE2_ZEROFG_CONTEXTS");
  char buf[24] = {};
#ifdef __ANDROID__
  if ((!c || !c[0]) && __system_property_get("debug.raccoon.zfg_contexts", buf) > 0 && buf[0]) c = buf;
#endif
  int n = c ? std::atoi(c) : 2;
  if (n < 2) n = 2;
  if (n > 3) n = 3;
  return unsigned(n);
}

namespace {
ControlMode readMode() {
  const char* m = std::getenv("RE2_ZEROFG_MODE");
  char buf[24] = {};
#ifdef __ANDROID__
  if ((!m || !m[0]) && __system_property_get("debug.raccoon.zfg_mode", buf) > 0 && buf[0]) m = buf;
#endif
  if (m && (!std::strcmp(m, "priority") || !std::strcmp(m, "1"))) return ControlMode::Priority;
  return ControlMode::Adaptive;
}
}

struct RaccoonZeroFG::Impl {
  VkInstance instance{};
  VkPhysicalDevice physical{};
  VkDevice device{};
  VkQueue queue{};
  uint32_t family{};
  PFN_vkGetInstanceProcAddr loader{};
  PFN_vkGetDeviceProcAddr gdpa{};
  bool supported{}, active{}, history{}, failed{}, presentFences{};
  // Present feedback: 0 = synthetic per-issue anchor, 1 = VK_EXT_present_timing, 2 = VK_GOOGLE_display_timing.
  int presentTimingReq = 0;
  uint32_t presentTimingReqStages = 0;
  int presentTimingBackend = 0;
  bool timingActive = false, timingAnchorSet = false;
  bool timingStageLocal = false;
  uint32_t timingStage = 0;
  uint64_t timingDomainId = 0;
  uint32_t timingStageMask = 0;
  static constexpr uint32_t kTimingQueueSize = 16;
  PFN_vkSetSwapchainPresentTimingQueueSizeEXT pSetTimingQueueSize{};
  PFN_vkGetSwapchainTimeDomainPropertiesEXT pGetTimingDomains{};
  PFN_vkGetPastPresentationTimingEXT pGetPastTiming{};
  PFN_vkGetPastPresentationTimingGOOGLE pGetPastTimingGoogle{};
  PFN_vkGetRefreshCycleDurationGOOGLE pGetRefreshCycleGoogle{};
  PFN_vkGetCalibratedTimestampsEXT pGetCalibTimestamps{};
  int64_t timingOffsetNs = 0;       // CLOCK_MONOTONIC = stage-local + timingOffsetNs
  bool timingOffsetValid = false;
  bool timingRawMono = false;       // stage-local domain directly reports CLOCK_MONOTONIC ns
  uint64_t timingLastCalibNs = 0, timingLastCalibAttemptNs = 0;
  uint64_t timingCalibCalls = 0, timingCalibErrors = 0, timingCalibOk = 0;
  zerofg::RefreshMeter refreshMeter;
  uint64_t timingStartNs = 0, timingLastResultNs = 0;
  uint64_t timingPolls = 0, timingResults = 0, timingErrors = 0, timingLogCount = 0, timingRawLogs = 0;
  int64_t timingLastDeltaNs = 0;
  uint64_t nextExtPresentId = 1;
  uint32_t nextGooglePresentId = 1;
  struct TimingRecord { uint64_t id = 0; uint64_t plannedNs = 0; bool real = false; bool used = false; };
  static constexpr size_t kTimingRing = 128;
  TimingRecord timingRing[kTimingRing];
  size_t timingRingPos = 0;
  VkSwapchainKHR chain{};
  VkExtent2D extent{};
  VkExtent2D sourceExtent{};
  VkExtent2D workExtent{};
  uint32_t preTransform = 0x1u;
  uint32_t currentTransform = 0x1u;
  VkFormat format{};
  std::vector<VkImage> images;
  std::unique_ptr<RaccoonFSR> fsr;
  Picture fsrOut;
  VkRect2D fsrDst{};
  bool fsrPath = false;
  static constexpr unsigned kMaxSlots = 3;
  static constexpr uint32_t kQueryStride = 7;
  unsigned slots = 2;
  ControlMode mode = ControlMode::Adaptive;
  Picture real[kMaxSlots];
  unsigned slot{};
  uint64_t sequence{}, lastIssue{}, refreshNs{};
  VkCommandPool pool{};
  VkQueryPool queryPool{};
  bool timestamps = false;
  double timestampMs = 0.0;

  struct Frame {
    Picture output;
    VkCommandBuffer cmd{};
    VkFence fence{};
    VkSemaphore acquired{};
    bool outputReady{}, pending{}, paired{};
    uint64_t issue{}, completed{};
    VkSwapchainPresentFenceInfoEXT generatedFence{};
    VkFence presentDone{};
    bool presentPending{};
    VkResult results[2]{};
    uint8_t queryMask{};
    // Host-owned present extension chain for the two outputs (generated, real); alive until the
    // slot is drained (WaitPending), which is the same lifetime rule as generatedFence/info.pNext.
    struct PresentExt {
      VkPresentId2KHR id2{};
      VkPresentTimingInfoEXT timing{};
      VkPresentTimingsInfoEXT timings{};
      uint64_t id = 0;
    } presentExt[2];
  } frames[kMaxSlots];
  uint64_t cadence{};

  // Smooth adaptive generation control (replaces the coarse 1-of-4 throttler).
  static constexpr double kMinAllowance = 0.5;
  static constexpr uint64_t kEmergencyNs = 250000000ull;
  static constexpr uint64_t kEmergencyClearNs = 150000000ull;
  static constexpr uint64_t kMaxAcquireWaitNs = 500000ull;
  double allowance = 1.0, tokens = 0.0;
  bool pressured = false, emergency = false;
  uint64_t baseDelayNs = 0, genDelayNs = 0;
  uint32_t baseDelaySamples = 0, genDelaySamples = 0;
  unsigned overloadLevel = 0;
  uint64_t lastPlanLatency = 0, lastDeadlineSlack = 0;
  float lastPlanPhase = 1.0f;
  bool lastPlanHeld = false;
  uint32_t lastPlanSkipped = 0;
  uint64_t lastAcquireLogAt = 0;
  uint64_t acquireBackoffUntil = 0;
  bool acquireTimedAllowed = true;

  std::vector<VkSemaphore> signals;
  std::unique_ptr<zerofg::Interpolator> engine;
  zerofg::InlinePacer pacer;
  zerofg::InlineReadiness readiness;
  zerofg::inline_host::PresentThread presenter;
  std::mutex workerQueue;
  std::function<void(bool)> hostLock;

  // Per-second aggregated diagnostics.
  WindowStats win;
  double cumGenMs = 0.0, cumFsrMs = 0.0;
  uint64_t cumGenCount = 0, cumFsrCount = 0, cumRealFrames = 0, cumGeneratedFrames = 0;
  uint64_t statsAt = 0;

  // Real-frame interval histogram: rolling ring for per-second stats + cumulative for exit.
  static constexpr size_t kHistRing = 600;
  float ringMs[kHistRing] = {};
  size_t ringPos = 0, ringCount = 0;
  FrameHist cumHist;
  double sessionStartNs = 0.0;

  // Optional predictive thermal guard (off by default: RE2_ZEROFG_THERMAL_GUARD=1).
  bool thermalGuardOn = false;
  float thermalSoft = 0.85f, thermalHard = 0.98f;
  int thermalStatusSoft = 2;
  uint64_t thermalCheckAt = 0;
  int thermalGuardState = -1;   // 0 normal, 1 reduce, 2 stop generation
  char thermalReason[160] = "disabled";
  std::atomic<uint64_t> presCount{0}, presLockCount{0}, presCallNs{0}, presLockNs{0};
  uint64_t snapPresCount = 0, snapPresCallNs = 0, snapLockCount = 0, snapLockNs = 0;

  template<class T> T d(const char* name) const { return reinterpret_cast<T>(gdpa(device, name)); }
  template<class T> T i(const char* name) const { return reinterpret_cast<T>(loader(instance, name)); }
#define F(n) d<PFN_vk##n>("vk" #n)
#define I(n) i<PFN_vk##n>("vk" #n)
  bool make(Picture& p, VkImageUsageFlags usage, VkExtent2D size = {}, VkFormat fmt = VK_FORMAT_A2B10G10R10_UNORM_PACK32) {
    if (!size.width || !size.height) size = workExtent.width && workExtent.height ? workExtent : extent;
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D; ci.format = fmt;
    ci.extent = {size.width, size.height, 1}; ci.mipLevels = ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT; ci.tiling = VK_IMAGE_TILING_OPTIMAL;
    ci.usage = usage; ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (F(CreateImage)(device, &ci, nullptr, &p.image) != VK_SUCCESS) return false;
    VkMemoryRequirements req{}; F(GetImageMemoryRequirements)(device, p.image, &req);
    VkPhysicalDeviceMemoryProperties mem{}; I(GetPhysicalDeviceMemoryProperties)(physical, &mem);
    uint32_t type = ~0u;
    for (uint32_t t = 0; t < mem.memoryTypeCount; ++t)
      if ((req.memoryTypeBits & (1u << t)) && (mem.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) { type = t; break; }
    if (type == ~0u) return false;
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size; ai.memoryTypeIndex = type;
    if (F(AllocateMemory)(device, &ai, nullptr, &p.memory) != VK_SUCCESS ||
        F(BindImageMemory)(device, p.image, p.memory, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = p.image; vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.format = ci.format;
    vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return F(CreateImageView)(device, &vi, nullptr, &p.view) == VK_SUCCESS;
  }
  void destroy(Picture& p) {
    if (p.view) F(DestroyImageView)(device, p.view, nullptr);
    if (p.image) F(DestroyImage)(device, p.image, nullptr);
    if (p.memory) F(FreeMemory)(device, p.memory, nullptr);
    p = {};
  }
  void resetControl() {
    allowance = 1.0; tokens = 0.0; pressured = false; emergency = false;
    baseDelayNs = genDelayNs = 0; baseDelaySamples = genDelaySamples = 0;
    overloadLevel = 0; acquireBackoffUntil = 0; acquireTimedAllowed = true;
  }
  void clear() {
    g_rawReady.store(false, std::memory_order_release);
    presenter.Stop();
    engine.reset();
    fsr.reset();
    destroy(fsrOut);
    fsrPath = false;
    workExtent = {};
    for (auto& p : real) destroy(p);
    for (auto& f : frames) {
      if (f.presentPending) F(WaitForFences)(device, 1, &f.presentDone, VK_TRUE, UINT64_MAX);
      if (f.presentDone) F(DestroyFence)(device, f.presentDone, nullptr);
      if (f.acquired) F(DestroySemaphore)(device, f.acquired, nullptr);
      if (f.fence) F(DestroyFence)(device, f.fence, nullptr);
      destroy(f.output);
      f = {};
    }
    for (auto s : signals) if (s) F(DestroySemaphore)(device, s, nullptr);
    signals.clear();
    if (queryPool) F(DestroyQueryPool)(device, queryPool, nullptr);
    queryPool = {}; timestamps = false;
    if (pool) F(DestroyCommandPool)(device, pool, nullptr);
    pool = {}; active = history = false; sequence = lastIssue = 0; slot = 0;
    pacer.Reset(); readiness.Reset(); resetControl();
    win.reset(); statsAt = 0;
    cumGenMs = cumFsrMs = 0.0;
    cumGenCount = cumFsrCount = cumRealFrames = cumGeneratedFrames = 0;
    snapPresCount = snapPresCallNs = snapLockCount = snapLockNs = 0;
    ringPos = ringCount = 0;
    cumHist.clear();
    sessionStartNs = 0.0;
    thermalCheckAt = 0;
    thermalGuardState = thermalGuardOn ? -1 : 0;
    resetTimingRuntime();
  }
  void resetTimingRuntime() {
    presentTimingBackend = 0;
    timingActive = false; timingAnchorSet = false;
    timingStageLocal = false; timingStage = 0;
    timingDomainId = 0; timingStageMask = 0;
    pSetTimingQueueSize = nullptr; pGetTimingDomains = nullptr; pGetPastTiming = nullptr;
    pGetPastTimingGoogle = nullptr; pGetRefreshCycleGoogle = nullptr;
    pGetCalibTimestamps = nullptr;
    timingOffsetNs = 0; timingOffsetValid = false; timingRawMono = false;
    timingLastCalibNs = timingLastCalibAttemptNs = 0;
    timingCalibCalls = timingCalibErrors = timingCalibOk = 0;
    refreshMeter.Reset();
    timingStartNs = timingLastResultNs = 0;
    timingPolls = timingResults = timingErrors = timingLogCount = timingRawLogs = 0;
    timingLastDeltaNs = 0;
    nextExtPresentId = 1; nextGooglePresentId = 1;
    timingRingPos = 0;
    for (auto& r : timingRing) r = {};
  }
  static const char* timingStageName(uint32_t stage) {
    if (stage & VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT) return "first_pixel_visible";
    if (stage & VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT) return "first_pixel_out";
    if (stage & VK_PRESENT_STAGE_REQUEST_DEQUEUED_BIT_EXT) return "request_dequeued";
    if (stage & VK_PRESENT_STAGE_QUEUE_OPERATIONS_END_BIT_EXT) return "queue_operations_end";
    return "none";
  }
  static const char* timingBackendName(int backend) {
    return backend == 1 ? "ext_present_timing" : (backend == 2 ? "google_display_timing" : "synthetic");
  }
  void rememberTiming(uint64_t id, uint64_t plannedNs, bool real) {
    auto& r = timingRing[timingRingPos];
    r.id = id; r.plannedNs = plannedNs; r.real = real; r.used = true;
    timingRingPos = (timingRingPos + 1) % kTimingRing;
  }
  const TimingRecord* findTiming(uint64_t id) const {
    for (size_t i = 0; i < kTimingRing; ++i) {
      const auto& r = timingRing[(timingRingPos + kTimingRing - 1 - i) % kTimingRing];
      if (!r.used) break;
      if (r.id == id) return &r;
    }
    return nullptr;
  }
  // Maps a present-stage-local timestamp into CLOCK_MONOTONIC through
  // vkGetCalibratedTimestampsEXT + VkSwapchainCalibratedTimestampInfoEXT.
  bool calibrateTimingOffset() {
    if (!timingStageLocal || !pGetCalibTimestamps) return false;
    VkCalibratedTimestampInfoKHR info[2] = {};
    info[0].sType = VK_STRUCTURE_TYPE_CALIBRATED_TIMESTAMP_INFO_KHR;
    info[0].timeDomain = VK_TIME_DOMAIN_CLOCK_MONOTONIC_KHR;
    info[1].sType = VK_STRUCTURE_TYPE_CALIBRATED_TIMESTAMP_INFO_KHR;
    info[1].timeDomain = VK_TIME_DOMAIN_PRESENT_STAGE_LOCAL_EXT;
    VkSwapchainCalibratedTimestampInfoEXT sw{};
    sw.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CALIBRATED_TIMESTAMP_INFO_EXT;
    sw.swapchain = chain;
    sw.presentStage = timingStage;
    sw.timeDomainId = timingDomainId;
    info[1].pNext = &sw;
    uint64_t ts[2] = {};
    uint64_t dev = 0;
    ++timingCalibCalls;
    timingLastCalibAttemptNs = nowNs();
    const VkResult r = pGetCalibTimestamps(device, 2, info, ts, &dev);
    if (r != VK_SUCCESS || !ts[0] || !ts[1]) {
      ++timingCalibErrors;
      if (timingCalibErrors <= 4 || (timingCalibErrors % 120) == 0)
        FGLOG("present timing: calibrate stage-local status=%d mono_ns=%llu stage_ns=%llu errors=%llu",
              int(r), (unsigned long long)ts[0], (unsigned long long)ts[1],
              (unsigned long long)timingCalibErrors);
      timingOffsetValid = false;
      return false;
    }
    timingOffsetNs = int64_t(ts[0]) - int64_t(ts[1]);
    timingOffsetValid = true;
    timingLastCalibNs = ts[0];
    if (!timingCalibOk++) {
      FGLOG("present timing: calibrated stage_local offset_ms=%.3f deviation_ns=%llu mono_ns=%llu stage_ns=%llu",
            double(timingOffsetNs) / 1e6, (unsigned long long)dev,
            (unsigned long long)ts[0], (unsigned long long)ts[1]);
    }
    return true;
  }
  // Request a timing backend from the DXVK presenter selection, verifying the actual swapchain
  // time domains and device entry points before enabling it. Falls back ext -> google -> synthetic.
  bool setupPresentTiming() {
    resetTimingRuntime();
    timingStartNs = nowNs();
    const int req = presentTimingReq;
    if (req == 1) {
      pSetTimingQueueSize = d<PFN_vkSetSwapchainPresentTimingQueueSizeEXT>("vkSetSwapchainPresentTimingQueueSizeEXT");
      pGetTimingDomains = d<PFN_vkGetSwapchainTimeDomainPropertiesEXT>("vkGetSwapchainTimeDomainPropertiesEXT");
      pGetPastTiming = d<PFN_vkGetPastPresentationTimingEXT>("vkGetPastPresentationTimingEXT");
      pGetCalibTimestamps = d<PFN_vkGetCalibratedTimestampsEXT>("vkGetCalibratedTimestampsEXT");
      if (!pGetCalibTimestamps)
        pGetCalibTimestamps = reinterpret_cast<PFN_vkGetCalibratedTimestampsEXT>(
            d<PFN_vkGetCalibratedTimestampsKHR>("vkGetCalibratedTimestampsKHR"));
      if (pSetTimingQueueSize && pGetTimingDomains && pGetPastTiming) {
        constexpr uint32_t kMaxDomains = 16;
        VkTimeDomainKHR domains[kMaxDomains] = {};
        uint64_t ids[kMaxDomains] = {};
        VkSwapchainTimeDomainPropertiesEXT props{VK_STRUCTURE_TYPE_SWAPCHAIN_TIME_DOMAIN_PROPERTIES_EXT};
        props.timeDomainCount = kMaxDomains; props.pTimeDomains = domains; props.pTimeDomainIds = ids;
        uint64_t counter = 0;
        const VkResult dr = pGetTimingDomains(device, chain, &props, &counter);
        if (dr == VK_SUCCESS || dr == VK_INCOMPLETE) {
          const uint32_t n = std::min<uint32_t>(props.timeDomainCount, kMaxDomains);
          bool haveMonotonic = false, haveStageLocal = false;
          uint64_t monoId = 0, stageId = 0;
          char domList[160] = {};
          size_t off = 0;
          for (uint32_t i = 0; i < n; ++i) {
            if (off + 16 < sizeof domList)
              off += size_t(std::snprintf(domList + off, sizeof(domList) - off, "%s%d", i ? "," : "", int(domains[i])));
            if (domains[i] == VK_TIME_DOMAIN_CLOCK_MONOTONIC_KHR && !haveMonotonic) {
              monoId = ids[i]; haveMonotonic = true;
            } else if (domains[i] == VK_TIME_DOMAIN_PRESENT_STAGE_LOCAL_EXT && !haveStageLocal) {
              stageId = ids[i]; haveStageLocal = true;
            }
          }
          uint32_t stageBit = 0;
          if (presentTimingReqStages & uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT))
            stageBit = uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT);
          else if (presentTimingReqStages & uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT))
            stageBit = uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT);
          const bool useStageLocal = !haveMonotonic && haveStageLocal && pGetCalibTimestamps;
          if (stageBit && (haveMonotonic || useStageLocal)) {
            timingDomainId = haveMonotonic ? monoId : stageId;
            timingStageLocal = useStageLocal;
            timingStage = stageBit;
            const VkResult qr = pSetTimingQueueSize(device, chain, kTimingQueueSize);
            if (qr == VK_SUCCESS) {
              timingStageMask = stageBit;
              presentTimingBackend = 1;
              if (timingStageLocal) calibrateTimingOffset();
            } else {
              FGLOG("present timing: vkSetSwapchainPresentTimingQueueSizeEXT(%u) status=%d", kTimingQueueSize, int(qr));
            }
          } else {
            FGLOG("present timing: ext rejected domains=%u [%s] monotonic=%d stage_local=%d calib=%d stage=%s (requested stages=%#x)",
                  n, domList, haveMonotonic ? 1 : 0, haveStageLocal ? 1 : 0,
                  pGetCalibTimestamps ? 1 : 0, timingStageName(stageBit), presentTimingReqStages);
          }
        } else {
          FGLOG("present timing: vkGetSwapchainTimeDomainPropertiesEXT status=%d", int(dr));
        }
      } else {
        FGLOG("present timing: ext entry points missing (queue=%d domains=%d past=%d)",
              pSetTimingQueueSize ? 1 : 0, pGetTimingDomains ? 1 : 0, pGetPastTiming ? 1 : 0);
      }
    }
    if (presentTimingBackend == 0 && (req == 1 || req == 2)) {
      pGetPastTimingGoogle = d<PFN_vkGetPastPresentationTimingGOOGLE>("vkGetPastPresentationTimingGOOGLE");
      pGetRefreshCycleGoogle = d<PFN_vkGetRefreshCycleDurationGOOGLE>("vkGetRefreshCycleDurationGOOGLE");
      if (pGetPastTimingGoogle && pGetRefreshCycleGoogle) {
        presentTimingBackend = 2;
        VkRefreshCycleDurationGOOGLE rc{};
        if (pGetRefreshCycleGoogle(device, chain, &rc) == VK_SUCCESS && rc.refreshDuration) {
          refreshNs = rc.refreshDuration;
          FGLOG("present timing: google refreshDuration_ns=%llu", (unsigned long long)rc.refreshDuration);
        }
      } else {
        FGLOG("present timing: google entry points missing (past=%d refresh=%d)",
              pGetPastTimingGoogle ? 1 : 0, pGetRefreshCycleGoogle ? 1 : 0);
      }
    }
    timingActive = presentTimingBackend != 0;
    FGLOG("present timing: requested=%s active=%s domain=%s id=%llu stage=%s offset_ms=%.3f calib_ok=%d queue=%u",
          timingBackendName(req), timingBackendName(presentTimingBackend),
          presentTimingBackend == 1 ? (timingStageLocal ? "present_stage_local" : "clock_monotonic") :
              (presentTimingBackend == 2 ? "clock_monotonic" : "none"),
          (unsigned long long)timingDomainId, timingStageName(timingStageMask),
          double(timingOffsetNs) / 1e6, timingOffsetValid ? 1 : 0, kTimingQueueSize);
    return true;
  }
  void handlePresentTiming(uint64_t id, uint64_t actualNs, const char* backend,
                           uint32_t stageMask, uint64_t targetNs) {
    if (!actualNs) return;
    const TimingRecord* rec = findTiming(id);
    if (!rec) return;
    uint64_t actualMono = actualNs;
    if (timingStageLocal) {
      if (!timingOffsetValid) {
        const uint64_t now = nowNs();
        const int64_t d = int64_t(now) - int64_t(actualNs);
        // Some drivers (Turnip v27) expose the stage-local domain in CLOCK_MONOTONIC
        // nanoseconds but do not implement VkSwapchainCalibratedTimestampInfoEXT.
        if (d > -100000000ll && d < 1000000000ll) {
          timingOffsetNs = 0;
          timingOffsetValid = true;
          timingRawMono = true;
          FGLOG("present timing: stage_local raw clock matches CLOCK_MONOTONIC (raw_ns=%llu now_ns=%llu delta_ms=%.2f); using direct timestamps",
                (unsigned long long)actualNs, (unsigned long long)now, double(d) / 1e6);
        } else {
          if (timingRawLogs < 8) {
            ++timingRawLogs;
            FGLOG("present timing: raw stage_local id=%llu stage=%s raw_ns=%llu now_ns=%llu delta_ms=%.2f target_ns=%llu",
                  (unsigned long long)id, timingStageName(stageMask), (unsigned long long)actualNs,
                  (unsigned long long)now, double(d) / 1e6,
                  (unsigned long long)targetNs);
          }
          return;
        }
      }
      const int64_t mono = int64_t(actualNs) + timingOffsetNs;
      if (mono <= 0) return;
      actualMono = uint64_t(mono);
    }
    const uint64_t planned = rec->plannedNs;
    const bool real = rec->real;
    ++timingResults;
    timingLastResultNs = nowNs();
    timingLastDeltaNs = int64_t(actualMono) - int64_t(planned);
    refreshMeter.ObserveScanout(actualMono);
    const uint64_t eff = refreshMeter.EffectiveNs(refreshNs);
    pacer.ObserveVsync(eff ? eff : refreshNs, actualMono);
    if (real) pacer.ObserveRealShown(planned, actualMono);
    if (timingLogCount < 8 || (timingResults % 1200) == 0) {
      ++timingLogCount;
      FGLOG("present timing: backend=%s id=%llu %s stage=%s target_ns=%llu actual_ns=%llu raw_ns=%llu delta_ms=%.2f",
            backend, (unsigned long long)id, real ? "real" : "generated",
            timingStageName(stageMask), (unsigned long long)targetNs,
            (unsigned long long)actualMono, (unsigned long long)actualNs,
            double(timingLastDeltaNs) / 1e6);
    }
  }
  void pollPresentTimingExt() {
    if (!pGetPastTiming) return;
    if (timingStageLocal && !timingRawMono) {
      const uint64_t now = nowNs();
      const bool due = !timingOffsetValid
          ? (!timingLastCalibAttemptNs || now > timingLastCalibAttemptNs + 500000000ull)
          : (now > timingLastCalibNs + 1000000000ull);
      if (due) calibrateTimingOffset();
    }
    VkPastPresentationTimingInfoEXT info{VK_STRUCTURE_TYPE_PAST_PRESENTATION_TIMING_INFO_EXT};
    info.flags = 0;
    info.swapchain = chain;
    constexpr uint32_t kMaxRecs = 8, kMaxStages = 4;
    VkPresentStageTimeEXT stageBuf[kMaxRecs][kMaxStages] = {};
    VkPastPresentationTimingEXT recs[kMaxRecs] = {};
    for (uint32_t i = 0; i < kMaxRecs; ++i) {
      recs[i].sType = VK_STRUCTURE_TYPE_PAST_PRESENTATION_TIMING_EXT;
      recs[i].presentStageCount = kMaxStages;
      recs[i].pPresentStages = stageBuf[i];
    }
    VkPastPresentationTimingPropertiesEXT props{VK_STRUCTURE_TYPE_PAST_PRESENTATION_TIMING_PROPERTIES_EXT};
    props.presentationTimingCount = kMaxRecs;
    props.pPresentationTimings = recs;
    const VkResult r = pGetPastTiming(device, &info, &props);
    ++timingPolls;
    if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
      ++timingErrors;
      if (timingErrors <= 4 || (timingErrors % 120) == 0)
        FGLOG("present timing: vkGetPastPresentationTimingEXT status=%d errors=%llu",
              int(r), (unsigned long long)timingErrors);
      return;
    }
    const uint32_t n = std::min<uint32_t>(props.presentationTimingCount, kMaxRecs);
    for (uint32_t i = 0; i < n; ++i) {
      const auto& rec = recs[i];
      if (!rec.reportComplete) continue;
      uint64_t visible = 0, out = 0, any = 0;
      uint32_t anyStage = 0;
      const uint32_t sc = std::min<uint32_t>(rec.presentStageCount, kMaxStages);
      for (uint32_t k = 0; k < sc; ++k) {
        const auto& st = stageBuf[i][k];
        if (!st.time) continue;
        if (st.stage & VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT) visible = st.time;
        else if (st.stage & VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT) out = st.time;
        if (!any) { any = st.time; anyStage = st.stage; }
      }
      const uint64_t actual = visible ? visible : (out ? out : any);
      if (!actual) continue;
      const uint32_t usedStage = visible ? uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT) :
          (out ? uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT) : anyStage);
      handlePresentTiming(rec.presentId, actual, "ext", usedStage, rec.targetTime);
    }
  }
  void pollPresentTimingGoogle() {
    if (!pGetPastTimingGoogle) return;
    constexpr uint32_t kMaxRecs = 32;
    uint32_t count = 0;
    VkResult r = pGetPastTimingGoogle(device, chain, &count, nullptr);
    ++timingPolls;
    if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
      ++timingErrors;
      if (timingErrors <= 4 || (timingErrors % 120) == 0)
        FGLOG("present timing: vkGetPastPresentationTimingGOOGLE status=%d errors=%llu",
              int(r), (unsigned long long)timingErrors);
      return;
    }
    if (!count) return;
    uint32_t got = std::min(count, kMaxRecs);
    VkPastPresentationTimingGOOGLE recs[kMaxRecs] = {};
    r = pGetPastTimingGoogle(device, chain, &got, recs);
    if (r != VK_SUCCESS && r != VK_INCOMPLETE) {
      ++timingErrors;
      if (timingErrors <= 4 || (timingErrors % 120) == 0)
        FGLOG("present timing: vkGetPastPresentationTimingGOOGLE fetch status=%d errors=%llu",
              int(r), (unsigned long long)timingErrors);
      return;
    }
    got = std::min<uint32_t>(got, kMaxRecs);
    for (uint32_t i = 0; i < got; ++i) {
      if (recs[i].actualPresentTime)
        handlePresentTiming(recs[i].presentID, recs[i].actualPresentTime, "google",
                            uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT),
                            recs[i].desiredPresentTime);
    }
  }
  void pollPresentTiming(uint64_t now) {
    if (!timingActive) return;
    if (presentTimingBackend == 1) pollPresentTimingExt();
    else if (presentTimingBackend == 2) pollPresentTimingGoogle();
    if (timingActive) {
      const uint64_t ref = timingResults ? timingLastResultNs : timingStartNs;
      const uint64_t limit = timingResults ? 2500000000ull : 4000000000ull;
      if (now > ref && now - ref > limit) {
        FGLOG("present timing: no feedback for %.1f s (%s results=%llu errors=%llu) -> fallback to synthetic anchor",
              double(now - ref) / 1e9, timingBackendName(presentTimingBackend),
              (unsigned long long)timingResults, (unsigned long long)timingErrors);
        timingActive = false;
        presentTimingBackend = 0;
      }
    }
  }
  bool hasFormat(VkFormat f, VkFormatFeatureFlags flags) {
    VkFormatProperties props{}; I(GetPhysicalDeviceFormatProperties)(physical, f, &props);
    return (props.optimalTilingFeatures & flags) == flags;
  }
  bool setupTimestamps() {
    timestamps = false;
    if (!F(CreateQueryPool) || !F(CmdResetQueryPool) || !F(CmdWriteTimestamp) || !F(GetQueryPoolResults)) return false;
    auto getProps = i<PFN_vkGetPhysicalDeviceProperties>("vkGetPhysicalDeviceProperties");
    auto getFamilies = i<PFN_vkGetPhysicalDeviceQueueFamilyProperties>("vkGetPhysicalDeviceQueueFamilyProperties");
    if (!getProps || !getFamilies) return false;
    VkPhysicalDeviceProperties props{};
    getProps(physical, &props);
    uint32_t count = 1;
    std::vector<VkQueueFamilyProperties> fam(1);
    getFamilies(physical, &count, fam.data());
    if (count > family) {
      fam.resize(count);
      getFamilies(physical, &count, fam.data());
    }
    if (family >= count || !fam[family].timestampValidBits || props.limits.timestampPeriod <= 0.0f) return false;
    VkQueryPoolCreateInfo qi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
    qi.queryType = VK_QUERY_TYPE_TIMESTAMP;
    qi.queryCount = slots * kQueryStride;
    if (F(CreateQueryPool)(device, &qi, nullptr, &queryPool) != VK_SUCCESS) { queryPool = {}; return false; }
    timestampMs = double(props.limits.timestampPeriod) * 1e-6;
    timestamps = true;
    return true;
  }
  bool init() {
    constexpr auto packed = VK_FORMAT_A2B10G10R10_UNORM_PACK32;
    if (!supported || !chain || images.size() < 3 || extent.width < 64 || extent.height < 64 ||
        !hasFormat(format, VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT) ||
        !hasFormat(packed, VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                           VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
                           VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT) ||
        !hasFormat(VK_FORMAT_R8_UNORM, VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT)) {
      FGLOG("fallback: unsupported device, swapchain or formats"); return false;
    }
    RaccoonViewportRect wantRect = raccoon_centered_aspect_rect(
        extent.width, extent.height, sourceExtent.width, sourceExtent.height,
        preTransform, currentTransform);
    const bool realUpscale = wantRect.width && wantRect.height &&
        (wantRect.width > sourceExtent.width || wantRect.height > sourceExtent.height);
    const bool wantFsr = RaccoonFSR::Requested() && sourceExtent.width && sourceExtent.height &&
        sourceExtent.width <= extent.width && sourceExtent.height <= extent.height &&
        realUpscale;
    if (!wantFsr) wantRect = { 0, 0, extent.width, extent.height };
    workExtent = wantFsr ? sourceExtent : extent;
    slots = ContextCount();
    mode = readMode();
    {
      const char* tg = std::getenv("RE2_ZEROFG_THERMAL_GUARD");
      thermalGuardOn = tg && *tg && std::atoi(tg) != 0;
      const char* ts = std::getenv("RE2_ZEROFG_THERMAL_STATUS");
      thermalStatusSoft = (ts && *ts) ? std::atoi(ts) : 2;
      const char* sf = std::getenv("RE2_ZEROFG_THERMAL_SOFT");
      thermalSoft = (sf && *sf) ? float(std::atof(sf)) : 0.85f;
      const char* hd = std::getenv("RE2_ZEROFG_THERMAL_HARD");
      thermalHard = (hd && *hd) ? float(std::atof(hd)) : 0.98f;
      if (thermalSoft > thermalHard) thermalSoft = thermalHard;
      thermalCheckAt = 0;
      thermalGuardState = thermalGuardOn ? -1 : 0;
      std::snprintf(thermalReason, sizeof thermalReason, "%s", thermalGuardOn ? "pending" : "disabled");
      FGLOG("thermal guard: %s (status_threshold=%d soft=%.2f hard=%.2f)",
            thermalGuardOn ? "enabled" : "disabled", thermalStatusSoft, thermalSoft, thermalHard);
    }
    resetControl();
    win.reset();
    ringPos = ringCount = 0;
    cumHist.clear();
    sessionStartNs = 0.0;
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.queueFamilyIndex = family; pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    if (F(CreateCommandPool)(device, &pi, nullptr, &pool) != VK_SUCCESS) return false;
    VkCommandBufferAllocateInfo ci{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ci.commandPool = pool; ci.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; ci.commandBufferCount = 1;
    VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (auto& f : frames) {
      if (F(AllocateCommandBuffers)(device, &ci, &f.cmd) != VK_SUCCESS ||
          F(CreateFence)(device, &fi, nullptr, &f.fence) != VK_SUCCESS ||
          F(CreateSemaphore)(device, &si, nullptr, &f.acquired) != VK_SUCCESS ||
          (presentFences && F(CreateFence)(device, &fi, nullptr, &f.presentDone) != VK_SUCCESS)) return false;
    }
    signals.resize(images.size());
    for (auto& s : signals) if (F(CreateSemaphore)(device, &si, nullptr, &s) != VK_SUCCESS) return false;
    auto usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    for (auto& p : real) if (!make(p, usage)) return false;
    for (auto& f : frames) if (!make(f.output, usage | VK_IMAGE_USAGE_STORAGE_BIT)) return false;
    setupTimestamps();
    setupPresentTiming();
    zerofg::CreateInfo info;
    info.vulkan = {instance, physical, device, loader, nullptr};
    info.mode = zerofg::Mode::kReallyZero;
    info.backend = zerofg::Backend::kCompat;
    info.frame_context_count = slots;
    info.capabilities.effective_api_version = VK_API_VERSION_1_3;
    info.capabilities.synchronization2_enabled = true;
    info.capabilities.shader_storage_image_extended_formats_enabled = true;
    zerofg::Status status{};
    engine = zerofg::Interpolator::Create(info, &status);
    FGLOG("Create status=%d", int(status));
    if (!engine) return false;
    status = engine->Resize(workExtent.width, workExtent.height, packed, packed);
    FGLOG("Resize %ux%u status=%d format=%d extent=%ux%u source=%ux%u fsrWork=%d",
          workExtent.width, workExtent.height, int(status), int(format),
          extent.width, extent.height, sourceExtent.width, sourceExtent.height, wantFsr ? 1 : 0);
    if (status != zerofg::Status::kSuccess) return false;
    zerofg::inline_host::PresentThreadConfig cfg;
    cfg.device = device; cfg.wait_for_fences = F(WaitForFences); cfg.queue_present = F(QueuePresentKHR);
    cfg.host_lock = hostLock; cfg.queue_mutex = &workerQueue; // FIFO already spaces consecutive outputs by a refresh. Sleeping here
    // also stalls the next pair at Drain when x2 fills the panel.
    const char* cap = std::getenv("W64_FPS_CAP");
    const int fps = cap ? std::atoi(cap) : 60;
    cfg.pace_without_timing = !hostLock || fps <= 0 ||
        2ull * fps * refreshNs < 999000000ull;
    cfg.display_timing = presentTimingBackend == 2;
    cfg.on_completed = [this](const auto& job, uint64_t done) { frames[job.slot].completed = done; };
    cfg.on_presented = [this](const auto& job, uint32_t n, VkResult r, uint64_t lockWait, uint64_t presentNs) {
      if (n < 2) frames[job.slot].results[n] = r;
      presCallNs.fetch_add(presentNs, std::memory_order_relaxed);
      presLockNs.fetch_add(lockWait, std::memory_order_relaxed);
      presCount.fetch_add(1, std::memory_order_relaxed);
      presLockCount.fetch_add(1, std::memory_order_relaxed);
    };
    if (!presenter.Start(cfg)) return false;
    pacer.SetMultiplier(2);
    if (wantFsr) {
      const uint32_t w = wantRect.width, h = wantRect.height;
      fsrDst = { { wantRect.x, wantRect.y }, { w, h } };
      fsr.reset(new RaccoonFSR());
      if (!fsr->Init(instance, physical, device, loader, "ZeroFG") ||
          !make(fsrOut, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT |
                         VK_IMAGE_USAGE_TRANSFER_SRC_BIT, { w, h }, VK_FORMAT_R8G8B8A8_UNORM)) {
        fsr.reset();
        destroy(fsrOut);
        FGLOG("FSR fallback: upscaler unavailable for work %ux%u -> %ux%u; refusing raw-stage "
              "(normal blitter/FSR path keeps the full frame)",
              sourceExtent.width, sourceExtent.height, extent.width, extent.height);
        return false;
      }
      fsrPath = true;
      FGLOG("FSR %s ready: work %ux%u source %ux%u dst %ux%u at %d,%d sharpness=%.2f",
            fsr->GetConfig().mode == 2 ? "EASU+RCAS" : "EASU",
            workExtent.width, workExtent.height,
            sourceExtent.width, sourceExtent.height, w, h,
            fsrDst.offset.x, fsrDst.offset.y, fsr->GetConfig().rcasStops);
    }
    statsAt = nowNs();
    FGLOG("ZeroFG x2 ready; contexts=%u mode=%s adaptive=%d sync2=1 extended=1 packed=1 R8=1 fsr=%d timestamps=%d work=%ux%u extent=%ux%u source=%ux%u",
          slots, mode == ControlMode::Priority ? "priority" : "adaptive",
          mode == ControlMode::Priority ? 0 : 1, fsrPath ? 1 : 0, timestamps ? 1 : 0,
          workExtent.width, workExtent.height, extent.width, extent.height,
          sourceExtent.width, sourceExtent.height);
    return true;
  }
  static VkAccessFlags access(VkImageLayout layout) {
    switch (layout) {
      case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL: return VK_ACCESS_TRANSFER_READ_BIT;
      case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL: return VK_ACCESS_TRANSFER_WRITE_BIT;
      case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL: return VK_ACCESS_SHADER_READ_BIT;
      case VK_IMAGE_LAYOUT_GENERAL: return VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
      default: return 0;  // UNDEFINED and PRESENT_SRC_KHR
    }
  }
  void barrier(VkImage image, VkImageLayout from, VkImageLayout to) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = access(from);
    b.dstAccessMask = access(to);
    b.oldLayout = from; b.newLayout = to; b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = image; b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    F(CmdPipelineBarrier)(frames[slot].cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        0, 0, nullptr, 0, nullptr, 1, &b);
  }
  void blit(VkImage src, VkImage dst) {
    VkImageBlit r{}; r.srcSubresource = r.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    r.srcOffsets[1] = r.dstOffsets[1] = {int32_t(extent.width), int32_t(extent.height), 1};
    F(CmdBlitImage)(frames[slot].cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &r, VK_FILTER_NEAREST);
  }
  // Copy a region (srcExtent at 0,0) of a swapchain-sized image into a source-sized image.
  void blitRegion(VkImage src, VkExtent2D srcExt, VkImage dst, VkExtent2D dstExt) {
    VkImageBlit r{}; r.srcSubresource = r.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    r.srcOffsets[0] = {0, 0, 0};
    r.srcOffsets[1] = {int32_t(srcExt.width), int32_t(srcExt.height), 1};
    r.dstOffsets[0] = {0, 0, 0};
    r.dstOffsets[1] = {int32_t(dstExt.width), int32_t(dstExt.height), 1};
    F(CmdBlitImage)(frames[slot].cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &r, VK_FILTER_NEAREST);
  }
  void upscaleInto(VkImage srcImage, VkImageView srcView, VkImageLayout srcLayout,
                   VkImage dstImage, VkImageLayout dstOld, bool genStage = false) {
    auto& cmd = frames[slot].cmd;
    const uint32_t qbase = slot * kQueryStride;
    barrier(dstImage, dstOld, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    const bool fullCover = fsrDst.offset.x == 0 && fsrDst.offset.y == 0 &&
        fsrDst.extent.width == extent.width && fsrDst.extent.height == extent.height;
    if (!fullCover) {
      VkClearColorValue clear{};
      VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
      F(CmdClearColorImage)(cmd, dstImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear, 1, &range);
    }
    const bool tryFsr = fsr && fsr->Ready();
    const int tsBefore = genStage ? 5 : 1;
    const int tsAfter = tsBefore + 1;
    const bool tsOk = tryFsr && timestamps;
    if (tsOk)
      F(CmdWriteTimestamp)(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, queryPool, qbase + tsBefore);
    const bool fsrOk = tryFsr &&
      fsr->Process(cmd, srcImage, srcView, VK_FORMAT_A2B10G10R10_UNORM_PACK32,
        workExtent, sourceExtent, srcLayout, fsrOut.image, fsrOut.view, fsrDst.extent);
    if (tsOk) {
      F(CmdWriteTimestamp)(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, queryPool, qbase + tsAfter);
      if (fsrOk) frames[slot].queryMask |= uint8_t((1u << tsBefore) | (1u << tsAfter));
    }
    VkImage srcForBlit = srcImage;
    VkImageLayout srcForBlitLayout = srcLayout;
    if (fsrOk) {
      barrier(fsrOut.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      srcForBlit = fsrOut.image; srcForBlitLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    } else {
      if (srcLayout != VK_IMAGE_LAYOUT_GENERAL) {
        barrier(srcImage, srcLayout, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        srcForBlitLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
      } else srcForBlitLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
    VkImageBlit r{};
    r.srcSubresource = r.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    if (fsrOk) {
      r.srcOffsets[0] = {0, 0, 0};
      r.srcOffsets[1] = {int32_t(fsrDst.extent.width), int32_t(fsrDst.extent.height), 1};
    } else {
      r.srcOffsets[0] = {0, 0, 0};
      r.srcOffsets[1] = {int32_t(sourceExtent.width), int32_t(sourceExtent.height), 1};
    }
    r.dstOffsets[0] = {fsrDst.offset.x, fsrDst.offset.y, 0};
    r.dstOffsets[1] = {fsrDst.offset.x + int32_t(fsrDst.extent.width),
                       fsrDst.offset.y + int32_t(fsrDst.extent.height), 1};
    F(CmdBlitImage)(cmd, srcForBlit, srcForBlitLayout, dstImage,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &r,
        fsrOk || srcForBlitLayout != VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
          ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    if (fsrOk)
      barrier(fsrOut.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
    else if (srcLayout != VK_IMAGE_LAYOUT_GENERAL)
      barrier(srcImage, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, srcLayout);
    barrier(dstImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
  }
  zerofg::Image wrap(const Picture& p, VkImageLayout layout, uint64_t seq) {
    zerofg::Image i;
    i.image = p.image; i.view = p.view; i.layout = layout;
    i.format = VK_FORMAT_A2B10G10R10_UNORM_PACK32;
    i.width = workExtent.width ? workExtent.width : extent.width;
    i.height = workExtent.height ? workExtent.height : extent.height;
    i.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    if (p.image == frames[slot].output.image) i.usage |= VK_IMAGE_USAGE_STORAGE_BIT;
    i.sequence = seq; return i;
  }

  uint64_t generationCostEstimateNs() const {
    if (baseDelaySamples && genDelaySamples && genDelayNs > baseDelayNs)
      return std::min<uint64_t>(genDelayNs - baseDelayNs, 20000000ull);
    return 0;
  }
  uint64_t deadlineReserveNs() const {
    return 2500000ull + generationCostEstimateNs(); // latch slack + expected generation/copy cost
  }
  void updateThermalGuard(uint64_t now) {
    if (!thermalGuardOn) {
      thermalGuardState = 0;
      std::snprintf(thermalReason, sizeof thermalReason, "disabled");
      return;
    }
    if (thermalCheckAt && now - thermalCheckAt < 1000000000ull) return;
    thermalCheckAt = now;
    const int st = hp_thermal_status();
    const float hr = hp_thermal_headroom();
    char hrb[24];
    hp_fmt_opt(hrb, sizeof hrb, hr, "%.2f", "na");
    int state = 0;
    if (st >= 3 || (std::isfinite(hr) && hr >= thermalHard)) state = 2;
    else if (st >= thermalStatusSoft || (std::isfinite(hr) && hr >= thermalSoft)) state = 1;
    if (state == 2)
      std::snprintf(thermalReason, sizeof thermalReason,
                    "stop: thermal_status=%d headroom=%s (status_threshold=%d soft=%.2f hard=%.2f)",
                    st, hrb, thermalStatusSoft, thermalSoft, thermalHard);
    else if (state == 1)
      std::snprintf(thermalReason, sizeof thermalReason,
                    "reduce: thermal_status=%d headroom=%s (status_threshold=%d soft=%.2f hard=%.2f)",
                    st, hrb, thermalStatusSoft, thermalSoft, thermalHard);
    else
      std::snprintf(thermalReason, sizeof thermalReason, "ok: thermal_status=%d headroom=%s", st, hrb);
    if (state != thermalGuardState) {
      static const char* const names[3] = { "normal", "reduce", "stop" };
      const char* prev = (thermalGuardState >= 0 && thermalGuardState <= 2) ? names[thermalGuardState] : "init";
      FGLOG("thermal guard: %s -> %s | %s", prev, names[state], thermalReason);
      thermalGuardState = state;
    }
  }
  void updateControl() {
    const uint64_t period = refreshNs ? refreshNs : 8333333ull;
    const uint64_t budget = std::max<uint64_t>(2 * period, cadence ? cadence : 2 * period);
    const uint64_t band = std::max<uint64_t>(period / 8, 1000000ull);
    const uint64_t base = baseDelaySamples ? baseDelayNs : genDelayNs;
    const uint64_t predicted = base ? base + generationCostEstimateNs() : 0;
    if (!predicted) return;
    const bool high = predicted > budget + band ||
        (genDelaySamples && genDelayNs > budget + band);
    const bool low = baseDelaySamples && base <= budget - band && predicted <= budget - band;
    if (!pressured) { if (high) pressured = true; }
    else if (low) pressured = false;
    if (mode == ControlMode::Priority) {
      allowance = 1.0;
      if (predicted > kEmergencyNs) emergency = true;
      else if (predicted < kEmergencyClearNs) emergency = false;
      overloadLevel = emergency ? 8u : 0u;
    } else {
      if (pressured) {
        if (high) allowance = std::max(kMinAllowance, allowance - 0.125);
      } else if (!high) {
        allowance = std::min(1.0, allowance + 0.25); // fast recovery after a brief spike
      }
      overloadLevel = allowance >= 0.999 ? 0u :
          std::min(8u, 1u + unsigned(std::lround((1.0 - allowance) * 7.0)));
      emergency = false;
    }
  }
  bool controlAllow() {
    if (mode == ControlMode::Priority) return !emergency && thermalGuardState < 2;
    double a = allowance;
    if (thermalGuardState == 1) a *= 0.5;   // optional predictive guard: halve generation rate
    tokens += a;
    if (tokens >= 1.0) { tokens -= 1.0; return true; }
    if (tokens > 2.0) tokens = 2.0;
    return false;
  }
  unsigned pendingFrames() const {
    unsigned n = 0;
    for (const auto& f : frames) if (f.pending) ++n;
    return n;
  }

  VkResult finishFrame(unsigned idx, Frame& f) {
    f.pending = false;
    const bool acquired = f.paired;
    const auto issue = f.issue;
    if (f.completed) {
      readiness.ObserveCompleted(issue, f.completed);
      if (f.completed > issue) {
        const uint64_t period = refreshNs ? refreshNs : 8333333ull;
        const uint64_t budget = std::max<uint64_t>(2 * period, cadence ? cadence : 2 * period);
        // Ignore isolated stalls (shader compilation, loading) in the smooth control loop.
        const uint64_t outlier = std::max<uint64_t>(60000000ull, 4 * budget);
        const uint64_t delay = f.completed - issue;
        if (delay <= outlier) {
          if (acquired) {
            genDelayNs = genDelaySamples ? (genDelayNs * 3 + delay) / 4 : delay;
            if (genDelaySamples < 1000000) ++genDelaySamples;
          } else {
            baseDelayNs = baseDelaySamples ? (baseDelayNs * 3 + delay) / 4 : delay;
            if (baseDelaySamples < 1000000) ++baseDelaySamples;
          }
          updateControl();
        }
      }
    }
    if (timestamps && queryPool && f.queryMask) {
      uint64_t q[kQueryStride] = {};
      F(GetQueryPoolResults)(device, queryPool, idx * kQueryStride, kQueryStride,
          sizeof(q), q, sizeof(uint64_t), VK_QUERY_RESULT_64_BIT);
      // q[3] -> q[4]: Interpolate (ZeroFG optical-flow generation)
      const uint8_t genBits = uint8_t((1u << 3) | (1u << 4));
      if ((f.queryMask & genBits) == genBits && q[4] > q[3]) {
        const double d = double(q[4] - q[3]) * timestampMs;
        win.genMsSum += d; ++win.genMsCount;
        cumGenMs += d; ++cumGenCount;
      }
      // q[1] -> q[2]: real-frame FSR; q[5] -> q[6]: generated-frame FSR
      for (int k = 0; k < 2; ++k) {
        const int a = k == 0 ? 1 : 5;
        const uint8_t bits = uint8_t((1u << a) | (1u << (a + 1)));
        if ((f.queryMask & bits) == bits && q[a + 1] > q[a]) {
          const double d = double(q[a + 1] - q[a]) * timestampMs;
          win.fsrMsSum += d; ++win.fsrMsCount;
          cumFsrMs += d; ++cumFsrCount;
        }
      }
    }
    if (acquired && (f.results[0] == VK_SUCCESS || f.results[0] == VK_SUBOPTIMAL_KHR)) {
      ++win.generated;
      ++cumGeneratedFrames;
      g_generatedPresented.fetch_add(1, std::memory_order_relaxed);
    }
    if (acquired && f.results[0] != VK_SUCCESS && f.results[0] != VK_SUBOPTIMAL_KHR) ++win.presentErrors;
    if (acquired && f.results[0] < 0) FGLOG("generated present failed: %d", int(f.results[0]));
    if (acquired && presentFences)
      f.presentPending = f.results[0] != VK_ERROR_OUT_OF_HOST_MEMORY &&
          f.results[0] != VK_ERROR_OUT_OF_DEVICE_MEMORY && f.results[0] != VK_ERROR_DEVICE_LOST;
    const auto realResult = f.results[acquired ? 1 : 0];
    if (realResult < 0) ++win.presentErrors;

    const uint64_t now = nowNs();
    if (!statsAt) statsAt = now;
    if (now - statsAt >= 1000000000ull) {
      const double sec = double(now - statsAt) / 1e9;
      auto& w = win;
      const double realFps = double(w.real) / sec;
      const double genFps = double(w.generated) / sec;
      const double ratio = w.real ? double(w.generated) / double(w.real) : 0.0;
      const double genMs = w.genMsCount ? w.genMsSum / double(w.genMsCount) : 0.0;
      const double fsrMs = w.fsrMsCount ? w.fsrMsSum / double(w.fsrMsCount) : 0.0;
      const double genPerRealMs = w.real ? w.genMsSum / double(w.real) : 0.0;
      const double fsrPerRealMs = w.real ? w.fsrMsSum / double(w.real) : 0.0;
      const double acqMs = w.acquireCount ? w.acquireMsSum / double(w.acquireCount) : 0.0;
      const uint64_t pc = presCount.load(std::memory_order_relaxed);
      const uint64_t ps = presCallNs.load(std::memory_order_relaxed);
      const uint64_t lc = presLockCount.load(std::memory_order_relaxed);
      const uint64_t ls = presLockNs.load(std::memory_order_relaxed);
      const double presMs = pc > snapPresCount ?
          double(ps - snapPresCallNs) / double(pc - snapPresCount) / 1e6 : 0.0;
      const double lockMs = lc > snapLockCount ?
          double(ls - snapLockNs) / double(lc - snapLockCount) / 1e6 : 0.0;
      snapPresCount = pc; snapPresCallNs = ps; snapLockCount = lc; snapLockNs = ls;
      const double refreshHz = refreshNs ? 1e9 / double(refreshNs) : 0.0;
      const double cumGenAvg = cumGenCount ? cumGenMs / double(cumGenCount) : 0.0;
      const double cumFsrAvg = cumFsrCount ? cumFsrMs / double(cumFsrCount) : 0.0;
      const double cumFsrPerFrame = cumRealFrames ? cumFsrMs / double(cumRealFrames) : 0.0;
      const double cumGenPerFrame = cumRealFrames ? cumGenMs / double(cumRealFrames) : 0.0;
      FrameHist recent;
      for (size_t i = 0; i < ringCount; ++i) recent.add(ringMs[i]);
      char hr[24], bt[24];
      hp_fmt_opt(hr, sizeof hr, hp_thermal_headroom(), "%.2f", "na");
      hp_fmt_opt(bt, sizeof bt, hp_battery_temp_c(), "%.1f", "na");
      const char* tstate = !thermalGuardOn ? "disabled" :
          (thermalGuardState == 1 ? "reduce" : (thermalGuardState >= 2 ? "stop" : "normal"));
      FGLOG("stats real_fps=%.1f generated_fps=%.1f total_fps=%.1f generation_ratio=%.2f "
            "attempts=%llu skip_overload=%llu skip_acquire=%llu skip_plan=%llu skip_history=%llu "
            "skip_deadline=%llu skip_thermal=%llu interpolation_errors=%llu present_errors=%llu "
            "gpu_generation_ms=%.2f gpu_fsr_ms=%.2f gpu_generation_total_ms=%.2f gpu_fsr_total_ms=%.2f "
            "gpu_generation_per_frame_ms=%.2f gpu_fsr_per_frame_ms=%.2f "
            "gpu_generation_pass_ms=%.2f gpu_fsr_pass_ms=%.2f "
            "gpu_generation_per_real_frame_ms=%.2f gpu_fsr_per_real_frame_ms=%.2f "
            "gpu_gen_frames=%llu gpu_fsr_frames=%llu "
            "total_real_frames=%llu total_generated_frames=%llu "
            "acquire_wait_ms=%.2f queue_wait_ms=%.2f "
            "present_wait_ms=%.2f completion_ms=%.2f overload_level=%u refresh_rate=%.0f "
            "frames_in_flight=%u thermal_status=%d gpu_timestamps=%d "
            "frame_p50_ms=%.1f frame_p95_ms=%.1f frame_p99_ms=%.1f frame_1pct_low_fps=%.1f "
            "frame_max_ms=%.1f frame_samples=%zu headroom=%s battery_temp_c=%s",
            realFps, genFps, realFps + genFps, ratio,
            (unsigned long long)w.attempts, (unsigned long long)w.skipOverload,
            (unsigned long long)w.skipAcquire, (unsigned long long)w.skipPlan,
            (unsigned long long)w.skipHistory, (unsigned long long)w.skipDeadline,
            (unsigned long long)w.skipThermal,
            (unsigned long long)w.interpolationErrors, (unsigned long long)w.presentErrors,
            genMs, fsrMs, cumGenMs, cumFsrMs, cumGenPerFrame, cumFsrPerFrame,
            genMs, fsrMs, genPerRealMs, fsrPerRealMs,
            (unsigned long long)cumGenCount, (unsigned long long)cumFsrCount,
            (unsigned long long)cumRealFrames, (unsigned long long)cumGeneratedFrames,
            acqMs, lockMs, presMs, double(readiness.CompletionNs()) / 1e6,
            overloadLevel, refreshHz, unsigned(presenter.Pending()), hp_thermal_status(),
            timestamps ? 1 : 0,
            recent.percentile(0.50), recent.percentile(0.95), recent.percentile(0.99),
            recent.low1Fps(), recent.maxMs, recent.n, hr, bt);
      FGLOG("stats-detail mode=%s contexts=%u cadence_ms=%.2f base_ms=%.2f gen_delay_ms=%.2f "
            "allowance=%.2f pressured=%d emergency=%d plan_latency_ms=%.2f plan_phase=%.3f "
            "plan_held=%d plan_skipped=%u images=%u deadline_slack_ms=%.2f "
            "plan_count_skips=%llu plan_phase_skips=%llu "
            "present_timing=%s timing_active=%d timing_domain=%llu timing_stages=%#x "
            "timing_stage_local=%d timing_raw_mono=%d timing_calib_errors=%llu timing_offset_ms=%.3f "
            "timing_polls=%llu timing_results=%llu timing_errors=%llu timing_last_delta_ms=%.2f "
            "thermal_guard=%d thermal_state=%s thermal_reason=\"%s\"",
            mode == ControlMode::Priority ? "priority" : "adaptive", slots,
            double(cadence) / 1e6, double(baseDelayNs) / 1e6, double(genDelayNs) / 1e6,
            allowance, pressured ? 1 : 0, emergency ? 1 : 0, double(lastPlanLatency) / 1e6,
            double(lastPlanPhase), lastPlanHeld ? 1 : 0, lastPlanSkipped,
            unsigned(images.size()), double(lastDeadlineSlack) / 1e6,
            (unsigned long long)w.planCountSkips, (unsigned long long)w.planPhaseSkips,
            timingBackendName(presentTimingBackend), timingActive ? 1 : 0,
            (unsigned long long)timingDomainId, timingStageMask,
            timingStageLocal ? 1 : 0, timingRawMono ? 1 : 0,
            (unsigned long long)timingCalibErrors,
            double(timingOffsetNs) / 1e6,
            (unsigned long long)timingPolls, (unsigned long long)timingResults,
            (unsigned long long)timingErrors, double(timingLastDeltaNs) / 1e6,
            thermalGuardOn ? 1 : 0, tstate, thermalReason);
      w.reset();
      statsAt = now;
    }
    return realResult;
  }

  void formatFinalStats(char* out, size_t cap) {
    const uint64_t now = nowNs();
    const double durS = sessionStartNs > 0.0 ? (double(now) - sessionStartNs) / 1e9 : 0.0;
    const double realFps = durS > 0.0 ? double(cumRealFrames) / durS : 0.0;
    const double genFps = durS > 0.0 ? double(cumGeneratedFrames) / durS : 0.0;
    const double ratio = cumRealFrames ? double(cumGeneratedFrames) / double(cumRealFrames) : 0.0;
    const double genAvg = cumGenCount ? cumGenMs / double(cumGenCount) : 0.0;
    const double fsrAvg = cumFsrCount ? cumFsrMs / double(cumFsrCount) : 0.0;
    const double genPerReal = cumRealFrames ? cumGenMs / double(cumRealFrames) : 0.0;
    const double fsrPerReal = cumRealFrames ? cumFsrMs / double(cumRealFrames) : 0.0;
    char hr[24], bt[24];
    hp_fmt_opt(hr, sizeof hr, hp_thermal_headroom(), "%.2f", "na");
    hp_fmt_opt(bt, sizeof bt, hp_battery_temp_c(), "%.1f", "na");
    std::snprintf(out, cap,
          "stats-final mode=%s real_frames=%llu generated_frames=%llu duration_s=%.1f "
          "real_fps=%.1f generated_fps=%.1f generation_ratio=%.2f "
          "gpu_generation_ms=%.2f gpu_fsr_ms=%.2f gpu_generation_total_ms=%.2f gpu_fsr_total_ms=%.2f "
          "gpu_generation_pass_ms=%.2f gpu_fsr_pass_ms=%.2f "
          "gpu_generation_per_real_frame_ms=%.2f gpu_fsr_per_real_frame_ms=%.2f "
          "gpu_gen_frames=%llu gpu_fsr_frames=%llu "
          "frame_p50_ms=%.1f frame_p95_ms=%.1f frame_p99_ms=%.1f frame_1pct_low_fps=%.1f "
          "frame_max_ms=%.1f frame_samples=%llu thermal_status=%d headroom=%s battery_temp_c=%s "
          "present_timing=%s timing_active=%d timing_polls=%llu timing_results=%llu timing_errors=%llu",
          mode == ControlMode::Priority ? "priority" : "adaptive",
          (unsigned long long)cumRealFrames, (unsigned long long)cumGeneratedFrames, durS,
          realFps, genFps, ratio,
          genAvg, fsrAvg, cumGenMs, cumFsrMs,
          genAvg, fsrAvg, genPerReal, fsrPerReal,
          (unsigned long long)cumGenCount, (unsigned long long)cumFsrCount,
          cumHist.percentile(0.50), cumHist.percentile(0.95), cumHist.percentile(0.99),
          cumHist.low1Fps(), cumHist.maxMs, (unsigned long long)cumHist.n,
          hp_thermal_status(), hr, bt,
          timingBackendName(presentTimingBackend), timingActive ? 1 : 0,
          (unsigned long long)timingPolls, (unsigned long long)timingResults,
          (unsigned long long)timingErrors);
  }
  void emitFinalStats() {
    char line[1200];
    formatFinalStats(line, sizeof line);
    FGLOG("%s", line);
  }
  void captureFinalStats() {
    char line[1200];
    formatFinalStats(line, sizeof line);
    g_finalStatsLine = line;
  }
};

bool RaccoonZeroFG::Requested() {
  const char* s = std::getenv("RE2_ZEROFG");
  return s && !std::strcmp(s, "1");
}
bool RaccoonZeroFG::RefreshAvailable() {
  const char* hz = std::getenv("RE2_ZEROFG_HZ");
  const char* cap = std::getenv("W64_FPS_CAP");
  int rate = hz ? std::atoi(hz) : 60;
  int fps = cap ? std::atoi(cap) : 60;
  if (fps != 30 && fps != 48 && fps != 60) fps = 60;
  return rate >= 2 * fps;
}
RaccoonZeroFG::RaccoonZeroFG(VkInstance instance, VkPhysicalDevice physical, VkDevice device,
    VkQueue queue, uint32_t family, PFN_vkGetInstanceProcAddr loader,
    uint32_t apiVersion, bool sync2, bool extended, bool presentFences) : p(new Impl) {
  p->instance = instance; p->physical = physical; p->device = device; p->queue = queue;
  p->family = family; p->loader = loader; p->presentFences = presentFences;
  p->gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(loader(instance, "vkGetDeviceProcAddr"));
  p->supported = p->gdpa && apiVersion >= VK_API_VERSION_1_3 && sync2 && extended;
  const char* hz = std::getenv("RE2_ZEROFG_HZ");
  int rate = hz ? std::atoi(hz) : 120;
  p->refreshNs = 1000000000ull / uint64_t(rate >= 60 && rate <= 240 ? rate : 120);
  if (!p->supported) FGLOG("fallback: Vulkan=%u sync2=%d extended=%d", apiVersion, sync2, extended);
  g_finalStatsLine.clear();
  g_activeZeroFg = this;
}
RaccoonZeroFG::~RaccoonZeroFG() {
  if (g_activeZeroFg == this) {
    // DXVK may destroy the swapchain before w64_shutdown calls emit_final_stats.
    if (p->active) p->captureFinalStats();
    g_activeZeroFg = nullptr;
  }
  if (p->gdpa) p->clear();
}
void RaccoonZeroFG::EmitFinalStats() {
  if (g_activeZeroFg) {
    g_activeZeroFg->p->emitFinalStats();
  } else if (!g_finalStatsLine.empty()) {
    FGLOG("%s", g_finalStatsLine.c_str());
    g_finalStatsLine.clear();
  }
}
extern "C" __attribute__((visibility("default"))) void hp_zerofg_emit_final_stats(void) {
  RaccoonZeroFG::EmitFinalStats();
}
bool RaccoonZeroFG::Configure(VkSwapchainKHR chain, VkExtent2D extent, VkFormat format,
    const std::vector<VkImage>& images, VkExtent2D sourceExtent,
    uint32_t preTransform, uint32_t currentTransform,
    int presentTimingMode, uint32_t presentTimingStages) {
  if (!p->supported) return false;
  p->chain = chain; p->extent = extent; p->format = format; p->images = images;
  p->sourceExtent = sourceExtent;
  p->preTransform = preTransform; p->currentTransform = currentTransform;
  p->presentTimingReq = presentTimingMode;
  p->presentTimingReqStages = presentTimingStages;
  return true;
}

bool RaccoonZeroFG::Present(const VkPresentInfoKHR& info, uint32_t index, VkResult& result) {
  auto& s = *p;
  if (!s.supported || !s.chain || s.failed || info.swapchainCount != 1 ||
      info.pSwapchains[0] != s.chain || index >= s.images.size()) return false;
  if (!s.active) {
    if (!s.init()) { s.clear(); s.failed = true; FGLOG("fallback: initialization failed"); return false; }
    s.active = true;
    if (s.fsrPath) {
      // The first frame was already drawn by the normal blitter/FSR path into the
      // full-size swapchain image. Publish raw-stage readiness now and let this
      // frame pass through normally; from the next frame the blitter writes the
      // raw 1280x720 frame into the top-left region for ZeroFG's own FSR.
      g_rawReady.store(true, std::memory_order_release);
      FGLOG("ZeroFG raw-stage ready: work=%ux%u source=%ux%u extent=%ux%u fsr=%s",
            s.workExtent.width, s.workExtent.height, s.sourceExtent.width, s.sourceExtent.height,
            s.extent.width, s.extent.height,
            s.fsr && s.fsr->GetConfig().mode == 2 ? "EASU+RCAS" : "EASU");
      return false;
    }
  }
  auto& f = s.frames[s.slot];
  if (f.pending) { result = VK_ERROR_DEVICE_LOST; return true; }
  uint64_t issue = nowNs();
  if (s.sessionStartNs == 0.0) s.sessionStartNs = double(issue);
  if (s.lastIssue && issue > s.lastIssue) {
    const double dtMs = double(issue - s.lastIssue) / 1e6;
    if (dtMs > 0.0 && dtMs < 60000.0) {
      s.ringMs[s.ringPos] = float(dtMs);
      s.ringPos = (s.ringPos + 1) % Impl::kHistRing;
      if (s.ringCount < Impl::kHistRing) s.ringCount++;
      s.cumHist.add(dtMs);
    }
  }
  if (s.lastIssue && issue - s.lastIssue > 100000000ull) {
    s.history = false; s.pacer.Reset(); s.readiness.Reset(); s.resetControl();
    if (s.timingActive && s.refreshMeter.LastScanoutNs()) {
      const uint64_t eff = s.refreshMeter.EffectiveNs(s.refreshNs);
      s.pacer.ObserveVsync(eff ? eff : s.refreshNs, s.refreshMeter.LastScanoutNs());
    }
  }
  // With real presentation timing (ext/google) the pacer anchor comes from actual scanouts:
  // seed it once at init and then let pollPresentTiming() feed ObserveRealShown/ObserveVsync.
  // Only the synthetic path re-grids the anchor on every issue.
  if (s.timingActive) {
    s.pollPresentTiming(issue);
    if (s.timingActive && !s.timingAnchorSet) {
      s.pacer.ObserveVsync(s.refreshNs, issue);
      s.timingAnchorSet = true;
    } else if (s.timingActive && s.history && s.refreshMeter.LastScanoutNs() &&
               s.pacer.period_ns() != 0 && s.pacer.period_ns() != s.refreshMeter.EffectiveNs(s.refreshNs)) {
      const uint64_t eff = s.refreshMeter.EffectiveNs(s.refreshNs);
      if (eff) s.pacer.ObserveVsync(eff, s.refreshMeter.LastScanoutNs());
    }
  }
  if (!s.timingActive) s.pacer.ObserveVsync(s.refreshNs, issue);
  auto plan = s.pacer.PlanPair(issue, issue + s.readiness.MarginNs(s.refreshNs), 2);
  if (s.history && s.lastIssue) {
    auto dt = issue - s.lastIssue;
    s.cadence = s.cadence ? (7 * s.cadence + dt) / 8 : dt;
  } else { s.cadence = 0; s.tokens = 0.0; }
  s.lastIssue = issue;
  s.lastPlanLatency = plan.latency_ns;
  s.lastPlanPhase = plan.outputs[0].phase;
  s.lastPlanHeld = plan.held;
  s.lastPlanSkipped = plan.skipped;
  s.lastDeadlineSlack = 0;
  s.updateThermalGuard(issue);

  if (s.F(ResetCommandBuffer)(f.cmd, 0) != VK_SUCCESS) return false;
  VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
  begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
  if (s.F(BeginCommandBuffer)(f.cmd, &begin) != VK_SUCCESS) return false;
  f.queryMask = 0;
  const uint32_t qbase = s.slot * Impl::kQueryStride;
  if (s.timestamps) {
    s.F(CmdResetQueryPool)(f.cmd, s.queryPool, qbase, Impl::kQueryStride);
    s.F(CmdWriteTimestamp)(f.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, s.queryPool, qbase + 0);
    f.queryMask |= 0x01;
  }
  auto current = s.slot;
  auto prev = (s.slot + s.slots - 1) % s.slots;
  auto old = s.sequence >= s.slots ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED;
  s.barrier(s.images[index], VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
  s.barrier(s.real[current].image, old, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
  if (s.fsrPath)
    s.blitRegion(s.images[index], s.sourceExtent, s.real[current].image, s.workExtent);
  else
    s.blit(s.images[index], s.real[current].image);
  s.barrier(s.real[current].image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
  if (s.fsrPath)
    s.upscaleInto(s.real[current].image, s.real[current].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        s.images[index], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, false);
  else
    s.barrier(s.images[index], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
  if (s.timestamps) {
    s.F(CmdWriteTimestamp)(f.cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, s.queryPool, qbase + 3);
    f.queryMask |= uint8_t(1u << 3);
  }

  enum class Skip { None, History, Plan, Deadline, Thermal, Overload, Acquire };
  Skip reason = Skip::None;
  bool acquired = false;
  uint32_t extra = 0;
  ++s.win.real;
  ++s.cumRealFrames;

  if (!s.history) reason = Skip::History;
  else if (plan.count != 2 || plan.outputs[0].real ||
           plan.outputs[0].phase <= 0.0f || plan.outputs[0].phase >= 1.0f) {
    reason = Skip::Plan;
    if (plan.count != 2 || plan.outputs[0].real) ++s.win.planCountSkips;
    else ++s.win.planPhaseSkips;
  }

  uint64_t deadlineSlack = UINT64_MAX;
  if (reason == Skip::None && plan.outputs[0].present_ns) {
    deadlineSlack = plan.outputs[0].present_ns > issue ? plan.outputs[0].present_ns - issue : 0;
    s.lastDeadlineSlack = deadlineSlack;
    if (deadlineSlack <= s.deadlineReserveNs()) reason = Skip::Deadline;
  }
  if (reason == Skip::None && s.thermalGuardState >= 2) reason = Skip::Thermal;
  if (reason == Skip::None && !s.controlAllow()) reason = Skip::Overload;
  if (reason == Skip::None && s.presentFences && f.presentPending) {
    // Never block the render thread on a previous present fence: skip only this generated frame.
    if (s.F(GetFenceStatus)(s.device, f.presentDone) == VK_SUCCESS) {
      if (s.F(ResetFences)(s.device, 1, &f.presentDone) == VK_SUCCESS) f.presentPending = false;
      else reason = Skip::Acquire;
    } else reason = Skip::Acquire;
  }
  if (reason == Skip::None) {
    unsigned unretired = 0;
    for (unsigned i = 0; i < s.slots; ++i) {
      auto& fr = s.frames[i];
      if (fr.presentPending && s.F(GetFenceStatus)(s.device, fr.presentDone) != VK_SUCCESS) ++unretired;
    }
    if (s.images.size() < 2 || unretired + 2 > s.images.size()) reason = Skip::Acquire;
  }
  if (reason == Skip::None) {
    // Adaptive timeout from the nearest present deadline; zero while a previous job is still
    // being presented so the queue lock is never held for a long image wait.
    uint64_t timeout = 0;
    if (plan.outputs[0].present_ns && s.presenter.Pending() == 0 &&
        s.acquireTimedAllowed && issue >= s.acquireBackoffUntil) {
      const uint64_t reserve = s.deadlineReserveNs();
      const uint64_t budget = deadlineSlack > reserve ? deadlineSlack - reserve : 0;
      timeout = std::min(budget, Impl::kMaxAcquireWaitNs);
    }
    ++s.win.attempts;
    const uint64_t a0 = nowNs();
    VkResult ar = s.F(AcquireNextImageKHR)(s.device, s.chain, timeout, f.acquired, VK_NULL_HANDLE, &extra);
    const uint64_t a1 = nowNs();
    s.win.acquireMsSum += double(a1 - a0) / 1e6;
    ++s.win.acquireCount;
    if (ar == VK_SUCCESS || ar == VK_SUBOPTIMAL_KHR) {
      s.acquireTimedAllowed = true;
      if (extra < s.images.size() && extra != index) acquired = true;
      else { result = VK_ERROR_OUT_OF_DATE_KHR; return true; }
    } else {
      reason = Skip::Acquire;
      // Probe non-blocking until an acquire succeeds again instead of stalling the queue lock.
      s.acquireTimedAllowed = false;
      s.acquireBackoffUntil = a1 + s.refreshNs;
      if (a1 - s.lastAcquireLogAt > 1000000000ull) {
        s.lastAcquireLogAt = a1;
        FGLOG("skip generated frame: acquire=%d timeout_ns=%llu images=%u unretired=%u",
              int(ar), (unsigned long long)timeout, unsigned(s.images.size()), s.presenter.Pending());
      }
    }
  }
  if (acquired) {
    if (!f.outputReady)
      s.barrier(f.output.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
    auto a = s.wrap(s.real[prev], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, s.sequence);
    auto b = s.wrap(s.real[current], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, s.sequence + 1);
    auto out = s.wrap(f.output, VK_IMAGE_LAYOUT_GENERAL, 0);
    auto status = s.engine->Interpolate(f.cmd, s.slot, a, b, plan.outputs[0].phase, out);
    if (status != zerofg::Status::kSuccess) {
      // Interpolate may have recorded partial commands. Discard the buffer.
      ++s.win.interpolationErrors;
      FGLOG("fallback: Interpolate status=%d", int(status));
      s.F(EndCommandBuffer)(f.cmd);
      s.failed = true;
      g_rawReady.store(false, std::memory_order_release);
      return false;
    }
    if (s.timestamps) {
      s.F(CmdWriteTimestamp)(f.cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, s.queryPool, qbase + 4);
      f.queryMask |= uint8_t(1u << 4);
    }
    if (s.fsrPath) {
      s.upscaleInto(f.output.image, f.output.view, VK_IMAGE_LAYOUT_GENERAL,
          s.images[extra], VK_IMAGE_LAYOUT_UNDEFINED, true);
    } else {
      s.barrier(f.output.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      s.barrier(s.images[extra], VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
      s.blit(f.output.image, s.images[extra]);
      s.barrier(s.images[extra], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
      s.barrier(f.output.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
    }
  } else {
    switch (reason) {
      case Skip::History: ++s.win.skipHistory; break;
      case Skip::Plan: ++s.win.skipPlan; break;
      case Skip::Deadline: ++s.win.skipDeadline; break;
      case Skip::Thermal: ++s.win.skipThermal; break;
      case Skip::Overload: ++s.win.skipOverload; break;
      case Skip::Acquire: ++s.win.skipAcquire; break;
      case Skip::None: break;
    }
  }

  if (s.F(EndCommandBuffer)(f.cmd) != VK_SUCCESS) { result = VK_ERROR_DEVICE_LOST; return true; }
  std::vector<VkSemaphore> waits;
  if (info.waitSemaphoreCount)
    waits.assign(info.pWaitSemaphores, info.pWaitSemaphores + info.waitSemaphoreCount);
  if (acquired) waits.push_back(f.acquired);
  std::vector<VkPipelineStageFlags> stages(waits.size(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
  VkSemaphore signals[2] = {s.signals[index], acquired ? s.signals[extra] : VK_NULL_HANDLE};
  VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
  submit.waitSemaphoreCount = uint32_t(waits.size()); submit.pWaitSemaphores = waits.data();
  submit.pWaitDstStageMask = stages.data(); submit.commandBufferCount = 1; submit.pCommandBuffers = &f.cmd;
  submit.signalSemaphoreCount = acquired ? 2 : 1; submit.pSignalSemaphores = signals;
  if (s.F(ResetFences)(s.device, 1, &f.fence) != VK_SUCCESS) { result = VK_ERROR_DEVICE_LOST; return true; }
  result = s.F(QueueSubmit)(s.queue, 1, &submit, f.fence);
  if (result != VK_SUCCESS) return true;
  s.sequence++; s.history = true;
  if (acquired) f.outputReady = true;
  // Async jobs retain their extension data until the next submission drains them.
  zerofg::inline_host::PresentJob job;
  job.slot = s.slot;
  job.queue = s.queue; job.swapchain = s.chain; job.fence = f.fence; job.issue_ns = issue;
  auto& generatedFence = f.generatedFence;
  generatedFence = {VK_STRUCTURE_TYPE_SWAPCHAIN_PRESENT_FENCE_INFO_EXT};
  if (acquired) {
    auto& o = job.outputs[job.count++];
    o.image = extra; o.wait = s.signals[extra]; o.desired_ns = plan.outputs[0].present_ns;
    if (s.presentFences) {
      generatedFence.swapchainCount = 1; generatedFence.pFences = &f.presentDone;
      o.next = &generatedFence;
    }
  }
  auto& real = job.outputs[job.count++];
  real.image = index; real.wait = s.signals[index]; real.next = info.pNext;
  real.desired_ns = plan.outputs[plan.count - 1].present_ns;
  // Attach real presentation timing to every output of the pair (generated first, real last).
  for (uint32_t oi = 0; oi < job.count; ++oi) {
    auto& o = job.outputs[oi];
    auto& ext = f.presentExt[oi];
    ext = {};
    if (!s.timingActive) continue;
    const bool isReal = (oi + 1 == job.count);
    if (s.presentTimingBackend == 1) {
      uint64_t pid = s.nextExtPresentId++;
      if (!pid) pid = s.nextExtPresentId++;
      ext.id = pid;
      ext.id2 = {VK_STRUCTURE_TYPE_PRESENT_ID_2_KHR};
      ext.id2.swapchainCount = 1;
      ext.id2.pPresentIds = &ext.id;
      ext.timing = {VK_STRUCTURE_TYPE_PRESENT_TIMING_INFO_EXT};
      ext.timing.flags = 0;
      // Stage-local domains are not in our clock: collect feedback only (targetTime 0) and
      // convert actual times to CLOCK_MONOTONIC with calibrated timestamps.
      const uint64_t targetNs = s.timingStageLocal ? 0 : o.desired_ns;
      ext.timing.targetTime = targetNs;
      ext.timing.timeDomainId = s.timingDomainId;
      ext.timing.presentStageQueries = s.timingStageMask;
      ext.timing.targetTimeDomainPresentStage = targetNs
          ? VkPresentStageFlagsEXT(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT) : 0;
      ext.timings = {VK_STRUCTURE_TYPE_PRESENT_TIMINGS_INFO_EXT};
      ext.timings.swapchainCount = 1;
      ext.timings.pTimingInfos = &ext.timing;
      ext.id2.pNext = const_cast<void*>(o.next);
      ext.timings.pNext = &ext.id2;
      o.next = &ext.timings;
      o.hw_timing = true;
      s.rememberTiming(pid, o.desired_ns, isReal);
    } else if (s.presentTimingBackend == 2) {
      uint32_t pid = s.nextGooglePresentId++;
      if (!pid) pid = s.nextGooglePresentId++;
      o.present_id = pid;
      o.hw_timing = true;
      s.rememberTiming(pid, o.desired_ns, isReal);
    }
  }
  f.results[0] = f.results[1] = VK_SUCCESS;
  f.pending = true; f.paired = acquired; f.issue = issue; f.completed = 0;
  s.presenter.Push(job);
  result = s.hostLock ? VK_SUCCESS : Drain();
  s.slot++;
  if (s.slot >= s.slots) s.slot = 0;
  if (info.pResults) info.pResults[0] = result;
  return true;
}

void RaccoonZeroFG::EnableAsync(std::function<void(bool)> lock) {
  p->hostLock = std::move(lock);
}

VkResult RaccoonZeroFG::Drain(bool all) {
  auto& s = *p;
  if (!s.active) return VK_SUCCESS;
  if (all) {
    s.presenter.WaitPending(0);
    VkResult res = VK_SUCCESS;
    for (unsigned i = 0; i < s.slots; ++i) {
      if (!s.frames[i].pending) continue;
      VkResult r = s.finishFrame(i, s.frames[i]);
      if (r < 0 && res == VK_SUCCESS) res = r;
    }
    return res;
  }
  auto& f = s.frames[s.slot];
  if (!f.pending) return VK_SUCCESS;
  const unsigned pending = s.pendingFrames();
  s.presenter.WaitPending(pending > 1 ? pending - 1 : 0);
  return s.finishFrame(s.slot, f);
}
