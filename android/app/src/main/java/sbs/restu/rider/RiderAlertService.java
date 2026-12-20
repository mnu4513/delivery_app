package sbs.restu.rider;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import io.socket.client.IO;
import io.socket.client.Socket;
import io.socket.engineio.client.transports.WebSocket;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

// Keeps a live connection to the restaurant's server while the rider is signed in, so a new
// delivery request rings the phone even when the app is closed or the screen is off.
// It is a foreground service: Android shows its quiet "alerts are on" notification for as
// long as it runs, and keeps it alive (START_STICKY, restarted after a reboot).
public class RiderAlertService extends Service {
    private static final String TAG = "RiderAlerts";
    static final String API = "https://restu-be.onrender.com";
    static final String SITE = "https://www.restu.sbs";

    static final String ACTION_STOP = "sbs.restu.rider.STOP_ALERTS";
    static final String ACTION_SHARE_LOCATION = "sbs.restu.rider.SHARE_LOCATION";
    static final String CHANNEL_REQUESTS = "delivery_requests";
    static final String CHANNEL_UPDATES = "order_updates";
    static final String CHANNEL_SERVICE = "alerts_status";
    private static final int SERVICE_NOTIFICATION = 1;

    private static volatile boolean running;
    private Socket socket;
    private String connectedToken;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // Location goes out on its own thread, so a slow catch-up fetch never holds it back.
    private final ExecutorService locationIo = Executors.newSingleThreadExecutor();
    private RiderLocation location;

    // Starts the service if the rider is signed in and hasn't turned alerts off.
    static void start(Context c) {
        if (!RiderSession.signedIn(c) || RiderSession.paused(c)) return;
        try {
            ContextCompat.startForegroundService(c, new Intent(c, RiderAlertService.class));
        } catch (RuntimeException e) {
            // Android refuses a foreground service started from the background in some states;
            // it starts again the next time the app opens.
            Log.w(TAG, "could not start alerts", e);
        }
    }

    // The rider page asks for this while the rider carries an order. Called with the app on
    // screen, which Android requires before a service may use location.
    static void shareLocation(Context c) {
        if (!RiderSession.signedIn(c)) return;
        try {
            ContextCompat.startForegroundService(c, new Intent(c, RiderAlertService.class).setAction(ACTION_SHARE_LOCATION));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not start location sharing", e);
        }
    }

    static boolean isRunning() {
        return running;
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, RiderAlertService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        createChannels(this);
        location = new RiderLocation(this, locationIo, this::goForeground);
    }

