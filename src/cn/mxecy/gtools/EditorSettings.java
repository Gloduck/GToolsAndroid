package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Objects;

/** 所有设置只在原生对话框中展示，编辑时不占用 WebView 的可用空间。 */
final class EditorSettings {
    private static final String ADDRESS = "address";
    private static final String DIRECTION = "orientation";
    private static final int ZOOM_STEP = 5;
    private static final String[] MODES = {"跟随系统", "竖屏", "横屏"};
    private static final int[] ORIENTATIONS = {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    };
    private final MainActivity activity;
    private final SharedPreferences preferences;
    private int direction;
    private TextView zoomDetail;
    private SeekBar zoomBar;

    EditorSettings(MainActivity activity, SharedPreferences preferences) {
        this.activity = activity;
        this.preferences = preferences;
        direction = preferences.getInt(DIRECTION, 0);
        if (direction < 0 || direction >= MODES.length) direction = 0;
    }

    void start() {
        activity.setRequestedOrientation(ORIENTATIONS[direction]);
        String saved = preferences.getString(ADDRESS, null);
        if (saved != null) {
            try {
                activity.openEditor(EditorAddress.parse(saved));
                return;
            } catch (IllegalArgumentException invalid) {
                preferences.edit().remove(ADDRESS).apply();
            }
        }
        editAddress(null);
    }

    void showMenu(EditorAddress current) {
        Drawer drawer = new Drawer();
        drawer.items.addView(activity.browser.shortcut(drawer::dismiss));
        drawer.section("编辑器");
        drawer.action("编辑器地址", current.origin + current.path, () -> editAddress(current));
        drawer.action("强制重新加载", "清除网页资源缓存并重新打开", this::confirmReload);
        drawer.section("开发工具");
        drawer.action("本地执行器", activity.local.summary(), activity::showExecutor);
        drawer.action("调试工具", "网络请求 · 控制台", () -> activity.requests.show(activity));
        drawer.action("运行时检测", "查看当前设备和编辑器支持的功能", activity::showRuntimeChecks);
        drawer.action("后台运行", activity.tasks.summary(), activity.tasks::show);
        drawer.section("显示");
        drawer.action("屏幕方向", MODES[direction], this::chooseOrientation);
        zoomDetail = drawer.action("页面缩放", zoom(current) + "%", () -> chooseZoom(current));
        drawer.setOnDismissListener(ignored -> zoomDetail = null);
        drawer.section("键盘");
        drawer.action("外接键盘快捷键", ShortcutService.isConnected() ? "已启用" : "未启用", this::showKeyboardHelp);
        drawer.section("应用");
        drawer.action("退到后台", "保留当前页面", () -> activity.moveTaskToBack(true));
        drawer.show();
    }

    private final class Drawer extends Dialog {
        private final LinearLayout items;
        private float startX;
        private float startY;

        Drawer() {
            super(activity, android.R.style.Theme_Material_Dialog_NoActionBar);
            setCanceledOnTouchOutside(true);
            Window window = getWindow();
            window.setBackgroundDrawable(new ColorDrawable(Color.rgb(26, 29, 34)));
            window.setWindowAnimations(R.style.DrawerAnimation);
            window.setGravity(Gravity.RIGHT);
            window.setDimAmount(0.54f);
            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            LinearLayout header = new LinearLayout(activity);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(activity.dp(20), activity.dp(8), activity.dp(6), activity.dp(4));
            TextView title = label("应用设置", 21, Color.WHITE);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            Button close = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            close.setText("关闭");
            close.setOnClickListener(v -> dismiss());
            header.addView(close);
            panel.addView(header);
            ScrollView scroll = new ScrollView(activity);
            items = new LinearLayout(activity);
            items.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(items);
            panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            setContentView(panel);
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            window.setLayout(Math.min(activity.dp(360), Math.round(width * 0.88f)), ViewGroup.LayoutParams.MATCH_PARENT);
        }

        private TextView label(String text, int size, int color) {
            TextView label = new TextView(activity);
            label.setText(text);
            label.setTextSize(size);
            label.setTextColor(color);
            return label;
        }

