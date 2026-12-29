package ch.plum.re2recomp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

/** The library's background: the chosen game's cover, softened, cross-fading as the choice moves. */
final class CoverBackdrop extends FrameLayout {
    private View top;

    CoverBackdrop(Context c) {
        super(c);
        // darkens (or, in the light theme, lightens) the picture so that text stays readable on any cover
        int base = Orion.NIGHT & 0x00FFFFFF;
        setForeground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { base | 0xC0000000, base | 0x66000000, base | 0xB0000000, base | 0xF5000000 }));
    }

    /** cover may be null: the game's colour is shown in its place. */
    void show(Bitmap cover, int tint, boolean animate) {
        ImageView next = new ImageView(getContext());
        next.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (cover != null) {
            // shrunk and stretched again: a cheap blur that works on every Android version
            int w = 64, h = Math.max(1, cover.getHeight() * w / Math.max(1, cover.getWidth()));
            next.setImageBitmap(Bitmap.createScaledBitmap(cover, w, h, true));
        } else {
            next.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[] { tint, Color.BLACK }));
        }
        addView(next, new LayoutParams(-1, -1));
        View old = top;
        top = next;
        if (old == null || !animate) {
            while (getChildCount() > 1) removeViewAt(0);
            return;
        }
        next.setAlpha(0f);
        next.animate().alpha(1f).setDuration(380).setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f))
                .withEndAction(() -> { while (getChildAt(0) != next && getChildAt(0) != null) removeViewAt(0); })
                .start();
    }
}
