package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 启动和权限选择只接受本机原生界面的操作，网页只能反馈配对结果。 */
final class LocalExecutor {
    private final MainActivity activity;
    private final WorkingDirectories directories;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorEngine engine;
    private WebView page;
    private String url;
    private String mode;
    private String directory;
    private boolean paired;
    private final Runnable timeout = () -> fail("启动或连接超时，请检查网页版本和网络");

    LocalExecutor(MainActivity activity) {
        this.activity = activity;
        directories = new WorkingDirectories(new File(activity.getFilesDir(), "projects"));
        directory = directories.projects.getAbsolutePath();
    }

    String summary() {
        if (engine == null) return "未启动 · 普通 / Root";
        return mode + (paired ? " · 已连接" : url == null ? " · 正在启动" : " · 正在连接");
    }

    private void notifyUser(String text) {
        if (!activity.isDestroyed() && !activity.isFinishing()) {
            Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
        }
    }

    private TextView message(String text) {
        TextView label = new TextView(activity);
        label.setText(text);
        label.setTextSize(14);
        label.setPadding(0, 12, 0, 12);
        label.setTextIsSelectable(true);
        return label;
    }

    void show(WebView view, EditorAddress address) {
        if (engine != null) showLogs(engine);
        else new LaunchDialog().show(view, address);
    }

    private ScrollView scrollable(View content) {
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        return scroll;
    }

    private void showLogs(ExecutorEngine selected) {
        TextView logs = message("");
        logs.setTypeface(Typeface.MONOSPACE);
        int pad = activity.dp(20);
        logs.setPadding(pad, 0, pad, pad);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("本地执行器")
                .setView(scrollable(logs)).setPositiveButton("关闭", null)
                .setNegativeButton("停止执行器", (d, w) -> {
                    if (engine == selected) stop(true);
                }).show();
        Runnable update = new Runnable() {
            @Override public void run() {
                if (engine != selected) {
                    dialog.dismiss();
                    return;
                }
                String text = summary() + "\n" + (url == null ? "" : url + "\n") + directory
                        + "\n\n运行日志\n\n" + selected.logs();
                if (!text.contentEquals(logs.getText())) logs.setText(text);
                main.postDelayed(this, 1000);
            }
        };
        dialog.setOnDismissListener(d -> main.removeCallbacks(update));
        update.run();
    }

    private final class LaunchDialog {
        private final EditText path = new EditText(activity);
        private final CheckBox root = new CheckBox(activity);
        private final ExecutorService io = Executors.newSingleThreadExecutor();
        private AlertDialog dialog;
        private Button launch;

        void show(WebView view, EditorAddress address) {
            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            int pad = activity.dp(20);
            panel.setPadding(pad, pad / 2, pad, 0);
            panel.addView(message("执行器来源\n" + ExecutorEngine.base(address)
                    + "\n\n站点代码可读写应用数据和已授权文件。命令沿用网页审批设置，包括自动批准。"));
            panel.addView(message("工作目录（本机绝对路径）"));
            panel.addView(directoryInput());
            root.setText("本次使用 Root");
            panel.addView(root);
            TextView warning = message("此站点的命令将以 Root 权限运行，可修改系统和其他应用的数据。");
            warning.setVisibility(View.GONE);
            panel.addView(warning);
            boolean storage = Build.VERSION.SDK_INT >= 30;
            TextView permission = message("");
            if (storage) panel.addView(permission);
            AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("本地执行器")
                    .setView(scrollable(panel)).setNegativeButton("取消", null)
                    .setPositiveButton("启动并连接", null);
            if (storage) builder.setNeutralButton("文件权限", null);
            dialog = builder.show();
            dialog.setOnDismissListener(ignored -> io.shutdownNow());
            // 在弹窗显示后注册点击事件，去系统设置或校验失败时不关闭弹窗。
            if (storage) bindPermission(permission);
            launch = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            root.setOnCheckedChangeListener((button, checked) -> {
                warning.setVisibility(checked ? View.VISIBLE : View.GONE);
                launch.setText(checked ? "以 Root 启动" : "启动并连接");
            });
            launch.setOnClickListener(button -> prepare(view, address));
        }

