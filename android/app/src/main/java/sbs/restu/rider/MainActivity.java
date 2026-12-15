package sbs.restu.rider;

import android.os.Bundle;
import android.webkit.WebSettings;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);

        WebSettings settings = getBridge().getWebView().getSettings();
        // The rider page plays a chime when a new delivery request arrives over the socket.
        // A WebView blocks sound that doesn't follow a tap, so allow it here.
        settings.setMediaPlaybackRequiresUserGesture(false);
    }
}
