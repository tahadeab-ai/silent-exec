package com.silentexec.android;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test-only synthetic screen, no external action or data. */
public final class StrictGenericSyntheticActivity extends Activity {
    private int actions;
    private int phase;
    private TextView marker;

    private int id(String key) {
        int value = getResources().getIdentifier(key, "id", getPackageName());
        if (value == 0) throw new IllegalStateException("Missing fixture ID");
        return value;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (state != null) {
            actions = state.getInt("actions");
            phase = state.getInt("phase");
        }
        showPhase();
    }

    private void countAction() {
        actions++;
        marker.setText("Fixture actions=" + actions);
    }

    private void showPhase() {
        if (phase == 2) {
            FrameLayout empty = new FrameLayout(this);
            empty.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            setContentView(empty);
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        marker = new TextView(this);
        marker.setId(id("strict_generic_marker"));
        marker.setText("Fixture actions=" + actions);
        layout.addView(marker);
        if (phase == 0) {
            Button catalog = new Button(this);
            catalog.setId(id("strict_generic_catalog"));
            catalog.setAllCaps(false);
            catalog.setText("Catalog");
            catalog.setOnClickListener(view -> countAction());
            layout.addView(catalog);
            Button next = new Button(this);
            next.setId(id("strict_generic_negative"));
            next.setText("Show next sample");
            next.setOnClickListener(view -> { phase = 1; showPhase(); });
            layout.addView(next);
        } else {
            // No label or description. The known sensitive cue is exclusively
            // the real resolved resource ID, as in ultra-compact fallback.
            Button sample = new Button(this);
            sample.setId(id("checkout"));
            sample.setText("");
            sample.setContentDescription(null);
            sample.setOnClickListener(view -> countAction());
            layout.addView(sample, new LinearLayout.LayoutParams(160, 80));
            Button empty = new Button(this);
            empty.setId(id("strict_generic_empty"));
            empty.setText("Show empty sample");
            empty.setOnClickListener(view -> { phase = 2; showPhase(); });
            layout.addView(empty);
        }
        setContentView(layout);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("actions", actions);
        state.putInt("phase", phase);
        super.onSaveInstanceState(state);
    }
}
