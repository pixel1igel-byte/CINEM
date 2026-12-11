package com.cinem.production;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.Window;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private WebView webView;
    private LocalDatabase database;
    private volatile String pendingSharedUrl;
    private volatile boolean pageReady = false;

    private class CinemBridge {
        @JavascriptInterface public String getAll() { return database.all().toString(); }
        @JavascriptInterface public boolean put(String record) { return database.put(record); }
        @JavascriptInterface public boolean remove(String id) { return database.remove(id); }
        @JavascriptInterface public boolean importBackup(String json) { return database.replaceAll(json); }
        @JavascriptInterface public void importPortfolio(String url, String requestId) {
            new Thread(() -> {
                JSONObject result = PortfolioImporter.importProfile(url);
                runOnUiThread(() -> {
                    if (webView == null) return;
                    String callback = "window.CINEM_PORTFOLIO_IMPORT_RESULT && window.CINEM_PORTFOLIO_IMPORT_RESULT(" +
                        JSONObject.quote(requestId) + "," + result.toString() + ")";
                    webView.evaluateJavascript(callback, null);
                });
            }, "CINEM-Portfolio-Import").start();
        }
        @JavascriptInterface public void openExternalUrl(String url) {\n            try {\n                PortfolioImporter.validatePublicUrl(url);\n                Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));\n                startActivity(intent);\n            } catch (Exception e) {\n                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Ссылка не может быть открыта.", Toast.LENGTH_SHORT).show());\n            }\n        }\n        @JavascriptInterface public void downloadPortfolioMedia(String url, String mediaId, String recordId) {
            new Thread(() -> {
                String localUrl = "";
                String error = "";
                try {
                    JSONObject result = PortfolioImporter.saveMedia(MainActivity.this, url);
                    localUrl = result.optString("localUrl");
                } catch (Exception e) {
                    error = e.getMessage() == null ? "Не удалось сохранить файл." : e.getMessage();
                }
                final String savedUrl = localUrl;
                final String failure = error;
                runOnUiThread(() -> {
                    if (webView == null) return;
                    String callback = "window.CINEM_MEDIA_SAVED && window.CINEM_MEDIA_SAVED(" +
                        JSONObject.quote(mediaId) + "," + JSONObject.quote(recordId) + "," + JSONObject.quote(savedUrl) + "," +
                        JSONObject.quote(failure) + ")";
                    webView.evaluateJavascript(callback, null);
                });
            }, "CINEM-Media-Download").start();
        }
        @JavascriptInterface public void copy(String value) {
            ClipboardManager cm = (ClipboardManager)getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("CINEM backup", value));
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                "Резервная копия скопирована", Toast.LENGTH_SHORT).show());
        }
        @JavascriptInterface public String platform() { return "android-sqlite"; }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        database = new LocalDatabase(this);
        getWindow().setStatusBarColor(Color.rgb(11, 11, 10));
        getWindow().getDecorView().setSystemUiVisibility(0);
        getWindow().setNavigationBarColor(Color.rgb(11, 11, 10));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.rgb(10, 10, 11));
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setDefaultTextEncodingName("UTF-8");
        webView.addJavascriptInterface(new CinemBridge(), "CinemNative");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                deliverSharedUrl();
            }
        });
        setContentView(webView);
        handleIncomingIntent(getIntent());
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared == null) return;
        Matcher matcher = Pattern.compile("https?://[^\\s<>\\\"]+").matcher(shared);
        if (matcher.find()) {
            pendingSharedUrl = matcher.group().replaceAll("[),.]+$", "");
            deliverSharedUrl();
        }
    }

    private void deliverSharedUrl() {
        final String url = pendingSharedUrl;
        if (url == null || webView == null || !pageReady) return;
        pendingSharedUrl = null;
        String script = "if(window.CINEM_IMPORT_SHARED_URL){window.CINEM_IMPORT_SHARED_URL(" +
            JSONObject.quote(url) + ");}else{window.CINEM_PENDING_SHARED_URL=" +
            JSONObject.quote(url) + ";}";
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    @Override public void onBackPressed() {
        if (webView == null) { super.onBackPressed(); return; }
        webView.evaluateJavascript(
            "(function(){return !!(window.CINEM_HANDLE_BACK && window.CINEM_HANDLE_BACK());})()",
            value -> { if (!"true".equals(value)) super.onBackPressed(); }
        );
    }

    @Override protected void onDestroy() {
        if (webView != null) webView.destroy();
        if (database != null) database.close();
        super.onDestroy();
    }
}