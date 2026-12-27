package ch.plum.re2recomp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Button pictures the player imported: square PNGs in the app's private storage. */
final class HudIcons {
    private static final int SIDE = 256;
    private static final Map<String, Bitmap> cache = new HashMap<>();

    private HudIcons() {}

    private static File dir(Context c) { return new File(c.getFilesDir(), "hud_icons"); }

    static List<String> list(Context c) {
        List<String> out = new ArrayList<>();
        String[] names = dir(c).list();
        if (names != null) {
            Arrays.sort(names);
            for (String n : names) if (n.endsWith(".png")) out.add(n);
        }
        return out;
    }

    /** Null when the file is gone or unreadable; the default picture is drawn then. */
    static Bitmap load(Context c, String name) {
        if (cache.containsKey(name)) return cache.get(name);
        Bitmap b = android.graphics.BitmapFactory.decodeFile(new File(dir(c), name).getPath());
        cache.put(name, b);
        return b;
    }

    /** Scales the picture into a transparent square without stretching it. Not for the main thread. */
    static String importFrom(Context c, Uri from) throws IOException {
        Bitmap src = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), from), (d, info, s) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float k = Math.min(1f, (float) SIDE / Math.max(w, h));
            d.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
            d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        int side = Math.max(src.getWidth(), src.getHeight());
        Bitmap square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        new Canvas(square).drawBitmap(src, (side - src.getWidth()) / 2f, (side - src.getHeight()) / 2f, null);
        File folder = dir(c);
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("mkdir " + folder);
        String name = "icon" + System.currentTimeMillis() + ".png";
        try (OutputStream out = new FileOutputStream(new File(folder, name))) {
            if (!square.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("png");
        }
        return name;
    }
}
