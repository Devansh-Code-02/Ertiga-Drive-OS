package com.ertiga.headunit;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ertiga Drive OS — Native Android Head Unit Host Activity
 * Built for zero lag, zero crashes, and rock-solid Wi-Fi, Bluetooth, GPS,
 * Audio, Brightness, App Drawer, and Home Launcher support on Android 8.0–15.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 2026;
    private static final String PREFS_NAME = "ertiga_headunit_prefs";

    private WebView webView;
    private Handler mainHandler;
    private ExecutorService bgExecutor;
    private SharedPreferences prefs;

    // System managers
    private WifiManager wifiManager;
    private ConnectivityManager connectivityManager;
    private BluetoothAdapter bluetoothAdapter;
    private LocationManager locationManager;
    private AudioManager audioManager;

    // Bluetooth profile proxies
    private BluetoothProfile a2dpProfile = null;
    private BluetoothProfile headsetProfile = null;

    // Live GPS & Trip telemetry
    private boolean gpsListening = false;
    private double lastLat = 0.0;
    private double lastLon = 0.0;
    private double lastAlt = 0.0;
    private float lastSpeedKmh = 0.0f;
    private float lastBearing = 0.0f;
    private float lastAccuracy = 0.0f;
    private long lastFixTime = 0L;
    private String lastProvider = "none";
    private int satsTotal = 0;
    private int satsUsed = 0;
    private boolean hasGpsFix = false;

    // Trip computer (persisted distance & max speed)
    private Location prevTripLoc = null;
    private double tripDistanceMeters = 0.0;
    private float tripMaxSpeedKmh = 0.0f;
    private long tripStartElapsedMs = 0L;
    private long tripMovingMs = 0L;
    private long lastMovingCheckMs = 0L;

    // Listeners & receivers
    private boolean receiversRegistered = false;
    private boolean networkCallbackRegistered = false;
    private GnssStatus.Callback gnssCallback = null;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private List<JSONObject> cachedWifiScans = new ArrayList<>();
    private boolean pageReady = false;
    private long lastPushMs = 0L;

    private final Runnable periodicStatusRunnable = new Runnable() {
        @Override
        public void run() {
            pushSystemState(false);
            mainHandler.postDelayed(this, 2000L);
        }
    };

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            lastLat = loc.getLatitude();
            lastLon = loc.getLongitude();
            lastAlt = loc.hasAltitude() ? loc.getAltitude() : lastAlt;
            lastAccuracy = loc.hasAccuracy() ? loc.getAccuracy() : 0.0f;
            lastBearing = loc.hasBearing() ? loc.getBearing() : lastBearing;
            lastProvider = loc.getProvider() != null ? loc.getProvider() : "gps";
            lastFixTime = System.currentTimeMillis();
            hasGpsFix = true;

            float speedKmh = 0.0f;
            if (loc.hasSpeed()) {
                speedKmh = loc.getSpeed() * 3.6f;
                // Filter GPS stationary jitter below 1.8 km/h
                if (speedKmh < 1.8f) speedKmh = 0.0f;
            }
            lastSpeedKmh = speedKmh;

            // Update trip computer cleanly
            long nowElapsed = SystemClock.elapsedRealtime();
            if (tripStartElapsedMs == 0L) {
                tripStartElapsedMs = nowElapsed;
            }
            if (prevTripLoc != null && loc.getAccuracy() <= 50.0f) {
                float d = prevTripLoc.distanceTo(loc);
                if (d >= 3.0f && d < 500.0f) {
                    tripDistanceMeters += d;
                    if (speedKmh > 3.0f && lastMovingCheckMs > 0L) {
                        tripMovingMs += Math.min(5000L, nowElapsed - lastMovingCheckMs);
                    }
                    prefs.edit().putFloat("trip_dist_m", (float) tripDistanceMeters).apply();
                }
            }
            lastMovingCheckMs = nowElapsed;
            if (speedKmh > tripMaxSpeedKmh && speedKmh < 240.0f) {
                tripMaxSpeedKmh = speedKmh;
                prefs.edit().putFloat("trip_max_kmh", tripMaxSpeedKmh).apply();
            }
            prevTripLoc = loc;

            // Throttle UI updates to max ~4 Hz for zero jank
            long now = SystemClock.uptimeMillis();
            if (now - lastPushMs >= 250L) {
                pushSystemState(false);
            }
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}

        @Override
        public void onProviderEnabled(String provider) {
            pushSystemState(true);
        }

        @Override
        public void onProviderDisabled(String provider) {
            pushSystemState(true);
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(action)) {
                bgExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        refreshWifiScanCache();
                        pushSystemState(true);
                    }
                });
                return;
            }
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action) ||
                    BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) ||
                    BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action) ||
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action) ||
                    WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action) ||
                    WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action) ||
                    "android.media.VOLUME_CHANGED_ACTION".equals(action) ||
                    LocationManager.PROVIDERS_CHANGED_ACTION.equals(action)) {
                pushSystemState(true);
            }
        }
    };

    private final BluetoothProfile.ServiceListener btProfileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProfile = proxy;
            } else if (profile == BluetoothProfile.HEADSET) {
                headsetProfile = proxy;
            }
            pushSystemState(true);
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dpProfile = null;
            } else if (profile == BluetoothProfile.HEADSET) {
                headsetProfile = null;
            }
            pushSystemState(true);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mainHandler = new Handler(Looper.getMainLooper());
        bgExecutor = Executors.newSingleThreadExecutor();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        tripDistanceMeters = prefs.getFloat("trip_dist_m", 0.0f);
        tripMaxSpeedKmh = prefs.getFloat("trip_max_kmh", 0.0f);

        // Fullscreen car display configuration
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        applyImmersiveMode();

        // Initialize Android system services safely
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            bluetoothAdapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable ignored) {
            bluetoothAdapter = null;
        }

        setupWebView();
        registerSystemListeners();
        initBluetoothProfiles();
        startGpsTracking();

        MediaListenerService.callback = new MediaListenerService.MediaListenerCallback() {
            @Override
            public void onMediaChanged() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        pushSystemState(true);
                    }
                });
            }
        };

        // Pre-warm app drawer cache off the main thread
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                AppHelper.getInstalledAppsJson(MainActivity.this, false);
            }
        });

        // Restore saved brightness if configured
        float savedBright = prefs.getFloat("screen_brightness", -1.0f);
        if (savedBright >= 0.05f && savedBright <= 1.0f) {
            applyScreenBrightness(savedBright);
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void setupWebView() {
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#070B14"));
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }

        webView.addJavascriptInterface(new ErtigaBridge(), "ErtigaNative");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                return true;
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                pushSystemState(true);
                bgExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        final String appsJson = AppHelper.getInstalledAppsJson(MainActivity.this, false);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                evalJs("window.__onNativeApps && window.__onNativeApps(" + appsJson + ")");
                            }
                        });
                    }
                });
            }
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void applyImmersiveMode() {
        try {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
            );
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
        startGpsTracking();
        MediaListenerService.pollActiveMediaSession(this);
        mainHandler.removeCallbacks(periodicStatusRunnable);
        mainHandler.postDelayed(periodicStatusRunnable, 600L);
        pushSystemState(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(periodicStatusRunnable);
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        stopGpsTracking();
        unregisterSystemListeners();
        closeBluetoothProfiles();
        MediaListenerService.callback = null;
        if (bgExecutor != null) {
            bgExecutor.shutdownNow();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // As a car head unit launcher, Back navigates to Dashboard instead of closing the screen
        evalJs("window.__onBackPressed && window.__onBackPressed()");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            startGpsTracking();
            initBluetoothProfiles();
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    refreshWifiScanCache();
                    pushSystemState(true);
                }
            });
        }
    }

    private void registerSystemListeners() {
        if (receiversRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.addAction(LocationManager.PROVIDERS_CHANGED_ACTION);
            filter.addAction("android.media.VOLUME_CHANGED_ACTION");

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(systemReceiver, filter);
            }
            receiversRegistered = true;
        } catch (Throwable ignored) {
        }

        if (connectivityManager != null && !networkCallbackRegistered) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build();
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        pushSystemState(true);
                    }

                    @Override
                    public void onLost(Network network) {
                        pushSystemState(true);
                    }
                };
                connectivityManager.registerNetworkCallback(req, networkCallback);
                networkCallbackRegistered = true;
            } catch (Throwable ignored) {
            }
        }
    }

    private void unregisterSystemListeners() {
        if (receiversRegistered) {
            try {
                unregisterReceiver(systemReceiver);
            } catch (Throwable ignored) {
            }
            receiversRegistered = false;
        }
        if (connectivityManager != null && networkCallbackRegistered && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {
            }
            networkCallbackRegistered = false;
        }
    }

    private void initBluetoothProfiles() {
        if (bluetoothAdapter == null) return;
        if (!hasBtConnectPermission()) return;
        try {
            if (a2dpProfile == null) {
                bluetoothAdapter.getProfileProxy(this, btProfileListener, BluetoothProfile.A2DP);
            }
            if (headsetProfile == null) {
                bluetoothAdapter.getProfileProxy(this, btProfileListener, BluetoothProfile.HEADSET);
            }
        } catch (Throwable ignored) {
        }
    }

    private void closeBluetoothProfiles() {
        if (bluetoothAdapter == null) return;
        try {
            if (a2dpProfile != null) {
                bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, a2dpProfile);
                a2dpProfile = null;
            }
            if (headsetProfile != null) {
                bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProfile);
                headsetProfile = null;
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    private void startGpsTracking() {
        if (locationManager == null || gpsListening) return;
        if (!hasLocationPermission()) return;
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER, 400L, 0.5f, locationListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER, 2500L, 5.0f, locationListener, Looper.getMainLooper());
            }
            // Seed last known location immediately for instant UI responsiveness
            Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) {
                last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            }
            if (last != null && !hasGpsFix) {
                lastLat = last.getLatitude();
                lastLon = last.getLongitude();
                lastAlt = last.hasAltitude() ? last.getAltitude() : 0.0;
                lastAccuracy = last.hasAccuracy() ? last.getAccuracy() : 0.0f;
                lastBearing = last.hasBearing() ? last.getBearing() : 0.0f;
                lastProvider = last.getProvider() != null ? last.getProvider() : "last_known";
                lastFixTime = last.getTime();
                hasGpsFix = true;
            }

            if (gnssCallback == null) {
                gnssCallback = new GnssStatus.Callback() {
                    @Override
                    public void onSatelliteStatusChanged(GnssStatus status) {
                        int total = status.getSatelliteCount();
                        int used = 0;
                        for (int i = 0; i < total; i++) {
                            if (status.usedInFix(i)) used++;
                        }
                        satsTotal = total;
                        satsUsed = used;
                    }
                };
            }
            locationManager.registerGnssStatusCallback(gnssCallback, mainHandler);
            gpsListening = true;
        } catch (Throwable ignored) {
        }
    }

    private void stopGpsTracking() {
        if (locationManager == null || !gpsListening) return;
        try {
            locationManager.removeUpdates(locationListener);
            if (gnssCallback != null) {
                locationManager.unregisterGnssStatusCallback(gnssCallback);
            }
        } catch (Throwable ignored) {
        }
        gpsListening = false;
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBtConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean isNotificationListenerEnabled() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.isEmpty()) return false;
            ComponentName cn = new ComponentName(this, MediaListenerService.class);
            return flat.contains(cn.flattenToString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void applyScreenBrightness(float value) {
        try {
            final float clamped = Math.max(0.05f, Math.min(1.0f, value));
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = clamped;
                    getWindow().setAttributes(lp);
                }
            });
            prefs.edit().putFloat("screen_brightness", clamped).apply();
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    private void refreshWifiScanCache() {
        if (wifiManager == null || !hasLocationPermission()) return;
        try {
            List<ScanResult> results = wifiManager.getScanResults();
            if (results == null) return;
            Set<String> seen = new HashSet<>();
            List<ScanResult> unique = new ArrayList<>();
            for (ScanResult sr : results) {
                String ssid = sr.SSID != null ? sr.SSID.trim() : "";
                if (ssid.isEmpty() || seen.contains(ssid)) continue;
                seen.add(ssid);
                unique.add(sr);
            }
            Collections.sort(unique, new Comparator<ScanResult>() {
                @Override
                public int compare(ScanResult a, ScanResult b) {
                    return Integer.compare(b.level, a.level);
                }
            });
            List<JSONObject> next = new ArrayList<>();
            int cap = Math.min(12, unique.size());
            for (int i = 0; i < cap; i++) {
                ScanResult sr = unique.get(i);
                JSONObject o = new JSONObject();
                o.put("ssid", sr.SSID);
                o.put("rssi", sr.level);
                o.put("level", WifiManager.calculateSignalLevel(sr.level, 5));
                o.put("freq", sr.frequency);
                o.put("secured", sr.capabilities != null && (sr.capabilities.contains("WPA") || sr.capabilities.contains("WEP")));
                next.add(o);
            }
            synchronized (this) {
                cachedWifiScans = next;
            }
        } catch (Throwable ignored) {
        }
    }

    private String getWifiIpAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                String name = iface.getName() != null ? iface.getName().toLowerCase() : "";
                if (!name.contains("wlan") && !name.contains("wifi") && !name.contains("eth")) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    @SuppressLint("MissingPermission")
    private JSONObject buildSystemStateJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("isNative", true);
            root.put("androidVersion", Build.VERSION.RELEASE);
            root.put("sdkInt", Build.VERSION.SDK_INT);
            root.put("deviceModel", Build.MANUFACTURER + " " + Build.MODEL);

            // Permissions status
            JSONObject perms = new JSONObject();
            perms.put("location", hasLocationPermission());
            perms.put("bluetooth", hasBtConnectPermission());
            perms.put("mediaListener", isNotificationListenerEnabled());
            root.put("permissions", perms);

            // Wi-Fi state
            JSONObject wifi = new JSONObject();
            boolean wifiEnabled = false;
            boolean wifiConnected = false;
            String ssid = "";
            int rssi = -127;
            int bars = 0;
            int linkSpeed = 0;
            int freq = 0;
            String ip = "";

            if (wifiManager != null) {
                try {
                    wifiEnabled = wifiManager.isWifiEnabled();
                } catch (Throwable ignored) {}
                try {
                    if (connectivityManager != null) {
                        Network n = connectivityManager.getActiveNetwork();
                        if (n != null) {
                            NetworkCapabilities nc = connectivityManager.getNetworkCapabilities(n);
                            wifiConnected = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                        }
                    }
                } catch (Throwable ignored) {}
                try {
                    WifiInfo info = wifiManager.getConnectionInfo();
                    if (info != null && info.getNetworkId() != -1) {
                        wifiConnected = true;
                        rssi = info.getRssi();
                        bars = WifiManager.calculateSignalLevel(rssi, 5);
                        linkSpeed = info.getLinkSpeed();
                        freq = info.getFrequency();
                        String rawSsid = info.getSSID();
                        if (rawSsid != null && !rawSsid.equals("<unknown ssid>")) {
                            ssid = rawSsid.replaceAll("^\"|\"$", "");
                        } else if (wifiConnected) {
                            ssid = hasLocationPermission() ? "Connected Wi-Fi" : "Wi-Fi (Grant Location for name)";
                        }
                        ip = getWifiIpAddress();
                    }
                } catch (Throwable ignored) {}
            }
            wifi.put("enabled", wifiEnabled);
            wifi.put("connected", wifiConnected);
            wifi.put("ssid", ssid);
            wifi.put("rssi", rssi);
            wifi.put("bars", bars);
            wifi.put("linkSpeed", linkSpeed);
            wifi.put("frequency", freq);
            wifi.put("ip", ip);
            JSONArray scans = new JSONArray();
            synchronized (this) {
                for (JSONObject s : cachedWifiScans) scans.put(s);
            }
            wifi.put("nearby", scans);
            root.put("wifi", wifi);

            // Bluetooth state
            JSONObject bt = new JSONObject();
            boolean btSupported = bluetoothAdapter != null;
            boolean btEnabled = false;
            String btConnectedName = "";
            boolean btConnected = false;
            JSONArray pairedArr = new JSONArray();

            if (btSupported) {
                try {
                    btEnabled = bluetoothAdapter.isEnabled();
                } catch (Throwable ignored) {}
                if (btEnabled && hasBtConnectPermission()) {
                    Set<String> connectedAddrs = new HashSet<>();
                    try {
                        if (a2dpProfile != null) {
                            for (BluetoothDevice d : a2dpProfile.getConnectedDevices()) {
                                connectedAddrs.add(d.getAddress());
                                if (btConnectedName.isEmpty()) btConnectedName = safeBtName(d);
                                btConnected = true;
                            }
                        }
                        if (headsetProfile != null) {
                            for (BluetoothDevice d : headsetProfile.getConnectedDevices()) {
                                connectedAddrs.add(d.getAddress());
                                if (btConnectedName.isEmpty()) btConnectedName = safeBtName(d);
                                btConnected = true;
                            }
                        }
                    } catch (Throwable ignored) {}
                    try {
                        Set<BluetoothDevice> bonded = bluetoothAdapter.getBondedDevices();
                        if (bonded != null) {
                            for (BluetoothDevice d : bonded) {
                                JSONObject o = new JSONObject();
                                String name = safeBtName(d);
                                boolean isConn = connectedAddrs.contains(d.getAddress()) || isDeviceConnectedReflect(d);
                                if (isConn && !btConnected) {
                                    btConnected = true;
                                    btConnectedName = name;
                                }
                                o.put("name", name);
                                o.put("address", d.getAddress());
                                o.put("connected", isConn);
                                o.put("type", btDeviceTypeLabel(d));
                                pairedArr.put(o);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            bt.put("supported", btSupported);
            bt.put("enabled", btEnabled);
            bt.put("connected", btConnected);
            bt.put("connectedName", btConnectedName);
            bt.put("paired", pairedArr);
            root.put("bluetooth", bt);

            // GPS / GNSS state
            JSONObject gps = new JSONObject();
            boolean gpsEnabled = false;
            if (locationManager != null) {
                try {
                    gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                            || locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
                } catch (Throwable ignored) {}
            }
            long nowElapsed = SystemClock.elapsedRealtime();
            double distKm = tripDistanceMeters / 1000.0;
            double avgKmh = 0.0;
            if (tripMovingMs > 5000L) {
                avgKmh = distKm / (tripMovingMs / 3600000.0);
            }
            gps.put("enabled", gpsEnabled);
            gps.put("hasFix", hasGpsFix);
            gps.put("lat", lastLat);
            gps.put("lon", lastLon);
            gps.put("altitude", Math.round(lastAlt));
            gps.put("speedKmh", Math.round(lastSpeedKmh * 10f) / 10f);
            gps.put("bearing", Math.round(lastBearing));
            gps.put("accuracy", Math.round(lastAccuracy));
            gps.put("provider", lastProvider);
            gps.put("satsTotal", satsTotal);
            gps.put("satsUsed", satsUsed);
            gps.put("lastFixMs", lastFixTime);
            gps.put("tripDistanceKm", Math.round(distKm * 100.0) / 100.0);
            gps.put("tripMaxSpeedKmh", Math.round(tripMaxSpeedKmh));
            gps.put("tripAvgSpeedKmh", Math.round(avgKmh));
            gps.put("tripElapsedSec", tripStartElapsedMs > 0 ? (nowElapsed - tripStartElapsedMs) / 1000L : 0L);
            root.put("gps", gps);

            // Audio / Media state
            JSONObject audio = new JSONObject();
            int vol = 0;
            int maxVol = 15;
            boolean musicActive = false;
            if (audioManager != null) {
                try {
                    vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    musicActive = audioManager.isMusicActive();
                } catch (Throwable ignored) {}
            }
            audio.put("volume", vol);
            audio.put("maxVolume", maxVol);
            audio.put("volumePct", Math.round((vol * 100.0f) / maxVol));
            audio.put("musicActive", musicActive);
            audio.put("title", MediaListenerService.currentTitle);
            audio.put("artist", MediaListenerService.currentArtist);
            audio.put("album", MediaListenerService.currentAlbum);
            audio.put("app", MediaListenerService.currentApp);
            audio.put("isPlaying", MediaListenerService.isPlaying || musicActive);
            root.put("audio", audio);

            // Brightness
            float b = prefs.getFloat("screen_brightness", 0.85f);
            root.put("brightnessPct", Math.round(b * 100f));
        } catch (Throwable ignored) {
        }
        return root;
    }

    @SuppressLint("MissingPermission")
    private String safeBtName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return (n != null && !n.trim().isEmpty()) ? n : d.getAddress();
        } catch (Throwable t) {
            return "Bluetooth Device";
        }
    }

    private boolean isDeviceConnectedReflect(BluetoothDevice d) {
        try {
            Method m = d.getClass().getMethod("isConnected");
            Object res = m.invoke(d);
            return res instanceof Boolean && (Boolean) res;
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    private String btDeviceTypeLabel(BluetoothDevice d) {
        try {
            BluetoothClass bc = d.getBluetoothClass();
            if (bc == null) return "Device";
            int major = bc.getMajorDeviceClass();
            if (major == BluetoothClass.Device.Major.PHONE) return "Phone";
            if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) return "Audio";
            if (major == BluetoothClass.Device.Major.COMPUTER) return "Laptop";
            if (major == BluetoothClass.Device.Major.WEARABLE) return "Watch";
            return "Device";
        } catch (Throwable t) {
            return "Device";
        }
    }

    private void pushSystemState(boolean force) {
        if (!pageReady || webView == null) return;
        long now = SystemClock.uptimeMillis();
        if (!force && (now - lastPushMs < 200L)) return;
        lastPushMs = now;
        final String json = buildSystemStateJson().toString();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                evalJs("window.__onNativeState && window.__onNativeState(" + json + ")");
            }
        });
    }

    private void evalJs(String js) {
        if (webView == null) return;
        try {
            webView.evaluateJavascript(js, null);
        } catch (Throwable ignored) {
        }
    }

    private void toast(final String msg) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    private void sendMediaKey(int keyCode) {
        if (audioManager == null) return;
        try {
            long t = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0));
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    MediaListenerService.pollActiveMediaSession(MainActivity.this);
                    pushSystemState(true);
                }
            }, 350L);
        } catch (Throwable ignored) {
        }
    }

    /**
     * JavaScript <-> Android Native Bridge exposed as window.ErtigaNative
     */
    public class ErtigaBridge {

        @JavascriptInterface
        public String getState() {
            return buildSystemStateJson().toString();
        }

        @JavascriptInterface
        public void requestPermissions() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    List<String> needed = new ArrayList<>();
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
                    }
                    if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
                        }
                        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                            needed.add(Manifest.permission.BLUETOOTH_SCAN);
                        }
                    }
                    if (!needed.isEmpty()) {
                        MainActivity.this.requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
                    } else {
                        toast("All core permissions are granted");
                        startGpsTracking();
                        initBluetoothProfiles();
                        pushSystemState(true);
                    }
                }
            });
        }

        @JavascriptInterface
        public void toggleWifi() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // Android 10+ prohibits direct toggle — show official inline Wi-Fi panel
                    Intent panel = new Intent(Settings.Panel.ACTION_WIFI);
                    panel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(panel);
                } else if (wifiManager != null) {
                    boolean next = !wifiManager.isWifiEnabled();
                    wifiManager.setWifiEnabled(next);
                    toast(next ? "Turning Wi-Fi ON..." : "Turning Wi-Fi OFF...");
                    pushSystemState(true);
                }
            } catch (Throwable t) {
                openWifiSettings();
            }
        }

        @JavascriptInterface
        public void scanWifi() {
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (wifiManager != null && hasLocationPermission()) {
                            wifiManager.startScan();
                        }
                    } catch (Throwable ignored) {}
                    refreshWifiScanCache();
                    pushSystemState(true);
                }
            });
        }

        @JavascriptInterface
        public void openWifiSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void openHotspotSettings() {
            try {
                Intent i = new Intent();
                i.setClassName("com.android.settings", "com.android.settings.TetherSettings");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) {
                try {
                    Intent i = new Intent(Settings.ACTION_WIRELESS_SETTINGS);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Throwable ignored) {}
            }
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public void toggleBluetooth() {
            try {
                if (bluetoothAdapter == null) {
                    openBluetoothSettings();
                    return;
                }
                if (Build.VERSION.SDK_INT >= 33 || !hasBtConnectPermission()) {
                    openBluetoothSettings();
                    return;
                }
                if (bluetoothAdapter.isEnabled()) {
                    bluetoothAdapter.disable();
                    toast("Turning Bluetooth OFF...");
                } else {
                    bluetoothAdapter.enable();
                    toast("Turning Bluetooth ON...");
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        pushSystemState(true);
                    }
                }, 900L);
            } catch (Throwable t) {
                openBluetoothSettings();
            }
        }

        @JavascriptInterface
        public void openBluetoothSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void openLocationSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void openMediaListenerSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {
                openSystemSettings();
            }
        }

        @JavascriptInterface
        public void openHomeLauncherSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_HOME_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) {
                openSystemSettings();
            }
        }

        @JavascriptInterface
        public void openSystemSettings() {
            try {
                Intent i = new Intent(Settings.ACTION_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void openNavigation(String query) {
            AppHelper.openNavigation(MainActivity.this, lastLat, lastLon, query);
        }

        @JavascriptInterface
        public void dialNumber(String number) {
            try {
                String clean = number != null ? number.replaceAll("[^0-9+*#]", "") : "";
                Intent i = new Intent(Intent.ACTION_DIAL, clean.isEmpty() ? null : Uri.parse("tel:" + clean));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {
                toast("Dialer app not found on this unit");
            }
        }

        @JavascriptInterface
        public void setVolumePct(int pct) {
            if (audioManager == null) return;
            try {
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int clamped = Math.max(0, Math.min(100, pct));
                int target = Math.round((clamped / 100.0f) * max);
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                pushSystemState(true);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void adjustVolume(int delta) {
            if (audioManager == null) return;
            try {
                int dir = delta > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
                pushSystemState(true);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void toggleMute() {
            if (audioManager == null) return;
            try {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0);
                pushSystemState(true);
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void mediaPlayPause() {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        }

        @JavascriptInterface
        public void mediaNext() {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
        }

        @JavascriptInterface
        public void mediaPrev() {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        }

        @JavascriptInterface
        public void setBrightnessPct(int pct) {
            applyScreenBrightness(Math.max(5, Math.min(100, pct)) / 100.0f);
            pushSystemState(true);
        }

        @JavascriptInterface
        public void resetTrip() {
            tripDistanceMeters = 0.0;
            tripMaxSpeedKmh = 0.0f;
            tripStartElapsedMs = SystemClock.elapsedRealtime();
            tripMovingMs = 0L;
            prevTripLoc = null;
            prefs.edit().putFloat("trip_dist_m", 0.0f).putFloat("trip_max_kmh", 0.0f).apply();
            toast("Trip odometer reset");
            pushSystemState(true);
        }

        @JavascriptInterface
        public void refreshApps() {
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    final String json = AppHelper.getInstalledAppsJson(MainActivity.this, true);
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            evalJs("window.__onNativeApps && window.__onNativeApps(" + json + ")");
                        }
                    });
                }
            });
        }

        @JavascriptInterface
        public void launchApp(String pkg) {
            if (!AppHelper.launchPackage(MainActivity.this, pkg)) {
                toast("Unable to open app");
            }
        }

        @JavascriptInterface
        public void launchQuickAction(String action) {
            if ("maps".equals(action)) {
                AppHelper.openNavigation(MainActivity.this, lastLat, lastLon, "");
            } else if ("spotify".equals(action)) {
                if (!AppHelper.launchFirstInstalled(MainActivity.this, new String[]{
                        "com.spotify.music",
                        "com.google.android.apps.youtube.music",
                        "com.jio.media.jiobeats",
                        "com.gaana",
                        "com.bsbportal.music"
                }, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC))) {
                    toast("Install Spotify or YouTube Music to launch");
                }
            } else if ("ytmusic".equals(action)) {
                AppHelper.launchFirstInstalled(MainActivity.this, new String[]{
                        "com.google.android.apps.youtube.music",
                        "com.google.android.youtube",
                        "com.spotify.music"
                }, null);
            } else if ("youtube".equals(action)) {
                AppHelper.launchFirstInstalled(MainActivity.this, new String[]{
                        "com.google.android.youtube",
                        "app.revanced.android.youtube"
                }, null);
            } else if ("radio".equals(action)) {
                if (!AppHelper.launchFirstInstalled(MainActivity.this, new String[]{
                        "com.tw.radio",
                        "com.ts.MainUI",
                        "com.syu.radio",
                        "com.fyt.radio",
                        "com.android.fmradio",
                        "com.caf.fmradio"
                }, null)) {
                    toast("Head unit FM Radio app not detected");
                }
            } else if ("camera".equals(action)) {
                if (!AppHelper.launchFirstInstalled(MainActivity.this, new String[]{
                        "com.tw.backcar",
                        "com.syu.backcar",
                        "com.ts.backcar",
                        "com.android.camera2",
                        "com.android.camera"
                }, null)) {
                    toast("Reverse / AUX camera app not detected");
                }
            } else if ("phone".equals(action)) {
                dialNumber("");
            } else if ("settings".equals(action)) {
                openSystemSettings();
            } else if ("wifi".equals(action)) {
                toggleWifi();
            } else if ("bluetooth".equals(action)) {
                openBluetoothSettings();
            }
        }

        @JavascriptInterface
        public void savePref(String key, String value) {
            if (key == null || key.isEmpty()) return;
            prefs.edit().putString("js_" + key, value != null ? value : "").apply();
        }

        @JavascriptInterface
        public String loadPref(String key) {
            if (key == null || key.isEmpty()) return "";
            return prefs.getString("js_" + key, "");
        }
    }
}
