package ch.plum.re2recomp;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Start screen for Project Raccoon Enhanced (RE Engine 2019): locates or imports PC game data
 * (including removable SD cards via getExternalFilesDirs), manages Vulkan drivers
 * (Auto / Bundled Turnip / System / Custom .zip/.so), saves, presets, and launches the game.
 * The visible interface is drawn by {@link LauncherView} in the console-style layout.
 */
public class Launcher extends Activity implements LauncherView.Host {
    private static final int PICK_FOLDER = 1, PICK_PACK = 2, PICK_DRIVER = 3, EXPORT_LOG = 4;
    static final String PREFS = "re2recomp";
    static final String PREF_RES = "res_mode";     // 540 | 640 | 720 | 900 | 1080 | native
    static final String PREF_PRESET = "gfx_preset"; // low | balanced | high
    static final String PREF_FPS = "fps_cap";      // 30 | 48 | 60
    static final String PREF_TOUCH = "touch_mode"; // auto | on | off
    static final String PREF_ZEROFG = "zerofg"; // legacy boolean
    static final String PREF_ZEROFG_MODE = "zerofg_mode"; // off | adaptive | priority
    static final String PREF_FPS_HUD = "fps_hud";
    static final String PREF_ADRENO_TURBO = "adreno_turbo";
    static final String PREF_PERF_LOG = "perf_log";
    static final String PREF_CPU_CORES = "cpu_cores";         // auto | 6 | 4 | 8
    static final String PREF_SHADER_THREADS = "shader_threads"; // 2 | 4
    static final String PREF_ASPECT = "aspect_mode";          // fit_screen | full_cutout | 16_9
    static final String PREF_INTERLACED = "interlaced_mode";  // auto | on | off
    static final String PREF_GPU_PROF = "gpu_prof";
    static final String PREF_FRAME_QUEUE = "frame_queue";     // 1 | 2 | 3
    static final String PREF_TBDR_SAFE = "tbdr_safe";         // true | false
    static final String PREF_DXVK_VER = "dxvk_ver";           // 1.9.2 | 2.6.9
    static final String PREF_FSR_MODE = "fsr_mode";           // off | easu | easu_rcas
    static final String PREF_FSR_SHARPNESS = "fsr_sharpness"; // low | medium | high
    static final String PREF_DXVK_ASYNC = "dxvk_async";       // gpl_async | async | off
    static final String PREF_VRAM_MB = "vram_mb";             // auto | 2048 | 3072 | 4096 | 6144
    static final String PREF_RUMBLE = "rumble_mode";          // 3=both | 1=gamepad | 2=phone | 0=off
    static final String PREF_MOUSE_SENS = "mouse_sens";       // float 0.5..2.0
    static final String PREF_TOUCH_OPACITY = "touch_opacity"; // float 0.3..1.0
    static final String PREF_TOUCH_SCALE = "touch_scale";     // float 0.8..1.3

    private static final String URL_FORK_AUTHOR = "https://github.com/CookieMonstaMan";
    private static final String URL_GITHUB = "https://github.com/XHYN-PH/project-raccoon";
    private static final String URL_DISCORD = "https://discord.gg/C6x8ZXBjvg";
    private static final String URL_YOUTUBE = "https://youtube.com/@xhyn_ph";