    // The service's type and notification follow whether it is sharing location right now.
    private boolean goForeground() {
        boolean sharing = location != null && location.isRunning();
        int type = 0;
        if (Build.VERSION.SDK_INT >= 34) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (sharing) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        } else if (Build.VERSION.SDK_INT >= 29 && sharing) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        }
        try {
            ServiceCompat.startForeground(this, SERVICE_NOTIFICATION, serviceNotification(sharing), type);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "could not go foreground", e);
            return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            RiderSession.setPaused(this, true);
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean share = intent != null && ACTION_SHARE_LOCATION.equals(intent.getAction());
        if (share && RiderLocation.permitted(this)) location.start();
        if (!goForeground()) {
            // Android can refuse when restarting the service in the background. Opening the app starts it again.
            if (location.isRunning()) {
                location.stop();
                if (goForeground()) return START_STICKY;
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        String token = RiderSession.token(this);
        if (token == null || (RiderSession.paused(this) && !location.isRunning())) {
            location.stop();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (socket == null || !token.equals(connectedToken)) connect(token);
        return START_STICKY;
    }

    private void connect(String token) {
        disconnect();
        connectedToken = token;
        IO.Options options = IO.Options.builder()
            .setAuth(Collections.singletonMap("token", token))
            .setTransports(new String[] { WebSocket.NAME })
            .setReconnection(true)
            .setReconnectionDelay(2000)
            .setReconnectionDelayMax(20000)
            .build();
        socket = IO.socket(URI.create(API), options);
        socket.on(Socket.EVENT_CONNECT, args -> io.execute(this::catchUp));
        socket.on(Socket.EVENT_CONNECT_ERROR, args -> {
            String why = args.length > 0 ? String.valueOf(args[0]) : "";
            Log.w(TAG, "connect error " + why);
            // The server rejects an expired or signed-out session. The socket won't retry that,
            // so stop until the rider signs in again in the app.
            if (why.contains("unauthorized")) {
                RiderSession.clear(this);
                stopSelf();
            }
        });
        socket.on("orderUpdated", args -> onOrder(args));
        socket.on("orderCreated", args -> onOrder(args));
        socket.on("orderRemoved", args -> {
            JSONObject o = args.length > 0 && args[0] instanceof JSONObject ? (JSONObject) args[0] : null;
            if (o != null) NotificationManagerCompat.from(this).cancel(notificationId(o.optString("_id")));
        });
        socket.connect();
    }

    private void disconnect() {
        if (socket != null) {
            socket.off();
            socket.disconnect();
            socket = null;
        }
    }

    private void onOrder(Object[] args) {
        if (args.length > 0 && args[0] instanceof JSONObject) handle((JSONObject) args[0]);
    }

    // After a (re)connect, pick up any request assigned while the phone was offline.
    private void catchUp() {
        String token = RiderSession.token(this);
        if (token == null) return;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(API + "/api/delivery/orders?scope=active").openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            if (conn.getResponseCode() != 200) return;
            StringBuilder body = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) body.append(line);
            }
            JSONArray orders = new JSONObject(body.toString()).optJSONArray("orders");
            if (orders == null) return;
            for (int i = 0; i < orders.length(); i++) handle(orders.getJSONObject(i));
        } catch (Exception e) {
            Log.w(TAG, "catch-up failed", e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void handle(JSONObject order) {
        String me = RiderSession.userId(this);
        JSONObject rider = order.optJSONObject("deliveryPerson");
        String id = order.optString("_id");
        if (me == null || id.isEmpty()) return;
        boolean mine = rider != null && me.equals(rider.optString("_id"));
        int nid = notificationId(id);

        if (!mine) {
            NotificationManagerCompat.from(this).cancel(nid);
            return;
        }
        String delivery = order.optString("deliveryStatus");
        if ("Cancelled".equals(order.optString("status"))) {
            if (RiderSession.firstTime(this, id + ":cancelled") && !MainActivity.isVisible()) {
                notify(nid, CHANNEL_UPDATES, "Order #" + shortId(id) + " was cancelled", "Don't pick it up or deliver it.", id);
            }
            return;
        }
        if ("Assigned".equals(delivery)) {
            String key = id + ":" + order.optString("deliveryAssignedAt");
            if (!RiderSession.firstTime(this, key) || MainActivity.isVisible()) return;
            notify(nid, CHANNEL_REQUESTS, "New delivery request · #" + shortId(id), requestText(order), id);
        } else {
            // Accepted, declined or moved on: the request alert has done its job.
            NotificationManagerCompat.from(this).cancel(nid);
        }
    }

    private static String requestText(JSONObject order) {
        StringBuilder s = new StringBuilder();
        double total = order.optDouble("totalPrice", 0);
        String amount = "₹" + (total == Math.rint(total) ? String.valueOf((long) total) : String.format(Locale.ROOT, "%.2f", total));
        s.append("cod".equals(order.optString("paymentMethod")) ? "Collect " + amount : "Prepaid " + amount);
        JSONObject user = order.optJSONObject("user");
        if (user != null && !user.optString("name").isEmpty()) s.append(" · ").append(user.optString("name"));
        JSONObject a = order.optJSONObject("deliveryAddress");
        if (a != null) {
            String place = a.optString("addressLine");
            if (!a.optString("city").isEmpty()) place = place.isEmpty() ? a.optString("city") : place + ", " + a.optString("city");
            if (!place.isEmpty()) s.append("\n").append(place);
        }
        s.append("\nOpen to accept or decline.");
        return s.toString();
    }

    private void notify(int nid, String channel, String title, String text, String orderId) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return;
        Intent open = new Intent(this, MainActivity.class)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(MainActivity.EXTRA_URL, SITE + "/delivery/orders/" + orderId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, nid, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_rider)
            .setColor(0xFFB08442)
            .setContentTitle(title)
            .setContentText(text.split("\n")[0])
            .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build();
        try {
            NotificationManagerCompat.from(this).notify(nid, n);
        } catch (SecurityException e) {
            Log.w(TAG, "notification permission missing", e);
        }
    }

    private Notification serviceNotification(boolean sharing) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent off = PendingIntent.getService(
            this, 1, new Intent(this, RiderAlertService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_rider)
            .setColor(0xFFB08442)
            .setContentTitle(sharing ? "Sharing your location" : "Delivery alerts are on")
            .setContentText(sharing ? "The customer can follow you on a map until you deliver." : "New requests ring even with the app closed.")
            .setStyle(new NotificationCompat.BigTextStyle().bigText(sharing
                ? "The customer can follow you on a map until you mark the order delivered. New requests still ring."
                : "New requests ring even with the app closed. If you pause alerts, they come back when you open the app."))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(tap)
            .addAction(0, "Pause alerts", off)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build();
    }

    static void createChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        AudioAttributes alarm = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();

        NotificationChannel requests = new NotificationChannel(CHANNEL_REQUESTS, "New delivery requests", NotificationManager.IMPORTANCE_HIGH);
        requests.setDescription("Rings when the restaurant assigns you a delivery");
        requests.enableVibration(true);
        requests.setVibrationPattern(new long[] { 0, 500, 250, 500, 250, 500 });
        requests.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), alarm);
        requests.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

        NotificationChannel updates = new NotificationChannel(CHANNEL_UPDATES, "Order changes", NotificationManager.IMPORTANCE_HIGH);
        updates.setDescription("An order you're delivering was cancelled");

        NotificationChannel service = new NotificationChannel(CHANNEL_SERVICE, "Alerts are on", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("The quiet notification that keeps delivery alerts running");
        service.setShowBadge(false);

        nm.createNotificationChannel(requests);
        nm.createNotificationChannel(updates);
        nm.createNotificationChannel(service);
        nm.deleteNotificationChannel("alerts_on"); // test builds used a hidden (minimum importance) channel
    }

    private static int notificationId(String orderId) {
        return 1000 + (orderId.hashCode() & 0x7fffffff) % 1000000;
    }

    private static String shortId(String id) {
        return id.length() <= 6 ? id.toUpperCase(Locale.ROOT) : id.substring(id.length() - 6).toUpperCase(Locale.ROOT);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (location != null) location.stop();
        disconnect();
        io.shutdownNow();
        locationIo.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
