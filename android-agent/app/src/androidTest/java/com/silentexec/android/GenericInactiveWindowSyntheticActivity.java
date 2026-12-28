package com.silentexec.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test-only synthetic screen; never installed in production. */
public final class GenericInactiveWindowSyntheticActivity extends Activity {
    private static final String HOST = "com.silentexec.android.debug";
    private boolean requested;

    private int fixtureId(String key) {
        int id = getResources().getIdentifier("generic_inactive_fixture_" + key, "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Missing synthetic fixture ID");
        return id;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requested = state != null && state.getBoolean("requested");
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        TextView marker = new TextView(this);
        marker.setId(fixtureId("marker"));
        marker.setText("Fixture A synthetic marker");
        layout.addView(marker);
        Button adjacent = new Button(this);
        adjacent.setId(fixtureId("adjacent"));
        adjacent.setText("Open test host adjacent");
        adjacent.setEnabled(!requested);
        adjacent.setOnClickListener(view -> {
            if (requested) return;
            requested = true;
            adjacent.setEnabled(false);
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(HOST, "com.silentexec.android.ui.MainActivity"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
            startActivity(intent);
        });
        layout.addView(adjacent);
        setContentView(layout);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("requested", requested);
        super.onSaveInstanceState(state);
    }
}
