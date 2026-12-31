package ch.plum.re2recomp;

import android.app.Activity;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.DisplayCutout;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

/**
 * Single source of truth for display mode, output surface rectangle and internal render
 * resolution, shared by the launcher and {@link Re2Activity}.
 *
 * The pure Java part ({@link #computeLayout}) is deliberately free of Android API calls so the
 * same calculation can be exercised by host tests for arbitrary aspect ratios, cutouts and
 * foldable window bounds.
 */
final class DisplayResolution {
    static final String MODE_FIT_SCREEN = "fit_screen";
    static final String MODE_FULL_CUTOUT = "full_cutout";
    static final String MODE_16_9 = "16_9";
    static final String DEFAULT_MODE = MODE_FULL_CUTOUT;
    static final String DEFAULT_RES = "720";

    static final String[] MODES = { MODE_FIT_SCREEN, MODE_FULL_CUTOUT, MODE_16_9 };
    static final String[] RES_MODES = { "540", "640", "720", "900", "1080", "native" };

    /** 16:9 reference budgets used for targetPixels = referenceWidth * referenceHeight. */
    private static final int[][] REFERENCES = {
        { 960, 540 },   // 540p
        { 1138, 640 },  // 640p
        { 1280, 720 },  // 720p
        { 1600, 900 },  // 900p
        { 1920, 1080 }, // 1080p
    };

    private static final double MIN_ASPECT = 4.0 / 3.0;
    private static final double MAX_ASPECT = 21.0 / 9.0;
    private static final int STEP = 16;

    static final class Layout {
        public int displayW, displayH;
        public int cutL, cutT, cutR, cutB;
        /** Output (Android surface) rectangle in current window coordinates. */
        public int outX, outY, outW, outH;
        public int renderW, renderH;
        /** Aspect-preserving viewport inside the output surface (same rect DXVK uses). */
        public int dstX, dstY, dstW, dstH;
        public double aspect;
        public long targetPixels;

        public String renderToOutput() {
            return renderW + "×" + renderH + " → " + outW + "×" + outH;
        }
    }

    private DisplayResolution() { }

    static String normalizeMode(String mode) {
        if (MODE_FULL_CUTOUT.equals(mode) || MODE_16_9.equals(mode) || MODE_FIT_SCREEN.equals(mode))
            return mode;
        return DEFAULT_MODE;
    }

    static String normalizeRes(String res) {
        if (res != null) {
            for (String r : RES_MODES) if (r.equals(res)) return r;
        }
        return DEFAULT_RES;
    }

    static String referenceLabel(String res) {
        res = normalizeRes(res);
        if ("native".equals(res)) return "Native";
        return res + "p";
    }

