package ch.plum.re2recomp;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Start screen for Resident Evil 2 Android: locates or imports PC game data
 * (including removable SD cards via getExternalFilesDirs), manages Vulkan drivers
 * (Auto / Bundled Turnip / System / Custom .zip/.so), saves, presets, and launches the game.
 */
public class Launcher extends Activity {
    private static final int PICK_DRIVER = 3, EXPORT_LOG = 4, PICK_LSFG = 5, EXPORT_SAVE = 6, PICK_PACK = 70;
    /** Pages of this screen, for the "tab" extra. */
    static final int TAB_GRAPHICS = 0, TAB_FRAMEGEN = 1, TAB_DRIVER = 2, TAB_CONTROLS = 3, TAB_SAVE = 4, TAB_TOOLS = 5;
    static final String PREF_UPSCALE = "upscale";  // -1 by preset, 0 off, 1..4 FidelityFX quality .. performance
    static final String PREF_CPUS = "cpu_cores";   // 0 = automatic
    static final String PREF_VRAM = "vram_gb";     // 0 = automatic
    static final String PREF_TU = "tu_mode";       // "" = automatic, sysmem, gmem
    static final String PREF_ENV = "env_vars";     // NAME=VALUE, one per line
    static final String PREF_CPU_PRESET = "cpu_preset", PREF_VK_VER = "vk_version", PREF_FL = "vkd3d_fl";

    /** Stored per game. Only RE4 and RE8 start with Vulkan 1.3 and feature level 12_1. */
    static String perGame(SharedPreferences p, String key, String game) {
        String def = !GameLibrary.d3d12(game) ? "" : PREF_VK_VER.equals(key) ? "1.3" : PREF_FL.equals(key) ? "12_1" : "";
        return p.getString(key + "_" + game, def);
    }
    static final String PREF_GYRO = "gyro_aim";    // boolean
    static final String PREF_GYRO_SENS = "gyro_sens"; // 1..10

    /** The settings of the selected game: the shared ones unless it has its own. */
    private SharedPreferences gp() { return GamePrefs.of(this, selected(this)); }
    static final String PREFS = "re2recomp";
    static final String PREF_RES = "res_mode";     // 540 | 720 | 900 | native
    static final String PREF_PRESET = "gfx_preset"; // low | balanced | high
    static final String PREF_FPS = "fps_cap";      // 30 | 60
    static final String PREF_FRAMEGEN = "framegen"; // 0 = off, 2..4 = multiplier
    static final String PREF_TOUCH = "touch_mode"; // auto | on | off
    static final String PREF_PERF = "perf_mode";   // boolean

