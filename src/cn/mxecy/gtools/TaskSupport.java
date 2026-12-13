package cn.mxecy.gtools;

import android.Manifest;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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
    private String active = "";
    private final Runnable endAi = () -> {
        busy = false;
        suppressed = false;
        update();
    };

    private void pauseProtection() {
        manual = false;
        suppressed = busy;
        suppressExecutor = executor;
        release();
    }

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
        if (!active.isEmpty()) return active;
        if (busy || executor) return "任务运行中 · 当前未保护";
        return enabled() ? "自动保护 AI 和执行器 · 当前空闲" : "自动保护已关闭";
    }

    private String protectionLabel() {
        if (enabled()) {
            boolean ai = busy && !suppressed;
            boolean local = executor && !suppressExecutor;
            if (local && ai) return "正在保护 AI 和本地执行器";
            if (local) return "正在保护本地执行器";
            if (ai) return "正在保护 AI 任务";
        }
        return manual ? "已手动开启后台保护" : "";
    }

    void update() {
        String label = protectionLabel();
        if (Objects.equals(label, active)) return;
        if (label.isEmpty()) {
            release();
            return;
        }
        // Android 12 以后不能随意从后台新建前台服务，回到前台时再尝试。
        boolean starting = active.isEmpty();
        if (starting && !activity.resumed()) return;
        try {
            TaskService.start(activity, this, label);
            active = label;
            if (starting) requestNotificationsOnce();
        } catch (RuntimeException denied) {
            if (active.isEmpty() && activity.resumed()) {
                Toast.makeText(activity, "系统未允许后台保护，请检查应用设置", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void release() {
        if (!active.isEmpty()) TaskService.stop(activity, this);
        active = "";
    }

    void stopAll() {
        reset();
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

    void show() {
        boolean paused = active.isEmpty();
        new AlertDialog.Builder(activity).setTitle("后台运行")
                .setMessage(summary() + "\n\n自动模式在识别到当前 AI 会话运行或启动本地执行器时生效。"
                        + "若网页未被识别，请在切出前手动开启。\n\n保护期间保持 CPU 唤醒，耗电会增加。"
                        + "手动开启后请在用完时停止保护。停止保护不会取消 AI 请求。")
                .setPositiveButton(paused ? "手动开启" : "停止保护", (d, w) -> {
                    if (paused) {
                        manual = true;
                        suppressed = suppressExecutor = false;
                        update();
                    } else {
                        pauseProtection();
                    }
                })
                .setNeutralButton(enabled() ? "关闭自动保护" : "开启自动保护", (d, w) -> {
                    settings.edit().putBoolean(AUTO_BACKGROUND, !enabled()).apply();
                    suppressed = suppressExecutor = false;
                    update();
                }).setNegativeButton("关闭", null).show();
    }
}
