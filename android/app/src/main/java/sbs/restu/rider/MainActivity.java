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
    private static final long SESSION_CHECK_MS = 4000;

    private static volatile boolean visible;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean askedThisRun;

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
            ActivityCompat.requestPermissions(this, new String[] { Manifest.permission.POST_NOTIFICATIONS }, ASK_NOTIFICATIONS);
            return;
        }
        askBatteryOnce();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == ASK_NOTIFICATIONS) askBatteryOnce();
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
