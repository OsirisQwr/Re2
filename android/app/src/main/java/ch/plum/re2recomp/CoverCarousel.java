package ch.plum.re2recomp;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

import java.util.List;

/**
 * Covers side by side, swiped left and right. The chosen one sits in the middle, a little larger.
 * The motion follows Shadow Hub's console home: the same springs, fling distance, edge give and spacing.
 */
@SuppressLint("ViewConstructor")
final class CoverCarousel extends FrameLayout {
    interface Listener {
        /** The cover the carousel is heading for changed. */
        void chosen(int at);
        void open(int at);
        void menu(int at);
    }

    private final Listener listener;
    private final View[] items;
    private final float touchSlop;
    private final float flingMax;
    private float position, target, velocity, step = 1, entrance = 1;
    private float stiffness, damping;
    private int chosen;
    private long lastFrame;
    private boolean springing, dragging;
    private float downX, downY, lastX;
    private VelocityTracker tracker;
    private ValueAnimator enter;

    CoverCarousel(Context c, List<View> covers, int start, Listener listener) {
        super(c);
        this.listener = listener;
        items = covers.toArray(new View[0]);
        ViewConfiguration vc = ViewConfiguration.get(c);
        touchSlop = vc.getScaledTouchSlop();
        flingMax = vc.getScaledMaximumFlingVelocity();
        chosen = Math.max(0, Math.min(items.length - 1, start));
        position = target = chosen;
        setClipChildren(false);
        setClipToPadding(false);
        setMinimumHeight(Orion.dp(c, 170));
        for (int i = 0; i < items.length; i++) {
            final int at = i;
            View v = items[i];
            v.setTag(GamepadFocus.OWN_SCALE);
            v.setClickable(true);
            v.setFocusable(at == chosen);
            v.setOnClickListener(x -> {
                if (at == chosen) listener.open(at);
                else go(at);
            });
            v.setOnLongClickListener(x -> {
                go(at);
                listener.menu(at);
                return true;
            });
            v.setOnKeyListener((x, key, e) -> {
                if (key != KeyEvent.KEYCODE_DPAD_LEFT && key != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                int next = chosen + (key == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                if (next < 0 || next >= items.length) return true;
                if (e.getAction() == KeyEvent.ACTION_DOWN) go(next);
                return true;
            });
            addView(v, new LayoutParams(0, 0));
        }
    }

    void focusChosen() { if (items.length > 0) items[chosen].requestFocus(); }

    /** Heads for a cover with the spring used for buttons and keys. */
    private void go(int at) {
        choose(at);
        spring(at, 430f, 0.88f, 0f);
    }

    private void choose(int at) {
        if (at == chosen) return;
        boolean focused = items[chosen].hasFocus();
        items[at].setFocusable(true);
        if (focused) items[at].requestFocus();
        items[chosen].setFocusable(false);
        chosen = at;
        listener.chosen(at);
    }

    // ---- layout -----------------------------------------------------------------------------------------------

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        // inside a ScrollView the first pass has no height: ask for the minimum, the fill pass gives the rest
        int h = MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED ? getSuggestedMinimumHeight()
                : MeasureSpec.getSize(hSpec);
        // 3:4 covers, with room for the middle one to grow and never so wide that the neighbours disappear
        int ch = (int) Math.min(Math.min(h / 1.12f, w * 0.60f * 4 / 3), Orion.dp(getContext(), 430));
        int cw = ch * 3 / 4;
        for (View v : items)
            v.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY));
        step = cw + Orion.dp(getContext(), 15);
        setMeasuredDimension(w, h);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (View v : items) {
            int x = (r - l - v.getMeasuredWidth()) / 2, y = (b - t - v.getMeasuredHeight()) / 2;
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
        place();
    }

