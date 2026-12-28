package ch.plum.re2recomp;

import android.content.Context;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The panel of the touch control editor over a running game: pick a control, resize it, keep or drop the changes. */
final class PadEditBar extends LinearLayout {
    interface Actions {
        void toggleLook();
        void done(boolean save);
    }

    private final PadView pad;
    private final Actions actions;
    private final TextView name, size, picture;
    private boolean low;

    PadEditBar(Context c, PadView pad, Actions actions) {
        super(c);
        this.pad = pad;
        this.actions = actions;
        setOrientation(VERTICAL);
        setBackground(Orion.pill(0xE6101216, Orion.HAIRLINE, 20, c));
        int p = Orion.dp(c, 6);
        setPadding(p, p, p, p);
        setClickable(true);   // taps between the buttons must not reach the controls below

        LinearLayout first = row(c);
        first.addView(button(c, "‹", () -> pad.selectStep(-1)));
        name = label(c, 110);
        first.addView(name);
        first.addView(button(c, "›", () -> pad.selectStep(1)));
        first.addView(button(c, "−", () -> pad.resize(-HudLayout.STEP)));
        size = label(c, 52);
        first.addView(size);
        first.addView(button(c, "+", () -> pad.resize(HudLayout.STEP)));

        LinearLayout second = row(c);
        picture = button(c, c.getString(R.string.pe_picture), pad::nextPicture);
        second.addView(picture);
        second.addView(button(c, c.getString(R.string.pe_look), actions::toggleLook));
        second.addView(button(c, c.getString(R.string.pe_reset), pad::resetSelected));
        second.addView(button(c, c.getString(R.string.pe_reset_all), pad::resetAll));

        LinearLayout third = row(c);
        third.addView(button(c, "⇅", this::flip));
        third.addView(button(c, c.getString(R.string.pe_cancel), () -> actions.done(false)));
        third.addView(button(c, c.getString(R.string.pe_save), () -> actions.done(true)));

        pad.onSelectionChanged(this::refresh);
    }

    /** As the Cancel button. */
    void cancel() { actions.done(false); }

    private void refresh() {
        int stick = pad.selectedStick();
        name.setText(stick == 0 ? getContext().getString(R.string.hud_stick_left)
                : stick == 1 ? getContext().getString(R.string.hud_stick_right) : pad.selectionLabel());
        size.setText(pad.sizePercent() + "%");
        picture.setEnabled(pad.selectionHasIcon());
        picture.setAlpha(pad.selectionHasIcon() ? 1f : 0.4f);
    }

    /** To the other edge, for a control that lies under the panel. */
    private void flip() {
        low = !low;
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) getLayoutParams();
        p.gravity = (low ? Gravity.BOTTOM : Gravity.TOP) | Gravity.CENTER_HORIZONTAL;
        setLayoutParams(p);
    }

    private LinearLayout row(Context c) {
        LinearLayout r = new LinearLayout(c);
        r.setGravity(Gravity.CENTER);
        addView(r);
        return r;
    }

    private TextView label(Context c, int widthDp) {
        TextView t = Orion.text(c, "", 14, Orion.INK, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setLayoutParams(new LayoutParams(Orion.dp(c, widthDp), LayoutParams.WRAP_CONTENT));
        return t;
    }

    private TextView button(Context c, CharSequence text, Runnable action) {
        TextView b = Orion.button(c, text, false, action);
        b.setPadding(Orion.dp(c, 12), Orion.dp(c, 8), Orion.dp(c, 12), Orion.dp(c, 8));
        LayoutParams p = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        p.setMargins(Orion.dp(c, 3), Orion.dp(c, 3), Orion.dp(c, 3), Orion.dp(c, 3));
        b.setLayoutParams(p);
        return b;
    }
}
