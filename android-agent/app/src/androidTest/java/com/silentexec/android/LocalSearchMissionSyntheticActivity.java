package com.silentexec.android;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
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
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Collections;

/** Disposable separate test APK. Only the actual mission may launch this component. */
public final class LocalSearchMissionSyntheticActivity extends Activity {
    static final String PREFS = "local_search_mission_fixture";
    private static final String[] KEYS = {"starts", "invalid", "clicks", "text_changes", "exact_text", "submits"};
    private static final String EXPECTED_TEXT = "fixture query";
    private LinearLayout content;
    private TextView marker;
    private Button search;
    private String previousText = "";
    private int launchOrdinal;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (saved != null || Build.VERSION.SDK_INT < 30)
            throw new IllegalStateException("Fresh API30 fixture required");
        recordStart(getIntent());
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        recordStart(intent);
        render();
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }
    private void recordStart(Intent intent) {
        boolean exact = intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
            && Collections.singleton(Intent.CATEGORY_LAUNCHER).equals(intent.getCategories())
            && getComponentName().equals(intent.getComponent())
            && intent.getData() == null && intent.getType() == null
            && intent.getSelector() == null && intent.getClipData() == null
            && (intent.getExtras() == null || intent.getExtras().isEmpty())
            && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0;
        SharedPreferences p = prefs();
        SharedPreferences.Editor edit = p.edit();
        for (String key : KEYS) edit.putInt(key, p.getInt(key, 0));
        launchOrdinal = p.getInt("starts", 0) + 1;
        if (!edit.putInt("starts", launchOrdinal).putInt("invalid",
                p.getInt("invalid", 0) + (exact ? 0 : 1)).commit())
            throw new IllegalStateException("Synthetic fixture start commit failed");
        if (!exact || launchOrdinal < 1 || launchOrdinal > 2)
            throw new IllegalStateException("Unexpected fixture launch");
    }
    private void increment(String key, boolean exactText) {
        SharedPreferences p = prefs();
        SharedPreferences.Editor edit = p.edit().putInt(key, p.getInt(key, 0) + 1);
        if (exactText) edit.putInt("exact_text", p.getInt("exact_text", 0) + 1);
        if (!edit.commit()) throw new IllegalStateException("Synthetic action counter commit failed");
        updateMarker();
    }
    private int id(String name) {
        int value = getResources().getIdentifier(name, "id", getPackageName());
        if (value == 0) throw new IllegalStateException("Missing synthetic fixture resource");
        return value;
    }
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
    private void updateMarker() {
        SharedPreferences p = prefs();
        marker.setText("Fixture starts=" + p.getInt("starts", 0) + " invalid=" + p.getInt("invalid", 0)
            + " search=" + p.getInt("clicks", 0) + " text=" + p.getInt("text_changes", 0)
            + " exact=" + p.getInt("exact_text", 0) + " submit=" + p.getInt("submits", 0));
    }
    private void render() {
        previousText = "";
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
        marker.setId(id("local_search_mission_marker"));
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        marker.setGravity(Gravity.CENTER_VERTICAL);
        marker.setTextSize(16f);
        marker.setMinHeight(dp(48));
        updateMarker();
        content.addView(marker, layout());
        search = new Button(this);
        search.setId(id("search_button"));
        search.setAllCaps(false);
        search.setText("Search");
        search.setMinHeight(dp(48));
        search.setOnClickListener(view -> {
            increment("clicks", false);
            // Two deterministic native scenarios, each triggered by a real
            // new launch of the exact same advertised component. Only the
            // first Search opens a field; the second is a no-navigation case.
            if (launchOrdinal == 1) openInput();
        });
        content.addView(search, layout());
        setContentView(content);
        content.requestFocus();
        content.requestApplyInsets();
    }
    private LinearLayout.LayoutParams layout() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private void openInput() {
        content.removeView(search);
        EditText field = new EditText(this);
        field.setId(id("search_input"));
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
                if (!previousText.equals(value)) {
                    previousText = value;
                    increment("text_changes", EXPECTED_TEXT.equals(value));
                }
            }
        });
        field.setOnEditorActionListener((view, actionId, event) -> {
            increment("submits", false);
            return true;
        });
        content.addView(field, layout());
    }
}
