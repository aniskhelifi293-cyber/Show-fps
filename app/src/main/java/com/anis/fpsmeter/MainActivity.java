package com.anis.fpsmeter;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {

    private TextView status;
    private boolean testing = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int p = (int) (20 * getResources().getDisplayMetrics().density);
        root.setPadding(p, p * 2, p, p);

        TextView title = new TextView(this);
        title.setText("FPS Meter");
        title.setTextSize(24);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, p, 0, p);
        root.addView(status);

        Button grant = new Button(this);
        grant.setText("1) Allow draw over other apps");
        grant.setOnClickListener(v -> startActivity(new Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))));
        root.addView(grant);

        Button test = new Button(this);
        test.setText("2) Test: show FPS on every app");
        test.setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) { refresh(); return; }
            Intent i = new Intent(this, OverlayService.class).putExtra("all", true);
            if (testing) { stopService(i); testing = false; test.setText("2) Test: show FPS on every app"); }
            else { startForegroundService(i); testing = true; test.setText("Stop test"); }
        });
        root.addView(test);

        TextView help = new TextView(this);
        help.setText("\nTo use it only on chosen apps: open the Battery / Performance module in your "
            + "root manager > SHOW FPS FOR APPS > pick an app > Enable.\n\nRoot is required.");
        help.setTextSize(14);
        root.addView(help);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        status.setText(Settings.canDrawOverlays(this)
            ? "Overlay permission: granted"
            : "Overlay permission: NOT granted yet");
    }
}
