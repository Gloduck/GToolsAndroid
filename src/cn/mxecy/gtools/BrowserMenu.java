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

import static cn.mxecy.gtools.BrowserPanel.WHITE;
import static cn.mxecy.gtools.BrowserPanel.grow;

/** 处理标签页菜单中的浏览、分享、下载和数据管理操作。 */
final class BrowserMenu {
    private static final String[] ENGINES = {"必应", "百度", "Google", "DuckDuckGo"};
    private static final String[] SEARCH = {"https://www.bing.com/search?q=", "https://www.baidu.com/s?wd=",
            "https://www.google.com/search?q=", "https://duckduckgo.com/?q="};
    private final MainActivity activity;
    private final BrowserTabs browser;
    private final BrowserLibrary library;
    private final BrowserPanel ui;
    private final SharedPreferences settings;

    BrowserMenu(MainActivity activity, BrowserTabs browser, BrowserLibrary library, BrowserPanel ui) {
        this.activity = activity;
        this.browser = browser;
        this.library = library;
        this.ui = ui;
        settings = browser.settings;
    }

    private Tab tab() { return browser.selected(); }

    void open() {
        Sheet sheet = ui.new Sheet();
        WebView view = tab().view;
        LinearLayout tools = ui.row();
        ui.tool(tools, sheet, "上一页", R.drawable.browser_back, browser.canGoBack(), browser::goBack);
        ui.tool(tools, sheet, "下一页", R.drawable.browser_next, view.canGoForward(), view::goForward);
        ui.tool(tools, sheet, tab().loading ? "停止加载" : "刷新",
                tab().loading ? R.drawable.browser_close : R.drawable.browser_refresh, true, ui::reload);
        ui.tool(tools, sheet, "新标签页", R.drawable.browser_plus, true, () -> browser.openManual(null));
        sheet.body.addView(tools);
        if (browser.shared(tab())) sheet.info("AI 可操作浏览器网页，可在编辑器的浏览器助手中断开连接。");
        sheet.option("书签", R.drawable.browser_star, () -> entries(true));
        sheet.option("历史记录", R.drawable.browser_history, () -> entries(false));
        sheet.option("下载", R.drawable.browser_down, () -> start(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)));
        sheet.option("在网页中查找", R.drawable.browser_search, ui::find);
        sheet.option("复制链接或分享", R.drawable.browser_link, this::share);
        sheet.option(tab().desktop ? "切换到移动版网站" : "桌面版网站", R.drawable.browser_terminal, () -> {
            tab().desktop = !tab().desktop;
            browser.applySettings(tab());
            view.reload();
        });
        sheet.option("浏览器设置", R.drawable.browser_gear, this::settings);
        sheet.open();
    }

    String resolve(String value) {
        String host = value.split("[/?#]", 2)[0];
        String url = value;
        if (!URLUtil.isNetworkUrl(value)) {
            boolean local = host.matches("(?i)(localhost|127\\.0\\.0\\.1)(:\\d+)?");
            if (value.contains("://")) return null;
            if (!local && (value.matches(".*\\s.*") || !host.contains("."))) {
                return SEARCH[settings.getInt("engine", 0)] + Uri.encode(value);
            }
            url = (local ? "http://" : "https://") + value;
        }
        return BrowserTabs.allowedUrl(url) ? Uri.parse(url).normalizeScheme().toString() : null;
    }

    void entries(boolean saved) {
        String name = saved ? "书签" : "历史记录";
        SearchView search = new SearchView(activity);
        search.setIconifiedByDefault(false);
        search.setQueryHint("搜索" + name);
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
            tab().view.loadUrl(entry.url);
        });
        list.setOnItemLongClickListener((parent, v, index, id) -> {
            Entry entry = adapter.getItem(index);
            Sheet options = ui.new Sheet();
            options.info(entry.title);
            options.option("在新标签页打开", R.drawable.browser_plus, () -> browser.openManual(entry.url));
            options.option(saved ? "编辑书签" : "添加书签", R.drawable.browser_star, () -> bookmark(entry, saved));
            options.option("删除", R.drawable.browser_close, () -> {
                library.remove(saved, entry.url);
                entries(saved);
            });
            options.open();
            return true;
        });
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(name).setView(content)
                .setNegativeButton("关闭", null);
        if (saved) {
            builder.setPositiveButton("添加书签", (d, which) -> bookmark(new Entry(tab().title(), tab().url()), false));
        } else {
            builder.setPositiveButton("清空历史", (d, which) -> confirm("清空浏览历史？", "书签、网站数据和打开的标签页会保留。",
                    library::clearHistory));
        }
        AlertDialog window = builder.create();
        ui.present(window);
        library.list(saved, records -> {
            if (!window.isShowing()) return;
            adapter.addAll(records);
            if (records.isEmpty()) window.setTitle("暂无" + name);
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
        EditText title = ui.input("名称", entry.title);
        EditText address = ui.input("网址", entry.url);
        body.addView(title);
        body.addView(address);
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(edit ? "编辑书签" : "添加书签")
                .setView(body).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        ui.present(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String url = address.getText().toString().trim();
            if (!BrowserTabs.allowedUrl(url)) {
                address.setError("请填写完整网址");
                return;
            }
            String name = title.getText().toString().trim();
            library.bookmark(edit ? entry.url : null, url, name.isEmpty() ? url : name);
            window.dismiss();
            toast("已保存书签");
        });
    }

    private void start(Intent action) {
        try {
            activity.startActivity(action);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            toast("没有可用的应用");
        }
    }

    private void copy(String value) {
        toast(activity.copyText(value) ? "已复制" : "复制失败");
    }

    private void share() {
        String url = tab().url();
        if (!URLUtil.isNetworkUrl(url)) {
            toast("当前网页没有可分享的网址");
            return;
        }
        Sheet sheet = ui.new Sheet();
        sheet.info(url);
        sheet.option("复制链接", R.drawable.browser_link, () -> copy(url));
        sheet.option("分享", R.drawable.browser_next, () -> start(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), "分享链接")));
        sheet.option("用外部浏览器打开", R.drawable.browser_globe, () -> activity.openLink(Uri.parse(url)));
        sheet.open();
    }

    void context(String link, String image) {
        boolean hasLink = URLUtil.isNetworkUrl(link);
        boolean hasImage = URLUtil.isNetworkUrl(image);
        if (!hasLink && !hasImage) return;
        Sheet sheet = ui.new Sheet();
        if (hasLink) {
            sheet.info(link);
            sheet.option("在新标签页打开", R.drawable.browser_plus, () -> browser.openManual(link));
            sheet.option("复制链接", R.drawable.browser_link, () -> copy(link));
            sheet.option("下载链接", R.drawable.browser_down, () -> confirmDownload(link, null, null));
        }
        if (hasImage) {
            sheet.option("在新标签页查看图片", R.drawable.browser_plus, () -> browser.openManual(image));
            sheet.option("复制图片地址", R.drawable.browser_link, () -> copy(image));
            sheet.option("保存图片", R.drawable.browser_down, () -> confirmDownload(image, null, null));
        }
        sheet.open();
    }

    void external(Uri uri) {
        String scheme = uri.getScheme();
        if (!Objects.equals("tel", scheme) && !Objects.equals("mailto", scheme) && !Objects.equals("sms", scheme)) return;
        confirm("使用其他应用打开？", uri.toString(), () -> start(new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)));
    }

    void confirmDownload(String link, String disposition, String mime) {
        if (!BrowserTabs.allowedUrl(link)) {
            toast("仅支持 HTTPS 或本机 HTTP 下载链接");
            return;
        }
        String name = URLUtil.guessFileName(link, disposition, mime).replace('/', '_').replace('\\', '_');
        confirm("下载文件？", name + "\n" + Uri.parse(link).getHost(), () -> {
            // 系统下载可能跟随跨站重定向，不附带 WebView 的 Cookie。
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(link)).setTitle(name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (mime != null) request.setMimeType(mime);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                }
                activity.getSystemService(DownloadManager.class).enqueue(request);
                toast("已加入系统下载");
            } catch (RuntimeException unavailable) {
                toast("无法启动系统下载");
            }
        });
    }

    void unsupported() {
        toast("仅支持 HTTPS 和 localhost、127.0.0.1 的 HTTP 地址");
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    void confirm(String title, String message, Runnable action) {
        ui.present(new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setNegativeButton("取消", null).setPositiveButton("确定", (d, which) -> action.run()).create());
    }

    private void settings() {
        Sheet sheet = ui.new Sheet();
        sheet.title("浏览器设置", "完成", sheet::dismiss);
        int engine = settings.getInt("engine", 0);
        sheet.option("搜索引擎 · " + ENGINES[engine], R.drawable.browser_search, () ->
                ui.present(new AlertDialog.Builder(activity).setTitle("默认搜索引擎")
                        .setSingleChoiceItems(ENGINES, engine, (d, which) -> {
                            settings.edit().putInt("engine", which).apply();
                            d.dismiss();
                        }).create()));
        sheet.option("页面缩放", R.drawable.browser_plus, this::zoom);
        sheet.option("全屏浏览", R.drawable.browser_terminal, browser::toggleFullscreen);
        sheet.option("用户代理 · " + (settings.getString("agent", "").isEmpty() ? "默认" : "自定义"),
                R.drawable.browser_globe, this::userAgent);
        boolean thirdParty = settings.getBoolean("thirdParty", false);
        sheet.option("第三方 Cookie · " + (thirdParty ? "允许" : "阻止"), R.drawable.browser_gear, () -> {
            settings.edit().putBoolean("thirdParty", !thirdParty).apply();
            browser.applySettings();
            settings();
        });
        sheet.info("浏览器与编辑器共用网站存储，第三方 Cookie 设置仅影响浏览器标签页。");
        sheet.option("清除网页资源缓存", R.drawable.browser_close, () ->
                confirm("清除资源缓存？", "同时清除浏览器和编辑器的网络缓存。保留 Cookie 和本地项目。",
                        () -> tab().view.clearCache(true)));
        String url = tab().url();
        if (URLUtil.isNetworkUrl(url) && !activity.isEditorSite(url)) {
            sheet.option("清除本站本地设置", R.drawable.browser_close, () -> clearSite(url));
        }
        sheet.open();
    }

    private void clearSite(String url) {
        Uri site = Uri.parse(url);
        String origin = site.getScheme() + "://" + site.getEncodedAuthority();
        confirm("清除本站本地设置？", origin + "\n清除 localStorage 和本页 sessionStorage。保留 Cookie、数据库和本地文件。",
                () -> {
                    if (!Objects.equals(tab().url(), url) || activity.isEditorSite(url)) return;
                    tab().view.evaluateJavascript("if(location.origin===" + org.json.JSONObject.quote(origin)
                            + "){localStorage.clear();sessionStorage.clear();true}", result ->
                            toast(Objects.equals("true", result) ? "已清除本站本地设置" : "无法清除本站本地设置"));
                });
    }

    private void userAgent() {
        EditText input = ui.input("留空使用系统默认值", settings.getString("agent", ""));
        AlertDialog window = new AlertDialog.Builder(activity).setTitle("浏览器 User-Agent")
                .setMessage("对所有移动版标签页生效。").setView(input)
                .setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        ui.present(window);
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = input.getText().toString().trim();
            if (!value.matches("[ -~]*")) {
                input.setError("仅支持可打印的 ASCII 字符");
                return;
            }
            settings.edit().putString("agent", value).apply();
            browser.applySettings();
            window.dismiss();
        });
    }

    private void zoom() {
        Sheet sheet = ui.new Sheet();
        sheet.title("页面缩放", "完成", sheet::dismiss);
        WebView view = tab().view;
        LinearLayout controls = ui.row();
        controls.addView(ui.button("−  缩小", 0, () -> view.zoomBy(1f / 1.2f)), grow());
        controls.addView(ui.button("＋  放大", 0, () -> view.zoomBy(1.2f)), grow());
        sheet.body.addView(controls);
        int percent = settings.getInt("textZoom", 100);
        TextView scale = ui.text("浏览器文字 · " + percent + "%", 14, WHITE);
        sheet.body.addView(scale);
        SeekBar slider = new SeekBar(activity);
        slider.setMin(10);
        slider.setMax(40);
        slider.setProgress(percent / 5);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                int value = progress * 5;
                scale.setText("浏览器文字 · " + value + "%");
                settings.edit().putInt("textZoom", value).apply();
                for (Tab tab : browser.list()) tab.view.getSettings().setTextZoom(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        sheet.body.addView(slider, -1, activity.dp(48));
        sheet.body.addView(ui.button("重置文字大小", 0, () -> slider.setProgress(20)));
        sheet.open();
    }
}
