package ch.plum.re2recomp;

import android.content.Context;
import android.view.*;
import android.widget.*;

/** Swipe a list item to the left to uncover its action buttons. */
final class SwipeRow extends FrameLayout {
    private final View item;
    private final LinearLayout actions;
    private final int slop;
    private float downX, downY, start;
    private boolean dragging, closing;

    SwipeRow(Context c, View item) {
        super(c);
        this.item = item;
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        setClipChildren(false);
        actions = new LinearLayout(c);
        actions.setVisibility(INVISIBLE);
        addView(actions, new LayoutParams(-2, Orion.dp(c, 84), Gravity.END | Gravity.CENTER_VERTICAL));
        addView(item, new LayoutParams(-1, -2));
    }

    void action(String label, Runnable run) {
        TextView b = Orion.text(getContext(), label, 12, Orion.INK, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Orion.glass(getContext(), 18));
        b.setOnClickListener(v -> { settle(0); run.run(); });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Orion.dp(getContext(), 76), -1);
        p.leftMargin = Orion.dp(getContext(), 6);
        actions.addView(b, p);
    }

    private void settle(float to) {
        item.animate().translationX(to).setDuration(260)
                .setInterpolator(new android.view.animation.OvershootInterpolator(0.8f))
                .withEndAction(() -> { if (to == 0) actions.setVisibility(INVISIBLE); }).start();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            start = item.getTranslationX();
            dragging = false;
            // a tap on an open row only closes it
            closing = start < 0 && e.getX() < getWidth() + start;
            return closing;
        }
        if (a == MotionEvent.ACTION_MOVE) {
            float dx = e.getX() - downX;
            dragging = Math.abs(dx) > slop && Math.abs(dx) > Math.abs(e.getY() - downY) && (dx < 0 || start < 0);
        }
        return dragging;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        float dx = e.getX() - downX;
        if (a == MotionEvent.ACTION_MOVE) {
            if (!dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(e.getY() - downY)) dragging = true;
            if (dragging) {
                getParent().requestDisallowInterceptTouchEvent(true);
                item.animate().cancel();
                item.setScaleX(1);
                item.setScaleY(1);
                actions.setVisibility(VISIBLE);
                item.setTranslationX(Math.max(-actions.getWidth() * 1.15f, Math.min(0, start + dx)));
            }
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            if (dragging) settle(item.getTranslationX() < -actions.getWidth() / 2f ? -actions.getWidth() : 0);
            else if (closing) settle(0);
            dragging = false;
        }
        return true;
    }
}
