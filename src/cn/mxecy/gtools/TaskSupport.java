package cn.mxecy.gtools;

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
        if (!requested.isEmpty()) return "后台保护启动中";
        if (busy || executor) return "任务运行中 · 当前未保护";
        if (manual) return "手动保护未生效";
        return enabled() ? "自动保护 AI 和执行器 · 当前空闲" : "自动保护已关闭";
    }

    boolean aiTaskRunning() { return busy; }

    private boolean protectAi() { return busy && !suppressed && enabled(); }

    private String protectionLabel() {
        if (executor && !suppressExecutor && enabled()) {
            return protectAi() ? "正在保护 AI 和本地执行器" : "正在保护本地执行器";
        }
        if (protectAi()) return "正在保护 AI 任务";
        return manual ? "已手动开启后台保护" : "";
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
                    Toast.makeText(activity, "系统未允许后台保护，请检查应用设置", Toast.LENGTH_LONG).show();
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
        return summary() + "\n\n任务通知：" + (visible ? "已开启" : "已关闭")
                + "\n系统后台限制：" + (restricted ? "已限制" : "未限制")
                + "\n电池优化：" + (exempt ? "已豁免" : "已启用");
    }

    private Button settingsButton(String label, Intent intent) {
        Button button = new Button(activity);
        button.setText(label);
        button.setOnClickListener(view -> {
            try {
                activity.startActivity(intent);
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                Toast.makeText(activity, "请在系统设置中打开本应用的详情", Toast.LENGTH_LONG).show();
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
        actions.addView(settingsButton("通知设置", new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)));
        actions.addView(settingsButton("应用详情", new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg))));
        panel.addView(actions);
        TextView help = new TextView(activity);
        help.setText("后台任务中断时，可在应用详情中检查后台用电限制。"
                + "\n\n自动保护在识别到 AI 任务或启动本地执行器时生效。若未识别到任务，可在切出前手动开启。"
                + "\n\n保护期间保持 CPU 唤醒，耗电会增加。手动开启后请在用完时停止保护。停止保护不会取消 AI 请求。");
        panel.addView(help);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(panel);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("后台运行").setView(scroll)
                .setPositiveButton("手动开启", (d, w) -> setManual(requested.isEmpty()))
                .setNeutralButton(enabled() ? "关闭自动保护" : "开启自动保护", (d, w) -> {
                    settings.edit().putBoolean(AUTO_BACKGROUND, !enabled()).apply();
                    suppressed = suppressExecutor = false;
                    update();
                }).setNegativeButton("关闭", null).show();
        // 服务确认、任务结束及从系统设置返回后，刷新当前弹窗，无需轮询。
        refreshDialog = () -> {
            status.setText(systemStatus());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(requested.isEmpty() ? "手动开启" : "停止保护");
        };
        dialog.setOnDismissListener(d -> refreshDialog = null);
        refreshDialog.run();
    }
}
