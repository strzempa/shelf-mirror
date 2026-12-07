package dev.shelf.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.security.SecureRandom;
import java.util.Locale;

/** Runs the AirPlay receiver for as long as the Fire TV is on. */
public class AirPlayService extends Service {
    static final String TAG = "AirPlay";
    static final int EV_MIRROR_START = 1, EV_MIRROR_STOP = 2, EV_VIDEO_SIZE = 3,
            EV_AUDIO_START = 4, EV_AUDIO_STOP = 5, EV_CONN_RESET = 6, EV_CONNECTIONS = 7,
            EV_PIN = 8, EV_PIN_DONE = 9, EV_VIDEO_SCRUB = 11, EV_VIDEO_RATE = 12, EV_VIDEO_STOP = 13;

    static {
        System.loadLibrary("airplay");
    }

    native int nativeStart(String name, byte[] hwAddr, String keyFile, String pairedFile, String languages,
                           int width, int height, int fps, boolean pin, boolean videoLinks);

    static native void nativeVideoEnded();

    native void nativeStop();

    static native void nativeSetSurface(Surface surface);

    static volatile boolean running, mirroring;
    static volatile int videoWidth, videoHeight, connections;
    static volatile String status = "…";
    static volatile String name = "Fire TV";
    private static AirPlayService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiManager.MulticastLock multicast;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager.NetworkCallback netCallback;
    private String lastAddress;
    private boolean restartWhenIdle;

    /** Asked the launcher to turn the TV on in this connection already. */
    private boolean tvOnRequested;

