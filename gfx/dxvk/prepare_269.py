#!/usr/bin/env python3
"""Prepare Digger1955/dxvk-gplall (DXVK 2.6.9 Vulkan 1.3 + GPL + Async + Low Latency)
for Android arm64 DXVK-Native shared library build (libhp_dxvk_269.so).

Usage: prepare_269.py <src third_party/dxvk-gplall> <dst build/dxvk-269>
"""
import hashlib, pathlib, shutil, subprocess, sys

src = pathlib.Path(sys.argv[1]).resolve()
dst = pathlib.Path(sys.argv[2]).resolve()

if not (src / "src" / "dxvk").is_dir():
    sys.exit(f"Missing dxvk-gplall source at {src}")

if dst.exists():
    shutil.rmtree(dst)
dst.mkdir(parents=True)

for sub in ("include", "src"):
    shutil.copytree(src / sub, dst / sub, symlinks=True)

def replace(rel, old, new, optional=False):
    p = dst / rel
    t = p.read_text()
    if old not in t:
        if optional:
            return
        sys.exit(f"prepare_269.py: pattern not found in {rel}:\n{old[:200]}")
    p.write_text(t.replace(old, new, 1))

# 1. Generate version.h & buildenv.h
gen = dst / "generated"
gen.mkdir(exist_ok=True)
(gen / "version.h").write_text('#pragma once\n#define DXVK_VERSION "2.6.9-gplall-android"\n')
(gen / "buildenv.h").write_text(
    '#pragma once\n#define DXVK_TARGET "android-arm64"\n'
    '#define DXVK_COMPILER "clang"\n#define DXVK_COMPILER_VERSION "ndk"\n'
)

# 2. Compile built-in GLSL shaders (Vulkan 1.3) to C header arrays
shader_dirs = ("src/dxvk/shaders", "src/dxvk/hud/shaders", "src/d3d11/shaders")
n_sh = 0
for d in shader_dirs:
    sd = dst / d
    if not sd.is_dir():
        continue
    for sh in sorted(sd.iterdir()):
        if sh.suffix not in (".comp", ".frag", ".vert", ".geom"):
            continue
        spv = gen / (sh.stem + ".spv")
        hdr = gen / (sh.stem + ".h")
        subprocess.run(
            ["glslangValidator", "--quiet", "--target-env", "vulkan1.3", str(sh), "-o", str(spv)],
            check=True,
        )
        subprocess.run(
            ["glslangValidator", "--quiet", "--target-env", "vulkan1.3", "--vn", sh.stem, str(sh), "-o", str(hdr)],
            check=True,
        )
        n_sh += 1
print(f"[dxvk-269] compiled {n_sh} built-in shaders for Vulkan 1.3")

# FSR 1.0 compute shaders (EASU / RCAS) for the RaccoonFSR module.
fsr_dir = pathlib.Path(__file__).resolve().parent.parent / "fsr"
for name in ("raccoon_fsr_easu.comp", "raccoon_fsr_rcas.comp"):
    sh = fsr_dir / name
    hdr = gen / (sh.stem + ".h")
    subprocess.run(
        ["glslangValidator", "--quiet", "--target-env", "vulkan1.3",
         f"-I{fsr_dir / 'third_party'}", "--vn", sh.stem,
         str(sh), "-o", str(hdr)],
        check=True,
    )
print("[dxvk-269] compiled FSR 1.0 shaders (EASU/RCAS)")

# 3. Custom Vulkan driver hook (libadrenotools Turnip / custom .so) in vulkan_loader.cpp
replace(
    "src/vulkan/vulkan_loader.cpp",
    "  static std::pair<HMODULE, PFN_vkGetInstanceProcAddr> loadVulkanLibrary() {",
    '  static PFN_vkGetInstanceProcAddr g_android_gipa = nullptr;\n'
    '  extern "C" void dxvkAndroidSetInstanceProcAddr(void* entry) {\n'
    '    g_android_gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(entry);\n'
    '  }\n\n'
    '  static std::pair<HMODULE, PFN_vkGetInstanceProcAddr> loadVulkanLibrary() {\n'
    '    if (g_android_gipa)\n'
    '      return std::make_pair(nullptr, g_android_gipa);\n',
)

# 4. Forward DXVK Logger::emitMsg to host runtime.log with deduplication
replace(
    "src/util/log/log.cpp",
    "  void Logger::emitMsg(LogLevel level, const std::string& message) {",
    '  extern "C" void hp_dxvk_log(int level, const char* line);\n\n'
    '  void Logger::emitMsg(LogLevel level, const std::string& message) {\n'
    '    if (level >= LogLevel::Warn)\n'
    '      hp_dxvk_log(int(level), message.c_str());\n',
)

# 5. Wire Win32 Semaphore / Event / CloseHandle compatibility to host Win64 runtime handles
replace(
    "src/util/util_win32_compat.h",
    """inline HANDLE CreateSemaphoreA(
        SECURITY_ATTRIBUTES*  lpSemaphoreAttributes,
        LONG                  lInitialCount,
        LONG                  lMaximumCount,
        LPCSTR                lpName) {
/*
  dxvk::Logger::warn("CreateSemaphoreA not implemented.");
*/
  return nullptr;
}""",
    """extern "C" {
  void* hp_dxvk_sem_create(uint32_t initial, uint32_t max);
  void  hp_dxvk_sem_release(void* h);
  void  hp_dxvk_event_set(void* h);
  void  hp_dxvk_handle_close(void* h);
}

inline HANDLE CreateSemaphoreA(
        SECURITY_ATTRIBUTES*  lpSemaphoreAttributes,
        LONG                  lInitialCount,
        LONG                  lMaximumCount,
        LPCSTR                lpName) {
  (void)lpSemaphoreAttributes; (void)lpName;
  return reinterpret_cast<HANDLE>(hp_dxvk_sem_create(
    uint32_t(lInitialCount > 0 ? lInitialCount : 0),
    uint32_t(lMaximumCount > 0 ? lMaximumCount : 1)));
}""",
)
replace(
    "src/util/util_win32_compat.h",
    """inline BOOL ReleaseSemaphore(
        HANDLE hSemaphore,
        LONG   lReleaseCount,
        LONG*  lpPreviousCount) {
/*
  dxvk::Logger::warn("ReleaseSemaphore not implemented.");
*/
  return FALSE;
}

inline BOOL SetEvent(HANDLE hEvent) {
/*
  dxvk::Logger::warn("SetEvent not implemented.");
*/
  return FALSE;
}""",
    """inline BOOL ReleaseSemaphore(
        HANDLE hSemaphore,
        LONG   lReleaseCount,
        LONG*  lpPreviousCount) {
  if (lpPreviousCount) *lpPreviousCount = 0;
  if (!hSemaphore) return FALSE;
  for (LONG i = 0; i < lReleaseCount; i++)
    hp_dxvk_sem_release(hSemaphore);
  return TRUE;
}

inline BOOL SetEvent(HANDLE hEvent) {
  if (!hEvent) return FALSE;
  hp_dxvk_event_set(hEvent);
  return TRUE;
}""",
)
replace(
    "src/util/util_win32_compat.h",
    """inline BOOL CloseHandle(HANDLE hObject) {
/*
  dxvk::Logger::warn("CloseHandle not implemented.");
*/
  return FALSE;
}""",
    """inline BOOL CloseHandle(HANDLE hObject) {
  if (hObject) hp_dxvk_handle_close(hObject);
  return TRUE;
}""",
)

# 6. Register HpAndroidWSI in wsi_platform.h & wsi_platform.cpp (default on Android)
replace(
    "src/wsi/wsi_platform.h",
    "#if defined(DXVK_WSI_WIN32)\n  extern WsiBootstrap Win32WSI;\n#endif",
    "#if defined(DXVK_WSI_HP)\n  extern WsiBootstrap HpAndroidWSI;\n#endif\n"
    "#if defined(DXVK_WSI_WIN32)\n  extern WsiBootstrap Win32WSI;\n#endif",
)
replace(
    "src/wsi/wsi_platform.cpp",
    "#if defined(DXVK_WSI_WIN32)\n    &Win32WSI,\n#endif",
    "#if defined(DXVK_WSI_HP)\n    &HpAndroidWSI,\n#endif\n"
    "#if defined(DXVK_WSI_WIN32)\n    &Win32WSI,\n#endif",
)
replace(
    "src/wsi/wsi_platform.cpp",
    '#if defined(DXVK_WSI_WIN32)\n        hint = "Win32";\n#else\n        throw DxvkError("DXVK_WSI_DRIVER environment variable unset");\n#endif',
    '#if defined(DXVK_WSI_HP)\n        hint = "HP";\n#elif defined(DXVK_WSI_WIN32)\n        hint = "Win32";\n#else\n        throw DxvkError("DXVK_WSI_DRIVER environment variable unset");\n#endif',
)

# 7. Stub wsi_edid.cpp on Android (no libdisplay-info dependency needed)
(dst / "src" / "wsi" / "wsi_edid.cpp").write_text(
    '#include "wsi_edid.h"\n'
    'namespace dxvk::wsi {\n'
    '  std::optional<WsiDisplayMetadata> parseColorimetryInfo(const WsiEdidData&) {\n'
    '    return std::nullopt;\n'
    '  }\n'
    '}\n'
)

# 8. Android ANativeWindow surface-generation tracking in dxvk_presenter.h/.cpp
replace(
    "src/dxvk/dxvk_presenter.h",
    "    VkSurfaceKHR                m_surface     = VK_NULL_HANDLE;",
    "    VkSurfaceKHR                m_surface     = VK_NULL_HANDLE;\n"
    "    uint64_t                    m_surfaceGen  = 0;",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    '#include "dxvk_presenter.h"',
    '#include "dxvk_presenter.h"\n\n'
    'extern "C" uint64_t hp_wsi_surface_gen(void);',
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    "    if (m_surface) {\n      vr = createSwapChain();",
    "    if (m_surface && m_surfaceGen != hp_wsi_surface_gen()) {\n"
    "      destroySurface();\n"
    "    }\n"
    "    if (m_surface) {\n      vr = createSwapChain();",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    "    if (!m_surface) {\n      vr = createSurface();",
    "    if (!m_surface) {\n      m_surfaceGen = hp_wsi_surface_gen();\n      vr = createSurface();",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    "  void Presenter::updateSwapChain() {\n    if (m_dirtySurface || m_dirtySwapchain) {",
    "  void Presenter::updateSwapChain() {\n"
    "    if (m_surface && m_surfaceGen != hp_wsi_surface_gen())\n"
    "      m_dirtySurface = true;\n"
    "    if (m_dirtySurface || m_dirtySwapchain) {",
    optional=True,
)

