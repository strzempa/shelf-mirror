package dev.shelf.airplay;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Updates from GitHub Releases: compares the latest release's tag (v1.2) with the installed
 * version and installs the release's APK through the system installer, which asks to confirm.
 * Updates only install when signed with the same key as the installed app.
 */
public class Updater {
    static final String TAG = "Updater";
    static final String OWNER = "strzempa";
    static final long CHECK_EVERY_MS = 24 * 3600 * 1000L;

    /** An available update. */
    public static class Update {
        public final String pkg, label, version, apkUrl;

        Update(String pkg, String label, String version, String apkUrl) {
            this.pkg = pkg;
            this.label = label;
            this.version = version;
            this.apkUrl = apkUrl;
        }
    }

    public interface Result {
        void done(Update update);   // null: up to date or unknown
    }

    private static final Handler main = new Handler(Looper.getMainLooper());

    /** Checks the latest release of github.com/OWNER/repo for package pkg, off the main thread. */
    public static void check(Context c, final String repo, final String pkg, final String label, final Result r) {
        final String installed = installedVersion(c, pkg);
        if (installed == null) {
            main.post(() -> r.done(null));
            return;
        }
        new Thread(() -> {
            Update u = null;
            try {
                JSONObject rel = new JSONObject(get("https://api.github.com/repos/" + OWNER + "/" + repo + "/releases/latest"));
                String tag = rel.getString("tag_name").replaceFirst("^[vV]", "");
                JSONArray assets = rel.getJSONArray("assets");
                String apk = null;
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.getString("name").endsWith(".apk")) apk = a.getString("browser_download_url");
                }
                if (apk != null && newer(tag, installed)) u = new Update(pkg, label, tag, apk);
            } catch (Exception ex) {
                Log.w(TAG, repo + ": " + ex);
            }
            final Update f = u;
            main.post(() -> r.done(f));
        }, "update-check").start();
    }

    /** "1.10" > "1.9"; missing parts count as 0. */
    static boolean newer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String installedVersion(Context c, String pkg) {
        try {
            return c.getPackageManager().getPackageInfo(pkg, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /** Asks whether to install u; on yes downloads and hands it to the system installer. */
    public static void offer(final Activity a, final Update u, final Runnable onLater) {
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(a.getString(R.string.update_title, u.label, u.version))
                .setMessage(R.string.update_message)
                .setPositiveButton(R.string.update_install, (d, w) -> install(a, u))
                .setNegativeButton(R.string.update_later, (d, w) -> {
                    if (onLater != null) onLater.run();
                })
                .show();
    }

    public static void install(final Activity a, final Update u) {
        final Context app = a.getApplicationContext();
        if (!app.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(a, R.string.update_allow, Toast.LENGTH_LONG).show();
            try {
                a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + app.getPackageName())));
            } catch (Exception ignored) {
            }
            return;
        }
        Toast.makeText(a, a.getString(R.string.update_downloading, u.label), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                PackageInstaller pi = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                sp.setAppPackageName(u.pkg);
                int id = pi.createSession(sp);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    HttpURLConnection c = open(u.apkUrl);
                    try (InputStream in = c.getInputStream(); OutputStream out = s.openWrite("update.apk", 0, -1)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        s.fsync(out);
                    }
                    Intent done = new Intent(app, UpdateReceiver.class);
                    s.commit(PendingIntent.getBroadcast(app, id, done, PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender());
                }
            } catch (Exception ex) {
                Log.w(TAG, "install", ex);
                main.post(() -> Toast.makeText(app, R.string.update_failed, Toast.LENGTH_LONG).show());
            }
        }, "update-install").start();
    }

    /** The system installer's answer: show its confirmation screen, or report a failure. */
    public static class UpdateReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                Log.w(TAG, "install failed: " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                Toast.makeText(c, R.string.update_failed, Toast.LENGTH_LONG).show();
            }
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        if (url.startsWith("https://api.github.com/")) c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "shelf-updater");
        c.setInstanceFollowRedirects(true);
        if (c.getResponseCode() / 100 != 2) throw new Exception("HTTP " + c.getResponseCode());
        return c;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
