package ch.plum.re2recomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Full-screen editor of the touch HUD, at the game's own screen size: drag any control, change its size or picture.
 * Nothing is stored until Save.
 */
public class HudEditorActivity extends Activity {
    private static final int PICK_ICON = 71;

    private String game;
    private SharedPreferences prefs;
    private boolean pictures;
    private int iconTarget = -1;
    private PadView pad;
    private TextView name, size, smaller, larger, icon, skin;
    private LinearLayout panel;
    private boolean panelLow;
    private int sens = 100;
    private TextView sensText;

    static void open(Context c) {
        c.startActivity(new Intent(c, HudEditorActivity.class).putExtra("game", Launcher.selected(c)));
    }

    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(Look.wrap(base)); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Orion.theme(this);
        game = getIntent().getStringExtra("game");
        if (game == null) game = Launcher.selected(this);
        prefs = GamePrefs.of(this, game);
        pictures = state != null ? state.getBoolean("pictures") : Gamepads.pictureHud(this, prefs, game);
        iconTarget = state != null ? state.getInt("iconTarget", -1) : -1;

        pad = new PadView(this, "on",
                state != null ? state.getString("classic") : PadView.loadLayout(prefs, PadView.LAYOUT_CLASSIC),
                state != null ? state.getString("icons") : PadView.loadLayout(prefs, PadView.LAYOUT_ICONS), true);
        pad.setBackgroundColor(0xff20242a);
        applyStyle();
        String set = Launcher.perGame(prefs, "look_sens", game);
        sens = state != null ? state.getInt("sens") : set.isEmpty() ? 100 : Integer.parseInt(set);