    /** The launcher pressed Home to turn the TV on: put our picture back in front. */
    private final BroadcastReceiver toFront = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            Class<?> cls = PinActivity.isOpen() ? PinActivity.class
                    : VideoActivity.isOpen() ? VideoActivity.class
                    : MirrorActivity.isOpen() ? MirrorActivity.class : null;
            if (cls != null) startActivity(new Intent(c, cls)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        }
    };

    /** Fire TV woke up (TV switched on): make sure the receiver is there. */
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!running) {
                main.removeCallbacksAndMessages(null);
                startServer();
            }
        }
    };

    static void start(Context c) {
        c.startForegroundService(new Intent(c, AirPlayService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        status = getString(R.string.status_starting);
        nm.createNotificationChannel(new NotificationChannel("airplay", getString(R.string.app_name), NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "airplay")
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notification))
                .setSmallIcon(R.drawable.ic_launcher)
                .build();
        startForeground(1, n);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        multicast = wm.createMulticastLock("airplay-mdns");
        multicast.setReferenceCounted(false);
        multicast.acquire();
        // Keep Wi-Fi out of power save, so iPhones still find the Fire TV while the TV is off.
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airplay");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        registerReceiver(screenOn, new IntentFilter(Intent.ACTION_SCREEN_ON));
        registerReceiver(toFront, new IntentFilter("dev.shelf.airplay.TO_FRONT"));
        watchNetwork();
        startServer();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) startServer();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopServer();
        try {
            unregisterReceiver(screenOn);
            unregisterReceiver(toFront);
        } catch (Exception ignored) {
        }
        if (netCallback != null) getSystemService(ConnectivityManager.class).unregisterNetworkCallback(netCallback);
        if (wifiLock != null) wifiLock.release();
        if (multicast != null) multicast.release();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startServer() {
        String n = Settings.Global.getString(getContentResolver(), "device_name");
        name = (n == null || n.trim().isEmpty()) ? "Fire TV" : n.trim();
        String lang = Locale.getDefault().getLanguage();
        int rc = nativeStart(name, hwAddr(), new File(getFilesDir(), "airplay.pem").getAbsolutePath(),
                pairedFile(this).getAbsolutePath(), "en".equals(lang) ? "en" : lang + ":en",
                1920, 1080, 60, pinEnabled(this), true);
        running = rc == 0;
        status = running ? getString(R.string.status_ready) : getString(R.string.status_error, rc);
        Log.i(TAG, "start: " + rc + " as " + name);
        StatusActivity.refreshIfOpen();
        if (!running) {
            nativeStop();
            main.postDelayed(this::startServer, 5000);
        }
    }

    /** A new IP address (router restart, DHCP): announce the receiver again on it. */
    private void watchNetwork() {
        netCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                String addr = null;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof java.net.Inet4Address) addr = la.getAddress().getHostAddress();
                }
                final String a = addr;
                main.post(() -> onAddress(a));
            }
        };
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(netCallback);
    }

    private void onAddress(String addr) {
        if (addr == null || addr.equals(lastAddress)) return;
        boolean changed = lastAddress != null;
        lastAddress = addr;
        if (!changed) return;
        Log.i(TAG, "network address changed");
        if (connections > 0 || mirroring) {
            restartWhenIdle = true;
        } else {
            restart();
        }
    }

    private void restart() {
        restartWhenIdle = false;
        stopServer();
        main.postDelayed(this::startServer, 1000);
    }

    private void stopServer() {
        main.removeCallbacksAndMessages(null);
        nativeStop();
        running = false;
        mirroring = false;
    }

    // ---------------------------------------------------------------- settings

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("airplay", MODE_PRIVATE);
    }

    /** New devices must type a PIN shown on the TV; devices that did so once are remembered. */
    static boolean pinEnabled(Context c) {
        return prefs(c).getBoolean("pin", true);
    }

    static File pairedFile(Context c) {
        return new File(c.getFilesDir(), "paired-devices.txt");
    }

    static void setPinEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("pin", on).apply();
        restartIfRunning();
    }

    static void forgetDevices(Context c) {
        //noinspection ResultOfMethodCallIgnored
        pairedFile(c).delete();
    }

    static void restartIfRunning() {
        AirPlayService s = instance;
        if (s != null) s.restart();
    }

    /**
     * Turns the TV on for AirPlay (the Fire TV wakes and switches the TV on over HDMI-CEC),
     * and tells Shelf not to open its "when the TV turns on" app over the picture.
     */
    void wakeTv() {
        PowerManager pm = getSystemService(PowerManager.class);
        boolean asleep = !pm.isInteractive();
        // Once per connection, and not while our picture is already up: the launcher then
        // presses Home if the TV looks off, which is what makes Fire OS switch the TV on.
        if (!tvOnRequested && !MirrorActivity.isOpen() && !VideoActivity.isOpen()) {
            tvOnRequested = true;
            sendBroadcast(new Intent("dev.shelf.launcher.SKIP_WAKE_APP").setPackage("dev.shelf.launcher")
                    .putExtra("asleep", asleep));
        }
        if (!asleep) return;
        Log.i(TAG, "waking the TV");
        @SuppressWarnings("deprecation")
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "airplay:wake");
        wl.acquire(5000);
    }

    // ---------------------------------------------------------------- video links

    /** Called from native threads: the sender handed over a video link (YouTube, Safari…). */
    @SuppressWarnings("unused")
    void onNativeUrl(final String url, final float start) {
        main.post(() -> {
            wakeTv();
            status = getString(R.string.status_video);
            VideoActivity.play(this, url, start);
            StatusActivity.refreshIfOpen();
        });
    }

    /** Called from native threads: {duration, position, rate, finished}, in seconds. */
    @SuppressWarnings("unused")
    double[] playbackInfo() {
        return VideoActivity.state();
    }

    /** A stable, random, locally administered MAC: the AirPlay device id iPhones remember. */
    private byte[] hwAddr() {
        SharedPreferences p = getSharedPreferences("airplay", MODE_PRIVATE);
        String s = p.getString("hw", null);
        byte[] b = new byte[6];
        if (s != null && s.length() == 12) {
            for (int i = 0; i < 6; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            return b;
        }
        new SecureRandom().nextBytes(b);
        b[0] = (byte) ((b[0] & 0xFE) | 0x02);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        p.edit().putString("hw", sb.toString()).apply();
        return b;
    }

    /** Called from native threads. */
    @SuppressWarnings("unused")
    void onNativeEvent(final int type, final int a, final int b) {
        main.post(() -> handleEvent(type, a, b));
    }

    private void handleEvent(int type, int a, int b) {
        switch (type) {
            case EV_MIRROR_START:
                wakeTv();
                PinActivity.closeIfOpen();
                VideoActivity.stopIfOpen();
                mirroring = true;
                status = getString(R.string.status_mirroring);
                startActivity(new Intent(this, MirrorActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
                break;
            case EV_MIRROR_STOP:
                if (!mirroring) break;
                mirroring = false;
                status = getString(connections > 0 ? R.string.status_connected : R.string.status_ready);
                MirrorActivity.closeIfOpen();
                break;
            case EV_VIDEO_SIZE:
                videoWidth = a;
                videoHeight = b;
                MirrorActivity.videoSizeChanged();
                break;
            case EV_AUDIO_START:
                wakeTv();
                if (b == 0) status = getString(R.string.status_audio);
                break;
            case EV_AUDIO_STOP:
                if (!mirroring) status = getString(R.string.status_ready);
                break;
            case EV_CONNECTIONS:
                connections = a;
                if (a == 0) tvOnRequested = false;
                if (a == 0 && !mirroring) status = getString(R.string.status_ready);
                if (a == 0 && restartWhenIdle) restart();
                break;
            case EV_PIN:
                wakeTv();
                PinActivity.show(this, a);
                break;
            case EV_PIN_DONE:
                PinActivity.closeIfOpen();
                break;
            case EV_VIDEO_SCRUB:
                VideoActivity.seek(a);
                break;
            case EV_VIDEO_RATE:
                VideoActivity.setPlaying(a != 0);
                break;
            case EV_VIDEO_STOP:
                VideoActivity.stopIfOpen();
                status = getString(connections > 0 ? R.string.status_connected : R.string.status_ready);
                break;
            case EV_CONN_RESET:
                // Lost the sender (network): start the server afresh so it is found again.
                mirroring = false;
                MirrorActivity.closeIfOpen();
                VideoActivity.stopIfOpen();
                restart();
                break;
        }
        StatusActivity.refreshIfOpen();
    }
}
