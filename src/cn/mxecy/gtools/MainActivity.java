package cn.mxecy.gtools;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.view.ContextThemeWrapper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.ConsoleMessage;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.Collections;
import java.util.Objects;

public final class MainActivity extends Activity {
    private EditorAddress address;
    private EditorSettings settings;
    private final Configuration lastConfig = new Configuration();
    private RuntimeChecks runtime;
    private static final int ATTACHMENTS = 400;
    private FrameLayout layout;
    private TaskWebView editor;
    private WebView popup;
    private EditorBridge bridge;
    private ValueCallback<Uri[]> attachments;
    private boolean loadingFailed;
    private boolean started;
    private boolean resumed;
    final RequestLog requests = new RequestLog();
    TaskSupport tasks;
    LocalExecutor local;
    BrowserTabs browser;

    boolean isEditorSite(String url) {
        if (address == null || url == null || url.isEmpty()) return false;
        // 网站路径和查询参数不受编辑器入口的路径格式限制，单独比较来源。
        Uri uri = Uri.parse(url);
        return address.sameOrigin(uri.getScheme() + "://" + uri.getEncodedAuthority());
    }

    void browserChanged() {
        if (!browser.visible() && !isFinishing() && !isDestroyed()) {
            if (editor == null || loadingFailed) settings.editAddress(address);
            else if (popup == null) editor.requestFocus();
        }
        updateShortcuts();
        updateBackgroundDisplays();
    }

    boolean started() { return started; }
    boolean resumed() { return resumed; }