# 9. Android: ignore VK_SUBOPTIMAL_KHR (landscape preTransform mismatch) and cap swapchain image bloat
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (m_acquireStatus != VK_SUCCESS && m_swapchain)
      Logger::info(str::format("Presenter: Got ", m_acquireStatus, ", recreating swapchain"));

    // If the swap chain is out of date, recreate it and retry. It
    // is possible that we do not get a new swap chain here, e.g.
    // because the window is minimized.
    if (m_acquireStatus != VK_SUCCESS || !m_swapchain) {""",
    """    if (m_acquireStatus != VK_SUCCESS && m_acquireStatus != VK_SUBOPTIMAL_KHR && m_swapchain)
      Logger::info(str::format("Presenter: Got ", m_acquireStatus, ", recreating swapchain"));

    // On Android landscape surfaces, VK_SUBOPTIMAL_KHR is returned every frame due to
    // IDENTITY preTransform vs compositor rotation. Only recreate on actual errors.
    if ((m_acquireStatus != VK_SUCCESS && m_acquireStatus != VK_SUBOPTIMAL_KHR) || !m_swapchain) {""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (status == VK_SUCCESS) {
      PresenterSync& nextSync = m_semaphores.at(m_frameIndex);""",
    """    if (status == VK_SUCCESS || status == VK_SUBOPTIMAL_KHR) {
      PresenterSync& nextSync = m_semaphores.at(m_frameIndex);""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (status != VK_SUCCESS) {
      Logger::info(str::format("Presenter: Got ", status, ", recreating swapchain"));

      m_dirtySwapchain = true;
    }""",
    """    if (status != VK_SUCCESS && status != VK_SUBOPTIMAL_KHR) {
      Logger::info(str::format("Presenter: Got ", status, ", recreating swapchain"));

      m_dirtySwapchain = true;
    }""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    "    uint32_t count = options.minSwapchainLatency ? minImageCount : (minImageCount + 1);",
    "    uint32_t count = (options.minSwapchainLatency || minImageCount >= 3u) ? minImageCount : (minImageCount + 1);",
)

# 10. Android/ARM64: portable prefetch shim, 32 MiB chunk cap, AND thread-safety lock in import*Resource()
replace(
    "src/dxvk/dxvk_memory.cpp",
    "#include <xmmintrin.h>",
    "#if defined(__x86_64__) || defined(__i386__)\n#include <xmmintrin.h>\n#else\n#define _MM_HINT_T0 3\nstatic inline void _mm_prefetch(const char* p, int) { __builtin_prefetch(p, 0, 3); }\n#endif",
)
replace(
    "src/dxvk/dxvk_memory.cpp",
    "VkDeviceSize chunkSize = MaxChunkSize;",
    "VkDeviceSize chunkSize = 32u << 20;",
    optional=True,
)
replace(
    "src/dxvk/dxvk_memory.cpp",
    """  Rc<DxvkResourceAllocation> DxvkMemoryAllocator::importBufferResource(
    const VkBufferCreateInfo&         createInfo,
    const DxvkAllocationInfo&         allocationInfo,
    const DxvkBufferImportInfo&       importInfo) {
    Rc<DxvkResourceAllocation> allocation = m_allocationPool.create(this, nullptr);""",
    """  Rc<DxvkResourceAllocation> DxvkMemoryAllocator::importBufferResource(
    const VkBufferCreateInfo&         createInfo,
    const DxvkAllocationInfo&         allocationInfo,
    const DxvkBufferImportInfo&       importInfo) {
    std::unique_lock lock(m_mutex);
    Rc<DxvkResourceAllocation> allocation = m_allocationPool.create(this, nullptr);""",
)
replace(
    "src/dxvk/dxvk_memory.cpp",
    """  Rc<DxvkResourceAllocation> DxvkMemoryAllocator::importImageResource(
    const VkImageCreateInfo&          createInfo,
    const DxvkAllocationInfo&         allocationInfo,
          VkImage                     imageHandle) {
    Rc<DxvkResourceAllocation> allocation = m_allocationPool.create(this, nullptr);""",
    """  Rc<DxvkResourceAllocation> DxvkMemoryAllocator::importImageResource(
    const VkImageCreateInfo&          createInfo,
    const DxvkAllocationInfo&         allocationInfo,
          VkImage                     imageHandle) {
    std::unique_lock lock(m_mutex);
    Rc<DxvkResourceAllocation> allocation = m_allocationPool.create(this, nullptr);""",
)

# 11. Single shared library: avoid duplicate Logger::s_instance between d3d11_main and dxgi_main
replace(
    "src/dxgi/dxgi_main.cpp",
    '  Logger Logger::s_instance("dxgi.log");\n',
    '  // logger instance: see d3d11_main.cpp (single library)\n',
)

# 12. Quiet harmless stubbed EDID metadata warning
replace(
    "src/dxgi/dxgi_output.cpp",
    'Logger::err("DXGI: Failed to parse display metadata + colorimetry info, using blank.");',
    'Logger::info("DXGI: Using default display metadata on Android WSI.");',
)

# 13. Persistent on-disk VkPipelineCache for DXVK 2.6.9 (saves compiled GPU binaries across restarts)
replace(
    "src/dxvk/dxvk_device.h",
    """    void waitForIdle();
    
  private:""",
    """    void waitForIdle();

    VkPipelineCache hpPipelineCache() const { return m_hpPipeCache; }
    void saveHpPipelineCache();
    
  private:""",
)
replace(
    "src/dxvk/dxvk_device.h",
    """    Rc<vk::DeviceFn>            m_vkd;
    D3DKMT_HANDLE               m_kmtLocal = 0;""",
    """    Rc<vk::DeviceFn>            m_vkd;
    std::string                 m_hpPipeCachePath;
    uint64_t                    m_hpPipeCacheHash = 0;
    size_t                      m_hpPipeCacheSize = 0;
    bool                        m_hpPipeCacheSaved = false;
    VkPipelineCache             m_hpPipeCache = VK_NULL_HANDLE;
    D3DKMT_HANDLE               m_kmtLocal = 0;
    VkPipelineCache initHpPipelineCache(const Rc<vk::DeviceFn>& vkd,
        const void* cacheUuid, std::string& pathOut);""",
)
replace(
    "src/dxvk/dxvk_device.cpp",
    '#include "framepacer/dxvk_framepacer.h"\n',
    """#include "framepacer/dxvk_framepacer.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

extern "C" const char* hp_userdir(void);
extern "C" void hp_plugin_log_info(const char* line);
static dxvk::DxvkDevice* g_hpPipeCacheDev = nullptr;
static dxvk::mutex g_hpPipeCacheMu;
static uint64_t hpPipeCacheHash(const char* data, size_t size) {
  uint64_t h = 1469598103934665603ull;
  for (size_t i = 0; i < size; ++i) { h ^= static_cast<unsigned char>(data[i]); h *= 1099511628211ull; }
  return h;
}
extern "C" void hp_dxvk_save_pipeline_cache(void) {
  std::lock_guard<dxvk::mutex> lk(g_hpPipeCacheMu);
  if (g_hpPipeCacheDev) g_hpPipeCacheDev->saveHpPipelineCache();
}
""",
)
replace(
    "src/dxvk/dxvk_device.cpp",
    """    m_vkd               (vkd),
    m_debugFlags        (instance->debugFlags()),""",
    """    m_vkd               (vkd),
    m_hpPipeCache       (initHpPipelineCache(vkd, caps.getProperties().core.properties.pipelineCacheUUID, m_hpPipeCachePath)),
    m_debugFlags        (instance->debugFlags()),""",
)
replace(
    "src/dxvk/dxvk_device.cpp",
    """      else
        m_kmtLocal = create.hDevice;
    }

  }""",
    """      else
        m_kmtLocal = create.hDevice;
    }
    {
      std::lock_guard<dxvk::mutex> lk(g_hpPipeCacheMu);
      g_hpPipeCacheDev = this;
    }
  }

  static std::string hpPipeCacheDir() {
    const char* dir = std::getenv("DXVK_STATE_CACHE_PATH");
    if (dir && *dir) return std::string(dir);
    const char* u = hp_userdir();
    if (u && *u) return std::string(u) + "/dxvk269_cache";
    return std::string();
  }

  VkPipelineCache DxvkDevice::initHpPipelineCache(const Rc<vk::DeviceFn>& vkd,
      const void* cacheUuidArg, std::string& pathOut) {
    const uint8_t* cacheUuid = static_cast<const uint8_t*>(cacheUuidArg);
    char tag[2 * VK_UUID_SIZE + 1] = {};
    for (int i = 0; i < VK_UUID_SIZE; i++)
      std::snprintf(tag + 2 * i, 3, "%02x", cacheUuid ? cacheUuid[i] : 0);
    const std::string dir = hpPipeCacheDir();
    // Separate cache per driver (pipelineCacheUUID) and DXVK generation: the old shared
    // vk_pipeline.cache mixed 1.9.2 / 2.6.9 and Turnip / System Vulkan blobs.
    pathOut = dir.empty() ? std::string() : dir + "/vk_pipeline_269_" + tag + ".cache";
    std::vector<char> blob;
    size_t loadedBytes = 0;
    bool uuidMismatch = false;
    if (!pathOut.empty()) {
      FILE* f = std::fopen(pathOut.c_str(), "rb");
      if (f) {
        if (std::fseek(f, 0, SEEK_END) == 0) {
          long sz = std::ftell(f);
          if (sz > 0 && sz < (128l << 20)) {
            std::rewind(f);
            blob.resize(size_t(sz));
            if (std::fread(blob.data(), 1, blob.size(), f) != blob.size()) blob.clear();
          }
        }
        std::fclose(f);
      }
      // Verify the cache header as well: a copy/rename must never feed another driver's blob.
      if (!blob.empty()) {
        if (blob.size() < 32) {
          blob.clear();
          uuidMismatch = true;
        } else {
          uint32_t headerVersion = 0;
          std::memcpy(&headerVersion, blob.data() + 4, sizeof(headerVersion));
          if (headerVersion != VK_PIPELINE_CACHE_HEADER_VERSION_ONE ||
              !cacheUuid || std::memcmp(blob.data() + 16, cacheUuid, VK_UUID_SIZE) != 0) {
            blob.clear();
            uuidMismatch = true;
          }
        }
      }
      loadedBytes = blob.size();
    }
    VkPipelineCacheCreateInfo ci = { VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO };
    ci.initialDataSize = blob.size();
    ci.pInitialData = blob.empty() ? nullptr : blob.data();
    VkPipelineCache cache = VK_NULL_HANDLE;
    if (vkd->vkCreatePipelineCache(vkd->device(), &ci, nullptr, &cache) == VK_SUCCESS) {
      m_hpPipeCacheHash = blob.empty() ? 0 : hpPipeCacheHash(blob.data(), blob.size());
      m_hpPipeCacheSize = blob.size();
      m_hpPipeCacheSaved = !blob.empty();
      char line[640];
      std::snprintf(line, sizeof line,
          "DXVK-269: VkPipelineCache path=%s uuid=%s file_kib=%zu loaded_kib=%zu hash=%016llx%s",
          pathOut.empty() ? "(none)" : pathOut.c_str(), tag, loadedBytes / 1024,
          blob.size() / 1024, (unsigned long long)m_hpPipeCacheHash,
          uuidMismatch ? " (uuid mismatch, ignored)" : "");
      hp_plugin_log_info(line);
      return cache;
    }
    return VK_NULL_HANDLE;
  }

  void DxvkDevice::saveHpPipelineCache() {
    if (!m_hpPipeCache) return;
    if (m_hpPipeCachePath.empty()) return;
    size_t sz = 0;
    if (m_vkd->vkGetPipelineCacheData(m_vkd->device(), m_hpPipeCache, &sz, nullptr) != VK_SUCCESS || sz == 0)
      return;
    std::vector<char> blob;
    VkResult vr = VK_INCOMPLETE;
    for (int attempt = 0; attempt < 3 && vr == VK_INCOMPLETE; ++attempt) {
      blob.resize(sz);
      vr = m_vkd->vkGetPipelineCacheData(m_vkd->device(), m_hpPipeCache, &sz, blob.data());
    }
    if (vr != VK_SUCCESS || sz == 0) return;
    blob.resize(sz);
    const uint64_t hash = hpPipeCacheHash(blob.data(), blob.size());
    if (m_hpPipeCacheSaved && m_hpPipeCacheSize == blob.size() && m_hpPipeCacheHash == hash) {
      char line[384];
      std::snprintf(line, sizeof line,
          "DXVK-269: VkPipelineCache unchanged (%zu KiB) -> %s",
          sz / 1024, m_hpPipeCachePath.c_str());
      hp_plugin_log_info(line);
      return;
    }
    std::string tmp = m_hpPipeCachePath + ".tmp";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) return;
    const bool writeOk = (std::fwrite(blob.data(), 1, sz, f) == sz);
    const bool flushOk = (std::fflush(f) == 0);
    std::fclose(f);
    if (writeOk && flushOk) {
      if (std::rename(tmp.c_str(), m_hpPipeCachePath.c_str()) == 0) {
        m_hpPipeCacheHash = hash;
        m_hpPipeCacheSize = blob.size();
        m_hpPipeCacheSaved = true;
        char line[512];
        std::snprintf(line, sizeof line, "DXVK-269: VkPipelineCache saved (%zu KiB hash=%016llx) -> %s",
            sz / 1024, (unsigned long long)hash, m_hpPipeCachePath.c_str());
        hp_plugin_log_info(line);
      } else {
        std::remove(tmp.c_str());
      }
    } else {
      std::remove(tmp.c_str());
    }
  }""",
)
replace(
    "src/dxvk/dxvk_device.cpp",
    """    // Stop workers explicitly in order to prevent
    // access to structures that are being destroyed.
    m_objects.pipelineManager().stopWorkerThreads();
  }""",
    """    // Stop workers explicitly in order to prevent
    // access to structures that are being destroyed.
    m_objects.pipelineManager().stopWorkerThreads();

    {
      std::lock_guard<dxvk::mutex> lk(g_hpPipeCacheMu);
      if (g_hpPipeCacheDev == this) g_hpPipeCacheDev = nullptr;
    }
    saveHpPipelineCache();
    if (m_hpPipeCache) {
      m_vkd->vkDestroyPipelineCache(m_vkd->device(), m_hpPipeCache, nullptr);
      m_hpPipeCache = VK_NULL_HANDLE;
    }
  }""",
)
replace(
    "src/dxvk/dxvk_graphics.cpp",
    "vk->vkCreateGraphicsPipelines(vk->device(), VK_NULL_HANDLE, 1, &info, nullptr, &pipeline);",
    "vk->vkCreateGraphicsPipelines(vk->device(), m_device->hpPipelineCache(), 1, &info, nullptr, &pipeline);",
)
replace(
    "src/dxvk/dxvk_shader.cpp",
    "vk->vkCreateGraphicsPipelines(vk->device(), VK_NULL_HANDLE, 1, &info, nullptr, &pipeline);",
    "vk->vkCreateGraphicsPipelines(vk->device(), m_device->hpPipelineCache(), 1, &info, nullptr, &pipeline);",
)
replace(
    "src/dxvk/dxvk_shader.cpp",
    "vk->vkCreateComputePipelines(vk->device(), VK_NULL_HANDLE, 1, &info, nullptr, &pipeline);",
    "vk->vkCreateComputePipelines(vk->device(), m_device->hpPipelineCache(), 1, &info, nullptr, &pipeline);",
)
replace(
    "src/dxvk/dxvk_compute.cpp",
    """    VkResult vr = vk->vkCreateComputePipelines(vk->device(),
          VK_NULL_HANDLE, 1, &info, nullptr, &pipeline);""",
    """    VkResult vr = vk->vkCreateComputePipelines(vk->device(),
          m_device->hpPipelineCache(), 1, &info, nullptr, &pipeline);""",
)

# ZeroFG is confined to the 2.6.9 presenter. DXVK calls presentImage while
# holding its submission mutex; the bridge keeps that lock held until its
# worker has presented both outputs. No surface ownership is transferred.
replace("src/dxvk/dxvk_presenter.h", "#include <functional>", "#include <functional>\n#include <memory>\nclass RaccoonZeroFG;")
replace("src/dxvk/dxvk_presenter.h", "    Rc<DxvkDevice>              m_device;",
        "    std::unique_ptr<::RaccoonZeroFG> m_zeroFg;\n    Rc<DxvkDevice>              m_device;")
replace("src/dxvk/dxvk_presenter.cpp", '#include "dxvk_presenter.h"',
        '#include "dxvk_presenter.h"\n#include "raccoon_zerofg.h"\n#include "raccoon_fsr.h"\n#include "raccoon_viewport.h"\n#include <cstdlib>\n#include <cstring>')
replace("src/dxvk/dxvk_presenter.cpp",
        """    VkResult status = m_vkd->vkQueuePresentKHR(
      m_device->queues().graphics.queueHandle, &info);""",
        """    VkResult status;
    if (!m_zeroFg || !m_zeroFg->Present(info, m_imageIndex, status))
      status = m_vkd->vkQueuePresentKHR(m_device->queues().graphics.queueHandle, &info);
    else if (status >= 0)
      m_fgSlot = (m_fgSlot + 1u) % RaccoonZeroFG::ContextCount();""")
replace("src/dxvk/dxvk_presenter.cpp",
        "    m_presentMode = pickPresentMode(modes.size(), modes.data(), m_preferredSyncInterval);",
        """    m_presentMode = pickPresentMode(modes.size(), modes.data(), m_preferredSyncInterval);
    const auto& fgFeatures = m_device->features();
    if (RaccoonZeroFG::Requested()) {
      VkFormatProperties sf = {}, packed = {}, mask = {};
      m_vki->vkGetPhysicalDeviceFormatProperties(m_device->adapter()->handle(), surfaceFormat.format, &sf);
      m_vki->vkGetPhysicalDeviceFormatProperties(m_device->adapter()->handle(), VK_FORMAT_A2B10G10R10_UNORM_PACK32, &packed);
      m_vki->vkGetPhysicalDeviceFormatProperties(m_device->adapter()->handle(), VK_FORMAT_R8_UNORM, &mask);
      Logger::info(str::format("RaccoonZeroFG checks: refresh=", RaccoonZeroFG::RefreshAvailable(),
        " api=", m_device->properties().core.properties.apiVersion,
        " sync2=", fgFeatures.vk13.synchronization2,
        " extended=", fgFeatures.core.features.shaderStorageImageExtendedFormats,
        " actual=", imageExtent.width, "x", imageExtent.height,
        " preferred=", m_preferredExtent.width, "x", m_preferredExtent.height,
        " usage=", caps.surfaceCapabilities.supportedUsageFlags,
        " format=", uint32_t(surfaceFormat.format), " formatFeatures=", sf.optimalTilingFeatures,
        " packedFeatures=", packed.optimalTilingFeatures, " maskFeatures=", mask.optimalTilingFeatures));
    }
    bool fgCandidate = RaccoonZeroFG::Requested() && RaccoonZeroFG::RefreshAvailable()
      && m_device->properties().core.properties.apiVersion >= VK_API_VERSION_1_3
      && fgFeatures.vk13.synchronization2
      && fgFeatures.core.features.shaderStorageImageExtendedFormats
      && (caps.surfaceCapabilities.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
      && (surfaceFormat.format == VK_FORMAT_B8G8R8A8_UNORM
       || surfaceFormat.format == VK_FORMAT_R8G8B8A8_UNORM
       || surfaceFormat.format == VK_FORMAT_B8G8R8A8_SRGB
       || surfaceFormat.format == VK_FORMAT_R8G8B8A8_SRGB);
    if (fgCandidate) {
      auto has = [this](VkFormat format, VkFormatFeatureFlags flags) {
        VkFormatProperties props = {};
        m_vki->vkGetPhysicalDeviceFormatProperties(m_device->adapter()->handle(), format, &props);
        return (props.optimalTilingFeatures & flags) == flags;
      };
      fgCandidate = has(surfaceFormat.format, VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT)
        && has(VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT |
          VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
          VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT)
        && has(VK_FORMAT_R8_UNORM, VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT);
    }
    if (RaccoonZeroFG::Requested() && !fgCandidate)
      Logger::info("RaccoonZeroFG fallback: insufficient refresh, Vulkan features or surface format");
    if (fgCandidate) m_presentMode = VK_PRESENT_MODE_FIFO_KHR;""")
replace("src/dxvk/dxvk_presenter.cpp",
        """    std::vector<VkPresentModeKHR> compatibleModes;""",
        """    if (fgCandidate) dynamicModes = { VK_PRESENT_MODE_FIFO_KHR, VK_PRESENT_MODE_FIFO_KHR };
    std::vector<VkPresentModeKHR> compatibleModes;""")
replace("src/dxvk/dxvk_presenter.cpp",
        """    swapInfo.imageSharingMode       = VK_SHARING_MODE_EXCLUSIVE;""",
        """    if (fgCandidate) swapInfo.imageUsage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    swapInfo.imageSharingMode       = VK_SHARING_MODE_EXCLUSIVE;""")
replace("src/dxvk/dxvk_presenter.cpp",
        """    if ((status = m_vkd->vkCreateSwapchainKHR(m_vkd->device(), &swapInfo, nullptr, &m_swapchain))) {""",
        """    if (fgCandidate && (!maxImageCount || maxImageCount > minImageCount))
      swapInfo.minImageCount = std::max(swapInfo.minImageCount,
        maxImageCount ? std::min(maxImageCount, minImageCount + 2u) : minImageCount + 2u);
    status = m_vkd->vkCreateSwapchainKHR(m_vkd->device(), &swapInfo, nullptr, &m_swapchain);
    if (status != VK_SUCCESS && fgCandidate) {
      Logger::info("RaccoonZeroFG fallback: swapchain transfer source rejected");
      fgCandidate = false;
      swapInfo.imageUsage &= ~VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
      swapInfo.minImageCount = pickImageCount(minImageCount, maxImageCount);
      status = m_vkd->vkCreateSwapchainKHR(m_vkd->device(), &swapInfo, nullptr, &m_swapchain);
    }
    if (status != VK_SUCCESS) {""")
replace("src/dxvk/dxvk_presenter.cpp",
        "    // Create one set of semaphores per swap image, as well as a fence",
        """    if (fgCandidate) {
      const auto& q = m_device->queues().graphics;
      m_zeroFg = std::make_unique<::RaccoonZeroFG>(
        m_device->instance()->handle(), m_device->adapter()->handle(), m_vkd->device(),
        q.queueHandle, q.queueFamily, m_vki->getLoaderProc(),
        m_device->properties().core.properties.apiVersion,
        m_device->features().vk13.synchronization2,
        m_device->features().core.features.shaderStorageImageExtendedFormats,
        m_hasSwapchainMaintenance1);
      const char* hpFgOrder = std::getenv("RE2_FG_ORDER");
      const auto hpFgRect = raccoon_centered_aspect_rect(
        imageExtent.width, imageExtent.height, m_preferredExtent.width, m_preferredExtent.height,
        hpPreTransform, hpCurrentTransform);
      const bool hpZeroFirst = hpFgOrder && !std::strcmp(hpFgOrder, "zero_first") &&
        RaccoonFSR::Requested() && m_preferredExtent.width && m_preferredExtent.height &&
        m_preferredExtent.width <= imageExtent.width && m_preferredExtent.height <= imageExtent.height &&
        (hpFgRect.width > m_preferredExtent.width || hpFgRect.height > m_preferredExtent.height);
      VkExtent2D hpFgSource = hpZeroFirst ? m_preferredExtent : imageExtent;
      m_zeroFg->Configure(m_swapchain, imageExtent, surfaceFormat.format, images, hpFgSource,
        uint32_t(hpPreTransform), uint32_t(hpCurrentTransform));
      Logger::info(str::format("RaccoonZeroFG swapchain images=", images.size(),
        " extent=", imageExtent.width, "x", imageExtent.height,
        " sourceExtent=", hpFgSource.width, "x", hpFgSource.height,
        " dstRect=", hpFgRect.x, ",", hpFgRect.y, " ", hpFgRect.width, "x", hpFgRect.height,
        " preTransform=", uint32_t(hpPreTransform), " currentTransform=", uint32_t(hpCurrentTransform),
        " order=", hpZeroFirst ? "zero_first" : "fsr_first",
        " contexts=", RaccoonZeroFG::ContextCount()));
    }

    // Create one set of semaphores per swap image, as well as a fence""")
replace("src/dxvk/dxvk_presenter.cpp",
        "    swapInfo.preTransform           = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;",
        """    // The Android buffer is already in display orientation (ANativeWindow geometry is set from
    // the calculated output rect); keep IDENTITY preTransform and pass both transforms to the
    // shared viewport helper so any real pre-rotation still produces a centered letterboxed rect.
    const VkSurfaceTransformFlagBitsKHR hpCurrentTransform = caps.surfaceCapabilities.currentTransform;
    const VkSurfaceTransformFlagBitsKHR hpPreTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    swapInfo.preTransform           = hpPreTransform;""")
replace("src/dxvk/dxvk_presenter.cpp",
        "    // Without present fence support, waiting for the queue or device to go idle",
        """    if (m_zeroFg) {
      m_device->waitForIdle();
      m_zeroFg.reset();
    }
    // Without present fence support, waiting for the queue or device to go idle""")
# Enable the optional storage feature only when ZeroFG was requested.
replace("src/dxvk/dxvk_device_info.cpp", "#include <algorithm>", "#include <algorithm>\n#include <cstdlib>\n#include <cstring>")
replace("src/dxvk/dxvk_device_info.cpp",
        "  std::vector<DxvkDeviceCapabilities::FeatureEntry> DxvkDeviceCapabilities::getFeatureList() {",
        "  std::vector<DxvkDeviceCapabilities::FeatureEntry> DxvkDeviceCapabilities::getFeatureList() {")
p = dst / "src/dxvk/dxvk_device_info.cpp"
t = p.read_text()
start = t.index("  std::vector<DxvkDeviceCapabilities::FeatureEntry> DxvkDeviceCapabilities::getFeatureList()")
end = t.index("    #undef ENABLE_FEATURE", start)
section = t[start:end].replace("    return {{", "    std::vector<FeatureEntry> result = {{", 1)
section += '''    const char* fg = std::getenv("RE2_ZEROFG");
    if (fg && !std::strcmp(fg, "1"))
      result.push_back(ENABLE_FEATURE(core.features, shaderStorageImageExtendedFormats, false));
    return result;

'''
p.write_text(t[:start] + section + t[end:])


# Keep one presentation job in flight while DXVK submits the next game's work.
replace("src/dxvk/dxvk_presenter.h", "    VkResult presentImage(", """
    void drainZeroFg(std::function<void(bool)> lock);
    VkResult presentImage(""")
replace("src/dxvk/dxvk_presenter.h", "    std::unique_ptr<::RaccoonZeroFG> m_zeroFg;", """
    std::unique_ptr<::RaccoonZeroFG> m_zeroFg;
    struct {
      VkPresentIdKHR id;
      VkPresentId2KHR id2;
      VkSwapchainPresentFenceInfoKHR fence;
      VkSwapchainPresentModeInfoKHR mode;
      VkPresentModeKHR value;
      uint64_t frame;
      PresenterSync* sync = nullptr;
    } m_fgJobs[3];
    unsigned m_fgSlot = 0;
    bool m_fgAsync = false;""")
replace("src/dxvk/dxvk_queue.cpp", "        std::lock_guard<dxvk::mutex> lock(m_mutexQueue);", """
        if (entry.present.presenter != nullptr && entry.submit.cmdList == nullptr)
          entry.present.presenter->drainZeroFg([this](bool acquire) {
            if (acquire) lockDeviceQueue();
            else unlockDeviceQueue();
          });
        std::lock_guard<dxvk::mutex> lock(m_mutexQueue);""")
replace("src/dxvk/dxvk_presenter.cpp", "  VkResult Presenter::presentImage(", """
  void Presenter::drainZeroFg(std::function<void(bool)> lock) {
    if (!m_zeroFg || !m_hasSwapchainMaintenance1 || m_hasPresentWait) return;
    if (!m_fgAsync) {
      m_zeroFg->EnableAsync(std::move(lock));
      m_fgAsync = true;
      Logger::info("RaccoonZeroFG async present enabled");
    }
    VkResult vr = m_zeroFg->Drain();
    if (vr < 0) {
      Logger::err(str::format("ZeroFG deferred present failed: ", vr));
      if (m_fgJobs[m_fgSlot].sync && (vr == VK_ERROR_DEVICE_LOST || vr == VK_ERROR_OUT_OF_HOST_MEMORY ||
          vr == VK_ERROR_OUT_OF_DEVICE_MEMORY)) m_fgJobs[m_fgSlot].sync->fenceSignaled = false;
      std::lock_guard guard(m_surfaceMutex);
      m_dirtySwapchain = true;
    }
  }

  VkResult Presenter::presentImage(""")
for typ,name,field in [("VkPresentIdKHR","presentId","id"),("VkPresentId2KHR","presentId2","id2"),
                       ("VkSwapchainPresentFenceInfoKHR","fenceInfo","fence"),("VkSwapchainPresentModeInfoKHR","modeInfo","mode")]:
    replace("src/dxvk/dxvk_presenter.cpp", f"    {typ} {name} = ", f"    auto& {name} = m_fgJobs[m_fgSlot].{field};\n    {name} = ")
replace("src/dxvk/dxvk_presenter.cpp", "    presentId.pPresentIds   = &frameId;", """    m_fgJobs[m_fgSlot].frame = frameId;
    m_fgJobs[m_fgSlot].sync = &currSync;
    presentId.pPresentIds   = &m_fgJobs[m_fgSlot].frame;""")
replace("src/dxvk/dxvk_presenter.cpp","presentId2.pPresentIds  = &frameId;", "presentId2.pPresentIds  = &m_fgJobs[m_fgSlot].frame;")
replace("src/dxvk/dxvk_presenter.cpp","modeInfo.pPresentModes  = &m_presentMode;", """m_fgJobs[m_fgSlot].value = m_presentMode;
    modeInfo.pPresentModes  = &m_fgJobs[m_fgSlot].value;""")
replace("src/dxvk/dxvk_presenter.cpp", "    if (status == VK_SUCCESS || status == VK_SUBOPTIMAL_KHR) {\n      PresenterSync& nextSync", """    if (!m_fgAsync && (status == VK_SUCCESS || status == VK_SUBOPTIMAL_KHR)) {
      PresenterSync& nextSync""")
replace("src/dxvk/dxvk_presenter.cpp", "    if (m_zeroFg) {\n      m_device->waitForIdle();", """    if (m_zeroFg) {
      auto vr = m_zeroFg->Drain(true);
      if (vr == VK_ERROR_DEVICE_LOST || vr == VK_ERROR_OUT_OF_HOST_MEMORY ||
          vr == VK_ERROR_OUT_OF_DEVICE_MEMORY) {
        for (auto& job : m_fgJobs) if (job.sync) job.sync->fenceSignaled = false;
      }
      m_fgAsync = false;
      for (auto& job : m_fgJobs) job.sync = nullptr;
      m_fgSlot = 0;
      m_device->waitForIdle();""")

replace("src/dxvk/dxvk_presenter.cpp", '      m_acquireStatus = m_vkd->vkAcquireNextImageKHR(m_vkd->device(),', """      auto acquireStart = std::chrono::steady_clock::now();
      m_acquireStatus = m_vkd->vkAcquireNextImageKHR(m_vkd->device(),""")
replace("src/dxvk/dxvk_presenter.cpp", '        sync.acquire, VK_NULL_HANDLE, &m_imageIndex);', """        sync.acquire, VK_NULL_HANDLE, &m_imageIndex);
      if (m_zeroFg) {
        static thread_local uint64_t ns = 0, samples = 0;
        ns += std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now()-acquireStart).count();
        if (++samples == 150) {
          Logger::info(str::format("RaccoonZeroFG real acquire avg ms=", double(ns)/150000000.0));
          ns = samples = 0;
        }
      }""")
replace("src/d3d11/d3d11_device.cpp", "    D3D11_TEXTURE2D_DESC1 desc;\n    desc.Width          = pDesc->Width;", """    if (pDesc->Width >= 500 && pDesc->Height >= 300 &&
        (pDesc->BindFlags & (D3D11_BIND_RENDER_TARGET | D3D11_BIND_DEPTH_STENCIL))) {
      static std::atomic<unsigned> samples{0};
      if (samples.fetch_add(1) < 400)
        Logger::info(str::format("RE2 target ", pDesc->Width, "x", pDesc->Height, " fmt=", uint32_t(pDesc->Format), " flags=", pDesc->BindFlags));
    }
    D3D11_TEXTURE2D_DESC1 desc;
    desc.Width          = pDesc->Width;""")

# Temporary diagnostics for render-target size, viewport, scissor and OMSetRenderTargets.
replace("src/d3d11/d3d11_device.cpp",
        "      *ppRTView = ref(new D3D11RenderTargetView(this, pResource, &desc));\n      return S_OK;",
        """      *ppRTView = ref(new D3D11RenderTargetView(this, pResource, &desc));
      if (resourceDesc.Dim == D3D11_RESOURCE_DIMENSION_TEXTURE2D) {
        auto hpTex = GetCommonTexture(pResource);
        const D3D11_COMMON_TEXTURE_DESC* td = hpTex ? hpTex->Desc() : nullptr;
        static std::atomic<unsigned> hpRtvLogs{0};
        if (td)
          hpDiagRegisterView(uintptr_t(*ppRTView), td->Width, td->Height, uint32_t(td->Format));
        if (td && td->Width >= 500 && td->Height >= 300 && hpRtvLogs.fetch_add(1) < 500)
          Logger::info(str::format("RE2 rtv ptr=", uint64_t(uintptr_t(*ppRTView)),
            " ", td->Width, "x", td->Height, " fmt=", uint32_t(td->Format)));
      }
      return S_OK;""")
replace("src/d3d11/d3d11_device.cpp",
        "      *ppDepthStencilView = ref(new D3D11DepthStencilView(this, pResource, &desc));\n      return S_OK;",
        """      *ppDepthStencilView = ref(new D3D11DepthStencilView(this, pResource, &desc));
      if (resourceDesc.Dim == D3D11_RESOURCE_DIMENSION_TEXTURE2D) {
        auto hpTex = GetCommonTexture(pResource);
        const D3D11_COMMON_TEXTURE_DESC* td = hpTex ? hpTex->Desc() : nullptr;
        static std::atomic<unsigned> hpDsvLogs{0};
        if (td)
          hpDiagRegisterView(uintptr_t(*ppDepthStencilView), td->Width, td->Height, uint32_t(td->Format));
        if (td && td->Width >= 500 && td->Height >= 300 && hpDsvLogs.fetch_add(1) < 500)
          Logger::info(str::format("RE2 dsv ptr=", uint64_t(uintptr_t(*ppDepthStencilView)),
            " ", td->Width, "x", td->Height, " fmt=", uint32_t(td->Format)));
      }
      return S_OK;""")
replace("src/d3d11/d3d11_context.cpp",
        """      m_state.rs.viewports[i] = pViewports[i];
    }

    if (dirty)
      ApplyViewportState();
  }""",
        """      m_state.rs.viewports[i] = pViewports[i];
    }

    if (dirty) {
      if (NumViewports) {
        g_hpDiag.vpW.store(int32_t(pViewports[0].Width));
        g_hpDiag.vpH.store(int32_t(pViewports[0].Height));
        g_hpDiag.vpX.store(int32_t(pViewports[0].TopLeftX));
        g_hpDiag.vpY.store(int32_t(pViewports[0].TopLeftY));
        static unsigned hpVpLogs = 0;
        if (hpVpLogs++ < 400)
          Logger::info(str::format("RE2 viewport ", int32_t(pViewports[0].Width), "x",
            int32_t(pViewports[0].Height), " at ", int32_t(pViewports[0].TopLeftX),
            ",", int32_t(pViewports[0].TopLeftY)));
      }
      ApplyViewportState();
    }
  }""")
replace("src/d3d11/d3d11_context.cpp",
        """    if (dirty && m_state.rs.state && m_state.rs.state->Desc().ScissorEnable)
      ApplyViewportState();
  }""",
        """    if (dirty && m_state.rs.state && m_state.rs.state->Desc().ScissorEnable) {
      if (NumRects) {
        g_hpDiag.scL.store(int32_t(pRects[0].left));
        g_hpDiag.scT.store(int32_t(pRects[0].top));
        g_hpDiag.scR.store(int32_t(pRects[0].right));
        g_hpDiag.scB.store(int32_t(pRects[0].bottom));
        static unsigned hpScissorLogs = 0;
        if (hpScissorLogs++ < 400)
          Logger::info(str::format("RE2 scissor ", int32_t(pRects[0].left), ",",
            int32_t(pRects[0].top), "..", int32_t(pRects[0].right), ",",
            int32_t(pRects[0].bottom)));
      }
      ApplyViewportState();
    }
  }""")
replace("src/d3d11/d3d11_context.cpp",
        """    SetRenderTargetsAndUnorderedAccessViews(
      NumViews, ppRenderTargetViews, pDepthStencilView,
      NumViews, 0, nullptr, nullptr);
  }""",
        """    SetRenderTargetsAndUnorderedAccessViews(
      NumViews, ppRenderTargetViews, pDepthStencilView,
      NumViews, 0, nullptr, nullptr);
    static unsigned hpOmLogs = 0;
    if (NumViews && hpOmLogs++ < 400)
      Logger::info(str::format("RE2 om rtv0=", uint64_t(uintptr_t(ppRenderTargetViews ? ppRenderTargetViews[0] : nullptr)),
        " dsv=", uint64_t(uintptr_t(pDepthStencilView)), " views=", NumViews));
  }""")

# Log slow shader translation in the existing DXVK log when telemetry is enabled.
replace("src/d3d11/d3d11_device.cpp", "    HRESULT hr = m_shaderModules.GetShaderModule(this,", """    auto shaderStart = std::chrono::steady_clock::now();
    HRESULT hr = m_shaderModules.GetShaderModule(this,""")
replace("src/d3d11/d3d11_device.cpp", "      &commonShader);\n\n    if (FAILED(hr))", """      &commonShader);
    auto shaderEnd = std::chrono::steady_clock::now();
    auto shaderNs = std::chrono::duration_cast<std::chrono::nanoseconds>(shaderEnd - shaderStart).count();
    const char* trace = std::getenv("W64_PROF");
    if (trace && std::strcmp(trace, "0") && shaderNs >= 10000000)
      Logger::info(str::format("[shader-slow] mono_ns=", std::chrono::duration_cast<std::chrono::nanoseconds>(shaderEnd.time_since_epoch()).count(),
        " ms=", double(shaderNs) / 1e6, " stage=", uint32_t(ShaderStage), " bytes=", BytecodeLength));

    if (FAILED(hr))""")

# FSR 1.0 output-layer upscaler: C++ module + swapchain blitter hook.
replace("src/dxvk/dxvk_cmdlist.h",
        "    void setTrackingId(uint64_t id) {\n      m_trackingId = id;\n    }\n\n  private:",
        "    void setTrackingId(uint64_t id) {\n      m_trackingId = id;\n    }\n\n"
        "    VkCommandBuffer hpGetCmdBuffer() const { return getCmdBuffer(); }\n\n  private:")
replace("src/dxvk/dxvk_swapchain_blitter.h", '#include "./hud/dxvk_hud.h"',
        '#include "./hud/dxvk_hud.h"\n#include <memory>\nclass RaccoonFSR;')
replace("src/dxvk/dxvk_swapchain_blitter.cpp", '#include "dxvk_swapchain_blitter.h"',
        '#include "dxvk_swapchain_blitter.h"\n#include "../d3d11/hp_diag.h"\nextern "C" int hp_zerofg_raw_ready(void);')
replace("src/dxvk/dxvk_swapchain_blitter.cpp", "namespace dxvk {", """namespace dxvk {
  namespace {
  // Hardware Vulkan timestamp timer around the swapchain-blitter FSR compute pass
  // (D: FSR -> ZeroFG). ZeroFG's own timestamps cover E (ZeroFG -> FSR).
  struct HpFsrGpuTimer {
    static constexpr int Slots = 8;
    VkDevice dev = VK_NULL_HANDLE;
    VkQueryPool pool = VK_NULL_HANDLE;
    PFN_vkCmdResetQueryPool resetFn = nullptr;
    PFN_vkCmdWriteTimestamp writeFn = nullptr;
    PFN_vkGetQueryPoolResults getFn = nullptr;
    double tsMs = 0.0;
    bool pending[Slots] = {};
    int active = -1;
    int nextSlot = 0;
    uint64_t calls = 0, measured = 0;
    double totalMs = 0.0, winMs = 0.0;
    uint64_t winCount = 0;
    uint64_t lastLogNs = 0;
    bool unavailable = false;
    bool ensure(DxvkDevice* device) {
      if (pool) return true;
      if (unavailable || !device) return false;
      VkInstance inst = device->instance()->handle();
      VkPhysicalDevice phys = device->adapter()->handle();
      dev = device->vkd()->device();
      auto gipa = device->instance()->vki()->getLoaderProc();
      auto getProps = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
      auto getFams = (PFN_vkGetPhysicalDeviceQueueFamilyProperties)gipa(inst, "vkGetPhysicalDeviceQueueFamilyProperties");
      auto create = (PFN_vkCreateQueryPool)gipa(inst, "vkCreateQueryPool");
      resetFn = (PFN_vkCmdResetQueryPool)gipa(inst, "vkCmdResetQueryPool");
      writeFn = (PFN_vkCmdWriteTimestamp)gipa(inst, "vkCmdWriteTimestamp");
      getFn = (PFN_vkGetQueryPoolResults)gipa(inst, "vkGetQueryPoolResults");
      if (!getProps || !getFams || !create || !resetFn || !writeFn || !getFn) {
        unavailable = true; return false;
      }
      VkPhysicalDeviceProperties props{};
      getProps(phys, &props);
      uint32_t n = 1;
      VkQueueFamilyProperties one{};
      getFams(phys, &n, &one);
      uint32_t famIdx = device->queues().graphics.queueFamily;
      VkQueueFamilyProperties fam{};
      if (n > 1) {
        std::vector<VkQueueFamilyProperties> all(n);
        getFams(phys, &n, all.data());
        if (famIdx >= n) { unavailable = true; return false; }
        fam = all[famIdx];
      } else {
        if (famIdx != 0) { unavailable = true; return false; }
        fam = one;
      }
      if (!fam.timestampValidBits || props.limits.timestampPeriod <= 0.0f) {
        unavailable = true; return false;
      }
      VkQueryPoolCreateInfo qi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
      qi.queryType = VK_QUERY_TYPE_TIMESTAMP;
      qi.queryCount = uint32_t(Slots * 2);
      if (create(dev, &qi, nullptr, &pool) != VK_SUCCESS) {
        pool = VK_NULL_HANDLE; unavailable = true; return false;
      }
      tsMs = double(props.limits.timestampPeriod) * 1e-6;
      Logger::info("RaccoonFSR gpu timer: Vulkan timestamps enabled");
      return true;
    }
    void pollOne(int i) {
      if (!pending[i]) return;
      uint64_t q[2] = {};
      VkResult r = getFn(dev, pool, uint32_t(i * 2), 2, sizeof(q), q, sizeof(uint64_t),
        VK_QUERY_RESULT_64_BIT);
      if (r == VK_SUCCESS) {
        const double d = q[1] > q[0] ? double(q[1] - q[0]) * tsMs : 0.0;
        totalMs += d; ++measured; winMs += d; ++winCount;
        pending[i] = false;
      }
    }
    void begin(VkCommandBuffer cmd, DxvkDevice* device) {
      active = -1;
      if (!ensure(device) || !cmd) return;
      for (int i = 0; i < Slots; ++i) if (pending[i]) pollOne(i);
      int i = nextSlot;
      nextSlot = (nextSlot + 1) % Slots;
      if (pending[i]) return;
      resetFn(cmd, pool, uint32_t(i * 2), 2);
      writeFn(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, pool, uint32_t(i * 2));
      active = i;
      ++calls;
    }
    void end(VkCommandBuffer cmd) {
      if (active < 0) return;
      writeFn(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, pool, uint32_t(active * 2 + 1));
      pending[active] = true;
      active = -1;
      for (int i = 0; i < Slots; ++i) if (pending[i]) pollOne(i);
    }
    double windowAvgMs() const { return winCount ? winMs / double(winCount) : 0.0; }
    double windowTotalMs() const { return winMs; }
    uint64_t windowCount() const { return winCount; }
    void resetWindow() { winMs = 0.0; winCount = 0; }
    uint64_t totalCalls() const { return calls; }
    uint64_t totalMeasured() const { return measured; }
    double totalMsSum() const { return totalMs; }
  };
  HpFsrGpuTimer g_hpFsrTimer;
  }
""")
replace("src/d3d11/d3d11_context.cpp", '#include "d3d11_context.h"',
        '#include "d3d11_context.h"\n#include "hp_diag.h"')
replace("src/d3d11/d3d11_device.cpp", '#include "d3d11_device.h"',
        '#include "d3d11_device.h"\n#include "hp_diag.h"')
replace("src/dxvk/hud/dxvk_hud_item.cpp", '#include "dxvk_hud_item.h"',
        '#include "dxvk_hud_item.h"\n#include "../../d3d11/hp_diag.h"')
replace("src/dxvk/dxvk_swapchain_blitter.h", "    Rc<DxvkDevice>      m_device;",
        "    std::unique_ptr<::RaccoonFSR> m_hpFsr;\n"
        "    Rc<DxvkImage>       m_hpFsrImage;\n"
        "    Rc<DxvkImageView>   m_hpFsrView;\n"
        "    VkExtent2D          m_hpFsrExtent = { };\n"
        "    Rc<DxvkDevice>      m_device;")
replace("src/dxvk/dxvk_swapchain_blitter.cpp", '#include "dxvk_swapchain_blitter.h"',
        '#include "dxvk_swapchain_blitter.h"\n#include "raccoon_fsr.h"\n#include "raccoon_viewport.h"\n#include "thermal_probe.h"\n#include <cstdlib>\n#include <cstring>')
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        """    // Fix up default present areas if necessary
    if (!dstRect.extent.width || !dstRect.extent.height) {
      dstRect.offset = { 0, 0 };
      dstRect.extent = {
        dstView->image()->info().extent.width,
        dstView->image()->info().extent.height };
    }

    if (!srcRect.extent.width || !srcRect.extent.height) {
      srcRect.offset = { 0, 0 };
      srcRect.extent = {
        srcView->image()->info().extent.width,
        srcView->image()->info().extent.height };
    }""",
        """    // Fix up default present areas if necessary
    if (!srcRect.extent.width || !srcRect.extent.height) {
      srcRect.offset = { 0, 0 };
      srcRect.extent = {
        srcView->image()->info().extent.width,
        srcView->image()->info().extent.height };
    }
    const auto hpFsrCfg = ::RaccoonFSR::Config();
    const char* hpZeroFgEnv = std::getenv("RE2_ZEROFG");
    const bool hpZeroFg = hpZeroFgEnv && !std::strcmp(hpZeroFgEnv, "1");
    bool hpRawStage = false;
    if (!dstRect.extent.width || !dstRect.extent.height) {
      // Unified centered dstRect: preserves input proportions, letterboxes with black bars.
      const auto hpVr = raccoon_centered_aspect_rect(
        dstView->image()->info().extent.width, dstView->image()->info().extent.height,
        srcRect.extent.width, srcRect.extent.height);
      dstRect.offset = { hpVr.x, hpVr.y };
      dstRect.extent = { hpVr.width, hpVr.height };
    }
    if (hpFsrCfg.requested() && hpZeroFg && hp_zerofg_raw_ready() &&
        srcView->image()->info().sampleCount == VK_SAMPLE_COUNT_1_BIT) {
      const auto se = srcView->image()->info().extent;
      const auto de = dstView->image()->info().extent;
      if (se.width && se.height && se.width <= de.width && se.height <= de.height &&
          (se.width < de.width || se.height < de.height)) {
        hpRawStage = true;
        dstRect.offset = { 0, 0 };
        dstRect.extent = { se.width, se.height };
      }
    }""")
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        "    if (m_hud && composite)\n      renderHudImage(ctx, dstView->mipLevelExtent(0));",
        "    if (m_hud && composite && !hpRawStage)\n      renderHudImage(ctx, dstView->mipLevelExtent(0));")
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        "    VkImageMemoryBarrier2 barrier = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2 };",
        """    Rc<DxvkImageView> hpDrawSrc = srcView;
    VkRect2D hpDrawSrcRect = srcRect;
    const bool hpFsrUpscale = srcRect.extent.width && srcRect.extent.height &&
      srcRect.extent.width <= dstRect.extent.width &&
      srcRect.extent.height <= dstRect.extent.height &&
      (srcRect.extent.width < dstRect.extent.width || srcRect.extent.height < dstRect.extent.height);
    int hpFsrState = 0;
    const char* hpFsrWhy = "off";
    const int hpFsrMode = int(hpFsrCfg.mode);
    const VkFormat hpFsrSrcFmt = srcView->image()->info().format;
    const VkFormat hpFsrDstFmt = dstView->image()->info().format;
    g_hpDiag.bbW.store(srcView->image()->info().extent.width);
    g_hpDiag.bbH.store(srcView->image()->info().extent.height);
    g_hpDiag.outW.store(dstView->image()->info().extent.width);
    g_hpDiag.outH.store(dstView->image()->info().extent.height);
    if (!hpFsrCfg.requested()) {
      hpFsrState = 0; hpFsrWhy = "off";
    } else if (hpRawStage) {
      hpFsrState = 6; hpFsrWhy = "raw-stage";
    } else if (!hpFsrUpscale) {
      hpFsrState = 5; hpFsrWhy = "not-upscale";
    } else if (srcView->image()->info().sampleCount != VK_SAMPLE_COUNT_1_BIT) {
      hpFsrState = 7; hpFsrWhy = "msaa";
    } else {
      const VkFormat hpSrcFormat = hpFsrSrcFmt;
      const VkFormat hpDstFormat = hpFsrDstFmt;
      const VkColorSpaceKHR hpSrcSpace = srcView->image()->info().colorSpace;
      const VkColorSpaceKHR hpDstSpace = dstView->image()->info().colorSpace;
      const bool hpSrcSrgb = lookupFormatInfo(hpSrcFormat)->flags.test(DxvkFormatFlag::ColorSpaceSrgb);
      const bool hpSrcSpaceOk = hpSrcSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        || hpSrcSpace == VK_COLOR_SPACE_MAX_ENUM_KHR;
      const bool hpDstSpaceOk = hpDstSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        || hpDstSpace == VK_COLOR_SPACE_MAX_ENUM_KHR;
      const bool hpDstFormatOk = hpDstFormat == VK_FORMAT_B8G8R8A8_UNORM
        || hpDstFormat == VK_FORMAT_R8G8B8A8_UNORM
        || hpDstFormat == VK_FORMAT_B8G8R8A8_SRGB
        || hpDstFormat == VK_FORMAT_R8G8B8A8_SRGB;
      const VkColorSpaceKHR hpEffSrcSpace = hpSrcSpace == VK_COLOR_SPACE_MAX_ENUM_KHR
        ? VK_COLOR_SPACE_SRGB_NONLINEAR_KHR : hpSrcSpace;
      const bool hpFmtOk = ::RaccoonFSR::IsSupportedFormat(hpSrcFormat)
        && hpDstFormatOk
        && !hpSrcSrgb
        && hpSrcSpaceOk && hpDstSpaceOk
        && dstRect.extent.width && dstRect.extent.height;
      if (!hpFmtOk) {
        hpFsrState = 2; hpFsrWhy = "format";
      } else {
        if (!m_hpFsr) {
          m_hpFsr.reset(new ::RaccoonFSR());
          if (!m_hpFsr->Init(m_device->instance()->handle(), m_device->adapter()->handle(),
              m_device->vkd()->device(), m_device->instance()->vki()->getLoaderProc(), "2.6.9"))
            m_hpFsr.reset();
        }
        if (m_hpFsr && m_hpFsr->Ready()) {
          if (m_hpFsrImage == nullptr || m_hpFsrExtent.width != dstRect.extent.width ||
              m_hpFsrExtent.height != dstRect.extent.height) {
            DxvkImageCreateInfo ii = { };
            ii.type = VK_IMAGE_TYPE_2D; ii.format = VK_FORMAT_R8G8B8A8_UNORM;
            ii.sampleCount = VK_SAMPLE_COUNT_1_BIT;
            ii.extent = { dstRect.extent.width, dstRect.extent.height, 1u };
            ii.numLayers = 1u; ii.mipLevels = 1u;
            ii.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
            ii.stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            ii.access = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT;
            ii.tiling = VK_IMAGE_TILING_OPTIMAL; ii.layout = VK_IMAGE_LAYOUT_GENERAL;
            ii.colorSpace = hpEffSrcSpace;
            ii.debugName = "RaccoonFSR output";
            m_hpFsrImage = m_device->createImage(ii, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            DxvkImageViewKey vi = { };
            vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.usage = VK_IMAGE_USAGE_SAMPLED_BIT;
            vi.format = VK_FORMAT_R8G8B8A8_UNORM; vi.aspects = VK_IMAGE_ASPECT_COLOR_BIT;
            vi.mipIndex = 0u; vi.mipCount = 1u; vi.layerIndex = 0u; vi.layerCount = 1u;
            m_hpFsrView = m_hpFsrImage->createView(vi);
            m_hpFsrExtent = dstRect.extent;
          }
          const VkExtent3D hpSE = srcView->image()->info().extent;
          const VkExtent2D hpResExt = { hpSE.width, hpSE.height };
          VkCommandBuffer hpCmd = ctx.cmd->hpGetCmdBuffer();
          g_hpFsrTimer.begin(hpCmd, m_device.ptr());
          const bool hpFsrOk = m_hpFsr->Process(hpCmd,
              srcView->image()->handle(), srcView->handle(), hpSrcFormat,
              hpResExt, srcRect.extent, srcView->image()->info().layout,
              m_hpFsrImage->handle(), m_hpFsrView->handle(), dstRect.extent);
          g_hpFsrTimer.end(hpCmd);
          if (hpFsrOk) {
            hpDrawSrc = m_hpFsrView;
            hpDrawSrcRect.offset = { 0, 0 };
            hpDrawSrcRect.extent = dstRect.extent;
            hpFsrState = 1; hpFsrWhy = "active";
          } else {
            hpFsrState = 4; hpFsrWhy = "process-failed";
          }
        } else {
          hpFsrState = 3; hpFsrWhy = "init-failed";
        }
      }
    }
    {
      static int hpLastState = -2, hpLastMode = -1;
      static uint32_t hpLastSw = 0, hpLastSh = 0, hpLastDw = 0, hpLastDh = 0;
      static int32_t hpLastSx = 0, hpLastSy = 0, hpLastDx = 0, hpLastDy = 0;
      static uint32_t hpLastSf = 0, hpLastDf = 0;
      static const char* hpLastWhy = "";
      static uint64_t hpFrames = 0, hpActive = 0, hpFallback = 0, hpByState[8] = { };
      static auto hpT0 = std::chrono::steady_clock::now();
      ++hpFrames;
      if (hpFsrState == 1) ++hpActive; else if (hpFsrState >= 2) ++hpFallback;
      if (hpFsrState >= 0 && hpFsrState < 8) ++hpByState[hpFsrState];
      g_hpDiag.fsrState.store(uint32_t(hpFsrState));
      g_hpDiag.fsrSrcW.store(srcRect.extent.width);
      g_hpDiag.fsrSrcH.store(srcRect.extent.height);
      g_hpDiag.fsrDstW.store(dstRect.extent.width);
      g_hpDiag.fsrDstH.store(dstRect.extent.height);
      if (hpFsrState != hpLastState || hpFsrMode != hpLastMode ||
          srcRect.extent.width != hpLastSw || srcRect.extent.height != hpLastSh ||
          dstRect.extent.width != hpLastDw || dstRect.extent.height != hpLastDh ||
          srcRect.offset.x != hpLastSx || srcRect.offset.y != hpLastSy ||
          dstRect.offset.x != hpLastDx || dstRect.offset.y != hpLastDy ||
          uint32_t(hpFsrSrcFmt) != hpLastSf || uint32_t(hpFsrDstFmt) != hpLastDf) {
        hpLastState = hpFsrState; hpLastMode = hpFsrMode;
        hpLastSw = srcRect.extent.width; hpLastSh = srcRect.extent.height;
        hpLastDw = dstRect.extent.width; hpLastDh = dstRect.extent.height;
        hpLastSx = srcRect.offset.x; hpLastSy = srcRect.offset.y;
        hpLastDx = dstRect.offset.x; hpLastDy = dstRect.offset.y;
        hpLastSf = uint32_t(hpFsrSrcFmt); hpLastDf = uint32_t(hpFsrDstFmt); hpLastWhy = hpFsrWhy;
        Logger::info(str::format((hpFsrState == 1 ? "RaccoonFSR active: " : "RaccoonFSR change: "),
          "state=", hpFsrState, " reason=", hpFsrWhy, " mode=", hpFsrMode,
          " src=", srcRect.extent.width, "x", srcRect.extent.height,
          " dst=", dstRect.extent.width, "x", dstRect.extent.height,
          " srcFmt=", uint32_t(hpFsrSrcFmt), " dstFmt=", uint32_t(hpFsrDstFmt),
          " srcRect=", srcRect.offset.x, ",", srcRect.offset.y,
          " dstRect=", dstRect.offset.x, ",", dstRect.offset.y,
          " srcExtent=", srcView->image()->info().extent.width, "x", srcView->image()->info().extent.height,
          " dstExtent=", dstView->image()->info().extent.width, "x", dstView->image()->info().extent.height));
      }
      (void) hpLastWhy;
      auto hpNow = std::chrono::steady_clock::now();
      if (hpFrames && std::chrono::duration_cast<std::chrono::milliseconds>(hpNow - hpT0).count() >= 5000) {
        char hpTherm[128];
        hp_thermal_suffix(hpTherm, sizeof hpTherm);
        const double hpGpuPassMs = g_hpFsrTimer.windowAvgMs();
        const double hpGpuPerRealMs = hpFrames ? g_hpFsrTimer.windowTotalMs() / double(hpFrames) : 0.0;
        const uint64_t hpGpuPasses = g_hpFsrTimer.windowCount();
        Logger::info(str::format("RaccoonFSR stats: frames=", hpFrames, " active=", hpActive,
          " fallback=", hpFallback, " off=", hpByState[0], " fmtFail=", hpByState[2],
          " initFail=", hpByState[3], " procFail=", hpByState[4], " notUpscale=", hpByState[5],
          " rawStage=", hpByState[6], " msaa=", hpByState[7], " state=", hpFsrState,
          " reason=", hpFsrWhy, " mode=", hpFsrMode,
          " src=", srcRect.extent.width, "x", srcRect.extent.height,
          " dst=", dstRect.extent.width, "x", dstRect.extent.height,
          " srcFmt=", uint32_t(hpFsrSrcFmt), " dstFmt=", uint32_t(hpFsrDstFmt),
          " srcRect=", srcRect.offset.x, ",", srcRect.offset.y,
          " dstRect=", dstRect.offset.x, ",", dstRect.offset.y,
          " gpu_fsr_ms=", hpGpuPassMs, " gpu_fsr_per_real_frame_ms=", hpGpuPerRealMs,
          " gpu_fsr_passes=", hpGpuPasses, " gpu_fsr_total_ms=", g_hpFsrTimer.totalMsSum(),
          " | ", hpTherm));
        g_hpFsrTimer.resetWindow();
        hpFrames = hpActive = hpFallback = 0;
        for (int i = 0; i < 8; i++) hpByState[i] = 0;
        hpT0 = hpNow;
      }
    }

    VkImageMemoryBarrier2 barrier = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2 };""")
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        "    if (srcRect.extent != dstRect.extent)\n      attachmentInfo.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;",
        """    if (hpRawStage || dstRect.offset.x || dstRect.offset.y ||
        dstRect.extent.width != dstExtent.width || dstRect.extent.height != dstExtent.height ||
        srcRect.extent != dstRect.extent) {
      attachmentInfo.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
      attachmentInfo.clearValue.color.float32[0] = 0.0f;
      attachmentInfo.clearValue.color.float32[1] = 0.0f;
      attachmentInfo.clearValue.color.float32[2] = 0.0f;
      attachmentInfo.clearValue.color.float32[3] = 1.0f;
    }""")
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        "    performDraw(ctx, dstView, dstRect,\n      srcView, srcRect, composite);",
        "    performDraw(ctx, dstView, dstRect,\n      hpDrawSrc, hpDrawSrcRect, composite);")
