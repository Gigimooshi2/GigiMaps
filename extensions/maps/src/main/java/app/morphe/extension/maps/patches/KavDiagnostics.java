package app.morphe.extension.maps.patches;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * GigiMaps: a report the owner can send when patched Maps misbehaves, since a patched app
 * on a phone has no debugger attached.
 *
 * A watchdog notes what the main thread was doing whenever it stops answering for a few
 * seconds (the cause of an "isn't responding" dialog), and keeps the notes in a small file
 * in the app's own storage. A long press on a Kav button shares the report as text.
 * Nothing leaves the phone unless the owner shares it.
 */
final class KavDiagnostics {
    private static final String TAG = "GigiMaps";
    private static final String FILE = "gigimaps-stalls.txt";
    private static final String MICROG = "app.revanced.android.gms";
    private static final long PING_MS = 1000;
    private static final long STALL_MS = 2500;
    private static final int MAX_FILE = 48 * 1024;
    private static final int MAX_FRAMES = 45;
    private static final int MAX_NOTES_PER_RUN = 12;

    private static final Map<String, Integer> COUNTERS = new LinkedHashMap<>();
    private static volatile boolean started;
    private static volatile long lastPong;
    private static volatile Context app;

    private KavDiagnostics() {
    }

    /** Monotonic milliseconds, as SystemClock.uptimeMillis counts them. */
    private static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Counts something worth seeing in the report, such as a button being added. */
    static void count(String what) {
        synchronized (COUNTERS) {
            Integer n = COUNTERS.get(what);
            COUNTERS.put(what, n == null ? 1 : n + 1);
        }
    }

    static int counted(String what) {
        synchronized (COUNTERS) {
            Integer n = COUNTERS.get(what);
            return n == null ? 0 : n;
        }
    }

