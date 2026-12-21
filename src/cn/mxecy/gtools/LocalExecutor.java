package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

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
    private int mode;
    private String directory;
    private boolean paired;
    private final Runnable timeout = () -> fail(getString(R.string.executor_timeout));

    LocalExecutor(MainActivity activity) {
        this.activity = activity;
        directories = new WorkingDirectories(new File(activity.getFilesDir(), "projects"));
        directory = directories.projects.getAbsolutePath();
    }

    String summary() {
        if (engine == null) return getString(R.string.executor_off);
        int status = paired ? R.string.executor_connected
                : url == null ? R.string.executor_starting : R.string.executor_connecting;
        return getString(mode) + " · " + getString(status);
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
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.local_executor))
                .setView(scrollable(logs)).setPositiveButton(getString(R.string.action_close), null)
                .setNegativeButton(getString(R.string.executor_stop), (d, w) -> {
                    if (engine == selected) stop(true);
                }).show();
        Runnable update = new Runnable() {
            @Override public void run() {
                if (engine != selected) {
                    dialog.dismiss();
                    return;
                }
                String text = summary() + "\n" + (url == null ? "" : url + "\n") + directory
                        + "\n\n" + getString(R.string.executor_log) + "\n\n" + selected.logs();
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
            panel.addView(message(getString(R.string.executor_source, address.executorBase())));
            panel.addView(message(getString(R.string.executor_directory)));
            panel.addView(directoryInput());
            root.setText(getString(R.string.executor_root_choice));
            panel.addView(root);
            TextView warning = message(getString(R.string.executor_root_warning));
            warning.setVisibility(View.GONE);
            panel.addView(warning);
            boolean storage = Build.VERSION.SDK_INT >= 30;
            TextView permission = message("");
            if (storage) panel.addView(permission);
            AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(getString(R.string.local_executor))
                    .setView(scrollable(panel)).setNegativeButton(getString(R.string.action_cancel), null)
                    .setPositiveButton(getString(R.string.executor_launch), null);
            if (storage) builder.setNeutralButton(getString(R.string.executor_permissions), null);
            dialog = builder.show();
            dialog.setOnDismissListener(ignored -> io.shutdownNow());
            // 在弹窗显示后注册点击事件，去系统设置或校验失败时不关闭弹窗。
            if (storage) bindPermission(permission);
            launch = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            root.setOnCheckedChangeListener((button, checked) -> {
                warning.setVisibility(checked ? View.VISIBLE : View.GONE);
                launch.setText(checked ? getString(R.string.executor_launch_root) : getString(R.string.executor_launch));
            });
            launch.setOnClickListener(button -> prepare(view, address));
        }

        private LinearLayout directoryInput() {
            path.setSingleLine();
            path.setTextSize(14);
            path.setText(directory);
            path.setSelectAllOnFocus(true);
            Button browse = new Button(activity);
            browse.setText(getString(R.string.executor_browse));
            browse.setOnClickListener(button -> new DirectoryPicker(path, io).show());
            LinearLayout input = new LinearLayout(activity);
            input.setGravity(Gravity.CENTER_VERTICAL);
            input.addView(path, new LinearLayout.LayoutParams(0, -2, 1));
            input.addView(browse);
            return input;
        }

        private void bindPermission(TextView permission) {
            Runnable update = () -> permission.setText(getString(R.string.executor_access_hint,
                    getString(Environment.isExternalStorageManager() ? R.string.status_on : R.string.status_disabled)));
            update.run();
            permission.getViewTreeObserver().addOnWindowFocusChangeListener(focused -> {
                if (focused) update.run();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(button -> {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + activity.getPackageName())));
                } catch (ActivityNotFoundException | SecurityException e) {
                    notifyUser(getString(R.string.executor_access_settings));
                }
            });
        }

        private String directoryError(Exception error) {
            if (error instanceof WorkingDirectories.DirectoryError) {
                switch (((WorkingDirectories.DirectoryError) error).problem) {
                    case ABSOLUTE_PATH_REQUIRED: return getString(R.string.directory_absolute_path);
                    case UNAVAILABLE: return getString(R.string.directory_not_found);
                    case ACCESS_DENIED: return getString(R.string.directory_access_denied);
                    case CREATE_FAILED: return getString(R.string.directory_creation_failed);
                }
            }
            return getString(R.string.executor_directory_inaccessible);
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
                        path.setError(directoryError(error));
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
            projects.setText(getString(R.string.executor_projects));
            projects.setOnClickListener(v -> load(directories.projects));
            Button shared = new Button(activity);
            shared.setText(getString(R.string.executor_shared));
            shared.setOnClickListener(v -> load(Environment.getExternalStorageDirectory()));
            up.setText(getString(R.string.executor_up));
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
            dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.executor_pick_directory))
                    .setView(panel).setNegativeButton(getString(R.string.action_cancel), null)
                    .setPositiveButton(getString(R.string.executor_use_directory), null).show();
            load(null);
        }

        private void load(File target) {
            int request = ++generation;
            String draft = path.getText().toString();
            up.setEnabled(false);
            list.setAdapter(null);
            location.setText(target == null ? draft : target.getAbsolutePath());
            hint.setText(getString(R.string.executor_reading_directory));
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
                hint.setText(getString(R.string.executor_directory_failed));
                return;
            }
            hint.setText(getString(R.string.executor_no_folders));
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
        mode = root ? R.string.executor_root_mode : R.string.executor_standard_mode;
        page = view;
        ExecutorEngine selected = new ExecutorEngine(address, working, root);
        engine = selected;
        activity.tasks.executor(true);
        main.postDelayed(timeout, 90000);
        notifyUser(getString(R.string.executor_launching, getString(mode)));
        new Thread(() -> {
            try {
                ExecutorEngine.Connection connection = selected.start();
                main.post(() -> connect(selected, address, connection));
            } catch (Exception | LinkageError error) {
                main.post(() -> {
                    if (engine != selected) return;
                    fail(error instanceof IOException ? getString(R.string.executor_start_error, error.getMessage())
                            : getString(R.string.executor_incompatible));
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
                notifyUser(getString(R.string.executor_ready, getString(mode)));
                break;
            case "disconnected": stop(false); break;
            case "occupied": fail(getString(R.string.executor_busy)); break;
            case "failed": fail(getString(R.string.executor_connect_failed)); break;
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
