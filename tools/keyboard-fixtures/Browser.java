package dev.androidfly.keyboardfixture;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A test-only browser for an emulator with no configured Chrome profile. */
public final class Browser extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (getIntent().getBooleanExtra("liveBar", false)) {
            showLiveBarFixture();
            return;
        }
        if (getIntent().getBooleanExtra("liveRecovery", false)) {
            showRecoveryFixture();
            return;
        }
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

    /** A surface with no accessibility click action, under the initial Live bar. */
    private void showLiveBarFixture() {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.WHITE);
        TextView result = new TextView(this);
        result.setText("Blue taps 0");
        result.setTextColor(Color.BLACK);
        result.setTextSize(22);
        int[] taps = {0};
        View blue = new View(this);
        blue.setBackgroundColor(0xff3864de);
        blue.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        blue.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                result.setText("Blue taps " + ++taps[0]);
                result.setBackgroundColor(taps[0] % 2 == 0 ? 0xff98cbad : 0xffffce78);
            }
            return true;
        });
        layout.addView(blue, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (160 * density)));
        layout.addView(result, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (110 * density)));
        setContentView(layout);
    }

    /** Explicit emulator test mode. Its first accepted click changes no visible state. */
    private void showRecoveryFixture() {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.WHITE);
        layout.setPadding((int) (24 * density), (int) (200 * density), (int) (24 * density), 0);
        TextView result = new TextView(this);
        result.setText("No result yet");
        result.setTextColor(Color.BLACK);
        result.setTextSize(20);
        result.setPadding((int) (12 * density), (int) (12 * density),
                (int) (12 * density), (int) (12 * density));
        int[] counts = {0, 0};

        Button quiet = recoveryButton("Quiet action");
        quiet.setOnClickListener(view -> counts[0]++);
        Button change = recoveryButton("Change result");
        change.setOnClickListener(view -> {
            counts[1]++;
            result.setText("Quiet taps " + counts[0] + ". Change taps " + counts[1] + ".");
            result.setBackgroundColor(0xff75c9a2);
        });
        layout.addView(quiet);
        layout.addView(change);
        layout.addView(result, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (110 * density)));
        setContentView(layout);
    }

    private Button recoveryButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(Color.BLACK);
        button.setBackgroundColor(0xffdedede);
        button.setStateListAnimator(null);
        button.setFocusable(false);
        button.setFocusableInTouchMode(false);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        return button;
    }
}
