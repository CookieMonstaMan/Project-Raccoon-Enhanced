// Thermal / battery probes shared by the DXVK plugins (hp_d3d11, FSR, ZeroFG).
//
// - thermal status: AThermal_getCurrentThermalStatus (API 30+, via dlsym).
// - thermal headroom: AThermal_getThermalHeadroom (API 31+): value >= 0 where 1.0 is
//   the SEVERE (status 3) throttling threshold; polled at most once per 10 seconds
//   under a mutex (forecastSeconds = 10). Returns NAN if the symbol is missing, the
//   manager cannot be acquired, or the platform returns NaN/-inf.
// - battery temperature: readable thermal zone named "battery"/"batt" (OnePlus exposes
//   /sys/class/thermal/thermal_zone102 type=battery), falling back to
//   /sys/class/power_supply/battery/temp. Returns NAN when unavailable.
//
// All state lives in inline functions (C++17 ODR) so every translation unit in one
// plugin DSO shares a single manager/cache.
#pragma once
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#if defined(__ANDROID__)
#include <dirent.h>
#include <dlfcn.h>
#include <time.h>
#endif

inline int64_t hp_thermal_mono_ns() {
#if defined(__ANDROID__) || defined(__linux__)
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return int64_t(ts.tv_sec) * 1000000000LL + int64_t(ts.tv_nsec);
#else
  return 0;
#endif
}

inline int hp_thermal_status() {
#if defined(__ANDROID__)
  using AcquireFn = void* (*)();
  using StatusFn = int (*)(void*);
  static std::mutex mu;
  static AcquireFn acquire = nullptr;
  static StatusFn status = nullptr;
  static void* manager = nullptr;
  static bool tried = false;
  std::lock_guard<std::mutex> lk(mu);
  if (!tried) {
    tried = true;
    acquire = reinterpret_cast<AcquireFn>(dlsym(RTLD_DEFAULT, "AThermal_acquireManager"));
    status = reinterpret_cast<StatusFn>(dlsym(RTLD_DEFAULT, "AThermal_getCurrentThermalStatus"));
    if (acquire) manager = acquire();
  }
  if (status && manager) return status(manager);
#endif
  return -1;
}

inline float hp_thermal_headroom() {
#if defined(__ANDROID__)
  using AcquireFn = void* (*)();
  using HeadroomFn = float (*)(void*, int);
  struct State {
    std::mutex mu;
    bool tried = false;
    bool haveValue = false;
    HeadroomFn fn = nullptr;
    void* manager = nullptr;
    float value = NAN;
    int64_t lastNs = 0;
  };
  static State s;
  std::lock_guard<std::mutex> lk(s.mu);
  if (!s.tried) {
    s.tried = true;
    s.fn = reinterpret_cast<HeadroomFn>(dlsym(RTLD_DEFAULT, "AThermal_getThermalHeadroom"));
    auto acquire = reinterpret_cast<AcquireFn>(dlsym(RTLD_DEFAULT, "AThermal_acquireManager"));
    if (acquire) s.manager = acquire();
    s.haveValue = true;
    s.value = NAN;
    s.lastNs = 0;
  }
  const int64_t now = hp_thermal_mono_ns();
  const bool due = !s.lastNs || (now - s.lastNs >= 10000000000LL);
  if (s.fn && s.manager && due) {
    const float v = s.fn(s.manager, 10);
    s.lastNs = now;
    s.value = (std::isfinite(v) && v >= 0.0f) ? v : NAN;
  }
  return s.value;
#else
  return NAN;
#endif
}

inline float hp_battery_temp_c() {
#if defined(__ANDROID__)
  static std::mutex mu;
  static bool scanned = false;
  static char path[256] = {};
  std::lock_guard<std::mutex> lk(mu);
  if (!scanned) {
    scanned = true;
    DIR* d = opendir("/sys/class/thermal");
    if (d) {
      struct dirent* e;
      char p[256], buf[96];
      while ((e = readdir(d)) != nullptr) {
        if (std::strncmp(e->d_name, "thermal_zone", 12) != 0) continue;
        std::snprintf(p, sizeof p, "/sys/class/thermal/%s/type", e->d_name);
        FILE* f = std::fopen(p, "r");
        if (!f) continue;
        const bool got = std::fgets(buf, sizeof buf, f) != nullptr;
        std::fclose(f);
        if (!got) continue;
        size_t L = std::strlen(buf);
        while (L && (buf[L - 1] == '\n' || buf[L - 1] == '\r' || buf[L - 1] == ' ')) buf[--L] = 0;
        // Skip current/level sensors (ibat, bcl, vbat) that are not temperatures.
        if (std::strstr(buf, "ibat") || std::strstr(buf, "bcl") || std::strstr(buf, "vbat")) continue;
        if (!std::strcmp(buf, "battery") || !std::strcmp(buf, "batt") ||
            !std::strcmp(buf, "batt_temp") || std::strstr(buf, "battery")) {
          std::snprintf(path, sizeof path, "/sys/class/thermal/%s/temp", e->d_name);
          break;
        }
      }
      closedir(d);
    }
    if (!path[0]) std::snprintf(path, sizeof path, "/sys/class/power_supply/battery/temp");
  }
  FILE* f = std::fopen(path, "r");
  if (!f) return NAN;
  long v = 0;
  const bool ok = std::fscanf(f, "%ld", &v) == 1;
  std::fclose(f);
  if (!ok || v <= -10000) return NAN;
  const double c = (v > 1000) ? double(v) / 1000.0 : double(v) / 10.0;
  if (c < -40.0 || c > 150.0) return NAN;
  return float(c);
#else
  return NAN;
#endif
}

inline void hp_fmt_opt(char* out, size_t n, float v, const char* fmt, const char* na) {
  if (std::isfinite(v)) std::snprintf(out, n, fmt, v);
  else std::snprintf(out, n, "%s", na);
}

// "thermal_status=%d headroom=%s battery_temp_c=%s" (values {na} when unavailable).
inline void hp_thermal_suffix(char* out, size_t n) {
  char hr[24], bt[24];
  hp_fmt_opt(hr, sizeof hr, hp_thermal_headroom(), "%.2f", "na");
  hp_fmt_opt(bt, sizeof bt, hp_battery_temp_c(), "%.1f", "na");
  std::snprintf(out, n, "thermal_status=%d headroom=%s battery_temp_c=%s",
                hp_thermal_status(), hr, bt);
}

// "headroom=%s battery_temp_c=%s" for logs that already print thermal_status.
inline void hp_thermal_suffix_extra(char* out, size_t n) {
  char hr[24], bt[24];
  hp_fmt_opt(hr, sizeof hr, hp_thermal_headroom(), "%.2f", "na");
  hp_fmt_opt(bt, sizeof bt, hp_battery_temp_c(), "%.1f", "na");
  std::snprintf(out, n, "headroom=%s battery_temp_c=%s", hr, bt);
}
