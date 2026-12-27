package com.silentexec.android;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Collections;

/** A real separate test-APK launcher. The harness never prelaunches this activity. */
public final class ExplicitAppLaunchSyntheticActivity extends Activity {
    private static final String PREFS = "explicit_launcher_fixture";

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved == null) recordStart(getIntent());
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        recordStart(intent);
        render();
    }

    private void recordStart(Intent intent) {
        boolean exact = intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
            && Collections.singleton(Intent.CATEGORY_LAUNCHER).equals(intent.getCategories())
            && getComponentName().equals(intent.getComponent())
            && intent.getData() == null && intent.getType() == null
            && intent.getSelector() == null && intent.getClipData() == null
            && (intent.getExtras() == null || intent.getExtras().isEmpty())
            && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0;
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.edit().putInt("starts", prefs.getInt("starts", 0) + 1)
            .putInt("invalid", prefs.getInt("invalid", 0) + (exact ? 0 : 1)).commit()) {
            throw new IllegalStateException("Synthetic fixture counter commit failed");
        }
    }

    private void render() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int id = getResources().getIdentifier("explicit_launcher_fixture_marker", "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Synthetic fixture marker missing");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        TextView title = new TextView(this);
        title.setText("Fixture Atlas");
        title.setTextSize(20f);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.addView(title);
        TextView marker = new TextView(this);
        marker.setId(id);
        marker.setTextSize(18f);
        marker.setText("Fixture starts=" + prefs.getInt("starts", 0) + " invalid=" + prefs.getInt("invalid", 0));
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.addView(marker);
        setContentView(root);
    }
}
