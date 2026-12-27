package ch.plum.re2recomp;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The player's changes to the touch HUD: place, size and picture of each control. A control that was never touched is not
 * stored and keeps its default. Text form: "id,x,y,size,icon;..." with x and y as fractions of the screen.
 */
final class HudLayout {
    static final int MIN = 60, MAX = 200, STEP = 10;

    static final class Item {
        float x = -1, y = -1;
        int size = 100;
        /** "" is the default picture, "b:name" a built-in one, "f:file" an imported one. */
        String icon = "";

        boolean placed() { return x >= 0 && y >= 0; }
        boolean untouched() { return !placed() && size == 100 && icon.isEmpty(); }
    }

    private final Map<String, Item> items = new LinkedHashMap<>();

    Item get(String id) {
        Item i = items.get(id);
        if (i == null) items.put(id, i = new Item());
        return i;
    }

    void reset(String id) { items.remove(id); }

    void reset() { items.clear(); }

    void replaceWith(HudLayout other) {
        items.clear();
        items.putAll(other.items);
    }

    static int clampSize(int percent) { return Math.max(MIN, Math.min(MAX, percent)); }

    String serialize() {
        StringBuilder s = new StringBuilder();
        for (Map.Entry<String, Item> e : items.entrySet()) {
            Item i = e.getValue();
            if (i.untouched()) continue;
            s.append(String.format(Locale.ROOT, "%s,%.5f,%.5f,%d,%s;", e.getKey(), i.x, i.y, i.size, i.icon));
        }
        return s.toString();
    }

    /** Broken entries are skipped. */
    static HudLayout parse(String text) {
        HudLayout l = new HudLayout();
        if (text == null) return l;
        for (String entry : text.split(";")) {
            String[] f = entry.split(",", -1);
            if (f.length != 5 || f[0].isEmpty()) continue;
            try {
                Item i = l.get(f[0]);
                float x = Float.parseFloat(f[1]), y = Float.parseFloat(f[2]);
                if (x >= 0 && x <= 1 && y >= 0 && y <= 1) { i.x = x; i.y = y; }
                i.size = clampSize(Integer.parseInt(f[3]));
                i.icon = f[4];
            } catch (NumberFormatException e) {
                l.items.remove(f[0]);
            }
        }
        return l;
    }

    /** Takes over what the old editor stored: four x/y pairs, then four sizes, in LB, RB, LT, RT order. */
    static HudLayout fromShoulders(float[] old) {
        HudLayout l = new HudLayout();
        String[] ids = { "lb", "rb", "lt", "rt" };
        for (int n = 0; n < ids.length; n++) {
            float x = old[n * 2], y = old[n * 2 + 1];
            int size = Math.round(old[8 + n]);
            boolean placed = x >= 0 && x <= 1 && y >= 0 && y <= 1;
            if (!placed && (size < 80 || size > 150)) continue;
            Item i = l.get(ids[n]);
            if (placed) { i.x = x; i.y = y; }
            if (size >= 80 && size <= 150) i.size = size;
        }
        return l;
    }
}
