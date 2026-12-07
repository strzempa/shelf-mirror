package dev.shelf.airplay;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.ImageView;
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
        setContentView(root);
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
    }
}
