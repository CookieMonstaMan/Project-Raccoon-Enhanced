package ch.plum.re2recomp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Runs RE Engine (2019) via Clean-Room Cranelift Lazy JIT:
 * SDL3 hosts the Vulkan surface, input and audio; libmain.so hosts the Win64 runtime,
 * Cranelift ARM64 JIT, WASAPI audio sink, libadrenotools Vulkan loader, and Direct3D 11 via DXVK Native.
 */
public class Re2Activity extends SDLActivity {
    private PadView padView;
    private String touchMode = "auto";
    private String displayMode = DisplayResolution.DEFAULT_MODE;
    private String resolutionMode = DisplayResolution.DEFAULT_RES;
    /* Current layout published to PadView for aspect-aware input mapping. */
    static volatile int sRenderW = 1280, sRenderH = 720;
    static volatile int sOutW = 1280, sOutH = 720;
    static volatile int sDstX = 0, sDstY = 0, sDstW = 1280, sDstH = 720;
    private static volatile Vibrator sVibrator;

    private java.util.Properties readTestOverride(android.content.Intent in) {
        java.util.Properties p = new java.util.Properties();
        try {
            String udir = (in != null && in.hasExtra("user_dir")) ? in.getStringExtra("user_dir") : null;
            if (udir == null) udir = new java.io.File(getExternalFilesDir(null), "user").getAbsolutePath();
            java.io.File f = new java.io.File(udir, "test_override.txt");
            if (f.exists()) try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) { p.load(fis); }
        } catch (Throwable ignored) { }
        return p;
    }
    private static boolean ovBool(java.util.Properties p, String k, boolean d) {
        if (!p.containsKey(k)) return d;
        String v = p.getProperty(k, "").trim().toLowerCase(java.util.Locale.US);
        return v.equals("1") || v.equals("true") || v.equals("on") || v.equals("yes");
    }
    private static String ovStr(java.util.Properties p, String k, String d) {
        return p.containsKey(k) ? p.getProperty(k, d).trim() : d;
    }
    private static int ovInt(java.util.Properties p, String k, int d) {
        try { return p.containsKey(k) ? Integer.parseInt(p.getProperty(k, "").trim()) : d; }
        catch (Throwable t) { return d; }
    }

    @SuppressWarnings("deprecation")
    private void initVibrator() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) sVibrator = vm.getDefaultVibrator();
            }
            if (sVibrator == null) {
                sVibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (sVibrator != null && !sVibrator.hasVibrator()) sVibrator = null;
        } catch (Throwable ignored) {
            sVibrator = null;
        }
    }

    /** Called from native XInputSetState() thread when Phone rumble is enabled. */
    @SuppressWarnings("deprecation")
    public static void onNativeRumble(int left, int right) {
        Vibrator v = sVibrator;
        if (v == null) return;
        try {
            int l = Math.max(0, Math.min(65535, left));
            int r = Math.max(0, Math.min(65535, right));
            int strength = Math.max(Math.max(l, r), (l * 3 + r * 2) / 5);
            if (strength < 1500) {
                v.cancel();
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                int amp = Math.max(24, Math.min(255, (strength * 255) / 65535));
                v.vibrate(VibrationEffect.createOneShot(180, amp));
            } else {
                v.vibrate(180);
            }
        } catch (Throwable ignored) { }
    }

    @Override protected String[] getLibraries() {
        return new String[] { "SDL3", "main" };
    }

    static boolean hasBundledAot(android.content.Context ctx) {
        try {
            String[] list = ctx.getAssets().list("aot");
            if (list != null) {
                for (String f : list) {
                    if (f != null && f.endsWith(".bin")) return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    static void seedBundledAotCache(android.content.Context ctx, File cacheDir) {
        if (ctx == null || cacheDir == null) return;
        try {
            String[] list = ctx.getAssets().list("aot");
            if (list == null || list.length == 0) return;
            if (!cacheDir.exists()) cacheDir.mkdirs();
            byte[] buf = new byte[262144];
            for (String name : list) {
                if (name == null || !name.endsWith(".bin")) continue;
                File out = new File(cacheDir, name);
                long assetLen = -1;
                try (android.content.res.AssetFileDescriptor afd = ctx.getAssets().openFd("aot/" + name)) {
                    assetLen = afd.getLength();
                } catch (Throwable ignored) { }
                if (out.exists() && assetLen > 0 && out.length() >= assetLen) continue;
                File tmp = new File(cacheDir, name + ".tmp");
                try (InputStream is = ctx.getAssets().open("aot/" + name);
                     FileOutputStream fos = new FileOutputStream(tmp)) {
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                }
                if (out.exists()) out.delete();
                if (tmp.renameTo(out)) {
                    Log.i("RE2Recomp", "Seeded bundled ARM64 AOT bundle: " + out.getName() + " (" + (out.length() >> 20) + " MiB)");
                }
            }
        } catch (Throwable t) {
            Log.w("RE2Recomp", "seedBundledAotCache failed: " + t);
        }
    }

    @Override protected String[] getArguments() {
        String g = getIntent() != null ? getIntent().getStringExtra("game_dir") : null;
        String u = getIntent() != null ? getIntent().getStringExtra("user_dir") : null;
        String userPath = u != null ? u : Launcher.userDir(this).getAbsolutePath();
        seedBundledAotCache(this, new File(userPath, "jit_cache"));
        return new String[] {
            g != null ? g : Launcher.gameDir(this).getAbsolutePath(),
            userPath
        };
    }

    static native void nativeSetPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeTap(float x, float y);
    static native void nativeLook(float dx, float dy);
    static native void nativeKey(int vk, boolean down);
    static native void nativeMouseMove(float x, float y, boolean relative);
    static native void nativeMouseButton(int btn, boolean down);
    static native void nativeMouseWheel(int wheel);
    static native boolean nativeCursorShown();
    static native void nativeBindHost();
    static native void nativeSetRumbleMode(int mode);
    static native void nativeSetMouseSens(float sens);
    static native int nativeGetFpsTenths();
    static native int nativeGetGeneratedFpsTenths();
    static native String nativeGetDxvkName();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (mSurface == null) return;
        // Draw edge-to-edge across the cutout so full_cutout can use the whole display; the
        // calculated output rect (and PadView in fit_screen) still keeps controls in the safe area.
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                android.view.WindowManager.LayoutParams wlp = getWindow().getAttributes();
                wlp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(wlp);
            } catch (Throwable ignored) { }
        }
        initVibrator();
        try { nativeBindHost(); } catch (Throwable ignored) { }
        android.content.Intent in = getIntent();
        SharedPreferences prefs = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
        java.util.Properties hpOv = readTestOverride(in);
        touchMode = (in != null && in.hasExtra("touch_mode")) ? in.getStringExtra("touch_mode") : prefs.getString(Launcher.PREF_TOUCH, "auto");
        touchMode = ovStr(hpOv, "touch_mode", touchMode);
        if (mLayout != null) {
            mLayout.setBackgroundColor(Color.BLACK);
            padView = new PadView(this, touchMode);
            padView.setGameSurface(mSurface);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                mSurface.setOnCapturedPointerListener((v, ev) -> padView != null && padView.handleCapturedPointerEvent(ev));
            }
            mLayout.addView(padView,
                    new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mSurface.requestFocus();
        }

        /* Accessible saves in Android/media/<pkg>/saves */
        String saveDir = (in != null && in.hasExtra("save_dir")) ? in.getStringExtra("save_dir") : Launcher.saveDir(this).getAbsolutePath();
        nativeSetenv("W64_SAVEDIR", saveDir);

        /* Graphics preset, FPS cap, and performance tuning switches */
        String preset = (in != null && in.hasExtra("gfx_preset")) ? in.getStringExtra("gfx_preset") : prefs.getString(Launcher.PREF_PRESET, "balanced");
        int fpsCap = (in != null && in.hasExtra("fps_cap")) ? in.getIntExtra("fps_cap", 60) : prefs.getInt(Launcher.PREF_FPS, 60);
        boolean fpsHud = (in != null && in.hasExtra("fps_hud")) ? in.getBooleanExtra("fps_hud", false) : prefs.getBoolean(Launcher.PREF_FPS_HUD, false);
        boolean adrenoTurbo = (in != null && in.hasExtra("adreno_turbo")) ? in.getBooleanExtra("adreno_turbo", false) : prefs.getBoolean(Launcher.PREF_ADRENO_TURBO, false);
        boolean perfLog = (in != null && in.hasExtra("perf_log")) ? in.getBooleanExtra("perf_log", true) : prefs.getBoolean(Launcher.PREF_PERF_LOG, true);
        String cpuCores = (in != null && in.hasExtra("cpu_cores")) ? in.getStringExtra("cpu_cores") : prefs.getString(Launcher.PREF_CPU_CORES, "auto");
        String shaderThreads = (in != null && in.hasExtra("shader_threads")) ? in.getStringExtra("shader_threads") : prefs.getString(Launcher.PREF_SHADER_THREADS, "2");
        String aspectMode = (in != null && in.hasExtra("aspect_mode")) ? in.getStringExtra("aspect_mode") : prefs.getString(Launcher.PREF_ASPECT, DisplayResolution.DEFAULT_MODE);
        String interlacedMode = (in != null && in.hasExtra("interlaced_mode")) ? in.getStringExtra("interlaced_mode") : prefs.getString(Launcher.PREF_INTERLACED, "auto");
        boolean gpuProf = (in != null && in.hasExtra("gpu_prof")) ? in.getBooleanExtra("gpu_prof", false) : prefs.getBoolean(Launcher.PREF_GPU_PROF, false);
        int frameQueue = (in != null && in.hasExtra("frame_queue")) ? in.getIntExtra("frame_queue", 1) : prefs.getInt(Launcher.PREF_FRAME_QUEUE, 1);
        boolean tbdrSafe = (in != null && in.hasExtra("tbdr_safe")) ? in.getBooleanExtra("tbdr_safe", false) : prefs.getBoolean(Launcher.PREF_TBDR_SAFE, false);
        String dxvkVer = (in != null && in.hasExtra("dxvk_ver")) ? in.getStringExtra("dxvk_ver") : prefs.getString(Launcher.PREF_DXVK_VER, "2.6.9");
        String dxvkAsync = (in != null && in.hasExtra("dxvk_async")) ? in.getStringExtra("dxvk_async") : prefs.getString(Launcher.PREF_DXVK_ASYNC, "gpl_async");
        String fsrMode = (in != null && in.hasExtra("fsr_mode")) ? in.getStringExtra("fsr_mode") : prefs.getString(Launcher.PREF_FSR_MODE, "off");
        String fsrSharpness = (in != null && in.hasExtra("fsr_sharpness")) ? in.getStringExtra("fsr_sharpness") : prefs.getString(Launcher.PREF_FSR_SHARPNESS, "medium");
        String vramMb = (in != null && in.hasExtra("vram_mb")) ? in.getStringExtra("vram_mb") : prefs.getString(Launcher.PREF_VRAM_MB, "auto");
        int rumbleMode = (in != null && in.hasExtra("rumble_mode")) ? in.getIntExtra("rumble_mode", 3) : prefs.getInt(Launcher.PREF_RUMBLE, 3);
        float mouseSens = (in != null && in.hasExtra("mouse_sens")) ? in.getFloatExtra("mouse_sens", 1.0f) : prefs.getFloat(Launcher.PREF_MOUSE_SENS, 1.0f);
        preset = ovStr(hpOv, "gfx_preset", preset);
        fpsCap = ovInt(hpOv, "fps_cap", fpsCap);
        fpsHud = ovBool(hpOv, "fps_hud", fpsHud);
        perfLog = ovBool(hpOv, "perf_log", perfLog);
        frameQueue = ovInt(hpOv, "frame_queue", frameQueue);
        aspectMode = DisplayResolution.normalizeMode(ovStr(hpOv, "aspect_mode", aspectMode));
        interlacedMode = ovStr(hpOv, "interlaced_mode", interlacedMode);
        dxvkVer = ovStr(hpOv, "dxvk_ver", dxvkVer);
        dxvkAsync = ovStr(hpOv, "dxvk_async", dxvkAsync);
        fsrMode = ovStr(hpOv, "fsr_mode", fsrMode);
        // Accept both historical spellings; the renderer canonical value is easu_rcas.
        if ("eas_rcas".equals(fsrMode) || "eas+rcas".equals(fsrMode)) fsrMode = "easu_rcas";
        fsrSharpness = ovStr(hpOv, "fsr_sharpness", fsrSharpness);
        String fgOrder = ovStr(hpOv, "fg_order", "fsr_first");

        nativeSetenv("W64_GFX_PRESET", preset);
        nativeSetenv("W64_FPS_CAP", String.valueOf(fpsCap));
        nativeSetenv("DXVK_HUD", fpsHud ? "fps" : "");
        nativeSetenv("RE2_ADRENO_TURBO", adrenoTurbo ? "1" : "0");
        nativeSetenv("W64_PROF", perfLog ? "1" : "0");
        nativeSetenv("HP_STUTTER", perfLog ? "1" : "0");
        nativeSetenv("HP_GPU_PROF", gpuProf ? "1" : "0");
        nativeSetenv("HP_MAX_FRAME_LATENCY", String.valueOf(frameQueue));
        nativeSetenv("HP_TBDR_SAFE", tbdrSafe ? "1" : "0");
        nativeSetenv("RE2_DXVK_BACKEND", dxvkVer != null ? dxvkVer : "1.9.2");
        nativeSetenv("RE2_DXVK_ASYNC", dxvkAsync != null ? dxvkAsync : "gpl_async");
        nativeSetenv("RE2_FSR_MODE", fsrMode != null ? fsrMode : "off");
        nativeSetenv("RE2_FSR_SHARPNESS", fsrSharpness != null ? fsrSharpness : "medium");
        nativeSetenv("RE2_FG_ORDER", fgOrder != null ? fgOrder : "fsr_first");
        if (vramMb != null && !vramMb.isEmpty() && !"auto".equals(vramMb)) nativeSetenv("W64_VRAM_MB", vramMb);
        else nativeSetenv("W64_VRAM_MB", "");
        nativeSetenv("RE2_RUMBLE_MODE", String.valueOf(rumbleMode));
        nativeSetenv("RE2_MOUSE_SENS", String.format(java.util.Locale.US, "%.2f", mouseSens));
        try {
            nativeSetRumbleMode(rumbleMode);
            nativeSetMouseSens(mouseSens);
        } catch (Throwable ignored) { }
        if ("on".equals(interlacedMode)) nativeSetenv("HP_RE2_INTERLACED", "1");
        else if ("off".equals(interlacedMode)) nativeSetenv("HP_RE2_INTERLACED", "0");
        else nativeSetenv("HP_RE2_INTERLACED", "");
        if (cpuCores != null && !cpuCores.isEmpty() && !"auto".equals(cpuCores)) nativeSetenv("W64_NCPU", cpuCores);
        else nativeSetenv("W64_NCPU", "");
        if (shaderThreads != null && !shaderThreads.isEmpty()) nativeSetenv("HP_DXVK_ASYNC_THREADS", shaderThreads);
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        String zeroFgMode = (in != null && in.hasExtra("zerofg_mode"))
                ? in.getStringExtra("zerofg_mode") : Launcher.zeroFgMode(prefs);
        zeroFgMode = ovStr(hpOv, "zerofg_mode", zeroFgMode);
        if (!"adaptive".equals(zeroFgMode) && !"priority".equals(zeroFgMode)) zeroFgMode = "off";
        boolean zeroFg = !"off".equals(zeroFgMode);
        nativeSetenv("RE2_ZEROFG", zeroFg ? "1" : "0");
        nativeSetenv("RE2_ZEROFG_MODE", zeroFgMode);
        float prefHz = (float) fpsCap;
        if (fpsCap == 48 && android.os.Build.VERSION.SDK_INT >= 23) {
            try {
                android.view.Display d = getWindowManager().getDefaultDisplay();
                if (d != null) {
                    float exactMul = 0f, maxHz = 0f;
                    for (android.view.Display.Mode m : d.getSupportedModes()) {
                        float hz = m.getRefreshRate();
                        if (hz > maxHz) maxHz = hz;
                        int r = Math.round(hz);
                        if (r >= 48 && (r % 48 == 0)) {
                            if (exactMul == 0f || hz < exactMul) exactMul = hz;
                        }
                    }
                    if (exactMul > 0f) prefHz = exactMul;
                    else if (maxHz >= 90f) prefHz = maxHz;
                }
            } catch (Throwable ignored) {}
        }
        if (zeroFg) {
            try {
                android.view.Display display = getWindowManager().getDefaultDisplay();
                if (display != null) {
                    float best = 0f;
                    for (android.view.Display.Mode mode : display.getSupportedModes()) {
                        float hz = mode.getRefreshRate();
                        if (hz >= 2 * fpsCap - 0.1f && hz <= 240f && (best == 0f || hz < best))
                            best = hz;
                    }
                    if (best > 0f) prefHz = best;
                }
            } catch (Throwable ignored) {}
        }
        nativeSetenv("RE2_ZEROFG_HZ", String.valueOf(Math.round(prefHz)));
        if (zeroFg && Build.VERSION.SDK_INT >= 30) {
            final float surfaceHz = prefHz;
            mSurface.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                private void request(android.view.SurfaceHolder holder) {
                    try {
                        if (holder.getSurface().isValid())
                            holder.getSurface().setFrameRate(surfaceHz,
                                    android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                    } catch (RuntimeException ignored) { }
                }
                @Override public void surfaceCreated(android.view.SurfaceHolder holder) { request(holder); }
                @Override public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) { request(holder); }
                @Override public void surfaceDestroyed(android.view.SurfaceHolder holder) { }
            });
            try {
                if (mSurface.getHolder().getSurface().isValid())
                    mSurface.getHolder().getSurface().setFrameRate(surfaceHz,
                            android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            } catch (RuntimeException ignored) { }
        }
        lp.preferredRefreshRate = prefHz;
        getWindow().setAttributes(lp);

        /* Vulkan driver selection (Auto / Bundled Turnip / System / Custom .zip/.so) */
        File vkTmp = new File(getCacheDir(), "adrenotools");
        vkTmp.mkdirs();
        nativeSetenv("RE2_VK_TEMP_DIR", vkTmp.getAbsolutePath());
        File mesaCache = new File(getCacheDir(), "mesa_cache");
        mesaCache.mkdirs();
        nativeSetenv("RE2_MESA_CACHE_DIR", mesaCache.getAbsolutePath());
        String vkMode = (in != null && in.hasExtra("vk_driver")) ? in.getStringExtra("vk_driver") : null;
        if ("custom".equals(vkMode)) {
            nativeSetenv("RE2_VK_DRIVER", "custom");
            nativeSetenv("RE2_VK_DRIVER_DIR", in.getStringExtra("vk_dir"));
            nativeSetenv("RE2_VK_DRIVER_LIB", in.getStringExtra("vk_lib"));
            nativeSetenv("RE2_VK_DRIVER_NAME", in.getStringExtra("vk_name"));
        } else if (vkMode != null) {
            nativeSetenv("RE2_VK_DRIVER", vkMode);
        } else {
            VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, prefs);
            if (cd != null) {
                nativeSetenv("RE2_VK_DRIVER", "custom");
                nativeSetenv("RE2_VK_DRIVER_DIR", cd.dirPath);
                nativeSetenv("RE2_VK_DRIVER_LIB", cd.libName);
                nativeSetenv("RE2_VK_DRIVER_NAME", cd.name);
            } else {
                nativeSetenv("RE2_VK_DRIVER", prefs.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"));
            }
        }

        /* Universal resolution/aspect calculation (shared with Launcher). */
        String resMode = (in != null && in.hasExtra("res_mode")) ? in.getStringExtra("res_mode") : prefs.getString(Launcher.PREF_RES, DisplayResolution.DEFAULT_RES);
        resMode = DisplayResolution.normalizeRes(ovStr(hpOv, "res_mode", resMode));
        displayMode = aspectMode;
        resolutionMode = resMode;
        applyDisplayMetrics();
    }

    private void applyDisplayMetrics() {
        if (mSurface == null) return;
        DisplayResolution.Layout layout = DisplayResolution.computeForActivity(this, displayMode, resolutionMode);
        if (mLayout != null) mLayout.setBackgroundColor(Color.BLACK);
        RelativeLayout.LayoutParams slp = new RelativeLayout.LayoutParams(layout.outW, layout.outH);
        slp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
        slp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        slp.leftMargin = layout.outX;
        slp.topMargin = layout.outY;
        mSurface.setLayoutParams(slp);
        mSurface.getHolder().setFixedSize(layout.outW, layout.outH);
        if (padView != null) {
            int padX = 0, padY = 0, padW = layout.displayW, padH = layout.displayH;
            if (DisplayResolution.MODE_FIT_SCREEN.equals(displayMode)) {
                padX = layout.cutL; padY = layout.cutT;
                padW = Math.max(1, layout.displayW - layout.cutL - layout.cutR);
                padH = Math.max(1, layout.displayH - layout.cutT - layout.cutB);
            }
            RelativeLayout.LayoutParams plp = new RelativeLayout.LayoutParams(padW, padH);
            plp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
            plp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            plp.leftMargin = padX;
            plp.topMargin = padY;
            padView.setLayoutParams(plp);
        }

        sRenderW = layout.renderW; sRenderH = layout.renderH;
        sOutW = layout.outW; sOutH = layout.outH;
        sDstX = layout.dstX; sDstY = layout.dstY; sDstW = layout.dstW; sDstH = layout.dstH;
        int appW = Math.max(1, layout.displayW - layout.cutL - layout.cutR);
        int appH = Math.max(1, layout.displayH - layout.cutT - layout.cutB);
        Log.i("RE2Recomp", "render " + layout.renderW + "x" + layout.renderH
                + " -> output " + layout.outW + "x" + layout.outH
                + " dst " + layout.dstX + "," + layout.dstY + " " + layout.dstW + "x" + layout.dstH
                + " mode=" + displayMode + " res=" + resolutionMode
                + " (display " + layout.displayW + "x" + layout.displayH
                + " cutout " + layout.cutL + "," + layout.cutT + "," + layout.cutR + "," + layout.cutB + ")");
        nativeSetenv("W64_RENDER_SIZE", layout.renderW + "x" + layout.renderH);
        nativeSetenv("W64_OUTPUT_SIZE", layout.outW + "x" + layout.outH);
        nativeSetenv("W64_PHYSICAL_DISPLAY", layout.displayW + "x" + layout.displayH);
        nativeSetenv("W64_APP_AREA", appW + "x" + appH);
        nativeSetenv("W64_ASPECT_MODE", displayMode);
        nativeSetenv("W64_VIEWPORT", layout.dstX + "," + layout.dstY + "," + layout.dstW + "x" + layout.dstH);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Rotation or fold/unfold changes WindowMetrics bounds; recompute without recreating.
        applyDisplayMetrics();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        if (kc == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) nativeKey(0x1B /* VK_ESCAPE */, true);
            else if (event.getAction() == KeyEvent.ACTION_UP) nativeKey(0x1B /* VK_ESCAPE */, false);
            return true;
        }
        if ("auto".equals(touchMode) && padView != null && event.getDeviceId() > 0
                && kc != KeyEvent.KEYCODE_VOLUME_UP && kc != KeyEvent.KEYCODE_VOLUME_DOWN && kc != KeyEvent.KEYCODE_VOLUME_MUTE) {
            InputDevice d = event.getDevice();
            if (d != null && ((d.getSources() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (d.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)) {
                padView.hideForGamepad();
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && mSurface != null) {
            mSurface.requestFocus();
            if (padView != null && PadView.hasHardwareMouse()) {
                mSurface.post(() -> padView.ensureMouseCapture());
            }
        }
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        int src = event.getSource();
        if ((src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) {
            if (mSurface != null && !mSurface.hasFocus()) mSurface.requestFocus();
            if ("auto".equals(touchMode) && padView != null && event.getDeviceId() > 0) {
                padView.hideForGamepad();
            }
        } else if ("auto".equals(touchMode) && padView != null && event.getDeviceId() > 0
                && (src & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            padView.hideForGamepad();
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onPause() {
        Vibrator v = sVibrator;
        if (v != null) { try { v.cancel(); } catch (Throwable ignored) { } }
        super.onPause();
    }

    @Override protected void onDestroy() {
        Vibrator v = sVibrator;
        if (v != null) { try { v.cancel(); } catch (Throwable ignored) { } }
        sVibrator = null;
        super.onDestroy();
        /* Clean native process teardown so relaunch never hits SDL single-window state */
        Process.killProcess(Process.myPid());
    }
}
