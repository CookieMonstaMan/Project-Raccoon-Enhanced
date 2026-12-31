package ch.plum.re2recomp;

import android.content.Context;
import android.hardware.input.InputManager;
import android.view.InputDevice;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Console-style launcher UI: a custom Canvas screen laid out in a variable-width landscape canvas and
 * scaled to fit. Home has the brand column and the main menu card; settings screens have tabs,
 * preset cards, a list with left/right value pickers and an explanation panel. Touch and gamepad/keyboard input are both supported.
 */
public class LauncherView extends View implements InputManager.InputDeviceListener {
    public interface Host {
        void onActivate(String id);
        void onAdjust(String id, int dir);
        void onTab(int tab);
        void onPreset(String id);
        void onStartGame();
        void onHome();
        void onCancelImport();
        void onBack();
    }

    private static final float BASE_WIDTH = 1920f, DH = 1080f;
    private float layoutWidth = BASE_WIDTH;

    private float extraWidth() { return layoutWidth - BASE_WIDTH; }
    private float brandCenter() { return 396f + extraWidth() * .22f; }
    private float listEnd() { return 1106f + extraWidth() * .6f; }

    private static final int INK = 0xff07090c, DEEP = 0xff11171e, SLATE = 0xff182029;
    private static final int GLASS = 0xd10c1016, GLASS2 = 0xc71d252e;
    private static final int RULE = 0xff485461, RULE_SOFT = 0x558997a5, TRACK = 0xff303944, PIP = 0xff414c57;
    private static final int TEXT = 0xffe9e9e6, TEXT2 = 0xffc3cad1, TEXT3 = 0xff9ba8b5, TEXT_LIT = 0xffffffff;
    private static final int ACCENT = 0xffe33942, SEL = 0xffff948a, SEL_FILL = 0x889a2029, RECOMMENDED = 0xffffa099, NOTE = 0xffd4b9b5;
    private static final int HEALTH = 0xff7cd7af, AMBER = 0xfff2ba73, KEY = 0xffe4e7e9, KEY_INK = 0xff10151b;

    private final Host host;
    private final Context context;
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private UiModel model = new UiModel();
    private int selected = 0;
    private int lastScreen = -1, lastTab = -1;

    private boolean busy;
    private String busyTitle = "", busyText = "";
    private int busyPermille = 0;

    private boolean licencesOpen;
    private String licencesText = "";

    private float s = 1f, ox = 0f, oy = 0f;
    private final List<RectF> rowRects = new ArrayList<>();
    private final List<RectF> valueRects = new ArrayList<>();
    private final List<Float> valueCenters = new ArrayList<>();
    private final List<RectF> tabRects = new ArrayList<>();
    private final List<RectF> presetRects = new ArrayList<>();
    private final RectF cancelRect = new RectF();
    private final RectF[] footer = {new RectF(), new RectF(), new RectF()};
    private final RectF previousTab = new RectF(), nextTab = new RectF();

    public LauncherView(Context context, Host host) {
        super(context);
        this.context = context;
        this.host = host;
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    private PadHints hints = PadHints.TOUCH;
    private int padId = -1;

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getContext().getSystemService(InputManager.class).registerInputDeviceListener(this, null);
        refreshPad();
    }

    @Override protected void onDetachedFromWindow() {
        getContext().getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        super.onDetachedFromWindow();
    }

    @Override public void onInputDeviceAdded(int id) { refreshPad(); }
    @Override public void onInputDeviceRemoved(int id) { refreshPad(); }
    @Override public void onInputDeviceChanged(int id) { refreshPad(); }

    private boolean usePad(InputDevice device) {
        if (device == null || device.isVirtual() || !device.isEnabled()
                || !device.supportsSource(InputDevice.SOURCE_GAMEPAD)) return false;
        padId = device.getId();
        PadHints next = PadHints.identify(device.getVendorId(), device.getName());
        if (next != hints) {
            hints = next;
            invalidate();
        }
        return true;
    }

    private void refreshPad() {
        if (padId >= 0 && usePad(InputDevice.getDevice(padId))) return;
        for (int id : InputDevice.getDeviceIds()) {
            if (usePad(InputDevice.getDevice(id))) return;
        }
        padId = -1;
        hints = PadHints.TOUCH;
        invalidate();
    }

    void setModel(UiModel m) {
        boolean changed = m.screen != lastScreen || m.tab != lastTab;
        model = m;
        if (changed) selected = 0;
        if (selected >= m.rows.size()) selected = Math.max(0, m.rows.size() - 1);
        if (selected < 0) selected = 0;
        lastScreen = m.screen;
        lastTab = m.tab;
        invalidate();
    }

    void setBusy(boolean b, String title, String text, int permille) {
        busy = b;
        busyTitle = title != null ? title : "";
        busyText = text != null ? text : "";
        busyPermille = permille;
        invalidate();
    }

    void setBusyProgress(String text, int permille) {
        busyText = text != null ? text : "";
        busyPermille = permille;
        invalidate();
    }

    void showLicences(String text) {
        licencesOpen = true;
        licencesText = text != null ? text : "";
        invalidate();
    }

    boolean isBusy() { return busy; }

    /** Android back / gamepad B. Returns true when the action was consumed by the UI. */
    boolean handleBack() {
        if (licencesOpen) { licencesOpen = false; invalidate(); return true; }
        if (busy) { host.onCancelImport(); return true; }
        if (model.screen != UiModel.SCREEN_HOME) { host.onHome(); return true; }
        return false;
    }