    static void start(Context context) {
        if (started || context == null) return;
        started = true;
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        readOffFlag(app);
        final Handler main = new Handler(Looper.getMainLooper());
        lastPong = now();
        final Runnable pong = new Runnable() {
            @Override
            public void run() {
                lastPong = now();
            }
        };
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                int notes = 0;
                boolean inStall = false;
                while (true) {
                    try {
                        main.post(pong);
                        Thread.sleep(PING_MS);
                        long waited = now() - lastPong;
                        if (waited < STALL_MS) {
                            inStall = false;
                            continue;
                        }
                        if (inStall) continue; // one note per stall
                        inStall = true;
                        if (notes++ >= MAX_NOTES_PER_RUN) continue;
                        note(waited, Looper.getMainLooper().getThread().getStackTrace());
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "watchdog: " + t);
                    }
                }
            }
        }, "gigimaps-watchdog");
        watchdog.setDaemon(true);
        watchdog.setPriority(Thread.MIN_PRIORITY);
        watchdog.start();
    }

    /** One stall, as text. Package-private for tests. */
    static String format(long waitedMs, StackTraceElement[] stack) {
        StringBuilder b = new StringBuilder();
        b.append("-- main thread stalled ").append(waitedMs).append(" ms at ")
                .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append('\n');
        int n = Math.min(stack.length, MAX_FRAMES);
        for (int i = 0; i < n; i++) b.append("  ").append(stack[i]).append('\n');
        if (stack.length > n) b.append("  ... ").append(stack.length - n).append(" more\n");
        return b.toString();
    }

    /** True when the stalled main thread was inside the Kav button code. Package-private for tests. */
    static boolean inKavCode(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls.startsWith("app.morphe.extension.maps.patches.KavButtonPatch")
                    || cls.startsWith("app.morphe.extension.maps.patches.KavDirectionsButton")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The directions button switches itself off when a stall is caught inside the Kav code,
     * so a fault of ours cannot keep freezing Maps. It comes back after a week or an update
     * that clears the flag; the report says when it is off.
     */
    private static final String OFF_FILE = "gigimaps-kav-directions-off";
    private static final long OFF_FOR_MS = 7L * 24 * 60 * 60 * 1000;
    static volatile boolean directionsOff;

    private static void readOffFlag(Context c) {
        try {
            File flag = new File(c.getFilesDir(), OFF_FILE);
            directionsOff = flag.isFile() && System.currentTimeMillis() - flag.lastModified() < OFF_FOR_MS;
        } catch (Throwable ignored) {
        }
    }

    private static void switchDirectionsOff(Context c) {
        directionsOff = true;
        count("directions button switched off after a stall in Kav code");
        try (FileOutputStream out = new FileOutputStream(new File(c.getFilesDir(), OFF_FILE), false)) {
            out.write('1');
        } catch (Throwable t) {
            Log.w(TAG, "off flag not saved: " + t);
        }
    }

    private static void note(long waitedMs, StackTraceElement[] stack) {
        String text = format(waitedMs, stack);
        if (inKavCode(stack)) {
            text += "  (inside the Kav button code: directions button switched off)\n";
            Context ctx = app;
            if (ctx != null) switchDirectionsOff(ctx);
        }
        Log.w(TAG, text);
        Context c = app;
        if (c == null) return;
        try {
            File file = new File(c.getFilesDir(), FILE);
            if (file.length() > MAX_FILE) trim(file);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "watchdog note not saved: " + t);
        }
    }

    /** Keeps the newer half. */
    private static void trim(File file) throws Exception {
        byte[] keep;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long from = in.length() / 2;
            keep = new byte[(int) (in.length() - from)];
            in.seek(from);
            in.readFully(keep);
        }
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write(keep);
        }
    }

    // ---- the report ----

    static String report(Context c) {
        StringBuilder b = new StringBuilder("Gigi Maps diagnostics\n");
        try {
            PackageManager pm = c.getPackageManager();
            b.append("app: ").append(c.getPackageName()).append(' ').append(version(pm, c.getPackageName())).append('\n');
            b.append("MicroG RE: ").append(version(pm, MICROG)).append('\n');
            b.append("Kav: ").append(version(pm, "uk.noammm.kav")).append('\n');
            b.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(", Android ").append(Build.VERSION.RELEASE).append(" (").append(Build.VERSION.SDK_INT).append(")\n");
            String[] perms = {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            };
            for (String pkg : new String[]{c.getPackageName(), MICROG}) {
                b.append("location permission, ").append(pkg).append(':');
                for (String p : perms) {
                    b.append(' ').append(p.substring(p.lastIndexOf('.') + 1)).append('=')
                            .append(pm.checkPermission(p, pkg) == PackageManager.PERMISSION_GRANTED ? "yes" : "no");
                }
                b.append('\n');
            }
            PowerManager power = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                b.append("battery unrestricted: Gigi Maps=").append(power.isIgnoringBatteryOptimizations(c.getPackageName()))
                        .append(", MicroG RE=").append(power.isIgnoringBatteryOptimizations(MICROG)).append('\n');
            }
            try {
                b.append("location service action: ").append(LocationServicePatch.getServiceAction()).append('\n');
            } catch (Throwable t) {
                b.append("location service action: ").append(t).append('\n');
            }
        } catch (Throwable t) {
            b.append("(facts failed: ").append(t).append(")\n");
        }
        b.append("directions Kav button: ").append(directionsOff ? "OFF (a stall was caught inside its code)" : "on").append('\n');
        synchronized (COUNTERS) {
            b.append("counters: ").append(COUNTERS).append('\n');
        }
        b.append("stalls (newest last):\n");
        try {
            File file = new File(c.getFilesDir(), FILE);
            if (file.length() == 0) {
                b.append("  none recorded\n");
            } else {
                byte[] all = new byte[(int) file.length()];
                try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
                    in.readFully(all);
                }
                String text = new String(all, StandardCharsets.UTF_8);
                int max = 30000; // what a share sheet and a chat take comfortably
                b.append(text.length() > max ? text.substring(text.length() - max) : text);
            }
        } catch (Throwable t) {
            b.append("  (not readable: ").append(t).append(")\n");
        }
        return b.toString();
    }

    private static String version(PackageManager pm, String pkg) {
        try {
            PackageInfo info = pm.getPackageInfo(pkg, 0);
            return info.versionName + " (" + info.getLongVersionCode() + ")";
        } catch (Throwable t) {
            return "not installed";
        }
    }

    /** Long press on a Kav button: copy the report and offer to share it. */
    static void share(Context viewContext) {
        try {
            Context c = viewContext.getApplicationContext() != null ? viewContext.getApplicationContext() : viewContext;
            String text = report(c);
            ClipboardManager clipboard = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Gigi Maps diagnostics", text));
            Toast.makeText(c, "Gigi Maps diagnostics copied", Toast.LENGTH_SHORT).show();
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Gigi Maps diagnostics")
                    .putExtra(Intent.EXTRA_TEXT, text);
            Intent chooser = Intent.createChooser(send, "Gigi Maps diagnostics");
            if (!(viewContext instanceof Activity)) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            viewContext.startActivity(chooser);
        } catch (Throwable t) {
            Log.e(TAG, "diagnostics share failed", t);
        }
    }
}
