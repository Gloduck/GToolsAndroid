package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import cn.mxecy.gtools.BrowserPanel.Sheet;

import static cn.mxecy.gtools.AppLanguage.getString;
import static cn.mxecy.gtools.BrowserPanel.WHITE;
import static cn.mxecy.gtools.BrowserPanel.grow;

/** 浏览器菜单中管理脚本。当前页的命令来自已注入的文档，开关决定下次加载时是否注入。 */
final class UserScriptMenu {
    private final MainActivity activity;
    private final BrowserTabs browser;
    private final BrowserPanel ui;

    UserScriptMenu(MainActivity activity, BrowserTabs browser, BrowserPanel ui) {
        this.activity = activity;
        this.browser = browser;
        this.ui = ui;
    }

    void open() {
        List<UserScript> installed = browser.scripts().list();
        if (installed.isEmpty()) {
            add();
            return;
        }
        Sheet sheet = ui.new Sheet();
        sheet.redraw = this::open;
        sheet.title(getString(R.string.browser_user_scripts), getString(R.string.script_add), this::add);
        LinearLayout active = ui.column();
        sheet.body.addView(active);
        sheet.info(getString(R.string.script_installed));
        for (UserScript script : installed) {
            LinearLayout row = ui.row();
            TextView name = ui.button(title(script), 0, () -> details(browser.scripts().find(script.id())));
            name.setGravity(Gravity.CENTER_VERTICAL);
            name.setTextColor(WHITE);
            row.addView(name, grow());
            Switch enabled = new Switch(activity);
            enabled.setMinHeight(activity.dp(44));
            enabled.setContentDescription(script.name);
            enabled.setChecked(script.enabled);
            enabled.setOnCheckedChangeListener((v, checked) -> browser.scripts().enable(script, checked));
            row.addView(enabled);
            sheet.body.addView(row);
        }
        sheet.info(getString(R.string.script_reload_hint));
        sheet.open();
        BrowserTabs.Tab tab = browser.selected();
        if (tab == null || tab.url().isEmpty()) return;
        List<UserScripts.Command> commands = browser.scripts().commands(tab);
        if (commands.isEmpty()) return;
        active.addView(ui.text(getString(R.string.script_active_on_page), 13, WHITE));
        String lastName = null;
        for (UserScripts.Command command : commands) {
            if (!Objects.equals(lastName, command.name)) {
                active.addView(ui.text(command.name, 15, WHITE));
                lastName = command.name;
            }
            if (command.title.isEmpty()) continue;
            TextView button = ui.button(command.title, 0, () -> {
                sheet.dismiss();
                command.run.run();
            });
            button.setGravity(Gravity.CENTER_VERTICAL);
            active.addView(button);
        }
    }

    private void add() {
        Sheet sheet = ui.new Sheet();
        sheet.redraw = this::add;
        boolean empty = browser.scripts().list().isEmpty();
        sheet.title(getString(R.string.browser_user_scripts), getString(empty ? R.string.action_close : R.string.script_installed),
                empty ? sheet::dismiss : this::open);
        sheet.option(R.string.script_add_url, R.drawable.browser_link, this::fromUrl);
        sheet.option(R.string.script_add_file, R.drawable.browser_down, this::fromFile);
        sheet.option(R.string.script_create, R.drawable.browser_plus, () -> edit(template(), "", null));
        sheet.open();
    }

    private void details(UserScript script) {
        Sheet sheet = ui.new Sheet();
        sheet.redraw = () -> details(script);
        sheet.title(title(script), getString(R.string.browser_user_scripts), this::open);
        sheet.option(R.string.script_edit, R.drawable.browser_code, () -> edit(script.source, script.url, script));
        if (!script.updateUrl.isEmpty()) {
            sheet.option(R.string.script_check_update, R.drawable.browser_refresh, () -> checkUpdate(script));
        }
        sheet.option(R.string.action_delete, R.drawable.browser_close, () ->
                ui.menu.confirm(getString(R.string.script_delete_title), title(script), () -> {
                    try {
                        browser.scripts().remove(script);
                        toast(getString(R.string.script_reload_hint));
                    } catch (IOException error) {
                        toast(errorMessage(error));
                    }
                    if (!browser.scripts().list().isEmpty()) open();
                }));
        sheet.info(summary(script));
        sheet.open();
    }

    private static String title(UserScript script) {
        return script.version.isEmpty() ? script.name : script.name + " · " + script.version;
    }

    private static String summary(UserScript script) {
        List<String> scope = new ArrayList<>(script.matches);
        scope.addAll(script.includes);
        if (scope.isEmpty()) scope.add(getString(R.string.script_all_sites));
        List<String> lines = new ArrayList<>();
        if (!script.description.isEmpty()) lines.add(script.description);
        if (!script.url.isEmpty()) lines.add(getString(R.string.script_source_url, script.url));
        lines.add(getString(R.string.script_scope, TextUtils.join("\n", scope)));
        if (!script.excludes.isEmpty()) lines.add("@exclude\n" + TextUtils.join("\n", script.excludes));
        if (!script.grants.isEmpty()) lines.add("@grant\n" + TextUtils.join(", ", script.grants));
        if (!script.connects.isEmpty()) lines.add("@connect\n" + TextUtils.join(", ", script.connects));
        if (!script.requires.isEmpty()) lines.add("@require\n" + TextUtils.join("\n", script.requires));
        return TextUtils.join("\n\n", lines);
    }

