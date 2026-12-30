package com.knightmare.chess;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * The whole app: it runs the game server inside the phone and shows the game page in a WebView.
 *
 * Because the server runs on the phone, everything works with no computer:
 * games against the Easy, Medium and Hard bots, and pass-and-play on one screen.
 * The server also listens on the phone's Wi-Fi address, so friends on the same network
 * can join tables hosted on this phone, and the "Another server" box on the first page
 * opens tables running on a computer instead.
 */
public class MainActivity extends Activity {

    // one server per app process, so games survive screen rotation and switching apps
    private static Engine.Http server;
    private WebView web;
    private Money money;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (server == null) {
            final byte[] page = readAsset("index.html");
            try {
                server = Engine.Http.start(8765, 20, () -> page);
            } catch (Exception e) {
                server = null;
            }
        }

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#22091A"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);   // remembers your name and seats
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                // game servers (http) open inside the app; ordinary web links open in the browser
                if ("http".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        // decks, adventure progress and your name live in the app itself, so they follow you
        // to tables on any server you open (a web page's own storage is tied to its address)
        web.addJavascriptInterface(new Store(getSharedPreferences("runic", Context.MODE_PRIVATE)), "RCStore");
        money = new Money(this, web);
        web.addJavascriptInterface(money, "RCAds");
        // Android 15 draws apps under the status and navigation bars: keep the game inside the visible area
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#22091A"));
        root.addView(web);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets b = insets.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(b.left, b.top, b.right, b.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        // Android 13 and newer report the back gesture here; onBackPressed below serves the older ones
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }

        if (saved != null) web.restoreState(saved);
        else if (server != null) web.loadUrl("http://127.0.0.1:" + server.port() + "/");
        else web.loadData("<body style='background:#22091A;color:#f7ede8;font:18px sans-serif;padding:24px'>"
                + "The game could not start its built-in server. Close the app completely and open it again.</body>", "text/html", "UTF-8");
    }

    static class Store {
        private final SharedPreferences prefs;
        Store(SharedPreferences p) { prefs = p; }
        @JavascriptInterface public String get(String key) { return prefs.getString(key, ""); }
        @JavascriptInterface public void set(String key, String value) {
            if (value == null || value.isEmpty()) prefs.edit().remove(key).apply();
            else prefs.edit().putString(key, value).apply();
        }
    }

    private byte[] readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    private void goBack() {
        if (web.canGoBack()) web.goBack();
        else moveTaskToBack(true);   // leave the app, but keep the game in progress
    }

    @Override
    public void onBackPressed() { goBack(); }

    @Override
    protected void onDestroy() {
        if (money != null) money.close();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
