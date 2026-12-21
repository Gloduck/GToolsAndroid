package cn.mxecy.gtools;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.lang.ref.WeakReference;

/** 前台服务和页面同进程。仅保护当前用户发起的会话，不在重启后恢复命令。 */
public final class TaskService extends Service {
    static final String CHANNEL = "editor_tasks";
    private static final String STOP = "editor.stop";
    private static final String LABEL = "label";
    private static final String SESSION = "session";
    private static final int ID = 72;
    private static WeakReference<TaskSupport> owner = new WeakReference<>(null);
    private static int session;
    private int serving;
    private PowerManager.WakeLock lock;

    static void start(MainActivity activity, TaskSupport tasks, String label) {
        // 切页会复用同一个 TaskSupport，用会话号区分旧通知、排队的启动请求和销毁回调。
        TaskSupport previous = owner.get();
        int next = previous == tasks ? session : session + 1;
        activity.startForegroundService(new Intent(activity, TaskService.class)
                .putExtra(SESSION, next).putExtra(LABEL, label));
        if (previous != tasks) {
            session = next;
            owner = new WeakReference<>(tasks);
            if (previous != null) previous.serviceStopped();
        }
    }

    static void stop(MainActivity activity, TaskSupport tasks) {
        if (owner.get() == tasks) {
            owner.clear();
            activity.stopService(new Intent(activity, TaskService.class));
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                getPackageName() + ":EditorTask");
        lock.setReferenceCounted(false);
    }

    private Notification notification(String label) {
        // 更新语言时同步通知渠道的显示名称。
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, AppLanguage.getString(R.string.task_channel), NotificationManager.IMPORTANCE_LOW));
        Intent show = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, TaskService.class).setAction(STOP).putExtra(SESSION, serving);
        PendingIntent cancel = PendingIntent.getService(this, serving, stop, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.task).setContentTitle(AppLanguage.getString(R.string.app_name))
                .setContentIntent(open).setContentText(label)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, AppLanguage.getString(R.string.task_stop_all), cancel).build());
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        TaskSupport tasks = owner.get();
        if (tasks == null || intent == null) {
            stopSelfResult(id);
            return START_NOT_STICKY;
        }
        if (intent.getIntExtra(SESSION, 0) != session) return START_NOT_STICKY;
        if (STOP.equals(intent.getAction())) {
            tasks.stopAll();
            return START_NOT_STICKY;
        }

        serving = session;
        try {
            startForeground(ID, notification(intent.getStringExtra(LABEL)));
            if (!lock.isHeld()) lock.acquire();
            if (!lock.isHeld()) throw new IllegalStateException(AppLanguage.getString(R.string.task_cpu_unavailable));
        } catch (RuntimeException denied) {
            owner.clear();
            tasks.serviceStopped();
            stopSelfResult(id);
            return START_NOT_STICKY;
        }
        tasks.serviceStarted();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        TaskSupport tasks = owner.get();
        if (serving == session && tasks != null) {
            owner.clear();
            tasks.serviceStopped();
        }
        if (lock.isHeld()) lock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