        void section(String name) {
            TextView text = label(name, 13, Color.rgb(104, 222, 199));
            text.setPadding(activity.dp(20), activity.dp(16), activity.dp(20), activity.dp(4));
            items.addView(text);
        }

        TextView action(String title, String detail, Runnable action) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(activity.dp(20), activity.dp(10), activity.dp(20), activity.dp(10));
            TypedValue background = new TypedValue();
            activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true);
            row.setBackgroundResource(background.resourceId);
            row.setFocusable(true);
            row.addView(label(title, 16, Color.WHITE));
            TextView subtitle = label(detail, 13, Color.rgb(172, 182, 193));
            subtitle.setPadding(0, activity.dp(3), 0, 0);
            subtitle.setMaxLines(1);
            subtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(subtitle);
            row.setOnClickListener(v -> {
                dismiss();
                action.run();
            });
            items.addView(row);
            return subtitle;
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                startX = event.getX();
                startY = event.getY();
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                    && event.getX() - startX > activity.dp(64)
                    && event.getX() - startX > 2 * Math.abs(event.getY() - startY)) {
                dismiss();
                return true;
            }
            return super.dispatchTouchEvent(event);
        }
    }

    private void showKeyboardHelp() {
        new AlertDialog.Builder(activity).setTitle("外接键盘快捷键")
                .setMessage("在系统无障碍设置中选择「GTools 外接键盘快捷键」即可开启或关闭。\n\n"
                        + "该权限允许服务在系统处理前接收按键。仅在编辑器前台有焦点时请求过滤，把 Ctrl + S、Ctrl + P、Ctrl + Shift + F 等组合键交给网页。不读取屏幕内容，不记录或上传按键。部分系统保留键仍由安卓处理。")
                .setPositiveButton("打开无障碍设置", (dialog, which) -> {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (ActivityNotFoundException unavailable) {
                        Toast.makeText(activity, "请在系统设置中打开无障碍服务", Toast.LENGTH_LONG).show();
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void confirmReload() {
        new AlertDialog.Builder(activity).setTitle("强制重新加载？")
                .setMessage("当前任务将中断，未保存的修改可能丢失。将清除应用的网页资源缓存和当前站点的离线缓存。保留 Cookie、设置、会话记录和浏览器文件夹。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重新加载", (dialog, which) -> activity.forceReload()).show();
    }

    private String zoomKey(EditorAddress current) {
        return "zoom:" + activity.getResources().getConfiguration().orientation + ":" + current.origin;
    }

    private int zoom(EditorAddress current) {
        return preferences.getInt(zoomKey(current), 100);
    }

    private void saveZoom(EditorAddress current, int percent) {
        String key = zoomKey(current);
        if (preferences.getInt(key, 100) == percent) return;
        SharedPreferences.Editor edit = preferences.edit();
        if (percent == 100) edit.remove(key);
        else edit.putInt(key, percent);
        edit.apply();
    }

    void restoreZoom(EditorAddress current) {
        int percent = zoom(current);
        if (zoomDetail != null) zoomDetail.setText(percent + "%");
        if (zoomBar != null && zoomBar.getProgress() * ZOOM_STEP != percent) {
            // 更新滑块时会同步触发 onProgressChanged。
            zoomBar.setProgress(percent / ZOOM_STEP);
        } else {
            activity.setPageZoom(percent);
        }
    }

    private void chooseZoom(EditorAddress current) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.dp(12), 0, activity.dp(12), 0);
        int initial = zoom(current);
        SeekBar bar = new SeekBar(activity);
        zoomBar = bar;
        bar.setMin(50 / ZOOM_STEP);
        bar.setMax(200 / ZOOM_STEP);
        bar.setProgress(initial / ZOOM_STEP);
        row.addView(zoomButton("−", "缩小", () -> bar.incrementProgressBy(-1)));
        row.addView(bar, new LinearLayout.LayoutParams(0, activity.dp(48), 1));
        row.addView(zoomButton("+", "放大", () -> bar.incrementProgressBy(1)));

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("页面缩放 · " + initial + "%")
                .setView(row)
                .setNeutralButton("重置", null)
                .setPositiveButton("完成", null)
                .setOnDismissListener(ignored -> zoomBar = null)
                .create();
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            // 拖动时实时预览，松手后只保存最终比例。按钮和无障碍调节无需等待触摸结束。
            private boolean dragging;

            @Override public void onProgressChanged(SeekBar slider, int progress, boolean fromUser) {
                int percent = progress * ZOOM_STEP;
                dialog.setTitle("页面缩放 · " + percent + "%");
                activity.setPageZoom(percent);
                if (!dragging) saveZoom(current, percent);
            }

            @Override public void onStartTrackingTouch(SeekBar slider) {
                dragging = true;
            }

            @Override public void onStopTrackingTouch(SeekBar slider) {
                dragging = false;
                saveZoom(current, slider.getProgress() * ZOOM_STEP);
            }
        });
        dialog.getWindow().setGravity(Gravity.BOTTOM);
        dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> bar.setProgress(100 / ZOOM_STEP));
    }

    private Button zoomButton(String text, String description, Runnable action) {
        Button button = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        button.setText(text);
        button.setTextSize(22);
        button.setContentDescription(description);
        button.setLayoutParams(new LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void chooseOrientation() {
        new AlertDialog.Builder(activity).setTitle("屏幕方向")
                .setSingleChoiceItems(MODES, direction, (dialog, which) -> {
                    dialog.dismiss();
                    direction = which;
                    preferences.edit().putInt(DIRECTION, which).apply();
                    activity.setRequestedOrientation(ORIENTATIONS[which]);
                }).setNegativeButton("取消", null).show();
    }

    void editAddress(EditorAddress current) {
        int padding = activity.dp(20);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padding, padding / 2, padding, 0);
        TextView help = new TextView(activity);
        help.setText("请输入可信的编辑器完整网址。网页可以读写你授权的目录。进入后按系统返回键可更改地址和屏幕方向。");
        content.addView(help);
        EditText input = new EditText(activity);
        input.setHint("请输入完整网址");
        input.setTextSize(15);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if (current != null) input.setText(current.url);
        input.setSelectAllOnFocus(true);
        content.addView(input);
        CheckBox remember = new CheckBox(activity);
        remember.setText("记住地址，下次直接打开");
        remember.setChecked(current == null || preferences.contains(ADDRESS));
        content.addView(remember);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("编辑器地址")
                .setView(scroll)
                .setPositiveButton("打开", null)
                .setNeutralButton("浏览器", (d, which) -> activity.browser.showSelected())
                .setNegativeButton(current == null ? "退出" : "取消", (d, which) -> {
                    if (current == null) activity.finish();
                })
                .setOnCancelListener(d -> { if (current == null) activity.finish(); }).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v ->
                confirmAddress(current, input, remember.isChecked(), dialog));
    }

    private void confirmAddress(EditorAddress current, EditText input, boolean remember, AlertDialog dialog) {
        EditorAddress selected;
        try {
            selected = EditorAddress.parse(input.getText().toString());
        } catch (IllegalArgumentException error) {
            input.setError("请填写完整 HTTPS 网址。HTTP 仅支持 localhost 和 127.0.0.1。");
            return;
        }
        boolean changed = current != null && !Objects.equals(selected.url, current.url);
        Runnable open = () -> {
            SharedPreferences.Editor edit = preferences.edit();
            if (remember) edit.putString(ADDRESS, selected.url);
            else edit.remove(ADDRESS);
            edit.apply();
            dialog.dismiss();
            if (current == null || changed) activity.openEditor(selected);
            else activity.retryIfFailed();
        };
        if (!changed) {
            open.run();
            return;
        }
        new AlertDialog.Builder(activity).setTitle("切换编辑器？")
                .setMessage("将关闭当前页面，未保存的修改和正在运行的任务可能丢失。不同站点的最近目录和浏览器文件夹分别保存。")
                .setNegativeButton("取消", null)
                .setPositiveButton("切换", (d, which) -> open.run()).show();
    }
}
