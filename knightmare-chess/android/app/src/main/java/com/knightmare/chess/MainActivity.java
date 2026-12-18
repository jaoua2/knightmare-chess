package com.knightmare.chess;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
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
        setContentView(web);

        if (saved != null) web.restoreState(saved);
        else if (server != null) web.loadUrl("http://127.0.0.1:" + server.port() + "/");
        else web.loadData("<body style='background:#22091A;color:#f7ede8;font:18px sans-serif;padding:24px'>"
                + "The game could not start its built-in server. Close the app completely and open it again.</body>", "text/html", "UTF-8");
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

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
