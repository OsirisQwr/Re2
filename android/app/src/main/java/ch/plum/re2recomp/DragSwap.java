package ch.plum.re2recomp;

import android.content.Context;
import android.graphics.*;
import android.view.*;

/** Long press lifts a library item; drop it on another to swap. Released in place, it opens the menu. */
final class DragSwap {
    interface Swap { void on(int from, int to); }

    static void attach(View v, int id, View[] all, Runnable menu, Swap swap) {
        final float[] down = new float[2];
        final boolean[] state = new boolean[2];   // touching, lifted
        v.setOnLongClickListener(x -> {
            if (!state[0]) { menu.run(); return true; }
            state[1] = true;
            v.getParent().requestDisallowInterceptTouchEvent(true);
            for (ViewParent q = v.getParent(); q instanceof ViewGroup; q = q.getParent()) {
                ((ViewGroup) q).setClipChildren(false);
                if (q instanceof android.widget.ScrollView) break;
            }
            ((View) v.getParent()).setTranslationZ(Orion.dp(v.getContext(), 8));
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            v.animate().scaleX(1.08f).scaleY(1.08f).translationZ(Orion.dp(v.getContext(), 16)).alpha(0.94f).setDuration(160).start();
            return true;
        });
        v.setOnTouchListener((x, e) -> {
            int action = e.getActionMasked();
            float dx = e.getRawX() - down[0], dy = e.getRawY() - down[1];
            if (action == MotionEvent.ACTION_DOWN) {
                down[0] = e.getRawX();
                down[1] = e.getRawY();
                state[0] = true;
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
            } else if (action == MotionEvent.ACTION_MOVE && state[1]) {
                v.setTranslationX(dx);
                v.setTranslationY(dy);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                state[0] = false;
                boolean lifted = state[1];
                state[1] = false;
                if (lifted && action == MotionEvent.ACTION_UP) {
                    if (Math.hypot(dx, dy) < ViewConfiguration.get(v.getContext()).getScaledTouchSlop()) menu.run();
                    else for (int i = 0; i < all.length; i++) {
                        if (i == id || all[i] == null) continue;
                        Rect r = new Rect();
                        if (all[i].getGlobalVisibleRect(r) && r.contains((int) e.getRawX(), (int) e.getRawY())) {
                            swap.on(id, i);
                            return false;
                        }
                    }
                }
                ((View) v.getParent()).setTranslationZ(0);
                ViewPropertyAnimator back = v.animate().translationZ(0).scaleX(1).scaleY(1).alpha(1).setDuration(240);
                if (lifted) back.translationX(0).translationY(0);
                back.start();
            }
            return false;
        });
    }

    /** After a rebuild, glides a view in from where it was on screen. */
    static void glide(View v, int[] from) {
        if (v == null) return;
        v.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                v.getViewTreeObserver().removeOnPreDrawListener(this);
                int[] now = new int[2];
                v.getLocationOnScreen(now);
                v.setTranslationX(from[0] - now[0]);
                v.setTranslationY(from[1] - now[1]);
                v.animate().translationX(0).translationY(0).setDuration(320)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(0.9f)).start();
                return true;
            }
        });
    }
}