replace("src/dxvk/dxvk_swapchain_blitter.cpp",
        "    if (!composite) {\n      if (m_hud)",
        "    if (!composite && !hpRawStage) {\n      if (m_hud)")

# ---------------------------------------------------------------------------
# Measured D3D11 resource diagnostics + HUD line (never desired values: every
# field below is filled from actual D3D11 view bindings / viewport / scissor
# and the actual present source extent).
# ---------------------------------------------------------------------------
replace("src/d3d11/d3d11_context.cpp",
        "      m_state.om.maxRtv = NumRTVs;",
        """      m_state.om.maxRtv = NumRTVs;
      {
        uint32_t hpW = 0, hpH = 0, hpF = 0;
        if (NumRTVs && ppRenderTargetViews && ppRenderTargetViews[0] &&
            hpDiagLookupView(uintptr_t(ppRenderTargetViews[0]), &hpW, &hpH, &hpF)) {
          g_hpDiag.rtW.store(hpW); g_hpDiag.rtH.store(hpH); g_hpDiag.rtFmt.store(hpF);
          uint32_t hpNW = 0, hpNH = 0, hpNF = 0;
          if (NumRTVs >= 2 && ppRenderTargetViews[1] &&
              hpDiagLookupView(uintptr_t(ppRenderTargetViews[1]), &hpNW, &hpNH, &hpNF)) {
            g_hpDiag.gbW.store(hpW); g_hpDiag.gbH.store(hpH); g_hpDiag.gbN.store(NumRTVs);
          }
          uint32_t hpBBW = g_hpDiag.bbW.load(std::memory_order_relaxed);
          uint32_t hpBBH = g_hpDiag.bbH.load(std::memory_order_relaxed);
          if (hpBBW && hpBBH) {
            if (hpW < hpBBW || hpH < hpBBH) {
              g_hpDiag.postW.store(hpW); g_hpDiag.postH.store(hpH);
            } else if (hpW == hpBBW && hpH == hpBBH && (hpF == 28 || hpF == 87)) {
              g_hpDiag.uiW.store(hpW); g_hpDiag.uiH.store(hpH);
            }
          }
        }
        uint32_t hpDW = 0, hpDH = 0, hpDF = 0;
        if (pDepthStencilView &&
            hpDiagLookupView(uintptr_t(pDepthStencilView), &hpDW, &hpDH, &hpDF)) {
          g_hpDiag.dsW.store(hpDW); g_hpDiag.dsH.store(hpDH);
        }
      }""")

