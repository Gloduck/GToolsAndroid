package cn.mxecy.gtools;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static cn.mxecy.gtools.AppLanguage.getString;

/** 标签各自持有普通 WebView，外部网站不安装编辑器的原生桥。 */
final class BrowserTabs {
    private static final String BLANK = "about:blank";

    static final class Tab {
        final String id = UUID.randomUUID().toString();
        final WebView view;
        int revision;
        boolean desktop;
        boolean loading;
        boolean navigating;
        String error;
        String loadingUrl;

        Tab(WebView view, String url) {
            this.view = view;
            this.loadingUrl = url;
        }

        String url() {
            // 新建后编辑器会立即列举并显示标签，首个文档提交前 getUrl() 可能仍为空。
            String url = view.getUrl();
            if (navigating && (TextUtils.isEmpty(url) || BLANK.equals(url))) url = loadingUrl;
            return TextUtils.isEmpty(url) || BLANK.equals(url) ? "" : url;
        }

        boolean hasViewport() {
            return view.getWidth() > 0 && view.getHeight() > 0;
        }

        String title() {
            String url = url();
            if (url.isEmpty()) return getString(R.string.browser_new_tab);
            String title = view.getTitle();
            return TextUtils.isEmpty(title) ? url : title;
        }
    }

    private final MainActivity activity;
    private final FrameLayout host;
    private final FrameLayout pages;
    private final View cover;
    private final List<Tab> tabs = new ArrayList<>();
    private final BrowserPanel panel;
    private final BrowserLibrary library;
    private UserScripts scripts;
    final SharedPreferences settings;
    private BrowserAutomation automation;
    private PreviewDisplay backgroundDisplay;
    private boolean background;
    private Tab selected;
    private boolean visible;
    private View video;
    private WebChromeClient.CustomViewCallback videoCallback;
    private boolean fullscreen;
    private int originalUi;

    BrowserTabs(MainActivity activity, FrameLayout layout) {
        this.activity = activity;
        settings = activity.getSharedPreferences("browser-settings", Context.MODE_PRIVATE);
        library = new BrowserLibrary(activity);
        // 隐藏时仍参与布局，供后台操作取帧。编辑器临时移走时，也不露出后面的网页。
        host = new FrameLayout(activity);
        pages = new FrameLayout(activity);
        host.addView(pages);
        panel = new BrowserPanel(activity, this, library);
        pages.addView(panel.welcome);
        host.addView(panel.toolbar);
        cover = new View(activity);
        cover.setBackgroundColor(0xff1a1d22);
        cover.setClickable(true);
        host.addView(cover);
        layout.addView(host, 0);
        foreground(false);
        layoutChanged();
    }

    // 只使用编辑器时无需加载浏览器脚本及依赖。
    UserScripts scripts() {
        if (scripts == null) scripts = new UserScripts(activity, this);
        return scripts;
    }

    List<Tab> list() { return Collections.unmodifiableList(tabs); }
    Tab selected() { return selected; }
    BrowserAutomation automation() { return automation; }
    WebView currentView() { return visible ? selected.view : null; }
    boolean visible() { return visible; }

    View shortcut(Runnable dismissDrawer) {
        return panel.shortcut(dismissDrawer);
    }

    void languageChanged() {
        panel.languageChanged();
    }

    void setBackground(boolean enabled) {
        background = enabled;
        if (enabled) ensureDisplay();
        else if (backgroundDisplay != null) releaseDisplay();
    }

    boolean layoutUnavailable() {
        return background && backgroundDisplay == null;
    }

    private void ensureDisplay() {
        if (!background || automation == null || backgroundDisplay != null) return;
        // 也覆盖刚创建标签就按 Home，前台尚未完成首次布局的情况。
        for (Tab tab : tabs) {
            if (tab.hasViewport()) continue;
            // Activity 停止布局后，由同一个虚拟窗口承载标签容器。截图仍单独取目标页。
            backgroundDisplay = PreviewDisplay.open(activity, pages, this::releaseDisplay);
            return;
        }
    }

