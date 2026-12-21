package cn.mxecy.gtools;

import android.net.Uri;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import androidx.webkit.CookieManagerCompat;
import androidx.webkit.WebViewFeature;

import cn.mxecy.gtools.BrowserCookies.Cookie;
import cn.mxecy.gtools.BrowserTabs.Tab;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/** 只接受编辑器桥发来的命令。页面脚本运行在外部标签里，不能调用原生接口。 */
final class BrowserAutomation {
    private final BrowserTabs tabs;
    private final BrowserCapture capture;

    BrowserAutomation(MainActivity activity, ExecutorService io) {
        tabs = activity.browser;
        capture = new BrowserCapture(activity, io);
    }

    void cancelCapture() {
        capture.cancel();
    }

    private JSONObject state(Tab tab) throws JSONException {
        return new JSONObject().put("tab_id", tab.id).put("title", tab.title()).put("url", tab.url())
                .put("visible", tabs.currentView() == tab.view).put("revision", tab.revision)
                .put("navigating", tab.navigating).put("error", tab.navigating ? null : tab.error)
                .put("loading", tab.navigating || tab.loading || tab.view.getProgress() < 100);
    }

    private Tab find(String id) {
        for (Tab tab : tabs.list()) {
            if (Objects.equals(id, tab.id)) return tab;
        }
        throw new IllegalArgumentException("标签页已关闭");
    }

    private String url(JSONObject args) {
        String url = args.optString("url").trim();
        if (!tabs.canShare(url)) {
            throw new IllegalArgumentException("请使用编辑器站点以外的网页地址");
        }
        return url;
    }

    void handle(JSONObject args, Reply reply) {
        try {
            String action = args.getString("action");
            if (Objects.equals("list", action)) {
                JSONArray result = new JSONArray();
                for (Tab tab : tabs.list()) {
                    if (tabs.shared(tab)) result.put(state(tab));
                }
                reply.success(result);
                return;
            }
            if (Objects.equals("open", action)) {
                String target = url(args);
                Tab tab = tabs.open(target, false);
                reply.success(state(tab));
                return;
            }
            Tab tab = find(args.getString("tab_id"));
            if (!tabs.shared(tab)) {
                reply.error("NotAllowedError", "此页面不支持 AI 操作");
                return;
            }
            Object revision = args.opt("revision");
            if ((revision != null || Objects.equals("cookies", action)) && (tab.navigating
                    || !(revision instanceof Number) || tab.revision != ((Number) revision).doubleValue())) {
                reply.error("InvalidStateError", "网页已跳转，请重新获取快照");
                return;
            }
            WebView view = tab.view;
            switch (action) {
                case "state": break;
                case "show":
                    tabs.show(tab);
                    reply.success(true);
                    return;
                case "close":
                    tabs.close(tab);
                    reply.success(true);
                    return;
                case "goto":
                    String target = url(args);
                    tab.navigating = true;
                    view.loadUrl(target);
                    reply.success(state(tab).put("url", target));
                    return;
                case "reload":
                    tab.navigating = true;
                    view.reload();
                    break;
                case "back":
                    if (!view.canGoBack()) throw new IllegalArgumentException("没有上一页");
                    tab.navigating = true;
                    view.goBack();
                    break;
                case "forward":
                    if (!view.canGoForward()) throw new IllegalArgumentException("没有下一页");
                    tab.navigating = true;
                    view.goForward();
                    break;
                case "stop":
                    tab.navigating = false;
                    tab.loading = false;
                    view.stopLoading();
                    break;
                case "evaluate":
                    evaluate(tab, args.getString("script"), reply);
                    return;
                case "cookies":
                    if (tab.error != null) reply.error("InvalidStateError", tab.error);
                    else cookies(tab, args, reply);
                    return;
                case "screenshot":
                    capture.start(tab, reply);
                    return;
                case "tap":
                    tap(view, args.getDouble("x"), args.getDouble("y"));
                    break;
                case "press":
                    int key = KeyEvent.keyCodeFromString("KEYCODE_" + args.getString("key"));
                    if (key <= KeyEvent.KEYCODE_UNKNOWN) throw new IllegalArgumentException("未知按键");
                    view.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                    view.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
                    break;
                default: throw new IllegalArgumentException("未知浏览器操作");
            }
            reply.success(state(tab));
        } catch (JSONException | IllegalArgumentException error) {
            reply.error("TypeError", error.getMessage());
        }
    }

    private static JSONObject metadata(Cookie cookie) throws JSONException {
        return new JSONObject().put("name", cookie.name).put("domain", cookie.domain).put("path", cookie.path)
                .put("secure", cookie.secure).put("http_only", cookie.httpOnly)
                .put("same_site", cookie.sameSite == null ? JSONObject.NULL : cookie.sameSite)
                .put("expires", cookie.expires == null ? JSONObject.NULL : cookie.expires);
    }

    private static BrowserCookies readCookies(CookieManager manager, String url) {
        Uri uri = Uri.parse(url);
        return new BrowserCookies(uri.getHost(), uri.getEncodedPath(), Objects.equals("https", uri.getScheme()),
                CookieManagerCompat.getCookieInfo(manager, url));
    }

