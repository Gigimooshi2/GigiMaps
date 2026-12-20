package app.morphe.extension.maps.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.PopupMenu;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * GigiMaps: Lime's official scooter and bike parking spots in Tel Aviv, for the end of a ride.
 *
 * A long press on an Open in Kav button offers "Lime parking near destination": the nearest
 * spots to the place or to the route's destination, with how far each is, and whether the
 * destination itself lies in a zone where a ride cannot be ended. Tapping a spot asks Maps for
 * cycling directions to it.
 *
 * The data is Lime's public GBFS feed (no key): station_information for the spots and
 * geofencing_zones for the zones. It is fetched off the main thread and kept for half a day.
 */
final class LimeParking {
    private static final String TAG = "GigiMaps";
    private static final String BASE = "https://data.lime.bike/api/partners/v2/gbfs/tel_aviv/";
    private static final long KEEP_MS = 12L * 60 * 60 * 1000;
    private static final int NEAREST = 12;
    /** Farther than this from every spot, the place is outside Lime's Tel Aviv area. */
    private static final double FAR_M = 5000;

    private LimeParking() {
    }

    static final class Spot {
        final String name;
        final double lat, lng;
        final int capacity;
        double metres;

        Spot(String name, double lat, double lng, int capacity) {
            this.name = name;
            this.lat = lat;
            this.lng = lng;
            this.capacity = capacity;
        }
    }

    // ---- the chip on a bike or scooter route ----

    /** Words in the selected travel-mode tab that mean two wheels, in English and Hebrew. */
    private static final String[] TWO_WHEELS = {
            "cycl", "bicycl", "bike", "two-wheel", "two wheel", "2-wheel", "motorcycle", "scooter", "moped",
            "אופניים", "אופנוע", "דו-גלגלי", "דו גלגלי", "קורקינט", "קטנוע",
    };
    private static final String CHIP_TAG = "gigimaps-lime-chip";

    private static java.lang.ref.WeakReference<android.widget.TextView> chipRef =
            new java.lang.ref.WeakReference<>(null);
    private static String chipFor;      // destination the chip speaks of
    private static String dismissedFor; // destination whose chip was sent away
    private static boolean working;
    private static List<Spot> chipSpots;
    private static String chipZone;
    private static final java.util.Set<String> SEEN_MODES = new java.util.HashSet<>();

    static boolean isTwoWheels(String selectedTab) {
        if (selectedTab == null) return false;
        String t = selectedTab.toLowerCase(Locale.ROOT);
        for (String word : TWO_WHEELS) {
            if (t.contains(word)) return true;
        }
        return false;
    }

