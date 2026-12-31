// Project Raccoon FSR 1.0 output-layer upscaler. SPDX-License-Identifier: MIT
#include "raccoon_fsr.h"
#include <raccoon_fsr_easu.h>
#include <raccoon_fsr_rcas.h>
#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#ifdef __ANDROID__
#include <android/log.h>
#define FSRLOG(...) __android_log_print(ANDROID_LOG_INFO, "RaccoonFSR", __VA_ARGS__)
#define FSRWARN(...) __android_log_print(ANDROID_LOG_WARN, "RaccoonFSR", __VA_ARGS__)
#else
#include <cstdio>
#define FSRLOG(...) std::fprintf(stderr, __VA_ARGS__)
#define FSRWARN(...) do { std::fprintf(stderr, "RaccoonFSR warning: " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

#define A_CPU 1
#include "third_party/ffx_a.h"
#include "third_party/ffx_fsr1.h"

namespace {
struct Vulkan {
#define HP_DECL(n) PFN_vk##n n = nullptr;
  HP_DECL(CreateShaderModule) HP_DECL(DestroyShaderModule)
  HP_DECL(CreateDescriptorSetLayout) HP_DECL(DestroyDescriptorSetLayout)
  HP_DECL(CreatePipelineLayout) HP_DECL(DestroyPipelineLayout)
  HP_DECL(CreateComputePipelines) HP_DECL(DestroyPipeline)
  HP_DECL(CreateDescriptorPool) HP_DECL(DestroyDescriptorPool)
  HP_DECL(AllocateDescriptorSets) HP_DECL(UpdateDescriptorSets)
  HP_DECL(CreateSampler) HP_DECL(DestroySampler)
  HP_DECL(CreateImage) HP_DECL(DestroyImage)
  HP_DECL(GetImageMemoryRequirements) HP_DECL(AllocateMemory) HP_DECL(FreeMemory)
  HP_DECL(BindImageMemory) HP_DECL(CreateImageView) HP_DECL(DestroyImageView)
  HP_DECL(CmdPipelineBarrier) HP_DECL(CmdBindPipeline)
  HP_DECL(CmdBindDescriptorSets) HP_DECL(CmdPushConstants) HP_DECL(CmdDispatch)
  HP_DECL(GetPhysicalDeviceFormatProperties)
  HP_DECL(GetPhysicalDeviceMemoryProperties)
#undef HP_DECL
};

struct Picture { VkImage image = VK_NULL_HANDLE; VkDeviceMemory memory = VK_NULL_HANDLE; VkImageView view = VK_NULL_HANDLE; };

struct Push512 { uint32_t w[24]; };

#define F_IMG_UNDEFINED VK_IMAGE_LAYOUT_UNDEFINED
}

struct RaccoonFSR::Impl {
  Vulkan f;
  VkInstance instance = VK_NULL_HANDLE;
  VkPhysicalDevice physical = VK_NULL_HANDLE;
  VkDevice device = VK_NULL_HANDLE;
  RaccoonFsrConfig cfg;
  std::string label;
  bool loggedFallback = false;
  VkShaderModule easuModule = VK_NULL_HANDLE, rcasModule = VK_NULL_HANDLE;
  VkDescriptorSetLayout setLayout = VK_NULL_HANDLE;
  VkPipelineLayout pipeLayout = VK_NULL_HANDLE;
  VkPipeline easuPipe = VK_NULL_HANDLE, rcasPipe = VK_NULL_HANDLE;
  VkDescriptorPool pool = VK_NULL_HANDLE;
  std::vector<VkDescriptorSet> sets;
  uint32_t nextSet = 0;
  VkSampler sampler = VK_NULL_HANDLE;
  Picture easu;
  VkExtent2D easuExtent{};
  std::vector<Picture> obsolete;
  VkFormatProperties rgba8Props{};

  template<class T> T inst(const char* name) const {
    return reinterpret_cast<T>(gipaFn ? gipaFn(instance, name) : nullptr);
  }
  PFN_vkGetInstanceProcAddr gipaFn = nullptr;
  PFN_vkGetDeviceProcAddr gdpa = nullptr;

