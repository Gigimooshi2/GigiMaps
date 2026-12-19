package app.morphe.extension.maps.patches;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.location.Address;
import android.location.Geocoder;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * GigiMaps: an "Open in Kav" button on the directions screen.
 *
 * It goes next to the directions header's own Share and Options buttons. Where that row
 * cannot take a button, it is drawn at the trailing end of the destination box instead,
 * as an overlay of that view, so Maps' own layout is not touched.
 *
 * The header's buttons and the "from" and "to" boxes are found by the name of their view
 * id (Maps keeps resource names), not by obfuscated classes. Nothing here may throw into
 * Maps: when nothing is found, no button is added and Maps works as before.
 */
final class KavDirectionsButton {
    private static final String TAG = "GigiMaps";

    /** Israel, where Kav plans trips: tried first so a common name resolves locally. */
    private static final double IL_SOUTH = 29.3, IL_WEST = 34.1, IL_NORTH = 33.5, IL_EAST = 36.0;

    /** What Maps writes in the "from" box for the phone's own position. */
    private static final String[] OWN_LOCATION = {
            "your location", "my location", "current location",
            "המיקום שלך", "המיקום שלי", "המיקום הנוכחי", "מיקומך", "מיקום נוכחי",
    };

    private static final Map<Integer, String> ID_NAMES = new HashMap<>();
    private static final WeakHashMap<View, Drawable> DECORATED = new WeakHashMap<>();
    private static boolean loggedFound;
    private static boolean loggedMissing;

    private KavDirectionsButton() {
    }

    // ---- finding the boxes ----

    static final int NONE = 0, START = 1, END = 2, ACTION = 3;
    private static final String ACTION_TAG = KavButtonPatch.TAG_PREFIX + "-directions-button";

    /** Which box a view id name stands for. Package-private for tests. */
    static int kindOf(String idName) {
        if (idName == null || idName.isEmpty()) return NONE;
        String n = idName.toLowerCase(Locale.US);
        // Maps 26.50: the header's Share button; Options is the fallback neighbour.
        if (n.equals("directions_header_share_action_button")) return ACTION;
        if (n.equals("destination_textbox")) return END;
        if (n.equals("start_textbox") || n.equals("source_textbox") || n.equals("origin_textbox")) return START;
        // Maps 26.50: collapsed_querybox_destination_waypoint_text / .._source_waypoint_text.
        // Older builds: directions_endpoint_textbox / directions_startpoint_textbox.
        if (!n.contains("text")) return NONE; // the boxes' icons carry the same words
        boolean directions = n.contains("direction") || n.contains("waypoint") || n.contains("querybox");
        if (n.contains("endpoint") || n.contains("end_point")
                || (directions && n.contains("destination"))) {
            return END;
        }
        if (n.contains("startpoint") || n.contains("start_point")
                || (directions && (n.contains("origin") || n.contains("source")))) {
            return START;
        }
        return NONE;
    }

    /** True for the directions header's Share button and anything inside or just around it. */
    static boolean isInDirectionsHeader(View view) {
        Object v = view;
        for (int depth = 0; depth < 5 && v instanceof View; depth++) {
            int kind = kindOf(idName((View) v));
            if (kind == ACTION) return true;
            if (v instanceof ViewGroup && holdsAction((ViewGroup) v)) return true;
            v = ((View) v).getParent();
        }
        return false;
    }