    private void cookies(Tab tab, JSONObject args, Reply reply) throws JSONException {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            reply.error("NotSupportedError", "请更新 Android 系统 WebView 以管理 Cookie");
            return;
        }
        String operation = args.optString("operation");
        boolean set = Objects.equals("set", operation);
        if (args.has("url") || set != args.has("value")) throw new IllegalArgumentException("Cookie 参数无效");
        String url = tab.url();
        int revision = tab.revision;
        CookieManager manager = CookieManager.getInstance();
        BrowserCookies page;
        try {
            page = readCookies(manager, url);
        } catch (RuntimeException error) {
            reply.error("OperationError", error.getMessage());
            return;
        }
        final List<Cookie> targets;
        switch (operation) {
            case "list":
                JSONArray result = new JSONArray();
                for (Cookie cookie : page.entries) result.put(metadata(cookie));
                reply.success(new JSONObject().put("cookies", result));
                return;
            case "clear":
                targets = page.entries;
                break;
            case "set":
            case "delete":
                try {
                    Cookie target = page.target(args::opt, set);
                    targets = target == null ? Collections.emptyList() : Collections.singletonList(target);
                } catch (ClassCastException invalid) {
                    throw new IllegalArgumentException("Cookie 参数类型无效");
                }
                break;
            default: throw new IllegalArgumentException("未知 Cookie 操作");
        }
        if (targets.isEmpty()) {
            reply.success(new JSONObject().put("deleted", 0));
            return;
        }
        // WebView 在主线程逐条回调，全部完成后再核对实际保存或删除的项目。
        ValueCallback<Boolean> done = new ValueCallback<Boolean>() {
            int remaining = targets.size();

            @Override public void onReceiveValue(Boolean success) {
                if (--remaining != 0 || tabs.automation() != BrowserAutomation.this) return;
                if (!tabs.shared(tab) || tab.revision != revision || tab.navigating
                        || !Objects.equals(url, tab.url())) {
                    reply.error("InvalidStateError", "网页已切换或浏览器助手已断开");
                    return;
                }
                try {
                    BrowserCookies updated = readCookies(manager, url);
                    if (!set) {
                        int deleted = 0;
                        for (Cookie target : targets) {
                            if (updated.find(target.name, target.domain, target.path) == null) deleted++;
                        }
                        reply.success(new JSONObject().put("deleted", deleted));
                        return;
                    }
                    Cookie target = targets.get(0);
                    Cookie saved = success ? updated.find(target.name, target.domain, target.path) : null;
                    if (saved != null) reply.success(new JSONObject().put("cookie", metadata(saved)));
                    else reply.error("OperationError", "WebView 未保存该 Cookie");
                } catch (RuntimeException | JSONException error) {
                    reply.error("OperationError", error.getMessage());
                }
            }
        };
        String value = (String) args.opt("value");
        for (Cookie target : targets) {
            String header = BrowserCookies.header(target, value);
            try {
                manager.setCookie(url, header, done);
            } catch (RuntimeException error) {
                // 写入异常可能包含完整的 Set-Cookie，不能将原始请求回传。
                reply.error("OperationError", "CookieManager.setCookie: " + error.getClass().getSimpleName());
                return;
            }
        }
    }

    private void evaluate(Tab tab, String script, Reply reply) {
        if (tab.url().isEmpty()) {
            reply.error("InvalidStateError", "请等待网页载入");
            return;
        }
        int revision = tab.revision;
        // 提交到渲染进程后可能已切换文档，不能把上一页的操作发往新地址。
        String source = "(() => { try { if (location.href !== " + JSONObject.quote(tab.url())
                + ") throw Error('网页地址已改变'); return {value:(" + script
                + "\n)}; } catch(e) {return {error:e?.stack || String(e)}} })()";
        tab.view.evaluateJavascript(source, result -> {
            if (!tabs.shared(tab) || tab.revision != revision) {
                reply.error("InvalidStateError", "网页已切换或浏览器助手已断开");
                return;
            }
            try {
                Object response = new JSONTokener(result == null ? "null" : result).nextValue();
                if (!(response instanceof JSONObject)) throw new JSONException("网页未返回有效结果");
                JSONObject data = (JSONObject) response;
                if (data.has("error")) reply.error("OperationError", data.getString("error"));
                else reply.success(data.opt("value"));
            } catch (JSONException error) {
                reply.error("OperationError", error.getMessage());
            }
        });
    }

    // 坐标相对当前可见视口归一化，避免页面缩放和屏幕密度导致点击位置偏移。
    private static void tap(WebView view, double x, double y) {
        if (!(x >= 0 && x < 1 && y >= 0 && y < 1)) throw new IllegalArgumentException("点击位置超出网页");
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                    (float) x * view.getWidth(), (float) y * view.getHeight(), 0);
            try {
                view.dispatchTouchEvent(event);
            } finally {
                event.recycle();
            }
        }
    }
}
