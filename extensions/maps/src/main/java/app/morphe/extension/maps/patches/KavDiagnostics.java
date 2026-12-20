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

    // ---- on screen, with no Kav button needed ----

    /** Typing this in Maps' search box opens the diagnostics panel. */
    static final String TYPED_TRIGGER = "gigi diag";
    private static boolean typedShown;

    /** Main thread, from the layout scan: opens the panel when the trigger is typed in a text box. */
    static void checkTyped(Activity activity) {
        try {
            android.view.View focus = activity.getWindow().getDecorView().findFocus();
            CharSequence text = focus instanceof android.widget.TextView ? ((android.widget.TextView) focus).getText() : null;
            boolean typed = text != null && text.toString().trim().toLowerCase(Locale.ROOT).startsWith(TYPED_TRIGGER);
            if (typed && !typedShown) {
                typedShown = true;
                show(activity);
            } else if (!typed) {
                typedShown = false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "typed trigger: " + t);
        }
    }

    /** Collects the report off the main thread, then shows it in a dialog with selectable text. */
    static void show(final Activity activity) {
        if (activity == null) return;
        final Context c = activity.getApplicationContext();
        Toast.makeText(c, "Collecting Gigi Maps diagnostics…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String collected;
                try {
                    collected = report(c) + locationFacts(c);
                } catch (Throwable t) {
                    collected = "Gigi Maps diagnostics failed: " + t;
                }
                final String text = collected;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            android.widget.TextView body = new android.widget.TextView(activity);
                            body.setText(text);
                            body.setTextIsSelectable(true);
                            body.setTextSize(11);
                            body.setTypeface(android.graphics.Typeface.MONOSPACE);
                            int pad = Math.round(16 * activity.getResources().getDisplayMetrics().density);
                            body.setPadding(pad, pad / 2, pad, pad / 2);
                            android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
                            scroll.addView(body);
                            new android.app.AlertDialog.Builder(activity)
                                    .setTitle("Gigi Maps diagnostics")
                                    .setView(scroll)
                                    .setPositiveButton("Share", new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface dialog, int which) {
                                            shareText(activity, text);
                                        }
                                    })
                                    .setNegativeButton("Close", null)
                                    .show();
                        } catch (Throwable t) {
                            Log.e(TAG, "diagnostics dialog failed", t);
                            shareText(activity, text);
                        }
                    }
                });
            }
        }, "gigimaps-diagnostics").start();
    }

    private static void shareText(Context viewContext, String text) {
        try {
            Context c = viewContext.getApplicationContext() != null ? viewContext.getApplicationContext() : viewContext;
            ClipboardManager clipboard = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Gigi Maps diagnostics", text));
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

    /**
     * Where "Your location" could be getting lost: the phone's location switch, what Android
     * itself last knew (ages only, never coordinates), and whether MicroG RE's location
     * service is there and answers a bind. Not for the main thread: it waits a few seconds.
     */
    static String locationFacts(Context c) {
        StringBuilder b = new StringBuilder("location:\n");
        try {
            android.location.LocationManager lm = (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                b.append("  no LocationManager\n");
            } else {
                b.append("  phone location switch: ").append(Build.VERSION.SDK_INT >= 28 ? String.valueOf(lm.isLocationEnabled()) : "?").append('\n');
                for (String provider : lm.getAllProviders()) {
                    String last;
                    try {
                        android.location.Location l = lm.getLastKnownLocation(provider);
                        last = l == null ? "nothing known"
                                : "known, " + Math.max(0, (System.currentTimeMillis() - l.getTime()) / 1000) + " s old, ±" + Math.round(l.getAccuracy()) + " m";
                    } catch (SecurityException e) {
                        last = "not allowed (" + e.getMessage() + ")";
                    }
                    b.append("  Android provider ").append(provider).append(": enabled=")
                            .append(lm.isProviderEnabled(provider)).append(", ").append(last).append('\n');
                }
            }
        } catch (Throwable t) {
            b.append("  (Android location facts failed: ").append(t).append(")\n");
        }
        String[] actions = {
                "com.google.android.location.internal.GoogleLocationManagerService.START",
                "app.revanced.android.location.internal.GoogleLocationManagerService.START",
        };
        for (String action : actions) {
            try {
                android.content.pm.ResolveInfo info = c.getPackageManager()
                        .resolveService(new Intent(action).setPackage(MICROG), 0);
                b.append("  MicroG service for ").append(action.startsWith("com.google") ? "Google action" : "renamed action").append(": ")
                        .append(info == null || info.serviceInfo == null ? "none"
                                : info.serviceInfo.name + " exported=" + info.serviceInfo.exported + " enabled=" + info.serviceInfo.enabled)
                        .append('\n');
            } catch (Throwable t) {
                b.append("  resolve failed: ").append(t).append('\n');
            }
        }
        b.append("  bind to MicroG location service: ").append(bindProbe(c)).append('\n');
        return b.toString();
    }

    /** Binds to the service Maps would use, and says how that went. */
    private static String bindProbe(Context c) {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final String[] how = {null};
        final long began = now();
        android.content.ServiceConnection connection = new android.content.ServiceConnection() {
            @Override
            public void onServiceConnected(android.content.ComponentName name, android.os.IBinder service) {
                how[0] = "connected in " + (now() - began) + " ms, binder " + (service != null && service.isBinderAlive() ? "alive" : "dead");
                done.countDown();
            }

            @Override
            public void onServiceDisconnected(android.content.ComponentName name) {
            }

            @Override
            public void onNullBinding(android.content.ComponentName name) {
                how[0] = "the service refused the bind (null binding)";
                done.countDown();
            }
        };
        boolean bound = false;
        try {
            String action;
            try {
                action = LocationServicePatch.getServiceAction();
            } catch (Throwable t) {
                return "action not known: " + t;
            }
            bound = c.bindService(new Intent(action).setPackage(MICROG), connection, Context.BIND_AUTO_CREATE);
            if (!bound) return "bindService said no (service missing, not exported, or MicroG RE not allowed to start)";
            if (!done.await(4, java.util.concurrent.TimeUnit.SECONDS)) return "no answer in 4 s (MicroG RE did not start or is frozen)";
            return how[0];
        } catch (Throwable t) {
            return "failed: " + t;
        } finally {
            if (bound) {
                try {
                    c.unbindService(connection);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
