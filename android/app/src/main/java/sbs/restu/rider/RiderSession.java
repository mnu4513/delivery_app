package sbs.restu.rider;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// The signed-in rider, as the alert service needs it when the app itself is closed.
// The site keeps the session in the WebView's localStorage; MainActivity copies it here.
final class RiderSession {
    private static final String PREFS = "rider_alerts";
    private static final String TOKEN = "token";
    private static final String USER_ID = "userId";
    private static final String PAUSED = "paused";
    private static final String SEEN = "seen";
    private static final int SEEN_LIMIT = 300;

    private RiderSession() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String token(Context c) {
        return prefs(c).getString(TOKEN, null);
    }

    static String userId(Context c) {
        return prefs(c).getString(USER_ID, null);
    }

    static boolean signedIn(Context c) {
        return token(c) != null && userId(c) != null;
    }

    // Returns true when the session changed.
    static boolean save(Context c, String token, String userId) {
        if (token != null && token.equals(token(c)) && userId != null && userId.equals(userId(c))) return false;
        prefs(c).edit().putString(TOKEN, token).putString(USER_ID, userId).apply();
        return true;
    }

    static void clear(Context c) {
        prefs(c).edit().remove(TOKEN).remove(USER_ID).apply();
    }

    // The rider turned alerts off from the notification. Opening the app turns them back on.
    static boolean paused(Context c) {
        return prefs(c).getBoolean(PAUSED, false);
    }

    static void setPaused(Context c, boolean paused) {
        prefs(c).edit().putBoolean(PAUSED, paused).apply();
    }

    // Each alert is shown once: the same assignment can arrive over the socket and again
    // from the catch-up fetch after a reconnect.
    static synchronized boolean firstTime(Context c, String key) {
        String all = prefs(c).getString(SEEN, "");
        List<String> keys = new ArrayList<>(Arrays.asList(all.isEmpty() ? new String[0] : all.split("\n")));
        if (keys.contains(key)) return false;
        keys.add(key);
        while (keys.size() > SEEN_LIMIT) keys.remove(0);
        prefs(c).edit().putString(SEEN, String.join("\n", keys)).apply();
        return true;
    }
}