replace("src/dxvk/hud/dxvk_hud_item.cpp",
        """    renderer.drawText(16, position, 0xff4040ffu, "FPS:");
    renderer.drawText(16, { position.x + 60, position.y },
      0xffffffffu, m_frameRate);

    position.y += 8;
    return position;
  }""",
        """    renderer.drawText(16, position, 0xff4040ffu, "FPS:");
    renderer.drawText(16, { position.x + 60, position.y },
      0xffffffffu, m_frameRate);

    position.y += 8;
    position.y += 16;
    renderer.drawText(16, position, 0xff80ff80u, hpDiagHudLine1());
    position.y += 16;
    renderer.drawText(16, position, 0xff80ff80u, hpDiagHudLine2());
    position.y += 8;
    return position;
  }""")

(dst / "src/d3d11/hp_diag.h").write_text("""#pragma once

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>

struct HpViewEntry {
  uintptr_t ptr; uint32_t w, h, fmt;
};

inline HpViewEntry g_hpViews[1024];
inline int g_hpViewCount = 0;
inline std::mutex g_hpViewMu;

struct HpDiagState {
  std::atomic<uint32_t> bbW{0}, bbH{0}, outW{0}, outH{0};
  std::atomic<uint32_t> rtW{0}, rtH{0}, rtFmt{0};
  std::atomic<uint32_t> dsW{0}, dsH{0};
  std::atomic<uint32_t> gbW{0}, gbH{0}, gbN{0};
  std::atomic<uint32_t> postW{0}, postH{0};
  std::atomic<uint32_t> uiW{0}, uiH{0};
  std::atomic<int32_t> vpW{0}, vpH{0}, vpX{0}, vpY{0};
  std::atomic<int32_t> scL{0}, scT{0}, scR{0}, scB{0};
  std::atomic<uint32_t> fsrState{0}, fsrSrcW{0}, fsrSrcH{0}, fsrDstW{0}, fsrDstH{0};
};

inline HpDiagState g_hpDiag;

inline void hpDiagRegisterView(uintptr_t ptr, uint32_t w, uint32_t h, uint32_t fmt) {
  if (!ptr || !w || !h) return;
  std::lock_guard<std::mutex> lock(g_hpViewMu);
  for (int i = 0; i < g_hpViewCount; i++) {
    if (g_hpViews[i].ptr == ptr) { g_hpViews[i].w = w; g_hpViews[i].h = h; g_hpViews[i].fmt = fmt; return; }
  }
  if (g_hpViewCount < 1024) {
    HpViewEntry e; e.ptr = ptr; e.w = w; e.h = h; e.fmt = fmt;
    g_hpViews[g_hpViewCount++] = e;
  } else {
    uintptr_t slot = (ptr >> 4) % 1024;
    HpViewEntry e; e.ptr = ptr; e.w = w; e.h = h; e.fmt = fmt;
    g_hpViews[slot] = e;
  }
}

inline bool hpDiagLookupView(uintptr_t ptr, uint32_t* w, uint32_t* h, uint32_t* fmt) {
  if (!ptr) return false;
  std::lock_guard<std::mutex> lock(g_hpViewMu);
  for (int i = 0; i < g_hpViewCount; i++) {
    if (g_hpViews[i].ptr == ptr) {
      if (w) *w = g_hpViews[i].w;
      if (h) *h = g_hpViews[i].h;
      if (fmt) *fmt = g_hpViews[i].fmt;
      return true;
    }
  }
  return false;
}

inline uint32_t hpDiagU32(const std::atomic<uint32_t>& v) { return v.load(std::memory_order_relaxed); }
inline int32_t hpDiagI32(const std::atomic<int32_t>& v) { return v.load(std::memory_order_relaxed); }

inline std::string hpDiagHudLine1() {
  char b[240];
  std::snprintf(b, sizeof b, "Measured: RT %ux%u f%u | DS %ux%u | MRT %ux%u x%u | POST %ux%u | UI %ux%u",
    hpDiagU32(g_hpDiag.rtW), hpDiagU32(g_hpDiag.rtH), hpDiagU32(g_hpDiag.rtFmt),
    hpDiagU32(g_hpDiag.dsW), hpDiagU32(g_hpDiag.dsH),
    hpDiagU32(g_hpDiag.gbW), hpDiagU32(g_hpDiag.gbH), hpDiagU32(g_hpDiag.gbN),
    hpDiagU32(g_hpDiag.postW), hpDiagU32(g_hpDiag.postH),
    hpDiagU32(g_hpDiag.uiW), hpDiagU32(g_hpDiag.uiH));
  return std::string(b);
}

inline std::string hpDiagHudLine2() {
  char b[260];
  std::snprintf(b, sizeof b, "Measured: BB %ux%u | OUT %ux%u | VP %dx%d | SC %d,%d..%d,%d | FSR s%u %ux%u->%ux%u",
    hpDiagU32(g_hpDiag.bbW), hpDiagU32(g_hpDiag.bbH),
    hpDiagU32(g_hpDiag.outW), hpDiagU32(g_hpDiag.outH),
    hpDiagI32(g_hpDiag.vpW), hpDiagI32(g_hpDiag.vpH),
    hpDiagI32(g_hpDiag.scL), hpDiagI32(g_hpDiag.scT),
    hpDiagI32(g_hpDiag.scR), hpDiagI32(g_hpDiag.scB),
    hpDiagU32(g_hpDiag.fsrState),
    hpDiagU32(g_hpDiag.fsrSrcW), hpDiagU32(g_hpDiag.fsrSrcH),
    hpDiagU32(g_hpDiag.fsrDstW), hpDiagU32(g_hpDiag.fsrDstH));
  return std::string(b);
}
""")

