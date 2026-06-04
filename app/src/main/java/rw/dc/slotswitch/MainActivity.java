/*
 * SPDX-License-Identifier: MIT
 * Part of Slot Switch — https://github.com/spiral009/slot-switch
 */
package rw.dc.slotswitch;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Single-screen front end: show A/B slot state, switch the next-boot slot, and
 * (optionally) reboot. All HAL work runs off the main thread; the UI only ever
 * renders an immutable {@link SlotController.Status} snapshot.
 */
public final class MainActivity extends Activity {

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView statusLine;
    private LinearLayout slotsRow;
    private CheckBox rebootCheck;
    private Button actionBtn;
    private TextView footer;

    private SlotController.Status status;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusLine  = findViewById(R.id.status_line);
        slotsRow    = findViewById(R.id.slots_row);
        rebootCheck = findViewById(R.id.reboot_check);
        actionBtn   = findViewById(R.id.action_btn);
        footer      = findViewById(R.id.footer);

        actionBtn.setOnClickListener(v -> confirmSwitch());
        refresh();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    // ---- load & render ------------------------------------------------------

    private void refresh() {
        setBusy(true, getString(R.string.reading_slots));
        io.execute(() -> {
            try {
                if (!RootShell.isRootAvailable()) {
                    post(() -> showUnsupported(getString(R.string.err_no_root)));
                    return;
                }
                SlotController.Status s = SlotController.readStatus();
                post(() -> {
                    if (!s.valid()) {
                        showUnsupported(getString(R.string.err_not_ab));
                    } else {
                        status = s;
                        render(s);
                    }
                });
            } catch (Exception e) {
                post(() -> showUnsupported(getString(R.string.err_generic, message(e))));
            }
        });
    }

    private void render(SlotController.Status s) {
        setBusy(false, null);

        statusLine.setText(getString(R.string.status_line,
                SlotController.name(s.currentSlot),
                SlotController.name(s.activeSlot),
                s.backend.name()));

        slotsRow.removeAllViews();
        for (int i = 0; i < s.numSlots; i++) {
            slotsRow.addView(buildSlotCard(s, i),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        int target = (s.activeSlot == 0) ? 1 : 0;
        boolean targetBootable = target < s.bootable.length && s.bootable[target];
        actionBtn.setEnabled(!busy);
        actionBtn.setText(getString(R.string.switch_to, SlotController.name(target)));
        actionBtn.setTag(target);

        footer.setText(targetBootable
                ? getString(R.string.footer_takes_effect)
                : getString(R.string.footer_target_unbootable, SlotController.suffix(target)));
        footer.setVisibility(View.VISIBLE);
        rebootCheck.setVisibility(View.VISIBLE);
        actionBtn.setVisibility(View.VISIBLE);
    }

    private void showUnsupported(String why) {
        setBusy(false, null);
        status = null;
        statusLine.setText(why);
        slotsRow.removeAllViews();
        actionBtn.setVisibility(View.GONE);
        rebootCheck.setVisibility(View.GONE);
        footer.setVisibility(View.GONE);
    }

    // ---- switch flow --------------------------------------------------------

    private void confirmSwitch() {
        if (status == null || busy) return;
        final int target = (int) actionBtn.getTag();
        final boolean alsoReboot = rebootCheck.isChecked();

        String msg = alsoReboot
                ? getString(R.string.confirm_msg_reboot,
                        SlotController.name(target), SlotController.suffix(target))
                : getString(R.string.confirm_msg,
                        SlotController.name(target), SlotController.suffix(target));

        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.switch_to, SlotController.name(target)))
                .setMessage(msg)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(
                        alsoReboot ? R.string.switch_and_reboot : R.string.do_switch,
                        (d, w) -> doSwitch(target, alsoReboot))
                .show();
    }

