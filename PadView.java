package ch.plum.re2recomp;

import android.content.Context;
import android.content.SharedPreferences;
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
    private final RectF toggle = new RectF();
    private boolean shown;
    private float lookX, lookY;
    static final float LOOK_GAIN = 1.0f;
    private final SparseArray<Integer> owner = new SparseArray<>();
    private float stickCx, stickCy, stickR, rStickCx, rStickCy, rStickR, lx, ly, rx, ry, rsX0, rsY0;
    private long rsT0;
    private boolean rsMoved;
    private int held;

    /** Opacity 0.15..1, size 0.8..1.3; RE3 also gets a quick turn button. */
    void style(float opacity, float scale, boolean quickTurn, boolean iconButtons) {
        setAlpha(opacity);
        sizeScale = scale;
        re3 = quickTurn;
        icons = iconButtons;
        if (getWidth() > 0) { release(); layoutButtons(getWidth(), getHeight()); invalidate(); }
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
        if (shown) {
            shown = false;
            release();
            invalidate();
        }
    }

    static final String POSITION_KEY = "shoulder_positions";
    private static final int FIRST = 4, END = 8;
    private final ShoulderLayout layout;
    private final boolean editing;
    private final RectF original = new RectF();
    private int dragging = -1, selected = 6; // LT
    private Runnable selectionChanged;
    void onSelectionChanged(Runnable callback) {
        selectionChanged = callback;
        callback.run();
    }

    String selectionLabel() { return btns[selected].label; }
    int sizePercent() { return layout.percent(selected - FIRST); }

    boolean resize(int delta) {
        int next = sizePercent() + delta;
        if (dragging >= 0 || next < ShoulderLayout.MIN || next > ShoulderLayout.MAX) return false;
        RectF r = btns[selected].r;
        original.set(r);
        scale(r, next, Math.min(getWidth(), getHeight()) / 12f * sizeScale);
        if (blocked(r)) {
            r.set(original);
            return false;
        }
        layout.setSize(selected - FIRST, next);
        rememberCenter(selected);
        selectionChanged.run();
        invalidate();
        return true;
    }

    private void rememberCenter(int i) {
        int k = (i - FIRST) * 2;
        layout.values[k] = btns[i].r.centerX() / getWidth();
        layout.values[k+1] = btns[i].r.centerY() / getHeight();
    }

    private void scale(RectF r, int percent, float u) {
        float x = r.centerX(), y = r.centerY(), unit = u * percent / 100f;
        r.set(0, 0, unit * 2.1f, unit * .9f);
        place(r, x, y);
    }
    private float dx, dy;

    static float[] loadPositions(SharedPreferences prefs) {
        float[] result = new float[ShoulderLayout.COUNT];
        for (int i = 0; i < result.length; i++)
            result[i] = prefs.getFloat(POSITION_KEY + i, -1f);
        return result;
    }

    void savePositions(SharedPreferences prefs) {
        SharedPreferences.Editor editor = prefs.edit();
        for (int i = 0; i < layout.values.length; i++) {
            if (layout.values[i] < 0) editor.remove(POSITION_KEY + i);
            else editor.putFloat(POSITION_KEY + i, layout.values[i]);
        }
        editor.apply();
    }

    void resetPositions() {
        layout.reset();
        layoutButtons(getWidth(), getHeight());
        selectionChanged.run();
        invalidate();
    }

    PadView(Context c, String touchMode, float[] positions, boolean editing) {
        super(c);
        mode = touchMode;
        layout = new ShoulderLayout(positions);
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
        toggle.set(w - u * 2.0f, u * 0.4f, w - u * 0.4f, u * 1.2f);
        text.setTextSize(u * 0.42f);
        for (int i = FIRST; i < END; i++) {
            int k = (i - FIRST) * 2;
            if (layout.percent(i - FIRST) != 100) scale(btns[i].r, layout.percent(i - FIRST), u);
            else if (sizeScale != 1f) scale(btns[i].r, 100, u);
            if (layout.values[k] >= 0 && layout.values[k + 1] >= 0)
                place(btns[i].r, layout.values[k] * w, layout.values[k + 1] * h);
        }
        if (icons && !editing) layoutIcons(w, h, u);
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
        toggle.setEmpty();
        // shoulder buttons keep the size and place set in the launcher
        for (int i = FIRST; i < END; i++) {
            int k = (i - FIRST) * 2;
            float radius = btns[i].r.width() / 2 * layout.percent(i - FIRST) / 100f;
            float x = btns[i].r.centerX(), y = btns[i].r.centerY();
            circle(i, x, y, radius);
            if (layout.values[k] >= 0 && layout.values[k + 1] >= 0)
                place(btns[i].r, layout.values[k] * w, layout.values[k + 1] * h);
        }
    }

    private void place(RectF r, float x, float y) {
        float pad = r.height() * 0.15f;
        r.offsetTo(Math.max(pad, Math.min(getWidth() - r.width() - pad, x - r.width()/2)),
                   Math.max(pad, Math.min(getHeight() - r.height() - pad, y - r.height()/2)));
    }

    private boolean blocked(RectF r) {
        RectF area = r;
        if (RectF.intersects(area, toggle)) return true;
        for (int i = 0; i < btns.length; i++)
            if (btns[i].r != r && RectF.intersects(area, hitArea(i))) return true;
        return nearStick(area, stickCx, stickCy, stickR * 1.45f)
                || nearStick(area, rStickCx, rStickCy, rStickR * 1.38f);
    }

    private static boolean nearStick(RectF r, float x, float y, float radius) {
        return Math.hypot(x - Math.max(r.left, Math.min(r.right, x)),
                          y - Math.max(r.top, Math.min(r.bottom, y))) < radius;
    }

    private boolean editTouch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            for (int i = FIRST; i < END; i++) {
                RectF r = btns[i].r;
                if (!r.contains(e.getX(), e.getY())) continue;
                selected = dragging = i;
                selectionChanged.run();
                original.set(r);
                dx = r.centerX() - e.getX();
                dy = r.centerY() - e.getY();
                break;
            }
        } else if (dragging >= 0) {
            RectF r = btns[dragging].r;
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)
                place(r, e.getX() + dx, e.getY() + dy);
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
                r.set(original);
                dragging = -1;
            } else if (action == MotionEvent.ACTION_UP) {
                if (blocked(r)) r.set(original);
                else rememberCenter(dragging);
                dragging = -1;
            }
        }
        invalidate();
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
        for (Btn b : btns) {
            if (b.r.isEmpty()) continue;
            if (editing && (b.bits & (LB | RB | LT | RT)) != 0) {
                boolean active = btns[selected] == b;
                fill.setColor(active && blocked(b.r) ? 0xffac3036 : active ? 0xff117268 : 0xff23564f);
                stroke.setColor(active ? 0xffffffff : 0xff79e5ce);
                cv.drawRoundRect(b.r, 14, 14, fill);
                cv.drawRoundRect(b.r, 14, 14, stroke);
                stroke.setColor(Color.argb(170, 255, 255, 255));
                cv.drawText(icon(b.label), b.r.centerX(), b.r.centerY() + text.getTextSize() / 3, text);
                continue;
            }
            boolean down = (held & b.bits) != 0;
            if (icons && !editing) {
                drawIconButton(cv, b, down);
                continue;
            }
            fill.setColor(down ? Color.argb(175, 218, 56, 58) : Color.argb(75, 0, 0, 0));
            if (b.round) { cv.drawOval(b.r, fill); cv.drawOval(b.r, stroke); }
            else { cv.drawRoundRect(b.r, 14, 14, fill); cv.drawRoundRect(b.r, 14, 14, stroke); }
            cv.drawText(icon(b.label), b.r.centerX(), b.r.centerY() + text.getTextSize() / 3, text);
        }
    }

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private void drawIconButton(Canvas cv, Btn b, boolean down) {
        float x = b.r.centerX(), y = b.r.centerY(), r = b.r.width() / 2;
        fill.setColor(down ? Color.argb(175, 218, 56, 58) : Color.argb(75, 0, 0, 0));
        cv.drawCircle(x, y, r, fill);
        cv.drawCircle(x, y, r, stroke);
        line.setColor(Color.argb(235, 255, 255, 255));
        line.setStrokeWidth(Math.max(2f, r * .09f));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        String tag = null;
        cv.save();
        cv.translate(x, y);
        cv.scale(r, r);                     // the pictures are drawn in a circle of radius 1
        line.setStrokeWidth(line.getStrokeWidth() / r);
        line.setStyle(Paint.Style.STROKE);
        path.reset();
        switch (b.bits) {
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
                tag = "RT";
                break;
            case LT:                        // crosshair
                path.addCircle(0, -.08f, .34f, Path.Direction.CW);
                path.moveTo(0, -.6f); path.lineTo(0, -.3f);
                path.moveTo(0, .14f); path.lineTo(0, .44f);
                path.moveTo(-.52f, -.08f); path.lineTo(-.22f, -.08f);
                path.moveTo(.22f, -.08f); path.lineTo(.52f, -.08f);
                tag = "LT";
                break;
            case X:                         // cartridge in a turning arrow
                path.addArc(-.6f, -.6f, .6f, .6f, -40, 290);
                path.moveTo(.3f, -.66f); path.lineTo(.48f, -.38f); path.lineTo(.16f, -.3f);
                path.moveTo(-.13f, .28f); path.lineTo(-.13f, -.1f); path.quadTo(0, -.45f, .13f, -.1f);
                path.lineTo(.13f, .28f); path.close();
                tag = "X";
                break;
            case B:                         // runner
                path.addCircle(.14f, -.45f, .12f, Path.Direction.CW);
                path.moveTo(.08f, -.25f); path.lineTo(-.08f, .1f); path.lineTo(.22f, .24f); path.lineTo(.18f, .52f);
                path.moveTo(-.08f, .1f); path.lineTo(-.24f, .38f); path.lineTo(-.48f, .42f);
                path.moveTo(.06f, -.2f); path.lineTo(-.24f, -.14f); path.lineTo(-.34f, .06f);
                path.moveTo(.06f, -.2f); path.lineTo(.22f, -.02f); path.lineTo(.46f, -.04f);
                tag = "B";
                break;
            case A:                         // open hand
                path.moveTo(-.18f, .48f); path.lineTo(-.46f, .06f);
                path.moveTo(-.46f, .06f); path.quadTo(-.38f, -.06f, -.24f, .08f);
                path.lineTo(-.24f, -.38f); path.moveTo(-.07f, .02f); path.lineTo(-.07f, -.5f);
                path.moveTo(.11f, .02f); path.lineTo(.11f, -.46f); path.moveTo(.29f, .04f); path.lineTo(.29f, -.32f);
                path.moveTo(.29f, -.32f); path.lineTo(.29f, .2f); path.quadTo(.26f, .48f, .06f, .48f);
                path.lineTo(-.18f, .48f);
                tag = "A";
                break;
            case LB:                        // knife
                path.moveTo(-.12f, .06f); path.lineTo(.44f, -.52f); path.quadTo(.46f, -.14f, .08f, .24f);
                path.close();
                path.moveTo(-.24f, -.04f); path.lineTo(.18f, .36f);
                path.moveTo(-.06f, .16f); path.lineTo(-.42f, .5f);
                tag = "LB";
                break;
            case RB:                        // dodge: a side step
                path.moveTo(-.48f, -.14f); path.lineTo(.4f, -.14f);
                path.moveTo(.14f, -.42f); path.lineTo(.46f, -.14f); path.lineTo(.14f, .12f);
                tag = "RB";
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
        if (b.bits == LS || b.bits == RS) cv.drawText(icon(b.label), x, y + text.getTextSize() / 3, text);
        if (tag != null) {
            float size = text.getTextSize();
            text.setTextSize(Math.min(size * .75f, r * .3f));
            cv.drawText(icon(tag), x, y + r * .87f, text);
            text.setTextSize(size);
        }
    }

    private RectF hitArea(int i) {
        RectF r = btns[i].r;
        if (i >= FIRST && i < END) return r;
        RectF padded = new RectF(r);
        padded.inset(-r.width() * .14f, -r.height() * .14f);
        return padded;
    }

    private int hit(float x, float y) {
        if (!shown) return -2;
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
            if (h == -3) { shown = !shown; release(); invalidate(); return true; }
            owner.put(id, h);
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
                if (h == -2) {
                    if (!rsMoved && e.getEventTime() - rsT0 < 300)
                        Re2Activity.nativeTap(e.getX(idx) / getWidth(), e.getY(idx) / getHeight());
                }
                if (h >= 0) held &= ~btns[h].bits;
            }
            if (owner.size() == 0) { held = 0; lx = ly = rx = ry = 0; }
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
                if (rsMoved) Re2Activity.nativeLook((x - lookX) * LOOK_GAIN / getWidth(), (y - lookY) * LOOK_GAIN / getHeight());
                lookX = x; lookY = y;
            }
        }
        if (padChanged) send();
    }

    private void release() { owner.clear(); held = 0; lx = ly = rx = ry = 0; send(); }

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