    /** A direct child that is the header's Share button. */
    private static boolean holdsAction(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            if (kindOf(idName(group.getChildAt(i))) == ACTION) return true;
        }
        return false;
    }

    private static String idName(View view) {
        int id = view.getId();
        if (id == View.NO_ID || (id >>> 24) == 0) return "";
        String name = ID_NAMES.get(id);
        if (name == null) {
            try {
                name = view.getResources().getResourceEntryName(id);
            } catch (Throwable ignored) {
                name = "";
            }
            ID_NAMES.put(id, name);
        }
        return name;
    }

    /** found[kind] gets the first shown view of each kind. */
    private static void find(View view, View[] found) {
        if (view.getVisibility() != View.VISIBLE) return;
        int kind = kindOf(idName(view));
        if (kind != NONE && view.getWidth() > 0 && view.getHeight() > 0) {
            if (found[kind] == null) found[kind] = view;
            return; // a box's own children are not other boxes
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                find(group.getChildAt(i), found);
            }
        }
    }

    /**
     * The text of the first box of this kind that has any, shown or not: the header keeps
     * a folded and an unfolded form, and the one out of sight still names the place.
     */
    private static String findText(View view, int kind) {
        if (kindOf(idName(view)) == kind) {
            String text = textOf(view);
            if (text != null) return text;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                String text = findText(group.getChildAt(i), kind);
                if (text != null) return text;
            }
        }
        return null;
    }

    /** The text shown in a box: its own, or that of the first text view inside it. */
    static String textOf(View view) {
        if (view == null) return null;
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && text.toString().trim().length() > 0) return text.toString().trim();
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                String text = textOf(group.getChildAt(i));
                if (text != null) return text;
            }
        }
        return null;
    }

    // ---- drawing ----

    /** Called on the main thread after layout changes, throttled by the caller. */
    static void scan(Activity activity) {
        if (KavDiagnostics.directionsOff) return;
        try {
            View decor = activity.getWindow().getDecorView();
            final View[] found = new View[4];
            find(decor, found);
            if (found[ACTION] != null) {
                KavDiagnostics.count("saw directions header");
                LimeParking.onDirections(activity, decor);
            } else {
                LimeParking.hideChip();
            }
            if (found[ACTION] != null && addToHeader(found[ACTION], decor)) return;
            final View end = found[END];
            if (end == null) {
                if (!loggedMissing && found[START] != null) {
                    loggedMissing = true;
                    Log.w(TAG, "directions: start box found but no destination box");
                }
                return;
            }
            if (!loggedFound) {
                loggedFound = true;
                Log.i(TAG, "directions: destination box " + end.getClass().getName()
                        + " #" + idName(end) + ", start box "
                        + (found[START] == null ? "none" : "#" + idName(found[START])));
            }
            decorate(end, decor);
        } catch (Throwable t) {
            Log.e(TAG, "directions scan failed", t);
        }
    }

    /** A real button beside the header's Share button. False when the row cannot take one. */
    private static boolean addToHeader(View share, final View decor) {
        return KavButtonPatch.inject(share, ACTION_TAG, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFrom(decor, v.getContext().getApplicationContext());
            }
        });
    }

    /** The first shown view whose id goes by this name, or null. */
    static View findNamed(View view, String name) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (name.equals(idName(view))) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View hit = findNamed(group.getChildAt(i), name);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** The route's destination as the header names it, else the place last opened. */
    static String destText(View decor) {
        String dest = findText(decor, END);
        return dest != null ? dest : KavButtonPatch.lastPlaceName();
    }

    /** Coordinates for a place name. Not for the main thread: it may ask the geocoder. */
    static double[] locate(Context ctx, String name) {
        if (name == null) return null;
        double[] at = KavButtonPatch.lastPlaceIfNamed(name);
        return at != null ? at : geocode(ctx, name);
    }

    /** Reads the trip off the header and opens it in Kav. */
    private static void openFrom(View decor, Context ctx) {
        try {
            String dest = findText(decor, END);
            String start = findText(decor, START);
            // No readable box: the place last opened in Maps is what directions were asked for.
            if (dest == null) dest = KavButtonPatch.lastPlaceName();
            open(ctx, dest, start);
        } catch (Throwable t) {
            Log.e(TAG, "directions open failed", t);
        }
    }

    /** Where the icon sits inside a box of the given size. Package-private for tests. */
    static Rect iconBounds(int width, int height, boolean rtl) {
        int size = Math.round(height * 0.62f);
        int margin = (height - size) / 2;
        int top = margin;
        int left = rtl ? margin : width - margin - size;
        return new Rect(left, top, left + size, top + size);
    }

    private static void decorate(final View end, final View decor) {
        boolean rtl = end.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        Rect bounds = iconBounds(end.getWidth(), end.getHeight(), rtl);
        Drawable icon = DECORATED.get(end);
        if (icon == null) {
            icon = KavButtonPatch.kavIcon(end.getContext()).mutate();
            icon.setBounds(bounds);
            end.getOverlay().add(icon);
            DECORATED.put(end, icon);
            if (end instanceof TextView) {
                // Keep the place name from running under the icon.
                end.setPaddingRelative(end.getPaddingStart(), end.getPaddingTop(),
                        end.getPaddingEnd() + bounds.width() + bounds.top, end.getPaddingBottom());
            }
            end.setOnTouchListener(new IconTouch(decor));
            KavDiagnostics.count("drawn on destination box");
            Log.i(TAG, "directions: Kav button drawn on the destination box");
        } else if (!icon.getBounds().equals(bounds)) {
            icon.setBounds(bounds);
            end.invalidate();
        }
    }

    /** Takes the taps that land on the icon; every other touch goes to Maps untouched. */
    private static final class IconTouch implements View.OnTouchListener {
        private final View decor;
        private boolean onIcon;

        IconTouch(View decor) {
            this.decor = decor;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            try {
                Drawable icon = DECORATED.get(v);
                if (icon == null) return false;
                Rect r = new Rect(icon.getBounds());
                int slop = r.top; // the margin around the icon counts as the icon
                r.inset(-slop, -slop);
                boolean inside = r.contains((int) event.getX(), (int) event.getY());
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        onIcon = inside;
                        return onIcon;
                    case MotionEvent.ACTION_UP:
                        if (onIcon) {
                            onIcon = false;
                            if (inside) clicked(v);
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_CANCEL:
                        boolean was = onIcon;
                        onIcon = false;
                        return was;
                    default:
                        return onIcon;
                }
            } catch (Throwable t) {
                Log.e(TAG, "directions touch failed", t);
                return false;
            }
        }

        private void clicked(View end) {
            openFrom(decor, end.getContext().getApplicationContext());
        }
    }

    // ---- opening Kav ----

    static boolean isOwnLocation(String text) {
        if (text == null) return true;
        String t = text.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return true;
        for (String own : OWN_LOCATION) {
            if (t.equals(own)) return true;
        }
        return false;
    }

    /** True when the two names are the same place name, give or take the address after it. */
    static boolean sameName(String a, String b) {
        if (a == null || b == null) return false;
        String x = a.trim().toLowerCase(Locale.ROOT);
        String y = b.trim().toLowerCase(Locale.ROOT);
        if (x.isEmpty() || y.isEmpty()) return false;
        return x.equals(y) || (x.length() >= 4 && y.startsWith(x)) || (y.length() >= 4 && x.startsWith(y));
    }

    private static void open(final Context ctx, final String dest, final String start) {
        if (dest == null) {
            Toast.makeText(ctx, "Kav: no destination to open", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // The place last opened in Maps has exact coordinates; use them when it is this one.
                    double[] destAt = KavButtonPatch.lastPlaceIfNamed(dest);
                    if (destAt == null) destAt = geocode(ctx, dest);
                    final double[] to = destAt;
                    double[] from = null;
                    if (!isOwnLocation(start)) {
                        from = KavButtonPatch.lastPlaceIfNamed(start);
                        if (from == null) from = geocode(ctx, start);
                    }
                    final double[] origin = from;
                    KavButtonPatch.MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (to == null) {
                                Toast.makeText(ctx, "Kav: couldn't place \"" + dest + "\" on the map",
                                        Toast.LENGTH_LONG).show();
                                return;
                            }
                            KavButtonPatch.launchKav(ctx, to[0], to[1], dest,
                                    origin, origin == null ? null : start);
                        }
                    });
                } catch (Throwable t) {
                    Log.e(TAG, "directions open failed", t);
                }
            }
        }, "gigimaps-kav").start();
    }

    /** A look-up that hangs must not keep Kav from opening. */
    private static final long GEOCODE_WAIT_MS = 5000;

    private static double[] geocode(final Context ctx, final String name) {
        final double[][] out = new double[1][];
        Thread lookup = new Thread(new Runnable() {
            @Override
            public void run() {
                out[0] = geocodeNow(ctx, name);
            }
        }, "gigimaps-geocode");
        lookup.setDaemon(true);
        lookup.start();
        try {
            lookup.join(GEOCODE_WAIT_MS);
        } catch (InterruptedException ignored) {
        }
        if (lookup.isAlive()) Log.w(TAG, "geocoding \"" + name + "\" took too long");
        return out[0];
    }

    private static double[] geocodeNow(Context ctx, String name) {
        try {
            if (!Geocoder.isPresent()) return null;
            Geocoder geocoder = new Geocoder(ctx, Locale.getDefault());
            List<Address> hits = geocoder.getFromLocationName(name, 1, IL_SOUTH, IL_WEST, IL_NORTH, IL_EAST);
            if (hits == null || hits.isEmpty()) hits = geocoder.getFromLocationName(name, 1);
            if (hits == null || hits.isEmpty()) return null;
            Address a = hits.get(0);
            if (!a.hasLatitude() || !a.hasLongitude()) return null;
            Log.d(TAG, "geocoded \"" + name + "\" to " + a.getLatitude() + "," + a.getLongitude());
            return new double[]{a.getLatitude(), a.getLongitude()};
        } catch (Throwable t) {
            Log.w(TAG, "geocoding \"" + name + "\" failed: " + t);
            return null;
        }
    }
}
