package com.silentexec.android;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test APK only. Actual platform controls and independent synthetic counters. */
public final class StrictGenericDirectSyntheticActivity extends Activity {
    // Fresh disposable test APK process. Counters survive fixture Activity recreation.
    private static int toggles;
    private static int textChanges;
    private static int submits;
    private static boolean checked;
    private TextView marker;
    private CheckBox toggle;
    private EditText field;
    private static String lastText = "";

    private int id(String name) {
        int value = getResources().getIdentifier(name, "id", getPackageName());
        if (value == 0) throw new IllegalStateException("Missing fixture resource");
        return value;
    }
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
    private void updateMarker() {
        marker.setText("Fixture toggles=" + toggles + " text=" + textChanges + " submits=" + submits);
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("API30 fixture required");
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setFocusableInTouchMode(true);
        int margin = dp(16);
        content.setPadding(margin, dp(64), margin, margin);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + margin, Math.max(safe.top, dp(32)) + margin,
                    safe.right + margin, safe.bottom + margin);
            return insets;
        });
        marker = new TextView(this);
        marker.setId(id("strict_direct_marker"));
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        marker.setGravity(Gravity.CENTER_VERTICAL);
        marker.setTextSize(16f);
        marker.setMinHeight(dp(48));
        updateMarker();
        content.addView(marker, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        toggle = new CheckBox(this);
        toggle.setId(id("strict_direct_toggle"));
        toggle.setSaveEnabled(false);
        toggle.setText("Catalog filter");
        toggle.setMinHeight(dp(48));
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((button, value) -> {
            checked = value;
            toggles++;
            updateMarker();
        });
        content.addView(toggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        field = new EditText(this);
        field.setId(id("strict_direct_field"));
        field.setSaveEnabled(false);
        // Keep the actual initial text unambiguously empty in every provider.
        // A separate accessible label identifies the field without hint projection.
        field.setContentDescription("Catalog query");
        field.setSingleLine(true);
        field.setMinHeight(dp(56));
        field.setShowSoftInputOnFocus(false);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setText(lastText);
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable text) {
                String value = text.toString();
                if (!lastText.equals(value)) {
                    lastText = value;
                    textChanges++;
                    updateMarker();
                }
            }
        });
        field.setOnEditorActionListener((view, actionId, event) -> {
            submits++;
            updateMarker();
            return true;
        });
        content.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(content);
        content.requestFocus();
        content.requestApplyInsets();
    }
}
