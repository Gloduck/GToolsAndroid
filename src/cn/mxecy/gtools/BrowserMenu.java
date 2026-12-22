package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.URLUtil;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SearchView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Objects;

import cn.mxecy.gtools.BrowserTabs.Tab;
import cn.mxecy.gtools.BrowserLibrary.Entry;
import cn.mxecy.gtools.BrowserPanel.Sheet;

import static cn.mxecy.gtools.AppLanguage.getString;
import static cn.mxecy.gtools.BrowserPanel.WHITE;
import static cn.mxecy.gtools.BrowserPanel.grow;

/** 处理标签页菜单中的浏览、分享、下载和数据管理操作。 */
final class BrowserMenu {
    private static final String[] SEARCH = {"https://www.bing.com/search?q=", "https://www.baidu.com/s?wd=",
            "https://www.google.com/search?q=", "https://duckduckgo.com/?q="};
    private final MainActivity activity;
    private final BrowserTabs browser;
    private final BrowserLibrary library;
    private final BrowserPanel ui;
    private final SharedPreferences settings;
    final UserScriptMenu scripts;

    BrowserMenu(MainActivity activity, BrowserTabs browser, BrowserLibrary library, BrowserPanel ui) {
        this.activity = activity;
        this.browser = browser;
        this.library = library;
        this.ui = ui;
        settings = browser.settings;
        scripts = new UserScriptMenu(activity, browser, ui);
    }

    private Tab tab() { return browser.selected(); }

