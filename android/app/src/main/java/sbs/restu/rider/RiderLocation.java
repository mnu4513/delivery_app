package sbs.restu.rider;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.core.content.ContextCompat;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;

// Sends the rider's position to the server while they carry an order, so the customer can
// follow them on a map. It runs inside RiderAlertService, so it keeps going while the rider
// navigates in Maps or the screen is off. The server says when to stop: its answer has
// sharing:false once no order is picked up or out for delivery.
final class RiderLocation implements LocationListener {
    private static final String TAG = "RiderLocation";
    private static final long FIX_MS = 5000;
    private static final long SEND_GAP_MS = 10000;
    // A network fix is rougher than GPS: use it only when GPS has been quiet for this long.
    private static final long GPS_FRESH_MS = 30000;
    // A rider who forgot to mark the order delivered: stop after this, at the latest.
    private static final long MAX_MS = 4 * 60 * 60 * 1000L;

    interface Listener {
        void onStopped();
    }

    // What the rider page shows: idle | waiting | sharing | gps-off | denied
    private static volatile String state = "idle";

    private final Context context;
    private final ExecutorService io;
    private final Listener listener;
    private LocationManager manager;
    private boolean running;
    private long startedAt;
    private long lastSent;
    private long lastGps;

    RiderLocation(Context context, ExecutorService io, Listener listener) {
        this.context = context.getApplicationContext();
        this.io = io;
        this.listener = listener;
    }

    static String state() {
        return state;
    }

    static void setState(String s) {
        state = s;
    }

    static boolean permitted(Context c) {
        return ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    boolean isRunning() {
        return running;
    }

    @SuppressLint("MissingPermission")
    void start() {
        if (!permitted(context)) {
            state = "denied";
            return;
        }
        startedAt = SystemClock.elapsedRealtime();
        if (running) return;
        manager = context.getSystemService(LocationManager.class);
        if (manager == null) return;
        running = true;
        boolean any = false;
        for (String provider : new String[] { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER }) {
            if (!manager.getAllProviders().contains(provider)) continue;
            try {
                manager.requestLocationUpdates(provider, FIX_MS, 0, this, Looper.getMainLooper());
                any |= manager.isProviderEnabled(provider);
            } catch (RuntimeException e) {
                Log.w(TAG, "no updates from " + provider, e);
            }
        }
        state = any ? "waiting" : "gps-off";
        // Send the last known spot straight away, so the map has something to show.
        Location last = null;
        for (String provider : new String[] { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER }) {
            try {
                Location l = manager.getLastKnownLocation(provider);
                if (l != null && (last == null || l.getTime() > last.getTime())) last = l;
            } catch (RuntimeException ignored) {
                // that provider isn't there
            }
        }
        if (last != null && System.currentTimeMillis() - last.getTime() < 2 * 60 * 1000) onLocationChanged(last);
    }

    void stop() {
        if (!running) return;
        running = false;
        if (manager != null) manager.removeUpdates(this);
        state = "idle";
    }

    @Override
    public void onLocationChanged(Location location) {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        if (now - startedAt > MAX_MS) {
            stopAndTell();
            return;
        }
        boolean gps = LocationManager.GPS_PROVIDER.equals(location.getProvider());
        if (gps) lastGps = now;
        else if (lastGps > 0 && now - lastGps < GPS_FRESH_MS) return;
        if (now - lastSent < SEND_GAP_MS) return;
        lastSent = now;
        final double lat = location.getLatitude();
        final double lng = location.getLongitude();
        final Float accuracy = location.hasAccuracy() ? location.getAccuracy() : null;
        final Float heading = location.hasBearing() ? location.getBearing() : null;
        io.execute(() -> send(lat, lng, accuracy, heading));
    }

    private void send(double lat, double lng, Float accuracy, Float heading) {
        String token = RiderSession.token(context);
        if (token == null) {
            stopAndTell();
            return;
        }
        HttpURLConnection conn = null;
        try {
            JSONObject body = new JSONObject().put("lat", lat).put("lng", lng);
            if (accuracy != null) body.put("accuracy", Math.round(accuracy));
            if (heading != null) body.put("heading", Math.round(heading));
            conn = (HttpURLConnection) new URL(RiderAlertService.API + "/api/delivery/location").openConnection();
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                stopAndTell();
                return;
            }
            if (code != 200) return; // a slow server or a bad fix: try again with the next one
            StringBuilder text = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) text.append(line);
            }
            JSONObject res = new JSONObject(text.toString());
            if (res.optBoolean("sharing", true)) {
                if (running) state = "sharing";
            } else {
                stopAndTell();
            }
        } catch (Exception e) {
            Log.w(TAG, "send failed", e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void stopAndTell() {
        new android.os.Handler(Looper.getMainLooper()).post(() -> {
            if (!running) return;
            stop();
            listener.onStopped();
        });
    }

    @Override
    public void onProviderEnabled(String provider) {
        if (running && "gps-off".equals(state)) state = "waiting";
    }

    @Override
    public void onProviderDisabled(String provider) {
        if (!running || manager == null) return;
        boolean any = false;
        for (String p : new String[] { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER }) {
            try {
                any |= manager.isProviderEnabled(p);
            } catch (RuntimeException ignored) {
                // that provider isn't there
            }
        }
        if (!any) state = "gps-off";
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}
}