    private void releaseDisplay() {
        // 先把截图借走的单页归还，再把整个容器放回主窗口。
        cancelCapture();
        if (backgroundDisplay == null) return;
        backgroundDisplay.close();
        backgroundDisplay = null;
    }

    void layoutChanged() {
        releaseDisplay();
        boolean landscape = activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int height = activity.dp(landscape ? 48 : 56);
        panel.toolbar.setLayoutParams(new FrameLayout.LayoutParams(-1, height, landscape ? Gravity.TOP : Gravity.BOTTOM));
        panel.toolbar.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(-1, -1);
        if (!fullscreen) {
            if (landscape) bounds.topMargin = height;
            else bounds.bottomMargin = height;
        }
        pages.setLayoutParams(bounds);
        panel.layoutChanged();
        ensureDisplay();
    }

    // 与应用 network_security.xml 的明文访问范围保持一致。
    static boolean allowedUrl(String value) {
        if (!URLUtil.isNetworkUrl(value) || value.indexOf('\\') >= 0) return false;
        Uri uri = Uri.parse(value);
        String host = uri.getHost();
        if (TextUtils.isEmpty(host) || uri.getUserInfo() != null) return false;
        return URLUtil.isHttpsUrl(value) || "localhost".equalsIgnoreCase(host) || Objects.equals("127.0.0.1", host);
    }

    boolean shared(Tab tab) {
        return automation != null && tabs.contains(tab) && allowedUrl(tab.url());
    }

    void showSelected() {
        if (selected == null) openManual(null);
        else show(selected);
    }

    boolean offerScript(String url) {
        if (!allowedUrl(url)) return false;
        String path = Uri.parse(url).getLastPathSegment();
        if (path == null || !path.endsWith(".user.js")) return false;
        panel.menu.scripts.install(url);
        return true;
    }

    void openManual(String url) {
        if (url != null && !allowedUrl(url)) {
            panel.menu.unsupported();
            return;
        }
        if (url != null && offerScript(url)) return;
        open(url, true);
    }

    Tab open(String url, boolean show) {
        Tab tab = createTab(url, show);
        // 让新标签页成为第一条历史记录，回到空白页后仍可前进。
        tab.view.loadUrl(BLANK);
        return tab;
    }

    private Tab createTab(String url, boolean show) {
        WebView view = new WebView(new ContextThemeWrapper(activity, android.R.style.Theme_Material_Light_NoActionBar));
        Tab tab = new Tab(view, url);
        WebSettings web = view.getSettings();
        web.setJavaScriptEnabled(true);
        web.setDomStorageEnabled(true);
        web.setAllowFileAccess(false);
        web.setAllowContentAccess(false);
        web.setSupportMultipleWindows(true);
        web.setBuiltInZoomControls(true);
        web.setDisplayZoomControls(false);
        web.setUseWideViewPort(true);
        web.setLoadWithOverviewMode(true);
        applySettings(tab);
        scripts().attach(tab);
        view.setWebViewClient(new Client(tab));
        view.setWebChromeClient(new Chrome(tab));
        view.setDownloadListener((link, userAgent, disposition, mime, size) -> {
            if (view == currentView() && !offerScript(link)) panel.menu.confirmDownload(link, disposition, mime);
        });
        view.setOnLongClickListener(ignored -> longPress(view));
        view.setFocusable(false);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        tabs.add(tab);
        ensureDisplay();
        pages.addView(view, 0);
        if (selected == null) selected = tab;
        tab.navigating = !TextUtils.isEmpty(url);
        if (show) show(tab);
        else panel.refresh();
        return tab;
    }

    void applySettings() {
        for (Tab tab : tabs) applySettings(tab);
    }

    void applySettings(Tab tab) {
        WebSettings web = tab.view.getSettings();
        String agent = settings.getString("agent", "");
        if (tab.desktop) {
            agent = WebSettings.getDefaultUserAgent(activity)
                    .replaceFirst("\\([^)]*\\)", "(X11; Linux x86_64)").replace(" Mobile", "");
        }
        web.setUserAgentString(agent);
        web.setTextZoom(settings.getInt("textZoom", 100));
        CookieManager.getInstance().setAcceptThirdPartyCookies(tab.view, settings.getBoolean("thirdParty", false));
    }

