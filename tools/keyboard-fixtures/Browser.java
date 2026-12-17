package dev.androidfly.keyboardfixture;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** A test-only browser for an emulator with no configured Chrome profile. */
public final class Browser extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WebView browser = new WebView(this);
        setContentView(browser);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.getSettings().setAllowFileAccess(false);
        browser.getSettings().setAllowContentAccess(false);
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }
        });
        browser.loadUrl("http://127.0.0.1:8766/keyboard");
    }
}
