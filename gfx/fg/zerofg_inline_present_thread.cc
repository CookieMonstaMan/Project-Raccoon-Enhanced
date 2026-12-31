// SPDX-License-Identifier: Apache-2.0
// From ZeroFG v1.3.0, modified for Project Raccoon.
#include "zerofg_inline_present_thread.h"

#include <chrono>
#ifdef __ANDROID__
#include <android/log.h>
#endif

// Modified for Project Raccoon: preserve the host present extension chain.

namespace zerofg {
namespace inline_host {

namespace {
// Do not present until the submitted command buffer has completed.
constexpr uint64_t kFenceTimeoutNs = UINT64_MAX;
}  // namespace

bool PresentThread::Start(const PresentThreadConfig& config) {
  if (thread_.joinable()) return true;
  if (!config.device || !config.wait_for_fences || !config.queue_present || !config.queue_mutex) return false;
  config_ = config;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    stop_ = false;
    pending_ = 0;
    jobs_.clear();
  }
  thread_ = std::thread(&PresentThread::Loop, this);
  return true;
}

void PresentThread::Stop() {
  if (!thread_.joinable()) return;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    stop_ = true;
  }
  work_cv_.notify_all();
  thread_.join();
}

void PresentThread::Push(const PresentJob& job) {
  {
    std::lock_guard<std::mutex> lock(mutex_);
    jobs_.push_back(job);
    ++pending_;
  }
  work_cv_.notify_one();
}

void PresentThread::WaitPending(uint32_t pending) {
  if (!thread_.joinable()) return;
  std::unique_lock<std::mutex> lock(mutex_);
  done_cv_.wait(lock, [this, pending] { return pending_ <= pending; });
}

uint32_t PresentThread::Pending() const {
  if (!thread_.joinable()) return 0;
  std::lock_guard<std::mutex> lock(mutex_);
  return pending_;
}

uint64_t PresentThread::Now() const {
  if (config_.now_ns) return config_.now_ns();
  return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(
                      std::chrono::steady_clock::now().time_since_epoch())
                      .count());
}

void PresentThread::Loop() {
  for (;;) {
    PresentJob job;
    {
      std::unique_lock<std::mutex> lock(mutex_);
      // Stop() still drains what was handed over: every acquired image is presented, none is left acquired.
      work_cv_.wait(lock, [this] { return stop_ || !jobs_.empty(); });
      if (jobs_.empty()) return;
      job = jobs_.front();
      jobs_.pop_front();
    }
    const auto start = Now();
    // The pair's work first, so the presents below find nothing to wait for on the CPU; the moment it finished is the
    // readiness measurement.
    VkResult fenceResult = VK_SUCCESS;
    if (job.fence) {
      fenceResult = config_.wait_for_fences(config_.device, 1, &job.fence, VK_TRUE, kFenceTimeoutNs);
      if (fenceResult == VK_SUCCESS && config_.on_completed) config_.on_completed(job, Now());
    }
    const auto ready = Now();
    uint64_t timesNs[2] = {};
    for (uint32_t i = 0; i < job.count && i < kMaxPresents; ++i) {
      if (fenceResult != VK_SUCCESS) {
        if (config_.on_presented) config_.on_presented(job, i, fenceResult, 0, 0);
        continue;
      }
      const PresentOutput& o = job.outputs[i];
      if (config_.pace_without_timing && !config_.display_timing && !o.hw_timing && job.count > 1 && o.desired_ns) {
        const uint64_t now = Now();
        // Keep the worker bounded if the estimated refresh grid is stale.
        if (o.desired_ns > now + 1000000ull && o.desired_ns - now < 20000000ull)
          std::this_thread::sleep_for(std::chrono::nanoseconds(o.desired_ns - now - 1000000ull));
      }
      VkPresentTimeGOOGLE time = {o.present_id, o.desired_ns};
      VkPresentTimesInfoGOOGLE times = {VK_STRUCTURE_TYPE_PRESENT_TIMES_INFO_GOOGLE, nullptr, 1, &time};
      // Keep the host's extension chain (present fences, present id/timing) alive under the Google times.
      const bool useGoogle = config_.display_timing && o.present_id != 0;
      if (useGoogle) times.pNext = o.next;
      VkPresentInfoKHR present = {};
      present.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
      present.pNext = useGoogle ? &times : o.next;
      present.waitSemaphoreCount = o.wait ? 1u : 0u;
      present.pWaitSemaphores = o.wait ? &o.wait : nullptr;
      present.swapchainCount = 1;
      present.pSwapchains = &job.swapchain;
      present.pImageIndices = &o.image;
      const auto lockStart = Now();
      uint64_t lockWait = 0, presentNs = 0;
      VkResult result;
      {
        std::lock_guard<std::mutex> queue_lock(*config_.queue_mutex);
        if (config_.host_lock) config_.host_lock(true);
        const auto before = Now();
        lockWait = before - lockStart;
        result = config_.queue_present(job.queue, &present);
        const auto after = Now();
        presentNs = after - before;
        if (config_.host_lock) config_.host_lock(false);
      }
      if (i < 2) timesNs[i] = presentNs;
      if (config_.on_presented) config_.on_presented(job, i, result, lockWait, presentNs);
    }
    {
      std::lock_guard<std::mutex> lock(mutex_);
#ifdef __ANDROID__
      if (job.count == 2) {
        static thread_local uint64_t gpu=0, fg=0, real=0, n=0;
        gpu += ready-start; fg += timesNs[0]; real += timesNs[1];
        if (++n == 120) {
          __android_log_print(ANDROID_LOG_INFO,"RaccoonZeroFG","avg ms fence=%.2f fgPresent=%.2f realPresent=%.2f",gpu/120e6,fg/120e6,real/120e6);
          n=gpu=fg=real=0;
        }
      }
#endif
      --pending_;
    }
    done_cv_.notify_all();
  }
}

}  // namespace inline_host
}  // namespace zerofg