  template<class T> bool dev(T& fn, const char* name) {
    fn = reinterpret_cast<T>(gdpa(device, name));
    if (!fn) { FSRLOG("[%s] missing %s", label.c_str(), name); return false; }
    return true;
  }
  bool loadFns() {
    gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(gipaFn(instance, "vkGetDeviceProcAddr"));
    if (!gdpa) return false;
#define HP_LOAD(n) if (!dev(f.n, "vk" #n)) return false;
    HP_LOAD(CreateShaderModule) HP_LOAD(DestroyShaderModule)
    HP_LOAD(CreateDescriptorSetLayout) HP_LOAD(DestroyDescriptorSetLayout)
    HP_LOAD(CreatePipelineLayout) HP_LOAD(DestroyPipelineLayout)
    HP_LOAD(CreateComputePipelines) HP_LOAD(DestroyPipeline)
    HP_LOAD(CreateDescriptorPool) HP_LOAD(DestroyDescriptorPool)
    HP_LOAD(AllocateDescriptorSets) HP_LOAD(UpdateDescriptorSets)
    HP_LOAD(CreateSampler) HP_LOAD(DestroySampler)
    HP_LOAD(CreateImage) HP_LOAD(DestroyImage)
    HP_LOAD(GetImageMemoryRequirements) HP_LOAD(AllocateMemory) HP_LOAD(FreeMemory)
    HP_LOAD(BindImageMemory) HP_LOAD(CreateImageView) HP_LOAD(DestroyImageView)
    HP_LOAD(CmdPipelineBarrier) HP_LOAD(CmdBindPipeline)
    HP_LOAD(CmdBindDescriptorSets) HP_LOAD(CmdPushConstants) HP_LOAD(CmdDispatch)
#undef HP_LOAD
    f.GetPhysicalDeviceFormatProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceFormatProperties>(
      gipaFn(instance, "vkGetPhysicalDeviceFormatProperties"));
    f.GetPhysicalDeviceMemoryProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(
      gipaFn(instance, "vkGetPhysicalDeviceMemoryProperties"));
    return f.GetPhysicalDeviceFormatProperties && f.GetPhysicalDeviceMemoryProperties;
  }
  bool checkFormat(VkFormat fmt, VkFormatFeatureFlags need) const {
    VkFormatProperties props{};
    f.GetPhysicalDeviceFormatProperties(physical, fmt, &props);
    return (props.optimalTilingFeatures & need) == need;
  }
  VkShaderModule makeModule(const uint32_t* code, size_t bytes) {
    VkShaderModuleCreateInfo ci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    ci.codeSize = bytes; ci.pCode = code;
    VkShaderModule m = VK_NULL_HANDLE;
    if (f.CreateShaderModule(device, &ci, nullptr, &m) != VK_SUCCESS) return VK_NULL_HANDLE;
    return m;
  }
  VkPipeline makePipe(VkShaderModule module) {
    VkComputePipelineCreateInfo ci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    ci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    ci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    ci.stage.module = module;
    ci.stage.pName = "main";
    ci.layout = pipeLayout;
    ci.basePipelineIndex = -1;
    VkPipeline p = VK_NULL_HANDLE;
    if (f.CreateComputePipelines(device, VK_NULL_HANDLE, 1, &ci, nullptr, &p) != VK_SUCCESS)
      return VK_NULL_HANDLE;
    return p;
  }
  bool makeEasu(VkExtent2D extent) {
    if (easu.image && easuExtent.width == extent.width && easuExtent.height == extent.height) return true;
    if (easu.image) {
      obsolete.push_back(easu);
      easu = {};
    }
    Picture p{};
    VkImageCreateInfo ici{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ici.imageType = VK_IMAGE_TYPE_2D; ici.format = VK_FORMAT_R8G8B8A8_UNORM;
    ici.extent = {extent.width, extent.height, 1}; ici.mipLevels = ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT; ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (f.CreateImage(device, &ici, nullptr, &p.image) != VK_SUCCESS) return false;
    VkMemoryRequirements req{}; f.GetImageMemoryRequirements(device, p.image, &req);
    VkPhysicalDeviceMemoryProperties mem{};
    f.GetPhysicalDeviceMemoryProperties(physical, &mem);
    uint32_t type = ~0u;
    for (uint32_t i = 0; i < mem.memoryTypeCount; i++)
      if ((req.memoryTypeBits & (1u << i)) &&
          (mem.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) { type = i; break; }
    if (type == ~0u) return false;
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size; ai.memoryTypeIndex = type;
    if (f.AllocateMemory(device, &ai, nullptr, &p.memory) != VK_SUCCESS ||
        f.BindImageMemory(device, p.image, p.memory, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = p.image; vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.format = ici.format;
    vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (f.CreateImageView(device, &vi, nullptr, &p.view) != VK_SUCCESS) return false;
    easu = p; easuExtent = extent;
    return true;
  }
  VkDescriptorSet nextDescriptor() {
    if (sets.size() < 128) {
      VkDescriptorSetLayout layouts[1] = {setLayout};
      VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
      ai.descriptorPool = pool; ai.descriptorSetCount = 1; ai.pSetLayouts = layouts;
      VkDescriptorSet s = VK_NULL_HANDLE;
      if (f.AllocateDescriptorSets(device, &ai, &s) != VK_SUCCESS) return VK_NULL_HANDLE;
      sets.push_back(s);
      return s;
    }
    VkDescriptorSet s = sets[nextSet];
    nextSet = (nextSet + 1) % uint32_t(sets.size());
    return s;
  }
  void barrier(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to,
      VkAccessFlags srcAccess, VkAccessFlags dstAccess, VkPipelineStageFlags srcStage,
      VkPipelineStageFlags dstStage) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = srcAccess; b.dstAccessMask = dstAccess;
    b.oldLayout = from; b.newLayout = to;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = image; b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    f.CmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &b);
  }
  void clear() {}
};

RaccoonFSR::RaccoonFSR() = default;
RaccoonFSR::~RaccoonFSR() {
  if (!p) return;
  auto& f = p->f;
  if (p->easu.view) f.DestroyImageView(p->device, p->easu.view, nullptr);
  if (p->easu.image) f.DestroyImage(p->device, p->easu.image, nullptr);
  if (p->easu.memory) f.FreeMemory(p->device, p->easu.memory, nullptr);
  for (auto& o : p->obsolete) {
    if (o.view) f.DestroyImageView(p->device, o.view, nullptr);
    if (o.image) f.DestroyImage(p->device, o.image, nullptr);
    if (o.memory) f.FreeMemory(p->device, o.memory, nullptr);
  }
  if (p->rcasPipe) f.DestroyPipeline(p->device, p->rcasPipe, nullptr);
  if (p->easuPipe) f.DestroyPipeline(p->device, p->easuPipe, nullptr);
  if (p->pipeLayout) f.DestroyPipelineLayout(p->device, p->pipeLayout, nullptr);
  if (p->setLayout) f.DestroyDescriptorSetLayout(p->device, p->setLayout, nullptr);
  if (p->rcasModule) f.DestroyShaderModule(p->device, p->rcasModule, nullptr);
  if (p->easuModule) f.DestroyShaderModule(p->device, p->easuModule, nullptr);
  if (p->sampler) f.DestroySampler(p->device, p->sampler, nullptr);
  if (p->pool) f.DestroyDescriptorPool(p->device, p->pool, nullptr);
}

RaccoonFsrConfig RaccoonFSR::Config() {
  RaccoonFsrConfig c;
  const char* mode = std::getenv("RE2_FSR_MODE");
  if (mode && *mode) {
    if (!std::strcmp(mode, "1") || !std::strcmp(mode, "easu")) c.mode = 1;
    else if (!std::strcmp(mode, "2") || !std::strcmp(mode, "easu_rcas") ||
             !std::strcmp(mode, "eas_rcas") || !std::strcmp(mode, "easu+rcas") ||
             !std::strcmp(mode, "eas+rcas") || !std::strcmp(mode, "fsr")) c.mode = 2;
    else {
      c.mode = 0;
      // Config() is polled from the swapchain blitter every frame; warn once per distinct value.
      static std::string warnedUnknownMode;
      if (warnedUnknownMode != mode) {
        warnedUnknownMode = mode;
        FSRWARN("unknown RE2_FSR_MODE='%s' (expected easu_rcas|easu|off); FSR disabled", mode);
      }
    }
  }
  const char* sh = std::getenv("RE2_FSR_SHARPNESS");
  if (sh && *sh) {
    if (!std::strcmp(sh, "low")) c.rcasStops = 2.0f;
    else if (!std::strcmp(sh, "high")) c.rcasStops = 0.0f;
    else if (!std::strcmp(sh, "medium")) c.rcasStops = 1.0f;
    else {
      char* end = nullptr;
      float v = std::strtof(sh, &end);
      if (end && end != sh) c.rcasStops = std::max(0.0f, std::min(4.0f, v));
    }
  }
  return c;
}

bool RaccoonFSR::IsSupportedFormat(VkFormat f) {
  return f == VK_FORMAT_B8G8R8A8_UNORM || f == VK_FORMAT_R8G8B8A8_UNORM ||
         f == VK_FORMAT_A2B10G10R10_UNORM_PACK32;
}

const RaccoonFsrConfig& RaccoonFSR::GetConfig() const {
  static RaccoonFsrConfig empty;
  return p ? p->cfg : empty;
}

bool RaccoonFSR::Init(VkInstance instance, VkPhysicalDevice physical, VkDevice device,
    PFN_vkGetInstanceProcAddr gipa, const char* label) {
  p.reset(new Impl());
  p->instance = instance; p->physical = physical; p->device = device;
  p->gipaFn = gipa; p->label = label ? label : "dxvk";
  p->cfg = RaccoonFSR::Config();
  if (!p->cfg.requested()) { p.reset(); return false; }
  if (!p->loadFns()) { p.reset(); return false; }
  VkFormatFeatureFlags outNeed = VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
  if (!p->checkFormat(VK_FORMAT_R8G8B8A8_UNORM, outNeed)) {
    FSRLOG("[%s] fallback: RGBA8 storage unsupported", p->label.c_str()); p.reset(); return false;
  }
  // Descriptor set layout.
  VkDescriptorSetLayoutBinding binds[3] = {};
  binds[0] = {0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
  binds[1] = {1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
  binds[2] = {2, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
  VkDescriptorSetLayoutCreateInfo dli{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
  dli.bindingCount = 3; dli.pBindings = binds;
  if (p->f.CreateDescriptorSetLayout(device, &dli, nullptr, &p->setLayout) != VK_SUCCESS) {
    p->clear(); p.reset(); return false;
  }
  VkPushConstantRange pc{VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(Push512)};
  VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
  pli.setLayoutCount = 1; pli.pSetLayouts = &p->setLayout;
  pli.pushConstantRangeCount = 1; pli.pPushConstantRanges = &pc;
  if (p->f.CreatePipelineLayout(device, &pli, nullptr, &p->pipeLayout) != VK_SUCCESS) {
    p->clear(); p.reset(); return false;
  }
  p->easuModule = p->makeModule(raccoon_fsr_easu, sizeof(raccoon_fsr_easu));
  p->rcasModule = p->makeModule(raccoon_fsr_rcas, sizeof(raccoon_fsr_rcas));
  if (!p->easuModule || !p->rcasModule) { p->clear(); p.reset(); return false; }
  p->easuPipe = p->makePipe(p->easuModule);
  if (p->cfg.mode == 2) p->rcasPipe = p->makePipe(p->rcasModule);
  if (!p->easuPipe || (p->cfg.mode == 2 && !p->rcasPipe)) { p->clear(); p.reset(); return false; }
  VkSamplerCreateInfo si{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
  si.magFilter = si.minFilter = VK_FILTER_LINEAR;
  si.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
  si.addressModeU = si.addressModeV = si.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
  si.maxAnisotropy = 1.0f; si.compareOp = VK_COMPARE_OP_ALWAYS;
  if (p->f.CreateSampler(device, &si, nullptr, &p->sampler) != VK_SUCCESS) {
    p->clear(); p.reset(); return false;
  }
  VkDescriptorPoolSize sizes[2] = {
    {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 128},
    {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 256},
  };
  VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
  dpi.maxSets = 128; dpi.poolSizeCount = 2; dpi.pPoolSizes = sizes;
  if (p->f.CreateDescriptorPool(device, &dpi, nullptr, &p->pool) != VK_SUCCESS) {
    p->clear(); p.reset(); return false;
  }
  FSRLOG("[%s] init mode=%s sharpness=%.2f fp32", p->label.c_str(),
      p->cfg.mode == 2 ? "EASU+RCAS" : "EASU", p->cfg.rcasStops);
  return true;
}

bool RaccoonFSR::Process(VkCommandBuffer cmd,
    VkImage srcImage, VkImageView srcView, VkFormat srcFormat,
    VkExtent2D srcResourceExtent, VkExtent2D srcViewport, VkImageLayout srcLayout,
    VkImage outImage, VkImageView outView, VkExtent2D outExtent) {
  if (!p || !cmd || !srcImage || !srcView || !outImage || !outView ||
      !srcResourceExtent.width || !srcResourceExtent.height ||
      !srcViewport.width || !srcViewport.height || !outExtent.width || !outExtent.height)
    return false;
  auto& f = p->f;
  if (!IsSupportedFormat(srcFormat) ||
      !p->checkFormat(VK_FORMAT_R8G8B8A8_UNORM,
        VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT))
    return false;
  if (p->cfg.mode == 2 && !p->makeEasu(outExtent)) return false;
  VkImageView easuView = (p->cfg.mode == 2) ? p->easu.view : outView;
  VkImageLayout inLayout = srcLayout;

  // Wait for prior rendering/transfer writes and make the source visible to compute.
  p->barrier(cmd, srcImage, inLayout, inLayout,
    VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
    VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
    VK_ACCESS_SHADER_READ_BIT,
    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
  if (p->cfg.mode == 2)
    p->barrier(cmd, p->easu.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
      0, VK_ACCESS_SHADER_WRITE_BIT,
      VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
  p->barrier(cmd, outImage, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
    0, VK_ACCESS_SHADER_WRITE_BIT,
    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

  // EASU constants.
  varAU4(con0); varAU4(con1); varAU4(con2); varAU4(con3);
  FsrEasuCon(con0, con1, con2, con3,
    float(srcViewport.width), float(srcViewport.height),
    float(srcResourceExtent.width), float(srcResourceExtent.height),
    float(outExtent.width), float(outExtent.height));

  Push512 push{};
  for (int i = 0; i < 4; ++i) {
    push.w[i] = con0[i]; push.w[4 + i] = con1[i];
    push.w[8 + i] = con2[i]; push.w[12 + i] = con3[i];
  }
  push.w[16] = outExtent.width; push.w[17] = outExtent.height;

  auto writeSet = [&](VkImageView src, VkImageLayout srcl,
      VkImageView b1, VkImageView b2, VkDescriptorSet s) {
    VkDescriptorImageInfo srcInfo{p->sampler, src, srcl};
    VkDescriptorImageInfo i1{VK_NULL_HANDLE, b1, VK_IMAGE_LAYOUT_GENERAL};
    VkDescriptorImageInfo i2{VK_NULL_HANDLE, b2, VK_IMAGE_LAYOUT_GENERAL};
    VkWriteDescriptorSet w[3] = {};
    for (int i = 0; i < 3; ++i) { w[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET; w[i].dstSet = s; w[i].dstBinding = i; w[i].descriptorCount = 1; }
    w[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER; w[0].pImageInfo = &srcInfo;
    w[1].descriptorType = w[2].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    w[1].pImageInfo = &i1; w[2].pImageInfo = &i2;
    f.UpdateDescriptorSets(p->device, 3, w, 0, nullptr);
  };

  VkDescriptorSet s1 = p->nextDescriptor();
  if (!s1) return false;
  writeSet(srcView, inLayout, easuView, easuView, s1);
  f.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p->easuPipe);
  f.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipeLayout, 0, 1, &s1, 0, nullptr);
  f.CmdPushConstants(cmd, p->pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, 18 * sizeof(uint32_t), push.w);
  f.CmdDispatch(cmd, (outExtent.width + 63u) / 64u, outExtent.height, 1);

  if (p->cfg.mode == 2) {
    p->barrier(cmd, p->easu.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
      VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
      VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    varAU4(rc);
    FsrRcasCon(rc, p->cfg.rcasStops);
    Push512 rpush{};
    for (int i = 0; i < 4; ++i) rpush.w[i] = rc[i];
    rpush.w[4] = outExtent.width; rpush.w[5] = outExtent.height;
    VkDescriptorSet s2 = p->nextDescriptor();
    if (!s2) return false;
    writeSet(srcView, inLayout, p->easu.view, outView, s2);
    f.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p->rcasPipe);
    f.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipeLayout, 0, 1, &s2, 0, nullptr);
    f.CmdPushConstants(cmd, p->pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, 6 * sizeof(uint32_t), rpush.w);
    f.CmdDispatch(cmd, (outExtent.width + 63u) / 64u, outExtent.height, 1);
  }

  p->barrier(cmd, outImage, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT,
    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
  return true;
}
