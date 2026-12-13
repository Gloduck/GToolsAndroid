package cn.mxecy.gtools;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import java.lang.ref.WeakReference;

/** 前台服务和页面同进程。仅保护当前用户发起的会话，不在重启后恢复命令。 */
public final class TaskService extends Service {
    private static final String CHANNEL = "editor_tasks";
    private static final String STOP = "editor.stop";
    private static final String LABEL = "label";
    private static final int ID = 72;
    private static WeakReference<TaskSupport> owner = new WeakReference<>(null);
    private PowerManager.WakeLock lock;
    private Notification.Builder notification;

    static void start(MainActivity activity, TaskSupport tasks, String label) {
        owner = new WeakReference<>(tasks);
        activity.startForegroundService(new Intent(activity, TaskService.class).putExtra(LABEL, label));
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
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "编辑器后台任务", NotificationManager.IMPORTANCE_LOW));
        lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                getPackageName() + ":EditorTask");
        lock.setReferenceCounted(false);
        notification = createNotification();
    }

    private Notification.Builder createNotification() {
        Intent show = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, TaskService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.task).setContentTitle("GTools 编辑器")
                .setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, "停止保护和执行器", stop).build());
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        TaskSupport tasks = owner.get();
        if (tasks == null || intent == null || STOP.equals(intent.getAction())) {
            if (tasks != null) tasks.stopAll();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(ID, notification.setContentText(intent.getStringExtra(LABEL)).build());
        // 与前台服务同生命周期，任务结束、离开页面或手动停止时释放。
        if (!lock.isHeld()) lock.acquire();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (lock.isHeld()) lock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