    private LauncherView view;
    private int screen = UiModel.SCREEN_HOME;
    private int gfxTab = 0;
    private String statusMsg = "";
    private android.os.ParcelFileDescriptor packFd;
    private GameImporter importer;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** All mounted app-specific game directories (internal + removable SD cards). */
    static List<File> allImportDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null) {
            for (File f : ext) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(new File(f, "game"));
                }
            }
        }
        if (out.isEmpty()) {
            File def = a.getExternalFilesDir(null);
            if (def != null) out.add(new File(def, "game"));
        }
        return out;
    }

    /** All mounted OBB directories (internal + removable SD cards). */
    static List<File> allObbDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] obbs = a.getObbDirs();
        if (obbs != null) {
            for (File f : obbs) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Preferred import destination: mounted volume with the most free space (prefers SD card for 23.5 GB PAK). */
    static File bestImportDir(Activity a) {
        List<File> dirs = allImportDirs(a);
        File best = dirs.get(0);
        long bestFree = GameImporter.freeBytes(best);
        for (int i = 1; i < dirs.size(); i++) {
            File cand = dirs.get(i);
            long free = GameImporter.freeBytes(cand);
            if (free > bestFree) { best = cand; bestFree = free; }
        }
        return best;
    }

    static boolean isSdCard(Activity a, File dir) {
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null && ext.length > 1) {
            String p = dir.getAbsolutePath();
            for (int i = 1; i < ext.length; i++) {
                if (ext[i] != null && p.startsWith(ext[i].getAbsolutePath())) return true;
            }
        }
        return false;
    }

    /** Locates installed game data across internal storage, removable SD card, and OBB dirs. */
    static File gameDir(Activity a) {
        for (File d : allImportDirs(a)) {
            if (GameImporter.installed(d)) return d;
        }
        for (File o : allObbDirs(a)) {
            if (GameImporter.installed(o)) return o;
        }
        File[] media = a.getExternalMediaDirs();
        if (media != null) {
            for (File m : media) {
                if (m != null) {
                    File mg = new File(m, "game");
                    if (GameImporter.installed(mg)) return mg;
                }
            }
        }
        return bestImportDir(a);
    }

    /** Accessible save directory in Android/media/<pkg>/saves with .nomedia (falls back to userDir/steam_saves). */
    @SuppressWarnings("deprecation")
    static File saveDir(Activity a) {
        File[] media = a.getExternalMediaDirs();
        if (media != null && media.length > 0 && media[0] != null
                && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(media[0]))) {
            File s = new File(media[0], "saves");
            s.mkdirs();
            try { new File(media[0], ".nomedia").createNewFile(); } catch (Exception ignored) { }
            return s;
        }
        File fallback = new File(userDir(a), "steam_saves");
        fallback.mkdirs();
        return fallback;
    }

    static File userDir(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }
    static File jitCacheDir(Activity a) { return new File(userDir(a), "jit_cache"); }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        if (list == null) return 0L;
        long s = 0L;
        for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteRecursive(c);
        f.delete();
    }

    private long cacheSizeBytes() {
        File u = userDir(this);
        return dirSize(jitCacheDir(this))
                + dirSize(new File(u, "dxvk_cache"))
                + dirSize(new File(u, "dxvk269_cache"))
                + dirSize(new File(u, "mesa_cache"))
                + dirSize(new File(getCacheDir(), "mesa_cache"))
                + dirSize(new File(u, "app_process64.dxvk-cache"))
                + dirSize(new File(u, "vk_pipeline.cache"));
    }

    private static String fmtSize(long bytes) {
        if (bytes >= 1000000000L) return String.format(Locale.ROOT, "%.1f GB", bytes / 1e9);
        if (bytes >= 1000000L) return String.format(Locale.ROOT, "%.0f MB", bytes / 1e6);
        if (bytes >= 1000L) return String.format(Locale.ROOT, "%.0f KB", bytes / 1e3);
        return "0 MB";
    }

    private String sourceLabel(File dir) {
        if (isSdCard(this, dir)) return getString(R.string.status_source_sdcard);
        File obb = getObbDir();
        if (obb != null && dir.getAbsolutePath().startsWith(obb.getAbsolutePath())) return getString(R.string.status_source_hub);
        return getString(R.string.status_source_internal);
    }

    private String driverLabel(SharedPreferences p) {
        String mode = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        if ("turnip".equals(mode)) return getString(R.string.drv_turnip);
        if ("system".equals(mode)) return getString(R.string.drv_system);
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) return getString(R.string.drv_custom, cd.name);
        return getString(R.string.drv_auto);
    }

    private String driverShort(SharedPreferences p) {
        String mode = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        if ("turnip".equals(mode)) return getString(R.string.drv_val_turnip);
        if ("system".equals(mode)) return getString(R.string.drv_val_system);
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) return getString(R.string.drv_custom, cd.name);
        return getString(R.string.drv_val_auto);
    }

    private List<String> driverModes() {
        List<String> modes = new ArrayList<>();
        modes.add("auto");
        modes.add("turnip");
        modes.add("system");
        for (VulkanDriverManager.CustomDriver d : VulkanDriverManager.list(this)) {
            modes.add("custom:" + d.id);
        }
        return modes;
    }

    private boolean isLowRamDevice() {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.totalMem > 0L && mi.totalMem <= (9L << 30);
    }

    private String defaultPreset() { return "balanced"; }
    private int defaultFps() { return isLowRamDevice() ? 30 : 60; }
    private String defaultRes() {
        if (!isLowRamDevice()) return "720";
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int maxDim = Math.max(dm.widthPixels, dm.heightPixels);
        if (maxDim >= 2400) return "1080";
        if (maxDim >= 1600) return "900";
        return "720";
    }

    private String presetShort(String id) {
        if ("low".equals(id)) return getString(R.string.preset_card_low);
        if ("high".equals(id)) return getString(R.string.preset_card_high);
        return getString(R.string.preset_card_balanced);
    }

    private String resShort(String res) {
        switch (DisplayResolution.normalizeRes(res)) {
            case "540": return getString(R.string.res_val_540);
            case "640": return getString(R.string.res_val_640);
            case "900": return getString(R.string.res_val_900);
            case "1080": return getString(R.string.res_val_1080);
            case "native": return getString(R.string.res_val_native);
            default: return getString(R.string.res_val_720);
        }
    }

    private String aspectShort(String asp) {
        switch (DisplayResolution.normalizeMode(asp)) {
            case DisplayResolution.MODE_FULL_CUTOUT: return getString(R.string.aspect_full_cutout);
            case DisplayResolution.MODE_16_9: return getString(R.string.aspect_16_9);
            default: return getString(R.string.aspect_fit_screen);
        }
    }

    private DisplayResolution.Layout currentLayout(SharedPreferences p) {
        String asp = DisplayResolution.normalizeMode(p.getString(PREF_ASPECT, DisplayResolution.DEFAULT_MODE));
        String res = DisplayResolution.normalizeRes(p.getString(PREF_RES, defaultRes()));
        return DisplayResolution.computeForActivity(this, asp, res);
    }

    private String fpsShort(int fps) {
        if (fps == 30) return getString(R.string.fps_val_30);
        if (fps == 48) return getString(R.string.fps_val_48);
        return getString(R.string.fps_val_60);
    }

    private String touchShort(String t) {
        if ("on".equals(t)) return getString(R.string.touch_val_on);
        if ("off".equals(t)) return getString(R.string.touch_val_off);
        return getString(R.string.touch_val_auto);
    }

    private int fsrShortRes(String mode) {
        if ("easu_rcas".equals(mode)) return R.string.fsr_easu_rcas;
        if ("easu".equals(mode)) return R.string.fsr_easu;
        return R.string.opt_off;
    }

    private int fsrSharpRes(String sharp) {
        if ("low".equals(sharp)) return R.string.sharp_low;
        if ("high".equals(sharp)) return R.string.sharp_high;
        return R.string.sharp_medium;
    }

    private int rumbleShortRes(int r) {
        if (r == 1) return R.string.rumble_pad;
        if (r == 2) return R.string.rumble_phone;
        if (r == 0) return R.string.rumble_off;
        return R.string.rumble_both;
    }

    private String buildLabel() {
        return (!BuildConfig.LAZY_JIT || Re2Activity.hasBundledAot(this))
                ? getString(R.string.pill_build_aot) : getString(R.string.pill_build_lazy);
    }

    private static int indexOf(String[] arr, String val) {
        if (val != null) for (int i = 0; i < arr.length; i++) if (val.equals(arr[i])) return i;
        return 0;
    }

    private static int indexOf(int[] arr, int val) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == val) return i;
        return 0;
    }

    private static String cycleString(String[] arr, String cur, int dir) {
        int idx = indexOf(arr, cur);
        return arr[Math.floorMod(idx + dir, arr.length)];
    }

    /** ZeroFG mode with migration from the legacy boolean preference. */
    static String zeroFgMode(SharedPreferences p) {
        if (p.contains(PREF_ZEROFG_MODE)) {
            String v = p.getString(PREF_ZEROFG_MODE, "off");
            if ("adaptive".equals(v) || "priority".equals(v)) return v;
            return "off";
        }
        return p.contains(PREF_ZEROFG) ? (p.getBoolean(PREF_ZEROFG, false) ? "adaptive" : "off") : "adaptive";
    }

    static int zeroFgModeLabel(String mode) {
        if ("priority".equals(mode)) return R.string.zerofg_mode_priority;
        if ("adaptive".equals(mode)) return R.string.zerofg_mode_adaptive;
        return R.string.opt_off;
    }

    private String readSmallFile(File f) {
        if (!f.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 4096)];
            int n = fis.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void appendDiagnosticHeader(StringBuilder sb) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        sb.append("=== Resident Evil 2 (Project Raccoon Enhanced) Diagnostic Header ===\n");
        boolean hasAot = Re2Activity.hasBundledAot(this);
        sb.append("App: v").append(BuildConfig.VERSION_NAME)
          .append(" (code ").append(BuildConfig.VERSION_CODE)
          .append(hasAot ? ", ARM64 AOT + Lazy JIT re2jit-v4" : (BuildConfig.LAZY_JIT ? ", Lazy JIT re2jit-v4" : ", AOT")).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT);
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) {
            sb.append(" / SoC ").append(Build.SOC_MODEL);
        }
        sb.append(")\n");
        DisplayResolution.Layout dl = currentLayout(p);
        sb.append("Launcher Settings: res=").append(DisplayResolution.normalizeRes(p.getString(PREF_RES, defaultRes())))
          .append(" aspect=").append(DisplayResolution.normalizeMode(p.getString(PREF_ASPECT, DisplayResolution.DEFAULT_MODE)))
          .append(" render=").append(dl.renderW).append("x").append(dl.renderH)
          .append(" output=").append(dl.outW).append("x").append(dl.outH)
          .append(" interlaced=").append(p.getString(PREF_INTERLACED, "auto"))
          .append(" gpuprof=").append(p.getBoolean(PREF_GPU_PROF, false))
          .append(" fq=").append(p.getInt(PREF_FRAME_QUEUE, 1))
          .append(" tbdrSafe=").append(p.getBoolean(PREF_TBDR_SAFE, false))
          .append(" dxvk=").append(p.getString(PREF_DXVK_VER, "2.6.9"))
          .append(" fsr=").append(p.getString(PREF_FSR_MODE, "off"))
          .append(" fsrsharp=").append(p.getString(PREF_FSR_SHARPNESS, "medium"))
          .append(" async=").append(p.getString(PREF_DXVK_ASYNC, "gpl_async"))
          .append(" vram=").append(p.getString(PREF_VRAM_MB, "auto"))
          .append(" rumble=").append(p.getInt(PREF_RUMBLE, 3))
          .append(" preset=").append(p.getString(PREF_PRESET, defaultPreset()))
          .append(" fps=").append(p.getInt(PREF_FPS, defaultFps()))
          .append(" driver=").append(p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"))
          .append(" touch=").append(p.getString(PREF_TOUCH, "auto"))
          .append(" hud=").append(p.getBoolean(PREF_FPS_HUD, false))
          .append(" zerofg=").append(zeroFgMode(p))
          .append(" turbo=").append(p.getBoolean(PREF_ADRENO_TURBO, false))
          .append(" perf=").append(p.getBoolean(PREF_PERF_LOG, true))
          .append(" cpu=").append(p.getString(PREF_CPU_CORES, "auto"))
          .append(" shaders=").append(p.getString(PREF_SHADER_THREADS, "2")).append('\n');
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            sb.append("Custom Vulkan Driver: ").append(cd.name).append(" (").append(cd.dirPath).append('/').append(cd.libName).append(")\n");
        }
        String lastDiag = readSmallFile(new File(userDir(this), "last_diag.txt"));
        if (!lastDiag.isEmpty()) {
            sb.append(lastDiag).append('\n');
        } else {
            String gpuModel = readSmallFile(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
            if (!gpuModel.isEmpty()) sb.append("GPU: ").append(gpuModel).append('\n');
        }
        sb.append("GameDir: ").append(gameDir(this).getAbsolutePath()).append('\n');
        File jitDir = new File(userDir(this), "jit_cache");
        File[] jfs = jitDir.listFiles();
        if (jfs != null && jfs.length > 0) {
            long aotBytes = 0, ovlBytes = 0;
            for (File jf : jfs) {
                if (jf == null || !jf.isFile()) continue;
                if (jf.getName().contains("-aot-")) aotBytes += jf.length();
                else if (jf.getName().endsWith(".bin")) ovlBytes += jf.length();
            }
            sb.append("JIT Cache: AOT=").append(aotBytes / (1024 * 1024)).append(" MiB, Overlay=")
              .append(ovlBytes >= 1024 * 1024 ? (ovlBytes / (1024 * 1024)) + " MiB" : (ovlBytes / 1024) + " KiB").append('\n');
        }
        sb.append("=================================================\n");
    }

    private void appendTailFiltered(StringBuilder sb, File f, long maxBytes, String tag) {
        if (!f.isFile()) { sb.append("(not present)\n"); return; }
        long len = f.length();
        if (len <= 0L) { sb.append("(empty)\n"); return; }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            int cap = (int) Math.min(len, maxBytes);
            if (len > cap) {
                raf.seek(len - cap);
                sb.append("[").append(tag).append("] truncated first ").append((len - cap) / 1024L).append(" KB of ").append(f.getName()).append('\n');
            }
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = len > cap && lines.length > 1 ? 1 : 0;
            int suppressed = 0;
            for (int i = start; i < lines.length; i++) {
                String line = lines[i];
                /* Collapse repetitive teardown/DXGI query spam so real errors stay visible */
                if (line.contains("Unknown interface query") || line.contains("DeleteCriticalSection")
                        || line.contains("VirtualFree") || line.startsWith("warn:  hp: fence sync")) {
                    suppressed++;
                    continue;
                }
                sb.append(line).append('\n');
            }
            if (suppressed > 0) sb.append("[").append(tag).append("] filtered ").append(suppressed).append(" noisy lines\n");
        } catch (Exception e) {
            sb.append("[").append(tag).append("] read error (").append(f.getName()).append("): ").append(e.getMessage()).append('\n');
        }
    }

    private void copyRuntimeLog() {
        StringBuilder sb = new StringBuilder();
        appendDiagnosticHeader(sb);
        File logFile = new File(userDir(this), "runtime.log");
        boolean hasLog = logFile.isFile() && logFile.length() > 0L;
        if (hasLog) {
            appendTailFiltered(sb, logFile, 256L * 1024L, "copy-log");
        }
        File errFile = new File(userDir(this), "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            String errTail = readSmallFile(errFile);
            if (!errTail.isEmpty()) {
                sb.append("\n--- stderr / JIT ---\n").append(errTail).append('\n');
            }
        }
        String out = sb.toString();
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("re2-runtime.log", out));
            if (hasLog) setStatus(getString(R.string.status_log_copied, Math.max(1, out.length() / 1024)));
            else setStatus(getString(R.string.status_log_empty));
        }
    }

    private String buildExportLog() {
        StringBuilder sb = new StringBuilder(65536);
        appendDiagnosticHeader(sb);
        File u = userDir(this);
        sb.append("\n=== runtime.log ===\n");
        appendTailFiltered(sb, new File(u, "runtime.log"), 2L * 1024L * 1024L, "export-log");

        File errFile = new File(u, "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            sb.append("\n=== stderr.log ===\n");
            appendTailFiltered(sb, errFile, 512L * 1024L, "export-log");
        }

        File[] extras = u.listFiles((dir, name) -> {
            String lo = name.toLowerCase(Locale.US);
            return lo.startsWith("crash") || lo.startsWith("stopdump") || lo.startsWith("port-last-trap")
                    || lo.endsWith("_d3d11.log") || lo.endsWith(".dmp.txt");
        });
        if (extras != null && extras.length > 0) {
            java.util.Arrays.sort(extras, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int count = Math.min(extras.length, 4);
            for (int i = 0; i < count; i++) {
                if (!extras[i].isFile() || extras[i].length() <= 0L) continue;
                sb.append("\n=== ").append(extras[i].getName()).append(" ===\n");
                appendTailFiltered(sb, extras[i], 256L * 1024L, "export-log");
            }
        }

        sb.append("\n=== logcat (recent process lines) ===\n");
        try {
            Process proc = new ProcessBuilder("logcat", "-d", "-t", "200", "--pid=" + android.os.Process.myPid())
                    .redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int totalChars = 0;
                while ((line = br.readLine()) != null && totalChars < 65536) {
                    sb.append(line).append('\n');
                    totalChars += line.length() + 1;
                }
            }
            proc.destroy();
        } catch (Exception e) {
            sb.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private void exportRuntimeLog() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "re2-log-" + ts + ".txt");
        try {
            startActivityForResult(i, EXPORT_LOG);
        } catch (Exception e) {
            setStatus(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
        }
    }

    // ------------------------------------------------------------------ activity lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        for (File d : allImportDirs(this)) d.mkdirs();
        userDir(this).mkdirs();
        saveDir(this);

        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        view = new LauncherView(this, this);
        setContentView(view);
        refresh();
        if (getIntent().getBooleanExtra("autostart", false) && GameImporter.installed(gameDir(this))) {
            startGame();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (view == null) return;
        if (importer == null) refresh();
        else rebuild();
    }

    @Override public void onBackPressed() {
        if (view != null && view.handleBack()) return;
        super.onBackPressed();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (view != null && view.handleKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    // ------------------------------------------------------------------ LauncherView.Host

    @Override public void onActivate(String id) {
        switch (id) {
            case "start": startGame(); break;
            case "nav_graphics": screen = UiModel.SCREEN_GRAPHICS; gfxTab = 0; rebuild(); break;
            case "nav_controls": screen = UiModel.SCREEN_CONTROLS; rebuild(); break;
            case "nav_gamedata": screen = UiModel.SCREEN_GAMEDATA; rebuild(); break;
            case "nav_tools": screen = UiModel.SCREEN_TOOLS; rebuild(); break;
            case "nav_about": screen = UiModel.SCREEN_ABOUT; rebuild(); break;
            case "import_folder": pickFolder(); break;
            case "import_pack": pickPack(); break;
            case "import_driver": pickDriver(); break;
            case "remove_driver": removeCustomDriver(); break;
            case "clear_cache": clearJitCache(); break;
            case "copy_log": copyRuntimeLog(); break;
            case "export_log": exportRuntimeLog(); break;
            case "link_fork_author": openUrl(URL_FORK_AUTHOR); break;
            case "link_github": openUrl(URL_GITHUB); break;
            case "link_discord": openUrl(URL_DISCORD); break;
            case "link_youtube": openUrl(URL_YOUTUBE); break;
            case "licences":
                if (view != null) view.showLicences(getString(R.string.about_licences_text));
                break;
            default: break;
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable ignored) { }
    }

    private void removeCustomDriver() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            VulkanDriverManager.remove(this, cd.id);
            p.edit().putString(VulkanDriverManager.PREF_DRIVER_MODE, "auto").apply();
        }
        setStatus(getString(R.string.drv_removed));
    }

    private void clearJitCache() {
        File u = userDir(this);
        deleteRecursive(jitCacheDir(this));
        deleteRecursive(new File(u, "dxvk_cache"));
        deleteRecursive(new File(u, "dxvk269_cache"));
        deleteRecursive(new File(u, "mesa_cache"));
        deleteRecursive(new File(getCacheDir(), "mesa_cache"));
        new File(u, "app_process64.dxvk-cache").delete();
        new File(u, "vk_pipeline.cache").delete();
        setStatus(getString(R.string.status_jit_cache_cleared));
    }

    @Override public void onAdjust(String id, int dir) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        SharedPreferences.Editor ed = p.edit();
        switch (id) {
            case "preset": {
                String cur = p.getString(PREF_PRESET, defaultPreset());
                ed.putString(PREF_PRESET, cycleString(new String[]{"low", "balanced", "high"}, cur, dir));
                break;
            }
            case "fps": {
                int[] order = {30, 48, 60};
                int cur = p.getInt(PREF_FPS, defaultFps());
                int idx = indexOf(order, cur);
                ed.putInt(PREF_FPS, order[Math.floorMod(idx + dir, order.length)]);
                break;
            }
            case "res": {
                String cur = DisplayResolution.normalizeRes(p.getString(PREF_RES, defaultRes()));
                ed.putString(PREF_RES, cycleString(DisplayResolution.RES_MODES, cur, dir));
                break;
            }
            case "aspect": {
                String cur = DisplayResolution.normalizeMode(p.getString(PREF_ASPECT, DisplayResolution.DEFAULT_MODE));
                ed.putString(PREF_ASPECT, cycleString(DisplayResolution.MODES, cur, dir));
                break;
            }
            case "interlaced": {
                String cur = p.getString(PREF_INTERLACED, "auto");
                ed.putString(PREF_INTERLACED, cycleString(new String[]{"auto", "on", "off"}, cur, dir));
                break;
            }
            case "touch": {
                String cur = p.getString(PREF_TOUCH, "auto");
                ed.putString(PREF_TOUCH, cycleString(new String[]{"auto", "on", "off"}, cur, dir));
                break;
            }
            case "cpu": {
                String cur = p.getString(PREF_CPU_CORES, "auto");
                ed.putString(PREF_CPU_CORES, cycleString(new String[]{"auto", "6", "4", "8"}, cur, dir));
                break;
            }
            case "shader": {
                String cur = p.getString(PREF_SHADER_THREADS, "2");
                ed.putString(PREF_SHADER_THREADS, cycleString(new String[]{"2", "4"}, cur, dir));
                break;
            }
            case "framequeue": {
                int[] order = {1, 2, 3};
                int cur = p.getInt(PREF_FRAME_QUEUE, 1);
                ed.putInt(PREF_FRAME_QUEUE, order[Math.floorMod(indexOf(order, cur) + dir, order.length)]);
                break;
            }
            case "dxvk": {
                String cur = p.getString(PREF_DXVK_VER, "2.6.9");
                ed.putString(PREF_DXVK_VER, cycleString(new String[]{"1.9.2", "2.6.9"}, cur, dir));
                break;
            }
            case "fsr": {
                String cur = p.getString(PREF_FSR_MODE, "off");
                ed.putString(PREF_FSR_MODE, cycleString(new String[]{"off", "easu", "easu_rcas"}, cur, dir));
                break;
            }
            case "fsrsharp": {
                if (!"easu_rcas".equals(p.getString(PREF_FSR_MODE, "off"))) break;
                String cur = p.getString(PREF_FSR_SHARPNESS, "medium");
                ed.putString(PREF_FSR_SHARPNESS, cycleString(new String[]{"low", "medium", "high"}, cur, dir));
                break;
            }
            case "async": {
                String cur = p.getString(PREF_DXVK_ASYNC, "gpl_async");
                ed.putString(PREF_DXVK_ASYNC, cycleString(new String[]{"gpl_async", "async", "off"}, cur, dir));
                break;
            }
            case "vram": {
                String cur = p.getString(PREF_VRAM_MB, "auto");
                ed.putString(PREF_VRAM_MB, cycleString(new String[]{"auto", "2048", "3072", "4096", "6144"}, cur, dir));
                break;
            }
            case "rumble": {
                int[] order = {3, 1, 2, 0};
                int cur = p.getInt(PREF_RUMBLE, 3);
                ed.putInt(PREF_RUMBLE, order[Math.floorMod(indexOf(order, cur) + dir, order.length)]);
                break;
            }
            case "zerofg": {
                String next = cycleString(new String[]{"off", "adaptive", "priority"}, zeroFgMode(p), dir);
                ed.putString(PREF_ZEROFG_MODE, next);
                ed.putBoolean(PREF_ZEROFG, !"off".equals(next));
                break;
            }
            case "hud": ed.putBoolean(PREF_FPS_HUD, !p.getBoolean(PREF_FPS_HUD, false)); break;
            case "turbo": ed.putBoolean(PREF_ADRENO_TURBO, !p.getBoolean(PREF_ADRENO_TURBO, false)); break;
            case "tbdr": ed.putBoolean(PREF_TBDR_SAFE, !p.getBoolean(PREF_TBDR_SAFE, false)); break;
            case "gpuprof": ed.putBoolean(PREF_GPU_PROF, !p.getBoolean(PREF_GPU_PROF, false)); break;
            case "perflog": ed.putBoolean(PREF_PERF_LOG, !p.getBoolean(PREF_PERF_LOG, true)); break;
            case "mousesens": {
                float cur = p.getFloat(PREF_MOUSE_SENS, 1.0f);
                float v = Math.round((cur + dir * 0.1f) * 10f) / 10f;
                if (v < 0.5f) v = 0.5f;
                if (v > 2.0f) v = 2.0f;
                ed.putFloat(PREF_MOUSE_SENS, v);
                break;
            }
            case "opacity": {
                float cur = p.getFloat(PREF_TOUCH_OPACITY, 0.75f);
                float v = Math.round((cur + dir * 0.05f) * 100f) / 100f;
                if (v < 0.30f) v = 0.30f;
                if (v > 1.0f) v = 1.0f;
                ed.putFloat(PREF_TOUCH_OPACITY, v);
                break;
            }
            case "scale": {
                float cur = p.getFloat(PREF_TOUCH_SCALE, 1.0f);
                float v = Math.round((cur + dir * 0.05f) * 100f) / 100f;
                if (v < 0.80f) v = 0.80f;
                if (v > 1.30f) v = 1.30f;
                ed.putFloat(PREF_TOUCH_SCALE, v);
                break;
            }
            case "driver": {
                List<String> modes = driverModes();
                String cur = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
                int idx = modes.indexOf(cur);
                if (idx < 0) idx = 0;
                String next = modes.get(Math.floorMod(idx + dir, modes.size()));
                ed.putString(VulkanDriverManager.PREF_DRIVER_MODE, next);
                break;
            }
            default: return;
        }
        ed.apply();
        rebuild();
    }

    @Override public void onTab(int tab) {
        gfxTab = Math.max(0, Math.min(2, tab));
        rebuild();
    }

    @Override public void onPreset(String id) {
        if (!"low".equals(id) && !"balanced".equals(id) && !"high".equals(id)) return;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_PRESET, id).apply();
        rebuild();
    }

    @Override public void onStartGame() { startGame(); }

    @Override public void onHome() { screen = UiModel.SCREEN_HOME; rebuild(); }

    @Override public void onCancelImport() { if (importer != null) importer.cancel(); }

    @Override public void onBack() {
        if (view != null && view.handleBack()) return;
        finish();
    }

    // ------------------------------------------------------------------ status / model

    private void setStatus(String msg) {
        statusMsg = msg != null ? msg : "";
        rebuild();
    }

    private void rebuild() {
        if (view != null) view.setModel(buildModel());
    }

    private void refresh() {
        File found = gameDir(this);
        boolean ok = GameImporter.installed(found);
        if (ok) {
            statusMsg = getString(R.string.status_data_found, sourceLabel(found), found.getAbsolutePath());
        } else {
            statusMsg = getString(R.string.status_no_data);
        }
        List<File> packSearch = new ArrayList<>(allObbDirs(this));
        packSearch.add(GameImporter.HUB_FALLBACK);
        File pack = ok ? null : GameImporter.findPack(packSearch);
        rebuild();
        if (pack != null && importer == null) { unpack(pack, pack::delete); }
    }

    private UiModel buildModel() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        UiModel m = new UiModel();
        m.screen = screen;
        m.canStart = GameImporter.installed(gameDir(this));
        m.status = statusMsg;
        switch (screen) {
            case UiModel.SCREEN_GRAPHICS: buildGraphics(m, p); break;
            case UiModel.SCREEN_CONTROLS: buildControls(m, p); break;
            case UiModel.SCREEN_GAMEDATA: buildGameData(m, p); break;
            case UiModel.SCREEN_TOOLS: buildTools(m, p); break;
            case UiModel.SCREEN_ABOUT: buildAbout(m, p); break;
            default: buildHome(m, p); break;
        }
        return m;
    }

    private UiModel.Row adjustRow(String id, String title, String sub, String value, int optionIndex, int options) {
        UiModel.Row r = new UiModel.Row(id);
        r.title = title;
        r.sub = sub;
        r.value = value;
        r.adjustable = true;
        r.optionIndex = Math.max(0, optionIndex);
        r.options = Math.max(0, options);
        return r;
    }

    private UiModel.Row actionRow(String id, String title, String sub, int icon) {
        UiModel.Row r = new UiModel.Row(id);
        r.title = title;
        r.sub = sub;
        r.action = true;
        r.icon = icon;
        return r;
    }

    private void settingDetail(UiModel m, String id, int titleRes, int detailRes, String current,
                               String def, int noteRes, String... extraPairs) {
        UiModel.Detail d = new UiModel.Detail(getString(titleRes), getString(detailRes));
        if (current != null) d.pairs.add(new String[]{getString(R.string.pair_current), current});
        if (def != null) d.pairs.add(new String[]{getString(R.string.pair_default), def});
        for (int i = 0; i + 1 < extraPairs.length; i += 2) {
            d.pairs.add(new String[]{extraPairs[i], extraPairs[i + 1]});
        }
        if (noteRes != 0) d.note = getString(noteRes);
        m.details.put(id, d);
    }

    private void actionDetail(UiModel m, String id, int titleRes, int detailRes, String note, String... extraPairs) {
        UiModel.Detail d = new UiModel.Detail(getString(titleRes), getString(detailRes));
        if (note != null && !note.isEmpty()) d.note = note;
        for (int i = 0; i + 1 < extraPairs.length; i += 2) {
            d.pairs.add(new String[]{extraPairs[i], extraPairs[i + 1]});
        }
        m.details.put(id, d);
    }

    private void buildHome(UiModel m, SharedPreferences p) {
        File found = gameDir(this);
        boolean installed = GameImporter.installed(found);
        long used = installed ? dirSize(found) : 0L;
        String drivers = driverShort(p);
        String preset = p.getString(PREF_PRESET, defaultPreset());
        String res = p.getString(PREF_RES, defaultRes());
        int fps = p.getInt(PREF_FPS, defaultFps());
        String touch = p.getString(PREF_TOUCH, "auto");
        int rumble = p.getInt(PREF_RUMBLE, 3);

        // status pills
        m.pills.add(getString(installed ? R.string.pill_installed : R.string.pill_missing));
        m.pills.add(getString(R.string.pill_version, BuildConfig.VERSION_NAME + " · " + buildLabel()));
        m.pills.add(getString(R.string.pill_driver, drivers));
        String zfMode = zeroFgMode(p);
        if (!"off".equals(zfMode)) {
            m.pills.add(getString(R.string.pill_zerofg, getString(zeroFgModeLabel(zfMode))));
        }
        String fsrMode = p.getString(PREF_FSR_MODE, "off");
        if (!"off".equals(fsrMode)) {
            String fsrLabel = getString(fsrShortRes(fsrMode));
            if ("easu_rcas".equals(fsrMode)) {
                fsrLabel += " · " + getString(fsrSharpRes(p.getString(PREF_FSR_SHARPNESS, "medium")));
            }
            m.pills.add(getString(R.string.pill_fsr, fsrLabel));
        }
        m.homeNote = getString(R.string.home_legal_note);

        UiModel.Row start = actionRow("start",
                getString(R.string.home_start_title),
                getString(installed ? R.string.home_start_sub : R.string.home_start_sub_missing),
                UiModel.ICON_PLAY);
        start.disabled = !installed;
        if (!installed) start.value = getString(R.string.home_start_meta_missing);
        m.rows.add(start);

        String gfxSub = getString(R.string.home_graphics_sub, presetShort(preset), resShort(res), fps);
        UiModel.Row gfx = actionRow("nav_graphics", getString(R.string.title_graphics), gfxSub, UiModel.ICON_GRAPHICS);
        m.rows.add(gfx);

        UiModel.Row ctl = actionRow("nav_controls", getString(R.string.title_controls),
                getString(R.string.home_controls_sub, touchShort(touch), getString(rumbleShortRes(rumble))),
                UiModel.ICON_CONTROLS);
        m.rows.add(ctl);

        String gdSub = installed
                ? getString(R.string.home_gamedata_sub, fmtSize(used), sourceLabel(found))
                : getString(R.string.home_gamedata_missing);
        UiModel.Row gd = actionRow("nav_gamedata", getString(R.string.title_gamedata), gdSub, UiModel.ICON_DATA);
        m.rows.add(gd);

        UiModel.Row tools = actionRow("nav_tools", getString(R.string.title_tools),
                getString(R.string.home_tools_sub), UiModel.ICON_TOOLS);
        m.rows.add(tools);

        UiModel.Row about = actionRow("nav_about", getString(R.string.title_about),
                getString(R.string.home_about_sub, BuildConfig.VERSION_NAME), UiModel.ICON_INFO);
        m.rows.add(about);
    }

    private static final int NOTE_APPLY = R.string.detail_apply_note;

    private void buildGraphics(UiModel m, SharedPreferences p) {
        m.title = getString(R.string.title_graphics);
        m.tabs.add(getString(R.string.tab_performance));
        m.tabs.add(getString(R.string.tab_picture));
        m.tabs.add(getString(R.string.tab_driver));
        m.tab = gfxTab;
        m.chip = getString(R.string.chip_device, Build.MODEL, driverShort(p));

        String preset = p.getString(PREF_PRESET, defaultPreset());
        String[] presetIds = {"low", "balanced", "high"};
        int[] presetSubs = {R.string.preset_low_short, R.string.preset_balanced_short, R.string.preset_high_short};

        if (gfxTab == 0) {
            for (int i = 0; i < presetIds.length; i++) {
                UiModel.Preset pr = new UiModel.Preset();
                pr.id = presetIds[i];
                pr.title = presetShort(presetIds[i]);
                pr.l1 = getString(presetSubs[i]);
                pr.inUse = presetIds[i].equals(preset);
                pr.recommended = presetIds[i].equals(defaultPreset());
                pr.l2 = pr.recommended ? getString(R.string.preset_recommended) : "";
                m.presets.add(pr);
            }
            int pIdx = indexOf(presetIds, preset);
            m.rows.add(adjustRow("preset", getString(R.string.setting_preset_title),
                    getString(R.string.setting_preset_sub), presetShort(preset), pIdx, 3));
            settingDetail(m, "preset", R.string.setting_preset_title, R.string.setting_preset_detail,
                    presetShort(preset), presetShort(defaultPreset()), NOTE_APPLY);

            int fps = p.getInt(PREF_FPS, defaultFps());
            int[] fpsOrder = {30, 48, 60};
            m.rows.add(adjustRow("fps", getString(R.string.setting_fps_title),
                    getString(R.string.setting_fps_sub), fpsShort(fps), indexOf(fpsOrder, fps), 3));
            settingDetail(m, "fps", R.string.setting_fps_title, R.string.setting_fps_detail,
                    fpsShort(fps), fpsShort(defaultFps()), NOTE_APPLY);

            String zfMode = zeroFgMode(p);
            int zfRes = zeroFgModeLabel(zfMode);
            m.rows.add(adjustRow("zerofg", getString(R.string.setting_zerofg_title),
                    getString(R.string.setting_zerofg_sub), getString(zfRes),
                    indexOf(new String[]{"off", "adaptive", "priority"}, zfMode), 3));
            settingDetail(m, "zerofg", R.string.setting_zerofg_title, R.string.setting_zerofg_detail,
                    getString(zfRes), getString(R.string.zerofg_mode_adaptive), R.string.setting_zerofg_note);

            String il = p.getString(PREF_INTERLACED, "auto");
            int ilRes = "on".equals(il) ? R.string.opt_on : "off".equals(il) ? R.string.opt_off : R.string.opt_auto;
            m.rows.add(adjustRow("interlaced", getString(R.string.setting_interlaced_title),
                    getString(R.string.setting_interlaced_sub), getString(ilRes),
                    indexOf(new String[]{"auto", "on", "off"}, il), 3));
            settingDetail(m, "interlaced", R.string.setting_interlaced_title, R.string.setting_interlaced_detail,
                    getString(ilRes), getString(R.string.opt_auto), NOTE_APPLY);

            int fq = p.getInt(PREF_FRAME_QUEUE, 1);
            int fqRes = fq == 2 ? R.string.fq_val_2 : fq == 3 ? R.string.fq_val_3 : R.string.fq_val_1;
            m.rows.add(adjustRow("framequeue", getString(R.string.setting_fq_title),
                    getString(R.string.setting_fq_sub), getString(fqRes), indexOf(new int[]{1, 2, 3}, fq), 3));
            settingDetail(m, "framequeue", R.string.setting_fq_title, R.string.setting_fq_detail,
                    getString(fqRes), getString(R.string.fq_val_1), NOTE_APPLY);

            String cpus = p.getString(PREF_CPU_CORES, "auto");
            String cpuVal = "auto".equals(cpus) ? getString(R.string.opt_auto) : cpus;
            m.rows.add(adjustRow("cpu", getString(R.string.setting_cpu_title),
                    getString(R.string.setting_cpu_sub), cpuVal,
                    indexOf(new String[]{"auto", "6", "4", "8"}, cpus), 4));
            settingDetail(m, "cpu", R.string.setting_cpu_title, R.string.setting_cpu_detail,
                    cpuVal, getString(R.string.opt_auto), NOTE_APPLY);

            String sh = p.getString(PREF_SHADER_THREADS, "2");
            m.rows.add(adjustRow("shader", getString(R.string.setting_shader_title),
                    getString(R.string.setting_shader_sub), sh, indexOf(new String[]{"2", "4"}, sh), 2));
            settingDetail(m, "shader", R.string.setting_shader_title, R.string.setting_shader_detail,
                    sh, "2", NOTE_APPLY);
        } else if (gfxTab == 1) {
            String res = DisplayResolution.normalizeRes(p.getString(PREF_RES, defaultRes()));
            String asp = DisplayResolution.normalizeMode(p.getString(PREF_ASPECT, DisplayResolution.DEFAULT_MODE));
            DisplayResolution.Layout layout = DisplayResolution.computeForActivity(this, asp, res);
            String computed = layout.renderToOutput();
            String[] resOrder = DisplayResolution.RES_MODES;
            m.rows.add(adjustRow("res", getString(R.string.setting_res_title),
                    computed, resShort(res), indexOf(resOrder, res), resOrder.length));
            settingDetail(m, "res", R.string.setting_res_title, R.string.setting_res_detail,
                    resShort(res), resShort(defaultRes()), NOTE_APPLY,
                    getString(R.string.pair_render_output), computed);

            String aspLabel = aspectShort(asp);
            m.rows.add(adjustRow("aspect", getString(R.string.setting_aspect_title),
                    computed, aspLabel,
                    indexOf(DisplayResolution.MODES, asp), DisplayResolution.MODES.length));
            settingDetail(m, "aspect", R.string.setting_aspect_title, R.string.setting_aspect_detail,
                    aspLabel, getString(R.string.aspect_full_cutout), NOTE_APPLY,
                    getString(R.string.pair_render_output), computed);

            String fsrMode = p.getString(PREF_FSR_MODE, "off");
            String fsrVal = getString(fsrShortRes(fsrMode));
            m.rows.add(adjustRow("fsr", getString(R.string.setting_fsr_title),
                    getString(R.string.setting_fsr_sub), fsrVal,
                    indexOf(new String[]{"off", "easu", "easu_rcas"}, fsrMode), 3));
            settingDetail(m, "fsr", R.string.setting_fsr_title, R.string.setting_fsr_detail,
                    fsrVal, getString(R.string.opt_off), R.string.setting_fsr_note);

            String fsrSharp = p.getString(PREF_FSR_SHARPNESS, "medium");
            String fsrSharpVal = getString(fsrSharpRes(fsrSharp));
            UiModel.Row fsrSharpRow = adjustRow("fsrsharp", getString(R.string.setting_fsr_sharp_title),
                    getString(R.string.setting_fsr_sharp_sub), fsrSharpVal,
                    indexOf(new String[]{"low", "medium", "high"}, fsrSharp), 3);
            fsrSharpRow.disabled = !"easu_rcas".equals(fsrMode);
            m.rows.add(fsrSharpRow);
            settingDetail(m, "fsrsharp", R.string.setting_fsr_sharp_title, R.string.setting_fsr_sharp_detail,
                    fsrSharpVal, getString(R.string.sharp_medium), R.string.setting_fsr_sharp_note);

            boolean tbdr = p.getBoolean(PREF_TBDR_SAFE, false);
            int tbdrRes = tbdr ? R.string.opt_on : R.string.opt_off;
            m.rows.add(adjustRow("tbdr", getString(R.string.setting_tbdr_title),
                    getString(R.string.setting_tbdr_sub), getString(tbdrRes), tbdr ? 1 : 0, 2));
            settingDetail(m, "tbdr", R.string.setting_tbdr_title, R.string.setting_tbdr_detail,
                    getString(tbdrRes), getString(R.string.opt_off), NOTE_APPLY);

            boolean hud = p.getBoolean(PREF_FPS_HUD, false);
            int hudRes = hud ? R.string.opt_on : R.string.opt_off;
            m.rows.add(adjustRow("hud", getString(R.string.setting_hud_title),
                    getString(R.string.setting_hud_sub), getString(hudRes), hud ? 1 : 0, 2));
            settingDetail(m, "hud", R.string.setting_hud_title, R.string.setting_hud_detail,
                    getString(hudRes), getString(R.string.opt_off), NOTE_APPLY);
        } else {
            List<String> modes = driverModes();
            String curMode = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
            int modeIdx = modes.indexOf(curMode);
            if (modeIdx < 0) modeIdx = 0;
            m.rows.add(adjustRow("driver", getString(R.string.setting_driver_title),
                    getString(R.string.setting_driver_sub), driverShort(p), modeIdx, modes.size()));
            settingDetail(m, "driver", R.string.setting_driver_title, R.string.setting_driver_detail,
                    driverLabel(p), getString(R.string.drv_val_auto), R.string.setting_driver_note);

            m.rows.add(actionRow("import_driver", getString(R.string.action_import_driver_title),
                    getString(R.string.action_import_driver_sub), UiModel.ICON_DRIVER));
            actionDetail(m, "import_driver", R.string.action_import_driver_title,
                    R.string.action_import_driver_detail, null);

            VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
            if (cd != null) {
                m.rows.add(actionRow("remove_driver", getString(R.string.action_remove_driver_title),
                        getString(R.string.action_remove_driver_sub), UiModel.ICON_DELETE));
                actionDetail(m, "remove_driver", R.string.action_remove_driver_title,
                        R.string.action_remove_driver_detail, null,
                        getString(R.string.pair_current), cd.name);
            }

            String dxvk = p.getString(PREF_DXVK_VER, "2.6.9");
            int dxvkRes = "2.6.9".equals(dxvk) ? R.string.dxvk_269 : R.string.dxvk_192;
            m.rows.add(adjustRow("dxvk", getString(R.string.setting_dxvk_title),
                    getString(R.string.setting_dxvk_sub), getString(dxvkRes),
                    indexOf(new String[]{"1.9.2", "2.6.9"}, dxvk), 2));
            settingDetail(m, "dxvk", R.string.setting_dxvk_title, R.string.setting_dxvk_detail,
                    getString(dxvkRes), getString(R.string.dxvk_269), NOTE_APPLY);

            String async = p.getString(PREF_DXVK_ASYNC, "gpl_async");
            int asyncRes = "async".equals(async) ? R.string.async_only : "off".equals(async) ? R.string.async_off : R.string.async_gpl;
            m.rows.add(adjustRow("async", getString(R.string.setting_async_title),
                    getString(R.string.setting_async_sub), getString(asyncRes),
                    indexOf(new String[]{"gpl_async", "async", "off"}, async), 3));
            settingDetail(m, "async", R.string.setting_async_title, R.string.setting_async_detail,
                    getString(asyncRes), getString(R.string.async_gpl), NOTE_APPLY);

            String vram = p.getString(PREF_VRAM_MB, "auto");
            int vramRes = "2048".equals(vram) ? R.string.vram_2g : "3072".equals(vram) ? R.string.vram_3g
                    : "4096".equals(vram) ? R.string.vram_4g : "6144".equals(vram) ? R.string.vram_6g : R.string.vram_auto;
            m.rows.add(adjustRow("vram", getString(R.string.setting_vram_title),
                    getString(R.string.setting_vram_sub), getString(vramRes),
                    indexOf(new String[]{"auto", "2048", "3072", "4096", "6144"}, vram), 5));
            settingDetail(m, "vram", R.string.setting_vram_title, R.string.setting_vram_detail,
                    getString(vramRes), getString(R.string.vram_auto), NOTE_APPLY);

            boolean turbo = p.getBoolean(PREF_ADRENO_TURBO, false);
            int turboRes = turbo ? R.string.opt_on : R.string.opt_off;
            m.rows.add(adjustRow("turbo", getString(R.string.setting_turbo_title),
                    getString(R.string.setting_turbo_sub), getString(turboRes), turbo ? 1 : 0, 2));
            settingDetail(m, "turbo", R.string.setting_turbo_title, R.string.setting_turbo_detail,
                    getString(turboRes), getString(R.string.opt_off), NOTE_APPLY);
        }
    }

    private void buildControls(UiModel m, SharedPreferences p) {
        m.title = getString(R.string.title_controls);

        String touch = p.getString(PREF_TOUCH, "auto");
        int touchRes = "on".equals(touch) ? R.string.touch_val_on : "off".equals(touch) ? R.string.touch_val_off : R.string.touch_val_auto;
        m.rows.add(adjustRow("touch", getString(R.string.setting_touch_title),
                getString(R.string.setting_touch_sub), getString(touchRes),
                indexOf(new String[]{"auto", "on", "off"}, touch), 3));
        settingDetail(m, "touch", R.string.setting_touch_title, R.string.setting_touch_detail,
                getString(touchRes), getString(R.string.touch_val_auto), NOTE_APPLY);

        int rumble = p.getInt(PREF_RUMBLE, 3);
        m.rows.add(adjustRow("rumble", getString(R.string.setting_rumble_title),
                getString(R.string.setting_rumble_sub), getString(rumbleShortRes(rumble)),
                indexOf(new int[]{3, 1, 2, 0}, rumble), 4));
        settingDetail(m, "rumble", R.string.setting_rumble_title, R.string.setting_rumble_detail,
                getString(rumbleShortRes(rumble)), getString(R.string.rumble_both), NOTE_APPLY);

        float sens = p.getFloat(PREF_MOUSE_SENS, 1.0f);
        String sensVal = String.format(Locale.ROOT, "%.1f×", sens);
        m.rows.add(adjustRow("mousesens", getString(R.string.setting_mousesens_title),
                getString(R.string.setting_mousesens_sub), sensVal,
                Math.round((sens - 0.5f) / 0.1f), 16));
        settingDetail(m, "mousesens", R.string.setting_mousesens_title, R.string.setting_mousesens_detail,
                sensVal, "1.0×", NOTE_APPLY);

        float opacity = p.getFloat(PREF_TOUCH_OPACITY, 0.75f);
        String opVal = String.format(Locale.ROOT, "%.0f %%", opacity * 100f);
        m.rows.add(adjustRow("opacity", getString(R.string.setting_opacity_title),
                getString(R.string.setting_opacity_sub), opVal,
                Math.round((opacity - 0.30f) / 0.05f), 15));
        settingDetail(m, "opacity", R.string.setting_opacity_title, R.string.setting_opacity_detail,
                opVal, "75 %", NOTE_APPLY);

        float scale = p.getFloat(PREF_TOUCH_SCALE, 1.0f);
        String scVal = String.format(Locale.ROOT, "%.0f %%", scale * 100f);
        m.rows.add(adjustRow("scale", getString(R.string.setting_scale_title),
                getString(R.string.setting_scale_sub), scVal,
                Math.round((scale - 0.80f) / 0.05f), 11));
        settingDetail(m, "scale", R.string.setting_scale_title, R.string.setting_scale_detail,
                scVal, "100 %", NOTE_APPLY);
    }

    private void buildGameData(UiModel m, SharedPreferences p) {
        m.title = getString(R.string.title_gamedata);
        File found = gameDir(this);
        boolean installed = GameImporter.installed(found);
        long used = installed ? dirSize(found) : 0L;
        File target = bestImportDir(this);
        long free = GameImporter.freeBytes(target);

        m.storageTitle = getString(R.string.gamedata_storage_title);
        m.storageText = getString(R.string.gamedata_storage_line, fmtSize(used), fmtSize(free));
        long total = used + free;
        m.storageFrac = total > 0 ? (float) used / (float) total : 0f;

        m.rows.add(actionRow("import_folder", getString(R.string.action_import_folder_title),
                getString(R.string.action_import_folder_sub), UiModel.ICON_DATA));
        UiModel.Detail fd = new UiModel.Detail(getString(R.string.action_import_folder_title),
                getString(R.string.action_import_folder_detail) + "\n" + getString(R.string.gamedata_target_line,
                        target.getAbsolutePath(), free / 1e9));
        m.details.put("import_folder", fd);

        m.rows.add(actionRow("import_pack", getString(R.string.action_import_pack_title),
                getString(R.string.action_import_pack_sub), UiModel.ICON_DATA));
        actionDetail(m, "import_pack", R.string.action_import_pack_title,
                R.string.action_import_pack_detail, null);

        long cache = cacheSizeBytes();
        String cacheStr = cache <= 0L ? getString(R.string.status_jit_cache_empty) : fmtSize(cache);
        UiModel.Row clear = actionRow("clear_cache", getString(R.string.action_clear_cache_title, cacheStr),
                getString(R.string.action_clear_cache_sub), UiModel.ICON_DELETE);
        clear.disabled = cache <= 0L;
        m.rows.add(clear);
        actionDetail(m, "clear_cache", R.string.action_clear_cache_title,
                R.string.action_clear_cache_detail, null);
    }

    private void buildTools(UiModel m, SharedPreferences p) {
        m.title = getString(R.string.title_tools);

        m.rows.add(actionRow("copy_log", getString(R.string.action_copy_log_title),
                getString(R.string.action_copy_log_sub), UiModel.ICON_COPY));
        actionDetail(m, "copy_log", R.string.action_copy_log_title,
                R.string.action_copy_log_detail, null);

        m.rows.add(actionRow("export_log", getString(R.string.action_export_log_title),
                getString(R.string.action_export_log_sub), UiModel.ICON_EXPORT));
        actionDetail(m, "export_log", R.string.action_export_log_title,
                R.string.action_export_log_detail, null);

        boolean perf = p.getBoolean(PREF_PERF_LOG, true);
        int perfRes = perf ? R.string.opt_on : R.string.opt_off;
        m.rows.add(adjustRow("perflog", getString(R.string.setting_perflog_title),
                getString(R.string.setting_perflog_sub), getString(perfRes), perf ? 1 : 0, 2));
        settingDetail(m, "perflog", R.string.setting_perflog_title, R.string.setting_perflog_detail,
                getString(perfRes), getString(R.string.opt_on), NOTE_APPLY);

        boolean gpu = p.getBoolean(PREF_GPU_PROF, false);
        int gpuRes = gpu ? R.string.opt_on : R.string.opt_off;
        m.rows.add(adjustRow("gpuprof", getString(R.string.setting_gpuprof_title),
                getString(R.string.setting_gpuprof_sub), getString(gpuRes), gpu ? 1 : 0, 2));
        settingDetail(m, "gpuprof", R.string.setting_gpuprof_title, R.string.setting_gpuprof_detail,
                getString(gpuRes), getString(R.string.opt_off), NOTE_APPLY);
    }

    private void buildAbout(UiModel m, SharedPreferences p) {
        m.title = getString(R.string.title_about);
        m.aboutTitle = getString(R.string.app_name);
        m.aboutIntro = getString(R.string.about_intro);
        m.aboutFoot = getString(R.string.about_legal);

        String soc = "—";
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) soc = Build.SOC_MODEL;
        String gpu = readSmallFile(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        if (gpu.isEmpty()) gpu = "—";
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        String mem = "—";
        if (am != null) {
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            if (mi.totalMem > 0L) mem = String.format(Locale.ROOT, "%.0f GB", mi.totalMem / 1073741824.0);
        }
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_version),
                BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") · " + buildLabel()});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_device),
                (Build.MANUFACTURER + " " + Build.MODEL).trim()});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_soc), soc});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_gpu), gpu});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_android),
                Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_memory), mem});
        m.aboutPairs.add(new String[]{getString(R.string.about_pair_package), getPackageName()});

        m.rows.add(actionRow("link_fork_author", getString(R.string.fork_author_title),
                getString(R.string.fork_author_sub), UiModel.ICON_LINK));
        actionDetail(m, "link_fork_author", R.string.fork_author_title,
                R.string.fork_author_detail, URL_FORK_AUTHOR);

        m.rows.add(actionRow("link_github", getString(R.string.link_github_title),
                getString(R.string.link_github_sub), UiModel.ICON_LINK));
        actionDetail(m, "link_github", R.string.link_github_title, R.string.link_github_detail, URL_GITHUB);

        m.rows.add(actionRow("link_discord", getString(R.string.link_discord_title),
                getString(R.string.link_discord_sub), UiModel.ICON_LINK));
        actionDetail(m, "link_discord", R.string.link_discord_title, R.string.link_discord_detail, URL_DISCORD);

        m.rows.add(actionRow("link_youtube", getString(R.string.link_youtube_title),
                getString(R.string.link_youtube_sub), UiModel.ICON_LINK));
        actionDetail(m, "link_youtube", R.string.link_youtube_title, R.string.link_youtube_detail, URL_YOUTUBE);

        m.rows.add(actionRow("licences", getString(R.string.link_licences_title),
                getString(R.string.link_licences_sub), UiModel.ICON_INFO));
        actionDetail(m, "licences", R.string.link_licences_title, R.string.link_licences_detail, null);
    }

    // ------------------------------------------------------------------ import and launch

    private void unpack(File pack, Runnable afterwards) {
        if (view != null) view.setBusy(true, getString(R.string.busy_extract_title), "", 0);
        File dest = bestImportDir(this);
        importer = new GameImporter(this, dest, (file, done, total, bps) -> {
            int permille = total > 0 ? (int) (done * 1000 / total) : 0;
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            String text = getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate);
            ui.post(() -> { if (view != null) view.setBusyProgress(text, permille); });
        });
        final GameImporter imp = importer;
        final android.os.ParcelFileDescriptor pfd = packFd;
        new Thread(() -> {
            GameImporter.Result r;
            if (pfd != null) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel(), afterwards);
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, String.valueOf(e.getMessage())));
                }
            } else {
                r = imp.extractPack(pack, afterwards);
            }
            final GameImporter.Result res = r;
            ui.post(() -> {
                importer = null;
                if (packFd != null) { try { packFd.close(); } catch (Exception ignored) { } packFd = null; }
                if (view != null) view.setBusy(false, null, null, 0);
                refresh();
                boolean ok = GameImporter.installed(gameDir(this));
                statusMsg = ok ? getString(R.string.status_ready_to_play, res.message) : res.message;
                rebuild();
            });
        }, "unpack").start();
    }

    private void startGame() {
        File dir = gameDir(this);
        if (!GameImporter.installed(dir)) {
            setStatus(getString(R.string.home_start_sub_missing));
            return;
        }
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        Intent i = new Intent(this, Re2Activity.class);
        i.putExtra("game_dir", dir.getAbsolutePath());
        i.putExtra("user_dir", userDir(this).getAbsolutePath());
        i.putExtra("save_dir", saveDir(this).getAbsolutePath());
        i.putExtra("res_mode", DisplayResolution.normalizeRes(p.getString(PREF_RES, defaultRes())));
        i.putExtra("gfx_preset", p.getString(PREF_PRESET, defaultPreset()));
        i.putExtra("fps_cap", p.getInt(PREF_FPS, defaultFps()));
        i.putExtra("touch_mode", p.getString(PREF_TOUCH, "auto"));
        i.putExtra("fps_hud", p.getBoolean(PREF_FPS_HUD, false));
        i.putExtra("adreno_turbo", p.getBoolean(PREF_ADRENO_TURBO, false));
        i.putExtra("perf_log", p.getBoolean(PREF_PERF_LOG, true));
        i.putExtra("cpu_cores", p.getString(PREF_CPU_CORES, "auto"));
        i.putExtra("shader_threads", p.getString(PREF_SHADER_THREADS, "2"));
        i.putExtra("aspect_mode", DisplayResolution.normalizeMode(p.getString(PREF_ASPECT, DisplayResolution.DEFAULT_MODE)));
        i.putExtra("interlaced_mode", p.getString(PREF_INTERLACED, "auto"));
        i.putExtra("gpu_prof", p.getBoolean(PREF_GPU_PROF, false));
        i.putExtra("frame_queue", p.getInt(PREF_FRAME_QUEUE, 1));
        i.putExtra("tbdr_safe", p.getBoolean(PREF_TBDR_SAFE, false));
        String overrideDxvk = getIntent() != null ? getIntent().getStringExtra("dxvk_ver") : null;
        i.putExtra("dxvk_ver", overrideDxvk != null ? overrideDxvk : p.getString(PREF_DXVK_VER, "2.6.9"));
        i.putExtra("fsr_mode", p.getString(PREF_FSR_MODE, "off"));
        i.putExtra("fsr_sharpness", p.getString(PREF_FSR_SHARPNESS, "medium"));
        i.putExtra("dxvk_async", p.getString(PREF_DXVK_ASYNC, "gpl_async"));
        i.putExtra("vram_mb", p.getString(PREF_VRAM_MB, "auto"));
        i.putExtra("rumble_mode", p.getInt(PREF_RUMBLE, 3));
        i.putExtra("mouse_sens", p.getFloat(PREF_MOUSE_SENS, 1.0f));
        i.putExtra("zerofg_mode", zeroFgMode(p));
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            i.putExtra("vk_driver", "custom");
            i.putExtra("vk_dir", cd.dirPath);
            i.putExtra("vk_lib", cd.libName);
            i.putExtra("vk_name", cd.name);
        } else {
            i.putExtra("vk_driver", p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"));
        }
        startActivity(i);
    }

    private void pickPack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        startActivityForResult(i, PICK_PACK);
    }

    private void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, PICK_DRIVER);
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(i, PICK_FOLDER);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == EXPORT_LOG && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    byte[] payload = buildExportLog().getBytes(StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new java.io.IOException("openOutputStream returned null");
                        os.write(payload);
                        os.flush();
                    }
                    int kb = Math.max(1, (payload.length + 1023) / 1024);
                    ui.post(() -> setStatus(getString(R.string.status_log_exported, kb)));
                } catch (Exception e) {
                    ui.post(() -> setStatus(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()))));
                }
            }, "log-export").start();
            return;
        }
        if (req == PICK_DRIVER && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    VulkanDriverManager.CustomDriver drv = VulkanDriverManager.importUri(this, uri);
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(VulkanDriverManager.PREF_DRIVER_MODE, "custom:" + drv.id).apply();
                    ui.post(() -> setStatus(getString(R.string.drv_imported, drv.name)));
                } catch (Exception e) {
                    ui.post(() -> setStatus(getString(R.string.drv_import_failed, String.valueOf(e.getMessage()))));
                }
            }, "drv-import").start();
            return;
        }
        if (req == PICK_PACK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri doc = data.getData();
            try {
                packFd = getContentResolver().openFileDescriptor(doc, "r");
                if (packFd == null) { setStatus(getString(R.string.status_pack_unreadable)); return; }
                unpack(null, () -> {
                    try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), doc); } catch (Exception ignored) { }
                });
            } catch (Exception e) {
                setStatus(getString(R.string.status_pack_unreadable_err, String.valueOf(e.getMessage())));
            }
            return;
        }
        if (req != PICK_FOLDER || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        if (view != null) view.setBusy(true, getString(R.string.busy_import_title), "", 0);
        File dest = bestImportDir(this);
        importer = new GameImporter(this, dest, (file, done, total, bps) -> {
            int permille = total > 0 ? (int) (done * 1000 / total) : 0;
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            String text = getString(R.string.progress_copying, file, done / 1e9, total / 1e9, rate);
            ui.post(() -> { if (view != null) view.setBusyProgress(text, permille); });
        });
        new Thread(() -> {
            GameImporter.Result r = importer.importTree(tree);
            ui.post(() -> {
                importer = null;
                if (view != null) view.setBusy(false, null, null, 0);
                refresh();
                if (!r.ok || !GameImporter.installed(gameDir(this))) statusMsg = r.message;
                else statusMsg = getString(R.string.status_ready_to_play, r.message);
                rebuild();
            });
        }, "import").start();
    }
}
