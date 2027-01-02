package ir.najafabadi.kavoshnegar;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;

import java.io.IOException;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_MEDIA = 1001;
    private static final int REQ_LOCATION = 1002;
    private static final int REQ_FILE = 1003;
    private static final int REQ_NOTIFY = 1004;
    private static final int REQ_DOWNLOAD = 1005;
    private static final int REQ_READ_STORAGE = 1006;

    private static final String CHANNEL_ID = "silicon_default";
    private static final String PREFS = "silicon_prefs";

    private WebView webView;
    private SensorManager sensorManager;
    private Sensor pressureSensor;
    private boolean pressureListening;
    private LocationManager locationManager;
    private boolean gpsAltListening;
    private boolean nmeaListening;
    private volatile double gpsAlt = Double.NaN;
    private volatile double pressureAlt = Double.NaN;
    private boolean gpsUpdatesOn;
    private final android.os.Handler gpsAltHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable gpsAltTick = new Runnable() {
        @Override public void run() {
            if (!gpsAltListening) return;
            ensureGpsUpdates();
            try {
                Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                double alt = altitudeOf(last);
                if (!Double.isNaN(alt)) pushGpsAlt(alt);
            } catch (Exception ignored) {}
            gpsAltHandler.postDelayed(this, 2000);
        }
    };
    private static double altitudeOf(Location location) {
        if (location == null) return Double.NaN;
        double alt = location.getAltitude();
        if (Double.isNaN(alt) || Double.isInfinite(alt)) return Double.NaN;
        if (location.hasAltitude()) return alt;
        // Some Samsung builds fill getAltitude() but leave hasAltitude() false.
        // 0 means "missing" here; a mine site is not at mean sea level.
        if (Math.abs(alt) > 0.5) return alt;
        return Double.NaN;
    }
    private void pushGpsAlt(double meters) {
        if (Double.isNaN(meters) || Double.isInfinite(meters) || Math.abs(meters) < 0.5) return;
        gpsAlt = meters;
        final WebView view = webView;
        if (view == null) return;
        final String js = "window.kavoshGpsAlt=" + meters +
                ";if(window.kavoshNoteGpsAlt)window.kavoshNoteGpsAlt(" + meters + ")";
        view.post(() -> view.evaluateJavascript(js, null));
    }
    private final OnNmeaMessageListener nmeaListener = new OnNmeaMessageListener() {
        @Override public void onNmeaMessage(String message, long timestamp) {
            if (message == null || message.indexOf("GGA") < 0) return;
            int star = message.indexOf('*');
            String body = star > 0 ? message.substring(0, star) : message;
            String[] p = body.split(",", -1);
            if (p.length < 10 || p[6].isEmpty() || p[9].isEmpty()) return;
            try {
                if (Integer.parseInt(p[6]) <= 0) return;
                pushGpsAlt(Double.parseDouble(p[9]));
            } catch (NumberFormatException ignored) {}
        }
    };
    private final LocationListener gpsAltListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            double alt = altitudeOf(location);
            if (!Double.isNaN(alt)) pushGpsAlt(alt);
        }
        @Override public void onStatusChanged(String provider, int status, android.os.Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };
    private final SensorEventListener pressureListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event.sensor != pressureSensor && event.sensor.getType() != Sensor.TYPE_PRESSURE) return;
            float hPa = event.values[0];
            if (hPa <= 0f) return;
            // ISA altitude in metres. The page anchors this to the benchmark Z.
            final double meters = 44330.0 * (1.0 - Math.pow(hPa / 1013.25, 0.190284));
            pressureAlt = meters;
            final WebView view = webView;
            if (view == null) return;
            view.post(() -> view.evaluateJavascript(
                    "if(window.kavoshNotePressure)window.kavoshNotePressure(" + meters + ")", null));
        }
        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };
    private PermissionRequest pendingMediaRequest;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingNotifyTitle;
    private String pendingNotifyBody;
    private String pendingDownloadUrl;

    /** Telegram links stay inside the WebView and never reach the app. Hand them out. */
    private boolean openOutside(String url) {
        if (url == null) return false;
        Uri uri;
        try { uri = Uri.parse(url); } catch (Exception e) { return false; }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        boolean telegram = "tg".equals(scheme) || "telegram".equals(scheme)
                || "t.me".equals(host) || "telegram.me".equals(host) || host.endsWith(".t.me");
        if (!telegram) return false;
        String user = null;
        if ("t.me".equals(host) || "telegram.me".equals(host) || host.endsWith(".t.me")) {
            String path = uri.getPath();
            if (path != null && path.length() > 1) user = path.substring(1).split("/")[0];
        }
        if (user == null || user.isEmpty()) user = uri.getQueryParameter("domain");
        if (user != null && !user.isEmpty()) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=" + user)));
                return true;
            } catch (ActivityNotFoundException ignored) {}
        }
        try {
            Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            browser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(browser);
        } catch (ActivityNotFoundException ignored) {}
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applySystemBars();

        webView = (WebView) findViewById(R.id.web);
        WebView.setWebContentsDebuggingEnabled(true);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setGeolocationEnabled(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        webView.setBackgroundColor(0xFF0B1020);
        webView.addJavascriptInterface(new Bridge(), "Native");
        webView.addJavascriptInterface(new KavoshDevice(), "KavoshBridge");
        webView.setWebChromeClient(new ChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openOutside(url);
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return openOutside(request.getUrl().toString());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (!"appassets.androidplatform.net".equals(u.getHost())) return null;
                String path = u.getPath();
                if (path == null || !path.startsWith("/assets/")) return null;
                String assetPath = path.substring("/assets/".length());
                if (assetPath.isEmpty()) return null;
                try {
                    String ext = MimeTypeMap.getFileExtensionFromUrl(assetPath);
                    String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    if (mime == null) mime = "application/octet-stream";
                    return new WebResourceResponse(mime, "UTF-8", getAssets().open(assetPath));
                } catch (IOException e) {
                    return null;
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (Build.VERSION.SDK_INT <= 28 && !has(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                pendingDownloadUrl = url;
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_DOWNLOAD);
                return;
            }
            enqueueDownload(url);
        });

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        findPressureSensor();

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void findPressureSensor() {
        if (sensorManager == null) return;
        pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE);
        if (pressureSensor == null && Build.VERSION.SDK_INT >= 21) {
            pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE, false);
        }
        if (pressureSensor == null && Build.VERSION.SDK_INT >= 21) {
            pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE, true);
        }
        if (pressureSensor != null) return;
        pressureSensor = firstPressure(sensorManager.getSensorList(Sensor.TYPE_PRESSURE));
        if (pressureSensor != null) return;
        pressureSensor = firstPressure(sensorManager.getSensorList(Sensor.TYPE_ALL));
        if (pressureSensor != null) return;
        if (Build.VERSION.SDK_INT >= 24) {
            pressureSensor = firstPressure(sensorManager.getDynamicSensorList(Sensor.TYPE_PRESSURE));
            if (pressureSensor != null) return;
            pressureSensor = firstPressure(sensorManager.getDynamicSensorList(Sensor.TYPE_ALL));
        }
    }

    private static boolean looksLikePressure(Sensor s) {
        if (s == null) return false;
        if (s.getType() == Sensor.TYPE_PRESSURE) return true;
        String n = s.getName() == null ? "" : s.getName().toLowerCase();
        if (Build.VERSION.SDK_INT >= 21 && s.getStringType() != null) {
            n = n + " " + s.getStringType().toLowerCase();
        }
        return n.contains("press") || n.contains("baro") || n.contains("bmp") || n.contains("lps2");
    }

    private static Sensor firstPressure(List<Sensor> all) {
        if (all == null) return null;
        for (Sensor s : all) {
            if (looksLikePressure(s)) return s;
        }
        return null;
    }

    private String sensorDump() {
        if (sensorManager == null) return "no-manager";
        List<Sensor> all = sensorManager.getSensorList(Sensor.TYPE_ALL);
        if (all == null || all.isEmpty()) return "empty";
        int type6 = 0;
        String named = "";
        for (Sensor s : all) {
            if (s == null) continue;
            if (s.getType() == Sensor.TYPE_PRESSURE) type6++;
            if (named.isEmpty() && looksLikePressure(s)) named = s.getName();
        }
        return "count=" + all.size() + ";type6=" + type6 + (named.isEmpty() ? "" : ";named=" + named);
    }

    private void startPressure() {
        if (pressureListening || sensorManager == null) return;
        if (pressureSensor == null) findPressureSensor();
        if (pressureSensor == null) return;
        pressureListening = sensorManager.registerListener(
                pressureListener, pressureSensor, SensorManager.SENSOR_DELAY_NORMAL,
                new android.os.Handler(android.os.Looper.getMainLooper()));
    }

    private void stopPressure() {
        if (!pressureListening || sensorManager == null) return;
        sensorManager.unregisterListener(pressureListener);
        pressureListening = false;
    }

    private void startGpsAlt() {
        if (gpsAltListening) return;
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) && !has(Manifest.permission.ACCESS_COARSE_LOCATION)) return;
        if (locationManager == null) locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (locationManager == null) return;
        try {
            Location last = null;
            try { last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
            if (last == null) {
                try { last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}
            }
            double lastAlt = altitudeOf(last);
            if (!Double.isNaN(lastAlt)) pushGpsAlt(lastAlt);
            boolean started = false;
            ensureGpsUpdates();
            started = gpsUpdatesOn;
            if (Build.VERSION.SDK_INT >= 24) {
                boolean added = locationManager.addNmeaListener(nmeaListener);
                nmeaListening = added;
                started = started || added;
            }
            gpsAltListening = started;
            if (started) gpsAltHandler.postDelayed(gpsAltTick, 2000);
        } catch (SecurityException ignored) {}
    }

    private void ensureGpsUpdates() {
        if (gpsUpdatesOn || locationManager == null) return;
        try {
            if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) return;
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsAltListener);
            gpsUpdatesOn = true;
        } catch (Exception ignored) {}
    }

    private void stopGpsAlt() {
        if (locationManager == null) return;
        gpsAltHandler.removeCallbacks(gpsAltTick);
        if (gpsAltListening || gpsUpdatesOn) {
            try { locationManager.removeUpdates(gpsAltListener); } catch (Exception ignored) {}
            gpsAltListening = false;
            gpsUpdatesOn = false;
        }
        if (nmeaListening) {
            try { locationManager.removeNmeaListener(nmeaListener); } catch (Exception ignored) {}
            nmeaListening = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startPressure();
        startGpsAlt();
    }

    @Override
    protected void onPause() {
        stopPressure();
        stopGpsAlt();
        super.onPause();
    }

    private void applySystemBars() {
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        int bg = 0xFF0A0D0C;
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);
        int flags = w.getDecorView().getSystemUiVisibility();
        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        w.getDecorView().setSystemUiVisibility(flags);
    }

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void enqueueDownload(String url) {
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "KavoshNegar-" + System.currentTimeMillis());
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) dm.enqueue(req);
            toast("دانلود شروع شد");
        } catch (Exception e) {
            toast("خطا در دانلود: " + e.getMessage());
        }
    }

    private void toast(final String message) {
        runOnUiThread(() -> showToast(message));
    }

    private void showToast(String message) {
        try {
            Toast t = new Toast(this);
            View v = getLayoutInflater().inflate(R.layout.toast_custom, null);
            ((ImageView) v.findViewById(R.id.toast_icon)).setImageResource(R.mipmap.ic_launcher);
            ((TextView) v.findViewById(R.id.toast_text)).setText(message);
            t.setView(v);
            t.setDuration(Toast.LENGTH_SHORT);
            t.show();
        } catch (Exception e) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    private void emitToJs(final String js) {
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    private class ChromeClient extends WebChromeClient {

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(null);
                fileCallback = null;
            }
            fileCallback = callback;

            if (Build.VERSION.SDK_INT <= 28 && !has(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_READ_STORAGE);
                return true;
            }

            try {
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");

                String[] mimeTypes = {"text/csv", "application/dxf", "image/tiff", "*/*"};
                intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

                startActivityForResult(Intent.createChooser(intent, "انتخاب فایل (CSV, DXF, TIFF)"), REQ_FILE);
                return true;
            } catch (Exception e) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = null;
                toast("خطا در باز کردن انتخابگر فایل");
                return false;
            }
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(() -> {
                pendingMediaRequest = request;
                List<String> need = new ArrayList<>();
                for (String res : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) && !has(Manifest.permission.CAMERA))
                        need.add(Manifest.permission.CAMERA);
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && !has(Manifest.permission.RECORD_AUDIO))
                        need.add(Manifest.permission.RECORD_AUDIO);
                }
                if (need.isEmpty()) {
                    request.grant(request.getResources());
                    pendingMediaRequest = null;
                } else {
                    requestPermissions(need.toArray(new String[0]), REQ_MEDIA);
                }
            });
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                callback.invoke(origin, true, false);
                startGpsAlt();
                return;
            }
            pendingGeoCallback = callback;
            pendingGeoOrigin = origin;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
        }

        @Override
        public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("هشدار")
                    .setMessage(message)
                    .setPositiveButton("OK", (d, w) -> result.confirm())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("تأیید")
                    .setMessage(message)
                    .setPositiveButton("OK", (d, w) -> result.confirm())
                    .setNegativeButton("لغو", (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (fileCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_READ_STORAGE) {
            if (fileCallback != null) {
                boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                if (!granted) {
                    fileCallback.onReceiveValue(null);
                    fileCallback = null;
                    toast("مجوز خواندن فایل رد شد");
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/csv", "application/dxf", "image/tiff", "*/*"});
                startActivityForResult(Intent.createChooser(intent, "انتخاب فایل"), REQ_FILE);
            }
            return;
        }

        if (requestCode == REQ_MEDIA) {
            if (pendingMediaRequest != null) {
                boolean allGranted = grantResults.length > 0;
                for (int g : grantResults) if (g != PackageManager.PERMISSION_GRANTED) allGranted = false;
                if (allGranted) pendingMediaRequest.grant(pendingMediaRequest.getResources());
                else pendingMediaRequest.deny();
                pendingMediaRequest = null;
            }
            return;
        }

        if (requestCode == REQ_LOCATION) {
            if (pendingGeoCallback != null) {
                boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                pendingGeoCallback.invoke(pendingGeoOrigin, granted, false);
                pendingGeoCallback = null;
                if (granted) startGpsAlt();
            }
            return;
        }

        if (requestCode == REQ_DOWNLOAD) {
            String url = pendingDownloadUrl;
            pendingDownloadUrl = null;
            if (url != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                enqueueDownload(url);
            } else {
                toast("مجوز ذخیره‌سازی رد شد");
            }
            return;
        }

        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    /** شناسهٔ ثابت گوشی برای لایسنس. با پاک‌کردن برنامه عوض نمی‌شود. */
    private class KavoshDevice {
        @JavascriptInterface
        public String deviceId() {
            String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
            return id == null ? "" : id;
        }

        @JavascriptInterface
        public String gpsAltitude() {
            return Double.isNaN(gpsAlt) ? "" : String.valueOf(gpsAlt);
        }

        @JavascriptInterface
        public String pressureAltitude() {
            if (pressureSensor == null) findPressureSensor();
            if (pressureSensor == null) return "none:" + sensorDump();
            return Double.isNaN(pressureAlt) ? "" : String.valueOf(pressureAlt);
        }
    }

    private class Bridge {
        // تمام متدهای Bridge قبلی را دقیقاً کپی کنید (deviceInfo, toastMsg, vibrate, copyText و ...)
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
