package ch.plum.re2recomp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;

/**
 * Resident Evil 2 touch gamepad overlay driving XInput pad 0 + right-side drag look (Re2Activity.native*).
 * Includes D-Pad quick-weapon shortcuts (Up/Down/Left/Right), Aim (LT), Fire (RT), Reload (X),
 * Inventory (Y), Interact (A), Cancel/Quick-Turn (B), Run (LB), Sub-Weapon (RB), Map (Back), Pause (Start).
 */
public class PadView extends View {
    static final int DPAD_UP = 0x1, DPAD_DOWN = 0x2, DPAD_LEFT = 0x4, DPAD_RIGHT = 0x8;
    static final int START = 0x10, BACK = 0x20, LS = 0x40, RS = 0x80, LB = 0x100, RB = 0x200;
    static final int A = 0x1000, B = 0x2000, X = 0x4000, Y = 0x8000;
    static final int LT = 1 << 16, RT = 1 << 17, QUICK_TURN = 1 << 18;
    private float sizeScale = 1f;
    private boolean re3;
    /** Round picture buttons placed like the mobile release of the games, instead of the Xbox lettering. */
    private boolean icons;

    private static final class Btn {
        final String label; final int bits; final RectF r = new RectF(); final boolean round;
        Btn(String label, int bits, boolean round) { this.label = label; this.bits = bits; this.round = round; }
    }

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG),
            text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Btn[] btns = {
        new Btn("A", A, true), new Btn("B", B, true), new Btn("X", X, true), new Btn("Y", Y, true),
        new Btn("LB", LB, false), new Btn("RB", RB, false), new Btn("LT", LT, false), new Btn("RT", RT, false),
        new Btn(getContext().getString(R.string.pad_map), BACK, false), new Btn(getContext().getString(R.string.pad_start), START, false),
        new Btn("LS", LS, true), new Btn("RS", RS, true),
        new Btn("↑", DPAD_UP, false), new Btn("↓", DPAD_DOWN, false),
        new Btn("←", DPAD_LEFT, false), new Btn("→", DPAD_RIGHT, false),
        new Btn("↓+B", QUICK_TURN, false),   // RE3 only
    };
    /** Names of the controls in the stored layout: the buttons in the order above, then the two sticks. */
    private static final String[] IDS = { "a", "b", "x", "y", "lb", "rb", "lt", "rt", "back", "start", "ls", "rs",
            "up", "down", "left", "right", "turn", "lstick", "rstick" };
    private static final int LSTICK = 17, RSTICK = 18;
    /** Pictures the player can put on any button, and the button each one belongs to by default. */
    static final String[] PICTURES = { "hand", "run", "reload", "case", "knife", "dodge", "aim", "pistol", "map",
            "pause", "turn", "up", "down", "left", "right" };
    private static final int[] PICTURE_BITS = { A, B, X, Y, LB, RB, LT, RT, BACK,
            START, QUICK_TURN, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT };
    private boolean shown;
    private float lookX, lookY;
    private final SparseArray<Integer> owner = new SparseArray<>();
    private float stickCx, stickCy, stickR, rStickCx, rStickCy, rStickR, lx, ly, rx, ry, rsX0, rsY0;
    private long rsT0;
    private boolean rsMoved;
    private int held;
    /* Right "analog": a touchpad. The games read no mouse reliably, so finger speed drives the right stick. */
    private int lookId = -1, idleTicks;
    private float lookSens = 1f;

    /** Right "analog" sensitivity, 1 = 100 %. */
    void sensitivity(float s) { lookSens = s; }
    private float dragX, dragY;
    private boolean ticking;
    private final Runnable lookTick = new Runnable() {
        @Override public void run() {
            float x = dragX, y = dragY, d = (float) Math.hypot(x, y);
            dragX = dragY = 0;
            if (d > 0.5f) {
                idleTicks = 0;
                // full tilt at 3.5 % of the screen height per tick; start above the game's dead zone
                float m = .27f + .73f * Math.min(1f, d * lookSens / (getHeight() * .035f));
                rx = x / d * m; ry = -y / d * m;
                send();
            } else if (++idleTicks >= 3) {   // the finger rests or left: the camera stops
                rx = ry = 0;
                ticking = false;
                send();
                return;
            }
            postDelayed(this, 16);
        }
    };

    /** Opacity 0.15..1, size 0.8..1.3; RE3 also gets a quick turn button. */
    void style(float opacity, float scale, boolean quickTurn, boolean iconButtons) {
        setAlpha(opacity);
        sizeScale = scale;
        re3 = quickTurn;
        icons = iconButtons;
        if (getWidth() > 0) { if (!editing) release(); layoutButtons(getWidth(), getHeight()); }
        changed();
    }

    static boolean isRealGamepad(InputDevice d) {
        // the same filter as the launcher's list: phone "uinput" system devices must not hide the touch controls
        if (!Gamepads.isController(d)) return false;
        int src = d.getSources();
        boolean hasPad = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!hasPad) return false;
        String name = d.getName();
        if (name != null) {
            String lo = name.toLowerCase(java.util.Locale.ROOT);
            if (lo.contains("uinput-fpc") || lo.contains("fingerprint") || lo.contains("fpc")
                    || lo.contains("goodix") || lo.contains("gpio-keys") || lo.contains("touchscreen")
                    || lo.contains("synaptics") || lo.contains("focaltech") || lo.contains("atmel")
                    || lo.contains("elan") || lo.contains("sensor") || lo.contains("virtual")
                    || lo.contains("qwerty")) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasHardwareGamepad() {
        for (int id : InputDevice.getDeviceIds()) {
            if (isRealGamepad(InputDevice.getDevice(id))) return true;
        }
        return false;
    }

    /** Touch controls on / off / auto, changed while playing from the game menu. */
    private String mode = "auto";

    void applyMode(String touchMode) {
        mode = touchMode;
        if ("on".equals(touchMode)) shown = true;
        else if ("off".equals(touchMode)) shown = false;
        else shown = !hasHardwareGamepad();
        release();
        invalidate();
    }

    public void hideForGamepad() {
        if (shown && !editing) {
            shown = false;
            release();
            invalidate();
        }
    }

    /** Intent extras and preference keys of the two layouts: the lettered pad and the RE3 picture pad. */
    static final String LAYOUT_CLASSIC = "hud_classic", LAYOUT_ICONS = "hud_icons";
    private static final String OLD_KEY = "shoulder_positions";
    private final HudLayout classicLayout, iconsLayout;
    private boolean editing;
    private int dragging = -1, selected = 6; // LT
    private Runnable selectionChanged;

    void onSelectionChanged(Runnable callback) {
        selectionChanged = callback;
        callback.run();
    }

    private void changed() {
        if (selectionChanged != null) selectionChanged.run();
        invalidate();
    }

    private HudLayout layout() { return icons ? iconsLayout : classicLayout; }

    /** The saved layout; before the first save, what the old shoulder-button editor stored. */
    static String loadLayout(SharedPreferences prefs, String key) {
        String saved = prefs.getString(key, null);
        if (saved != null) return saved;
        float[] old = new float[12];
        for (int i = 0; i < old.length; i++) old[i] = prefs.getFloat(OLD_KEY + i, -1f);
        return HudLayout.fromShoulders(old).serialize();
    }

    void saveLayouts(SharedPreferences.Editor e) {
        e.putString(LAYOUT_CLASSIC, classicLayout.serialize()).putString(LAYOUT_ICONS, iconsLayout.serialize());
    }

    String classicText() { return classicLayout.serialize(); }

    String iconsText() { return iconsLayout.serialize(); }

    // ---- editor -------------------------------------------------------------------------------------------------

    int selectedIndex() { return selected; }

    /** The editor over a running game: the controls show and are dragged instead of pressed. */
    void setEditing(boolean on) {
        release();
        editing = on;
        dragging = -1;
        if (on) shown = true;
        else applyMode(mode);
        relayout();
        if (on) select(selected);
    }

    /** The next (1) or previous (-1) control that is on screen. */
    void selectStep(int dir) {
        int i = selected;
        do i = (i + dir + IDS.length) % IDS.length; while (i != selected && !present(i));
        selected = i;
        changed();
    }

    /** Default, then each built-in picture in turn. */
    void nextPicture() {
        String now = iconSpec();
        int at = -1;
        for (int i = 0; i < PICTURES.length; i++) if (("b:" + PICTURES[i]).equals(now)) at = i;
        setIcon(at + 1 < PICTURES.length ? "b:" + PICTURES[at + 1] : "");
    }

    void select(int index) {
        if (index >= 0 && index < IDS.length && present(index)) selected = index;
        else selected = 0;
        changed();
    }

    /** Label of the selected control; null for the two sticks, see {@link #selectedStick}. */
    String selectionLabel() { return selected < btns.length ? btns[selected].label : null; }

    /** 0 left, 1 right, -1 not a stick. */
    int selectedStick() { return selected == LSTICK ? 0 : selected == RSTICK ? 1 : -1; }

    boolean selectionHasIcon() { return selected < btns.length; }

    int sizePercent() { return layout().get(IDS[selected]).size; }

    String iconSpec() { return layout().get(IDS[selected]).icon; }

    void resize(int delta) {
        layout().get(IDS[selected]).size = HudLayout.clampSize(sizePercent() + delta);
        relayout();
    }

    void setIcon(String spec) {
        if (!selectionHasIcon()) return;
        layout().get(IDS[selected]).icon = spec;
        changed();
    }

    void resetSelected() {
        layout().reset(IDS[selected]);
        relayout();
    }

    void resetAll() {
        layout().reset();
        relayout();
    }

    private void relayout() {
        if (getWidth() > 0) layoutButtons(getWidth(), getHeight());
        changed();
    }

    private boolean present(int i) {
        if (i == LSTICK) return true;
        if (i == RSTICK) return rStickR > 0;
        return getWidth() == 0 || !btns[i].r.isEmpty();
    }

    PadView(Context c, String touchMode, String classic, String pictures, boolean editing) {
        super(c);
        mode = touchMode;
        classicLayout = HudLayout.parse(classic);
        iconsLayout = HudLayout.parse(pictures);
        this.editing = editing;
        if ("on".equals(touchMode)) shown = true;
        else if ("off".equals(touchMode)) shown = false;
        else shown = !hasHardwareGamepad();
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(3f);
        stroke.setColor(Color.argb(170, 255, 255, 255));
        text.setColor(Color.argb(225, 255, 255, 255));
        text.setTextAlign(Paint.Align.CENTER);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        layoutButtons(w, h);
    }

    private void layoutButtons(int w, int h) {
        dragging = -1;
        float u = Math.min(w, h) / 12f * sizeScale;
        stickR = u * 1.55f; stickCx = u * 2.3f; stickCy = h - u * 2.5f;
        float cx = w - u * 2.5f, cy = h - u * 2.7f, b = u * 0.72f, d = u * 1.22f;
        btns[0].r.set(cx - b, cy + d - b, cx + b, cy + d + b);   // A bottom
        btns[1].r.set(cx + d - b, cy - b, cx + d + b, cy + b);   // B right
        btns[2].r.set(cx - d - b, cy - b, cx - d + b, cy + b);   // X left
        btns[3].r.set(cx - b, cy - d - b, cx + b, cy - d + b);   // Y top
        float sw = u * 2.1f, sh = u * 0.9f;
        btns[4].r.set(u * 0.5f, h - u * 6.4f, u * 0.5f + sw, h - u * 6.4f + sh);         // LB
        btns[6].r.set(u * 0.5f, h - u * 7.6f, u * 0.5f + sw, h - u * 7.6f + sh);         // LT (Aim)
        btns[5].r.set(w - u * 0.5f - sw, h - u * 6.4f, w - u * 0.5f, h - u * 6.4f + sh); // RB
        btns[7].r.set(w - u * 0.5f - sw, h - u * 7.6f, w - u * 0.5f, h - u * 7.6f + sh); // RT (Fire)
        btns[8].r.set(w / 2f - u * 2.5f, u * 0.4f, w / 2f - u * 0.35f, u * 1.2f);        // Back (Map)
        btns[9].r.set(w / 2f + u * 0.35f, u * 0.4f, w / 2f + u * 2.5f, u * 1.2f);        // Start
        float sb = u * 0.52f;
        btns[10].r.set(stickCx + stickR * 1.25f - sb, stickCy + stickR * 0.85f - sb, stickCx + stickR * 1.25f + sb, stickCy + stickR * 0.85f + sb);
        /* Dedicated Right Analog Stick (camera look) between D-Pad and face buttons */
        rStickR = u * 1.35f;
        rStickCx = w - u * 6.3f;
        rStickCy = h - u * 2.5f;
        btns[11].r.set(rStickCx - rStickR * 1.25f - sb, rStickCy + rStickR * 0.85f - sb, rStickCx - rStickR * 1.25f + sb, rStickCy + rStickR * 0.85f + sb);
        /* D-Pad (RE2 Quick Weapon Slots) positioned cleanly right of the left stick */
        float dcx = stickCx + u * 3.1f, dcy = h - u * 4.4f, db = u * 0.48f, dd = u * 1.06f;
        btns[12].r.set(dcx - db, dcy - dd - db, dcx + db, dcy - dd + db); // Up
        btns[13].r.set(dcx - db, dcy + dd - db, dcx + db, dcy + dd + db); // Down
        btns[14].r.set(dcx - dd - db, dcy - db, dcx - dd + db, dcy + db); // Left
        btns[15].r.set(dcx + dd - db, dcy - db, dcx + dd + db, dcy + db); // Right
        if (re3) btns[16].r.set(cx - u * 3.2f, cy - u * 2.72f, cx - u * 1.4f, cy - u * 1.88f);
        else btns[16].r.setEmpty();
        text.setTextSize(u * 0.42f);
        if (icons) layoutIcons(w, h, u);
        rStickR = 0;   // no right stick on screen in any game: the camera follows a finger dragged on the free screen
        applyLayout(w, h);
        if (editing && !present(selected)) selected = 0;
    }

    /** The player's sizes and places over the defaults. */
    private void applyLayout(int w, int h) {
        HudLayout l = layout();
        for (int i = 0; i < btns.length; i++) {
            RectF r = btns[i].r;
            if (r.isEmpty()) continue;
            HudLayout.Item item = l.get(IDS[i]);
            float x = item.placed() ? item.x * w : r.centerX(), y = item.placed() ? item.y * h : r.centerY();
            float k = item.size / 200f, hw = r.width() * k, hh = r.height() * k;
            boolean moved = item.placed() || item.size != 100;
            if (moved) { x = inside(x, hw, w); y = inside(y, hh, h); }
            r.set(x - hw, y - hh, x + hw, y + hh);
        }
        HudLayout.Item left = l.get(IDS[LSTICK]), right = l.get(IDS[RSTICK]);
        stickR *= left.size / 100f;
        if (left.placed() || left.size != 100) {
            stickCx = inside(left.placed() ? left.x * w : stickCx, stickR, w);
            stickCy = inside(left.placed() ? left.y * h : stickCy, stickR, h);
        }
        rStickR *= right.size / 100f;
        if (rStickR > 0 && (right.placed() || right.size != 100)) {
            rStickCx = inside(right.placed() ? right.x * w : rStickCx, rStickR, w);
            rStickCy = inside(right.placed() ? right.y * h : rStickCy, rStickR, h);
        }
    }

    private static float inside(float center, float half, int length) {
        return Math.max(half, Math.min(length - half, center));
    }

    private void circle(int i, float x, float y, float radius) {
        btns[i].r.set(x - radius, y - radius, x + radius, y + radius);
    }

    /** Map and inventory upper left, pause and D-pad upper right, actions in an arc under the right thumb. */
    private void layoutIcons(int w, int h, float u) {
        circle(8, u * 3.3f, u * 2.0f, u * .65f);             // map
        circle(3, u * 3.3f, u * 3.5f, u * .65f);             // inventory
        circle(9, w - u * 1.1f, u * 1.1f, u * .62f);         // pause
        float dx = w - u * 2.0f, dy = u * 3.6f, d = u * .8f, db = u * .43f;
        circle(12, dx, dy - d, db);
        circle(13, dx, dy + d, db);
        circle(14, dx - d, dy, db);
        circle(15, dx + d, dy, db);
        circle(7, w - u * 4.0f, h - u * 2.9f, u * 1.2f);     // fire
        circle(6, w - u * 2.5f, h - u * 5.2f, u * .85f);     // aim
        circle(2, w - u * 4.8f, h - u * 5.5f, u * .85f);     // reload
        circle(1, w - u * 1.4f, h - u * 3.2f, u * .95f);     // run / back
        circle(0, w - u * 6.5f, h - u * 3.9f, u * .8f);      // interact
        circle(4, w - u * 6.5f, h - u * 1.9f, u * .8f);      // sub-weapon
        circle(5, w - u * 4.0f, h - u * .85f, u * .65f);     // dodge
        circle(16, w - u * 1.6f, h - u * 1.15f, u * .85f);   // quick turn
        circle(10, stickCx + stickR * 1.75f, h - u * 1.0f, u * .5f);
        circle(11, stickCx + stickR * 1.75f, h - u * 2.4f, u * .5f);
        rStickR = 0;                                         // the camera follows a drag on the free screen
    }

    /** The control under a finger in the editor: a button before a stick, the smallest button first. */
    private int editHit(float x, float y) {
        int best = -1;
        for (int i = 0; i < btns.length; i++) {
            RectF r = btns[i].r;
            if (r.contains(x, y) && (best < 0 || r.width() * r.height() < btns[best].r.width() * btns[best].r.height()))
                best = i;
        }
        if (best >= 0) return best;
        if (Math.hypot(x - stickCx, y - stickCy) <= stickR) return LSTICK;
        if (rStickR > 0 && Math.hypot(x - rStickCx, y - rStickCy) <= rStickR) return RSTICK;
        return -1;
    }

    private float grabX, grabY, downX, downY, fromX, fromY;
    private boolean dragged;

    private boolean editTouch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            dragging = editHit(e.getX(), e.getY());
            if (dragging < 0) return true;
            selected = dragging;
            HudLayout.Item item = layout().get(IDS[dragging]);
            fromX = item.x; fromY = item.y;
            float cx = dragging == LSTICK ? stickCx : dragging == RSTICK ? rStickCx : btns[dragging].r.centerX();
            float cy = dragging == LSTICK ? stickCy : dragging == RSTICK ? rStickCy : btns[dragging].r.centerY();
            downX = e.getX(); downY = e.getY();
            grabX = cx - downX; grabY = cy - downY;
            dragged = false;
            changed();
        } else if (dragging >= 0) {
            HudLayout.Item item = layout().get(IDS[dragging]);
            if (action == MotionEvent.ACTION_CANCEL) {
                item.x = fromX; item.y = fromY;
                dragging = -1;
                relayout();
            } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                // a tap only selects: it must not pin a control to where the default happens to be
                float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > slop) dragged = true;
                if (dragged) {
                    item.x = Math.max(0, Math.min(1, (e.getX() + grabX) / getWidth()));
                    item.y = Math.max(0, Math.min(1, (e.getY() + grabY) / getHeight()));
                    layoutButtons(getWidth(), getHeight());
                    dragging = selected;   // laying out again ends a drag
                }
                if (action == MotionEvent.ACTION_UP) dragging = -1;
                invalidate();
            }
        }
        return true;
    }

    @Override protected void onDraw(Canvas cv) {
        if (!shown) return;
        fill.setColor(Color.argb(58, 255, 255, 255));
        cv.drawCircle(stickCx, stickCy, stickR, fill);
        cv.drawCircle(stickCx, stickCy, stickR, stroke);
        fill.setColor(Color.argb(145, 255, 255, 255));
        cv.drawCircle(stickCx + lx * stickR, stickCy - ly * stickR, stickR * 0.4f, fill);
        /* Right Analog Stick (Camera Look) */
        if (rStickR > 0) {
            fill.setColor(Color.argb(58, 255, 255, 255));
            cv.drawCircle(rStickCx, rStickCy, rStickR, fill);
            cv.drawCircle(rStickCx, rStickCy, rStickR, stroke);
            fill.setColor(Color.argb(145, 255, 255, 255));
            cv.drawCircle(rStickCx + rx * rStickR, rStickCy - ry * rStickR, rStickR * 0.4f, fill);
        }
        for (int i = 0; i < btns.length; i++) {
            Btn b = btns[i];
            if (b.r.isEmpty()) continue;
            boolean down = (held & b.bits) != 0;
            HudLayout.Item item = layout().get(IDS[i]);
            Bitmap own = item.icon.startsWith("f:") ? HudIcons.load(getContext(), item.icon.substring(2)) : null;
            int picture = item.icon.startsWith("b:") ? pictureBits(item.icon.substring(2)) : 0;
            if (own != null || picture != 0 || icons) {
                drawIconButton(cv, b, down, picture != 0 ? picture : b.bits, own);
                continue;
            }
            fill.setColor(down ? Color.argb(175, 218, 56, 58) : Color.argb(75, 0, 0, 0));
            if (b.round) { cv.drawOval(b.r, fill); cv.drawOval(b.r, stroke); }
            else { cv.drawRoundRect(b.r, 14, 14, fill); cv.drawRoundRect(b.r, 14, 14, stroke); }
            float size = text.getTextSize();
            text.setTextSize(size * item.size / 100f);
            cv.drawText(icon(b.label), b.r.centerX(), b.r.centerY() + text.getTextSize() / 3, text);
            text.setTextSize(size);
        }
        if (editing) drawSelection(cv);
    }

    private final Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);

    private void drawSelection(Canvas cv) {
        mark.setStyle(Paint.Style.STROKE);
        mark.setStrokeWidth(5f);
        mark.setColor(0xff79e5ce);
        if (selected == LSTICK) cv.drawCircle(stickCx, stickCy, stickR + 6, mark);
        else if (selected == RSTICK) cv.drawCircle(rStickCx, rStickCy, rStickR + 6, mark);
        else {
            RectF r = btns[selected].r;
            cv.drawRect(r.left - 6, r.top - 6, r.right + 6, r.bottom + 6, mark);
        }
    }

    private static int pictureBits(String name) {
        for (int i = 0; i < PICTURES.length; i++) if (PICTURES[i].equals(name)) return PICTURE_BITS[i];
        return 0;
    }

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG),
            bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();

    private final RectF art = new RectF();

    /** A thumbnail of the selected button with another picture, for the editor's picture list. */
    Bitmap preview(String spec, int px) {
        Bitmap out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        cv.drawColor(0xff20242a);
        Btn of = btns[selected < btns.length ? selected : 0];
        Btn b = new Btn(of.label, of.bits, true);
        b.r.set(3, 3, px - 3, px - 3);
        float size = text.getTextSize();
        text.setTextSize(px * .26f);
        Bitmap own = spec.startsWith("f:") ? HudIcons.load(getContext(), spec.substring(2)) : null;
        int picture = spec.startsWith("b:") ? pictureBits(spec.substring(2)) : 0;
        if (own == null && picture == 0 && !icons) {
            fill.setColor(Color.argb(75, 0, 0, 0));
            cv.drawOval(b.r, fill);
            cv.drawOval(b.r, stroke);
            cv.drawText(icon(b.label), px / 2f, px / 2f + text.getTextSize() / 3, text);
        } else {
            drawIconButton(cv, b, false, picture != 0 ? picture : b.bits, own);
        }
        text.setTextSize(size);
        return out;
    }

    /** The launcher's new layouts, for a game that is already running. */
    void setLayouts(String classic, String pictures) {
        classicLayout.replaceWith(HudLayout.parse(classic));
        iconsLayout.replaceWith(HudLayout.parse(pictures));
        release();
        relayout();
    }

    /** The button's shape with a built-in picture (that of {@code picture}) or an imported one in it. */
    private void drawIconButton(Canvas cv, Btn b, boolean down, int picture, Bitmap own) {
        float x = b.r.centerX(), y = b.r.centerY(), r = Math.min(b.r.width(), b.r.height()) / 2;
        fill.setColor(down ? Color.argb(175, 218, 56, 58) : Color.argb(75, 0, 0, 0));
        if (icons || b.round) {
            cv.drawCircle(x, y, r, fill);
            cv.drawCircle(x, y, r, stroke);
        } else {
            cv.drawRoundRect(b.r, 14, 14, fill);
            cv.drawRoundRect(b.r, 14, 14, stroke);
        }
        if (own != null) {
            float half = r * .72f;
            art.set(x - half, y - half, x + half, y + half);
            cv.drawBitmap(own, null, art, bitmapPaint);
            return;
        }
        line.setColor(Color.argb(235, 255, 255, 255));
        line.setStrokeWidth(Math.max(2f, r * .09f));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        String tag = b.bits == A ? "A" : b.bits == B ? "B" : b.bits == X ? "X" : b.bits == LB ? "LB"
                : b.bits == RB ? "RB" : b.bits == LT ? "LT" : b.bits == RT ? "RT" : null;
        cv.save();
        cv.translate(x, y);
        cv.scale(r, r);                     // the pictures are drawn in a circle of radius 1
        line.setStrokeWidth(line.getStrokeWidth() / r);
        line.setStyle(Paint.Style.STROKE);
        path.reset();
        switch (picture) {
            case BACK:                      // folded map
                path.moveTo(-.55f, -.35f); path.lineTo(-.18f, -.48f); path.lineTo(.18f, -.35f); path.lineTo(.55f, -.48f);
                path.lineTo(.55f, .35f); path.lineTo(.18f, .48f); path.lineTo(-.18f, .35f); path.lineTo(-.55f, .48f);
                path.close();
                path.moveTo(-.18f, -.48f); path.lineTo(-.18f, .35f);
                path.moveTo(.18f, -.35f); path.lineTo(.18f, .48f);
                break;
            case Y:                         // case with a handle
                path.addRoundRect(-.55f, -.22f, .55f, .45f, .1f, .1f, Path.Direction.CW);
                path.moveTo(-.22f, -.22f); path.lineTo(-.22f, -.45f); path.lineTo(.22f, -.45f); path.lineTo(.22f, -.22f);
                path.moveTo(-.55f, .06f); path.lineTo(.55f, .06f);
                break;
            case START:
                path.moveTo(-.2f, -.4f); path.lineTo(-.2f, .4f);
                path.moveTo(.2f, -.4f); path.lineTo(.2f, .4f);
                break;
            case DPAD_UP: path.moveTo(-.4f, .2f); path.lineTo(0, -.25f); path.lineTo(.4f, .2f); break;
            case DPAD_DOWN: path.moveTo(-.4f, -.2f); path.lineTo(0, .25f); path.lineTo(.4f, -.2f); break;
            case DPAD_LEFT: path.moveTo(.2f, -.4f); path.lineTo(-.25f, 0); path.lineTo(.2f, .4f); break;
            case DPAD_RIGHT: path.moveTo(-.2f, -.4f); path.lineTo(.25f, 0); path.lineTo(-.2f, .4f); break;
            case RT:                        // pistol
                path.moveTo(-.6f, -.32f); path.lineTo(.55f, -.32f); path.lineTo(.55f, -.05f); path.lineTo(.42f, -.05f);
                path.lineTo(.55f, .45f); path.lineTo(.22f, .45f); path.lineTo(.08f, .02f); path.lineTo(-.6f, -.02f);
                path.close();
                path.moveTo(-.12f, .02f); path.quadTo(-.1f, .24f, .15f, .22f);
                break;
            case LT:                        // crosshair
                path.addCircle(0, -.08f, .34f, Path.Direction.CW);
                path.moveTo(0, -.6f); path.lineTo(0, -.3f);
                path.moveTo(0, .14f); path.lineTo(0, .44f);
                path.moveTo(-.52f, -.08f); path.lineTo(-.22f, -.08f);
                path.moveTo(.22f, -.08f); path.lineTo(.52f, -.08f);
                break;
            case X:                         // cartridge in a turning arrow
                path.addArc(-.6f, -.6f, .6f, .6f, -40, 290);
                path.moveTo(.3f, -.66f); path.lineTo(.48f, -.38f); path.lineTo(.16f, -.3f);
                path.moveTo(-.13f, .28f); path.lineTo(-.13f, -.1f); path.quadTo(0, -.45f, .13f, -.1f);
                path.lineTo(.13f, .28f); path.close();
                break;
            case B:                         // runner
                path.addCircle(.14f, -.45f, .12f, Path.Direction.CW);
                path.moveTo(.08f, -.25f); path.lineTo(-.08f, .1f); path.lineTo(.22f, .24f); path.lineTo(.18f, .52f);
                path.moveTo(-.08f, .1f); path.lineTo(-.24f, .38f); path.lineTo(-.48f, .42f);
                path.moveTo(.06f, -.2f); path.lineTo(-.24f, -.14f); path.lineTo(-.34f, .06f);
                path.moveTo(.06f, -.2f); path.lineTo(.22f, -.02f); path.lineTo(.46f, -.04f);
                break;
            case A:                         // open hand
                path.moveTo(-.18f, .48f); path.lineTo(-.46f, .06f);
                path.moveTo(-.46f, .06f); path.quadTo(-.38f, -.06f, -.24f, .08f);
                path.lineTo(-.24f, -.38f); path.moveTo(-.07f, .02f); path.lineTo(-.07f, -.5f);
                path.moveTo(.11f, .02f); path.lineTo(.11f, -.46f); path.moveTo(.29f, .04f); path.lineTo(.29f, -.32f);
                path.moveTo(.29f, -.32f); path.lineTo(.29f, .2f); path.quadTo(.26f, .48f, .06f, .48f);
                path.lineTo(-.18f, .48f);
                break;
            case LB:                        // RE3: two pistol cartridges and a swap arrow; others: knife
                if (re3) {
                    for (float c = -.26f; c < .2f; c += .34f) {
                        path.moveTo(c - .12f, .46f); path.lineTo(c - .12f, -.1f);
                        path.quadTo(c - .11f, -.34f, c, -.42f); path.quadTo(c + .11f, -.34f, c + .12f, -.1f);
                        path.lineTo(c + .12f, .46f); path.close();
                        path.moveTo(c - .12f, .28f); path.lineTo(c + .12f, .28f);
                    }
                    path.moveTo(.16f, -.52f); path.quadTo(.46f, -.5f, .46f, -.14f);
                    path.moveTo(.32f, -.28f); path.lineTo(.46f, -.12f); path.lineTo(.6f, -.28f);
                    break;
                }
                path.moveTo(-.12f, .06f); path.lineTo(.44f, -.52f); path.quadTo(.46f, -.14f, .08f, .24f);
                path.close();
                path.moveTo(-.24f, -.04f); path.lineTo(.18f, .36f);
                path.moveTo(-.06f, .16f); path.lineTo(-.42f, .5f);
                break;
            case RB:                        // dodge: a side step
                path.moveTo(-.48f, -.14f); path.lineTo(.4f, -.14f);
                path.moveTo(.14f, -.42f); path.lineTo(.46f, -.14f); path.lineTo(.14f, .12f);
                break;
            case QUICK_TURN:                // U turn
                path.moveTo(.34f, .42f); path.lineTo(.34f, -.1f);
                path.arcTo(-.34f, -.44f, .34f, .24f, 0, -180, false);
                path.lineTo(-.34f, .34f);
                path.moveTo(-.54f, .14f); path.lineTo(-.34f, .36f); path.lineTo(-.14f, .14f);
                break;
            default:
                break;
        }
        cv.drawPath(path, line);
        cv.restore();
        if (picture == LS || picture == RS) cv.drawText(icon(b.label), x, y + text.getTextSize() / 3, text);
        if (tag != null) {
            float size = text.getTextSize();
            text.setTextSize(Math.min(size * .75f, r * .3f));
            cv.drawText(icon(tag), x, y + r * .87f, text);
            text.setTextSize(size);
        }
    }

    private RectF hitArea(int i) {
        RectF r = btns[i].r;
        RectF padded = new RectF(r);
        padded.inset(-r.width() * .14f, -r.height() * .14f);
        return padded;
    }

    private int hit(float x, float y) {
        if (!shown) return -2;
        for (int i = 0; i < btns.length; i++) if (btns[i].r.contains(x, y)) return i;   // on a button beats near a stick
        float dx = x - stickCx, dy = y - stickCy;
        if (dx * dx + dy * dy < stickR * stickR * 2.1f) return -1;
        float rdx = x - rStickCx, rdy = y - rStickCy;
        if (rdx * rdx + rdy * rdy < rStickR * rStickR * 1.9f) return -4;
        for (int i = 0; i < btns.length; i++) {
            if (hitArea(i).contains(x, y)) return i;
        }
        return -2;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (editing) return editTouch(e);
        // no on-screen toggle: in auto mode a touch brings the pad back after a game controller hid it
        if (!shown) {
            if (!"auto".equals(mode) || e.getActionMasked() != MotionEvent.ACTION_DOWN) return false;
            shown = true;
            invalidate();
            return true;
        }
        int a = e.getActionMasked(), idx = e.getActionIndex(), id = e.getPointerId(idx);
        switch (a) {
        case MotionEvent.ACTION_DOWN: case MotionEvent.ACTION_POINTER_DOWN: {
            int h = hit(e.getX(idx), e.getY(idx));
            owner.put(id, h);
            if (h == -2) {   // free screen = right analog touchpad, in every game
                if (lookId >= 0) h = -3;          // one finger looks at a time
                else lookId = id;
                owner.put(id, h);
            }
            if (h == -2) { rsX0 = lookX = e.getX(idx); rsY0 = lookY = e.getY(idx); rsT0 = e.getEventTime(); rsMoved = false; }
            if (h >= 0) { held |= btns[h].bits; send(); }
            move(e);
            return true;
        }
        case MotionEvent.ACTION_MOVE:
            move(e);
            return true;
        case MotionEvent.ACTION_UP: case MotionEvent.ACTION_POINTER_UP: case MotionEvent.ACTION_CANCEL: {
            Integer h = owner.get(id);
            owner.remove(id);
            if (a == MotionEvent.ACTION_CANCEL || a == MotionEvent.ACTION_UP) owner.clear();
            if (h != null) {
                if (h == -1) { lx = 0; ly = 0; }
                if (h == -4) { rx = 0; ry = 0; }
                if (id == lookId) lookId = -1;
                if (h == -2) {
                    if (!rsMoved && e.getEventTime() - rsT0 < 300)
                        Re2Activity.nativeTap(e.getX(idx) / getWidth(), e.getY(idx) / getHeight());
                }
                if (h >= 0) held &= ~btns[h].bits;
            }
            if (owner.size() == 0) { held = 0; lx = ly = rx = ry = 0; lookId = -1; dragX = dragY = 0; }
            send();
            return true;
        }
        }
        return true;
    }

    private void move(MotionEvent e) {
        boolean padChanged = false;
        for (int i = 0; i < e.getPointerCount(); i++) {
            Integer h = owner.get(e.getPointerId(i));
            if (h == null) continue;
            float x = e.getX(i), y = e.getY(i);
            if (h == -1) {
                float dx = (x - stickCx) / stickR, dy = (y - stickCy) / stickR, m = (float) Math.hypot(dx, dy);
                if (m > 1) { dx /= m; dy /= m; }
                if (dx != lx || -dy != ly) { lx = dx; ly = -dy; padChanged = true; }
            } else if (h == -4) {
                float dx = (x - rStickCx) / rStickR, dy = (y - rStickCy) / rStickR, m = (float) Math.hypot(dx, dy);
                if (m > 1) { dx /= m; dy /= m; }
                if (dx != rx || -dy != ry) { rx = dx; ry = -dy; padChanged = true; }
            } else if (h == -2) {
                if (Math.hypot(x - rsX0, y - rsY0) > Math.max(stickR * 0.15f, 12f)) rsMoved = true;
                if (rsMoved) {
                    dragX += x - lookX; dragY += y - lookY;
                    if (!ticking) { ticking = true; idleTicks = 0; post(lookTick); }
                }
                lookX = x; lookY = y;
            }
        }
        if (padChanged) send();
    }

    private void release() {
        removeCallbacks(lookTick);
        ticking = false; lookId = -1; dragX = dragY = 0;
        owner.clear(); held = 0; lx = ly = rx = ry = 0; send();
    }

    private void send() {
        boolean turn = (held & QUICK_TURN) != 0;   // stick down + B
        Re2Activity.nativeSetPad((held & 0xFFFF) | (turn ? B : 0), (held & LT) != 0 ? 255 : 0, (held & RT) != 0 ? 255 : 0,
                (int) (lx * 32767), turn ? -32767 : (int) (ly * 32767), (int) (rx * 32767), (int) (ry * 32767));
        invalidate();
    }

    /** Gaya ikon seperti PadLook Machlator: 0 Xbox, 1 PlayStation, 2 Nintendo (menurut posisi tombol). */
    private String icon(String l) {
        int style = getContext().getSharedPreferences(Launcher.PREFS, 0).getInt("pad_icons", 0);
        if (style == 0) return l;
        boolean ps = style == 1;
        switch (l) {
            case "A": return ps ? "✕" : "B";
            case "B": return ps ? "○" : "A";
            case "X": return ps ? "□" : "Y";
            case "Y": return ps ? "△" : "X";
            case "LB": return ps ? "L1" : "L";
            case "RB": return ps ? "R1" : "R";
            case "LT": return ps ? "L2" : "ZL";
            case "RT": return ps ? "R2" : "ZR";
            default: return l;
        }
    }
}
