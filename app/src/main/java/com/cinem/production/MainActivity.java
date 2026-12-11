package com.cinem.production;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.Window;
import android.graphics.Color;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.widget.Toast;

public class MainActivity extends Activity {
    private WebView webView;
    private LocalDatabase database;
    private class CinemBridge {
        @JavascriptInterface public String getAll() { return database.all().toString(); }
        @JavascriptInterface public boolean put(String record) { return database.put(record); }
        @JavascriptInterface public boolean remove(String id) { return database.remove(id); }
        @JavascriptInterface public boolean importBackup(String json) { return database.replaceAll(json); }
        @JavascriptInterface public void copy(String value) {
            ClipboardManager cm=(ClipboardManager)getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("CINEM backup",value));
            runOnUiThread(() -> Toast.makeText(MainActivity.this,"Резервная копия скопирована",Toast.LENGTH_SHORT).show());
        }
        @JavascriptInterface public String platform() { return "android-sqlite"; }
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state); requestWindowFeature(Window.FEATURE_NO_TITLE);
        database=new LocalDatabase(this);
        getWindow().setStatusBarColor(Color.rgb(10,10,11));
        getWindow().setNavigationBarColor(Color.rgb(10,10,11));
        webView=new WebView(this); webView.setBackgroundColor(Color.rgb(10,10,11));
        webView.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            view.setPadding(0, top, 0, bottom);
            return insets;
        });
        WebSettings s=webView.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true); s.setAllowFileAccess(true); s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false); s.setDefaultTextEncodingName("UTF-8");
        webView.addJavascriptInterface(new CinemBridge(),"CinemNative");
        webView.setWebViewClient(new WebViewClient()); webView.setWebChromeClient(new WebChromeClient());
        setContentView(webView); webView.loadUrl("file:///android_asset/index.html");
    }
    @Override public void onBackPressed() {
        if (webView == null) { super.onBackPressed(); return; }
        webView.evaluateJavascript("(function(){return !!(window.CINEM_HANDLE_BACK && window.CINEM_HANDLE_BACK());})()", value -> {
            if (!"true".equals(value)) super.onBackPressed();
        });
    }
    @Override protected void onDestroy() {
        if(webView!=null)webView.destroy(); if(database!=null)database.close(); super.onDestroy();
    }
}