package com.silentexec.android;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A second owned window; no action target. */
public final class StrictGenericDirectAlternateActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("API30 fixture required");
        int margin = Math.round(16 * getResources().getDisplayMetrics().density);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(margin, margin * 4, margin, margin);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + margin, Math.max(safe.top, margin * 2) + margin,
                    safe.right + margin, safe.bottom + margin);
            return insets;
        });
        TextView title = new TextView(this);
        int id = getResources().getIdentifier("strict_direct_alternate", "id", getPackageName());
        if (id == 0) throw new IllegalStateException("Missing fixture resource");
        title.setId(id);
        title.setText("Alternate fixture window");
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setMinHeight(margin * 3);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        content.addView(title);
        setContentView(content);
        content.requestApplyInsets();
    }
}
