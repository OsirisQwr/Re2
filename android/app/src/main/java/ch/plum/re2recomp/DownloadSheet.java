package ch.plum.re2recomp;

import android.app.Activity;
import android.app.Dialog;
import android.view.*;
import android.widget.*;

/** A floating glass notice with a liquid-fill bar for one download. */
final class DownloadSheet {
    private final Activity a;
    private final Dialog d;
    private final LiquidFill fill;
    private final TextView status, close;

    DownloadSheet(Activity a, String name) {
        this.a = a;
        d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Orion.dp(a, 20);
        box.setPadding(pad, pad, pad, pad);
        box.setBackground(new LiquidGlass(a, 28));
        box.addView(Orion.text(a, name, 15, Orion.INK, true));
        fill = new LiquidFill(a);
        fill.setMax(100);
        box.addView(fill, Orion.stack(a, 14));
        status = Orion.text(a, "Mengunduh...", 13, Orion.INK_SOFT, false);
        box.addView(status, Orion.stack(a, 10));
        close = Orion.button(a, "Sembunyikan", false, d::dismiss);
        box.addView(close, Orion.stack(a, 14));
        d.setContentView(box);
        d.setCanceledOnTouchOutside(false);
        d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        d.show();
    }

    /** Safe to call from the download thread. */
    void progress(int percent) { a.runOnUiThread(() -> fill.setProgress(percent)); }

    void status(String s) { a.runOnUiThread(() -> status.setText(s)); }

    void done(String message) {
        a.runOnUiThread(() -> {
            if (a.isFinishing() || a.isDestroyed()) return;
            status.setText(message);
            close.setText("Tutup");
            // if it was hidden, the result still has to be seen
            if (!d.isShowing()) Toast.makeText(a, message, Toast.LENGTH_LONG).show();
        });
    }
}