# ---------------------------------------------------------------------------
# Startup driver extension diagnostics (read-only, nothing is enabled here):
# log actual driver support for present-timing / WSI extensions requested by
# the stability package (Turnip v27.0.0 / System Vulkan).
# ---------------------------------------------------------------------------
replace(
    "src/dxvk/dxvk_device_info.cpp",
    '#include "dxvk_limits.h"\n',
    '#include "dxvk_limits.h"\n#include <cstdio>\nextern "C" void hp_plugin_log_info(const char* line);\n',
)
replace(
    "src/dxvk/dxvk_device_info.cpp",
    """    // Order extensions by name to accelerate lookup
    std::sort(extensions.begin(), extensions.end(), vk::SortExtension());
""",
    """    // Order extensions by name to accelerate lookup
    std::sort(extensions.begin(), extensions.end(), vk::SortExtension());

    {
      VkPhysicalDeviceDriverProperties hpDrv = { };
      hpDrv.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
      VkPhysicalDeviceProperties2 hpProps = { };
      hpProps.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
      hpProps.pNext = &hpDrv;
      vk->vkGetPhysicalDeviceProperties2(adapter, &hpProps);
      auto hpHasExt = [&extensions](const char* name) {
        return std::any_of(extensions.begin(), extensions.end(),
          [name](const VkExtensionProperties& e) {
            return std::strcmp(e.extensionName, name) == 0;
          });
      };
      char hpLine[768];
      std::snprintf(hpLine, sizeof hpLine,
        "DXVK-269: vk-ext driver=%s info=%s device=%s api=%u.%u.%u | "
        "VK_EXT_present_timing=%d VK_KHR_present_id2=%d "
        "VK_KHR_swapchain_maintenance1=%d VK_GOOGLE_display_timing=%d",
        hpDrv.driverName, hpDrv.driverInfo, hpProps.properties.deviceName,
        VK_API_VERSION_MAJOR(hpProps.properties.apiVersion),
        VK_API_VERSION_MINOR(hpProps.properties.apiVersion),
        VK_API_VERSION_PATCH(hpProps.properties.apiVersion),
        hpHasExt("VK_EXT_present_timing") ? 1 : 0,
        hpHasExt("VK_KHR_present_id2") ? 1 : 0,
        hpHasExt("VK_KHR_swapchain_maintenance1") ? 1 : 0,
        hpHasExt("VK_GOOGLE_display_timing") ? 1 : 0);
      hp_plugin_log_info(hpLine);
    }
""",
)