    /** Measures current window bounds/cutout via WindowMetrics (API 30+) with an API 29 fallback. */
    static Layout computeForActivity(Activity a, String mode, String res) {
        mode = normalizeMode(mode);
        res = normalizeRes(res);
        int w = 0, h = 0, l = 0, t = 0, r = 0, b = 0;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowManager wm = a.getWindowManager();
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                Rect bounds = metrics.getBounds();
                w = bounds.width();
                h = bounds.height();
                WindowInsets wi = metrics.getWindowInsets();
                if (wi != null) {
                    Insets cut = wi.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
                    l = cut.left; t = cut.top; r = cut.right; b = cut.bottom;
                }
            } else {
                DisplayMetrics dm = new DisplayMetrics();
                @SuppressWarnings("deprecation")
                android.view.Display d = a.getWindowManager().getDefaultDisplay();
                d.getRealMetrics(dm);
                w = dm.widthPixels;
                h = dm.heightPixels;
                WindowInsets wi = a.getWindow().getDecorView().getRootWindowInsets();
                DisplayCutout dc = wi != null ? wi.getDisplayCutout() : null;
                if (dc == null) {
                    try {
                        @SuppressWarnings("deprecation")
                        DisplayCutout legacy = d.getCutout();
                        dc = legacy;
                    } catch (Throwable ignored) { }
                }
                if (dc != null) {
                    l = dc.getSafeInsetLeft();
                    t = dc.getSafeInsetTop();
                    r = dc.getSafeInsetRight();
                    b = dc.getSafeInsetBottom();
                }
            }
        } catch (Throwable ignored) { }
        if (w <= 0 || h <= 0) {
            DisplayMetrics dm = new DisplayMetrics();
            @SuppressWarnings("deprecation")
            android.view.Display d = a.getWindowManager().getDefaultDisplay();
            d.getRealMetrics(dm);
            w = Math.max(1, dm.widthPixels);
            h = Math.max(1, dm.heightPixels);
        }
        // The game is landscape-locked. If metrics are reported in portrait orientation (e.g. a
        // foldable during a configuration transition), rotate bounds and cutout insets together.
        if (w < h) {
            int nw = h, nh = w;
            int nl = t, nt = r, nr = b, nb = l;
            w = nw; h = nh; l = nl; t = nt; r = nr; b = nb;
        }
        return computeLayout(w, h, l, t, r, b, mode, res);
    }

    /**
     * Pure calculation: display bounds + cutout insets -> output rectangle and render resolution.
     * Formula: targetPixels = refW * refH; aspect = clamp(outW/outH, 4/3, 21/9);
     * renderHeight = sqrt(targetPixels / aspect); renderWidth = renderHeight * aspect.
     * Candidate sizes are multiples of 16 and are chosen to minimize relative aspect error plus
     * relative pixel-budget error, never exceeding the output rectangle.
     */
    static Layout computeLayout(int boundsW, int boundsH,
                                int cutL, int cutT, int cutR, int cutB,
                                String mode, String res) {
        mode = normalizeMode(mode);
        res = normalizeRes(res);
        boundsW = Math.max(1, boundsW);
        boundsH = Math.max(1, boundsH);
        cutL = Math.max(0, Math.min(cutL, boundsW - 1));
        cutR = Math.max(0, Math.min(cutR, boundsW - cutL - 1));
        cutT = Math.max(0, Math.min(cutT, boundsH - 1));
        cutB = Math.max(0, Math.min(cutB, boundsH - cutT - 1));

        Layout out = new Layout();
        out.displayW = boundsW;
        out.displayH = boundsH;
        out.cutL = cutL; out.cutT = cutT; out.cutR = cutR; out.cutB = cutB;

        if (MODE_FULL_CUTOUT.equals(mode)) {
            out.outX = 0; out.outY = 0; out.outW = boundsW; out.outH = boundsH;
        } else if (MODE_16_9.equals(mode)) {
            double ratio = 16.0 / 9.0;
            if ((double) boundsW / boundsH > ratio) {
                out.outH = boundsH;
                out.outW = Math.max(1, (int) Math.round(boundsH * ratio));
            } else {
                out.outW = boundsW;
                out.outH = Math.max(1, (int) Math.round(boundsW / ratio));
            }
            out.outW = Math.min(out.outW, boundsW);
            out.outH = Math.min(out.outH, boundsH);
            out.outX = (boundsW - out.outW) / 2;
            out.outY = (boundsH - out.outH) / 2;
        } else {
            // fit_screen: fill the safe area, excluding the camera cutout.
            out.outX = cutL;
            out.outY = cutT;
            out.outW = Math.max(1, boundsW - cutL - cutR);
            out.outH = Math.max(1, boundsH - cutT - cutB);
        }

        double aspect = (double) out.outW / (double) out.outH;
        if (aspect < MIN_ASPECT) aspect = MIN_ASPECT;
        if (aspect > MAX_ASPECT) aspect = MAX_ASPECT;
        out.aspect = aspect;

        if ("native".equals(res)) {
            out.renderW = out.outW;
            out.renderH = out.outH;
            out.targetPixels = (long) out.outW * (long) out.outH;
        } else {
            int[] ref = reference(res);
            long targetPixels = (long) ref[0] * (long) ref[1];
            out.targetPixels = targetPixels;
            double idealW = Math.sqrt((double) targetPixels * aspect);
            double idealH = Math.sqrt((double) targetPixels / aspect);
            int maxW = (out.outW / STEP) * STEP;
            int maxH = (out.outH / STEP) * STEP;
            if (maxW < STEP || maxH < STEP) {
                out.renderW = out.outW;
                out.renderH = out.outH;
            } else {
                int baseW = Math.max(1, Math.min(maxW / STEP, (int) Math.round(idealW / STEP)));
                int baseH = Math.max(1, Math.min(maxH / STEP, (int) Math.round(idealH / STEP)));
                long bestCost = Long.MAX_VALUE;
                int bestW = baseW * STEP, bestH = baseH * STEP;
                boolean found = false;
                for (int dw = -8; dw <= 8; dw++) {
                    int w = (baseW + dw) * STEP;
                    if (w < STEP || w > out.outW) continue;
                    for (int dh = -8; dh <= 8; dh++) {
                        int h = (baseH + dh) * STEP;
                        if (h < STEP || h > out.outH) continue;
                        double aspectErr = Math.abs(((double) w / (double) h) / aspect - 1.0);
                        double budgetErr = Math.abs(((double) w * (double) h) / (double) targetPixels - 1.0);
                        // Relative errors combined with fixed-point precision; equal weight.
                        long cost = Math.round((aspectErr + budgetErr) * 1_000_000_000.0);
                        if (!found || cost < bestCost
                                || (cost == bestCost && Math.abs(w * (long) h - targetPixels)
                                    < Math.abs(bestW * (long) bestH - targetPixels))) {
                            found = true;
                            bestCost = cost;
                            bestW = w;
                            bestH = h;
                        }
                    }
                }
                out.renderW = bestW;
                out.renderH = bestH;
            }
        }
        if (out.renderW > out.outW) out.renderW = out.outW;
        if (out.renderH > out.outH) out.renderH = out.outH;

        // Aspect-preserving viewport inside the output surface: the same centered dstRect that
        // DXVK/FSR/ZeroFG compute. Bars outside this rect stay black.
        double renderAspect = (double) out.renderW / (double) out.renderH;
        int vw = out.outW, vh = out.outH;
        double outAspect = (double) out.outW / (double) out.outH;
        if (outAspect > renderAspect) {
            vw = Math.max(1, (int) Math.round(out.outH * renderAspect));
        } else if (outAspect < renderAspect) {
            vh = Math.max(1, (int) Math.round(out.outW / renderAspect));
        }
        out.dstW = Math.min(out.outW, vw);
        out.dstH = Math.min(out.outH, vh);
        out.dstX = (out.outW - out.dstW) / 2;
        out.dstY = (out.outH - out.dstH) / 2;
        return out;
    }

    private static int[] reference(String res) {
        switch (normalizeRes(res)) {
            case "540": return REFERENCES[0];
            case "640": return REFERENCES[1];
            case "900": return REFERENCES[3];
            case "1080": return REFERENCES[4];
            case "720":
            default: return REFERENCES[2];
        }
    }
}