    /** What the selected tab of the travel-mode strip says of itself, or null. */
    static String selectedMode(View tabs) {
        if (tabs == null) return null;
        if (tabs.isSelected()) {
            CharSequence said = tabs.getContentDescription();
            if (said == null && tabs instanceof android.widget.TextView) said = ((android.widget.TextView) tabs).getText();
            if (said != null && said.length() > 0) return said.toString();
        }
        if (tabs instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) tabs;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                // A selected tab may keep its words on itself or on a child.
                String said = selectedMode(child);
                if (said == null && child.isSelected()) said = anyWords(child);
                if (said != null) return said;
            }
        }
        return null;
    }

    private static String anyWords(View view) {
        CharSequence said = view.getContentDescription();
        if (said != null && said.length() > 0) return said.toString();
        if (view instanceof android.widget.TextView && ((android.widget.TextView) view).getText().length() > 0) {
            return ((android.widget.TextView) view).getText().toString();
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                String words = anyWords(group.getChildAt(i));
                if (words != null) return words;
            }
        }
        return null;
    }

    /** Main thread, on the directions screen, after layout changes (throttled by the caller). */
    static void onDirections(final Activity activity, View decor) {
        try {
            String mode = selectedMode(KavDirectionsButton.findNamed(decor, "directions_mode_tabs"));
            if (mode != null && SEEN_MODES.size() < 12 && SEEN_MODES.add(mode)) {
                KavDiagnostics.count("mode tab: " + (mode.length() > 40 ? mode.substring(0, 40) : mode));
            }
            if (!isTwoWheels(mode)) {
                hideChip();
                return;
            }
            final String dest = KavDirectionsButton.destText(decor);
            if (dest == null || dest.equals(dismissedFor)) {
                hideChip();
                return;
            }
            if (dest.equals(chipFor)) {
                android.widget.TextView chip = chipRef.get();
                if (chip != null && chip.getVisibility() != View.VISIBLE) chip.setVisibility(View.VISIBLE);
                return;
            }
            if (working) return;
            working = true;
            final Context app = activity.getApplicationContext();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    List<Spot> near = null;
                    String zone = null;
                    try {
                        double[] at = KavDirectionsButton.locate(app, dest);
                        if (at != null) {
                            near = nearest(parseSpots(load(app, "station_information")), at[0], at[1], NEAREST);
                            if (near.isEmpty() || near.get(0).metres > FAR_M) near = null;
                            else zone = zoneAt(load(app, "geofencing_zones"), at[0], at[1]);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Lime chip: " + t);
                    }
                    final List<Spot> spots = near;
                    final String zoneNote = zone;
                    KavButtonPatch.MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            working = false;
                            chipFor = dest; // also when nothing was found: do not ask again for this place
                            chipSpots = spots;
                            chipZone = zoneNote;
                            if (spots == null) hideChip();
                            else showChip(activity, dest);
                        }
                    });
                }
            }, "gigimaps-lime-chip").start();
        } catch (Throwable t) {
            Log.e(TAG, "Lime chip failed", t);
        }
    }

    static String chipText(List<Spot> spots, String zone) {
        String text = "P  Lime parking " + row(spots.get(0)).replaceFirst("^.*  ·  ", "");
        if (zone != null) {
            text += zone.contains("no-ride") ? "\nno-ride zone here" : zone.contains("no-parking")
                    ? "\nno parking at destination" : "\nslow zone here";
        }
        return text;
    }

    private static void showChip(final Activity activity, final String dest) {
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            android.widget.TextView chip = chipRef.get();
            android.view.ViewGroup content = activity.findViewById(android.R.id.content);
            if (content == null) return;
            if (chip == null || chip.getParent() != content) {
                chip = new android.widget.TextView(activity);
                chip.setTag(CHIP_TAG);
                float dp = activity.getResources().getDisplayMetrics().density;
                android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
                pill.setColor(0xF2103B1E);
                pill.setCornerRadius(18 * dp);
                pill.setStroke(Math.round(1.5f * dp), 0xFF32D74B);
                chip.setBackground(pill);
                chip.setTextColor(0xFFFFFFFF);
                chip.setTextSize(13);
                chip.setPadding(Math.round(12 * dp), Math.round(7 * dp), Math.round(12 * dp), Math.round(7 * dp));
                chip.setElevation(6 * dp);
                android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
                lp.setMarginStart(Math.round(10 * dp));
                content.addView(chip, lp);
                chipRef = new java.lang.ref.WeakReference<>(chip);
                KavDiagnostics.count("Lime chip shown");
            }
            chip.setText(chipText(chipSpots, chipZone));
            chip.setContentDescription("Lime parking near destination");
            chip.setVisibility(View.VISIBLE);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (chipSpots != null) showList(activity, dest, chipSpots, chipZone);
                }
            });
            chip.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    dismissedFor = dest;
                    hideChip();
                    return true;
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Lime chip not shown", t);
        }
    }

    static void hideChip() {
        android.widget.TextView chip = chipRef.get();
        if (chip != null && chip.getVisibility() == View.VISIBLE) chip.setVisibility(View.GONE);
    }

    // ---- menu ----

    /** The long-press menu of a Kav button. */
    static void showMenu(final View anchor, final boolean directions) {
        try {
            PopupMenu menu = new PopupMenu(anchor.getContext(), anchor);
            menu.getMenu().add(Menu.NONE, 1, 0, "Lime parking near destination");
            menu.getMenu().add(Menu.NONE, 2, 1, "Gigi Maps diagnostics");
            menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
                @Override
                public boolean onMenuItemClick(MenuItem item) {
                    if (item.getItemId() == 1) start(anchor, directions);
                    else KavDiagnostics.show(KavButtonPatch.activity());
                    return true;
                }
            });
            menu.show();
        } catch (Throwable t) {
            Log.e(TAG, "Kav menu failed", t);
            KavDiagnostics.share(anchor.getContext());
        }
    }

    private static void start(View anchor, final boolean directions) {
        final Activity activity = KavButtonPatch.activity();
        if (activity == null) return;
        final Context app = activity.getApplicationContext();
        final String destText = directions
                ? KavDirectionsButton.destText(activity.getWindow().getDecorView())
                : KavButtonPatch.lastPlaceName();
        final double[] place = directions ? null : KavButtonPatch.lastPlace();
        Toast.makeText(app, "Looking up Lime parking…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                List<Spot> nearest = null;
                String zone = null;
                try {
                    double[] at = place != null ? place : KavDirectionsButton.locate(app, destText);
                    if (at == null) {
                        problem = "Lime parking: couldn't place the destination on the map";
                    } else {
                        nearest = nearest(parseSpots(load(app, "station_information")), at[0], at[1], NEAREST);
                        if (nearest.isEmpty() || nearest.get(0).metres > FAR_M) {
                            problem = "Lime has no parking spots near there (Tel Aviv only)";
                        } else {
                            try {
                                zone = zoneAt(load(app, "geofencing_zones"), at[0], at[1]);
                            } catch (Throwable t) {
                                Log.w(TAG, "Lime zones not read: " + t);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Lime parking failed", t);
                    problem = "Lime parking: couldn't load the spots (" + t.getClass().getSimpleName() + ")";
                }
                final String say = problem;
                final List<Spot> spots = nearest;
                final String zoneNote = zone;
                KavButtonPatch.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (say != null) {
                            Toast.makeText(app, say, Toast.LENGTH_LONG).show();
                        } else {
                            showList(activity, destText, spots, zoneNote);
                        }
                    }
                });
            }
        }, "gigimaps-lime").start();
    }

    private static void showList(final Activity activity, String destText, final List<Spot> spots, String zone) {
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            CharSequence[] rows = new CharSequence[spots.size()];
            for (int i = 0; i < rows.length; i++) rows[i] = row(spots.get(i));
            String title = "Lime parking" + (destText == null ? "" : " near " + destText);
            if (zone != null) title += "\n" + zone;
            new AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setItems(rows, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            openSpot(activity, spots.get(which));
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (Throwable t) {
            Log.e(TAG, "Lime list failed", t);
        }
    }

    static String row(Spot spot) {
        String far = spot.metres < 950
                ? Math.round(spot.metres / 10) * 10 + " m"
                : String.format(Locale.US, "%.1f km", spot.metres / 1000);
        return spot.name + "  ·  " + far;
    }

    /** Cycling directions to the spot, in this app. */
    static Uri spotUri(Spot spot) {
        return Uri.parse(String.format(Locale.US,
                "https://www.google.com/maps/dir/?api=1&destination=%.6f,%.6f&travelmode=bicycling",
                spot.lat, spot.lng));
    }

    private static void openSpot(Activity activity, Spot spot) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, spotUri(spot))
                    .setPackage(activity.getPackageName()));
        } catch (Throwable t) {
            Log.e(TAG, "Lime spot not opened", t);
            Toast.makeText(activity, "Couldn't open " + spot.name, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- data ----

    /** The feed's text: the kept copy while it is fresh, else fetched; a stale copy beats none. */
    private static String load(Context c, String feed) throws Exception {
        File kept = new File(c.getCacheDir(), "lime-" + feed + ".json");
        if (kept.isFile() && kept.length() > 0 && System.currentTimeMillis() - kept.lastModified() < KEEP_MS) {
            return read(new FileInputStream(kept));
        }
        try {
            HttpURLConnection http = (HttpURLConnection) new URL(BASE + feed).openConnection();
            http.setConnectTimeout(8000);
            http.setReadTimeout(15000);
            try {
                if (http.getResponseCode() != 200) throw new java.io.IOException("HTTP " + http.getResponseCode());
                String text = read(http.getInputStream());
                try (FileOutputStream out = new FileOutputStream(kept, false)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
                return text;
            } finally {
                http.disconnect();
            }
        } catch (Exception e) {
            if (kept.isFile() && kept.length() > 0) return read(new FileInputStream(kept));
            throw e;
        }
    }

    private static String read(InputStream in) throws Exception {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
            byte[] buffer = new byte[1 << 14];
            int n;
            while ((n = stream.read(buffer)) > 0) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static List<Spot> parseSpots(String stationInformation) throws Exception {
        JSONArray stations = new JSONObject(stationInformation).getJSONObject("data").getJSONArray("stations");
        List<Spot> spots = new ArrayList<>(stations.length());
        for (int i = 0; i < stations.length(); i++) {
            JSONObject s = stations.getJSONObject(i);
            if (!s.has("lat") || !s.has("lon")) continue;
            String name = s.optString("name", "");
            if (name.isEmpty()) name = s.optString("address", "Lime parking");
            spots.add(new Spot(name, s.getDouble("lat"), s.getDouble("lon"), s.optInt("capacity", 0)));
        }
        return spots;
    }

    static List<Spot> nearest(List<Spot> spots, double lat, double lng, int count) {
        for (Spot s : spots) s.metres = metres(lat, lng, s.lat, s.lng);
        List<Spot> sorted = new ArrayList<>(spots);
        Collections.sort(sorted, new Comparator<Spot>() {
            @Override
            public int compare(Spot a, Spot b) {
                return Double.compare(a.metres, b.metres);
            }
        });
        return new ArrayList<>(sorted.subList(0, Math.min(count, sorted.size())));
    }

    static double metres(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 6371000 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /**
     * What Lime's zones say about ending a ride at this point, or null when nothing special.
     * The strictest rule of the zones that hold the point wins.
     */
    static String zoneAt(String geofencingZones, double lat, double lng) throws Exception {
        JSONArray features = new JSONObject(geofencingZones).getJSONObject("data")
                .getJSONObject("geofencing_zones").getJSONArray("features");
        boolean noParking = false, noRiding = false;
        int slow = 0;
        for (int i = 0; i < features.length(); i++) {
            JSONObject feature = features.getJSONObject(i);
            JSONObject geometry = feature.optJSONObject("geometry");
            if (geometry == null || !"MultiPolygon".equals(geometry.optString("type"))) continue;
            if (!inMultiPolygon(geometry.getJSONArray("coordinates"), lat, lng)) continue;
            JSONArray rules = feature.getJSONObject("properties").optJSONArray("rules");
            if (rules == null) continue;
            for (int r = 0; r < rules.length(); r++) {
                JSONObject rule = rules.getJSONObject(r);
                if (!rule.optBoolean("ride_allowed", true)) noParking = true;
                if (!rule.optBoolean("ride_through_allowed", true)) noRiding = true;
                int kph = rule.optInt("maximum_speed_kph", 0);
                if (kph > 0 && (slow == 0 || kph < slow)) slow = kph;
            }
        }
        if (noRiding) return "The destination is in a Lime no-ride zone";
        if (noParking) return "The destination is in a Lime no-parking zone";
        if (slow > 0) return "The destination is in a Lime slow zone (" + slow + " km/h)";
        return null;
    }

    /** GeoJSON MultiPolygon: polygons of rings of [lng, lat]; the first ring is the outline, the rest holes. */
    static boolean inMultiPolygon(JSONArray polygons, double lat, double lng) throws Exception {
        for (int p = 0; p < polygons.length(); p++) {
            JSONArray rings = polygons.getJSONArray(p);
            if (rings.length() == 0 || !inRing(rings.getJSONArray(0), lat, lng)) continue;
            boolean inHole = false;
            for (int h = 1; h < rings.length() && !inHole; h++) inHole = inRing(rings.getJSONArray(h), lat, lng);
            if (!inHole) return true;
        }
        return false;
    }

    private static boolean inRing(JSONArray ring, double lat, double lng) throws Exception {
        boolean inside = false;
        int n = ring.length();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            JSONArray a = ring.getJSONArray(i), b = ring.getJSONArray(j);
            double xi = a.getDouble(0), yi = a.getDouble(1), xj = b.getDouble(0), yj = b.getDouble(1);
            if ((yi > lat) != (yj > lat) && lng < (xj - xi) * (lat - yi) / (yj - yi) + xi) inside = !inside;
        }
        return inside;
    }
}