    void show(Tab tab) {
        if (!tabs.contains(tab)) return;
        cancelCapture();
        clearSelection();
        selected = tab;
        selected.view.bringToFront();
        foreground(true);
        selected.view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        selected.view.setFocusableInTouchMode(true);
        selected.view.requestFocus();
        panel.refresh();
        activity.browserChanged();
    }

    private void foreground(boolean active) {
        visible = active;
        host.setTranslationZ(active ? activity.dp(1) : 0);
        host.setDescendantFocusability(active ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        host.setImportantForAccessibility(active ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        cover.setVisibility(active ? View.GONE : View.VISIBLE);
    }

    private void clearSelection() {
        panel.leave();
        if (video != null) exitVideo();
        if (fullscreen) toggleFullscreen();
        if (visible) {
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(host.getWindowToken(), 0);
            selected.view.setFocusable(false);
            selected.view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
    }

    void hide() {
        if (!visible) return;
        cancelCapture();
        clearSelection();
        foreground(false);
        activity.browserChanged();
    }

    boolean back() {
        if (!visible) return false;
        if (video != null) exitVideo();
        else if (fullscreen) toggleFullscreen();
        else if (panel.finding()) panel.endFind();
        else goBack();
        return true;
    }

    boolean canGoBack() {
        return !selected.url().isEmpty();
    }

    void goBack() {
        if (!canGoBack()) return;
        if (selected.view.canGoBack()) selected.view.goBack();
        else {
            // 新窗口可能没有初始空白页，首个请求也可能尚未提交。
            selected.navigating = false;
            selected.view.loadUrl(BLANK);
        }
    }

    void close(Tab tab) {
        int index = tabs.indexOf(tab);
        if (index < 0) return;
        if (tabs.size() == 1) releaseDisplay();
        else cancelCapture();
        tabs.remove(index);
        if (tab == selected) {
            Tab next = tabs.isEmpty() ? null : tabs.get(Math.min(index, tabs.size() - 1));
            if (visible && next != null) show(next);
            else {
                hide();
                selected = next;
            }
        }
        dispose(tab);
        panel.refresh();
    }

    private void dispose(Tab tab) {
        scripts.detach(tab);
        tab.view.setWebChromeClient(null);
        tab.view.setWebViewClient(new WebViewClient());
        pages.removeView(tab.view);
        tab.view.destroy();
    }

    void closeAll() {
        releaseDisplay();
        hide();
        for (Tab tab : tabs) dispose(tab);
        tabs.clear();
        selected = null;
        panel.refresh();
    }

    void destroy() {
        closeAll();
        panel.dismiss();
        if (scripts != null) scripts.close();
        library.close();
    }

    // 连接只属于当前编辑器文档，断开时保留浏览器标签和登录状态。
    void connect(ExecutorService io) {
        if (automation != null) return;
        automation = new BrowserAutomation(activity, io);
        panel.refresh();
    }

    void disconnect() {
        if (automation == null) return;
        releaseDisplay();
        automation = null;
        panel.refresh();
    }

    void cancelCapture() {
        if (automation != null) automation.cancelCapture();
    }

    void toggleFullscreen() {
        View decor = activity.getWindow().getDecorView();
        fullscreen = !fullscreen;
        if (fullscreen) {
            originalUi = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(originalUi | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        } else {
            decor.setSystemUiVisibility(originalUi);
        }
        layoutChanged();
    }

    private void exitVideo() {
        if (video == null) return;
        host.removeView(video);
        video = null;
        WebChromeClient.CustomViewCallback callback = videoCallback;
        videoCallback = null;
        callback.onCustomViewHidden();
    }

    private boolean longPress(WebView view) {
        WebView.HitTestResult hit = view.getHitTestResult();
        int type = hit.getType();
        if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
            Handler handler = new Handler(Looper.getMainLooper(), message -> {
                if (view == currentView()) panel.menu.context(message.getData().getString("url"), hit.getExtra());
                return true;
            });
            view.requestFocusNodeHref(handler.obtainMessage());
        } else if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            panel.menu.context(hit.getExtra(), null);
        } else if (type == WebView.HitTestResult.IMAGE_TYPE) {
            panel.menu.context(null, hit.getExtra());
        } else return false;
        return true;
    }

    private final class Client extends WebViewClient {
        final Tab tab;
        private String firstUrl;

        Client(Tab tab) {
            this.tab = tab;
            firstUrl = tab.loadingUrl;
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) return false;
            String link = request.getUrl().toString();
            if (view == currentView() && offerScript(link)) return true;
            if (allowedUrl(link) || BLANK.equals(link) || link.startsWith("blob:")) return false;
            if (URLUtil.isNetworkUrl(link)) {
                if (view == currentView()) panel.menu.unsupported();
                return true;
            }
            if (request.hasGesture() && view == currentView()) panel.menu.external(request.getUrl());
            return true;
        }

        @Override public void onPageStarted(WebView view, String url, Bitmap icon) {
            if (firstUrl != null && BLANK.equals(url)) return;
            firstUrl = null;
            scripts.navigating(tab);
            tab.revision++;
            tab.loadingUrl = url;
            tab.error = null;
            // 直到新文档提交，脚本仍可能读到上一页的正文。
            tab.navigating = true;
            tab.loading = !BLANK.equals(url);
            if (view == currentView()) panel.endFind();
            panel.refresh();
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (!request.isForMainFrame()) return;
            tab.navigating = false;
            tab.loading = false;
            tab.error = error.getDescription().toString();
            panel.refresh();
        }

        @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
            if (firstUrl != null) return;
            tab.navigating = false;
            if (view == currentView()) panel.refresh();
        }

        @Override public void onPageCommitVisible(WebView view, String url) {
            if (!BLANK.equals(url)) tab.navigating = false;
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (firstUrl != null && BLANK.equals(url)) {
                if (tab.navigating) view.loadUrl(firstUrl);
                else panel.refresh();
                firstUrl = null;
                return;
            }
            tab.navigating = false;
            tab.loading = false;
            if (tab.error == null && allowedUrl(url)) library.visit(url, tab.title());
            panel.refresh();
        }
    }

