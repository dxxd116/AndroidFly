package dev.androidfly.focusfixture;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.widget.Button;

/** Receives test input only on the emulator's second display. */
public final class Secondary extends Activity {
    private int count;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY) {
            finish();
            return;
        }
        Button button = new Button(this);
        button.setText("Emulator second screen");
        button.setOnClickListener(view -> {
            // Android can move an existing task when an emulator slot is recreated.
            int display = view.getDisplay().getDisplayId();
            if (display == Display.DEFAULT_DISPLAY) return;
            button.setText("Pulse " + (++count));
            Log.i("FlyFocus", "Pulse " + count + " on " + display);
        });
        setContentView(button);
    }
}
