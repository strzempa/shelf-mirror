package dev.shelf.airplay;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shows the PIN a new device must type to connect. */
public class PinActivity extends Activity {
    private static PinActivity current;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView code;

    static void show(Context c, int pin) {
        c.startActivity(new Intent(c, PinActivity.class).putExtra("pin", pin)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    static boolean isOpen() {
        return current != null;
    }

    static void closeIfOpen() {
        PinActivity a = current;
        if (a != null) a.finish();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xF00B0B0F);
        TextView title = text(26, Color.WHITE, Typeface.NORMAL);
        title.setText(R.string.pin_title);
        root.addView(title);
        code = text(96, Color.WHITE, Typeface.BOLD);
        code.setLetterSpacing(0.3f);
        code.setPadding(0, (int) (24 * dp), 0, (int) (24 * dp));
        root.addView(code);
        TextView hint = text(16, 0x99FFFFFF, Typeface.NORMAL);
        hint.setText(R.string.pin_hint);
        root.addView(hint);
        setContentView(root);
        current = this;
        showPin(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.hasExtra("pin")) showPin(i);   // without one it is only brought to the front
    }

    private void showPin(Intent i) {
        code.setText(String.format("%04d", i.getIntExtra("pin", 0)));
        handler.removeCallbacksAndMessages(null);
        handler.postDelayed(this::finish, 90000);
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
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (current == this) current = null;
        super.onDestroy();
    }
}
