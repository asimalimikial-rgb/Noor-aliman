package app.nooraliman;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.graphics.Insets;
import android.util.Log;
import android.view.WindowInsets;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.ConsoleMessage;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceResponse;
import androidx.webkit.WebViewAssetLoader;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int LOCATION_REQUEST = 41;
    private static final int NOTIFICATION_REQUEST = 42;
    private static final int CAMERA_REQUEST = 43;
    private static final int ADHAN_IMAGE_REQUEST = 44;
    private static final String WEB_CONTENT_REVISION_KEY = "noor_web_content_revision";
    private static final int WEB_CONTENT_REVISION = 2;
    private static final String APP_ASSET_URL = "https://appassets.androidplatform.net/assets/noor-aliman.html";
    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private GeolocationPermissions.Callback locationCallback;
    private String locationOrigin;
    private CompassBridge compassBridge;
    private PermissionRequest cameraPermissionRequest;
    private OnBackInvokedCallback backInvokedCallback;
    private static boolean prayerScheduleInitializedForProcess;
    private boolean webViewRendererGone;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        PrayerScheduleWatchdog.ensureScheduled(this);
        logRecentProcessExits();
        getWindow().setStatusBarColor(0xFF102C26);
        getWindow().setNavigationBarColor(0xFF102C26);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 35) {
            // Android 15+ enforces edge-to-edge for apps targeting API 35 and above.
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
            getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        }

        webView = new WebView(this);
        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        webView.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                left = bars.left; top = bars.top; right = bars.right; bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left, top, right, bottom);
            return insets;
        });
        setContentView(webView);
        compassBridge = new CompassBridge(this);
        if (Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback = this::handleBackNavigation;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backInvokedCallback);
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(true);

        webView.addJavascriptInterface(new AlarmBridge(), "NativeAlarms");
        webView.addJavascriptInterface(compassBridge, "NativeCompass");
        webView.addJavascriptInterface(new TafsirBridge(), "NativeTafsir");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                    WebResourceRequest request) {
                return assetLoader == null ? null : assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                return assetLoader == null ? null : assetLoader.shouldInterceptRequest(Uri.parse(url));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (isTrustedAppOrigin(uri)) return false;
                String scheme = uri.getScheme();
                if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) { }
                }
                // Block file:, content:, javascript:, intent: and unknown schemes.
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView view,
                    android.webkit.RenderProcessGoneDetail detail) {
                if (view != webView) return true;
                webViewRendererGone = true;
                recordRendererExit(detail);
                if (compassBridge != null) compassBridge.shutdown();
                // Never recreate automatically here: the same page could crash again
                // immediately and create an Activity/WebView recovery loop.
                runOnUiThread(() -> showRendererFailureScreen());
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message != null && message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e("NoorAlImanWeb", message.message() + " (" + message.sourceId()
                            + ":" + message.lineNumber() + ")");
                }
                return true;
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(
                    String origin, GeolocationPermissions.Callback callback) {
                Uri requestedOrigin = Uri.parse(origin == null ? "" : origin);
                if (!isTrustedAppOrigin(requestedOrigin)) {
                    callback.invoke(origin, false, false);
                    return;
                }
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false);
                    return;
                }
                locationOrigin = origin;
                locationCallback = callback;
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                }, LOCATION_REQUEST);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                Uri origin = request.getOrigin();
                if (!isTrustedAppOrigin(origin)) {
                    request.deny();
                    return;
                }
                boolean videoRequested = false;
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) {
                        videoRequested = true;
                    } else {
                        request.deny();
                        return;
                    }
                }
                if (!videoRequested) {
                    request.deny();
                    return;
                }
                if (hasCameraPermission()) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    return;
                }
                if (cameraPermissionRequest != null) cameraPermissionRequest.deny();
                cameraPermissionRequest = request;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_REQUEST);
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (cameraPermissionRequest == request) cameraPermissionRequest = null;
            }
        });

        boolean restoredWebView = false;
        boolean compatibleSavedState = savedInstanceState != null
                && savedInstanceState.getInt(WEB_CONTENT_REVISION_KEY, -1) == WEB_CONTENT_REVISION;
        if (compatibleSavedState) {
            try {
                restoredWebView = webView.restoreState(savedInstanceState) != null;
            } catch (RuntimeException restoreFailure) {
                Log.w("NoorAlImanWeb", "Saved WebView state could not be restored; loading a fresh page",
                        restoreFailure);
            }
        }
        if (!restoredWebView) loadApplicationAssets();
    }

    private void recordRendererExit(android.webkit.RenderProcessGoneDetail detail) {
        boolean didCrash = detail != null && detail.didCrash();
        int priority = detail == null ? -1 : detail.rendererPriorityAtExit();
        long pssKb = Debug.getPss();
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ActivityManager manager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (manager != null) manager.getMemoryInfo(memory);

        android.content.SharedPreferences diagnostics = getSharedPreferences(
                "noor_runtime_diagnostics", MODE_PRIVATE);
        int count = diagnostics.getInt("webviewRendererExitCount", 0) + 1;
        diagnostics.edit()
                .putInt("webviewRendererExitCount", count)
                .putLong("lastWebviewRendererExitAt", System.currentTimeMillis())
                .putBoolean("lastWebviewRendererDidCrash", didCrash)
                .putInt("lastWebviewRendererPriority", priority)
                .putLong("lastWebviewRendererPssKb", pssKb)
                .putLong("lastSystemAvailableMemory", memory.availMem)
                .putBoolean("lastSystemLowMemory", memory.lowMemory)
                .apply();

        Log.e("NoorAlImanWeb", "Renderer exited; didCrash=" + didCrash
                + ", priorityAtExit=" + priority + ", processPssKb=" + pssKb
                + ", availableMemory=" + memory.availMem + ", lowMemory=" + memory.lowMemory
                + ", rendererExitCount=" + count);
    }

    private void logRecentProcessExits() {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ActivityManager manager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (manager == null) return;
            java.util.List<android.app.ApplicationExitInfo> exits =
                    manager.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
            if (exits == null || exits.isEmpty()) {
                Log.i("NoorRuntime", "No historical process exit records returned by Android");
                return;
            }
            for (android.app.ApplicationExitInfo exit : exits) {
                Log.w("NoorRuntime", "Historical process exit: reason=" + exit.getReason()
                        + ", status=" + exit.getStatus()
                        + ", importance=" + exit.getImportance()
                        + ", timestamp=" + exit.getTimestamp()
                        + ", pssKb=" + exit.getPss()
                        + ", rssKb=" + exit.getRss()
                        + ", process=" + exit.getProcessName()
                        + ", description=" + exit.getDescription());
            }
        } catch (RuntimeException error) {
            Log.w("NoorRuntime", "Could not read historical process exit information", error);
        }
    }

    private void showRendererFailureScreen() {
        if (isFinishing() || isDestroyed()) return;

        WebView failedView = webView;
        webView = null;
        if (failedView != null) {
            android.view.ViewParent parent = failedView.getParent();
            if (parent instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) parent).removeView(failedView);
            }
            try {
                failedView.removeJavascriptInterface("NativeAlarms");
                failedView.removeJavascriptInterface("NativeCompass");
                failedView.removeJavascriptInterface("NativeTafsir");
                failedView.stopLoading();
                failedView.destroy();
            } catch (RuntimeException error) {
                Log.w("NoorAlImanWeb", "Could not fully dispose failed WebView", error);
            }
        }

        android.widget.LinearLayout screen = new android.widget.LinearLayout(this);
        screen.setOrientation(android.widget.LinearLayout.VERTICAL);
        screen.setGravity(android.view.Gravity.CENTER);
        screen.setPadding(32, 32, 32, 32);
        screen.setBackgroundColor(0xFFF5F3EA);

        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("تعذّر عرض نور الإيمان");
        title.setTextColor(0xFF102C26);
        title.setTextSize(22);
        title.setGravity(android.view.Gravity.CENTER);
        title.setTypeface(null, android.graphics.Typeface.BOLD);

        android.widget.TextView message = new android.widget.TextView(this);
        message.setText("توقفت وحدة عرض التطبيق بصورة غير متوقعة. لم نحذف إعداداتك أو بياناتك. يمكنك المحاولة يدوياً، ولن يعيد التطبيق تحميل الصفحة تلقائياً بصورة متكررة.");
        message.setTextColor(0xFF39443F);
        message.setTextSize(16);
        message.setGravity(android.view.Gravity.CENTER);
        message.setPadding(0, 20, 0, 24);

        android.widget.Button retry = new android.widget.Button(this);
        retry.setText("إعادة المحاولة");
        retry.setOnClickListener(v -> {
            getSharedPreferences("noor_runtime_diagnostics", MODE_PRIVATE).edit()
                    .putLong("lastManualRendererRetryAt", System.currentTimeMillis())
                    .putInt("manualRendererRetryCount", getSharedPreferences(
                            "noor_runtime_diagnostics", MODE_PRIVATE)
                            .getInt("manualRendererRetryCount", 0) + 1)
                    .apply();
            recreate();
        });

        android.widget.Button close = new android.widget.Button(this);
        close.setText("إغلاق التطبيق");
        close.setOnClickListener(v -> finish());

        screen.addView(title, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        screen.addView(message, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        screen.addView(retry, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        screen.addView(close, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(screen);
    }

    private static boolean isTrustedAppOrigin(Uri uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme())
                && "appassets.androidplatform.net".equalsIgnoreCase(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private void loadApplicationAssets() {
        if (webView == null) return;
        try {
            webView.loadUrl(APP_ASSET_URL);
        } catch (RuntimeException error) {
            Log.e("NoorAlImanWeb", "Could not load bundled application assets", error);
            webView.loadDataWithBaseURL("https://appassets.androidplatform.net/",
                    "<meta charset='utf-8'><p dir='rtl'>تعذّر فتح التطبيق.</p>",
                    "text/html", "UTF-8", null);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (webView != null && !webViewRendererGone) webView.saveState(outState);
        outState.putInt(WEB_CONTENT_REVISION_KEY, WEB_CONTENT_REVISION);
        super.onSaveInstanceState(outState);
    }

    private void handleBackNavigation() {
        if (webView == null) { finish(); return; }
        if (webView.canGoBack()) { webView.goBack(); return; }
        webView.evaluateJavascript(
                "window.handleAndroidBack ? window.handleAndroidBack() : false", value -> {
                    if (!"true".equals(value)) finish();
                });
    }

    @Override
    public void onBackPressed() {
        handleBackNavigation();
    }

    private StringBuilder readAssetBuilder(String name) throws Exception {
        StringBuilder content = new StringBuilder();
        try (InputStream input = getAssets().open(name);
             Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) content.append(buffer, 0, count);
        }
        return content;
    }

    private String readAsset(String name) throws Exception {
        return readAssetBuilder(name).toString();
    }

    public final class TafsirBridge {
        @JavascriptInterface
        public String loadSaadiSura(int surah) {
            if (surah < 1 || surah > 114) return "[]";
            try {
                return readAsset("tafsir-saadi/"
                        + String.format(java.util.Locale.ROOT, "%03d", surah) + ".json");
            } catch (Exception error) {
                Log.e("NoorTafsirBridge", "Unable to load Saadi tafsir for surah " + surah, error);
                return "[]";
            }
        }
    }

    private static boolean oneOf(String value, String... allowed) {
        if (value == null) return false;
        for (String candidate : allowed) if (candidate.equals(value)) return true;
        return false;
    }

    private static boolean isValidTimezone(String value) {
        if (value == null || value.length() > 64) return false;
        for (String id : java.util.TimeZone.getAvailableIDs()) if (id.equals(value)) return true;
        return false;
    }

    private static boolean isValidClock(String value) {
        if (value == null || !value.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) return false;
        return true;
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean alertsEnabled() {
        return AlarmPrefs.get(MainActivity.this).getBoolean("adhan", false)
                || AlarmPrefs.get(MainActivity.this).getBoolean("reminder", false)
                || AlarmPrefs.get(MainActivity.this).getBoolean("dhikrOn", false);
    }

    private boolean hasPostNotificationsRuntimePermission() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasNotificationPermission() {
        if (!hasPostNotificationsRuntimePermission()) return false;
        if (Build.VERSION.SDK_INT >= 24) {
            android.app.NotificationManager manager =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null && !manager.areNotificationsEnabled()) return false;
            if (manager != null && Build.VERSION.SDK_INT >= 26) {
                String[] criticalChannels = {
                        "adhan_playback_controls_v3",
                        "prayer_reminders_v2"
                };
                for (String channelId : criticalChannels) {
                    android.app.NotificationChannel channel =
                            manager.getNotificationChannel(channelId);
                    if (channel != null
                            && channel.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean hasExactAlarmPermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager manager = (AlarmManager) getSystemService(ALARM_SERVICE);
        return manager != null && manager.canScheduleExactAlarms();
    }

    private void openExactAlarmSettings() {
        // Use the user-granted SCHEDULE_EXACT_ALARM special access on Android 12+.
        // This avoids the Play-restricted USE_EXACT_ALARM permission for a multi-purpose prayer app.
        if (Build.VERSION.SDK_INT < 31 || hasExactAlarmPermission()) return;
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            Log.w("NoorPrayerAlarm", "Could not open the dedicated exact-alarm settings screen", error);
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception fallbackError) {
                Log.e("NoorPrayerAlarm", "Could not open application settings", fallbackError);
            }
        }
    }

    private void syncAlarmSchedule() {
        PrayerScheduleWatchdog.ensureScheduled(this);
        if (!alertsEnabled()) {
            PrayerAlarmScheduler.cancel(this);
            DhikrAlarmScheduler.cancel(this);
            stopService(new Intent(this, AdhanPlaybackService.class));
            stopService(new Intent(this, DhikrPlaybackService.class));
            return;
        }
        android.content.SharedPreferences prefs = AlarmPrefs.get(MainActivity.this);

        // Schedule first. Missing notification permission must not prevent an
        // exact adhan from firing; Android may hide its foreground notification.
        PrayerAlarmScheduler.schedule(this);
        DhikrAlarmScheduler.schedule(this);

        boolean notificationsNeeded = prefs.getBoolean("reminder", false)
                || prefs.getBoolean("dhikrOn", false)
                || (prefs.getBoolean("adhan", false)
                && prefs.getBoolean("showAdhanNotification", true));
        boolean alreadyAsked = prefs.getBoolean("notificationPermissionAsked", false);
        if (Build.VERSION.SDK_INT >= 33 && notificationsNeeded
                && !hasPostNotificationsRuntimePermission() && !alreadyAsked) {
            prefs.edit().putBoolean("notificationPermissionAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_REQUEST);
        }
    }

    private void maybeExplainMissingExactAlarmAccess(
            android.content.SharedPreferences prefs) {
        if (Build.VERSION.SDK_INT < 31 || hasExactAlarmPermission()) return;
        // Report ADHAN-ROOT-CAUSE-AR.md, cause 1.4: the prompt used to be gated on the
        // adhan/reminder toggles already being on, so a fresh install never learned that
        // exact-alarm access was missing. It is now shown whenever the permission is
        // absent, and the suppression window is shortened from 24h to 6h.
        long now = System.currentTimeMillis();
        long lastPrompt = prefs.getLong("lastExactAlarmInAppPromptAt", 0L);
        if (now - lastPrompt < 6L * 60L * 60L * 1000L) return;
        prefs.edit().putLong("lastExactAlarmInAppPromptAt", now).apply();
        new AlertDialog.Builder(this)
                .setTitle("يلزم تفعيل التنبيهات الدقيقة")
                .setMessage("من دون إذن التنبيهات الدقيقة لن يُجدول تشغيل الأذان الصوتي تلقائياً. "
                        + "يمكنك منح الإذن من إعدادات أندرويد. ستظل مواقيت الصلاة ظاهرة داخل التطبيق، "
                        + "وقد تعمل التذكيرات العادية بصورة تقريبية لكنها قد تتأخر.")
                .setPositiveButton("فتح الإعدادات", (dialog, which) -> openExactAlarmSettings())
                .setNegativeButton("لاحقاً", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null && !webViewRendererGone) webView.onResume();
        if (alertsEnabled()) {
            android.content.SharedPreferences prefs = AlarmPrefs.get(MainActivity.this);
            maybeExplainMissingExactAlarmAccess(prefs);
            boolean exactAllowed = hasExactAlarmPermission();
            boolean known = prefs.contains("exactAlarmPermissionGranted");
            boolean previous = prefs.getBoolean("exactAlarmPermissionGranted", false);
            // Rebuild once when the Activity is first opened, or when the user
            // returns after granting/revoking exact-alarm access. Do not cancel
            // pending prayer alarms on every ordinary Activity resume.
            boolean permissionChanged = known && previous != exactAllowed;
            boolean rebuildSchedule = !prayerScheduleInitializedForProcess || !known
                    || permissionChanged;
            if (rebuildSchedule) {
                if (permissionChanged) {
                    Log.i("NoorPrayerAlarm", "Exact-alarm permission changed while app was away; "
                            + "rebuilding prayer schedule. granted=" + exactAllowed);
                } else {
                    Log.i("NoorPrayerAlarm", "Initializing prayer alarm schedule; exact="
                            + exactAllowed);
                }
                PrayerAlarmScheduler.schedule(this, true);
                prefs.edit().putLong("lastExactAlarmPermissionSyncAt",
                        System.currentTimeMillis()).apply();
            }
            prayerScheduleInitializedForProcess = true;
            DhikrAlarmScheduler.schedule(this);
        } else {
            prayerScheduleInitializedForProcess = true;
        }
        if (webView != null && !webViewRendererGone) {
            webView.post(() -> webView.evaluateJavascript(
                    "if(window.refreshQiblaCompass)window.refreshQiblaCompass();"
                            + "if(window.refreshAlarmPermissionStatus)window.refreshAlarmPermissionStatus();",
                    null));
        }
    }

    @Override
    protected void onPause() {
        if (webView != null && !webViewRendererGone) {
            webView.evaluateJavascript("if(window.stopQiblaCamera)window.stopQiblaCamera()", null);
            // Pause this WebView only; pauseTimers() would affect every WebView
            // in the process and could interfere with unrelated components.
            webView.onPause();
        }
        if (compassBridge != null) compassBridge.stop();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == LOCATION_REQUEST && locationCallback != null) {
            locationCallback.invoke(locationOrigin, hasLocationPermission(), false);
            locationCallback = null;
            locationOrigin = null;
        } else if (requestCode == NOTIFICATION_REQUEST) {
            syncAlarmSchedule();
            if (webView != null && !webViewRendererGone) {
                webView.post(() -> webView.evaluateJavascript(
                        "if(window.refreshNoorPermissionCenter)window.refreshNoorPermissionCenter();",
                        null));
            }
        } else if (requestCode == CAMERA_REQUEST) {
            PermissionRequest request = cameraPermissionRequest;
            cameraPermissionRequest = null;
            if (request != null) {
                if (hasCameraPermission()) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    request.deny();
                }
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != ADHAN_IMAGE_REQUEST || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        Uri selected = data.getData();
        try {
            int readGrant = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (readGrant == 0) throw new SecurityException("Image provider did not grant read access");
            getContentResolver().takePersistableUriPermission(selected, readGrant);
            AlarmPrefs.get(this).edit()
                    .putString("adhanBackgroundImageUri", selected.toString()).apply();
            Log.i("NoorAdhanImage", "A persistent adhan background image was selected");
            if (webView != null && !webViewRendererGone) {
                webView.evaluateJavascript(
                        "if(window.refreshNoorAdhanImageStatus)window.refreshNoorAdhanImageStatus();",
                        null);
            }
        } catch (Exception error) {
            Log.w("NoorAdhanImage", "Could not persist access to the selected image", error);
            AlarmPrefs.get(this).edit().remove("adhanBackgroundImageUri").apply();
        }
    }

    public final class AlarmBridge {
        @JavascriptInterface
        public void reportWebError(String kind, String message) {
            if (kind == null || message == null) return;
            Log.e("NoorAlImanWeb", kind.substring(0, Math.min(kind.length(), 40))
                    + ": " + message.substring(0, Math.min(message.length(), 700)));
        }

        @JavascriptInterface
        public String getAlarmDiagnostics() {
            android.content.SharedPreferences prefs = AlarmPrefs.get(MainActivity.this);
            org.json.JSONObject result = new org.json.JSONObject();
            try {
                result.put("exactAlarmPermission", hasExactAlarmPermission());
                result.put("prayerAdhanEnabled", prefs.getBoolean("adhan", false));
                result.put("prayerReminderEnabled", prefs.getBoolean("reminder", false));
                result.put("prayerScheduleInProgress",
                        prefs.getBoolean("prayer_schedule_in_progress", false));
                result.put("fullScreenIntentPermission", Build.VERSION.SDK_INT < 34
                        || (getSystemService(NOTIFICATION_SERVICE) instanceof android.app.NotificationManager
                        && ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                        .canUseFullScreenIntent()));
                result.put("prayerAlarmScheduleStatus",
                        prefs.getString("prayerAlarmScheduleStatus", "unknown"));
                result.put("prayerAdhanRequestedCount",
                        prefs.getInt("prayerAdhanRequestedCount", 0));
                result.put("prayerAdhanScheduledCount",
                        prefs.getInt("prayerAdhanScheduledCount", 0));
                result.put("prayerReminderRequestedCount",
                        prefs.getInt("prayerReminderRequestedCount", 0));
                result.put("prayerReminderScheduledCount",
                        prefs.getInt("prayerReminderScheduledCount", 0));
                result.put("lastAlarmDroppedReason", prefs.getString("lastAlarmDroppedReason", "none"));
                android.os.PowerManager power = (android.os.PowerManager) getSystemService(android.content.Context.POWER_SERVICE);
                result.put("batteryOptimizationExempt", Build.VERSION.SDK_INT < 23
                        || (power != null && power.isIgnoringBatteryOptimizations(getPackageName())));
                result.put("watchdogLastRunAt", prefs.getLong("watchdogLastRunAt", 0L));
                result.put("watchdogLastRepairAt", prefs.getLong("watchdogLastRepairAt", 0L));
                result.put("watchdogLastResult", prefs.getString("watchdogLastResult", "not_run"));
                result.put("watchdogLastAction", prefs.getString("watchdogLastAction", "not_scheduled"));
                result.put("notificationPermission", hasNotificationPermission());
                result.put("lastAlarmExpectedAt", prefs.getLong("lastAlarmExpectedAt", 0L));
                result.put("lastAlarmReceivedAt", prefs.getLong("lastAlarmReceivedAt", 0L));
                result.put("lastAlarmDelayMs", prefs.getLong("lastAlarmDelayMs", 0L));
                result.put("lastAlarmWasExact", prefs.getBoolean("lastAlarmWasExact", true));
                result.put("lastAlarmType", prefs.getString("lastAlarmType", ""));
                result.put("lastAlarmKey", prefs.getString("lastAlarmKey", ""));
                result.put("lastAdhanPlaybackEventAt", prefs.getLong("lastAdhanPlaybackEventAt", 0L));
                result.put("lastAdhanPlaybackState", prefs.getString("lastAdhanPlaybackState", ""));
                result.put("lastAdhanPlaybackDetail", prefs.getString("lastAdhanPlaybackDetail", ""));
                result.put("lastAdhanPlaybackPrayer", prefs.getString("lastAdhanPlaybackPrayer", ""));
                result.put("lastAdhanPlaybackSound", prefs.getString("lastAdhanPlaybackSound", ""));
                result.put("lastAdhanPlaybackStartedAt", prefs.getLong("lastAdhanPlaybackStartedAt", 0L));
                result.put("adhanPlaybackServiceActive", AdhanPlaybackService.isPlaybackActive());
                result.put("adhanMediaPlayerIsPlaying", AdhanPlaybackService.isPlaying());
                android.content.SharedPreferences runtime = getSharedPreferences(
                        "noor_runtime_diagnostics", MODE_PRIVATE);
                result.put("webviewRendererExitCount",
                        runtime.getInt("webviewRendererExitCount", 0));
                result.put("lastWebviewRendererExitAt",
                        runtime.getLong("lastWebviewRendererExitAt", 0L));
                result.put("lastWebviewRendererDidCrash",
                        runtime.getBoolean("lastWebviewRendererDidCrash", false));
                result.put("lastWebviewRendererPssKb",
                        runtime.getLong("lastWebviewRendererPssKb", 0L));
                result.put("lastSystemAvailableMemory",
                        runtime.getLong("lastSystemAvailableMemory", 0L));
                result.put("lastSystemLowMemory",
                        runtime.getBoolean("lastSystemLowMemory", false));
                result.put("manualRendererRetryCount",
                        runtime.getInt("manualRendererRetryCount", 0));
            } catch (org.json.JSONException ignored) { }
            return result.toString();
        }

        @JavascriptInterface
        public String loadWebSettings() {
            try {
                return new org.json.JSONObject(getSharedPreferences(
                        "noor_web_settings", MODE_PRIVATE).getAll()).toString();
            } catch (Exception error) {
                Log.e("NoorWebSettings", "Unable to load saved WebView settings", error);
                return "{}";
            }
        }

        @JavascriptInterface
        public void saveWebSetting(String key, String jsonValue) {
            if (key == null || !key.matches("[A-Za-z0-9_-]{1,80}")
                    || jsonValue == null || jsonValue.length() > 16_384) return;
            try {
                new org.json.JSONTokener(jsonValue).nextValue();
                getSharedPreferences("noor_web_settings", MODE_PRIVATE)
                        .edit().putString(key, jsonValue).apply();
            } catch (Exception ignored) {
                // Ignore malformed preference values; never clear existing settings.
            }
        }

        @JavascriptInterface
        public void configure(double lat, double lng, String timezone, String method,
                              String asr, boolean adhan, boolean reminder, String adhanSound,
                              String fajrSound, double adhanVolume) {
            if (Double.isNaN(lat) || Double.isInfinite(lat) || lat < -90 || lat > 90
                    || Double.isNaN(lng) || Double.isInfinite(lng) || lng < -180 || lng > 180
                    || !isValidTimezone(timezone)) return;

            String safeMethod = oneOf(method, "mwl", "umm", "egypt", "karachi") ? method : "mwl";
            String safeAsr = oneOf(asr, "std", "hanafi") ? asr : "std";
            String safeSound = oneOf(adhanSound, "classic", "aqib", "short", "azemmour", "makkah", "doha", "quseir")
                    ? adhanSound : "doha";
            String safeFajrSound = oneOf(fajrSound, "same", "classic", "aqib", "short", "azemmour", "makkah", "doha", "quseir")
                    ? fajrSound : "same";
            float safeAdhanVolume = Double.isNaN(adhanVolume) || Double.isInfinite(adhanVolume)
                    ? 1.0f : (float) Math.max(0d, Math.min(1d, adhanVolume));

            AlarmPrefs.get(MainActivity.this).edit()
                    .putFloat("latitude", (float) lat)
                    .putFloat("longitude", (float) lng)
                    .putString("timezone", timezone)
                    .putString("method", safeMethod)
                    .putString("asr", safeAsr)
                    .putBoolean("adhan", adhan)
                    .putBoolean("reminder", reminder)
                    .putString("adhanSound", safeSound)
                    .putString("adhanFajrSound", safeFajrSound)
                    .putFloat("adhanVolume", safeAdhanVolume)
                    .apply();
            runOnUiThread(() -> syncAlarmSchedule());
        }

        @JavascriptInterface
        public void preview(String sound, String prayerKey) {
            if (!oneOf(sound, "classic", "aqib", "short", "azemmour", "makkah", "doha", "quseir")
                    || (prayerKey != null && !prayerKey.isEmpty()
                            && !"fajr".equals(prayerKey) && !"general".equals(prayerKey))) return;
            runOnUiThread(() -> {
                Intent service = new Intent(MainActivity.this, AdhanPlaybackService.class)
                        .setAction(AdhanPlaybackService.ACTION_PLAY)
                        .putExtra(PrayerAlarmScheduler.EXTRA_SOUND, sound)
                        .putExtra(PrayerAlarmScheduler.EXTRA_KEY, prayerKey == null ? "" : prayerKey)
                        .putExtra(PrayerAlarmScheduler.EXTRA_PREVIEW, true);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
                else startService(service);
            });
        }

        @JavascriptInterface
        public void stopPreview() {
            runOnUiThread(() -> startService(new Intent(MainActivity.this,
                    AdhanPlaybackService.class).setAction(AdhanPlaybackService.ACTION_STOP_PREVIEW)));
        }

        @JavascriptInterface
        public boolean isAdhanPlaying() {
            return AdhanPlaybackService.isPlaying();
        }

        @JavascriptInterface
        public boolean isAdhanPlaybackActive() {
            return AdhanPlaybackService.isPlaybackActive();
        }

        @JavascriptInterface
        public void stopAdhan() {
            runOnUiThread(() -> startService(new Intent(MainActivity.this,
                    AdhanPlaybackService.class).setAction(AdhanPlaybackService.ACTION_STOP)));
        }

        @JavascriptInterface
        public void configurePlaybackOptions(boolean showAdhanNotification) {
            AlarmPrefs.get(MainActivity.this).edit()
                    .putBoolean("showAdhanNotification", showAdhanNotification)
                    .apply();
            runOnUiThread(() -> startService(new Intent(MainActivity.this,
                    AdhanPlaybackService.class)
                    .setAction(AdhanPlaybackService.ACTION_UPDATE_NOTIFICATION)));
        }

        @JavascriptInterface
        public boolean canScheduleExactAlarms() {
            return hasExactAlarmPermission();
        }

        @JavascriptInterface
        public void requestExactAlarmAccess() {
            runOnUiThread(() -> openExactAlarmSettings());
        }

        @JavascriptInterface
        public boolean hasLocationPermissionForApp() {
            return hasLocationPermission();
        }

        @JavascriptInterface
        public boolean hasCameraPermissionForApp() {
            return hasCameraPermission();
        }

        @JavascriptInterface
        public void openAppDetailsSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception error) {
                    Log.e("NoorPermissions", "Could not open application settings", error);
                }
            });
        }

        @JavascriptInterface
        public boolean canPostNotifications() {
            return hasNotificationPermission();
        }

        @JavascriptInterface
        public void pickAdhanBackgroundImage() {
            runOnUiThread(() -> {
                try {
                    Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    picker.addCategory(Intent.CATEGORY_OPENABLE);
                    picker.setType("image/*");
                    picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(picker, ADHAN_IMAGE_REQUEST);
                } catch (Exception error) {
                    Log.e("NoorAdhanImage", "Could not open the image picker", error);
                }
            });
        }

        @JavascriptInterface
        public String getAdhanBackgroundImageUri() {
            return AlarmPrefs.get(MainActivity.this)
                    .getString("adhanBackgroundImageUri", "");
        }

        @JavascriptInterface
        public void clearAdhanBackgroundImage() {
            String previous = AlarmPrefs.get(MainActivity.this)
                    .getString("adhanBackgroundImageUri", "");
            if (previous != null && !previous.isEmpty()) {
                try {
                    getContentResolver().releasePersistableUriPermission(
                            Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) { }
            }
            AlarmPrefs.get(MainActivity.this).edit()
                    .remove("adhanBackgroundImageUri").apply();
            runOnUiThread(() -> {
                if (webView != null && !webViewRendererGone) {
                    webView.evaluateJavascript(
                            "if(window.refreshNoorAdhanImageStatus)window.refreshNoorAdhanImageStatus();",
                            null);
                }
            });
        }

        @JavascriptInterface
        public void requestNotificationPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33 && !hasPostNotificationsRuntimePermission()) {
                    android.content.SharedPreferences prefs = AlarmPrefs.get(MainActivity.this);
                    boolean alreadyAsked = prefs.getBoolean("notificationPermissionAsked", false);
                    if (alreadyAsked && !shouldShowRequestPermissionRationale(
                            Manifest.permission.POST_NOTIFICATIONS)) {
                        openNotificationSettings();
                        return;
                    }
                    prefs.edit().putBoolean("notificationPermissionAsked", true).apply();
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                            NOTIFICATION_REQUEST);
                } else {
                    openNotificationSettings();
                }
            });
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent;
                    if (Build.VERSION.SDK_INT >= 26) {
                        intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                    } else {
                        intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName()));
                    }
                    startActivity(intent);
                } catch (Exception error) {
                    Log.e("NoorPrayerAlarm", "Could not open notification settings", error);
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception fallbackError) {
                        Log.e("NoorPrayerAlarm", "Could not open application settings", fallbackError);
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean canUseFullScreenIntent() {
            if (Build.VERSION.SDK_INT < 34) return true;
            android.app.NotificationManager manager = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            return manager != null && manager.canUseFullScreenIntent();
        }
        @JavascriptInterface
        public boolean isIgnoringBatteryOptimizations() {
            if (Build.VERSION.SDK_INT < 23) return true;
            android.os.PowerManager power = (android.os.PowerManager) getSystemService(android.content.Context.POWER_SERVICE);
            return power != null && power.isIgnoringBatteryOptimizations(getPackageName());
        }
        @JavascriptInterface
        public void requestBatteryOptimizationExemption() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 23 || isIgnoringBatteryOptimizations()) return;
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("استثناء اختياري من تحسين البطارية")
                        .setMessage("قد يساعد هذا الاستثناء بعض الأجهزة على تقليل تقييد عمل نور الإيمان في الخلفية. لا يضمن وحده وصول الأذان، ولا يغني عن إذن التنبيهات الدقيقة. سيطلب Android موافقتك قبل تطبيق الاستثناء.")
                        .setPositiveButton("متابعة إلى طلب Android", (dialog, which) -> {
                            try {
                                Intent request = new Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:" + getPackageName()));
                                if (request.resolveActivity(getPackageManager()) != null) {
                                    startActivity(request);
                                } else {
                                    openBatteryOptimizationSettings();
                                }
                            } catch (Exception error) {
                                Log.w("NoorPrayerAlarm", "Direct battery exemption request unavailable", error);
                                openBatteryOptimizationSettings();
                            }
                        })
                        .setNegativeButton("إلغاء", null)
                        .show();
            });
        }

        @JavascriptInterface
        public void openBatteryOptimizationSettings() {
            runOnUiThread(() -> {
                try { Intent intent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    if (intent.resolveActivity(getPackageManager()) != null) { startActivity(intent); return; }
                } catch (Exception error) { Log.w("NoorPrayerAlarm", "Battery settings unavailable", error); }
                try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (Exception error) { Log.e("NoorPrayerAlarm", "Could not open app settings", error); }
            });
        }
        @JavascriptInterface
        public void requestFullScreenIntentAccess() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 34 || canUseFullScreenIntent()) {
                    if (webView != null && !webViewRendererGone) webView.evaluateJavascript("if(window.refreshAlarmPermissionStatus)window.refreshAlarmPermissionStatus();", null);
                    return;
                }
                new AlertDialog.Builder(MainActivity.this).setTitle("تفعيل شاشة الأذان على القفل")
                        .setMessage("سيتم نقلك إلى إعدادات النظام؛ فعّل إشعارات ملء الشاشة أو الظهور على شاشة القفل، ثم ارجع إلى التطبيق.")
                        .setPositiveButton("فتح الإعدادات", (dialog, which) -> openFullScreenOrAppSettings())
                        .setNegativeButton("إلغاء", null).show();
            });
        }
        private void openFullScreenOrAppSettings() {
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + getPackageName()));
                    if (intent.resolveActivity(getPackageManager()) != null) { startActivity(intent); return; }
                }
            } catch (Exception error) { Log.w("NoorPrayerAlarm", "Full-screen settings unavailable; opening app details", error); }
            try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
            catch (Exception error) { Log.e("NoorPrayerAlarm", "Could not open app details", error); }
        }

        @JavascriptInterface
        public void configureFaceDownStop(boolean enabled) {
            AlarmPrefs.get(MainActivity.this).edit()
                    .putBoolean("stopAdhanFaceDown", enabled).apply();
            if (AdhanPlaybackService.isPlaybackActive()) {
                runOnUiThread(() -> startService(new Intent(MainActivity.this,
                        AdhanPlaybackService.class)
                        .setAction(AdhanPlaybackService.ACTION_UPDATE_SENSOR_SETTINGS)));
            }
        }

        @JavascriptInterface
        public void configureVolumeKeyStop(boolean enabled) {
            AlarmPrefs.get(MainActivity.this).edit()
                    .putBoolean("stopAdhanVolumeKeys", enabled).apply();
        }

        @JavascriptInterface
        public void configureScreenOffStop(boolean enabled) {
            AlarmPrefs.get(MainActivity.this).edit()
                    .putBoolean("stopAdhanScreenOff", enabled).apply();
            if (AdhanPlaybackService.isPlaybackActive()) {
                runOnUiThread(() -> startService(new Intent(MainActivity.this,
                        AdhanPlaybackService.class)
                        .setAction(AdhanPlaybackService.ACTION_UPDATE_NOTIFICATION)));
            }
        }

        @JavascriptInterface
        public void configurePrayerAdjustments(String offsets) {
            if (offsets == null || offsets.length() > 2048) return;
            String safeOffsets = "{}";
            try {
                org.json.JSONObject parsed = new org.json.JSONObject(offsets);
                for (String key : new String[]{"fajr", "sunrise", "dhuhr", "asr", "maghrib", "isha"}) {
                    parsed.put(key, Math.max(-180, Math.min(180, parsed.optInt(key, 0))));
                }
                safeOffsets = parsed.toString();
            } catch (Exception ignored) {
            }
            AlarmPrefs.get(MainActivity.this).edit()
                    .putString("prayerAdjustments", safeOffsets)
                    .apply();
            runOnUiThread(() -> syncAlarmSchedule());
        }

        @JavascriptInterface
        public void previewSalawat(double volume) {
            if (Double.isNaN(volume) || Double.isInfinite(volume)) return;
            runOnUiThread(() -> {
                Intent service = new Intent(MainActivity.this, DhikrPlaybackService.class)
                        .setAction(DhikrPlaybackService.ACTION_PLAY)
                        .putExtra(DhikrAlarmScheduler.EXTRA_TYPE, "salawat")
                        .putExtra(DhikrAlarmScheduler.EXTRA_VOLUME,
                                (float) Math.max(0d, Math.min(1d, volume)));
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
                else startService(service);
            });
        }

        @JavascriptInterface
        public void configureDhikr(boolean enabled, int every, String type, double volume,
                                   String from, String to) {
            if (!oneOf(type, "subhan", "hamd", "akbar", "salawat")
                    || Double.isNaN(volume) || Double.isInfinite(volume)
                    || !isValidClock(from) || !isValidClock(to)) return;
            int safeEvery = Math.max(5, Math.min(120, every));
            float safeVolume = (float) Math.max(0d, Math.min(1d, volume));
            AlarmPrefs.get(MainActivity.this).edit()
                    .putBoolean("dhikrOn", enabled)
                    .putInt("dhikrEvery", safeEvery)
                    .putString("dhikrType", type)
                    .putFloat("dhikrVol", safeVolume)
                    .putString("dhikrFrom", from)
                    .putString("dhikrTo", to)
                    .apply();
            runOnUiThread(() -> {
                if (enabled) syncAlarmSchedule();
                else {
                    DhikrAlarmScheduler.cancel(MainActivity.this);
                    stopService(new Intent(MainActivity.this, DhikrPlaybackService.class));
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        if (cameraPermissionRequest != null) {
            cameraPermissionRequest.deny();
            cameraPermissionRequest = null;
        }
        if (compassBridge != null) compassBridge.shutdown();
        if (Build.VERSION.SDK_INT >= 33 && backInvokedCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backInvokedCallback);
            backInvokedCallback = null;
        }
        if (webView != null) {
            webView.removeJavascriptInterface("NativeAlarms");
            webView.removeJavascriptInterface("NativeCompass");
            webView.removeJavascriptInterface("NativeTafsir");
            webView.destroy();
        }
        super.onDestroy();
    }
}
