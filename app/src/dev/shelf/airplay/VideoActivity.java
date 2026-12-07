package dev.shelf.airplay;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

/**
 * Plays a video link handed over by the sender (the AirPlay button in YouTube, Safari and other
 * video apps), so the phone can be put away. The receiver core serves the HLS playlists on
 * localhost; Android's MediaPlayer plays them.
 */
public class VideoActivity extends Activity implements SurfaceHolder.Callback {
    static final String TAG = "AirPlayVideo";
    private static VideoActivity current;

    /** Read by the receiver core from its own threads. */
    private static volatile double duration, position, rate;
    private static volatile boolean finished;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView surface;
    private ProgressBar spinner;
    private MediaPlayer player;
    private boolean prepared, surfaceReady, wantPlaying = true, stoppedBySender;
    private int videoW, videoH;
    private String url;
    private float start;

    static void play(Context c, String url, float start) {
        duration = 0;
        position = start;
        rate = 0;
        finished = false;
        c.startActivity(new Intent(c, VideoActivity.class).putExtra("url", url).putExtra("start", start)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    static boolean isOpen() {
        return current != null;
    }

    static double[] state() {
        return new double[]{duration, position, rate, finished ? 1 : 0};
    }

    static void seek(int ms) {
        VideoActivity a = current;
        if (a != null && a.prepared) a.player.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
    }

    static void setPlaying(boolean on) {
        VideoActivity a = current;
        if (a != null) a.playing(on);
    }

    static void stopIfOpen() {
        VideoActivity a = current;
        if (a != null) {
            a.stoppedBySender = true;   // the core has already dropped the video: don't report its end
            a.finish();
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        spinner = new ProgressBar(this);
        root.addView(spinner, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> layoutSurface());
        setContentView(root);
        current = this;
        load(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.hasExtra("url")) load(i);   // without one it is only brought to the front
    }

    private void load(Intent i) {
        stoppedBySender = false;
        url = i.getStringExtra("url");
        start = i.getFloatExtra("start", 0);
        wantPlaying = true;
        release();
        if (surfaceReady) open();
    }

    private void open() {
        spinner.setVisibility(View.VISIBLE);
        player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
        player.setDisplay(surface.getHolder());
        player.setScreenOnWhilePlaying(true);
        player.setOnPreparedListener(mp -> {
            prepared = true;
            duration = mp.getDuration() > 0 ? mp.getDuration() / 1000.0 : 0;
            if (start > 1) mp.seekTo((long) (start * 1000), MediaPlayer.SEEK_CLOSEST);
            playing(wantPlaying);
            spinner.setVisibility(View.GONE);
            tick();
        });
        player.setOnVideoSizeChangedListener((mp, w, h) -> {
            videoW = w;
            videoH = h;
            layoutSurface();
        });
        player.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) spinner.setVisibility(View.VISIBLE);
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                    || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) spinner.setVisibility(View.GONE);
            return false;
        });
        player.setOnCompletionListener(mp -> ended());
        player.setOnErrorListener((mp, what, extra) -> {
            Log.w(TAG, "cannot play: " + what + "/" + extra);
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_LONG).show();
            ended();
            return true;
        });
        try {
            player.setDataSource(url);
            player.prepareAsync();
        } catch (Exception ex) {
            Log.w(TAG, "cannot open", ex);
            ended();
        }
    }

    /** Reports the end to the sender, which then closes the video. */
    private void ended() {
        if (!finished && !stoppedBySender) {
            finished = true;
            rate = 0;
            AirPlayService.nativeVideoEnded();
        }
        finish();
    }

    private void playing(boolean on) {
        wantPlaying = on;
        if (!prepared) return;
        if (on) player.start();
        else player.pause();
        rate = on ? 1 : 0;
    }

    private void tick() {
        if (player == null || !prepared) return;
        position = player.getCurrentPosition() / 1000.0;
        if (player.getDuration() > 0) duration = player.getDuration() / 1000.0;
        handler.postDelayed(this::tick, 500);
    }

    void layoutSurface() {
        int W = root.getWidth(), H = root.getHeight();
        if (videoW <= 0 || videoH <= 0 || W <= 0 || H <= 0) return;
        float s = Math.min(W / (float) videoW, H / (float) videoH);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        lp.width = Math.round(videoW * s);
        lp.height = Math.round(videoH * s);
        surface.setLayoutParams(lp);
    }

    /** OK / play-pause toggles; left and right jump 10 s. */
    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                playing(!wantPlaying);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                playing(true);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                playing(false);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                jump(-10000);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                jump(10000);
                return true;
        }
        return super.onKeyDown(code, e);
    }

    private void jump(int ms) {
        if (!prepared) return;
        int to = Math.max(0, player.getCurrentPosition() + ms);
        if (player.getDuration() > 0) to = Math.min(to, player.getDuration() - 1000);
        player.seekTo(to, MediaPlayer.SEEK_CLOSEST);
    }

    @Override
    public void onBackPressed() {
        ended();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (player == null && url != null) open();
        else if (player != null) player.setDisplay(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (player != null) player.setDisplay(null);
    }

    private void release() {
        handler.removeCallbacksAndMessages(null);
        prepared = false;
        if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    protected void onDestroy() {
        release();
        if (current == this) current = null;
        rate = 0;
        super.onDestroy();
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