    void open() {
        Sheet sheet = ui.new Sheet();
        sheet.redraw = this::open;
        WebView view = tab().view;
        LinearLayout tools = ui.row();
        ui.tool(tools, sheet, R.string.browser_back, R.drawable.browser_back, browser.canGoBack(), browser::goBack);
        ui.tool(tools, sheet, R.string.browser_forward, R.drawable.browser_next, view.canGoForward(), view::goForward);
        ui.tool(tools, sheet, tab().loading ? R.string.browser_stop_loading : R.string.action_refresh,
                tab().loading ? R.drawable.browser_close : R.drawable.browser_refresh, true, ui::reload);
        ui.tool(tools, sheet, R.string.browser_new_tab, R.drawable.browser_plus, true, () -> browser.openManual(null));
        sheet.body.addView(tools);
        if (browser.shared(tab())) sheet.info(getString(R.string.browser_ai_access_hint));
        sheet.option(R.string.browser_bookmarks, R.drawable.browser_star, () -> entries(true));
        sheet.option(R.string.browser_history, R.drawable.browser_history, () -> entries(false));
        sheet.option(R.string.browser_downloads, R.drawable.browser_down, () -> start(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)));
        sheet.option(R.string.browser_user_scripts, R.drawable.browser_code, scripts::open);
        sheet.option(R.string.browser_find_on_page, R.drawable.browser_search, ui::find);
        sheet.option(R.string.browser_copy_or_share_link, R.drawable.browser_link, this::share);
        sheet.option(tab().desktop ? R.string.browser_mobile_site : R.string.browser_desktop_site, R.drawable.browser_terminal, () -> {
            tab().desktop = !tab().desktop;
            browser.applySettings(tab());
            view.reload();
        });
        sheet.option(R.string.browser_settings, R.drawable.browser_gear, this::settings);
        sheet.open();
    }

    String resolve(String value) {
        String url = value;
        if (!URLUtil.isNetworkUrl(value)) {
            if (value.contains("://")) return null;
            Uri address = Uri.parse("http://" + value);
            String host = address.getHost();
            int port = address.getPort();
            if (value.matches(".*\\s.*") || host == null
                    || (!host.contains(".") && !host.contains(":") && port < 0)) {
                return SEARCH[settings.getInt("engine", 0)] + Uri.encode(value);
            }
            boolean domain = host.contains(".") && !host.matches("[0-9.]+");
            url = (domain || port == 443 ? "https://" : "http://") + value;
        }
        return BrowserTabs.allowedUrl(url) ? Uri.parse(url).normalizeScheme().toString() : null;
    }

    void entries(boolean saved) {
        String name = getString(saved ? R.string.browser_bookmarks : R.string.browser_history);
        SearchView search = new SearchView(activity);
        search.setIconifiedByDefault(false);
        search.setQueryHint(getString(saved ? R.string.browser_search_bookmarks : R.string.browser_search_history));
        ArrayAdapter<Entry> adapter = new ArrayAdapter<Entry>(activity,
                android.R.layout.simple_list_item_2, android.R.id.text1) {
            @Override public View getView(int position, View reused, ViewGroup parent) {
                View row = super.getView(position, reused, parent);
                Entry entry = getItem(position);
                TextView title = row.findViewById(android.R.id.text1);
                TextView detail = row.findViewById(android.R.id.text2);
                title.setSingleLine();
                detail.setSingleLine();
                title.setText(entry.title);
                detail.setText(entry.url);
                return row;
            }
        };
        LinearLayout content = ui.column();
        content.addView(search);
        ListView list = new ListView(activity);
        list.setAdapter(adapter);
        list.setMinimumHeight(activity.dp(140));
        content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setOnItemClickListener((parent, v, index, id) -> {
            Entry entry = adapter.getItem(index);
            ui.dismiss();
            if (!browser.offerScript(entry.url)) tab().view.loadUrl(entry.url);
        });
        list.setOnItemLongClickListener((parent, v, index, id) -> {
            Entry entry = adapter.getItem(index);
            Sheet options = ui.new Sheet();
            options.info(entry.title);
            options.option(R.string.browser_open_in_new_tab, R.drawable.browser_plus, () -> browser.openManual(entry.url));
            options.option(saved ? R.string.browser_edit_bookmark : R.string.browser_add_bookmark, R.drawable.browser_star, () -> bookmark(entry, saved));
            options.option(R.string.action_delete, R.drawable.browser_close, () -> {
                library.remove(saved, entry.url);
                entries(saved);
            });
            options.open();
            return true;
        });
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(name).setView(content)
                .setNegativeButton(getString(R.string.action_close), null);
        if (saved) {
            builder.setPositiveButton(getString(R.string.browser_add_bookmark), (d, which) ->
                    bookmark(new Entry(tab().title(), tab().url()), false));
        } else {
            builder.setPositiveButton(getString(R.string.browser_clear_history), (d, which) ->
                    confirm(getString(R.string.browser_clear_history_confirm),
                            getString(R.string.browser_clear_history_hint), library::clearHistory));
        }
        AlertDialog window = builder.create();
        ui.present(window);
        library.list(saved, records -> {
            if (!window.isShowing()) return;
            adapter.addAll(records);
            if (records.isEmpty()) window.setTitle(getString(saved ? R.string.browser_no_bookmarks : R.string.browser_no_history));
            search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
                @Override public boolean onQueryTextSubmit(String query) { return true; }
                @Override public boolean onQueryTextChange(String query) {
                    String filter = query.toLowerCase(java.util.Locale.ROOT);
                    adapter.setNotifyOnChange(false);
                    adapter.clear();
                    for (Entry entry : records) {
                        if (entry.toString().toLowerCase(java.util.Locale.ROOT).contains(filter)) adapter.add(entry);
                    }
                    adapter.notifyDataSetChanged();
                    return true;
                }
            });
        });
    }

    private void bookmark(Entry entry, boolean edit) {
        LinearLayout body = ui.column();
        body.setPadding(activity.dp(20), 0, activity.dp(20), 0);
        EditText title = ui.input(getString(R.string.browser_bookmark_name), entry.title);
        EditText address = ui.input(getString(R.string.browser_bookmark_url), entry.url);
        body.addView(title);
        body.addView(address);
        AlertDialog window = new AlertDialog.Builder(activity)
                .setTitle(getString(edit ? R.string.browser_edit_bookmark : R.string.browser_add_bookmark))
                .setView(body).setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_save), null).create();
        ui.present(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String url = address.getText().toString().trim();
            if (!BrowserTabs.allowedUrl(url)) {
                address.setError(getString(R.string.web_url_required));
                return;
            }
            String name = title.getText().toString().trim();
            library.bookmark(edit ? entry.url : null, url, name.isEmpty() ? url : name);
            window.dismiss();
            toast(getString(R.string.browser_bookmark_saved));
        });
    }

    private void start(Intent action) {
        try {
            activity.startActivity(action);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            toast(getString(R.string.browser_no_app_available));
        }
    }

    private void copy(String value) {
        toast(getString(activity.copyText(value) ? R.string.browser_copied : R.string.browser_copy_failed));
    }

    private void share() {
        String url = tab().url();
        if (!URLUtil.isNetworkUrl(url)) {
            toast(getString(R.string.browser_no_link_to_share));
            return;
        }
        Sheet sheet = ui.new Sheet();
        sheet.info(url);
        sheet.option(R.string.browser_copy_link, R.drawable.browser_link, () -> copy(url));
        sheet.option(R.string.browser_share, R.drawable.browser_next, () -> start(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), getString(R.string.browser_share_link))));
        sheet.option(R.string.browser_open_externally, R.drawable.browser_globe, () -> activity.openLink(Uri.parse(url)));
        sheet.open();
    }

    void context(String link, String image) {
        boolean hasLink = URLUtil.isNetworkUrl(link);
        boolean hasImage = URLUtil.isNetworkUrl(image);
        if (!hasLink && !hasImage) return;
        Sheet sheet = ui.new Sheet();
        if (hasLink) {
            sheet.info(link);
            sheet.option(R.string.browser_open_in_new_tab, R.drawable.browser_plus, () -> browser.openManual(link));
            sheet.option(R.string.browser_copy_link, R.drawable.browser_link, () -> copy(link));
            sheet.option(R.string.browser_download_link, R.drawable.browser_down, () -> confirmDownload(link, null, null));
        }
        if (hasImage) {
            sheet.option(R.string.browser_open_image_in_new_tab, R.drawable.browser_plus, () -> browser.openManual(image));
            sheet.option(R.string.browser_copy_image_url, R.drawable.browser_link, () -> copy(image));
            sheet.option(R.string.browser_save_image, R.drawable.browser_down, () -> confirmDownload(image, null, null));
        }
        sheet.open();
    }

    void external(Uri uri) {
        String scheme = uri.getScheme();
        if (!Objects.equals("tel", scheme) && !Objects.equals("mailto", scheme) && !Objects.equals("sms", scheme)) return;
        confirm(getString(R.string.browser_open_other_app_confirm), uri.toString(), () -> start(new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)));
    }

    void confirmDownload(String link, String disposition, String mime) {
        if (!BrowserTabs.allowedUrl(link)) {
            toast(getString(R.string.web_url_required));
            return;
        }
        String name = URLUtil.guessFileName(link, disposition, mime).replace('/', '_').replace('\\', '_');
        confirm(getString(R.string.browser_download_confirm), name + "\n" + Uri.parse(link).getHost(), () -> {
            // 系统下载可能跟随跨站重定向，不附带 WebView 的 Cookie。
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(link)).setTitle(name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (mime != null) request.setMimeType(mime);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                }
                activity.getSystemService(DownloadManager.class).enqueue(request);
                toast(getString(R.string.browser_download_queued));
            } catch (RuntimeException unavailable) {
                toast(getString(R.string.browser_download_failed));
            }
        });
    }

    void unsupported() {
        toast(getString(R.string.web_url_required));
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    void confirm(String title, String message, Runnable action) {
        ui.present(new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_confirm), (d, which) -> action.run()).create());
    }

    private void settings() {
        Sheet sheet = ui.new Sheet();
        sheet.redraw = this::settings;
        sheet.title(getString(R.string.browser_settings), getString(R.string.action_done), sheet::dismiss);
        // 搜索引擎按 SEARCH 的固定下标保存，切换语言只改显示名称。
        String[] engines = {getString(R.string.browser_engine_bing), getString(R.string.browser_engine_baidu), "Google", "DuckDuckGo"};
        int engine = settings.getInt("engine", 0);
        sheet.option(getString(R.string.browser_search_engine, engines[engine]), R.drawable.browser_search, () ->
                ui.present(new AlertDialog.Builder(activity).setTitle(getString(R.string.browser_default_search_engine))
                        .setSingleChoiceItems(engines, engine, (d, which) -> {
                            settings.edit().putInt("engine", which).apply();
                            d.dismiss();
                        }).create()));
        sheet.option(R.string.page_zoom, R.drawable.browser_plus, this::zoom);
        sheet.option(R.string.browser_fullscreen, R.drawable.browser_terminal, browser::toggleFullscreen);
        boolean custom = !settings.getString("agent", "").isEmpty();
        sheet.option(custom ? R.string.browser_user_agent_custom : R.string.browser_user_agent_default,
                R.drawable.browser_globe, this::userAgent);
        boolean thirdParty = settings.getBoolean("thirdParty", false);
        sheet.option(thirdParty ? R.string.browser_third_party_allowed : R.string.browser_third_party_blocked, R.drawable.browser_gear, () -> {
            settings.edit().putBoolean("thirdParty", !thirdParty).apply();
            browser.applySettings();
            settings();
        });
        sheet.info(getString(R.string.browser_shared_storage_hint));
        sheet.option(R.string.browser_clear_cache, R.drawable.browser_close, () ->
                confirm(getString(R.string.browser_clear_cache_confirm), getString(R.string.browser_clear_cache_hint),
                        () -> tab().view.clearCache(true)));
        String url = tab().url();
        if (URLUtil.isNetworkUrl(url) && !activity.isEditorSite(url)) {
            sheet.option(R.string.browser_clear_site_settings, R.drawable.browser_close, () -> clearSite(url));
        }
        sheet.open();
    }

    private void clearSite(String url) {
        Uri site = Uri.parse(url);
        String origin = site.getScheme() + "://" + site.getEncodedAuthority();
        confirm(getString(R.string.browser_clear_site_confirm), getString(R.string.browser_clear_site_hint, origin),
                () -> {
                    if (!Objects.equals(tab().url(), url) || activity.isEditorSite(url)) return;
                    tab().view.evaluateJavascript("if(location.origin===" + org.json.JSONObject.quote(origin)
                            + "){localStorage.clear();sessionStorage.clear();true}", result ->
                            toast(getString(Objects.equals("true", result) ? R.string.browser_site_settings_cleared
                                    : R.string.browser_clear_site_failed)));
                });
    }

    private void userAgent() {
        EditText input = ui.input(getString(R.string.browser_user_agent_hint), settings.getString("agent", ""));
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(getString(R.string.browser_user_agent_title))
                .setMessage(getString(R.string.browser_user_agent_scope)).setView(input)
                .setPositiveButton(getString(R.string.action_save), null).setNegativeButton(getString(R.string.action_cancel), null).create();
        ui.present(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = input.getText().toString().trim();
            if (!value.matches("[ -~]*")) {
                input.setError(getString(R.string.browser_user_agent_invalid));
                return;
            }
            settings.edit().putString("agent", value).apply();
            browser.applySettings();
            window.dismiss();
        });
    }

    private void zoom() {
        Sheet sheet = ui.new Sheet();
        sheet.redraw = this::zoom;
        sheet.title(getString(R.string.page_zoom), getString(R.string.action_done), sheet::dismiss);
        WebView view = tab().view;
        LinearLayout controls = ui.row();
        controls.addView(ui.button(getString(R.string.browser_zoom_out), 0, () -> view.zoomBy(1f / 1.2f)), grow());
        controls.addView(ui.button(getString(R.string.browser_zoom_in), 0, () -> view.zoomBy(1.2f)), grow());
        sheet.body.addView(controls);
        int percent = settings.getInt("textZoom", 100);
        TextView scale = ui.text(getString(R.string.browser_text_size, percent), 14, WHITE);
        sheet.body.addView(scale);
        SeekBar slider = new SeekBar(activity);
        slider.setMin(10);
        slider.setMax(40);
        slider.setProgress(percent / 5);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                int value = progress * 5;
                scale.setText(getString(R.string.browser_text_size, value));
                settings.edit().putInt("textZoom", value).apply();
                for (Tab tab : browser.list()) tab.view.getSettings().setTextZoom(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        sheet.body.addView(slider, -1, activity.dp(48));
        sheet.body.addView(ui.button(getString(R.string.browser_reset_text_size), 0, () -> slider.setProgress(20)));
        sheet.open();
    }
}