    // ------------------------------------------------------------------ input

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_UP) {
            float dx = (ev.getX() - ox) / s;
            float dy = (ev.getY() - oy) / s;
            if (s <= 0) return true;
            handleTap(dx, dy);
            return true;
        }
        return true;
    }

    private void handleTap(float dx, float dy) {
        if (licencesOpen) { licencesOpen = false; invalidate(); return; }
        if (busy) {
            if (!cancelRect.isEmpty() && cancelRect.contains(dx, dy)) host.onCancelImport();
            return;
        }
        if (footer[0].contains(dx, dy)) {
            if (model.canStart) host.onStartGame();
            return;
        }
        if (footer[1].contains(dx, dy)) { host.onBack(); return; }
        if (footer[2].contains(dx, dy)) {
            if (selected < model.rows.size()) {
                UiModel.Row row = model.rows.get(selected);
                if (!row.disabled) {
                    if (row.adjustable) host.onAdjust(row.id, 1);
                    else if (row.action) host.onActivate(row.id);
                }
            }
            return;
        }
        int count = model.tabs.size();
        if (count > 0 && (previousTab.contains(dx, dy) || nextTab.contains(dx, dy))) {
            int dir = previousTab.contains(dx, dy) ? -1 : 1;
            host.onTab((model.tab + dir + count) % count);
            return;
        }
        if (model.screen == UiModel.SCREEN_HOME || model.screen == UiModel.SCREEN_ABOUT) {
            for (int i = 0; i < rowRects.size() && i < model.rows.size(); i++) {
                if (rowRects.get(i).contains(dx, dy)) {
                    selected = i;
                    UiModel.Row r = model.rows.get(i);
                    if (!r.disabled && r.action) host.onActivate(r.id);
                    else invalidate();
                    return;
                }
            }
            return;
        }
        for (int i = 0; i < tabRects.size(); i++) {
            if (tabRects.get(i).contains(dx, dy)) {
                if (i != model.tab) host.onTab(i);
                return;
            }
        }
        for (int i = 0; i < presetRects.size() && i < model.presets.size(); i++) {
            if (presetRects.get(i).contains(dx, dy)) {
                host.onPreset(model.presets.get(i).id);
                return;
            }
        }
        for (int i = 0; i < rowRects.size() && i < model.rows.size(); i++) {
            if (!rowRects.get(i).contains(dx, dy)) continue;
            selected = i;
            UiModel.Row r = model.rows.get(i);
            if (r.disabled) { invalidate(); return; }
            if (r.adjustable) {
                if (i < valueRects.size() && valueRects.get(i) != null && valueRects.get(i).contains(dx, dy)) {
                    float cx = i < valueCenters.size() ? valueCenters.get(i) : valueRects.get(i).centerX();
                    host.onAdjust(r.id, dx < cx ? -1 : 1);
                } else {
                    host.onAdjust(r.id, 1);
                }
            } else if (r.action) {
                host.onActivate(r.id);
            } else {
                invalidate();
            }
            return;
        }
        invalidate();
    }

    /** Hardware keyboard / gamepad handling routed from the Activity's dispatchKeyEvent. */
    boolean handleKey(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getDeviceId() != padId)
            usePad(e.getDevice());
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean known = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN
                || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT
                || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_B
                || k == KeyEvent.KEYCODE_BUTTON_START || k == KeyEvent.KEYCODE_BUTTON_L1
                || k == KeyEvent.KEYCODE_BUTTON_R1 || k == KeyEvent.KEYCODE_TAB
                || k == KeyEvent.KEYCODE_SPACE || k == KeyEvent.KEYCODE_BACK;
        if (!known) return false;
        if (!down) return true;
        int repeats = e.getRepeatCount();

        if (licencesOpen) {
            if (k == KeyEvent.KEYCODE_BUTTON_B || k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ENTER
                    || k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_DPAD_CENTER
                    || k == KeyEvent.KEYCODE_SPACE) {
                licencesOpen = false;
                invalidate();
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_BUTTON_B) {
            if (repeats == 0) host.onBack();
            return true;
        }
        if (busy) {
            return true;
        }
        if (k == KeyEvent.KEYCODE_BUTTON_START) {
            if (repeats == 0) host.onStartGame();
            return true;
        }
        if (k == KeyEvent.KEYCODE_BUTTON_L1 || k == KeyEvent.KEYCODE_BUTTON_R1 || k == KeyEvent.KEYCODE_TAB) {
            if (model.screen == UiModel.SCREEN_GRAPHICS && !model.tabs.isEmpty() && repeats == 0) {
                int dir = k == KeyEvent.KEYCODE_BUTTON_L1 ? -1 : 1;
                int n = model.tabs.size();
                host.onTab((model.tab + dir + n) % n);
            }
            return true;
        }

        int n = model.rows.size();
        if (n == 0) return true;
        boolean homeLike = model.screen == UiModel.SCREEN_HOME || model.screen == UiModel.SCREEN_ABOUT;

        if (k == KeyEvent.KEYCODE_DPAD_UP) {
            selected = (selected - 1 + n) % n;
            invalidate();
            return true;
        }
        if (k == KeyEvent.KEYCODE_DPAD_DOWN) {
            selected = (selected + 1) % n;
            invalidate();
            return true;
        }
        UiModel.Row r = model.rows.get(Math.min(selected, n - 1));
        if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (!homeLike && r.adjustable) {
                host.onAdjust(r.id, k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_BUTTON_A
                || k == KeyEvent.KEYCODE_SPACE) {
            if (repeats > 0) return true;
            if (r.disabled) return true;
            if (homeLike) {
                if (r.action) host.onActivate(r.id);
            } else if (r.adjustable) {
                host.onAdjust(r.id, 1);
            } else if (r.action) {
                host.onActivate(r.id);
            }
            return true;
        }
        return true;
    }

    // ------------------------------------------------------------------ drawing helpers

    private Paint tp(float size, boolean semibold, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(semibold ? medium : regular);
        p.setTextSize(size);
        p.setColor(color);
        p.setLetterSpacing(0f);
        return p;
    }

    private static float cbase(Paint p, float cy) {
        Paint.FontMetrics fm = p.getFontMetrics();
        return cy - (fm.ascent + fm.descent) / 2f;
    }

    private void roundRect(Canvas c, RectF r, float radius, int fillColor, int strokeColor, float strokeW) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (fillColor != 0) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(fillColor);
            c.drawRoundRect(r, radius, radius, p);
        }
        if (strokeColor != 0) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(strokeW);
            p.setColor(strokeColor);
            c.drawRoundRect(r, radius, radius, p);
        }
    }

    private void drawSelection(Canvas c, RectF box) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(box.left, 0, box.right, 0,
                SEL_FILL, 0x08bd2532, Shader.TileMode.CLAMP));
        c.drawRect(box, p);
        p.setShader(null);
        p.setColor(0x66ed9a96);
        c.drawRect(box.left, box.top, box.right, box.top + 1.5f, p);
        c.drawRect(box.left, box.bottom - 1.5f, box.right, box.bottom, p);
        p.setColor(ACCENT);
        c.drawRect(box.left, box.top, box.left + 6, box.bottom, p);
    }

    private List<String> wrap(String text, Paint p, float maxW) {
        List<String> lines = new ArrayList<>();
        if (text == null) return lines;
        for (String para : text.split("\n", -1)) {
            if (para.isEmpty()) { lines.add(""); continue; }
            String[] words = para.split(" ");
            StringBuilder cur = new StringBuilder();
            for (String word : words) {
                if (word.isEmpty()) continue;
                String cand = cur.length() == 0 ? word : cur + " " + word;
                if (p.measureText(cand) <= maxW) {
                    cur.setLength(0);
                    cur.append(cand);
                } else {
                    if (cur.length() > 0) {
                        lines.add(cur.toString());
                        cur.setLength(0);
                    }
                    if (p.measureText(word) <= maxW) {
                        cur.append(word);
                    } else {
                        String rest = word;
                        while (rest.length() > 0) {
                            int cnt = p.breakText(rest, true, maxW, null);
                            if (cnt <= 0) cnt = 1;
                            if (cnt < rest.length()) {
                                lines.add(rest.substring(0, cnt));
                                rest = rest.substring(cnt);
                            } else {
                                cur.append(rest);
                                rest = "";
                            }
                        }
                    }
                }
            }
            if (cur.length() > 0) lines.add(cur.toString());
        }
        return lines;
    }

    /** Draws wrapped text; returns the y after the last line. */
    private float paragraph(Canvas c, String text, float x, float y, float maxW, Paint p, float lineH) {
        for (String line : wrap(text, p, maxW)) {
            c.drawText(line, x, y, p);
            y += lineH;
        }
        return y;
    }

    private String ellipsize(String t, Paint p, float maxW) {
        if (t == null) return "";
        if (p.measureText(t) <= maxW) return t;
        int n = t.length();
        while (n > 1) {
            n--;
            String cand = t.substring(0, n) + "…";
            if (p.measureText(cand) <= maxW) return cand;
        }
        return "…";
    }

    // ------------------------------------------------------------------ icons

    private void drawIcon(Canvas c, int icon, float cx, float cy, float r, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2f, r * 0.14f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        switch (icon) {
            case UiModel.ICON_BACK:
            case UiModel.ICON_CHECK:
            case UiModel.ICON_DELETE:
            case UiModel.ICON_COPY:
            case UiModel.ICON_EXPORT:
            case UiModel.ICON_ADJUST: {
                c.save();
                c.translate(cx, cy);
                c.scale(r / 16, r / 16);
                p.setStrokeWidth(2.5f);
                if (icon == UiModel.ICON_BACK) {
                    c.drawLines(new float[]{-12,0,13,0, -12,0,-2,-10, -12,0,-2,10}, p);
                } else if (icon == UiModel.ICON_CHECK) {
                    c.drawLines(new float[]{-12,0,-4,8, -4,8,13,-9}, p);
                } else if (icon == UiModel.ICON_DELETE) {
                    c.drawRect(-9,-7,9,13,p);
                    c.drawLine(-13,-7,13,-7,p);
                    c.drawLine(-4,-12,4,-12,p);
                } else if (icon == UiModel.ICON_COPY) {
                    c.drawRect(-6,-6,11,13,p);
                    c.drawLines(new float[]{-12,6,-12,-12, -12,-12,5,-12},p);
                } else if (icon == UiModel.ICON_EXPORT) {
                    c.drawLines(new float[]{0,6,0,-13, -8,-5,0,-13, 0,-13,8,-5, -12,12,12,12},p);
                } else {
                    for (int y = -8; y <= 8; y += 8) {
                        float x = y == 0 ? 6 : -6;
                        c.drawLine(-13,y,x-3,y,p);
                        c.drawCircle(x,y,3,p);
                        c.drawLine(x+3,y,13,y,p);
                    }
                }
                c.restore();
                break;
            }
            case UiModel.ICON_PLAY: {
                p.setStyle(Paint.Style.FILL);
                Path t = new Path();
                t.moveTo(cx - r * 0.42f, cy - r * 0.62f);
                t.lineTo(cx - r * 0.42f, cy + r * 0.62f);
                t.lineTo(cx + r * 0.66f, cy);
                t.close();
                c.drawPath(t, p);
                break;
            }
            case UiModel.ICON_GRAPHICS: {
                c.drawCircle(cx, cy, r * 0.34f, p);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI * i / 4.0;
                    float x1 = cx + (float) Math.cos(a) * r * 0.60f;
                    float y1 = cy + (float) Math.sin(a) * r * 0.60f;
                    float x2 = cx + (float) Math.cos(a) * r * 0.92f;
                    float y2 = cy + (float) Math.sin(a) * r * 0.92f;
                    c.drawLine(x1, y1, x2, y2, p);
                }
                break;
            }
            case UiModel.ICON_CONTROLS: {
                RectF body = new RectF(cx - r, cy - r * 0.58f, cx + r, cy + r * 0.58f);
                c.drawRoundRect(body, r * 0.5f, r * 0.5f, p);
                c.drawLine(cx - r * 0.62f, cy, cx - r * 0.22f, cy, p);
                c.drawLine(cx - r * 0.42f, cy - r * 0.2f, cx - r * 0.42f, cy + r * 0.2f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx + r * 0.38f, cy - r * 0.16f, r * 0.1f, p);
                c.drawCircle(cx + r * 0.62f, cy + r * 0.12f, r * 0.1f, p);
                break;
            }
            case UiModel.ICON_DATA: {
                float w = r * 0.66f, h = r * 0.34f;
                RectF top = new RectF(cx - w, cy - r * 0.86f, cx + w, cy - r * 0.86f + h * 2f);
                c.drawOval(top, p);
                c.drawLine(cx - w, cy - r * 0.86f + h, cx - w, cy + r * 0.86f - h, p);
                c.drawLine(cx + w, cy - r * 0.86f + h, cx + w, cy + r * 0.86f - h, p);
                c.drawArc(new RectF(cx - w, cy + r * 0.86f - h * 2f, cx + w, cy + r * 0.86f), 0, 180, false, p);
                c.drawArc(new RectF(cx - w, cy - h, cx + w, cy + h), 0, 180, false, p);
                break;
            }
            case UiModel.ICON_TOOLS: {
                RectF body = new RectF(cx - r * 0.64f, cy - r * 0.78f, cx + r * 0.64f, cy + r * 0.86f);
                c.drawRoundRect(body, r * 0.18f, r * 0.18f, p);
                c.drawLine(cx - r * 0.3f, cy - r * 0.78f, cx + r * 0.3f, cy - r * 0.78f, p);
                c.drawLine(cx - r * 0.32f, cy - r * 0.25f, cx + r * 0.32f, cy - r * 0.25f, p);
                c.drawLine(cx - r * 0.32f, cy + r * 0.1f, cx + r * 0.32f, cy + r * 0.1f, p);
                c.drawLine(cx - r * 0.32f, cy + r * 0.45f, cx + r * 0.12f, cy + r * 0.45f, p);
                break;
            }
            case UiModel.ICON_INFO: {
                c.drawCircle(cx, cy, r * 0.9f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy - r * 0.42f, r * 0.11f, p);
                p.setStyle(Paint.Style.STROKE);
                c.drawLine(cx, cy - r * 0.12f, cx, cy + r * 0.5f, p);
                break;
            }
            case UiModel.ICON_PICTURE: {
                RectF body = new RectF(cx - r * 0.9f, cy - r * 0.68f, cx + r * 0.9f, cy + r * 0.68f);
                c.drawRoundRect(body, r * 0.16f, r * 0.16f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx - r * 0.38f, cy - r * 0.28f, r * 0.14f, p);
                Path m = new Path();
                m.moveTo(cx - r * 0.62f, cy + r * 0.46f);
                m.lineTo(cx - r * 0.12f, cy - r * 0.04f);
                m.lineTo(cx + r * 0.18f, cy + r * 0.28f);
                m.lineTo(cx + r * 0.44f, cy + r * 0.06f);
                m.lineTo(cx + r * 0.68f, cy + r * 0.46f);
                m.close();
                c.drawPath(m, p);
                break;
            }
            case UiModel.ICON_DRIVER: {
                RectF body = new RectF(cx - r * 0.62f, cy - r * 0.62f, cx + r * 0.62f, cy + r * 0.62f);
                c.drawRoundRect(body, r * 0.16f, r * 0.16f, p);
                for (int i = -1; i <= 1; i++) {
                    float o = i * r * 0.3f;
                    c.drawLine(cx + o, cy - r * 0.62f, cx + o, cy - r * 0.92f, p);
                    c.drawLine(cx + o, cy + r * 0.62f, cx + o, cy + r * 0.92f, p);
                    c.drawLine(cx - r * 0.62f, cy + o, cx - r * 0.92f, cy + o, p);
                    c.drawLine(cx + r * 0.62f, cy + o, cx + r * 0.92f, cy + o, p);
                }
                break;
            }
            case UiModel.ICON_LINK: {
                c.drawCircle(cx, cy, r * 0.86f, p);
                c.drawLine(cx - r * 0.22f, cy + r * 0.22f, cx + r * 0.32f, cy - r * 0.32f, p);
                Path a = new Path();
                a.moveTo(cx - r * 0.02f, cy - r * 0.34f);
                a.lineTo(cx + r * 0.36f, cy - r * 0.36f);
                a.lineTo(cx + r * 0.34f, cy + r * 0.02f);
                c.drawPath(a, p);
                break;
            }
            default:
                break;
        }
    }

    // ------------------------------------------------------------------ draw

    @Override protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        // Keep a single scale for drawing and hit testing. Wide phones get wider columns.
        android.view.WindowInsets insets = getRootWindowInsets();
        android.view.DisplayCutout cutout = insets == null ? null : insets.getDisplayCutout();
        float left = cutout == null ? 0 : cutout.getSafeInsetLeft();
        float right = cutout == null ? 0 : cutout.getSafeInsetRight();
        float available = w - left - right;
        s = Math.min(available / BASE_WIDTH, h / DH);
        if (s <= 0f) return;
        layoutWidth = available / s;
        ox = left;
        oy = (h - DH * s) / 2f;

        Paint bg = new Paint();
        bg.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0xff07090c, 0xff11171e, 0xff050608}, new float[]{0f, .55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, bg);

        canvas.save();
        canvas.translate(ox, oy);
        canvas.scale(s, s);

        drawBackdrop(canvas);

        rowRects.clear();
        valueRects.clear();
        valueCenters.clear();
        previousTab.setEmpty();
        nextTab.setEmpty();
        tabRects.clear();
        presetRects.clear();
        cancelRect.setEmpty();

        switch (model.screen) {
            case UiModel.SCREEN_HOME: drawHome(canvas); break;
            case UiModel.SCREEN_ABOUT: drawAbout(canvas); break;
            default: drawSettings(canvas); break;
        }
        drawFooter(canvas);
        if (busy) drawBusy(canvas);
        if (licencesOpen) drawLicences(canvas);
        canvas.restore();
    }

    private void drawBackdrop(Canvas c) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new android.graphics.RadialGradient(brandCenter(), 270, 680,
                0x537490a6, 0x007490a6, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, layoutWidth, DH, p);
        p.setShader(null);
        p.setColor(RULE_SOFT);
        c.drawRect(80, 980, layoutWidth - 80f, 982, p);
        p.setColor(ACCENT);
        c.drawRect(80, 979, 158, 983, p);
    }

    private void drawFooter(Canvas c) {
        float right = layoutWidth - 80f;
        int[] icons = {UiModel.ICON_PLAY, UiModel.ICON_BACK, UiModel.ICON_CHECK};
        int[] labels = {R.string.hint_start, R.string.hint_back, R.string.hint_select};
        for (int i = 0; i < footer.length; i++) {
            boolean enabled = i == 0 ? model.canStart : i == 1 ||
                    (selected < model.rows.size() && !model.rows.get(selected).disabled);
            Paint label = tp(22, true, enabled ? TEXT : TEXT3);
            String text = context.getString(labels[i]);
            RectF box = footer[i];
            boolean pad = hints != PadHints.TOUCH;
            Paint key = tp(i == 0 ? 18 : 23, true, KEY_INK);
            key.setTextAlign(Paint.Align.CENTER);
            float badge = pad && i == 0 ? key.measureText(hints.buttons[i]) + 24 : 42;
            box.set(right - label.measureText(text) - badge - 54, 989, right, 1071);
            roundRect(c, box, 4, enabled ? GLASS2 : INK, i == 0 && enabled ? ACCENT : RULE, 2);
            float x = box.left + 14 + badge / 2, y = box.centerY();
            if (pad) {
                int fill = enabled ? KEY : TEXT3;
                if (i == 0) {
                    roundRect(c, new RectF(x - badge / 2, y - 18, x + badge / 2, y + 18),
                            9, fill, 0, 0);
                } else {
                    Paint face = new Paint(Paint.ANTI_ALIAS_FLAG);
                    face.setColor(fill);
                    c.drawCircle(x, y, 21, face);
                }
                if (i > 0 && hints == PadHints.PLAYSTATION) {
                    key.setStyle(Paint.Style.STROKE);
                    key.setStrokeWidth(3);
                    key.setStrokeCap(Paint.Cap.ROUND);
                    if (i == 1) c.drawCircle(x, y, 11, key);
                    else c.drawLines(new float[]{x-8,y-8,x+8,y+8,x-8,y+8,x+8,y-8},key);
                } else {
                    c.drawText(hints.buttons[i], x, cbase(key, y), key);
                }
            } else {
                drawIcon(c, icons[i], x, y, 20, enabled ? SEL : TEXT3);
            }
            c.drawText(text, box.left + badge + 23, cbase(label, y), label);
            right = box.left - 16;
        }
        Paint sp = tp(20, false, TEXT3);
        c.drawText(ellipsize(model.status, sp, right - 90), 80, 1036, sp);
    }

    private final Typeface display = Typeface.create("sans-serif-condensed", Typeface.BOLD);

    private void drawEmblem(Canvas c, float cx, float cy) {
        c.save();
        c.translate(cx, cy);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(INK);
        c.drawCircle(0, 0, 156, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(TEXT2);
        for (int i = 0; i < 4; i++)
            c.drawArc(-156, -156, 156, 156, 4 + 90 * i, 82, false, p);
        p.setColor(ACCENT);
        p.setStrokeWidth(7);
        c.drawArc(-144, -144, 144, 144, 224, 92, false, p);
        p.setStyle(Paint.Style.FILL);

        // Mirror the ears, mask and eye slits around the centre of the badge.
        Path face = new Path();
        face.moveTo(0, -89);
        face.lineTo(39, -82);
        face.lineTo(76, -106);
        face.lineTo(81, -56);
        face.lineTo(115, -14);
        face.lineTo(49, 9);
        face.lineTo(0, 27);
        face.close();
        Path mask = new Path();
        mask.moveTo(5, -12);
        mask.lineTo(31, -59);
        mask.lineTo(68, -66);
        mask.lineTo(105, -20);
        mask.lineTo(49, -3);
        mask.close();
        Path eye = new Path();
        eye.moveTo(27, -34);
        eye.lineTo(72, -43);
        eye.lineTo(54, -25);
        eye.lineTo(36, -24);
        eye.close();
        for (int side : new int[]{1, -1}) {
            c.save();
            c.scale(side, 1);
            p.setColor(TEXT);
            c.drawPath(face, p);
            p.setColor(INK);
            c.drawPath(mask, p);
            p.setColor(ACCENT);
            c.drawPath(eye, p);
            c.restore();
        }
        p.setColor(INK);
        c.drawOval(-13, 1, 13, 16, p);
        // PRE: P and R share the same angular bowl. The E echoes the red eyes.
        Path bowl = new Path();
        bowl.setFillType(Path.FillType.EVEN_ODD);
        bowl.moveTo(0, 0);
        bowl.lineTo(34, 0);
        bowl.lineTo(45, 11);
        bowl.lineTo(45, 32);
        bowl.lineTo(34, 43);
        bowl.lineTo(13, 43);
        bowl.lineTo(13, 68);
        bowl.lineTo(0, 68);
        bowl.close();
        bowl.addRect(13, 12, 32, 31, Path.Direction.CW);
        c.translate(-75, 38);
        p.setColor(TEXT);
        c.drawPath(bowl, p);
        c.translate(53, 0);
        c.drawPath(bowl, p);
        Path leg = new Path();
        leg.moveTo(17, 40);
        leg.lineTo(32, 40);
        leg.lineTo(49, 68);
        leg.lineTo(33, 68);
        leg.close();
        c.drawPath(leg, p);
        c.translate(56, 0);
        p.setColor(ACCENT);
        c.drawRect(0, 0, 13, 68, p);
        c.drawRect(12, 0, 42, 12, p);
        c.drawRect(12, 28, 36, 40, p);
        c.drawRect(12, 56, 42, 68, p);
        c.restore();
    }

    private void drawHome(Canvas c) {
        float cx = brandCenter();
        drawEmblem(c, cx, 262f);

        Paint title = tp(76f, true, TEXT);
        title.setTypeface(display);
        title.setLetterSpacing(0.045f);
        title.setTextAlign(Paint.Align.CENTER);
        String brand = context.getString(R.string.app_name).toUpperCase(Locale.ROOT);
        int split = brand.endsWith(" ENHANCED") ? brand.lastIndexOf(' ') : brand.length();
        String edition = brand.substring(split).trim();
        brand = brand.substring(0, split);
        title.setTextScaleX(Math.min(1f, 660f / title.measureText(brand)));
        c.drawText(brand, cx, 510f, title);
        Paint editionPaint = tp(25f, true, SEL);
        editionPaint.setLetterSpacing(0.36f);
        editionPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(edition, cx, 554f, editionPaint);

        Paint sub = tp(23f, true, TEXT2);
        sub.setTextAlign(Paint.Align.CENTER);
        sub.setLetterSpacing(0.24f);
        c.drawText(context.getString(R.string.port_subtitle), cx, 596f, sub);

        // Status pills, centered and wrapped
        Paint pill = tp(19f, false, TEXT2);
        float maxRowW = 660f, gapPill = 14f, y = 628f;
        List<float[]> places = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        float rowW = 0f;
        float startX = cx - maxRowW / 2f;
        List<Float> rowWidths = new ArrayList<>();
        List<String> rowLabels = new ArrayList<>();
        for (String label : model.pills) {
            float wLabel = pill.measureText(label);
            float wChip = 20f + 12f + wLabel + 22f;
            if (rowW > 0f && rowW + gapPill + wChip > maxRowW) {
                rowWidths.add(rowW);
                rowLabels.clear();
                places.add(null); // row break marker (not used)
                rowW = 0f;
                startX = cx - maxRowW / 2f;
            }
            // store placement relative to row start; centered later via rowWidths is complex, use simple left flow
            rowW += (rowW > 0f ? gapPill : 0f) + wChip;
            labels.add(label);
        }
        // simple flow: recompute rows and draw centered per row
        List<List<String>> rowsPills = new ArrayList<>();
        List<Float> widths = new ArrayList<>();
        List<String> curRow = new ArrayList<>();
        float curW = 0f;
        for (String label : model.pills) {
            float wChip = 20f + 12f + pill.measureText(label) + 22f;
            if (!curRow.isEmpty() && curW + gapPill + wChip > maxRowW) {
                rowsPills.add(new ArrayList<>(curRow));
                widths.add(curW);
                curRow.clear();
                curW = 0f;
            }
            curW += (curRow.isEmpty() ? 0f : gapPill) + wChip;
            curRow.add(label);
        }
        if (!curRow.isEmpty()) { rowsPills.add(new ArrayList<>(curRow)); widths.add(curW); }

        float yy = 628f;
        for (int ri = 0; ri < rowsPills.size(); ri++) {
            List<String> row = rowsPills.get(ri);
            float x = cx - widths.get(ri) / 2f;
            float hChip = 42f;
            for (String label : row) {
                float wLabel = pill.measureText(label);
                float wChip = 20f + 12f + wLabel + 22f;
                RectF chip = new RectF(x, yy, x + wChip, yy + hChip);
                roundRect(c, chip, 3f, 0xbb182029, RULE_SOFT, 1.6f);
                Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
                dot.setColor(HEALTH);
                c.drawCircle(x + 21f, yy + hChip / 2f, 5f, dot);
                c.drawText(label, x + 32f, cbase(pill, yy + hChip / 2f) + 1f, pill);
                x += wChip + gapPill;
            }
            yy += hChip + 12f;
        }

        Paint note = tp(19f, false, NOTE);
        note.setTextAlign(Paint.Align.CENTER);
        float ny = Math.max(yy + 22f, 706f);
        for (String line : wrap(model.homeNote, note, 620f)) {
            c.drawText(line, cx, ny, note);
            ny += 28f;
        }

        // Main menu card
        RectF card = new RectF(860f + extraWidth() * .44f, 118f, layoutWidth - 84f, 862f);
        roundRect(c, card, 3f, GLASS, RULE, 2f);

        Paint hdr = tp(20f, true, TEXT3);
        hdr.setLetterSpacing(0.24f);
        c.drawText(context.getString(R.string.home_menu_header), card.left + 56f, card.top + 66f, hdr);

        int n = model.rows.size();
        float rowH = Math.min(102f, (card.height() - 108f) / Math.max(1, n));
        float rowsTop = card.top + 96f;
        float rowLeft = card.left + 44f, rowRight = card.right - 44f;

        for (int i = 0; i < n; i++) {
            UiModel.Row r = model.rows.get(i);
            float top = rowsTop + i * rowH;
            RectF box = new RectF(rowLeft, top, rowRight, top + rowH - 6f);
            boolean sel = i == selected;
            if (sel) drawSelection(c, box);
            float cy = box.centerY();

            Paint icp = new Paint(Paint.ANTI_ALIAS_FLAG);
            icp.setStyle(Paint.Style.STROKE);
            icp.setStrokeWidth(2.2f);
            icp.setColor(sel ? SEL : 0xff485461);
            c.drawCircle(box.left + 40f, cy, 27f, icp);
            drawIcon(c, r.icon, box.left + 40f, cy, 19f, sel ? SEL : (r.disabled ? 0xff78828e : TEXT2));

            Paint t = tp(33f, true, r.disabled ? TEXT3 : (sel ? TEXT_LIT : TEXT));
            float valueWidth = r.value.isEmpty() ? 0f : Math.min(box.width() * .38f, 300f);
            c.drawText(ellipsize(r.title, t, box.width() - 130f - valueWidth), box.left + 88f, cy - 2f, t);
            Paint st = tp(20f, false, r.disabled ? 0xff78828e : (sel ? TEXT2 : TEXT3));
            c.drawText(ellipsize(r.sub, st, box.width() - 110f - (r.value.isEmpty() ? 0f : 300f)),
                    box.left + 88f, cy + 28f, st);

            if (!r.value.isEmpty()) {
                Paint vp = tp(20f, false, sel ? TEXT2 : TEXT3);
                vp.setTextAlign(Paint.Align.RIGHT);
                c.drawText(ellipsize(r.value, vp, valueWidth), box.right - 32f, cbase(vp, cy) + 1f, vp);
            }
            rowRects.add(box);
        }
    }

    private void drawSettings(Canvas c) {
        boolean hasTabs = !model.tabs.isEmpty();
        boolean hasPresets = !model.presets.isEmpty();
        boolean hasStorage = model.storageFrac >= 0f;
        int screen = model.screen;

        // Header
        drawIcon(c, headerIcon(screen), 100f, 66f, 17f, TEXT);
        Paint hp = tp(36f, true, TEXT);
        float headerRight = hasTabs ? layoutWidth / 2f - (model.tabs.size() * 150f + (model.tabs.size() - 1) * 12f) / 2f - 85f : layoutWidth * .55f;
        c.drawText(ellipsize(model.title, hp, Math.max(100f, headerRight - 136f)), 136f, 78f, hp);
        Paint rule = new Paint();
        rule.setColor(0x55485461);
        rule.setStrokeWidth(2f);
        c.drawLine(80f, 112f, layoutWidth - 80f, 112f, rule);

        if (hasTabs) drawTabs(c);
        if (hasStorage) drawStorage(c);
        if (!model.chip.isEmpty()) drawChip(c, model.chip);
        if (hasPresets) drawPresets(c);

        float listTop = hasPresets ? 318f : (hasStorage ? 200f : 150f);
        float listBottom = 936f;
        float listLeft = 80f, listRight = listEnd();
        float detLeft = listEnd() + 44f, detRight = layoutWidth - 80f;
        float detTop = hasPresets ? 150f : listTop;

        // Left list panel
        RectF listRect = new RectF(listLeft, listTop, listRight, listBottom);
        roundRect(c, listRect, 3f, GLASS, RULE, 2f);

        int n = model.rows.size();
        float padY = 16f;
        float innerTop = listTop + padY, innerBottom = listBottom - padY;
        float rowH = n > 0 ? Math.min(86f, (innerBottom - innerTop) / n) : 86f;
        float rx0 = listLeft + 24f, rx1 = listRight - 24f;

        for (int i = 0; i < n; i++) {
            UiModel.Row r = model.rows.get(i);
            float top = innerTop + i * rowH;
            RectF box = new RectF(rx0, top + 1f, rx1, top + rowH - 3f);
            boolean sel = i == selected;
            if (sel) drawSelection(c, box);
            float cy = box.centerY();

            drawIcon(c, r.adjustable ? UiModel.ICON_ADJUST : r.icon,
                    box.left + 35, cy, 19, r.disabled ? TEXT3 : sel ? SEL : TEXT2);
            Paint measureValue = tp(24f, true, TEXT);
            String shownValue = ellipsize(r.value, measureValue, box.width() * .34f);
            float reservedValue = shownValue.isEmpty() ? 20f : measureValue.measureText(shownValue) + (r.adjustable ? 115f : 45f);
            float labelWidth = Math.max(40f, box.width() - 66f - reservedValue - 20f);
            Paint t = tp(28f, true, r.disabled ? 0xff78828e : (sel ? TEXT_LIT : TEXT));
            c.drawText(ellipsize(r.title, t, labelWidth), box.left + 66f, cy - 5f, t);
            Paint st = tp(18f, false, r.disabled ? 0xff78828e : (sel ? TEXT2 : TEXT3));
            c.drawText(ellipsize(r.sub, st, labelWidth), box.left + 66f, cy + 22f, st);

            valueRects.add(null);
            valueCenters.add(box.right);
            if (!r.value.isEmpty()) {
                Paint vp = tp(24f, true, r.disabled ? 0xff78828e : (sel ? TEXT_LIT : TEXT2));
                float vw = vp.measureText(shownValue);
                float valRight;
                float valLeft;
                if (r.adjustable) {
                    float arrowRc = box.right - 30f;
                    Paint arr = new Paint(Paint.ANTI_ALIAS_FLAG);
                    arr.setColor(sel ? SEL : (r.disabled ? 0xff78828e : TEXT3));
                    Path pr = new Path();
                    pr.moveTo(arrowRc - 7f, cy - 9f);
                    pr.lineTo(arrowRc - 7f, cy + 9f);
                    pr.lineTo(arrowRc + 7f, cy);
                    pr.close();
                    c.drawPath(pr, arr);
                    valRight = arrowRc - 22f;
                    valLeft = valRight - vw;
                    c.drawText(shownValue, valLeft, cy + 8f, vp);
                    float arrowLc = valLeft - 22f;
                    Path pl = new Path();
                    pl.moveTo(arrowLc + 7f, cy - 9f);
                    pl.lineTo(arrowLc + 7f, cy + 9f);
                    pl.lineTo(arrowLc - 7f, cy);
                    pl.close();
                    c.drawPath(pl, arr);
                    valueRects.set(i, new RectF(valLeft - 44f, box.top, box.right, box.bottom));
                    valueCenters.set(i, valLeft + vw / 2f);
                    if (sel && r.options > 0) {
                        int cnt = r.options;
                        float pw = cnt > 4 ? 14f : 18f, pgap = 6f, ph = 4f;
                        float total = cnt * pw + (cnt - 1) * pgap;
                        float px = valLeft + (vw - total) / 2f;
                        Paint pipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                        for (int k = 0; k < cnt; k++) {
                            pipPaint.setColor(k == r.optionIndex ? SEL : PIP);
                            RectF pr2 = new RectF(px, cy + 20f, px + pw, cy + 20f + ph);
                            c.drawRoundRect(pr2, 2f, 2f, pipPaint);
                            px += pw + pgap;
                        }
                    }
                } else {
                    valRight = box.right - 30f;
                    valLeft = valRight - vw;
                    c.drawText(shownValue, valLeft, cy + 8f, vp);
                    valueRects.set(i, new RectF(valLeft - 10f, box.top, box.right, box.bottom));
                }
            }
            rowRects.add(box);
        }

        // Detail panel
        RectF detRect = new RectF(detLeft, detTop, detRight, listBottom);
        roundRect(c, detRect, 3f, GLASS, RULE, 2f);
        // corner bracket bottom-right
        Paint br = new Paint(Paint.ANTI_ALIAS_FLAG);
        br.setColor(TEXT3);
        br.setStrokeWidth(2f);
        br.setStyle(Paint.Style.STROKE);
        c.drawLine(detRect.right - 34f, detRect.bottom - 16f, detRect.right - 16f, detRect.bottom - 16f, br);
        c.drawLine(detRect.right - 16f, detRect.bottom - 34f, detRect.right - 16f, detRect.bottom - 16f, br);

        UiModel.Detail d = null;
        if (n > 0) {
            UiModel.Row cr = model.rows.get(Math.min(selected, n - 1));
            d = model.details.get(cr.id);
            if (d == null) d = new UiModel.Detail(cr.title, cr.sub);
        }
        if (d != null) {
            float x = detLeft + 30f;
            float width = detRect.width() - 60f;
            c.save();
            c.clipRect(detRect.left + 8f, detRect.top + 8f, detRect.right - 8f, detRect.bottom - 8f);
            float y = detTop + 64f;
            Paint dt = tp(38f, true, TEXT);
            for (String line : wrap(d.title, dt, width)) {
                c.drawText(line, x, y, dt);
                y += 44f;
            }
            y += 12f;
            Paint bp = tp(20.5f, false, TEXT2);
            y = paragraph(c, d.body, x, y, width, bp, 31f);
            if (!d.pairs.isEmpty()) {
                y += 18f;
                Paint lp = tp(19f, false, TEXT3);
                Paint vp = tp(19f, false, TEXT);
                for (String[] pair : d.pairs) {
                    float lw = 220f;
                    float vx = x + lw;
                    float vw = width - lw;
                    List<String> vlines = wrap(pair[1], vp, vw);
                    c.drawText(ellipsize(pair[0], lp, lw - 15f), x, y, lp);
                    float ly = y;
                    for (String vl : vlines) {
                        c.drawText(vl, vx, ly, vp);
                        ly += 28f;
                    }
                    y = Math.max(y + 30f, ly - 30f + 30f) + 6f;
                }
            }
            if (!d.note.isEmpty()) {
                y += 14f;
                Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
                dot.setColor(HEALTH);
                c.drawCircle(x + 5f, y - 5f, 4f, dot);
                Paint np = tp(18f, false, TEXT3);
                y = paragraph(c, d.note, x + 20f, y, width - 20f, np, 26f);
            }
            c.restore();
        }
    }

    private int headerIcon(int screen) {
        switch (screen) {
            case UiModel.SCREEN_GRAPHICS: return UiModel.ICON_GRAPHICS;
            case UiModel.SCREEN_CONTROLS: return UiModel.ICON_CONTROLS;
            case UiModel.SCREEN_GAMEDATA: return UiModel.ICON_DATA;
            case UiModel.SCREEN_TOOLS: return UiModel.ICON_TOOLS;
            default: return UiModel.ICON_INFO;
        }
    }

    private void drawTabs(Canvas c) {
        int n = model.tabs.size();
        float tw = 150f, gap = 12f;
        float total = n * tw + (n - 1) * gap;
        float startX = layoutWidth / 2f - total / 2f;
        float top = 18f, bottom = 104f;
        for (int i = 0; i < n; i++) {
            RectF box = new RectF(startX + i * (tw + gap), top, startX + i * (tw + gap) + tw, bottom);
            boolean sel = i == model.tab;
            roundRect(c, box, 3f, sel ? 0xcc182029 : 0, sel ? SEL : 0, 2.2f);
            float cx = box.centerX();
            int icon = i == 0 ? UiModel.ICON_GRAPHICS : (i == 1 ? UiModel.ICON_PICTURE : UiModel.ICON_DRIVER);
            drawIcon(c, icon, cx, top + 34f, 15f, sel ? SEL : TEXT3);
            Paint lp = tp(15f, sel, sel ? TEXT : TEXT3);
            lp.setTextAlign(Paint.Align.CENTER);
            c.drawText(ellipsize(model.tabs.get(i), lp, tw - 12f), cx, top + 78f, lp);
            tabRects.add(box);
        }
        // L / R badges
        Paint kp = tp(hints == PadHints.TOUCH ? 21f : 18f, true, KEY_INK);
        kp.setTextAlign(Paint.Align.CENTER);
        RectF kl = new RectF(startX - 64f, 36f, startX - 20f, 88f);
        previousTab.set(kl.left - 18, top, kl.right + 18, bottom);
        roundRect(c, kl, 3f, KEY, 0, 0f);
        c.drawText(hints.left, kl.centerX(), cbase(kp, kl.centerY()) + 1f, kp);
        RectF kr = new RectF(startX + total + 20f, 36f, startX + total + 64f, 88f);
        nextTab.set(kr.left - 18, top, kr.right + 18, bottom);
        roundRect(c, kr, 3f, KEY, 0, 0f);
        c.drawText(hints.right, kr.centerX(), cbase(kp, kr.centerY()) + 1f, kp);
    }

    private void drawChip(Canvas c, String text) {
        Paint p = tp(19f, false, TEXT2);
        float tw = p.measureText(text);
        float w = 36f + tw + 22f;
        float x1 = layoutWidth - 80f, x0 = x1 - w;
        RectF box = new RectF(x0, 40f, x1, 80f);
        roundRect(c, box, 3f, 0xaa0c1016, RULE_SOFT, 1.6f);
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(HEALTH);
        c.drawCircle(x0 + 19f, 60f, 4.5f, dot);
        c.drawText(text, x0 + 32f, cbase(p, 60f) + 1f, p);
    }

    private void drawStorage(Canvas c) {
        Paint lp = tp(20f, true, TEXT2);
        c.drawText(model.storageTitle, 80f, 162f, lp);
        float bx0 = 80f + lp.measureText(model.storageTitle) + 24f;
        Paint storageValue = tp(20f, false, TEXT2);
        float bx1 = Math.max(bx0, layoutWidth - 100f - storageValue.measureText(model.storageText));
        float by0 = 144f, by1 = 158f;
        roundRect(c, new RectF(bx0, by0, bx1, by1), 7f, TRACK, 0, 0f);
        float frac = Math.max(0f, Math.min(1f, model.storageFrac));
        if (frac > 0f) {
            float w = Math.max(14f, (bx1 - bx0) * frac);
            roundRect(c, new RectF(bx0, by0, bx0 + w, by1), 7f, SEL, 0, 0f);
        }
        Paint rp = tp(20f, false, TEXT2);
        rp.setTextAlign(Paint.Align.RIGHT);
        c.drawText(model.storageText, layoutWidth - 80f, 162f, rp);
    }

    private void drawPresets(Canvas c) {
        int n = model.presets.size();
        if (n == 0) return;
        float gap = 18f, top = 150f, h = 150f, x0 = 80f;
        float cardW = (listEnd() - x0 - gap * (n - 1)) / n;
        for (int i = 0; i < n; i++) {
            UiModel.Preset pr = model.presets.get(i);
            RectF box = new RectF(x0 + i * (cardW + gap), top, x0 + i * (cardW + gap) + cardW, top + h);
            if (pr.inUse) {
                roundRect(c, box, 3f, 0x1cff948a, 0, 0f);
                Paint gl = new Paint(Paint.ANTI_ALIAS_FLAG);
                gl.setStyle(Paint.Style.STROKE);
                gl.setStrokeWidth(7f);
                gl.setColor(0x22ff948a);
                c.drawRoundRect(box, 12f, 12f, gl);
                gl.setStrokeWidth(2.4f);
                gl.setColor(SEL);
                c.drawRoundRect(box, 12f, 12f, gl);
            } else {
                roundRect(c, box, 3f, GLASS2, RULE, 1.8f);
            }
            if (pr.inUse) {
                Paint iu = tp(14f, true, SEL);
                iu.setTextAlign(Paint.Align.RIGHT);
                iu.setLetterSpacing(0.14f);
                c.drawText(context.getString(R.string.preset_in_use), box.right - 18f, box.top + 28f, iu);
            }
            Paint t = tp(27f, true, pr.inUse ? TEXT_LIT : TEXT);
            c.drawText(ellipsize(pr.title, t, box.width() - 52f), box.left + 26f, box.top + 66f, t);
            Paint l1 = tp(17f, false, TEXT3);
            c.drawText(ellipsize(pr.l1, l1, box.width() - 46f), box.left + 26f, box.top + 98f, l1);
            if (!pr.l2.isEmpty()) {
                Paint l2 = tp(17f, false, pr.recommended ? RECOMMENDED : TEXT3);
                c.drawText(ellipsize(pr.l2, l2, box.width() - 46f), box.left + 26f, box.top + 124f, l2);
            }
            presetRects.add(box);
        }
    }

    private void drawAbout(Canvas c) {
        drawIcon(c, UiModel.ICON_INFO, 100f, 66f, 17f, TEXT);
        Paint hp = tp(36f, true, TEXT);
        c.drawText(model.title, 136f, 78f, hp);
        Paint rule = new Paint();
        rule.setColor(0x55485461);
        rule.setStrokeWidth(2f);
        c.drawLine(80f, 112f, layoutWidth - 80f, 112f, rule);

        // Left: app information card
        RectF left = new RectF(80f, 150f, 900f + extraWidth() * .48f, 936f);
        roundRect(c, left, 3f, GLASS, RULE, 2f);
        float x = left.left + 34f;
        float w = left.width() - 68f;
        float y = left.top + 66f;
        Paint at = tp(46f, true, TEXT);
        c.drawText(ellipsize(model.aboutTitle, at, w), x, y, at);
        y += 40f;
        Paint ip = tp(21f, false, TEXT2);
        y = paragraph(c, model.aboutIntro, x, y, w, ip, 31f);
        y += 22f;
        Paint lp = tp(19f, false, TEXT3);
        Paint vp = tp(19f, false, TEXT);
        float lw = 168f;
        for (String[] pair : model.aboutPairs) {
            c.drawText(ellipsize(pair[0], lp, lw - 15f), x, y, lp);
            float ly = y;
            for (String vl : wrap(pair[1], vp, w - lw)) {
                c.drawText(vl, x + lw, ly, vp);
                ly += 28f;
            }
            y = ly + 6f;
        }
        if (!model.aboutFoot.isEmpty()) {
            y += 12f;
            Paint fp = tp(18f, false, NOTE);
            y = paragraph(c, model.aboutFoot, x, y, w, fp, 26f);
        }

        // Right: links and licences card
        RectF right = new RectF(left.right + 40f, 150f, layoutWidth - 80f, 936f);
        roundRect(c, right, 3f, GLASS, RULE, 2f);
        Paint hdr = tp(20f, true, TEXT3);
        hdr.setLetterSpacing(0.24f);
        c.drawText(context.getString(R.string.about_links_header), right.left + 40f, right.top + 58f, hdr);

        int n = model.rows.size();
        float rowH = 88f;
        float rx0 = right.left + 24f, rx1 = right.right - 24f;
        float rowsTop = right.top + 82f;
        for (int i = 0; i < n; i++) {
            UiModel.Row r = model.rows.get(i);
            float top = rowsTop + i * rowH;
            RectF box = new RectF(rx0, top, rx1, top + rowH - 4f);
            boolean sel = i == selected;
            if (sel) drawSelection(c, box);
            float cy = box.centerY();
            Paint icp = new Paint(Paint.ANTI_ALIAS_FLAG);
            icp.setStyle(Paint.Style.STROKE);
            icp.setStrokeWidth(2.2f);
            icp.setColor(sel ? SEL : 0xff485461);
            c.drawCircle(box.left + 38f, cy, 25f, icp);
            drawIcon(c, r.icon, box.left + 38f, cy, 17f, sel ? SEL : TEXT2);
            Paint t = tp(29f, true, sel ? TEXT_LIT : TEXT);
            c.drawText(ellipsize(r.title, t, box.width() - 110f), box.left + 80f, cy - 3f, t);
            Paint st = tp(18f, false, sel ? TEXT2 : TEXT3);
            c.drawText(ellipsize(r.sub, st, box.width() - 110f), box.left + 80f, cy + 23f, st);
            rowRects.add(box);
        }

        float dy = rowsTop + n * rowH + 22f;
        Paint sep = new Paint();
        sep.setColor(0x55485461);
        sep.setStrokeWidth(2f);
        c.drawLine(right.left + 40f, dy, right.right - 40f, dy, sep);
        dy += 44f;
        if (n > 0) {
            UiModel.Row cr = model.rows.get(Math.min(selected, n - 1));
            UiModel.Detail d = model.details.get(cr.id);
            if (d != null) {
                float dx = right.left + 40f;
                float dw = right.width() - 80f;
                Paint dt = tp(25f, true, TEXT);
                c.drawText(ellipsize(d.title, dt, dw), dx, dy, dt);
                dy += 34f;
                Paint bp = tp(18.5f, false, TEXT2);
                dy = paragraph(c, d.body, dx, dy, dw, bp, 27f);
                if (!d.note.isEmpty()) {
                    dy += 10f;
                    Paint np = tp(17f, false, HEALTH);
                    paragraph(c, d.note, dx, dy, dw, np, 24f);
                }
            }
        }
    }

    private void drawBusy(Canvas c) {
        Paint scrim = new Paint();
        scrim.setColor(0xb8040509);
        c.drawRect(0, 0, layoutWidth, DH, scrim);
        float w = 940f, h = 310f;
        float left = (layoutWidth - w) / 2f, top = (DH - h) / 2f;
        RectF card = new RectF(left, top, left + w, top + h);
        roundRect(c, card, 3f, DEEP, RULE, 2f);
        Paint tp1 = tp(34f, true, TEXT);
        c.drawText(ellipsize(busyTitle, tp1, w - 92f), left + 46f, top + 68f, tp1);
        Paint bp = tp(20f, false, TEXT2);
        float ty = top + 112f;
        int lines = 0;
        for (String line : wrap(busyText, bp, w - 92f)) {
            if (lines >= 3) break;
            c.drawText(line, left + 46f, ty, bp);
            ty += 28f;
            lines++;
        }
        float barY = top + 196f;
        float bx0 = left + 46f, bx1 = left + w - 46f;
        roundRect(c, new RectF(bx0, barY, bx1, barY + 14f), 7f, TRACK, 0, 0f);
        float frac = Math.max(0f, Math.min(1f, busyPermille / 1000f));
        if (frac > 0f) {
            float bw = Math.max(14f, (bx1 - bx0) * frac);
            roundRect(c, new RectF(bx0, barY, bx0 + bw, barY + 14f), 7f, SEL, 0, 0f);
        }
        Paint pp = tp(18f, false, TEXT3);
        pp.setTextAlign(Paint.Align.RIGHT);
        c.drawText(String.format(Locale.ROOT, "%d%%", busyPermille / 10), bx1, barY - 12f, pp);

        RectF btn = new RectF(bx1 - 210f, top + 232f, bx1, top + 284f);
        roundRect(c, btn, 3f, 0x1cff948a, SEL, 2f);
        Paint bt = tp(22f, true, TEXT_LIT);
        bt.setTextAlign(Paint.Align.CENTER);
        c.drawText(context.getString(R.string.btn_cancel), btn.centerX(), cbase(bt, btn.centerY()) + 1f, bt);
        cancelRect.set(btn);
    }

    private void drawLicences(Canvas c) {
        Paint scrim = new Paint();
        scrim.setColor(0xb8040509);
        c.drawRect(0, 0, layoutWidth, DH, scrim);
        float w = 1160f, h = 720f;
        float left = (layoutWidth - w) / 2f, top = (DH - h) / 2f;
        RectF card = new RectF(left, top, left + w, top + h);
        roundRect(c, card, 3f, DEEP, RULE, 2f);
        Paint tp1 = tp(34f, true, TEXT);
        c.drawText(context.getString(R.string.about_licences_title), left + 48f, top + 68f, tp1);
        Paint bp = tp(20f, false, TEXT2);
        c.save();
        c.clipRect(left + 40f, top + 86f, left + w - 40f, top + h - 58f);
        paragraph(c, licencesText, left + 48f, top + 116f, w - 96f, bp, 29f);
        c.restore();
        Paint hint = tp(18f, false, TEXT3);
        hint.setTextAlign(Paint.Align.CENTER);
        c.drawText(context.getString(R.string.licences_close_hint), left + w / 2f, top + h - 32f, hint);
    }
}
