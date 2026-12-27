package com.silentexec.android;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Native Views in the standalone instrumentation APK. Deliberately Java:
 * a test APK launched in its own process must not depend on Kotlin runtime
 * classes supplied only by the instrumented target application's classloader.
 */
public final class YouTubeCompoundSyntheticActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        showHome();
    }

    private int fixtureId(String name) {
        int value = getResources().getIdentifier("yt_fixture_" + name, "id", getPackageName());
        if (value == 0) throw new IllegalStateException("Missing fixture resource");
        return value;
    }

    private LinearLayout layout(String name) {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (name != null) view.setId(fixtureId(name));
        return view;
    }

    private Button button(String key, String label, Runnable action) {
        Button view = new Button(this);
        view.setId(fixtureId(key));
        view.setText(label);
        view.setAllCaps(false);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private TextView label(String key, String text) {
        TextView view = new TextView(this);
        view.setId(fixtureId(key));
        view.setText(text);
        view.setTextSize(18f);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        return view;
    }

    private EditText field(String text) {
        EditText view = new EditText(this);
        view.setId(fixtureId("query"));
        view.setSingleLine(true);
        view.setText(text);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        return view;
    }

    private void showHome() {
        LinearLayout root = layout(null);
        root.addView(button("search", "Search fixture", this::showSearch));
        setContentView(root);
    }

    private void showSearch() {
        EditText query = field("");
        LinearLayout root = layout(null);
        root.addView(query);
        root.addView(button("submit", "Submit fixture query", () -> showResults(query.getText().toString())));
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        setContentView(root);
    }

    private void showResults(String queryText) {
        LinearLayout root = layout(null);
        root.addView(field(queryText));
        root.addView(label("top", "Synthetic first results"));
        LinearLayout results = layout("results");
        if ("none".equals(queryText)) {
            // A genuine empty result list still occupies a visible, accessible
            // region. No child row is fabricated for the zero-results oracle.
            results.setMinimumHeight(Math.round(48f * getResources().getDisplayMetrics().density));
            results.setContentDescription("No synthetic videos");
        }
        if ("ambiguous".equals(queryText)) results.addView(label("unknown", "Unknown row"));
        if (!"none".equals(queryText)) {
            results.addView(label("ad", "Sponsored"));
            results.addView(button("video", "Synthetic first video",
                () -> showPlayer("Synthetic first video", "adplay".equals(queryText))));
            results.addView(button("video", "Synthetic second video",
                () -> showPlayer("Synthetic second video", false)));
        }
        root.addView(results);
        root.addView(button("home", "Return home", this::showHome));
        setContentView(root);
    }

    private void showPlayer(String title, boolean ad) {
        LinearLayout root = layout("player");
        root.addView(label("title", title));
        if (ad) root.addView(label("player_ad", "Sponsored playback"));
        root.addView(button("home", "Return home", this::showHome));
        setContentView(root);
    }
}