    private void fromUrl() {
        EditText input = ui.input("https://…/script.user.js", "");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        AlertDialog window = inputDialog(R.string.script_add_url, input, R.string.action_open);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String url = input.getText().toString().trim();
            if (BrowserTabs.allowedUrl(url)) install(url);
            else input.setError(getString(R.string.browser_url_required));
        });
    }

    private void fromFile() {
        boolean opened = activity.chooseFile(files -> {
            if (files != null && files.length == 1 && browser.visible()) read(files[0], "");
        }, false);
        if (!opened) toast(getString(R.string.files_picker_unavailable));
    }

    void install(String url) {
        read(Uri.parse(url), url);
    }

    private void read(Uri uri, String url) {
        AlertDialog progress = showProgress(R.string.script_loading, R.string.action_cancel);
        browser.scripts().read(uri, source -> {
            if (!progress.isShowing()) return;
            progress.dismiss();
            try {
                UserScript script = UserScript.parse(source, url);
                offer(script, browser.scripts().find(script.id()));
            } catch (IllegalArgumentException invalid) {
                toast(getString(R.string.script_invalid));
            }
        }, error -> failed(progress, error));
    }

    private void checkUpdate(UserScript current) {
        AlertDialog progress = showProgress(R.string.script_loading, R.string.action_cancel);
        browser.scripts().checkUpdate(current, next -> {
            if (!progress.isShowing()) return;
            progress.dismiss();
            if (next == null) toast(getString(R.string.script_up_to_date));
            else offer(next, current);
        }, error -> failed(progress, error));
    }

    private AlertDialog showProgress(int message, int action) {
        AlertDialog progress = new AlertDialog.Builder(activity).setMessage(getString(message))
                .setNegativeButton(getString(action), null).create();
        ui.present(progress);
        return progress;
    }

    private void failed(AlertDialog progress, Exception error) {
        if (!progress.isShowing()) return;
        progress.dismiss();
        toast(errorMessage(error));
    }

    private void offer(UserScript script, UserScript previous) {
        boolean replace = previous != null;
        String name = title(script);
        if (replace) name = title(previous) + " → " + name;
        AlertDialog window = new AlertDialog.Builder(activity)
                .setTitle(getString(replace ? R.string.script_replace_title : R.string.script_install_title))
                .setMessage(name + "\n\n" + getString(R.string.script_trust_hint) + "\n\n" + summary(script))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setNeutralButton(getString(R.string.script_edit), (d, which) -> edit(script.source, script.url, previous))
                .setPositiveButton(getString(replace ? R.string.script_replace : R.string.script_install), null)
                .create();
        ui.present(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> save(window, script, previous));
    }

    private String template() {
        BrowserTabs.Tab tab = browser.selected();
        String url = tab == null ? "" : tab.url();
        Uri origin = Uri.parse(BrowserTabs.allowedUrl(url) ? url : "https://example.com");
        return "// ==UserScript==\n// @name " + getString(R.string.script_default_name)
                + "\n// @match " + origin.getScheme() + "://" + origin.getHost() + "/*"
                + "\n// @grant none\n// ==/UserScript==\n\n";
    }

    private void edit(String source, String url, UserScript previous) {
        EditText code = new EditText(activity);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextSize(14);
        code.setHorizontallyScrolling(true);
        code.setMinLines(6);
        code.setMaxLines(16);
        code.setGravity(Gravity.TOP | Gravity.START);
        code.setText(source);
        AlertDialog window = inputDialog(R.string.script_edit, code, R.string.action_save);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                UserScript script = UserScript.parse(code.getText().toString(), url);
                if ((previous == null || !Objects.equals(script.id(), previous.id()))
                        && browser.scripts().find(script.id()) != null) {
                    code.setError(getString(R.string.script_duplicate));
                    return;
                }
                save(window, script, previous);
            } catch (IllegalArgumentException invalid) {
                code.setError(getString(R.string.script_invalid));
            }
        });
    }

    private AlertDialog inputDialog(int title, EditText input, int action) {
        LinearLayout body = ui.column();
        body.setPadding(activity.dp(16), 0, activity.dp(16), 0);
        body.addView(input);
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(getString(title)).setView(body)
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(action), null).create();
        ui.present(window);
        return window;
    }

    private void save(AlertDialog window, UserScript script, UserScript previous) {
        // 下载依赖可能需要等待。保存失败时保留编辑内容，用户已离开则不再弹窗。
        AlertDialog progress = showProgress(R.string.script_saving, R.string.action_close);
        browser.scripts().save(script, previous, () -> {
            progress.dismiss();
            toast(getString(R.string.script_reload_hint));
        }, error -> {
            if (progress.isShowing()) ui.present(window);
            toast(errorMessage(error));
        });
    }

    private String errorMessage(Exception error) {
        return TextUtils.isEmpty(error.getMessage()) ? getString(R.string.script_download_failed) : error.getMessage();
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }
}
