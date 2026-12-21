package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Objects;

/** 自动识别 AI 任务、手动保护和本机执行器共享一条前台通知。 */
final class TaskSupport {
    private static final String AUTO_BACKGROUND = "autoBackground";
    private static final String ASKED_NOTIFICATIONS = "askedForTaskNotifications";
    private static final int AI_IDLE_DELAY_MS = 3500;
    private final MainActivity activity;
    private final SharedPreferences settings;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean busy;
    private boolean manual;
    private boolean suppressed;
    private boolean executor;
    private boolean suppressExecutor;
    private String requested = "";
    private boolean running;
    private Runnable refreshDialog;
    private final Runnable endAi = () -> {
        busy = false;
        suppressed = false;
        update();
    };

    TaskSupport(MainActivity activity, SharedPreferences settings) {
        this.activity = activity;
        this.settings = settings;
    }

    void busy(boolean value) {
        handler.removeCallbacks(endAi);
        if (value) {
            busy = true;
            update();
        } else if (busy) {
            // 连续多轮之间可能短暂处于空闲状态。
            handler.postDelayed(endAi, AI_IDLE_DELAY_MS);
        }
    }

    void executor(boolean value) {
        executor = value;
        if (!value) suppressExecutor = false;
        update();
    }

    private boolean enabled() { return settings.getBoolean(AUTO_BACKGROUND, true); }

    String summary() {
        if (running) return requested;
        if (!requested.isEmpty()) return getString(R.string.task_starting);
        if (busy || executor) return getString(R.string.task_unprotected);
        if (manual) return getString(R.string.task_manual_failed);
        return enabled() ? getString(R.string.task_auto_idle) : getString(R.string.task_auto_off);
    }

    boolean aiTaskRunning() { return busy; }

    private boolean protectAi() { return busy && !suppressed && enabled(); }

    private String protectionLabel() {
        if (executor && !suppressExecutor && enabled()) {
            return protectAi() ? getString(R.string.task_ai_executor) : getString(R.string.task_executor);
        }
        if (protectAi()) return getString(R.string.task_ai);
        return manual ? getString(R.string.task_manual) : "";
    }

    void update() {
        String label = protectionLabel();
        if (label.isEmpty()) {
            release();
            return;
        }
        // onPause 后窗口可能仍可见。首次启动只尝试到 onStop，回到前台时再重试。
        if (!Objects.equals(label, requested) && (!requested.isEmpty() || activity.started())) {
            try {
                TaskService.start(activity, this, label);
                requested = label;
            } catch (RuntimeException denied) {
                if (requested.isEmpty() && activity.resumed()) {
                    Toast.makeText(activity, getString(R.string.task_denied), Toast.LENGTH_LONG).show();
                }
            }
        }
        applyProtection();
    }

    // startForegroundService 返回只说明系统收到启动请求，前台服务持锁后才确认保护生效。
    void serviceStarted() {
        running = true;
        applyProtection();
    }

    void serviceStopped() {
        requested = "";
        running = false;
        applyProtection();
    }

    private void applyProtection() {
        // 只有本机执行器运行时无需保持网页活跃。
        activity.setTaskProtection(running && (manual || protectAi()));
        if (running && activity.resumed()) requestNotificationsOnce();
        if (refreshDialog != null) refreshDialog.run();
    }

    private void release() {
        boolean started = !requested.isEmpty();
        serviceStopped();
        if (started) TaskService.stop(activity, this);
    }

    private void setManual(boolean value) {
        manual = value;
        // 停止保护不会取消网页上的 AI 任务，当前任务结束前不自动重新开启。
        suppressed = !manual && busy;
        suppressExecutor = !manual && executor;
        update();
    }

    void stopAll() {
        setManual(false);
        activity.local.stop(true);
    }

    void reset() {
        handler.removeCallbacks(endAi);
        busy = manual = suppressed = executor = suppressExecutor = false;
        release();
    }

    private void requestNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33 || settings.getBoolean(ASKED_NOTIFICATIONS, false)) return;
        settings.edit().putBoolean(ASKED_NOTIFICATIONS, true).apply();
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 704);
        }
    }

    private String systemStatus() {
        NotificationManager notifications = activity.getSystemService(NotificationManager.class);
        NotificationChannel channel = notifications.getNotificationChannel(TaskService.CHANNEL);
        boolean visible = notifications.areNotificationsEnabled()
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
        boolean restricted = activity.getSystemService(ActivityManager.class).isBackgroundRestricted();
        boolean exempt = activity.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(activity.getPackageName());
        return summary() + "\n\n" + getString(R.string.task_status,
                getString(visible ? R.string.status_on : R.string.status_off),
                getString(restricted ? R.string.task_restricted : R.string.task_unrestricted),
                getString(exempt ? R.string.task_exempt : R.string.status_enabled));
    }

    private Button settingsButton(String label, Intent intent) {
        Button button = new Button(activity);
        button.setText(label);
        button.setOnClickListener(view -> {
            try {
                activity.startActivity(intent);
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                Toast.makeText(activity, getString(R.string.task_open_settings), Toast.LENGTH_LONG).show();
            }
        });
        return button;
    }

    void show() {
        int padding = activity.dp(20);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(padding, padding / 2, padding, 0);
        TextView status = new TextView(activity);
        panel.addView(status);
        LinearLayout actions = new LinearLayout(activity);
        String pkg = activity.getPackageName();
        actions.addView(settingsButton(getString(R.string.task_notification_settings), new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)));
        actions.addView(settingsButton(getString(R.string.task_app_info), new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg))));
        panel.addView(actions);
        TextView help = new TextView(activity);
        help.setText(getString(R.string.task_help));
        panel.addView(help);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(panel);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.background_tasks)).setView(scroll)
                .setPositiveButton(getString(R.string.task_enable_manual), (d, w) -> setManual(requested.isEmpty()))
                .setNeutralButton(enabled() ? getString(R.string.task_disable_auto) : getString(R.string.task_enable_auto), (d, w) -> {
                    settings.edit().putBoolean(AUTO_BACKGROUND, !enabled()).apply();
                    suppressed = suppressExecutor = false;
                    update();
                }).setNegativeButton(getString(R.string.action_close), null).show();
        // 服务确认、任务结束及从系统设置返回后，刷新当前弹窗，无需轮询。
        refreshDialog = () -> {
            status.setText(systemStatus());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(requested.isEmpty() ? getString(R.string.task_enable_manual) : getString(R.string.task_stop_protection));
        };
        dialog.setOnDismissListener(d -> refreshDialog = null);
        refreshDialog.run();
    }
}
