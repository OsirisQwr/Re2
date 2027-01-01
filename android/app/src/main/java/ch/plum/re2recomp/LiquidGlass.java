package ch.plum.re2recomp;

import android.content.Context;
import android.graphics.*;
import android.view.*;

/** Frosted pane with a top sheen and a rim that catches light at two corners. */
final class LiquidGlass extends android.graphics.drawable.Drawable {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final float radius, line;
    LiquidGlass(Context c, float radiusDp) { radius = Orion.dp(c, radiusDp); line = Orion.dp(c, 1.2f); }
    private static int a(int color, int alpha) { return (color & 0xFFFFFF) | (alpha << 24); }
    @Override public void draw(Canvas c) {
        box.set(getBounds());
        box.inset(line / 2, line / 2);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF000000);
        p.setShader(new LinearGradient(box.left, box.top, box.right, box.bottom,
                a(Orion.mix(Orion.AMBER, Orion.CARD, 0.16f), 0xB8), a(Orion.CARD, 0x8C), Shader.TileMode.CLAMP));
        c.drawRoundRect(box, radius, radius, p);
        p.setShader(new LinearGradient(0, box.top, 0, box.top + box.height() * 0.5f, 0x30FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawRoundRect(box, radius, radius, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(line);
        p.setShader(new LinearGradient(box.left, box.top, box.right, box.bottom,
                new int[] { 0xA0FFFFFF, a(Orion.INK, 0x18), a(Orion.INK, 0x18), 0x60FFFFFF },
                new float[] { 0f, 0.3f, 0.7f, 1f }, Shader.TileMode.CLAMP));
        c.drawRoundRect(box, radius, radius, p);
        p.setShader(null);
    }
    @Override public void getOutline(Outline o) { o.setRoundRect(getBounds(), radius); }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter f) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
