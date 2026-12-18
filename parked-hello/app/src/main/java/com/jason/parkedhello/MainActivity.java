package com.jason.parkedhello;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shows which display it's on and lets you hide the system bars (to test full screen). */
public class MainActivity extends Activity {
    private TextView info;
    private boolean barsHidden = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(20, 40, 90));

        TextView title = new TextView(this);
        title.setText(getString(R.string.app_name) + " 0.1");
        title.setTextSize(32);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER);

        info = new TextView(this);
        info.setTextSize(18);
        info.setTextColor(Color.WHITE);
        info.setGravity(Gravity.CENTER);
        info.setPadding(16, 16, 16, 16);

        Button toggle = new Button(this);
        toggle.setText("Hide bars");
        toggle.setTextSize(22);
        toggle.setOnClickListener(v -> {
            barsHidden = !barsHidden;
            applyBars();
            toggle.setText(barsHidden ? "Show bars" : "Hide bars");
        });

        root.addView(title);
        root.addView(info);
        root.addView(toggle);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyBars();
        updateInfo();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateInfo();
    }

    private void applyBars() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        if (barsHidden) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
            c.show(WindowInsets.Type.systemBars());
        }
    }

    private void updateInfo() {
        Display d = getDisplay();
        DisplayMetrics m = getResources().getDisplayMetrics();
        info.setText("category: " + getString(R.string.category)
                + "\ndisplay: " + (d == null ? "?" : d.getDisplayId() + " " + d.getName())
                + "\nwindow: " + m.widthPixels + " x " + m.heightPixels + " @ " + m.densityDpi + " dpi");
    }
}