    private TextView status, helpView;
    private ProgressBar bar;
    private TextView play, cancelBtn;
    private TextView presetBtn, resBtn, fpsBtn, fgBtn, touchBtn, drvBtn, importDrvBtn, removeDrvBtn, clearJitBtn, copyLogBtn, exportLogBtn;
    private android.os.ParcelFileDescriptor packFd;
    private GameImporter importer;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** All mounted app-specific game directories (internal + removable SD cards). */
    static List<File> allImportDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null) {
            for (File f : ext) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(new File(f, "game"));
                }
            }
        }
        if (out.isEmpty()) {
            File def = a.getExternalFilesDir(null);
            if (def != null) out.add(new File(def, "game"));
        }
        return out;
    }

    /** All mounted OBB directories (internal + removable SD cards). */
    static List<File> allObbDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] obbs = a.getObbDirs();
        if (obbs != null) {
            for (File f : obbs) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Preferred import destination: mounted volume with the most free space (prefers SD card for 23.5 GB PAK). */
    private static final String[] GAMES = { "re2", "re3", "re7", "re4", "re8" };

    private static Class<?> activityFor(String game) {
        if (game.equals("re8")) return Re8Activity.class;
        if (game.equals("re4")) return Re4Activity.class;
        if (game.equals("re7")) return Re7Activity.class;
        return game.equals("re3") ? Re3Activity.class : Re2Activity.class;
    }

    static String selected(android.content.Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getString("selected_game", "re2");
    }

    static File bestImportDir(Activity a) {
        File base = baseImportDir(a);
        return selected(a).equals("re2") ? base : GameSlots.folder(a, selected(a));
    }

    static File baseImportDir(Activity a) {
        List<File> dirs = allImportDirs(a);
        File best = dirs.get(0);
        long bestFree = GameImporter.freeBytes(best);
        for (int i = 1; i < dirs.size(); i++) {
            File cand = dirs.get(i);
            long free = GameImporter.freeBytes(cand);
            if (free > bestFree) { best = cand; bestFree = free; }
        }
        return best;
    }

    static boolean isSdCard(Activity a, File dir) {
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null && ext.length > 1) {
            String p = dir.getAbsolutePath();
            for (int i = 1; i < ext.length; i++) {
                if (ext[i] != null && p.startsWith(ext[i].getAbsolutePath())) return true;
            }
        }
        return false;
    }

    /** Locates installed game data across internal storage, removable SD card, and OBB dirs. */
    static File gameDir(Activity a) {
        return selected(a).equals("re2") ? re2Dir(a) : GameSlots.folder(a, selected(a));
    }

    static File re2Dir(Activity a) {
        File external = ExternalStore.linked(a, "re2");
        if (external != null) return external;
        for (File d : allImportDirs(a)) {
            if (GameImporter.installed(d)) return d;
        }
        for (File o : allObbDirs(a)) {
            if (GameImporter.installed(o)) return o;
        }
        return baseImportDir(a);
    }

    /** Accessible save directory in Android/media/<pkg>/saves with .nomedia (falls back to userDir/steam_saves). */
    @SuppressWarnings("deprecation")
    static File saveDir(Activity a) { return GameSlots.saves(a, selected(a)); }

    static File userDir(Activity a) { return GameSlots.user(a, selected(a)); }
    static File re2User(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }
    static File jitCacheDir(Activity a) { return new File(userDir(a), "jit_cache"); }

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        if (list == null) return 0L;
        long s = 0L;
        for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteRecursive(c);
        f.delete();
    }

    private String driverLabel(SharedPreferences p) {
        String mode = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        if ("turnip".equals(mode)) return getString(R.string.drv_turnip);
        if ("system".equals(mode)) return getString(R.string.drv_system);
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) return getString(R.string.drv_custom, cd.name);
        return getString(R.string.drv_auto);
    }

    private boolean isLowRamDevice() {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.totalMem > 0L && mi.totalMem <= (9L << 30);
    }

    private String defaultPreset() { return "balanced"; }
    private int defaultFps() { return isLowRamDevice() ? 30 : 60; }
    private String defaultRes() {
        if (!isLowRamDevice()) return "720";
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int maxDim = Math.max(dm.widthPixels, dm.heightPixels);
        if (maxDim >= 2400) return "1080";
        if (maxDim >= 1600) return "900";
        return "720";
    }


    /** A tappable row of the settings cards; the text is set by updateSettingButtons() and friends. */
    private void choiceRow(LinearLayout into, String title, String key, String[] values, String[] names) {
        String game = selected(this);
        TextView t = settingRow(into, () -> {});
        Runnable show = () -> {
            String now = perGame(gp(), key, game);
            t.setText(title + ": " + now);   // a value set by the in-game slider
            for (int i = 0; i < values.length; i++) if (values[i].equals(now)) t.setText(title + ": " + names[i]);
        };
        t.setOnClickListener(x -> {
            String now = perGame(gp(), key, game);
            int at = 0;
            for (int i = 0; i < values.length; i++) if (values[i].equals(now)) at = i;
            gp().edit().putString(key + "_" + game, values[(at + 1) % values.length]).apply();
            show.run();
        });
        show.run();
    }

    private TextView settingRow(LinearLayout into, Runnable onClick) {
        // "Title: value" is shown as a small title with the value large below it
        TextView t = new TextView(this) {
            @Override public void setText(CharSequence s, BufferType type) {
                int at = s == null ? -1 : s.toString().indexOf(": ");
                if (at > 0) {
                    android.text.SpannableString two = new android.text.SpannableString(
                            s.subSequence(0, at) + "\n" + s.subSequence(at + 2, s.length()));
                    two.setSpan(new android.text.style.RelativeSizeSpan(0.85f), 0, at, 0);
                    two.setSpan(new android.text.style.ForegroundColorSpan(Orion.INK_SOFT), 0, at, 0);
                    two.setSpan(new android.text.style.ForegroundColorSpan(Orion.AMBER), at + 1, two.length(), 0);
                    super.setText(two, BufferType.SPANNABLE);
                } else super.setText(s, type);
            }
            @Override public void setEnabled(boolean e) { super.setEnabled(e); setAlpha(e ? 1f : 0.4f); }
        };
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTextColor(Orion.INK);
        t.setTypeface(Orion.face(this, false));
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        Orion.bounce(t);
        t.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((Orion.INK & 0x00FFFFFF) | 0x26000000),
                Orion.glass(this, 16), null));
        t.setOnClickListener(v -> { if (t.isEnabled()) onClick.run(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(6), dp(4), dp(6), dp(4));
        into.addView(t, lp);
        return t;
    }

    /** Back to the defaults, or the suggested settings, for the selected game only (it gets its own settings). */
    private void applySettings(boolean recommended) {
        String game = selected(this);
        if (!GamePrefs.own(this, game)) GamePrefs.setOwn(this, game, true);
        SharedPreferences.Editor e = gp().edit();
        for (String k : new String[] { PREF_PRESET, PREF_RES, PREF_FPS, Re2Activity.PREF_LIVE_FPS, PREF_PERF, PREF_UPSCALE,
                PREF_CPUS, PREF_VRAM, PREF_TU, PREF_ENV, PREF_FRAMEGEN }) e.remove(k);
        for (String k : new String[] { PREF_CPU_PRESET, PREF_VK_VER, PREF_FL, "interlaced", "frame_queue", "shader_threads" })
            e.remove(k + "_" + game);
        if (recommended) {
            boolean low = isLowRamDevice(), heavy = GameLibrary.d3d12(game);
            e.putString(PREF_PRESET, low ? "low" : "balanced")
                    .putString(PREF_RES, low && "re8".equals(game) ? "540" : "720")
                    // RE8 is steadier at 30 as well
                    // RE4 (Direct3D 12) has no frame limiter here; RE7 is steadier at 30
                    .putInt(PREF_FPS, low || "re7".equals(game) || "re8".equals(game) ? 30 : 60)
                    .putBoolean(PREF_PERF, false);   // performance mode forces low graphics and runs hot
            if (heavy) e.putString(PREF_CPU_PRESET + "_" + game, "intermediate");
        }
        e.commit();
        // write the game's graphics file again, even when it was changed inside the game
        new File(userDir(this), ".cfg_re4_v2").delete();
        new File(userDir(this), ".cfg_re8_v2").delete();
        new File(userDir(this), ".cfg_re2_v8").delete();
        android.widget.Toast.makeText(this, recommended ? "Setingan rekomendasi diterapkan" : "Kembali ke setingan default",
                android.widget.Toast.LENGTH_SHORT).show();
        recreate();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    private String fpsLabel(int fps) {
        if (fps == 30) return getString(R.string.fps_30);
        if (fps == 90) return getString(R.string.fps_90);
        if (fps == 120) return getString(R.string.fps_120);
        if (fps <= 0) return getString(R.string.fps_unlimited);
        return getString(R.string.fps_60);
    }

    private Orion.Row perfRow;
    private TextView engineBtn, flowBtn, lightBtn, dllBtn, removeDllBtn, fgNote, upscaleBtn, cpuBtn, gyroBtn, sensBtn;
    private TextView[] categories;
    private static int category;

    /** Shoulders switch the category, B goes back to the library. */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        int k = e.getKeyCode();
        boolean press = e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
        if (k == android.view.KeyEvent.KEYCODE_BUTTON_L1 || k == android.view.KeyEvent.KEYCODE_BUTTON_R1) {
            if (press && categories != null) {
                int n = categories.length;
                TextView next = categories[(category + (k == android.view.KeyEvent.KEYCODE_BUTTON_R1 ? 1 : n - 1)) % n];
                next.callOnClick();
                next.requestFocus();
            }
            return true;
        }
        if (k == Gamepads.backKey(this)) { if (press) finish(); return true; }
        if (k == Gamepads.selectKey(this)) {
            View f = getCurrentFocus();
            if (press && f != null) f.performClick();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** The game runs in its own process and writes settings there: reload the file when it changed. */
    @SuppressWarnings("deprecation")
    @Override public SharedPreferences getSharedPreferences(String name, int mode) {
        return super.getSharedPreferences(name, mode | MODE_MULTI_PROCESS);
    }

    private void cycleInt(String key, int fallback, int[] choices) {
        SharedPreferences p = gp();
        int now = p.getInt(key, fallback), at = -1;
        for (int i = 0; i < choices.length; i++) if (choices[i] == now) at = i;
        p.edit().putInt(key, choices[(at + 1) % choices.length]).apply();
        updateSettingButtons();
    }

    private void pickSaveExport() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_TITLE, selected(this) + "-save.zip");
        startActivityForResult(i, EXPORT_SAVE);
    }

    private void updateSettingButtons() {
        SharedPreferences p = gp();
        if (perfRow != null) perfRow.set(getString(p.getBoolean(PREF_PERF, !isLowRamDevice()) ? R.string.o_on : R.string.o_off));

        String preset = p.getString(PREF_PRESET, defaultPreset());
        int pStr = R.string.preset_low;
        if ("balanced".equals(preset)) pStr = R.string.preset_balanced;
        else if ("high".equals(preset)) pStr = R.string.preset_high;
        presetBtn.setText(getString(R.string.setting_preset, getString(pStr)));

        String res = p.getString(PREF_RES, defaultRes());
        int resStr = R.string.res_720p;
        if ("540".equals(res)) resStr = R.string.res_540p;
        else if ("900".equals(res)) resStr = R.string.res_900p;
        else if ("1080".equals(res)) resStr = R.string.res_1080p;
        else if ("native".equals(res)) resStr = R.string.res_native;
        resBtn.setText(getString(R.string.setting_res, getString(resStr)));

        int fps = p.getInt(PREF_FPS, defaultFps());
        fpsBtn.setText(getString(R.string.setting_fps, fpsLabel(fps)));
        int fg = p.getInt(PREF_FRAMEGEN, 0);
        fgBtn.setText(getString(R.string.fg_multiplier, fg < 2 ? getString(R.string.o_off) : fg + "×"));
        boolean lsfg = "lsfg".equals(FrameGen.engine(p));
        engineBtn.setText(getString(R.string.fg_engine, lsfg ? "LSFG (Lossless Scaling)" : "win-fg"));
        flowBtn.setText(getString(R.string.fg_flow, FrameGen.flow(p)));
        lightBtn.setText(getString(R.string.fg_light, getString(FrameGen.light(p) ? R.string.o_on : R.string.o_off)));
        flowBtn.setVisibility(lsfg ? View.VISIBLE : View.GONE);
        lightBtn.setVisibility(lsfg ? View.VISIBLE : View.GONE);
        dllBtn.setText(getString(FrameGen.hasDll(this) ? R.string.fg_dll_row_ready : R.string.fg_dll_row_pick));
        removeDllBtn.setVisibility(FrameGen.hasDll(this) ? View.VISIBLE : View.GONE);
        fgNote.setText(lsfg && !FrameGen.hasDll(this) ? R.string.fg_need_dll : R.string.fg_note);
        fgNote.setTextColor(lsfg && !FrameGen.hasDll(this) ? Orion.WARN : Orion.INK_SOFT);

        int up = p.getInt(PREF_UPSCALE, -1);
        String[] ups = getResources().getStringArray(R.array.upscale_names);
        upscaleBtn.setText(getString(R.string.setting_upscale, ups[Math.max(0, Math.min(ups.length - 1, up + 1))]));
        int cpus = p.getInt(PREF_CPUS, 0);
        cpuBtn.setText(getString(R.string.setting_cpus, cpus <= 0 ? getString(R.string.o_auto) : String.valueOf(cpus)));
        gyroBtn.setText(getString(R.string.setting_gyro, getString(p.getBoolean(PREF_GYRO, false) ? R.string.o_on : R.string.o_off)));
        sensBtn.setText(getString(R.string.setting_gyro_sens, p.getInt(PREF_GYRO_SENS, 5)));
        sensBtn.setVisibility(p.getBoolean(PREF_GYRO, false) ? View.VISIBLE : View.GONE);

        String touch = p.getString(PREF_TOUCH, "auto");
        int tStr = R.string.touch_auto;
        if ("on".equals(touch)) tStr = R.string.touch_on;
        else if ("off".equals(touch)) tStr = R.string.touch_off;
        touchBtn.setText(getString(R.string.setting_touch, getString(tStr)));

        drvBtn.setText(getString(R.string.setting_driver, driverLabel(p)));
        VulkanDriverManager.CustomDriver selCustom = VulkanDriverManager.findSelected(this, p);
        removeDrvBtn.setVisibility(selCustom != null ? View.VISIBLE : View.GONE);
    }

    private void cycleDriver() {
        SharedPreferences p = gp();
        List<String> modes = new ArrayList<>();
        modes.add("auto");
        modes.add("turnip");
        modes.add("system");
        for (VulkanDriverManager.CustomDriver d : VulkanDriverManager.list(this)) {
            modes.add("custom:" + d.id);
        }
        String cur = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        int idx = modes.indexOf(cur);
        String next = modes.get((idx + 1) % modes.size());
        p.edit().putString(VulkanDriverManager.PREF_DRIVER_MODE, next).apply();
        updateSettingButtons();
    }

    private void updateJitCacheButton() {
        if (clearJitBtn == null) return;
        File u = userDir(this);
        long bytes = dirSize(jitCacheDir(this))
                + dirSize(new File(u, "dxvk_cache"))
                + dirSize(new File(u, "mesa_cache"))
                + dirSize(new File(getCacheDir(), "mesa_cache"))
                + dirSize(new File(u, "app_process64.dxvk-cache"))
                + dirSize(new File(u, "vk_pipeline.cache"));
        String sz = bytes <= 0L
                ? getString(R.string.status_jit_cache_empty)
                : String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        clearJitBtn.setText(getString(R.string.btn_clear_jit_cache, sz));
        clearJitBtn.setEnabled(bytes > 0L);
    }

    private String readSmallFile(File f) {
        if (!f.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 4096)];
            int n = fis.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void appendDiagnosticHeader(StringBuilder sb) {
        SharedPreferences p = gp();
        sb.append("=== Resident Evil 2 Android Diagnostic Header ===\n");
        boolean hasAot = Re2Activity.hasBundledAot(this);
        sb.append("App: v").append(BuildConfig.VERSION_NAME)
          .append(" (code ").append(BuildConfig.VERSION_CODE)
          .append(hasAot ? ", ARM64 AOT + Lazy JIT re2jit-v4" : (BuildConfig.LAZY_JIT ? ", Lazy JIT re2jit-v4" : ", AOT")).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT);
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) {
            sb.append(" / SoC ").append(Build.SOC_MODEL);
        }
        sb.append(")\n");
        sb.append("Launcher Settings: res=").append(p.getString(PREF_RES, defaultRes()))
          .append(" preset=").append(p.getString(PREF_PRESET, defaultPreset()))
          .append(" fps=").append(p.getInt(PREF_FPS, defaultFps()))
          .append(" driver=").append(p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"))
          .append(" touch=").append(p.getString(PREF_TOUCH, "auto")).append('\n');
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            sb.append("Custom Vulkan Driver: ").append(cd.name).append(" (").append(cd.dirPath).append('/').append(cd.libName).append(")\n");
        }
        String lastDiag = readSmallFile(new File(userDir(this), "last_diag.txt"));
        if (!lastDiag.isEmpty()) {
            sb.append(lastDiag).append('\n');
        } else {
            String gpuModel = readSmallFile(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
            if (!gpuModel.isEmpty()) sb.append("GPU: ").append(gpuModel).append('\n');
        }
        sb.append("GameDir: ").append(gameDir(this).getAbsolutePath()).append('\n');
        sb.append("=================================================\n");
    }

    private void appendTailFiltered(StringBuilder sb, File f, long maxBytes, String tag) {
        if (!f.isFile()) { sb.append("(not present)\n"); return; }
        long len = f.length();
        if (len <= 0L) { sb.append("(empty)\n"); return; }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            int cap = (int) Math.min(len, maxBytes);
            if (len > cap) {
                raf.seek(len - cap);
                sb.append("[").append(tag).append("] truncated first ").append((len - cap) / 1024L).append(" KB of ").append(f.getName()).append('\n');
            }
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = len > cap && lines.length > 1 ? 1 : 0;
            int suppressed = 0;
            for (int i = start; i < lines.length; i++) {
                String line = lines[i];
                /* Collapse repetitive teardown/DXGI query spam so real errors stay visible */
                if (line.contains("Unknown interface query") || line.contains("DeleteCriticalSection")
                        || line.contains("VirtualFree") || line.startsWith("warn:  hp: fence sync")) {
                    suppressed++;
                    continue;
                }
                sb.append(line).append('\n');
            }
            if (suppressed > 0) sb.append("[").append(tag).append("] filtered ").append(suppressed).append(" noisy lines\n");
        } catch (Exception e) {
            sb.append("[").append(tag).append("] read error (").append(f.getName()).append("): ").append(e.getMessage()).append('\n');
        }
    }

    private void copyRuntimeLog() {
        StringBuilder sb = new StringBuilder();
        appendDiagnosticHeader(sb);
        sb.append("--- mods ---\n");
        appendTailFiltered(sb, new File(userDir(this), "mods/report.txt"), 32L * 1024L, "copy-log");
        File logFile = new File(userDir(this), "runtime.log");
        boolean hasLog = logFile.isFile() && logFile.length() > 0L;
        appendTailFiltered(sb, logFile, 256L * 1024L, "copy-log");
        File errFile = new File(userDir(this), "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            sb.append("\n--- stderr / JIT ---\n");
            appendTailFiltered(sb, errFile, 64L * 1024L, "copy-log");
        }
        appendAppLogcat(sb);
        String out = sb.toString();
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("re2-runtime.log", out));
            if (hasLog) status.setText(getString(R.string.status_log_copied, Math.max(1, out.length() / 1024)));
            else status.setText(R.string.status_log_empty);
        }
    }

    private String buildExportLog() {
        StringBuilder sb = new StringBuilder(65536);
        appendDiagnosticHeader(sb);
        File u = userDir(this);
        sb.append("\n=== mods ===\n");
        appendTailFiltered(sb, new File(u, "mods/report.txt"), 64L * 1024L, "export-log");
        sb.append("\n=== runtime.log ===\n");
        appendTailFiltered(sb, new File(u, "runtime.log"), 2L * 1024L * 1024L, "export-log");

        File errFile = new File(u, "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            sb.append("\n=== stderr.log ===\n");
            appendTailFiltered(sb, errFile, 512L * 1024L, "export-log");
        }

        File[] extras = u.listFiles((dir, name) -> {
            String lo = name.toLowerCase(Locale.US);
            return lo.startsWith("crash") || lo.startsWith("stopdump") || lo.startsWith("port-last-trap")
                    || lo.endsWith("_d3d11.log") || lo.endsWith(".dmp.txt");
        });
        if (extras != null && extras.length > 0) {
            java.util.Arrays.sort(extras, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int count = Math.min(extras.length, 4);
            for (int i = 0; i < count; i++) {
                if (!extras[i].isFile() || extras[i].length() <= 0L) continue;
                sb.append("\n=== ").append(extras[i].getName()).append(" ===\n");
                appendTailFiltered(sb, extras[i], 256L * 1024L, "export-log");
            }
        }

        appendAppLogcat(sb);
        return sb.toString();
    }

    // Launcher and :game have different PIDs but share the app UID.
    private void appendAppLogcat(StringBuilder sb) {
        sb.append("\n=== logcat (recent process lines) ===\n");
        try {
            Process proc = new ProcessBuilder("logcat", "-d", "-t", "200", "--uid=" + android.os.Process.myUid())
                    .redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int totalChars = 0;
                while ((line = br.readLine()) != null && totalChars < 65536) {
                    sb.append(line).append('\n');
                    totalChars += line.length() + 1;
                }
            }
            proc.destroy();
        } catch (Exception e) {
            sb.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        }
    }

    private void exportRuntimeLog() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "re2-log-" + ts + ".txt");
        try {
            startActivityForResult(i, EXPORT_LOG);
        } catch (Exception e) {
            status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
        }
    }

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(Look.wrap(base)); }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        // lay the page out again only when the screen turned (a gamepad connecting also lands here), never during an import
        if (c.orientation != shownOrientation && importer == null) recreate();
    }

    private int shownOrientation;

    @Override protected void onCreate(Bundle b) {
        Look.apply(this);
        super.onCreate(b);
        shownOrientation = getResources().getConfiguration().orientation;
        if (b == null && getIntent().hasExtra("tab")) category = getIntent().getIntExtra("tab", 0);
        GameImporter.MAIN_EXE = selected(this) + ".exe";
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        for (File d : allImportDirs(this)) d.mkdirs();
        userDir(this).mkdirs();
        saveDir(this);

        immersive();

        // the selected game's state and the play button, on the card at the top
        status = Orion.text(this, "", 13, Orion.INK, false);
        status.setLineSpacing(0, 1.15f);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Orion.AMBER));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x33FFFFFF));
        cancelBtn = Orion.button(this, getString(R.string.btn_cancel), false, () -> { if (importer != null) importer.cancel(); });
        cancelBtn.setVisibility(View.GONE);
        play = Orion.button(this, getString(R.string.btn_play), true, this::startGame);
        helpView = Orion.text(this, "", 11, Orion.INK_SOFT, false);
        helpView.setLineSpacing(0, 1.15f);
        helpView.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout gfx = Orion.group(this, getString(R.string.o_group_graphics));
        presetBtn = settingRow(gfx, () -> {
            SharedPreferences p = gp();
            String cur = p.getString(PREF_PRESET, defaultPreset());
            String next = "low".equals(cur) ? "balanced" : "balanced".equals(cur) ? "high" : "low";
            p.edit().putString(PREF_PRESET, next).apply();
            updateSettingButtons();
        });
        resBtn = settingRow(gfx, () -> {
            SharedPreferences p = gp();
            String cur = p.getString(PREF_RES, defaultRes());
            String next = "720".equals(cur) ? "900" : "900".equals(cur) ? "1080" : "1080".equals(cur) ? "native" : "native".equals(cur) ? "540" : "720";
            p.edit().putString(PREF_RES, next).apply();
            updateSettingButtons();
        });
        fpsBtn = settingRow(gfx, () -> {
            SharedPreferences p = gp();
            int cur = p.getInt(PREF_FPS, defaultFps());
            boolean three = "re3".equals(selected(this));
            int next = three && cur == 30 ? 40 : cur == 40 ? 45 : cur == 45 ? 48 : cur == 48 ? 60 : cur == 30 ? 60 : cur == 60 ? 90 : cur == 90 ? 120 : cur == 120 ? 0 : 30;
            // the launcher's choice wins over what was set from the in-game menu last time
            p.edit().putInt(PREF_FPS, next).remove(Re2Activity.PREF_LIVE_FPS).apply();
            updateSettingButtons();
        });
        LinearLayout fgGroup = Orion.group(this, getString(R.string.fg_title));
        engineBtn = settingRow(fgGroup, () -> {
            SharedPreferences p = gp();
            boolean lsfg = "lsfg".equals(FrameGen.engine(p));
            p.edit().putString(FrameGen.PREF_ENGINE, lsfg ? "winfg" : "lsfg").apply();
            updateSettingButtons();
        });
        fgBtn = settingRow(fgGroup, () -> {
            SharedPreferences p = gp();
            int cur = p.getInt(PREF_FRAMEGEN, 0);
            p.edit().putInt(PREF_FRAMEGEN, cur < 2 ? 2 : cur < 4 ? cur + 1 : 0).apply();
            updateSettingButtons();
        });
        flowBtn = settingRow(fgGroup, () -> cycleInt(FrameGen.PREF_FLOW, 50, new int[] { 25, 50, 75, 100 }));
        lightBtn = settingRow(fgGroup, () -> {
            SharedPreferences p = gp();
            p.edit().putBoolean(FrameGen.PREF_PERF, !FrameGen.light(p)).apply();
            updateSettingButtons();
        });
        dllBtn = settingRow(fgGroup, () -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, PICK_LSFG);
        });
        removeDllBtn = settingRow(fgGroup, () -> { FrameGen.remove(this); updateSettingButtons(); });
        removeDllBtn.setText(R.string.fg_dll_remove);
        fgNote = Orion.text(this, "", 12, Orion.INK_SOFT, false);
        fgNote.setPadding(dp(14), dp(8), dp(14), dp(12));
        fgGroup.addView(fgNote);
        perfRow = Orion.row(this, getString(R.string.perf_mode), getString(R.string.perf_mode_sub),
                gp().getBoolean(PREF_PERF, !isLowRamDevice()) ? getString(R.string.o_on) : getString(R.string.o_off), null, () -> {
            SharedPreferences p = gp();
            boolean on = !p.getBoolean(PREF_PERF, !isLowRamDevice());
            p.edit().putBoolean(PREF_PERF, on).remove(Re2Activity.PREF_LIVE_FPS).apply();
            perfRow.set(getString(on ? R.string.o_on : R.string.o_off));
        });
        gfx.addView(perfRow.view);
        upscaleBtn = settingRow(gfx, () -> cycleInt(PREF_UPSCALE, -1, new int[] { -1, 0, 1, 2, 3, 4 }));
        cpuBtn = settingRow(gfx, () -> cycleInt(PREF_CPUS, 0, new int[] { 0, 4, 6, 8 }));
        TextView vramBtn = settingRow(gfx, () -> {});
        TextView tuBtn = settingRow(gfx, () -> {});
        TextView envBtn = settingRow(gfx, () -> {});
        Runnable extras = () -> {
            int v = gp().getInt(PREF_VRAM, 0);
            String t = gp().getString(PREF_TU, ""), e = gp().getString(PREF_ENV, "");
            vramBtn.setText("VRAM: " + (v == 0 ? "Otomatis" : v + " GB"));
            tuBtn.setText("Mode Turnip: " + (t.isEmpty() ? "Otomatis" : t));
            envBtn.setText("Variabel lingkungan: " + (e.isEmpty() ? "kosong" : "diisi"));
        };
        if ("re3".equals(selected(this))) {
            choiceRow(gfx, "Interlaced", "interlaced", new String[] { "", "1", "0" },
                    new String[] { "Otomatis", "Nyala", "Mati" });
            choiceRow(gfx, "Antrean frame", "frame_queue", new String[] { "", "1", "2", "3" },
                    new String[] { "Otomatis", "1", "2", "3" });
            choiceRow(gfx, "Thread shader", "shader_threads", new String[] { "", "2", "4" },
                    new String[] { "Otomatis", "2", "4" });
        }
        choiceRow(gfx, "Gaya tombol sentuh", "pad_skin", new String[] { "", "icons", "classic" },
                new String[] { "re3".equals(selected(this)) ? "Bawaan (ikon)" : "Bawaan (huruf)", "Ikon", "Huruf Xbox" });
        choiceRow(gfx, "Transparansi tombol sentuh", "pad_opacity", new String[] { "", "75", "50", "30", "15" },
                new String[] { "100 %", "75 %", "50 %", "30 %", "15 %" });
        choiceRow(gfx, "Ukuran tombol sentuh", "pad_size", new String[] { "", "80", "90", "115", "130" },
                new String[] { "100 %", "80 %", "90 %", "115 %", "130 %" });
        vramBtn.setOnClickListener(x -> {
            int v = gp().getInt(PREF_VRAM, 0);
            gp().edit().putInt(PREF_VRAM, v == 0 ? 2 : v == 2 ? 3 : v == 3 ? 4 : v == 4 ? 6 : v == 6 ? 8 : v == 8 ? 12 : v == 12 ? 16 : 0).apply();
            extras.run();
        });
        tuBtn.setOnClickListener(x -> {
            String t = gp().getString(PREF_TU, "");
            gp().edit().putString(PREF_TU, t.isEmpty() ? "sysmem" : "sysmem".equals(t) ? "gmem" : "").apply();
            extras.run();
        });
        envBtn.setOnClickListener(x -> {
            android.widget.EditText in = new android.widget.EditText(this);
            in.setMinLines(4);
            in.setHint("NAMA=NILAI (satu per baris)");
            in.setText(gp().getString(PREF_ENV, ""));
            new android.app.AlertDialog.Builder(this).setTitle("Variabel lingkungan").setView(in)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        gp().edit().putString(PREF_ENV, in.getText().toString().trim()).apply();
                        extras.run();
                    })
                    .setNegativeButton(android.R.string.cancel, null).show();
        });
        extras.run();
        choiceRow(gfx, "Preset CPU (gaya FEXCore)", PREF_CPU_PRESET,
                new String[] { "", "stability", "compatibility", "intermediate", "performance" },
                new String[] { "Otomatis", "Stability", "Compatibility", "Intermediate", "Performance" });
        choiceRow(gfx, "Versi Vulkan", PREF_VK_VER,
                new String[] { "", "1.1", "1.2", "1.3" }, new String[] { "Otomatis", "1.1", "1.2", "1.3" });
        if (GameLibrary.d3d12(selected(this)))
            choiceRow(gfx, "VKD3D feature level", PREF_FL,
                    new String[] { "", "11_0", "11_1", "12_0", "12_1" },
                    new String[] { "Otomatis", "11.0", "11.1", "12.0", "12.1" });
        String id = selected(this);
        LinearLayout own = Orion.group(this, null);
        own.addView(Orion.switchRow(this, getString(R.string.own_settings), getString(R.string.own_settings_desc),
                GamePrefs.own(this, id), on -> { GamePrefs.setOwn(this, id, on); recreate(); }).view);

        LinearLayout vk = Orion.group(this, getString(R.string.o_group_driver));
        drvBtn = settingRow(vk, this::cycleDriver);
        importDrvBtn = settingRow(vk, this::pickDriver);
        importDrvBtn.setText(R.string.btn_import_driver);
        for (String kind : RuntimePacks.KINDS) {
            TextView row = settingRow(vk, () -> pickPack(kind));
            row.setText(packLabel(kind));
            row.setOnLongClickListener(v -> {
                RuntimePacks.remove(GameSlots.user(this, selected(this)), kind);
                row.setText(packLabel(kind));
                return true;
            });
        }
        TextView dl = settingRow(vk, () -> DriverDownloader.show(this, drv -> {
            gp().edit()
                    .putString(VulkanDriverManager.PREF_DRIVER_MODE, "custom:" + drv.id).apply();
            updateSettingButtons();
        }));
        dl.setText(R.string.downloads_driver);
        settingRow(vk, () -> RuntimeDownloader.show(this)).setText("Unduh vkd3d-proton (RE4/RE8)");
        removeDrvBtn = settingRow(vk, () -> {
            SharedPreferences p = gp();
            VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
            if (cd != null) {
                VulkanDriverManager.remove(this, cd.id);
                p.edit().putString(VulkanDriverManager.PREF_DRIVER_MODE, "auto").apply();
                updateSettingButtons();
                status.setText(R.string.drv_removed);
            }
        });
        removeDrvBtn.setText(R.string.btn_remove_driver);

        LinearLayout ctl = Orion.group(this, getString(R.string.o_group_controls));
        touchBtn = settingRow(ctl, () -> {
            SharedPreferences p = gp();
            String cur = p.getString(PREF_TOUCH, "auto");
            String next = "auto".equals(cur) ? "on" : "on".equals(cur) ? "off" : "auto";
            p.edit().putString(PREF_TOUCH, next).apply();
            updateSettingButtons();
        });
        TextView editPad = settingRow(ctl, () -> HudEditorActivity.open(this));
        editPad.setText(R.string.pad_edit);
        choiceRow(ctl, "Sensitivitas analog R", "look_sens", new String[] { "", "125", "150", "200", "250", "300", "50", "75" },
                new String[] { "100 %", "125 %", "150 %", "200 %", "250 %", "300 %", "50 %", "75 %" });
        gyroBtn = settingRow(ctl, () -> {
            SharedPreferences p = gp();
            p.edit().putBoolean(PREF_GYRO, !p.getBoolean(PREF_GYRO, false)).apply();
            updateSettingButtons();
        });
        sensBtn = settingRow(ctl, () -> cycleInt(PREF_GYRO_SENS, 5, new int[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 }));
        updateSettingButtons();

        LinearLayout tools = Orion.group(this, getString(R.string.o_group_tools));
        if (BuildConfig.LAZY_JIT) {
            clearJitBtn = settingRow(tools, () -> {
                File u = userDir(this);
                deleteRecursive(jitCacheDir(this));
                deleteRecursive(new File(u, "dxvk_cache"));
                deleteRecursive(new File(u, "mesa_cache"));
                deleteRecursive(new File(getCacheDir(), "mesa_cache"));
                new File(u, "app_process64.dxvk-cache").delete();
                new File(u, "vk_pipeline.cache").delete();
                updateJitCacheButton();
                status.setText(R.string.status_jit_cache_cleared);
            });
            updateJitCacheButton();
        }
        TextView modsBtn = settingRow(tools, () -> startActivity(new Intent(this, ModsActivity.class).putExtra("game", selected(this))));
        modsBtn.setText(R.string.btn_mods);
        copyLogBtn = settingRow(tools, this::copyRuntimeLog);
        copyLogBtn.setText(R.string.btn_copy_log);
        exportLogBtn = settingRow(tools, this::exportRuntimeLog);
        exportLogBtn.setText(R.string.btn_export_log);

        LinearLayout saveGroup = Orion.group(this, getString(R.string.hub_cat_save));
        saveGroup.addView(Orion.row(this, getString(R.string.hub_import_save), getString(R.string.hub_import_save_desc),
                null, null, () -> SaveData.pick(this)).view);
        saveGroup.addView(Orion.row(this, getString(R.string.menu_export_save), getString(R.string.save_export_desc),
                null, null, this::pickSaveExport).view);
        saveGroup.addView(Orion.row(this, getString(R.string.hub_save_folder), saveDir(this).getAbsolutePath(),
                null, null, null).view);
        tools.addView(Orion.row(this, getString(R.string.set_update), "Build " + BuildConfig.VERSION_CODE, null, null,
                () -> Updater.check(this, true, status::setText)).view);
        tools.addView(Orion.row(this, "Channel Telegram", "t.me/OsirisNative", null, null,
                () -> Updater.openTelegram(this)).view);
        LinearLayout about = Orion.group(this, getString(R.string.hub_cat_info));
        about.addView(Orion.text(this, getString((!BuildConfig.LAZY_JIT || Re2Activity.hasBundledAot(this))
                ? R.string.subtitle_aot : R.string.subtitle_lazy, BuildConfig.VERSION_NAME), 13, Orion.INK, false));
        about.addView(helpView);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(12), dp(20), dp(24));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(android.view.Gravity.CENTER_VERTICAL);
        top.addView(Orion.round(this, "‹", 40, this::finish));
        String number = selected(this).substring(2);
        boolean tall = getResources().getConfiguration().screenWidthDp < 600;
        TextView heading = Orion.text(this, "Resident Evil " + number, tall ? 18 : 24, Orion.INK, true);
        heading.setSingleLine(true);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, -2, 1f);
        hp.leftMargin = dp(14);
        hp.rightMargin = dp(10);
        top.addView(heading, hp);
        top.addView(play, new LinearLayout.LayoutParams(dp(tall ? 110 : 150), -2));
        page.addView(top);

        LinearLayout card = Orion.group(this, null);
        card.setPadding(dp(14), dp(10), dp(14), dp(10));
        card.addView(status);
        card.addView(bar, new LinearLayout.LayoutParams(-1, dp(10)));
        card.addView(cancelBtn);
        page.addView(card, Orion.stack(this, 12));

        LinearLayout quick = Orion.group(this, "Setingan cepat");
        TextView hint = Orion.text(this, "re8".equals(id)
                ? "Rekomendasi RE8: 720p (540p untuk RAM kecil), 30 FPS, CPU Intermediate, mode performa mati. Jika crash, ubah Preset CPU ke Compatibility."
                : "re4".equals(id)
                ? "Rekomendasi RE4: 720p, Seimbang, CPU Intermediate, mode performa mati. Jika crash, ubah Preset CPU ke Compatibility."
                : "Rekomendasi: 720p, mode performa mati, grafik dan FPS disesuaikan dengan game dan RAM.",
                12, Orion.INK_SOFT, false);
        hint.setPadding(dp(14), dp(4), dp(14), dp(4));
        quick.addView(hint);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.setMargins(dp(8), dp(6), dp(8), dp(4));
        quick.addView(Orion.button(this, "★ Pakai rekomendasi", true, () -> applySettings(true)), bp);
        quick.addView(Orion.button(this, "↺ Kembali ke default", false, () -> applySettings(false)), bp);

        LinearLayout[][] panels = { { quick, own, gfx }, { fgGroup }, { vk }, { ctl }, { saveGroup }, { tools }, { about } };
        String[] names = { getString(R.string.o_group_graphics), getString(R.string.fg_title),
                getString(R.string.o_group_driver), getString(R.string.o_group_controls),
                getString(R.string.hub_cat_save), getString(R.string.o_group_tools), getString(R.string.hub_cat_info) };
        boolean wide = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout tabs = new LinearLayout(this);
        if (wide) tabs.setOrientation(LinearLayout.VERTICAL);
        categories = new TextView[panels.length];
        for (int i = 0; i < panels.length; i++) {
            final int at = i;
            categories[i] = Orion.text(this, names[i], 13, Orion.INK, true);
            categories[i].setFocusable(true);
            categories[i].setPadding(dp(14), dp(9), dp(14), dp(9));
            categories[i].setOnClickListener(v -> {
                category = at;
                for (int k = 0; k < panels.length; k++) {
                    for (View panel : panels[k]) panel.setVisibility(k == at ? View.VISIBLE : View.GONE);
                    categories[k].setSelected(k == at);
                    Orion.press(categories[k], k == at ? Orion.AMBER : Orion.CARD, k == at ? 0 : Orion.HAIRLINE, 18);
                    categories[k].setTextColor(k == at ? Orion.ON_AMBER : Orion.INK);
                }
                for (View panel : panels[at]) {
                    panel.setAlpha(0f);
                    panel.setTranslationY(dp(16));
                    panel.setScaleX(0.96f);
                    panel.setScaleY(0.96f);
                    panel.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(360)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f)).start();
                }
            });
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(wide ? -1 : -2, -2);
            if (wide) tp.bottomMargin = dp(8); else tp.rightMargin = dp(8);
            tabs.addView(categories[i], tp);
        }
        ScrollView side = null;
        if (wide) {
            side = new ScrollView(this);
            side.setVerticalScrollBarEnabled(false);
            side.setPadding(dp(12), dp(12), dp(10), dp(12));
            side.setBackground(Orion.glass(this, 0));
            side.addView(tabs);
        } else {
            android.widget.HorizontalScrollView tabScroll = new android.widget.HorizontalScrollView(this);
            tabScroll.setHorizontalScrollBarEnabled(false);
            tabScroll.addView(tabs);
            page.addView(tabScroll, Orion.stack(this, 12));
        }
        for (LinearLayout[] group : panels)
            for (LinearLayout panel : group) page.addView(panel, Orion.stack(this, 12));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(page);
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackground(Orion.aurora(this));
        if (side == null) root.addView(scroll, new android.widget.FrameLayout.LayoutParams(-1, -1));
        else {
            LinearLayout split = new LinearLayout(this);
            split.addView(side, new LinearLayout.LayoutParams(dp(180), -1));
            split.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new android.widget.FrameLayout.LayoutParams(-1, -1));
        }
        root.addView(new SnowView(this), new android.widget.FrameLayout.LayoutParams(-1, -1));
        categories[Math.max(0, Math.min(category, panels.length - 1))].callOnClick();
        namesFollowGame(status);
        namesFollowGame(helpView);
        setContentView(root);
        refresh();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 1);
        Updater.check(this, false, status::setText);
        if (getIntent().getBooleanExtra("autostart", false) && GameImporter.installed(gameDir(this))) {
            startGame();
            if (starting) finishAfterStart = true;   // finishes once the game has been started
            else finish();   // leaving the game returns to the library
        }
        getIntent().removeExtra("autostart");   // a later recreate() must not start the game again
        GamepadFocus.attach(this);
    }

    /** The shared texts are written for RE2; reword them for RE3 and RE7. */
    private void namesFollowGame(TextView v) {
        if (selected(this).equals("re2")) return;
        v.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                String old = s.toString(), now = gameNames(old, selected(Launcher.this));
                if (!now.equals(old)) v.setText(now);
            }
            @Override public void afterTextChanged(android.text.Editable e) { }
        });
        v.setText(gameNames(v.getText().toString(), selected(this)));
    }

    private static String gameNames(String s, String game) {
        String n = game.substring(2);
        return s.replace("re2.exe", game + ".exe").replaceAll("Evil 2(?!&)", "Evil " + n).replace("RE:2", "RE:" + n);
    }

    @Override protected void onResume() {
        super.onResume();
        updateJitCacheButton();
        updateSettingButtons();
        if (play != null && importer == null) refresh();
    }

    private void refresh() {
        File target = bestImportDir(this);
        String targetKind = getString(isSdCard(this, target) ? R.string.status_source_sdcard : R.string.status_source_internal);
        File obb = getObbDir();
        helpView.setText(getString(R.string.help_text,
                targetKind,
                GameImporter.freeBytes(target) / 1e9,
                target.getAbsolutePath(),
                obb != null ? obb.getAbsolutePath() : "Android/obb/com.recomp.native",
                saveDir(this).getAbsolutePath(),
                userDir(this).getAbsolutePath()));

        File found = gameDir(this);
        boolean ok = GameImporter.installed(found);
        List<File> packSearch = new ArrayList<>(allObbDirs(this));
        packSearch.add(GameImporter.HUB_FALLBACK);
        File pack = ok ? null : GameImporter.findPack(packSearch);
        if (pack != null && importer == null) { unpack(pack, pack::delete); return; }
        play.setEnabled(ok);
        if (ok) {
            String src;
            if (isSdCard(this, found)) src = getString(R.string.status_source_sdcard);
            else if (obb != null && found.getAbsolutePath().startsWith(obb.getAbsolutePath())) src = getString(R.string.status_source_hub);
            else src = getString(R.string.status_source_internal);
            status.setText(getString(R.string.status_data_found, src, found.getAbsolutePath()));
        } else {
            status.setText(R.string.status_no_data);
        }
    }

    private void setBusy(boolean busy) {
        play.setEnabled(!busy && GameImporter.installed(gameDir(this)));
        cancelBtn.setVisibility(busy ? View.VISIBLE : View.GONE);
        bar.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void unpack(File pack, Runnable afterwards) {
        setBusy(true);
        File dest = bestImportDir(this);
        importer = new GameImporter(this, dest, (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate));
        }));
        final GameImporter imp = importer;
        final android.os.ParcelFileDescriptor pfd = packFd;
        new Thread(() -> {
            GameImporter.Result r;
            if (pfd != null) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel(), afterwards);
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, String.valueOf(e.getMessage())));
                }
            } else {
                r = imp.extractPack(pack, afterwards);
            }
            final GameImporter.Result res = r.ok ? reapplyMods(r) : r;
            ui.post(() -> {
                importer = null;
                if (packFd != null) { try { packFd.close(); } catch (Exception ignored) { } packFd = null; }
                setBusy(false);
                refresh();
                boolean ok = GameImporter.installed(gameDir(this));
                play.setEnabled(ok);
                status.setText(ok ? getString(R.string.status_ready_to_play, res.message) : res.message);
            });
        }, "unpack").start();
    }

    /** New game files lose the mods' PAK changes; put the enabled mods back. Not for the main thread. */
    private GameImporter.Result reapplyMods(GameImporter.Result imported) {
        try {
            new ModManager(userDir(this), gameDir(this)).apply();
            return imported;
        } catch (Exception e) {
            return new GameImporter.Result(true,
                    imported.message + "\n" + getString(R.string.imp_mods_failed, String.valueOf(e.getMessage())));
        }
    }

    private void startGame() {
        SharedPreferences p = gp();
        launchGame(p);
    }

    private void launchGame(SharedPreferences p) {
        if (starting) return;
        Intent i = new Intent(this, activityFor(selected(this)));
        i.putExtra("game_dir", gameDir(this).getAbsolutePath());
        i.putExtra("user_dir", userDir(this).getAbsolutePath());
        i.putExtra("save_dir", saveDir(this).getAbsolutePath());
        i.putExtra("res_mode", p.getString(PREF_RES, defaultRes()));
        i.putExtra("gfx_preset", p.getString(PREF_PRESET, defaultPreset()));
        i.putExtra("fps_cap", p.getInt(PREF_FPS, defaultFps()));
        i.putExtra(PREF_PERF, p.getBoolean(PREF_PERF, !isLowRamDevice()));
        i.putExtra(PadView.LAYOUT_CLASSIC, PadView.loadLayout(p, PadView.LAYOUT_CLASSIC));
        i.putExtra(PadView.LAYOUT_ICONS, PadView.loadLayout(p, PadView.LAYOUT_ICONS));
        i.putExtra("hud_pictures", Gamepads.pictureHud(this, p, selected(this)));
        i.putExtra("look_sens", perGame(p, "look_sens", selected(this)));
        i.putExtra("touch_mode", p.getString(PREF_TOUCH, "auto"));
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            i.putExtra("vk_driver", "custom");
            i.putExtra("vk_dir", cd.dirPath);
            i.putExtra("vk_lib", cd.libName);
            i.putExtra("vk_name", cd.name);
        } else {
            i.putExtra("vk_driver", p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"));
        }
        int[] old = restartIfChanged(i, p);
        Look.prefs(this).edit().putLong("played_" + selected(this), System.currentTimeMillis()).apply();
        startWhenGone(i, old, 0);
    }

    /**
     * killProcess only asks: starting the game while the old process still holds the surface and the driver can
     * leave a frozen black screen. Waits for it to be gone, at most 3 seconds.
     */
    private boolean starting, finishAfterStart;

    private void startWhenGone(Intent i, int[] pids, int waited) {
        android.os.Handler later = new android.os.Handler(android.os.Looper.getMainLooper());
        for (int pid : pids) {
            if (waited < 3000 && new File("/proc/" + pid).exists()) {
                starting = true;
                later.postDelayed(() -> startWhenGone(i, pids, waited + 100), 100);
                return;
            }
        }
        Runnable go = () -> {
            starting = false;
            startActivity(i);
            if (finishAfterStart) finish();
        };
        // the system needs a moment to take note of the death before it can start the process again
        if (pids.length > 0) {
            starting = true;
            later.postDelayed(go, 300);
        } else {
            go.run();
        }
    }

    /** Shader caches built by one Vulkan driver can hang another one. The JIT code cache is not touched. */
    private void clearDriverCaches() {
        File u = userDir(this);
        deleteTree(new File(u, "vk_pipeline.cache"));
        deleteTree(new File(u, "mesa_cache"));
        deleteTree(new File(getCacheDir(), "mesa_cache"));
        deleteTree(new File(u, "vkd3d-proton.cache"));
        deleteTree(new File(u, "vkd3d-proton.cache.write"));
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    /**
     * A game left running in the background keeps the settings and Vulkan driver it started with. Play resumes it
     * while nothing changed; otherwise its process and task are dropped so it starts again with the new settings.
     * Returns the processes that were told to die.
     */
    private int[] restartIfChanged(Intent i, SharedPreferences p) {
        String game = selected(this);
        String now = p.getString(PREF_RES, defaultRes()) + "|" + p.getString(PREF_PRESET, defaultPreset())
                + "|" + p.getInt(PREF_FPS, defaultFps()) + "|" + p.getBoolean(PREF_PERF, !isLowRamDevice())
                + "|" + p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto")
                + "|" + p.getInt(PREF_UPSCALE, -1) + "|" + p.getInt(PREF_CPUS, 0)
                + "|" + FrameGen.multiplier(p) + "|" + FrameGen.lsfg(this, p)
                + "|" + p.getInt(PREF_VRAM, 0) + "|" + p.getString(PREF_TU, "") + "|" + p.getString(PREF_ENV, "") + "|" + perGame(p, PREF_CPU_PRESET, game)
                + "|" + perGame(p, PREF_VK_VER, game) + "|" + perGame(p, PREF_FL, game) + "|" + perGame(p, "interlaced", game)
                + "|" + perGame(p, "frame_queue", game) + "|" + perGame(p, "shader_threads", game)
                + "|" + perGame(p, "pad_skin", game) + "|" + ModManager.stamp(userDir(this));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String driver = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        String lastDriver = Look.prefs(this).getString("driver_" + game, null);
        boolean newDriver = lastDriver != null && !lastDriver.equals(driver);
        if (!newDriver && now.equals(Look.prefs(this).getString("launched_" + game, ""))) {
            Look.prefs(this).edit().putString("driver_" + game, driver).apply();
            return new int[0];
        }
        String process = getPackageName() + (game.equals("re8") ? ":game8" : game.equals("re4") ? ":game4" : game.equals("re7") ? ":game7"
                : game.equals("re3") ? ":game3" : ":game");
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        java.util.List<android.app.ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
        List<Integer> killed = new ArrayList<>();
        if (running != null) {
            for (android.app.ActivityManager.RunningAppProcessInfo r : running) {
                if (process.equals(r.processName)) {
                    android.os.Process.killProcess(r.pid);
                    killed.add(r.pid);
                }
            }
        }
        if (newDriver) clearDriverCaches();
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        Look.prefs(this).edit().putString("launched_" + game, now).putString("driver_" + game, driver).apply();
        int[] pids = new int[killed.size()];
        for (int k = 0; k < pids.length; k++) pids[k] = killed.get(k);
        return pids;
    }

    private String packLabel(String kind) {
        int n = RuntimePacks.count(GameSlots.user(this, selected(this)), kind);
        return "Import " + kind + " (.zip/.tar.gz/.tar.zst) - " + (n == 0 ? "bawaan" : n + " file tersimpan, " + (kind.equals("vkd3d") ? "dipakai RE4/RE8" : "belum dipakai engine") + "; tahan untuk hapus");
    }

    private void pickPack(String kind) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, PICK_PACK + RuntimePacks.KINDS.indexOf(kind));
    }

    private void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, PICK_DRIVER);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == SaveData.PICK) {
            if (res == RESULT_OK && data != null) SaveData.importFrom(this, data, selected(this), status::setText);
            return;
        }
        if (req == EXPORT_SAVE) {
            if (res == RESULT_OK && data != null && data.getData() != null)
                SaveData.exportTo(this, data.getData(), selected(this), status::setText);
            return;
        }
        if (req == PICK_LSFG) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            Uri dll = data.getData();
            new Thread(() -> {
                String msg;
                try {
                    FrameGen.importDll(this, dll);
                    msg = getString(R.string.fg_dll_ready);
                } catch (Exception e) {
                    msg = String.valueOf(e.getMessage());
                }
                String m = msg;
                ui.post(() -> {
                    status.setText(m);
                    updateSettingButtons();
                });
            }, "lsfg-import").start();
            return;
        }
        if (req == EXPORT_LOG && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    byte[] payload = buildExportLog().getBytes(StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new java.io.IOException("openOutputStream returned null");
                        os.write(payload);
                        os.flush();
                    }
                    int kb = Math.max(1, (payload.length + 1023) / 1024);
                    ui.post(() -> status.setText(getString(R.string.status_log_exported, kb)));
                } catch (Exception e) {
                    ui.post(() -> status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()))));
                }
            }, "log-export").start();
            return;
        }
        int k = req - PICK_PACK;
        if (k >= 0 && k < RuntimePacks.KINDS.size()) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            Uri uri = data.getData();
            String kind = RuntimePacks.KINDS.get(k);
            java.io.File user = GameSlots.user(this, selected(this));
            new Thread(() -> {
                String msg;
                try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                    msg = kind + ": " + RuntimePacks.install(in, user, kind) + " file tersimpan";
                } catch (Exception e) {
                    msg = "Gagal import: " + e.getMessage();
                }
                String m = msg;
                runOnUiThread(() -> {
                    android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show();
                    recreate();
                });
            }).start();
            return;
        }
        if (req == PICK_DRIVER && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    VulkanDriverManager.CustomDriver drv = VulkanDriverManager.importUri(this, uri);
                    gp().edit()
                            .putString(VulkanDriverManager.PREF_DRIVER_MODE, "custom:" + drv.id).apply();
                    ui.post(() -> {
                        updateSettingButtons();
                        status.setText(getString(R.string.drv_imported, drv.name));
                    });
                } catch (Exception e) {
                    ui.post(() -> status.setText(getString(R.string.drv_import_failed, String.valueOf(e.getMessage()))));
                }
            }, "drv-import").start();
            return;
        }
    }
}
