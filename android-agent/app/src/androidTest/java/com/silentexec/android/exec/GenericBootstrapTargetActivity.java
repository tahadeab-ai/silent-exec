package com.silentexec.android.exec;

import android.app.Activity;
import android.os.Bundle;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Separate instrumentation APK package, not an app-owned SilentExec window. */
public final class GenericBootstrapTargetActivity extends Activity {
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(32, 32, 32, 32);
        TextView title = new TextView(this);
        title.setText("Moonlight Desk");
        title.setTextSize(24);
        content.addView(title);
        CheckBox compact = new CheckBox(this);
        compact.setText("Compact view");
        compact.setMinHeight(72);
        content.addView(compact);
        CheckBox focus = new CheckBox(this);
        focus.setText("Focus mode");
        focus.setMinHeight(72);
        content.addView(focus);
        setContentView(content);
    }
}