    private void place() {
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < items.length; i++) {
            View v = items[i];
            float d = i - position, far = Math.abs(d);
            float near = Math.max(0f, 1f - far);
            float side = Math.max(-1f, Math.min(1f, d));
            float size = (1.08f - 0.17f * Math.min(far, 2.5f)) * (0.72f + 0.28f * entrance);
            v.setCameraDistance(12f * 160 * density);
            // neighbours turn inward and tuck behind the chosen cover
            v.setTranslationX(d * step * (1f - 0.09f * Math.min(far, 3f)));
            v.setScaleX(size);
            v.setScaleY(size);
            v.setRotationY(-32f * side - (1f - entrance) * 34f);
            v.setAlpha(Math.max(0f, 1f - 0.26f * Math.min(far, 3f)));
            v.setTranslationZ(12 * density * (4f - Math.min(far, 4f)));
        }
    }

    // ---- motion -----------------------------------------------------------------------------------------------

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        enter = ValueAnimator.ofFloat(0f, 1f);
        enter.setDuration(260);
        enter.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
        enter.addUpdateListener(a -> { entrance = (float) a.getAnimatedValue(); place(); });
        enter.start();
    }

    @Override protected void onDetachedFromWindow() {
        stopSpring();
        if (enter != null) enter.cancel();
        super.onDetachedFromWindow();
    }

    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override public void doFrame(long now) {
            if (!springing) return;
            float dt = lastFrame == 0 ? 1 / 60f : Math.min(0.064f, (now - lastFrame) / 1e9f);
            lastFrame = now;
            // a damped spring of mass 1, in small steps so a slow frame cannot make it blow up
            float friction = 2f * damping * (float) Math.sqrt(stiffness);
            for (float left = dt; left > 0; left -= 0.004f) {
                float h = Math.min(left, 0.004f);
                velocity += (-stiffness * (position - target) - friction * velocity) * h;
                position += velocity * h;
            }
            if (Math.abs(position - target) < 0.001f && Math.abs(velocity) < 0.01f) {
                position = target;
                springing = false;
            }
            place();
            if (springing) Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private void spring(float to, float k, float ratio, float startVelocity) {
        target = to;
        stiffness = k;
        damping = ratio;
        velocity = springing ? velocity : startVelocity;
        lastFrame = 0;
        if (springing) return;
        springing = true;
        Choreographer.getInstance().postFrameCallback(frame);
    }

    private void stopSpring() {
        springing = false;
        velocity = 0;
        Choreographer.getInstance().removeFrameCallback(frame);
    }

    // ---- touch ------------------------------------------------------------------------------------------------

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        track(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = e.getY();
                dragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                float dx = Math.abs(e.getX() - downX);
                if (dx > touchSlop && dx > Math.abs(e.getY() - downY)) startDrag(e.getX());
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                release();
                break;
            default:
        }
        return dragging;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent e) {
        track(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = e.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                float dx = Math.abs(e.getX() - downX);
                if (!dragging && dx > touchSlop && dx > Math.abs(e.getY() - downY)) startDrag(e.getX());
                if (dragging) {
                    float to = position - (e.getX() - lastX) / step;
                    lastX = e.getX();
                    position = Math.max(-0.45f, Math.min(items.length - 1 + 0.45f, to));
                    choose(Math.max(0, Math.min(items.length - 1, Math.round(position))));
                    place();
                }
                break;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    float vx = 0;
                    if (tracker != null) {
                        tracker.computeCurrentVelocity(1000, flingMax);
                        vx = tracker.getXVelocity();
                    }
                    int to = Math.max(0, Math.min(items.length - 1, Math.round(position - vx * 0.16f / step)));
                    choose(to);
                    spring(to, 300f, 0.9f, -vx / step);
                }
                release();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) spring(chosen, 300f, 0.9f, 0f);
                release();
                break;
            default:
        }
        return true;
    }

    private void startDrag(float x) {
        dragging = true;
        lastX = x;
        stopSpring();
        getParent().requestDisallowInterceptTouchEvent(true);
    }

    private void track(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (tracker != null) tracker.recycle();
            tracker = VelocityTracker.obtain();
        }
        if (tracker != null) tracker.addMovement(e);
    }

    private void release() {
        // a finger lifted without swiping may have stopped a spring half way
        if (!dragging && !springing && position != chosen) spring(chosen, 300f, 0.9f, 0f);
        dragging = false;
        if (tracker != null) tracker.recycle();
        tracker = null;
    }
}
