package com.silentexec.android;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Keep synthetic controls wholly inside the actual API35 edge-to-edge safe area. */
    private void showInsetContent(ViewGroup content) {
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("API30 fixture required");
        final int margin = dp(16);
        // A safe initial top margin covers the short interval before real insets arrive.
        content.setPadding(margin, dp(64), margin, margin);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + margin, Math.max(safe.top, dp(32)) + margin,
                    safe.right + margin, safe.bottom + margin);
            return insets;
        });
        setContentView(content);
        content.requestApplyInsets();
    }

    private void showPhase() {
        if (phase == 2) {
            FrameLayout empty = new FrameLayout(this);
            empty.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            showInsetContent(empty);
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        marker = new TextView(this);
        marker.setId(id("strict_generic_marker"));
        marker.setText("Fixture actions=" + actions);
        marker.setGravity(Gravity.CENTER_VERTICAL);
        marker.setMinHeight(dp(48));
        marker.setTextSize(16f);
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        layout.addView(marker, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (phase == 0) {
            Button catalog = new Button(this);
            catalog.setId(id("strict_generic_catalog"));
            catalog.setAllCaps(false);
            catalog.setText("Catalog");
            catalog.setOnClickListener(view -> countAction());
            catalog.setMinHeight(dp(48));
            layout.addView(catalog, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            Button next = new Button(this);
            next.setId(id("strict_generic_negative"));
            next.setText("Show next sample");
            next.setOnClickListener(view -> { phase = 1; showPhase(); });
            next.setMinHeight(dp(48));
            layout.addView(next);
        } else if (phase == 1) {
            // No label or description. The known sensitive cue is exclusively
            // the real resolved resource ID, as in ultra-compact fallback.
            Button sample = new Button(this);
            sample.setId(id("checkout"));
            sample.setText("");
            sample.setContentDescription(null);
            sample.setOnClickListener(view -> countAction());
            layout.addView(sample, new LinearLayout.LayoutParams(dp(160), dp(80)));
            Button next = new Button(this);
            next.setId(id("strict_generic_next"));
            next.setText("Show next sample");
            next.setOnClickListener(view -> { phase = 3; showPhase(); });
            next.setMinHeight(dp(48));
            layout.addView(next);
        } else if (phase == 3) {
            // A separate visible, noneditable label is the ONLY credential cue.
            // The field has an ordinary text input type, neutral resource ID,
            // no labelFor, hint, description, or password transformation.
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            layout.setFocusableInTouchMode(true);
            TextView label = new TextView(this);
            label.setId(id("strict_generic_label"));
            label.setText("Password");
            label.setMinHeight(dp(48));
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            layout.addView(label);
            EditText input = new EditText(this);
            input.setId(id("strict_generic_input"));
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setSingleLine(true);
            input.setText("");
            input.setHint(null);
            input.setContentDescription(null);
            input.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            layout.addView(input, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
            Button empty = new Button(this);
            empty.setId(id("strict_generic_empty"));
            empty.setAllCaps(false);
            empty.setText("Show empty sample");
            empty.setOnClickListener(view -> { phase = 2; showPhase(); });
            empty.setMinHeight(dp(48));
            layout.addView(empty);
        } else throw new IllegalStateException("Unexpected fixture phase");
        showInsetContent(layout);
        if (phase == 3) layout.requestFocus();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("actions", actions);
        state.putInt("phase", phase);
        super.onSaveInstanceState(state);
    }
}