        private LinearLayout directoryInput() {
            path.setSingleLine();
            path.setTextSize(14);
            path.setText(directory);
            path.setSelectAllOnFocus(true);
            Button browse = new Button(activity);
            browse.setText("选择");
            browse.setOnClickListener(button -> new DirectoryPicker(path, io).show());
            LinearLayout input = new LinearLayout(activity);
            input.setGravity(Gravity.CENTER_VERTICAL);
            input.addView(path, new LinearLayout.LayoutParams(0, -2, 1));
            input.addView(browse);
            return input;
        }

        private void bindPermission(TextView permission) {
            Runnable update = () -> permission.setText("所有文件访问权限"
                    + (Environment.isExternalStorageManager() ? "已开启" : "未开启")
                    + "。仅直接访问共享存储路径时可能需要，应用内目录无需开启。");
            update.run();
            permission.getViewTreeObserver().addOnWindowFocusChangeListener(focused -> {
                if (focused) update.run();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(button -> {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + activity.getPackageName())));
                } catch (ActivityNotFoundException | SecurityException e) {
                    notifyUser("请在系统设置的特殊应用权限中管理所有文件访问权限");
                }
            });
        }

        private void prepare(WebView view, EditorAddress address) {
            String draft = path.getText().toString();
            boolean asRoot = root.isChecked();
            launch.setEnabled(false);
            io.execute(() -> {
                try {
                    File working = directories.prepare(draft);
                    main.post(() -> {
                        if (!acceptResult(draft) || asRoot != root.isChecked() || !path.hasWindowFocus()) return;
                        dialog.dismiss();
                        start(view, address, asRoot, working);
                    });
                } catch (IOException | SecurityException error) {
                    main.post(() -> {
                        if (!acceptResult(draft)) return;
                        path.setError(error instanceof IOException ? error.getMessage() : "无法访问工作目录");
                        path.requestFocus();
                    });
                }
            });
        }

        // 校验期间用户可能已关闭弹窗，或修改了待启动的目录。
        private boolean acceptResult(String draft) {
            if (!dialog.isShowing()) return false;
            launch.setEnabled(true);
            return draft.contentEquals(path.getText());
        }
    }

    private final class DirectoryPicker {
        private final EditText path;
        private final ExecutorService io;
        private final TextView location = message("");
        private final ListView list = new ListView(activity);
        private final TextView hint = message("");
        private final Button up = new Button(activity);
        private AlertDialog dialog;
        private int generation;

        DirectoryPicker(EditText path, ExecutorService io) {
            this.path = path;
            this.io = io;
        }

        void show() {
            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            int pad = activity.dp(16);
            panel.setPadding(pad, 0, pad, 0);
            LinearLayout shortcuts = new LinearLayout(activity);
            Button projects = new Button(activity);
            projects.setText("应用项目");
            projects.setOnClickListener(v -> load(directories.projects));
            Button shared = new Button(activity);
            shared.setText("共享存储");
            shared.setOnClickListener(v -> load(Environment.getExternalStorageDirectory()));
            up.setText("上级");
            for (Button button : new Button[]{projects, shared, up}) {
                shortcuts.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
            }
            panel.addView(shortcuts);
            location.setSingleLine();
            location.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            panel.addView(location);
            panel.addView(hint);
            panel.addView(list);
            list.setEmptyView(hint);
            dialog = new AlertDialog.Builder(activity).setTitle("选择工作目录")
                    .setView(panel).setNegativeButton("取消", null)
                    .setPositiveButton("选择当前目录", null).show();
            load(null);
        }

        private void load(File target) {
            int request = ++generation;
            String draft = path.getText().toString();
            up.setEnabled(false);
            list.setAdapter(null);
            location.setText(target == null ? draft : target.getAbsolutePath());
            hint.setText("正在读取目录…");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            io.execute(() -> {
                File folder = target == null ? directories.initial(draft) : target;
                try {
                    File[] children = directories.children(folder);
                    String[] names = new String[children.length];
                    for (int i = 0; i < children.length; i++) names[i] = children[i].getName();
                    main.post(() -> display(request, folder, names));
                } catch (IOException | SecurityException error) {
                    main.post(() -> display(request, folder, null));
                }
            });
        }

        private void display(int request, File folder, String[] names) {
            // 用户可在读取期间取消或切换入口，忽略已过时的结果。
            if (!dialog.isShowing() || generation != request) return;
            location.setText(folder.getAbsolutePath());
            up.setEnabled(folder.getParentFile() != null);
            up.setOnClickListener(v -> load(folder.getParentFile()));
            if (names == null) {
                hint.setText("无法打开目录，请返回检查路径和文件权限");
                return;
            }
            hint.setText("当前目录没有子目录");
            list.setAdapter(new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, names));
            list.setOnItemClickListener((parent, view, index, id) -> load(new File(folder, names[index])));
            Button select = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            select.setEnabled(true);
            select.setOnClickListener(v -> {
                path.setText(folder.getAbsolutePath());
                path.setSelection(path.length());
                path.setError(null);
                dialog.dismiss();
            });
        }
    }

    private void start(WebView view, EditorAddress address, boolean root, File working) {
        if (engine != null || !activity.resumed() || !view.isAttachedToWindow() || !address.matches(view.getUrl())) return;
        directory = working.getAbsolutePath();
        mode = root ? "Root" : "普通";
        page = view;
        ExecutorEngine selected = new ExecutorEngine(address, working, root);
        engine = selected;
        activity.tasks.executor(true);
        main.postDelayed(timeout, 90000);
        notifyUser("正在启动" + mode + "执行器…");
        new Thread(() -> {
            try {
                ExecutorEngine.Connection connection = selected.start();
                main.post(() -> connect(selected, address, connection));
            } catch (Exception | LinkageError error) {
                main.post(() -> {
                    if (engine != selected) return;
                    fail(error instanceof IOException ? "启动失败，请检查网络、站点和目录权限。\n" + error.getMessage()
                            : "执行器与当前版本不兼容或监听失败");
                });
            }
        }, "editor-start").start();
    }

    private void connect(ExecutorEngine selected, EditorAddress address, ExecutorEngine.Connection connection) {
        if (engine != selected) return;
        if (!address.matches(page.getUrl()) || !page.isAttachedToWindow()) {
            stop(false);
            return;
        }
        url = connection.url;
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, 20000);
        // 仅发送到发起此次操作的文档，不写入剪贴板或设置。
        page.evaluateJavascript("window.dispatchEvent(new CustomEvent('gtools-pair',{detail:{url:"
                + JSONObject.quote(url) + ",token:" + JSONObject.quote(connection.token) + "}}))", null);
    }

    void pair(String endpoint, String state) {
        if (url == null || !Objects.equals(url, endpoint)) return;
        switch (state) {
            case "connected":
                paired = true;
                main.removeCallbacks(timeout);
                notifyUser(mode + "执行器已连接");
                break;
            case "disconnected": stop(false); break;
            case "occupied": fail("请先关闭网页执行器面板或断开原连接"); break;
            case "failed": fail("连接失败，请核对编辑器版本，查看调试工具中的请求"); break;
        }
    }

    private void fail(String reason) {
        stop(true);
        notifyUser(reason);
    }

    void stop(boolean disconnect) {
        main.removeCallbacks(timeout);
        if (engine == null) return;
        ExecutorEngine old = engine;
        old.cancel();
        engine = null;
        if (disconnect && url != null && page.isAttachedToWindow()) {
            page.evaluateJavascript("window.dispatchEvent(new CustomEvent('gtools-unpair',{detail:{url:"
                    + JSONObject.quote(url) + "}}))", null);
        }
        url = null;
        page = null;
        paired = false;
        activity.tasks.executor(false);
        new Thread(old::close, "editor-stop").start();
    }
}
