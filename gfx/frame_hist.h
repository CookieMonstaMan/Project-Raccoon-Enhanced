// Frame-time histogram (milliseconds) for honest percentiles and a true 1% low.
//
// Bucket layout: 0.1 ms steps for [0, 200) ms, 1 ms steps for [200, 1000) ms and one
// overflow bucket above 1000 ms. Memory per histogram is ~11.2 KiB.
// Percentiles use nearest-rank (rank = ceil(q * n)) interpolated inside the bucket.
// "1% low" is the average duration of the slowest ceil(1% of frames) frames (>= 1);
// its FPS equivalent is 1000 / slowest1pctMs().
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

struct FrameHist {
  static constexpr int kFine = 2000;    // 0.1 ms buckets: [0, 200) ms
  static constexpr int kCoarse = 800;   // 1 ms buckets: [200, 1000) ms
  static constexpr int kN = kFine + kCoarse + 1;

  uint32_t b[kN];
  uint64_t n;
  uint64_t totalUs;
  double maxMs;

  FrameHist() { clear(); }

  void clear() {
    std::memset(b, 0, sizeof(b));
    n = 0;
    totalUs = 0;
    maxMs = 0.0;
  }

  static int indexOf(double ms) {
    if (!(ms > 0.0)) return 0;
    if (ms < 200.0) return int(ms * 10.0);
    if (ms < 1000.0) return kFine + int(ms - 200.0);
    return kN - 1;
  }

  static double loOf(int i) {
    return i < kFine ? i * 0.1 : (i < kFine + kCoarse ? 200.0 + (i - kFine) : 1000.0);
  }

  static double hiOf(int i, double maxMs) {
    if (i < kFine) return (i + 1) * 0.1;
    if (i < kFine + kCoarse) return 200.0 + (i - kFine) + 1.0;
    return maxMs > 1000.0 ? maxMs : 1000.0;
  }

  void add(double ms) {
    if (!(ms >= 0.0) || !std::isfinite(ms)) return;
    b[indexOf(ms)]++;
    n++;
    totalUs += uint64_t(ms * 1000.0 + 0.5);
    if (ms > maxMs) maxMs = ms;
  }

  double meanMs() const {
    return n ? double(totalUs) / 1000.0 / double(n) : 0.0;
  }

  double percentile(double q) const {
    if (!n) return 0.0;
    uint64_t rank = uint64_t(std::ceil(q * double(n)));
    if (rank < 1) rank = 1;
    if (rank > n) rank = n;
    uint64_t acc = 0;
    for (int i = 0; i < kN; ++i) {
      if (!b[i]) continue;
      if (acc + b[i] >= rank) {
        const double lo = loOf(i), hi = hiOf(i, maxMs);
        double frac = double(rank - acc) / double(b[i]);
        if (frac < 0.0) frac = 0.0;
        if (frac > 1.0) frac = 1.0;
        return lo + (hi - lo) * frac;
      }
      acc += b[i];
    }
    return maxMs;
  }

  double slowest1pctMs() const {
    if (!n) return 0.0;
    uint64_t k = (n + 99) / 100;   // ceil(1% of frames), at least one frame
    if (k < 1) k = 1;
    if (k > n) k = n;
    uint64_t need = k;
    double sum = 0.0;
    for (int i = kN - 1; i >= 0 && need; --i) {
      if (!b[i]) continue;
      const uint64_t take = std::min<uint64_t>(need, b[i]);
      double v;
      if (i == kN - 1) v = maxMs;
      else v = 0.5 * (loOf(i) + hiOf(i, maxMs));
      sum += v * double(take);
      need -= take;
    }
    return sum / double(k);
  }

  double low1Fps() const {
    const double m = slowest1pctMs();
    return m > 0.0 ? 1000.0 / m : 0.0;
  }
};