    boolean copyText(String text) {
        try {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("GTools", text));
            return true;
        } catch (RuntimeException error) {
            return false;
        }
    }

    void setTaskProtection(boolean active) {
        if (editor != null) editor.setTaskProtection(active);
        updateBackgroundDisplays();
    }

    private void updateBackgroundDisplays() {
        if (bridge == null) return;
        browser.setBackground(!started && editor.protectedTask);
        // 手动保护和本机执行器可以单独运行，只有 AI 任务需要在后台继续绘制预览。
        bridge.setBackgroundPreview((!started || browser.visible()) && editor.protectedTask && tasks.aiTaskRunning()
                && popup == null && !isFinishing() && address.matches(editor.getUrl()));
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        lastConfig.setTo(getResources().getConfiguration());
        AppLanguage.refresh(this);
        layout = new FrameLayout(this);
        setContentView(layout);
        if (Build.VERSION.SDK_INT >= 30) {
            // 由应用绘制安全区底色，实际网页仍避开状态栏、导航栏、挖孔和输入法。
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(params);
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
            layout.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        setEdgeColors(0xff181818, 0xff1e1e1e);
        runtime = new RuntimeChecks(this);
        if (!runtime.canStart()) {
            runtime.show(null);
            return;
        }

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        SharedPreferences preferences = getSharedPreferences("editor-settings", MODE_PRIVATE);
        tasks = new TaskSupport(this, preferences);
        local = new LocalExecutor(this);
        settings = new EditorSettings(this, preferences);
        browser = new BrowserTabs(this, layout);
        settings.start();
    }

    void setEdgeColors(int left, int right) {
        // 按边延续活动栏和编辑区的颜色，不把整块挖孔留白画成另一种灰色。
        layout.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{left, left, right, right}));
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller == null) return;
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(Color.luminance(left) > 0.45 ? mask : 0, mask);
        }
    }

    void openEditor(EditorAddress selected) {
        openEditor(selected, false);
    }

    void showRuntimeChecks() {
        runtime.show(bridge);
    }

    void showExecutor() {
        if (editor != null && address.matches(editor.getUrl()) && !loadingFailed) {
            local.show(editor, address);
        } else {
            Toast.makeText(this, AppLanguage.getString(R.string.editor_open_first), Toast.LENGTH_SHORT).show();
        }
    }

    private void releasePage() {
        if (browser != null) browser.disconnect();
        if (tasks != null) tasks.reset();
        if (local != null) local.stop(false);
        requests.clear();
    }

    void forceReload() {
        if (bridge == null || loadingFailed || !address.matches(editor.getUrl())) {
            openEditor(address, true);
            return;
        }
        bridge.clearOfflineCache(cleared -> {
            if (!cleared) Toast.makeText(this, AppLanguage.getString(R.string.editor_partial_cache_clear), Toast.LENGTH_LONG).show();
            openEditor(address, true);
        });
    }

    private void openEditor(EditorAddress selected, boolean fresh) {
        // 每个站点使用独立的桥实例，不向新站点转发旧页面的文件或截图回调。
        closeEditor();
        address = selected;
        loadingFailed = false;
        editor = createBrowser();
        editor.getSettings().setUseWideViewPort(true);
        try {
            bridge = new EditorBridge(this, editor, selected);
        } catch (IOException error) {
            throw new IllegalStateException(AppLanguage.getString(R.string.editor_script_unavailable), error);
        } catch (IllegalArgumentException invalid) {
            closeEditor();
            showFailure();
            return;
        }
        editor.setWebViewClient(new EditorClient(selected, fresh));
        editor.setWebChromeClient(new Chrome());
        editor.requestFocus();
        if (fresh) {
            editor.clearCache(true);
            editor.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
            editor.loadUrl(selected.url, Collections.singletonMap("Cache-Control", "no-cache"));
        } else {
            editor.loadUrl(selected.url);
        }
    }

    void setPageZoom(int percent) {
        editor.evaluateJavascript("window.dispatchEvent(new CustomEvent('gtools-zoom', {detail:" + percent + "}))", null);
    }

    void updateLanguage() {
        if (!AppLanguage.refresh(this)) return;
        if (bridge != null) bridge.languageChanged();
        if (browser != null) browser.languageChanged();
        if (tasks != null) tasks.update();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        int changes = lastConfig.updateFrom(config);
        int languageChanges = ActivityInfo.CONFIG_LOCALE | ActivityInfo.CONFIG_LAYOUT_DIRECTION;
        if ((changes & languageChanges) != 0) updateLanguage();
        // 单独切换语言时不改变网页布局，避免取消进行中的截图。
        if ((changes & ~languageChanges) == 0) return;
        if (editor != null) settings.restoreZoom(address);
        if (browser != null) browser.layoutChanged();
    }

    void retryIfFailed() {
        if (loadingFailed) openEditor(address);
    }

    private void showFailure() {
        if (loadingFailed || isFinishing() || isDestroyed()) return;
        releasePage();
        loadingFailed = true;
        new AlertDialog.Builder(this).setMessage(AppLanguage.getString(R.string.editor_load_failed))
                .setPositiveButton(AppLanguage.getString(R.string.action_retry), (dialog, which) -> retryIfFailed())
                .setNeutralButton(AppLanguage.getString(R.string.editor_change_address), (dialog, which) -> settings.editAddress(address))
                .setNegativeButton(AppLanguage.getString(R.string.action_close), (dialog, which) -> finish()).setCancelable(false).show();
    }

    private static final class TaskWebView extends WebView {
        private boolean protectedTask;

        TaskWebView(Activity activity) {
            super(new ContextThemeWrapper(activity, android.R.style.Theme_Material_Light_NoActionBar));
        }

        // 前台服务保住进程后，WebView 仍会按隐藏窗口节流网页定时器。
        // 仅保护主页面运行中的任务，不改变实际窗口可见性、焦点和原生权限判断。
        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(protectedTask ? View.VISIBLE : visibility);
        }

        void setTaskProtection(boolean active) {
            if (protectedTask == active) return;
            protectedTask = active;
            // 任务可能在后台开始或结束，立即同步当前状态，不等下一次窗口切换。
            if (getWindowVisibility() != View.VISIBLE) onWindowVisibilityChanged(getWindowVisibility());
        }
    }

    private TaskWebView createBrowser() {
        // 两个 WebView 都按内嵌预览的浅色方案渲染。编辑器自身仍使用用户选择的主题。
        TaskWebView view = new TaskWebView(this);
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        layout.addView(view);
        return view;
    }

    void openLink(Uri uri) {
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme())) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, AppLanguage.getString(R.string.external_browser_missing), Toast.LENGTH_SHORT).show();
        }
    }

    private final class EditorClient extends WebViewClient {
        private final EditorAddress selected;
        private final boolean fresh;

        EditorClient(EditorAddress selected, boolean fresh) {
            this.selected = selected;
            this.fresh = fresh;
        }

        @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
            // 单页应用切换路径时可能没有新文档，离开受信任页面也要撤销本机连接。
            if (view == editor && !selected.matches(url)) releasePage();
        }

        @Override public void onPageStarted(WebView view, String url, Bitmap icon) {
            if (view != editor) return;
            releasePage();
            loadingFailed = false;
            bridge.reset();
            closePopup();
            if (!selected.matches(url)) {
                view.stopLoading();
                showFailure();
            }
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (view != editor) return true;
            if (!request.isForMainFrame() || selected.matches(request.getUrl().toString())) return false;
            if (request.hasGesture()) {
                Uri uri = request.getUrl();
                if (URLUtil.isNetworkUrl(uri.toString())) browser.openManual(uri.toString());
            } else if (request.isRedirect()) showFailure();
            return true;
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (view == editor && request.isForMainFrame()) showFailure();
        }

        @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            if (view == editor && request.isForMainFrame() && response.getStatusCode() >= 400) showFailure();
        }

        @Override public void onPageCommitVisible(WebView view, String url) {
            if (view == editor && selected.matches(url)) {
                settings.restoreZoom(selected);
                // 文档启动脚本在创建 WebView 时注册，此后可能已切换语言。
                bridge.languageChanged();
            }
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (fresh && view == editor && selected.matches(url)) {
                view.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
            }
        }
    }

    boolean chooseBrowserFile(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        return chooseFile(callback, params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);
    }

    boolean chooseFile(ValueCallback<Uri[]> callback, boolean multiple) {
        if (attachments != null) return false;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        try {
            startActivityForResult(intent, ATTACHMENTS);
            attachments = callback;
            return true;
        } catch (ActivityNotFoundException error) {
            return false;
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override public boolean onConsoleMessage(ConsoleMessage message) {
            requests.console(message);
            return true;
        }

        @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                  FileChooserParams params) {
            if (view != editor || !address.matches(view.getUrl())) return false;
            return chooseBrowserFile(callback, params);
        }

        @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean userGesture, Message result) {
            if (view != editor || !userGesture || popup != null || !address.matches(view.getUrl())) return false;
            // 独立预览依赖同一浏览器配置的 Blob 地址和 BroadcastChannel，不安装原生桥。
            popup = createBrowser();
            updateShortcuts();
            popup.setWebChromeClient(new WebChromeClient() {
                @Override public void onCloseWindow(WebView window) { closePopup(); }
            });
            popup.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView child, WebResourceRequest request) {
                    if (!request.isForMainFrame()) return false;
                    Uri uri = request.getUrl();
                    if (uri.toString().startsWith("blob:" + address.origin + "/")) return false;
                    child.post(() -> {
                        if (popup != child) return;
                        closePopup();
                        browser.openManual(uri.toString());
                    });
                    return true;
                }
            });
            ((WebView.WebViewTransport) result.obj).setWebView(popup);
            result.sendToTarget();
            return true;
        }
    }

    private void closePopup() {
        if (popup == null) return;
        layout.removeView(popup);
        popup.destroy();
        popup = null;
        if (editor != null && !isFinishing() && !isDestroyed()) {
            editor.requestFocus();
            updateShortcuts();
        }
    }

    boolean editorVisible() {
        return popup == null && !browser.visible() && !isFinishing() && !isDestroyed() && hasWindowFocus()
                && editor != null && editor.isShown() && editor.getWindowVisibility() == View.VISIBLE
                && address.matches(editor.getUrl());
    }

    void forwardShortcut(KeyEvent event) {
        // 直接转交当前 WebView，避免重新注入系统输入队列。
        editor.dispatchKeyEvent(event);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) updateBackgroundDisplays();
        updateShortcuts();
    }

    private void updateShortcuts() {
        ShortcutService.setForeground(this, resumed && hasWindowFocus() && editor != null && popup == null && !browser.visible());
    }

    @Override protected void onStart() {
        super.onStart();
        if (browser != null) browser.cancelCapture();
        started = true;
        updateBackgroundDisplays();
    }

    @Override protected void onStop() {
        if (browser != null) browser.cancelCapture();
        started = false;
        updateBackgroundDisplays();
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (tasks != null) tasks.update();
        updateShortcuts();
    }

    @Override protected void onPause() {
        resumed = false;
        updateShortcuts();
        super.onPause();
    }

    @Override protected void onActivityResult(int requestCode, int result, Intent data) {
        super.onActivityResult(requestCode, result, data);
        if (requestCode == ATTACHMENTS && attachments != null) {
            completeAttachments(parseAttachments(result, data));
        } else if (bridge != null) {
            bridge.onResult(requestCode, result, data);
        }
    }

    private static Uri[] parseAttachments(int result, Intent data) {
        if (result != RESULT_OK || data == null) return null;
        ClipData selection = data.getClipData();
        Uri[] uris;
        if (selection != null) {
            uris = new Uri[selection.getItemCount()];
            for (int i = 0; i < uris.length; i++) uris[i] = selection.getItemAt(i).getUri();
        } else {
            uris = WebChromeClient.FileChooserParams.parseResult(result, data);
            if (uris == null) return null;
        }
        for (Uri uri : uris) {
            if (uri == null || !Objects.equals(ContentResolver.SCHEME_CONTENT, uri.getScheme())) return null;
        }
        return uris;
    }

    private void completeAttachments(Uri[] uris) {
        ValueCallback<Uri[]> callback = attachments;
        attachments = null;
        if (callback != null) callback.onReceiveValue(uris);
    }

    @Override public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (browser != null && browser.back()) return;
        if (popup != null) closePopup();
        else if (address != null) settings.showMenu(address);
        else finish();
    }

    private void closeEditor() {
        releasePage();
        completeAttachments(null);
        closePopup();
        if (bridge != null) bridge.close();
        bridge = null;
        if (editor != null) {
            editor.setWebViewClient(new WebViewClient());
            editor.setWebChromeClient(null);
            layout.removeView(editor);
            editor.destroy();
            editor = null;
        }
    }

    @Override protected void onDestroy() {
        ShortcutService.setForeground(this, false);
        closeEditor();
        if (browser != null) browser.destroy();
        super.onDestroy();
    }
}
