package io.github.zakuro.android;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.List;

/**
 * Entry-point {@code MAIN/LAUNCHER} activity for standalone 3DS game APKs built by 3comp.
 *
 * <p>Prepares the standalone game's private save/mod workspace (instant after first launch) and
 * immediately starts {@link Game} with zero-copy byte-range references into this APK's bundled
 * ROM, update, DLC, and {@code nativeLibraryDir/libtitle.so}. Has no dependency on 3comp.
 */
public final class StandaloneLauncher extends Activity {
    static final String EXTRA_RESTART = "standalone_restart";
    private boolean launched;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0B0E17);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        ProgressBar spinner = new ProgressBar(this);
        box.addView(spinner);
        TextView label = new TextView(this);
        label.setText(StandaloneApp.label(this));
        label.setTextColor(Color.WHITE);
        label.setTextSize(18);
        label.setPadding(0, Glass.dp(this, 14), 0, 0);
        box.addView(label);
        root.addView(box, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);
        hideBars();

        startGame(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!launched || intent.getBooleanExtra(EXTRA_RESTART, false)) {
            launched = false;
            startGame(intent);
        }
    }

    private void hideBars() {
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) {
            bars.hide(WindowInsets.Type.systemBars());
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    private void startGame(Intent trigger) {
        if (launched) return;
        launched = true;
        boolean restart = trigger != null && trigger.getBooleanExtra(EXTRA_RESTART, false);
        boolean clearShaders = trigger != null && trigger.getBooleanExtra(Game.CLEAR_SHADERS, false);
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            try {
                if (restart) endGameProcess(app);
                Intent game = StandaloneApp.launchIntent(app);
                if (clearShaders) game.putExtra(Game.CLEAR_SHADERS, true);
                if (restart) game.addFlags(GameLaunch.FRESH_TASK);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    try {
                        GameLaunch.start(this, game);
                        finish();
                    } catch (Exception e) {
                        showError(e.getMessage());
                    }
                });
            } catch (Exception e) {
                Log.e(StandaloneApp.TAG, "Failed to launch standalone game", e);
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                runOnUiThread(() -> showError(msg));
            }
        }, "standalone-launch").start();
    }

    private void showError(String message) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Could not start " + StandaloneApp.label(this))
                .setMessage(message == null ? "Unknown error." : message)
                .setCancelable(false)
                .setPositiveButton("Close", (d, w) -> finish())
                .show();
    }

    /** Ends this standalone app's `:game` process cleanly before restarting it with new settings. */
    private static void endGameProcess(android.content.Context app) {
        String target = app.getPackageName() + ":game";
        ActivityManager am = app.getSystemService(ActivityManager.class);
        if (am == null) return;
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            int pid = gameProcessPid(am, target);
            if (pid < 0) return;
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
        int pid = gameProcessPid(am, target);
        if (pid >= 0) {
            Process.killProcess(pid);
            long killWait = System.currentTimeMillis() + 1500;
            while (System.currentTimeMillis() < killWait && gameProcessPid(am, target) >= 0) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private static int gameProcessPid(ActivityManager am, String processName) {
        List<ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
        if (running == null) return -1;
        for (ActivityManager.RunningAppProcessInfo p : running) {
            if (processName.equals(p.processName)) return p.pid;
        }
        return -1;
    }
}