    private final class Chrome extends WebChromeClient {
        final Tab tab;

        Chrome(Tab tab) { this.tab = tab; }

        @Override public void onReceivedTitle(WebView view, String title) {
            if (tab == selected) panel.refresh();
        }

        @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean gesture, Message result) {
            if (!gesture) return false;
            // window.open 的首个地址由 WebView 自行加载。
            Tab child = createTab(null, view == currentView());
            ((WebView.WebViewTransport) result.obj).setWebView(child.view);
            result.sendToTarget();
            return true;
        }

        @Override public void onCloseWindow(WebView window) { close(tab); }

        @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            return view == currentView() && activity.chooseBrowserFile(files -> {
                if (tabs.contains(tab)) callback.onReceiveValue(files);
            }, params);
        }

        @Override public void onShowCustomView(View view, CustomViewCallback callback) {
            if (tab.view != currentView() || video != null) {
                callback.onCustomViewHidden();
                return;
            }
            video = view;
            videoCallback = callback;
            host.addView(view);
        }

        @Override public void onHideCustomView() {
            if (tab.view == currentView()) exitVideo();
        }

        // 后台网页的 JS 对话框不能打断编辑器，也不能挡住另一个标签页。
        private boolean background(WebView view, JsResult result) {
            if (view == currentView()) return false;
            result.cancel();
            return true;
        }

        @Override public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            return background(view, result);
        }

        @Override public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            return background(view, result);
        }

        @Override public boolean onJsPrompt(WebView view, String url, String message, String value, JsPromptResult result) {
            return background(view, result);
        }
    }
}
