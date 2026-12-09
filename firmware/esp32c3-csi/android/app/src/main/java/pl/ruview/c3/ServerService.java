package pl.ruview.c3;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.AssetManager;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs the original RuView sensing server (Rust, built for Android arm64) as a
 * child process and keeps it alive in the background. The server listens for
 * ESP32 frames on UDP 5005 and serves the Observatory UI on 127.0.0.1:8080.
 */
public final class ServerService extends Service {
    static final String ACTION_STOP = "pl.ruview.c3.SERVER_STOP";
    static final String EXTRA_ALLOW = "allow";
    static final int HTTP_PORT = 8080, WS_PORT = 8765, UDP_PORT = 5005;
    private static final String CHANNEL = "server";

    private Process process;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (process != null) return START_NOT_STICKY;

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Serwer RuView",
                NotificationManager.IMPORTANCE_LOW));
        Notification n = notification("Uruchamianie serwera…");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(3, n);
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruview:server");
        cpu.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29
                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ruview:serverwifi");
        wifi.acquire();

        try {
            File ui = prepareUi();
            File binary = new File(getApplicationInfo().nativeLibraryDir, "libsensing_server.so");
            if (!binary.canExecute()) throw new IOException("Brak pliku serwera: " + binary);
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(binary.getPath(),
                    "--source", "esp32",
                    "--http-port", String.valueOf(HTTP_PORT),
                    "--ws-port", String.valueOf(WS_PORT),
                    "--udp-port", String.valueOf(UDP_PORT),
                    "--ui-path", ui.getPath(),
                    "--bind-addr", "127.0.0.1"));
            // The board is on the LAN: accept UDP only from the phone's own subnet.
            String allow = intent.getStringExtra(EXTRA_ALLOW);
            if (allow != null && allow.matches("[0-9.]+/[0-9]+")) {
                cmd.add("--udp-bind");
                cmd.add("0.0.0.0");
                cmd.add("--udp-allow");
                cmd.add(allow);
                Hub.serverLog("UDP z sieci: " + allow);
            } else {
                Hub.serverLog("Brak adresu Wi-Fi telefonu: UDP tylko lokalnie (płytka nie połączy się)");
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(getFilesDir());
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("HOME", getFilesDir().getPath());
            env.put("TMPDIR", getCacheDir().getPath());
            process = pb.start();
        } catch (IOException e) {
            Hub.serverLog("Start nieudany: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        Hub.serverRunning = true;
        Hub.serverLog("Serwer uruchomiony (127.0.0.1:" + HTTP_PORT + ", UDP " + UDP_PORT + ")");
        nm.notify(3, notification("Działa. W płytce ustaw IP serwera = IP telefonu, port 5005."));
        final Process p = process;
        new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) Hub.serverLog(line);
            } catch (IOException ignored) {
                // process ended
            }
            int code = -1;
            try {
                code = p.waitFor();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            Hub.serverLog("Serwer zakończył pracę (kod " + code + ")");
            Hub.serverRunning = false;
            stopSelf();
        }).start();
        return START_NOT_STICKY;
    }

    /** Copies the bundled UI out of the APK once per installed build. */
    private File prepareUi() throws IOException {
        File dir = new File(getFilesDir(), "ui");
        File marker = new File(getFilesDir(), "ui.version");
        String version;
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            version = info.getLongVersionCode() + ":" + info.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException(e);
        }
        if (marker.exists() && dir.isDirectory()) {
            try (InputStream in = new FileInputStream(marker)) {
                if (version.equals(new String(in.readAllBytes(), StandardCharsets.UTF_8))) return dir;
            }
        }
        deleteTree(dir);
        copyAssets(getAssets(), "ui", dir);
        try (OutputStream out = new FileOutputStream(marker)) {
            out.write(version.getBytes(StandardCharsets.UTF_8));
        }
        return dir;
    }

    private static void copyAssets(AssetManager am, String path, File target) throws IOException {
        String[] children = am.list(path);
        if (children != null && children.length > 0) {
            if (!target.isDirectory() && !target.mkdirs()) throw new IOException("mkdir " + target);
            for (String c : children) copyAssets(am, path + "/" + c, new File(target, c));
        } else {
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("mkdir " + parent);
            try (InputStream in = am.open(path); OutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, ServerService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("Serwer RuView")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "Zatrzymaj", stop).build())
                .build();
    }

    @Override
    public void onDestroy() {
        Process p = process;
        if (p != null) {
            p.destroy();
            try {
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        Hub.serverRunning = false;
        super.onDestroy();
    }
}
