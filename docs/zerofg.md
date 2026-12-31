# ZeroFG inline x2

The launcher has a **ZeroFG x2** toggle, off by default. Change it before
starting the game. Select DXVK 2.6.9 and a real FPS cap that leaves room for
twice as many display updates, for example 60 FPS on a 120 Hz panel.

## Integration

ZeroFG is pinned to v1.3.0, commit
`1e4b887c535d68d94051a9603026d04f60994e0b`, under Apache-2.0.
`tools/fetch_deps.sh` fetches it and the DXVK header submodules. CMake builds
ZeroFG using its shipped SPIR-V headers. Only the 2.6.9 plugin links the bridge.
The 1.9.2 plugin reports the unsupported selection and uses normal presentation.

`gfx/dxvk/prepare_269.py` adds the presenter hook and requests the optional
storage feature only when ZeroFG is enabled. The hook checks Vulkan 1.3,
enabled synchronization2 and extended storage formats, surface usage, format
features and refresh capacity. It retains
the existing VK_SUBOPTIMAL_KHR workaround. A rejected transfer-source usage
retries swapchain creation without ZeroFG.

The bridge copies the game's swapchain image at the actual surface extent into
two owned images. This extent can differ from the game's requested render size,
and the input may already have been scaled to the surface aspect ratio. The
Android Canvas overlay is composed separately and never enters
the interpolation inputs. Game-rendered HUD remains in the input; ZeroFG's
automatic HUD inference and scene-cut handling are used. No explicit HUD planes
are supplied.

With swapchain maintenance fences and no present-wait tracker, two pairs can
remain pending while DXVK submits game work. The worker takes DXVK's device
queue lock around each present. The submission thread waits for the oldest
job before reusing its context and locking the queue. The present extension chain
is owned by the presenter until that drain. Swapchain destruction drains
before device idle. Other configurations retain synchronous presentation.
The pacer skips generated frames when there is insufficient time or image
availability. The bridge compares the 85th percentile of completion delay with
the smoothed game interval or two refresh periods, whichever is longer.
Sustained overload reduces interpolation to one probe per four frames.
Each context has its own command buffer, output, fences and acquire semaphore. Refresh timing currently uses the requested display rate and
a monotonic estimate, without actual scanout feedback. Device validation is
needed before treating the pacing as production-ready.

ADPF continues to target the real game frame period. With ZeroFG requested,
the reported CPU work estimate excludes explicit pacing and the Present wait.
It does not measure GPU execution time.

## Build and checks

From the repository root, use `./build.sh --lazy` with Docker. The build
requires the usual project toolchain and downloads the pinned dependency.
For a prepared Android NDK CMake build, the native target can be checked with
`cmake --build <build-directory> --target hp_dxvk_269`.

The upstream pacing test can be run after fetching dependencies.

```sh
clang++ -std=c++20 -O1 -Ithird_party/ZeroFG/include \
  third_party/ZeroFG/tools/inline_pacer_check.cc -o /tmp/inline_pacer_check
/tmp/inline_pacer_check
python3 tools/audit_clean_tree.py
```

## Device verification

```sh
adb logcat -s RaccoonZeroFG:I RE2Recomp:I '*:S'
adb shell dumpsys SurfaceFlinger --display-id
adb shell dumpsys display
adb shell dumpsys SurfaceFlinger --list
```

Look for `Create status=0`, `Resize ... status=0` and
`ZeroFG x2 ready`. A `fallback:` line indicates why the bridge stayed on
normal presentation. A skipped generated frame can occur under load.
For a specific SurfaceFlinger layer, inspect its presentation timestamps with
`adb shell dumpsys SurfaceFlinger --latency '<layer name>'`. The first line is
the refresh period in nanoseconds when supported by the device.

Check actual active display mode and layer cadence with ZeroFG on and off.
A requested 120 Hz mode may be overridden by Android or ColorOS game policy.
The manifest's game category is unchanged. Check quick settings and FPS
overlay, fast camera pans, aiming, cutscenes, pause/resume, rotation and
thermal behavior on both System Vulkan and Turnip. Compare real game FPS,
displayed cadence and input latency after warm-up.