# ---------------------------------------------------------------------------
# Phase 2: WSI present timing (VK_EXT_present_timing + VK_KHR_present_id2,
# fallback VK_GOOGLE_display_timing) and optional swapchain maintenance1.
# Runtime switches:
#   RE2_PRESENT_TIMING=off|auto    (default auto; off = synthetic anchor path)
#   RE2_WSI_MAINTENANCE1=off|auto  (default auto)
# ---------------------------------------------------------------------------
replace(
    "src/dxvk/dxvk_device_info.h",
    "    VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT          extSwapchainMaintenance1        = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SWAPCHAIN_MAINTENANCE_1_FEATURES_EXT };\n",
    "    VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT          extSwapchainMaintenance1        = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SWAPCHAIN_MAINTENANCE_1_FEATURES_EXT };\n"
    "    VkPhysicalDevicePresentTimingFeaturesEXT                  extPresentTiming                = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_TIMING_FEATURES_EXT };\n"
    "    VkBool32                                                  googleDisplayTiming             = VK_FALSE;\n"
    "    VkBool32                                                  khrCalibratedTimestampsHp       = VK_FALSE;\n",
)
replace(
    "src/dxvk/dxvk_device_info.h",
    "    VkExtensionProperties khrPipelineLibrary                = vk::makeExtension(VK_KHR_PIPELINE_LIBRARY_EXTENSION_NAME);\n",
    "    VkExtensionProperties khrPipelineLibrary                = vk::makeExtension(VK_KHR_PIPELINE_LIBRARY_EXTENSION_NAME);\n"
    "    VkExtensionProperties extPresentTiming                  = vk::makeExtension(VK_EXT_PRESENT_TIMING_EXTENSION_NAME);\n"
    "    VkExtensionProperties googleDisplayTiming               = vk::makeExtension(VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);\n"
    "    VkExtensionProperties khrCalibratedTimestampsHp         = vk::makeExtension(VK_KHR_CALIBRATED_TIMESTAMPS_EXTENSION_NAME);\n",
)
replace(
    "src/dxvk/dxvk_device_info.cpp",
    "    HANDLE_EXT(extPageableDeviceLocalMemory);      \\\n    HANDLE_EXT(extRobustness2);",
    "    HANDLE_EXT(extPageableDeviceLocalMemory);      \\\n"
    "    HANDLE_EXT(extPresentTiming);                  \\\n"
    "    HANDLE_EXT(googleDisplayTiming);               \\\n"
    "    HANDLE_EXT(extRobustness2);",
)
replace(
    "src/dxvk/dxvk_device_info.cpp",
    """      /* HDR metadata */
      ENABLE_EXT(extHdrMetadata, false),
""",
    """      /* HDR metadata */
      ENABLE_EXT(extHdrMetadata, false),

      /* Present timing and WSI timing diagnostics (RE2_PRESENT_TIMING=off|auto) */
      ENABLE_EXT_FEATURE(extPresentTiming, presentTiming, false),
      ENABLE_EXT_FEATURE(extPresentTiming, presentAtAbsoluteTime, false),
      ENABLE_EXT_FEATURE(extPresentTiming, presentAtRelativeTime, false),
      ENABLE_EXT(googleDisplayTiming, false),
""",
)
replace(
    "src/dxvk/dxvk_device_info.cpp",
    """    // Ensure we only enable one of present_id or present_id_2. Prefer the
    // older versions of the present_id/wait extensions since the newer ones
    // cause issues with external layers and apparently some Wayland setups
    // on Mesa for unknown reasons.
    if (m_featuresSupported.khrPresentId.presentId)
      m_featuresSupported.khrPresentId2.presentId2 = VK_FALSE;

    // Sanitize features with other feature dependencies
    if (!m_featuresSupported.khrPresentId2.presentId2)
      m_featuresSupported.khrPresentWait2.presentWait2 = VK_FALSE;

    if (!m_featuresSupported.khrPresentId.presentId)
      m_featuresSupported.khrPresentWait.presentWait = VK_FALSE;

    if (!m_featuresSupported.khrPresentId.presentId
     && !m_featuresSupported.khrPresentId2.presentId2)
      m_featuresSupported.nvLowLatency2 = VK_FALSE;

    // Unless we're on an Nvidia driver where these extensions are known to be broken
    if (m_properties.vk12.driverID == VK_DRIVER_ID_NVIDIA_PROPRIETARY && m_properties.driverVersion >= Version(535u, 0u, 0u)) {
      m_featuresSupported.khrPresentId.presentId = VK_FALSE;
      m_featuresSupported.khrPresentWait.presentWait = VK_FALSE;
    }
""",
    """    // Phase 2 WSI switches (RE2_PRESENT_TIMING=off|auto, RE2_WSI_MAINTENANCE1=off|auto).
    {
      const char* hpTimingEnv = std::getenv("RE2_PRESENT_TIMING");
      const bool hpTimingOff = hpTimingEnv && (!std::strcmp(hpTimingEnv, "off") ||
          !std::strcmp(hpTimingEnv, "0") || !std::strcmp(hpTimingEnv, "false"));
      const char* hpM1Env = std::getenv("RE2_WSI_MAINTENANCE1");
      const bool hpM1Off = hpM1Env && (!std::strcmp(hpM1Env, "off") ||
          !std::strcmp(hpM1Env, "0") || !std::strcmp(hpM1Env, "false"));
      if (hpM1Off) {
        m_featuresSupported.khrSwapchainMaintenance1.swapchainMaintenance1 = VK_FALSE;
        m_featuresSupported.extSwapchainMaintenance1.swapchainMaintenance1 = VK_FALSE;
      }
      if (hpTimingOff) {
        m_featuresSupported.extPresentTiming.presentTiming = VK_FALSE;
        m_featuresSupported.extPresentTiming.presentAtAbsoluteTime = VK_FALSE;
        m_featuresSupported.extPresentTiming.presentAtRelativeTime = VK_FALSE;
        m_featuresSupported.googleDisplayTiming = VK_FALSE;
      }
      // Present timing requires VK_KHR_present_id2. Keep DXVK's present-wait thread off
      // in that mode so ZeroFG keeps its maintenance1-based async present path.
      const bool hpTimingWanted = !hpTimingOff
        && m_featuresSupported.extPresentTiming.presentTiming
        && m_featuresSupported.khrPresentId2.presentId2;
      if (hpTimingWanted) {
        m_featuresSupported.khrPresentId.presentId = VK_FALSE;
        m_featuresSupported.khrPresentWait.presentWait = VK_FALSE;
        m_featuresSupported.khrPresentWait2.presentWait2 = VK_FALSE;
      } else if (m_featuresSupported.khrPresentId.presentId) {
        m_featuresSupported.khrPresentId2.presentId2 = VK_FALSE;
      }
    }

    // Sanitize features with other feature dependencies
    if (!m_featuresSupported.khrPresentId2.presentId2)
      m_featuresSupported.khrPresentWait2.presentWait2 = VK_FALSE;

    if (!m_featuresSupported.khrPresentId.presentId)
      m_featuresSupported.khrPresentWait.presentWait = VK_FALSE;

    if (!m_featuresSupported.khrPresentId.presentId
     && !m_featuresSupported.khrPresentId2.presentId2)
      m_featuresSupported.nvLowLatency2 = VK_FALSE;

    // Unless we're on an Nvidia driver where these extensions are known to be broken
    if (m_properties.vk12.driverID == VK_DRIVER_ID_NVIDIA_PROPRIETARY && m_properties.driverVersion >= Version(535u, 0u, 0u)) {
      m_featuresSupported.khrPresentId.presentId = VK_FALSE;
      m_featuresSupported.khrPresentWait.presentWait = VK_FALSE;
    }
""",
)
replace(
    "src/dxvk/dxvk_presenter.h",
    "    bool                        m_hasSwapchainMaintenance1 = false;\n",
    "    bool                        m_hasSwapchainMaintenance1 = false;\n"
    "    int                         m_presentTimingMode = 0;\n"
    "    uint32_t                    m_presentTimingStages = 0;\n",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    "extern \"C\" uint64_t hp_wsi_surface_gen(void);\n",
    "#include <cstdio>\nextern \"C\" uint64_t hp_wsi_surface_gen(void);\nextern \"C\" void hp_plugin_log_info(const char* line);\n",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    VkSurfaceCapabilitiesPresentWait2KHR presentWait2Caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_PRESENT_WAIT_2_KHR };
    VkSurfaceCapabilitiesPresentId2KHR presentId2Caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_PRESENT_ID_2_KHR };

    VkSurfaceCapabilities2KHR caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_2_KHR };

    if (m_device->features().khrPresentId2.presentId2) {
      presentId2Caps.pNext = std::exchange(caps.pNext, &presentId2Caps);

      if (m_device->features().khrPresentWait2.presentWait2)
        presentWait2Caps.pNext = std::exchange(caps.pNext, &presentWait2Caps);
    }
