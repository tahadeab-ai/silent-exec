package com.silentexec.android;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Native Views in the disposable instrumentation APK; no production app code. */
public final class DelayedClickSyntheticActivity extends Activity {
    private int clickCount;
    private TextView state;

    private int fixtureId(String name) {
        int id = getResources().getIdentifier("delayed_click_fixture_" + name, "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Missing fixture resource");
        return id;
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        state = new TextView(this);
        state.setId(fixtureId("state"));
        state.setTextSize(18f);
        state.setText("Waiting for synthetic transition");
        state.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        Button button = new Button(this);
        button.setId(fixtureId("button"));
        button.setText("Open delayed synthetic details");
        button.setAllCaps(false);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        button.setOnClickListener(v -> {
            clickCount++;
            long clickedAt = SystemClock.uptimeMillis();
            // No UI state changes at dispatch; the visible transition is
            // scheduled on the real Activity's main looper, not a fake driver.
            state.postDelayed(() -> {
                long changedAt = SystemClock.uptimeMillis();
                state.setText("Synthetic details count=" + clickCount +
                    " clickAt=" + clickedAt + " changedAt=" + changedAt);
            }, 700L);
        });
        layout.addView(button);
        layout.addView(state);
        setContentView(layout);
    }
}