    private void doSwitch(int target, boolean alsoReboot) {
        final SlotController.Backend backend = status.backend;
        setBusy(true, getString(R.string.switching));
        io.execute(() -> {
            try {
                SlotController.setActiveSlot(backend, target);
                SlotController.markCurrentSuccessful(backend);
                if (alsoReboot) {
                    post(() -> toast(getString(R.string.rebooting)));
                    SlotController.reboot();
                } else {
                    post(() -> {
                        toast(getString(R.string.switched_ok, SlotController.name(target)));
                        refresh();
                    });
                }
            } catch (Exception e) {
                post(() -> {
                    setBusy(false, null);
                    new AlertDialog.Builder(this)
                            .setTitle(R.string.switch_failed)
                            .setMessage(message(e))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    refresh();
                });
            }
        });
    }

    // ---- view construction --------------------------------------------------

    /** Build one slot "card": title, suffix, and bootable/successful/active chips. */
    private View buildSlotCard(SlotController.Status s, int slot) {
        boolean isCurrent = slot == s.currentSlot;
        boolean isActive = slot == s.activeSlot;
        boolean bootable = slot < s.bootable.length && s.bootable[slot];
        boolean success = slot < s.successful.length && s.successful[slot];

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        card.setPadding(pad, pad, pad, pad);
        int m = dp(6);
        ((LinearLayout.LayoutParams)
                orParams(card)).setMargins(m, m, m, m);
        card.setBackground(cardBackground(isActive));

        TextView title = new TextView(this);
        title.setText(SlotController.name(slot));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTextColor(textColor());
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        card.addView(title);

        TextView suffix = new TextView(this);
        suffix.setText(SlotController.suffix(slot));
        suffix.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        suffix.setTextColor(mutedColor());
        suffix.setPadding(0, 0, 0, dp(10));
        card.addView(suffix);

        if (isCurrent) card.addView(chip(getString(R.string.chip_running), ACCENT));
        if (isActive)  card.addView(chip(getString(R.string.chip_next_boot), ACCENT_2));
        card.addView(chip(getString(bootable ? R.string.chip_bootable : R.string.chip_unbootable),
                bootable ? OK : BAD));
        card.addView(chip(getString(success ? R.string.chip_successful : R.string.chip_not_successful),
                success ? OK : MUTED_CHIP));
        return card;
    }

    private TextView chip(String text, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextColor(Color.WHITE);
        int h = dp(5), w = dp(10);
        t.setPadding(w, h, w, h);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(20));
        t.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        t.setLayoutParams(lp);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private GradientDrawable cardBackground(boolean active) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(cardColor());
        g.setCornerRadius(dp(18));
        if (active) g.setStroke(dp(2), ACCENT_2);
        return g;
    }

    // ---- small helpers ------------------------------------------------------

    private static final int ACCENT     = 0xFF3D5AFE; // indigo  — running
    private static final int ACCENT_2   = 0xFF00B0FF; // sky     — next boot
    private static final int OK         = 0xFF2E7D32; // green
    private static final int BAD        = 0xFFC62828; // red
    private static final int MUTED_CHIP = 0xFF607D8B; // blue-grey

    private void setBusy(boolean b, String label) {
        busy = b;
        if (label != null) statusLine.setText(label);
        if (actionBtn != null) actionBtn.setEnabled(!b && status != null);
    }

    private ViewGroup.LayoutParams orParams(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (!(lp instanceof LinearLayout.LayoutParams)) {
            lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            v.setLayoutParams(lp);
        }
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int textColor()  { return resolveAttr(android.R.attr.textColorPrimary, 0xFFFFFFFF); }
    private int mutedColor() { return resolveAttr(android.R.attr.textColorSecondary, 0xFFAAAAAA); }
    private int cardColor() {
        // A panel slightly lifted from the window background, for both themes.
        return resolveAttr(android.R.attr.colorBackgroundFloating, 0xFF1E1E1E);
    }

    private int resolveAttr(int attr, int fallback) {
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(attr, tv, true)) {
            if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return tv.data;
            }
            if (tv.resourceId != 0) {
                return getResources().getColor(tv.resourceId, getTheme());
            }
        }
        return fallback;
    }

    private void post(Runnable r) { ui.post(r); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private static String message(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }
}