""",
    """    VkSurfaceCapabilitiesPresentWait2KHR presentWait2Caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_PRESENT_WAIT_2_KHR };
    VkSurfaceCapabilitiesPresentId2KHR presentId2Caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_PRESENT_ID_2_KHR };
    VkPresentTimingSurfaceCapabilitiesEXT presentTimingCaps = { VK_STRUCTURE_TYPE_PRESENT_TIMING_SURFACE_CAPABILITIES_EXT };

    VkSurfaceCapabilities2KHR caps = { VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_2_KHR };

    if (m_device->features().khrPresentId2.presentId2) {
      presentId2Caps.pNext = std::exchange(caps.pNext, &presentId2Caps);

      if (m_device->features().khrPresentWait2.presentWait2)
        presentWait2Caps.pNext = std::exchange(caps.pNext, &presentWait2Caps);
    }

    if (m_device->features().extPresentTiming.presentTiming)
      presentTimingCaps.pNext = std::exchange(caps.pNext, &presentTimingCaps);
""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (status) {
      Logger::err(str::format("Presenter: Failed to get surface capabilities: ", status));
      return status;
    }

    // Select image extent based on current surface capabilities, and return
""",
    """    if (status) {
      Logger::err(str::format("Presenter: Failed to get surface capabilities: ", status));
      return status;
    }

    // Choose the present-timing backend from actual device features and VkSurfaceKHR capabilities.
    {
      const char* hpTimingEnv = std::getenv("RE2_PRESENT_TIMING");
      const bool hpTimingOff = hpTimingEnv && (!std::strcmp(hpTimingEnv, "off") ||
          !std::strcmp(hpTimingEnv, "0") || !std::strcmp(hpTimingEnv, "false"));
      const auto& hpFeat = m_device->features();
      const bool hpExtFeat = hpFeat.extPresentTiming.presentTiming != VK_FALSE;
      const bool hpAbsFeat = hpFeat.extPresentTiming.presentAtAbsoluteTime != VK_FALSE;
      const bool hpId2Feat = hpFeat.khrPresentId2.presentId2 != VK_FALSE;
      bool hpExtReady = !hpTimingOff && hpExtFeat && hpAbsFeat && hpId2Feat
        && m_device->instance()->extensions().khrGetSurfaceCapabilities2.specVersion
        && presentTimingCaps.presentTimingSupported && presentTimingCaps.presentAtAbsoluteTimeSupported
        && presentId2Caps.presentId2Supported;
      uint32_t hpStages = 0;
      if (hpExtReady) {
        hpStages = uint32_t(presentTimingCaps.presentStageQueries) &
          uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT |
                   VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT |
                   VK_PRESENT_STAGE_REQUEST_DEQUEUED_BIT_EXT |
                   VK_PRESENT_STAGE_QUEUE_OPERATIONS_END_BIT_EXT);
        if (!(hpStages & uint32_t(VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_VISIBLE_BIT_EXT |
                                  VK_PRESENT_STAGE_IMAGE_FIRST_PIXEL_OUT_BIT_EXT)))
          hpExtReady = false;
      }
      const bool hpGoogle = !hpTimingOff && hpFeat.googleDisplayTiming != VK_FALSE;
      m_presentTimingMode = hpExtReady ? 1 : (hpGoogle ? 2 : 0);
      m_presentTimingStages = hpStages;
      char hpLine[768];
      std::snprintf(hpLine, sizeof hpLine,
        "RaccoonWSI: present_timing env=%s | feat(presentTiming=%d abs=%d rel=%d presentId2=%d presentWait=%d presentWait2=%d google=%d calibrated=%d maintenance1=%d) "
        "| surface(presentTiming=%d abs=%d rel=%d stages=%#x presentId2=%d) | selected=%s stages=%#x",
        hpTimingEnv && *hpTimingEnv ? hpTimingEnv : "auto",
        hpExtFeat ? 1 : 0, hpAbsFeat ? 1 : 0,
        hpFeat.extPresentTiming.presentAtRelativeTime ? 1 : 0, hpId2Feat ? 1 : 0,
        hpFeat.khrPresentWait.presentWait ? 1 : 0, hpFeat.khrPresentWait2.presentWait2 ? 1 : 0,
        hpFeat.googleDisplayTiming ? 1 : 0, hpFeat.extCalibratedTimestamps ? 1 : 0,
        m_hasSwapchainMaintenance1 ? 1 : 0,
        presentTimingCaps.presentTimingSupported ? 1 : 0,
        presentTimingCaps.presentAtAbsoluteTimeSupported ? 1 : 0,
        presentTimingCaps.presentAtRelativeTimeSupported ? 1 : 0,
        uint32_t(presentTimingCaps.presentStageQueries),
        presentId2Caps.presentId2Supported ? 1 : 0,
        m_presentTimingMode == 1 ? "ext_present_timing" : (m_presentTimingMode == 2 ? "google_display_timing" : "synthetic"),
        hpStages);
      hp_plugin_log_info(hpLine);
    }

    // Select image extent based on current surface capabilities, and return
