package com.silentexec.android;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Two immediate native-view transitions in the disposable test APK only. */
public final class GenericAgentTwoStepSyntheticActivity extends Activity {
    private int catalogClicks;
    private int detailsClicks;

    private int fixtureId(String key) {
        int id = getResources().getIdentifier("generic_agent_fixture_" + key, "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Missing synthetic fixture ID");
        return id;
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        render();
    }

    private void render() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

        TextView state = new TextView(this);
        state.setId(fixtureId("state"));
        state.setTextSize(18f);
        state.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

        final String stage;
        if (catalogClicks == 0 && detailsClicks == 0) stage = "Stage A";
        else if (catalogClicks == 1 && detailsClicks == 0) stage = "Stage B";
        else if (catalogClicks == 1 && detailsClicks == 1) stage = "Stage C";
        else stage = "Unexpected";
        state.setText(stage + " count=" + catalogClicks + "/" + detailsClicks);
        layout.addView(state);

        if (stage.equals("Stage A") || stage.equals("Stage B")) {
            final boolean catalog = stage.equals("Stage A");
            Button button = new Button(this);
            button.setId(fixtureId(catalog ? "catalog" : "details"));
            button.setText(catalog ? "Open catalog" : "Open details");
            button.setAllCaps(false);
            button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            // Count actual effects, even if a stale listener somehow fires.
            // No timer, delayed verifier condition, gesture injection or fake driver.
            button.setOnClickListener(v -> {
                if (catalog) catalogClicks++;
                else detailsClicks++;
                render();
            });
            layout.addView(button);
        }
        setContentView(layout);
    }
}
