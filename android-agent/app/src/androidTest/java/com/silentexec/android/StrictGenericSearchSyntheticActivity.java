package com.silentexec.android;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Actual owned search screen, no accounts, files, model or network. */
public class StrictGenericSearchSyntheticActivity extends Activity {
    private int clicks;
    private int textChanges;
    private int submits;
    private String lastText = "";
    private TextView marker;
    private LinearLayout content;
    private Button search;
    private EditText inputField;
    private int replacements;

    protected boolean opensSearchInput() { return true; }
    protected boolean allowsFieldReplacement() { return false; }

    private int id(String name) {
        int value = getResources().getIdentifier(name, "id", getPackageName());
        if (value == 0) throw new IllegalStateException("Missing fixture resource");
        return value;
    }
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
    private void updateMarker() {
        marker.setText("Fixture search=" + clicks + " text=" + textChanges + " submit=" + submits);
    }
    private void lifecycleFact(String stage) {
        Log.i("StrictSearchFixture", (allowsFieldReplacement() ? "replacement" :
                opensSearchInput() ? "positive" : "negative") + " " + stage);
    }
    @Override public void onCreate(Bundle state) {
        lifecycleFact("create");
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("API30 fixture required");
        content = new LinearLayout(this);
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
        marker.setId(id("strict_search_marker"));
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        marker.setGravity(Gravity.CENTER_VERTICAL);
        marker.setTextSize(16f);
        marker.setMinHeight(dp(48));
        updateMarker();
        content.addView(marker, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        search = new Button(this);
        search.setId(id("search_button"));
        search.setAllCaps(false);
        search.setText("Search");
        search.setMinHeight(dp(48));
        search.setOnClickListener(view -> {
            clicks++;
            updateMarker();
            if (opensSearchInput()) openInput();
        });
        content.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (allowsFieldReplacement()) {
            Button replace = new Button(this);
            replace.setId(id("strict_search_replace_input"));
            replace.setAllCaps(false);
            replace.setText("Replace input");
            replace.setMinHeight(dp(48));
            replace.setOnClickListener(view -> replaceInputOnce());
            content.addView(replace, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        setContentView(content);
        content.requestFocus();
        content.requestApplyInsets();
        lifecycleFact("content");
    }
    @Override protected void onResume() {
        super.onResume();
        lifecycleFact("resume");
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) lifecycleFact("focus_true");
    }
    private void openInput() {
        int index = content.indexOfChild(search);
        content.removeView(search);
        inputField = newBlankInput();
        content.addView(inputField, index, inputLayout());
    }
    private LinearLayout.LayoutParams inputLayout() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private void replaceInputOnce() {
        if (!allowsFieldReplacement() || inputField == null || replacements != 0 ||
                clicks != 1 || textChanges != 0 || submits != 0 || !lastText.isEmpty() ||
                inputField.getText().length() != 0) return;
        int index = content.indexOfChild(inputField);
        if (index < 0) return;
        // A genuinely new platform View with identical resource, label,
        // layout and blank text. No changes to independent visible counters.
        EditText replacement = newBlankInput();
        content.removeView(inputField);
        inputField = replacement;
        content.addView(inputField, index, inputLayout());
        replacements++;
        content.requestFocus();
        lifecycleFact("field_replaced");
    }
    private EditText newBlankInput() {
        EditText field = new EditText(this);
        field.setId(id("search_input"));
        // Actual blank field; neither placeholder text nor content-description
        // fallback can be mistaken for entered content.
        field.setHint(null);
        field.setContentDescription(null);
        field.setSaveEnabled(false);
        field.setSingleLine(true);
        field.setMinHeight(dp(56));
        field.setShowSoftInputOnFocus(false);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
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
        return field;
    }
}
