package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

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

import java.util.Arrays;
import java.util.Objects;

/** 所有设置只在原生对话框中展示，编辑时不占用 WebView 的可用空间。 */
final class EditorSettings {
    private static final String ADDRESS = "address";
    private static final String DIRECTION = "orientation";
    private static final int ZOOM_STEP = 5;
    private static final String[] LANGUAGES = {"", "zh", "en"};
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
        if (direction < 0 || direction >= ORIENTATIONS.length) direction = 0;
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
        drawer.section(getString(R.string.editor_title));
        drawer.action(getString(R.string.editor_address), current.origin + current.path, () -> editAddress(current));
        drawer.action(getString(R.string.editor_force_reload), getString(R.string.editor_force_reload_hint), this::confirmReload);
        drawer.section(getString(R.string.settings_developer_section));
        drawer.action(getString(R.string.local_executor), activity.local.summary(), activity::showExecutor);
        drawer.action(getString(R.string.debug_tools), getString(R.string.debug_tools_hint), () -> activity.requests.show(activity));
        drawer.action(getString(R.string.runtime_checks), getString(R.string.runtime_checks_hint), activity::showRuntimeChecks);
        drawer.action(getString(R.string.background_tasks), activity.tasks.summary(), activity.tasks::show);
        drawer.section(getString(R.string.settings_display_section));
        String[] languages = {getString(R.string.follow_system), "简体中文", "English"};
        int language = Math.max(0, Arrays.asList(LANGUAGES).indexOf(AppLanguage.selected(activity)));
        drawer.action(getString(R.string.app_language), languages[language], () -> chooseLanguage(languages, language));
        drawer.action(getString(R.string.screen_orientation), orientations()[direction], this::chooseOrientation);
        zoomDetail = drawer.action(getString(R.string.page_zoom), zoom(current) + "%", () -> chooseZoom(current));
        drawer.setOnDismissListener(ignored -> zoomDetail = null);
        drawer.section(getString(R.string.settings_keyboard_section));
        drawer.action(getString(R.string.keyboard_shortcuts), ShortcutService.isConnected() ? getString(R.string.status_enabled) : getString(R.string.status_disabled), this::showKeyboardHelp);
        drawer.section(getString(R.string.settings_app_section));
        drawer.action(getString(R.string.move_to_background), getString(R.string.keep_current_page), () -> activity.moveTaskToBack(true));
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
            TextView title = label(getString(R.string.app_settings), 21, Color.WHITE);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            Button close = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            close.setText(getString(R.string.action_close));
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
        new AlertDialog.Builder(activity).setTitle(getString(R.string.keyboard_shortcuts))
                .setMessage(getString(R.string.keyboard_accessibility_help))
                .setPositiveButton(getString(R.string.keyboard_open_accessibility), (dialog, which) -> {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (ActivityNotFoundException unavailable) {
                        Toast.makeText(activity, getString(R.string.keyboard_enable_service), Toast.LENGTH_LONG).show();
                    }
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private void confirmReload() {
        new AlertDialog.Builder(activity).setTitle(getString(R.string.editor_reload_confirm))
                .setMessage(getString(R.string.editor_reload_warning))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.editor_reload), (dialog, which) -> activity.forceReload()).show();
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
        row.addView(zoomButton("−", getString(R.string.editor_zoom_out), () -> bar.incrementProgressBy(-1)));
        row.addView(bar, new LinearLayout.LayoutParams(0, activity.dp(48), 1));
        row.addView(zoomButton("+", getString(R.string.editor_zoom_in), () -> bar.incrementProgressBy(1)));

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(getString(R.string.editor_zoom_percent, initial))
                .setView(row)
                .setNeutralButton(getString(R.string.action_reset), null)
                .setPositiveButton(getString(R.string.action_done), null)
                .setOnDismissListener(ignored -> zoomBar = null)
                .create();
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            // 拖动时实时预览，松手后只保存最终比例。按钮和无障碍调节无需等待触摸结束。
            private boolean dragging;

            @Override public void onProgressChanged(SeekBar slider, int progress, boolean fromUser) {
                int percent = progress * ZOOM_STEP;
                dialog.setTitle(getString(R.string.editor_zoom_percent, percent));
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

    private void chooseLanguage(String[] languages, int selected) {
        new AlertDialog.Builder(activity).setTitle(getString(R.string.app_language))
                .setSingleChoiceItems(languages, selected, (dialog, which) -> {
                    dialog.dismiss();
                    if (selected != which) AppLanguage.select(activity, LANGUAGES[which]);
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private String[] orientations() {
        return new String[]{getString(R.string.follow_system), getString(R.string.orientation_portrait),
                getString(R.string.orientation_landscape)};
    }

    private void chooseOrientation() {
        new AlertDialog.Builder(activity).setTitle(getString(R.string.screen_orientation))
                .setSingleChoiceItems(orientations(), direction, (dialog, which) -> {
                    dialog.dismiss();
                    direction = which;
                    preferences.edit().putInt(DIRECTION, which).apply();
                    activity.setRequestedOrientation(ORIENTATIONS[which]);
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    void editAddress(EditorAddress current) {
        int padding = activity.dp(20);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padding, padding / 2, padding, 0);
        TextView help = new TextView(activity);
        help.setText(getString(R.string.editor_address_help));
        content.addView(help);
        EditText input = new EditText(activity);
        input.setHint(getString(R.string.editor_address_hint));
        input.setTextSize(15);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if (current != null) input.setText(current.url);
        input.setSelectAllOnFocus(true);
        content.addView(input);
        CheckBox remember = new CheckBox(activity);
        remember.setText(getString(R.string.editor_remember_address));
        remember.setChecked(current == null || preferences.contains(ADDRESS));
        content.addView(remember);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.editor_address))
                .setView(scroll)
                .setPositiveButton(getString(R.string.action_open), null)
                .setNeutralButton(getString(R.string.browser_title), (d, which) -> activity.browser.showSelected())
                .setNegativeButton(current == null ? getString(R.string.action_exit) : getString(R.string.action_cancel), (d, which) -> {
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
            input.setError(getString(R.string.editor_invalid_address));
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
        new AlertDialog.Builder(activity).setTitle(getString(R.string.editor_switch_confirm))
                .setMessage(getString(R.string.editor_switch_warning))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_switch), (d, which) -> open.run()).show();
    }
}
