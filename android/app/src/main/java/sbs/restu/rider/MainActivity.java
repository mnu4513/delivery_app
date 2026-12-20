package sbs.restu.rider;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import org.json.JSONArray;

public class MainActivity extends BridgeActivity {
    static final String EXTRA_URL = "sbs.restu.rider.URL";
    private static final int ASK_NOTIFICATIONS = 7;
    private static final int ASK_LOCATION = 8;
    private static final long SESSION_CHECK_MS = 4000;

    private static volatile boolean visible;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean askedThisRun;
    private boolean askingNotifications;
    private boolean locationWanted;

    // While the app is on screen the page itself chimes, so the alert service stays quiet.
    static boolean isVisible() {
        return visible;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        RiderAlertService.createChannels(this);

        handleBack();

        WebSettings settings = getBridge().getWebView().getSettings();
        // The rider page plays a chime when a new delivery request arrives over the socket.
        // A WebView blocks sound that doesn't follow a tap, so allow it here.
        settings.setMediaPlaybackRequiresUserGesture(false);
        // The rider page calls this to share the rider's position while they carry an order.
        getBridge().getWebView().addJavascriptInterface(new RiderBridge(), "RestuRider");

        openFromAlert(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openFromAlert(intent);
    }

    // Tapping a delivery alert opens that order.
    private void openFromAlert(Intent intent) {
        String url = intent == null ? null : intent.getStringExtra(EXTRA_URL);
        if (url != null && url.startsWith(RiderAlertService.SITE + "/delivery/")) {
            intent.removeExtra(EXTRA_URL);
            getBridge().getWebView().loadUrl(url);
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        visible = true;
        // Opening the app turns alerts back on if the rider switched them off.
        RiderSession.setPaused(this, false);
        RiderAlertService.start(this);
        handler.post(checkSession);
        // Back from the app's settings with location now allowed: start sharing.
        if ("denied".equals(RiderLocation.state()) && RiderLocation.permitted(this)) {
            RiderLocation.setState("waiting");
            RiderAlertService.shareLocation(this);
        }
    }

    @Override
    public void onStop() {
        visible = false;
        handler.removeCallbacks(checkSession);
        syncSession();
        super.onStop();
    }

    private final Runnable checkSession = new Runnable() {
        @Override
        public void run() {
            syncSession();
            handler.postDelayed(this, SESSION_CHECK_MS);
        }
    };

    // The site keeps the signed-in session in localStorage. Copy a rider's token for the alert
    // service, and stop alerts when they sign out or a non-rider account is signed in.
    private static final String SESSION_JS =
        "(function(){try{var s=JSON.parse(localStorage.getItem('restu.session')||'null');"
            + "if(!s||!s.token||!s.user)return '';"
            + "return s.user.role==='delivery'?s.token+'|'+s.user._id:'-';}catch(e){return ''}})()";

    private void syncSession() {
        WebView webView = getBridge().getWebView();
        String url = webView.getUrl();
        // The offline page has its own (empty) storage: only read the session on the site itself.
        if (url == null || !url.startsWith(RiderAlertService.SITE)) return;
        webView.evaluateJavascript(SESSION_JS, raw -> {
            String value;
            try {
                value = new JSONArray("[" + raw + "]").optString(0, "");
            } catch (Exception e) {
                return;
            }
            int bar = value.indexOf('|');
            if (bar > 0) {
                // A changed session makes the running service reconnect with the new token.
                if (RiderSession.save(this, value.substring(0, bar), value.substring(bar + 1)) || !RiderAlertService.isRunning()) {
                    RiderAlertService.start(this);
                }
                if (visible) askForAlerts();
            } else if (RiderSession.signedIn(this)) {
                RiderSession.clear(this);
                RiderAlertService.stop(this);
            }
        });
    }

    // Once a rider is signed in: allow notifications, then let alerts run in the background.
    private void askForAlerts() {
        if (askedThisRun) return;
        askedThisRun = true;
        if (Build.VERSION.SDK_INT >= 33
            && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askingNotifications = true;
            ActivityCompat.requestPermissions(this, new String[] { Manifest.permission.POST_NOTIFICATIONS }, ASK_NOTIFICATIONS);
            return;
        }
        askBatteryOnce();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == ASK_NOTIFICATIONS) {
            askingNotifications = false;
            // The page asked for location while the notification question was on screen.
            if (locationWanted) startLocation();
            else askBatteryOnce();
        }
        if (requestCode == ASK_LOCATION) {
            locationWanted = false;
            if (RiderLocation.permitted(this)) {
                RiderAlertService.shareLocation(this);
            } else {
                RiderLocation.setState("denied");
            }
        }
    }

    // Asks for location the first time; after a "Don't allow" the system dialog no longer
    // shows, so the app's settings page opens instead.
    private void startLocation() {
        if (RiderLocation.permitted(this)) {
            locationWanted = false;
            RiderAlertService.shareLocation(this);
            return;
        }
        if (askingNotifications) {
            locationWanted = true;
            return;
        }
        SharedPreferences prefs = getSharedPreferences("rider_app", MODE_PRIVATE);
        boolean askedBefore = prefs.getBoolean("askedLocation", false);
        if (askedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.ACCESS_FINE_LOCATION)) {
            if (!"denied".equals(RiderLocation.state())) {
                RiderLocation.setState("denied"); // say so on the page first; the button opens settings
            } else {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            }
            return;
        }
        prefs.edit().putBoolean("askedLocation", true).apply();
        locationWanted = true;
        RiderLocation.setState("waiting");
        ActivityCompat.requestPermissions(this, new String[] { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, ASK_LOCATION);
    }

    // Called from the rider page (on a WebView thread). Acts only for the restaurant's own site.
    private class RiderBridge {
        private void onSite(Runnable r) {
            runOnUiThread(() -> {
                String url = getBridge().getWebView().getUrl();
                if (url != null && url.startsWith(RiderAlertService.SITE + "/")) r.run();
            });
        }

        @JavascriptInterface
        public void shareLocation() {
            onSite(() -> {
                // The page asks again every time it loads: don't reopen settings unasked.
                if ("denied".equals(RiderLocation.state()) && !RiderLocation.permitted(MainActivity.this)) return;
                startLocation();
            });
        }

        @JavascriptInterface
        public void allowLocation() {
            onSite(MainActivity.this::startLocation);
        }

        @JavascriptInterface
        public String locationState() {
            if (!RiderLocation.permitted(MainActivity.this) && "denied".equals(RiderLocation.state())) return "denied";
            return RiderLocation.state();
        }

        @JavascriptInterface
        public void openLocationSettings() {
            onSite(() -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        }
    }

    // Battery saving can pause the alert connection while the phone sleeps. Ask once to exempt the app.
    @SuppressLint("BatteryLife")
    private void askBatteryOnce() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        SharedPreferences prefs = getSharedPreferences("rider_app", MODE_PRIVATE);
        if (prefs.getBoolean("askedBattery", false)) return;
        prefs.edit().putBoolean("askedBattery", true).apply();
        new AlertDialog.Builder(this)
            .setTitle("Get alerts when the phone sleeps")
            .setMessage("So new delivery requests ring even with the screen off, let Restu Rider run without battery restrictions.")
            .setPositiveButton("Allow", (d, w) -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                } catch (RuntimeException e) {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            })
            .setNegativeButton("Not now", null)
            .show();
    }

    // Back closes an open sheet or dialog first (the site closes them on Escape), then goes
    // back a page, and only leaves the app from the first page.
    private static final String CLOSE_DIALOG_JS =
        "(function(){if(!document.querySelector('[role=dialog][aria-modal=true]'))return false;"
            + "window.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}));return true;})()";

    private void handleBack() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView webView = getBridge().getWebView();
                webView.evaluateJavascript(CLOSE_DIALOG_JS, closed -> {
                    if ("true".equals(closed)) return;
                    if (webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        setEnabled(false);
                        getOnBackPressedDispatcher().onBackPressed();
                        setEnabled(true);
                    }
                });
            }
        });
    }
}
