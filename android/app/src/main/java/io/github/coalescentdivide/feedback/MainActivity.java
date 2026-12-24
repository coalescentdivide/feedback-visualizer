package io.github.coalescentdivide.feedback;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;

/** Shows the visualizer's page full screen and gives it what a browser tab can't have. */
public class MainActivity extends Activity {
    private static final String TAG = "FeedbackPage";
    // Google keeps this address free for apps' own files. It is https, which the camera insists on.
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/index.html";
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_FILE = 2;

    private static final class Ask {
        final String[] permissions;
        final Runnable then;

        Ask(String[] permissions, Runnable then) {
            this.permissions = permissions;
            this.then = then;
        }
    }

    private final Queue<Ask> asks = new ArrayDeque<>();
    private WebView web;
    private PhoneAudio phoneAudio;
    private FileSaver saver;
    private ValueCallback<Uri[]> fileCallback;
    private boolean prompting, prompted, visible, phoneAudioWanted;
    private int topInset;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        phoneAudio = new PhoneAudio(this);
        saver = new FileSaver(getContentResolver());

        web = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener(this::applyInsets);
        setContentView(root);
        setUpWeb();

        // Both prompts now, one after the other, so the page starts with its picture and sound ready.
        ask(new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, () -> {
            // Not before: the first time, Android explains full screen in a box that would cover the prompts.
            prompted = true;
            goFullscreen();
            web.loadUrl(HOME);
        });
    }

    private void setUpWeb() {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true); // for the automated tests
        }
        web.setBackgroundColor(Color.BLACK);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true); // the files you pick
        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                String scheme = String.valueOf(url.getScheme());
                return scheme.equals("https") || scheme.equals("http") ? serve(url) : null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (HOST.equals(request.getUrl().getHost())) return false;
                open(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                sendTopInset();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.e(TAG, "the page's process ended, crashed=" + detail.didCrash());
                recreate();
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                grant(request);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                chooseFile(callback, params);
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, m.messageLevel() + " " + m.message() + " (line " + m.lineNumber() + ")");
                return true;
            }
        });
    }

    /** Everything the page asks for comes from the app's own files. */
    private WebResourceResponse serve(Uri url) {
        if (HOST.equals(url.getHost())) {
            String path = String.valueOf(url.getPath());
            if (path.equals("/index.html")) return asset("index.html", "text/html");
        } else if ("fonts.googleapis.com".equals(url.getHost())) {
            // The page asks for Roboto, which every Android phone already has.
            return response(200, "OK", "text/css", new ByteArrayInputStream(new byte[0]));
        }
        return response(404, "Not Found", "text/plain", new ByteArrayInputStream(new byte[0]));
    }

    private WebResourceResponse asset(String name, String type) {
        try {
            InputStream in = getAssets().open(name);
            return response(200, "OK", type, in);
        } catch (IOException e) {
            throw new IllegalStateException("The app is missing " + name, e);
        }
    }

    private static WebResourceResponse response(int code, String reason, String type, InputStream body) {
        return new WebResourceResponse(type, type.startsWith("text/") ? "utf-8" : null, code, reason,
                Collections.singletonMap("Access-Control-Allow-Origin", "*"), body);
    }

    // ---------- permissions ----------

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Asks for what is missing, then runs the next step whatever the answer. Android allows one prompt at a time. */
    private void ask(String[] permissions, Runnable then) {
        asks.add(new Ask(permissions, then));
        nextAsk();
    }

    private void nextAsk() {
        while (!prompting && !asks.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (String p : asks.peek().permissions) if (!has(p)) missing.add(p);
            if (!missing.isEmpty()) {
                prompting = true;
                requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
                return;
            }
            asks.remove().then.run();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code != REQ_PERMISSIONS || !prompting) return;
        prompting = false;
        asks.remove().then.run();
        nextAsk();
    }

    /** The page wants the camera or the microphone. */
    private void grant(PermissionRequest request) {
        if (!HOST.equals(request.getOrigin().getHost())) {
            request.deny();
            return;
        }
        List<String> needed = new ArrayList<>();
        for (String r : request.getResources()) {
            String p = permissionFor(r);
            if (p != null) needed.add(p);
        }
        ask(needed.toArray(new String[0]), () -> {
            List<String> granted = new ArrayList<>();
            for (String r : request.getResources()) {
                String p = permissionFor(r);
                if (p != null && has(p)) granted.add(r);
            }
            // All or nothing, as in a browser. The page asks again for the picture alone.
            if (granted.size() == request.getResources().length) request.grant(granted.toArray(new String[0]));
            else request.deny();
        });
    }

    private static String permissionFor(String resource) {
        switch (resource) {
            case PermissionRequest.RESOURCE_VIDEO_CAPTURE: return Manifest.permission.CAMERA;
            case PermissionRequest.RESOURCE_AUDIO_CAPTURE: return Manifest.permission.RECORD_AUDIO;
            default: return null;
        }
    }

    // ---------- files ----------

    private void chooseFile(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = callback;
        String type = params.getAcceptTypes().length > 0 ? params.getAcceptTypes()[0] : "";
        // Phones label preset files in different ways, so for those every file is offered.
        if (!type.startsWith("audio/") && !type.startsWith("video/")) type = "*/*";
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type);
        try {
            startActivityForResult(pick, REQ_FILE);
        } catch (ActivityNotFoundException e) {
            fileCallback = null;
            callback.onReceiveValue(null);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != REQ_FILE || fileCallback == null) return;
        fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
        fileCallback = null;
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "nothing can open " + intent, e);
        }
    }

    // ---------- what the page can call ----------

    private final class Bridge {
        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (PackageManager.NameNotFoundException e) {
                return "?";
            }
        }

        @JavascriptInterface
        public void start() {
            runOnUiThread(() -> {
                phoneAudioWanted = true;
                ask(new String[] {Manifest.permission.RECORD_AUDIO}, MainActivity.this::updatePhoneAudio);
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                phoneAudioWanted = false;
                updatePhoneAudio();
            });
        }

        @JavascriptInterface
        public String read() {
            return phoneAudio.read();
        }

        @JavascriptInterface
        public String readLong() {
            return phoneAudio.readLong();
        }

        @JavascriptInterface
        public int saveOpen(String name, String type) {
            return saver.open(name, type);
        }

        @JavascriptInterface
        public boolean saveChunk(int id, String base64) {
            return saver.write(id, base64);
        }

        @JavascriptInterface
        public boolean saveClose(int id, boolean keep) {
            return saver.close(id, keep);
        }

        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> open(Intent.createChooser(
                    new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)));
        }
    }

    /** Listens only while the page wants it and the app is on screen. */
    private void updatePhoneAudio() {
        if (!phoneAudioWanted || !visible) phoneAudio.stop();
        else if (has(Manifest.permission.RECORD_AUDIO)) phoneAudio.start();
        else phoneAudio.denied();
    }

    // ---------- the window ----------

    @SuppressWarnings("deprecation") // Android 10 has only the old way
    private void goFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController bars = getWindow().getDecorView().getWindowInsetsController();
            if (bars == null) return;
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /** The picture runs under the camera hole at the top. The page moves its buttons below it. */
    @SuppressWarnings("deprecation")
    private WindowInsets applyInsets(View root, WindowInsets insets) {
        DisplayCutout cutout = insets.getDisplayCutout();
        int left = 0, right = 0, keyboard;
        topInset = 0;
        if (cutout != null) {
            left = cutout.getSafeInsetLeft();
            right = cutout.getSafeInsetRight();
            topInset = cutout.getSafeInsetTop();
        }
        if (Build.VERSION.SDK_INT >= 30) {
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            keyboard = ime.bottom;
        } else {
            keyboard = insets.getSystemWindowInsetBottom();
        }
        root.setPadding(left, 0, right, keyboard);
        sendTopInset();
        return insets.consumeSystemWindowInsets();
    }

    private void sendTopInset() {
        // Ask the window again: at some starts the first answer comes before it reaches under the hole.
        WindowInsets now = web.getRootWindowInsets();
        DisplayCutout cutout = now == null ? null : now.getDisplayCutout();
        if (cutout != null) topInset = cutout.getSafeInsetTop();
        float css = topInset / getResources().getDisplayMetrics().density;
        Log.i(TAG, "camera hole: " + topInset + " px, " + css + " css px");
        web.evaluateJavascript("document.documentElement.style.setProperty('--st','" + css + "px')", null);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && prompted) {
            goFullscreen();
            web.post(this::sendTopInset);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        updatePhoneAudio();
    }

    @Override
    protected void onStop() {
        visible = false;
        updatePhoneAudio();
        super.onStop();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("!!(window.appBack&&appBack())", handled -> {
            if (!"true".equals(handled)) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() {
        phoneAudio.stop();
        web.destroy();
        super.onDestroy();
    }
}
