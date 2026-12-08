package com.anis.fpsmeter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Floating real-time FPS counter.
 * Needs root: it reads the frame timestamps of the foreground app's layer from
 * "dumpsys SurfaceFlinger --latency" once per second and counts the frames
 * that were really presented during the last second.
 *
 * Which apps get the counter is read from the batmode module's list file.
 * Start it with extra "all"=true to show the counter on every app (test mode).
 */
public class OverlayService extends Service {

    static final String LIST = "/data/adb/batmode/showfps_apps";
    static final String FG_CMD =
        "dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity=|mResumedActivity|ResumedActivity:'";
    static final Pattern FG_PAT = Pattern.compile(" u\\d+ ([A-Za-z0-9_.]+)/");

    static final long WIN = 400000000L; // measuring window: last 0.4 s

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private TextView tv;
    private WindowManager.LayoutParams lp;
    private boolean shown = false;
    private volatile boolean running = false;
    private volatile boolean allMode = false;
    private Thread worker;
    private Root root;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        allMode = intent != null && intent.getBooleanExtra("all", false);
        goForeground();
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (worker == null) {
            running = true;
            worker = new Thread(this::loop, "fps-worker");
            worker.start();
        }
        return START_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("fps", "FPS counter", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "fps")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("FPS counter is running")
            .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(7, n);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        if (root != null) root.close();
        ui.post(this::removeView);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- sampling

    private void loop() {
        root = new Root();
        String fg = "", layersFor = "", active = null;
        boolean want = false;
        List<String> layers = new ArrayList<>();
        long slowAt = 0, layersAt = 0;
        double cur = 0;

        while (running) {
            try {
                long t = SystemClock.elapsedRealtime();
                if (t - slowAt >= 1000) {
                    // once per second: read the app list, find the foreground app and the busiest layer
                    slowAt = t;
                    Set<String> apps = new HashSet<>();
                    if (!allMode) {
                        for (String l : root.run("cat " + LIST + " 2>/dev/null").split("\n")) {
                            if (!l.trim().isEmpty()) apps.add(l.trim());
                        }
                        if (apps.isEmpty()) {
                            ui.post(this::stopSelf);
                            break;
                        }
                    }
                    fg = parseFg(root.run(FG_CMD));
                    want = !fg.isEmpty() && (allMode || apps.contains(fg));
                    if (want) {
                        if (!fg.equals(layersFor) || t - layersAt > 3000) {
                            layers = findLayers(fg);
                            layersFor = fg;
                            layersAt = t;
                        }
                        double best = -1;
                        active = null;
                        for (String layer : layers) {
                            double f = fps(layer);
                            if (f > best) { best = f; active = layer; }
                        }
                        cur = Math.max(best, 0);
                    }
                } else if (want && active != null) {
                    // between those checks: only re-measure the active layer (fast)
                    cur = fps(active);
                }
                if (want) show(cur); else hide();
            } catch (IOException e) {
                root.close();
            } catch (Exception ignored) { }
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
    }

    private String parseFg(String out) {
        Matcher m = FG_PAT.matcher(out);
        return m.find() ? m.group(1) : "";
    }

    private List<String> findLayers(String pkg) throws IOException {
        List<String> surf = new ArrayList<>(), main = new ArrayList<>();
        for (String l : root.run("dumpsys SurfaceFlinger --list 2>/dev/null").split("\n")) {
            l = l.trim();
            if (l.isEmpty() || !l.contains(pkg)) continue;
            if (l.startsWith("Background for") || l.startsWith("Bounds for")) continue;
            if (l.startsWith("SurfaceView")) surf.add(l); else main.add(l);
        }
        List<String> all = new ArrayList<>(surf);
        all.addAll(main);
        return all.size() > 4 ? all.subList(0, 4) : all;
    }

    /** real FPS of one layer: frames actually presented during the last 0.4 s */
    private double fps(String layer) throws IOException {
        String out = root.run("dumpsys SurfaceFlinger --latency '" + layer + "' 2>/dev/null");
        long now = System.nanoTime();
        String[] lines = out.split("\n");
        long min = Long.MAX_VALUE, max = 0;
        int n = 0;
        for (int i = 1; i < lines.length; i++) {
            String[] t = lines[i].trim().split("\\s+");
            if (t.length < 3) continue;
            long v;
            try { v = Long.parseLong(t[1]); } catch (NumberFormatException e) { continue; }
            if (v <= 0 || v == Long.MAX_VALUE) continue;
            if (v > now - WIN && v <= now + 200000000L) {
                n++;
                if (v < min) min = v;
                if (v > max) max = v;
            }
        }
        if (n >= 2 && max > min) return (n - 1) * 1e9 / (max - min);
        return n * 1e9 / WIN;
    }

    // ----------------------------------------------------------------- overlay

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void ensureView() {
        if (tv != null) return;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        tv = new TextView(this);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(170, 0, 0, 0));
        bg.setCornerRadius(dp(10));
        tv.setBackground(bg);
        lp = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        final SharedPreferences prefs = getSharedPreferences("pos", MODE_PRIVATE);
        lp.x = prefs.getInt("x", 0);
        lp.y = prefs.getInt("y", dp(44));

        // drag the counter with your finger to move it; the position is remembered
        final int[] st = new int[4];
        tv.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    st[0] = (int) e.getRawX(); st[1] = (int) e.getRawY();
                    st[2] = lp.x; st[3] = lp.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    lp.x = st[2] + (int) e.getRawX() - st[0];
                    lp.y = Math.max(0, st[3] + (int) e.getRawY() - st[1]);
                    try { wm.updateViewLayout(tv, lp); } catch (Exception ignored) { }
                    return true;
                case MotionEvent.ACTION_UP:
                    prefs.edit().putInt("x", lp.x).putInt("y", lp.y).apply();
                    return true;
            }
            return false;
        });
    }

    private void show(final double fps) {
        ui.post(() -> {
            ensureView();
            String num = String.format(Locale.US, "%.1f", fps);
            SpannableStringBuilder sb = new SpannableStringBuilder("FPS " + num);
            sb.setSpan(new ForegroundColorSpan(Color.parseColor("#B0B0B0")), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan(10, true), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(Color.WHITE), 4, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), 4, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan(14, true), 4, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            tv.setText(sb);
            if (!shown) {
                try { wm.addView(tv, lp); shown = true; } catch (Exception ignored) { }
            }
        });
    }

    private void hide() { ui.post(this::removeView); }

    private void removeView() {
        if (shown && tv != null) {
            try { wm.removeView(tv); } catch (Exception ignored) { }
            shown = false;
        }
    }

    // -------------------------------------------------------------- root shell

    static class Root {
        private static final String END = "__FPS_END__";
        private Process p;
        private BufferedReader r;
        private OutputStreamWriter w;

        private void start() throws IOException {
            p = new ProcessBuilder("su").redirectErrorStream(true).start();
            r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            w = new OutputStreamWriter(p.getOutputStream());
        }

        synchronized String run(String cmd) throws IOException {
            if (p == null) start();
            w.write(cmd + "\necho " + END + "\n");
            w.flush();
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                if (line.equals(END)) break;
                sb.append(line).append('\n');
            }
            if (line == null) {
                close();
                throw new IOException("root shell closed");
            }
            return sb.toString();
        }

        synchronized void close() {
            try { if (p != null) p.destroy(); } catch (Exception ignored) { }
            p = null;
        }
    }
}
