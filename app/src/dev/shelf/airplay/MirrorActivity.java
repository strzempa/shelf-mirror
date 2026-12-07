package dev.shelf.airplay;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

/** Full-screen picture of the iPhone/iPad/Mac screen. */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback {
    private static MirrorActivity current;
    private FrameLayout root;
    private SurfaceView surface;

    static void closeIfOpen() {
        MirrorActivity a = current;
        if (a != null) a.finish();
    }

    static boolean isOpen() {
        return current != null;
    }

    static void videoSizeChanged() {
        MirrorActivity a = current;
        if (a != null) a.layoutSurface();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> layoutSurface());
        setContentView(root);
        current = this;
        if (!AirPlayService.mirroring) finish();
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    /** Fit the video into the screen without stretching it (portrait phones get bars). */
    void layoutSurface() {
        int vw = AirPlayService.videoWidth, vh = AirPlayService.videoHeight;
        int W = root.getWidth(), H = root.getHeight();
        if (vw <= 0 || vh <= 0 || W <= 0 || H <= 0) return;
        float s = Math.min(W / (float) vw, H / (float) vh);
        int w = Math.round(vw * s), h = Math.round(vh * s);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        if (lp.width == w && lp.height == h) return;
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        AirPlayService.nativeSetSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        AirPlayService.nativeSetSurface(null);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }
}