        FrameLayout root = new FrameLayout(this);
        root.addView(pad, new FrameLayout.LayoutParams(-1, -1));
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(8), dp(6), dp(8), dp(6));
        panel.setBackground(Orion.pill(0xE6101216, Orion.HAIRLINE, 14, this));
        root.addView(panel, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        buildPanel();
        setContentView(root);

        if (state != null) pad.post(() -> pad.select(state.getInt("selected")));
        pad.onSelectionChanged(this::showSelection);
    }

    private void buildPanel() {
        LinearLayout first = row();
        name = label(14);
        name.setMinWidth(dp(96));
        first.addView(name);
        smaller = button(getString(R.string.pad_minus), () -> pad.resize(-HudLayout.STEP));
        smaller.setContentDescription(getString(R.string.pad_smaller));
        first.addView(smaller);
        size = label(14);
        size.setMinWidth(dp(56));
        first.addView(size);
        larger = button(getString(R.string.pad_plus), () -> pad.resize(HudLayout.STEP));
        larger.setContentDescription(getString(R.string.pad_larger));
        first.addView(larger);

        LinearLayout second = row();
        icon = button(getString(R.string.hud_icon), this::pickIcon);
        second.addView(icon);
        second.addView(button(getString(R.string.hud_reset_one), pad::resetSelected));
        skin = button("", () -> {
            pictures = !pictures;
            applyStyle();
        });
        second.addView(skin);

        LinearLayout look = row();
        look.addView(button("−", () -> changeSens(-25)));
        sensText = label(14);
        look.addView(sensText);
        look.addView(button("+", () -> changeSens(25)));
        changeSens(0);

        LinearLayout third = row();
        third.addView(button(getString(R.string.pad_reset), this::confirmReset));
        third.addView(button("⇅", () -> {
            panelLow = !panelLow;
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) panel.getLayoutParams();
            p.gravity = panelLow ? Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL : Gravity.CENTER;
            panel.setLayoutParams(p);
        }));
        third.addView(button(getString(R.string.btn_cancel), this::finish));
        TextView save = Orion.button(this, getString(R.string.pad_save), true, this::save);
        compact(save);
        third.addView(save, spaced());
    }

    private void changeSens(int by) {
        sens = Math.max(25, Math.min(300, sens + by));
        sensText.setText("Sensitivitas analog R " + sens + " %");
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER);
        panel.addView(r, new LinearLayout.LayoutParams(-2, -2));
        return r;
    }

    private TextView label(int sp) {
        TextView t = Orion.text(this, "", sp, Orion.INK, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(6), 0, dp(6), 0);
        return t;
    }

    private void compact(TextView b) {
        b.setTextSize(13);
        b.setMinWidth(dp(44));
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        b.setFocusable(true);
    }

    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.setMargins(dp(3), dp(3), dp(3), dp(3));
        return p;
    }

    private TextView button(String text, Runnable onClick) {
        TextView b = Orion.button(this, text, false, onClick);
        compact(b);
        b.setLayoutParams(spaced());
        return b;
    }

    private int dp(int v) { return Orion.dp(this, v); }

    private void applyStyle() {
        String scale = Launcher.perGame(prefs, "pad_size", game);
        pad.style(1f, (scale.isEmpty() ? 100 : Integer.parseInt(scale)) / 100f, "re3".equals(game), pictures);
    }

    private void showSelection() {
        String label = pad.selectionLabel();
        name.setText(label != null ? label : getString(pad.selectedStick() == 0 ? R.string.hud_stick_left : R.string.hud_stick_right));
        size.setText(getString(R.string.hud_percent, pad.sizePercent()));
        Orion.enable(smaller, pad.sizePercent() > HudLayout.MIN, false);
        Orion.enable(larger, pad.sizePercent() < HudLayout.MAX, false);
        Orion.enable(icon, pad.selectionHasIcon(), false);
        skin.setText(getString(pictures ? R.string.hud_skin_re3 : R.string.hud_skin_classic));
    }

    private void confirmReset() {
        new AlertDialog.Builder(this).setMessage(R.string.hud_reset_all)
                .setPositiveButton(android.R.string.ok, (d, w) -> pad.resetAll())
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    /** Default, the built-in pictures, the imported ones, and the import button. */
    private void pickIcon() {
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(6);
        grid.setPadding(dp(12), dp(12), dp(12), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(grid);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.hud_icon).setView(scroll)
                .setNeutralButton(R.string.hud_import, (d, w) -> importIcon())
                .setNegativeButton(android.R.string.cancel, null).create();
        choice(grid, dialog, "");
        for (String p : PadView.PICTURES) choice(grid, dialog, "b:" + p);
        for (String f : HudIcons.list(this)) choice(grid, dialog, "f:" + f);
        dialog.show();
    }

    private void choice(GridLayout grid, AlertDialog dialog, String spec) {
        ImageView v = new ImageView(this);
        v.setImageBitmap(pad.preview(spec, dp(56)));
        v.setPadding(dp(4), dp(4), dp(4), dp(4));
        v.setFocusable(true);
        v.setContentDescription(spec.isEmpty() ? getString(R.string.hud_icon_default) : spec.substring(2));
        if (spec.equals(pad.iconSpec())) v.setBackgroundColor(0x6679e5ce);
        v.setOnClickListener(x -> {
            pad.setIcon(spec);
            dialog.dismiss();
        });
        grid.addView(v);
    }

    private void importIcon() {
        iconTarget = pad.selectedIndex();
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
        try {
            startActivityForResult(i, PICK_ICON);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, R.string.hud_import_failed, Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_ICON || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri from = data.getData();
        int target = iconTarget;
        new Thread(() -> {
            String file = null;
            try {
                file = HudIcons.importFrom(this, from);
            } catch (Exception | OutOfMemoryError e) {
                android.util.Log.w("re2recomp", "icon import failed", e);
            }
            String done = file;
            runOnUiThread(() -> {
                if (done == null) {
                    Toast.makeText(this, R.string.hud_import_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                pad.select(target);
                pad.setIcon("f:" + done);
            });
        }, "icon-import").start();
    }

    private void save() {
        SharedPreferences.Editor e = prefs.edit();
        pad.saveLayouts(e);
        e.putString("look_sens_" + game, String.valueOf(sens));
        // only a changed style is written, so that "automatic" stays automatic
        if (pictures != Gamepads.pictureHud(this, prefs, game))
            e.putString("pad_skin_" + game, pictures ? "icons" : "classic");
        e.apply();
        finish();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("classic", pad.classicText());
        out.putString("icons", pad.iconsText());
        out.putBoolean("pictures", pictures);
        out.putInt("sens", sens);
        out.putInt("selected", pad.selectedIndex());
        out.putInt("iconTarget", iconTarget);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
}