""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (presentId2Caps.presentId2Supported)
      swapInfo.flags |= VK_SWAPCHAIN_CREATE_PRESENT_ID_2_BIT_KHR;
""",
    """    if (presentId2Caps.presentId2Supported)
      swapInfo.flags |= VK_SWAPCHAIN_CREATE_PRESENT_ID_2_BIT_KHR;

    if (m_presentTimingMode == 1)
      swapInfo.flags |= VK_SWAPCHAIN_CREATE_PRESENT_TIMING_BIT_EXT;
""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """      m_zeroFg->Configure(m_swapchain, imageExtent, surfaceFormat.format, images, hpFgSource,
        uint32_t(hpPreTransform), uint32_t(hpCurrentTransform));
""",
    """      m_zeroFg->Configure(m_swapchain, imageExtent, surfaceFormat.format, images, hpFgSource,
        uint32_t(hpPreTransform), uint32_t(hpCurrentTransform),
        m_presentTimingMode, m_presentTimingStages);
""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    if (frameId && m_hasPresentId) {
      if (m_device->features().khrPresentId2.presentId2)
        presentId2.pNext = const_cast<void*>(std::exchange(info.pNext, &presentId2));
""",
    """    if (frameId && m_hasPresentId && (!m_zeroFg || m_presentTimingMode == 0)) {
      if (m_device->features().khrPresentId2.presentId2)
        presentId2.pNext = const_cast<void*>(std::exchange(info.pNext, &presentId2));
""",
)
replace(
    "src/dxvk/dxvk_presenter.cpp",
    """    m_hasPresentId = false;
    m_hasPresentWait = false;
  }
""",
    """    m_hasPresentId = false;
    m_hasPresentWait = false;
    m_presentTimingMode = 0;
    m_presentTimingStages = 0;
  }
""",
)

# Record SHA256 of prepare_269.py for incremental builds
sha = hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest()
(dst / "PREPARE_269_SHA256").write_text(sha + "\n")
print(f"[dxvk-269] prepared {dst} cleanly (sha={sha[:12]})")
