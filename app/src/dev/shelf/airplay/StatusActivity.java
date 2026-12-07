package dev.shelf.airplay;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The tile on the home screen: shows the receiver's name and what it is doing. */
public class StatusActivity extends Activity {
    private static StatusActivity current;
    private TextView title, state;

    static void refreshIfOpen() {
        StatusActivity a = current;
        if (a != null) a.refresh();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        AirPlayService.start(this);
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFF0B0B0F);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        root.addView(icon, new LinearLayout.LayoutParams((int) (120 * dp), (int) (120 * dp)));

        title = text(34, Color.WHITE, Typeface.BOLD);
        title.setPadding(0, (int) (24 * dp), 0, (int) (6 * dp));
        root.addView(title);
        state = text(18, 0xFF30D158, Typeface.NORMAL);
        root.addView(state);
        TextView how = text(15, 0x99FFFFFF, Typeface.NORMAL);
        how.setPadding(0, (int) (36 * dp), 0, 0);
        how.setText(R.string.how_to);
        root.addView(how);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.setPadding(0, (int) (40 * dp), 0, 0);
        pinButton = button(buttons, "", v -> {
            AirPlayService.setPinEnabled(this, !AirPlayService.pinEnabled(this));
            refresh();
        });
        button(buttons, getString(R.string.forget_devices), v -> {
            AirPlayService.forgetDevices(this);
            Toast.makeText(this, R.string.devices_forgotten, Toast.LENGTH_SHORT).show();
        });
        button(buttons, getString(R.string.check_updates), v -> checkUpdates(true));
        root.addView(buttons);
        setContentView(root);
        pinButton.requestFocus();
        checkUpdates(false);
    }

    private Button pinButton;

    private Button button(LinearLayout parent, String label, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF2C2C2E));
        b.setOnFocusChangeListener((v, focused) -> {
            b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(focused ? 0xFFFFFFFF : 0xFF2C2C2E));
            b.setTextColor(focused ? Color.BLACK : Color.WHITE);
            b.animate().scaleX(focused ? 1.08f : 1f).scaleY(focused ? 1.08f : 1f).setDuration(120).start();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(12, 0, 12, 0);
        parent.addView(b, lp);
        return b;
    }

    /** Offers a new release from GitHub; once a day when opened, or when asked. */
    private void checkUpdates(boolean asked) {
        final android.content.SharedPreferences up = getSharedPreferences("updates", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!asked && now - up.getLong("lastCheck", 0) < Updater.CHECK_EVERY_MS) return;
        up.edit().putLong("lastCheck", now).apply();
        Updater.check(this, "shelf-mirror", getPackageName(), getString(R.string.app_name), u -> {
            if (isFinishing()) return;
            if (u == null) {
                if (asked) Toast.makeText(this, R.string.up_to_date, Toast.LENGTH_SHORT).show();
            } else if (asked || !u.version.equals(up.getString("skip", ""))) {
                Updater.offer(this, u, () -> up.edit().putString("skip", u.version).apply());
            }
        });
    }

    private TextView text(int sp, int color, int style) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", style));
        t.setGravity(Gravity.CENTER);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        if (AirPlayService.mirroring) {
            startActivity(new Intent(this, MirrorActivity.class));
        }
        refresh();
    }

    @Override
    protected void onPause() {
        if (current == this) current = null;
        super.onPause();
    }

    void refresh() {
        title.setText(AirPlayService.name);
        state.setText(AirPlayService.status);
        pinButton.setText(AirPlayService.pinEnabled(this) ? R.string.pin_on : R.string.pin_off);
    }
}
