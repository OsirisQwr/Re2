package ch.plum.re2recomp;

import android.content.Context;
import android.graphics.*;
import android.view.*;

/** A progress bar that fills like liquid; a drop-in for ProgressBar (setMax, setProgress). */
final class LiquidFill extends android.widget.ProgressBar {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wave = new Path(), clip = new Path();
    private float level;
    LiquidFill(Context c) {
        super(c, null, android.R.attr.progressBarStyleHorizontal);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Orion.face(c, true));
        p.setTextSize(Orion.dp(c, 14));
    }
    @Override protected synchronized void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Orion.dp(getContext(), 40));
    }
    @Override protected synchronized void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), r = h / 2;
        float to = getMax() > 0 ? getProgress() / (float) getMax() : 0;
        level += (to - level) * 0.08f;
        double t = android.os.SystemClock.uptimeMillis() / 260.0;
        c.save();
        clip.reset();
        clip.addRoundRect(0, 0, w, h, r, r, Path.Direction.CW);
        c.clipPath(clip);
        c.drawColor(Orion.SURFACE_HI);
        for (int layer = 0; layer < 2; layer++) {
            float amp = Orion.dp(getContext(), 5) * Math.min(1f, Math.min(level, 1f - level) * 8);
            wave.reset();
            wave.moveTo(0, 0);
            for (int i = 0; i <= 16; i++)
                wave.lineTo(w * level + amp * (float) Math.sin(t * (layer + 1) * 0.8 + i * 0.7), h * i / 16);
            wave.lineTo(0, h);
            wave.close();
            p.setColor(Orion.AMBER);
            p.setAlpha(layer == 0 ? 120 : 210);
            c.drawPath(wave, p);
        }
        p.setColor(Orion.INK);
        c.drawText(Math.round(to * 100) + "%", w / 2, h / 2 - (p.ascent() + p.descent()) / 2, p);
        c.restore();
        if (isShown()) postInvalidateOnAnimation();
    }
}
