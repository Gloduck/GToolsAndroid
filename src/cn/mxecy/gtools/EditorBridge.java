package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.WebView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class EditorBridge implements Closeable {
    private static final String[] MODULES = {
            "device.js", "files.js", "capture.js", "requests.js", "console.js", "pair.js", "tasks.js", "runtime.js"
    };
    private final MainActivity activity;
    private final EditorAddress address;
    private final WebView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final PreviewCapture capture;
    private final String guard = UUID.randomUUID().toString();
    private volatile EditorFiles files;
    private int runtimeCheck;
    private Consumer<JSONObject> onRuntime;
    private final Runnable runtimeTimeout = () -> finishRuntime(null);
    private Consumer<Boolean> onCleared;
    private final Runnable clearTimeout = () -> finishClear(false);

    EditorBridge(MainActivity activity, WebView view, EditorAddress address) throws IOException {
        this.activity = activity;
        this.view = view;
        this.address = address;
        capture = new PreviewCapture(activity, view, io);
        Set<String> origins = Collections.singleton(address.origin);
        WebViewCompat.addWebMessageListener(view, "GToolsEditor", origins,
                (webView, message, origin, mainFrame, proxy) -> {
                    if (mainFrame && address.sameOrigin(origin.toString())
                            && files != null && address.matches(view.getUrl())
                            && message.getType() == WebMessageCompat.TYPE_STRING) {
                        receive(message.getData(), proxy);
                    }
                });
        WebViewCompat.addDocumentStartJavaScript(view, startupScript(), origins);
    }

    private String readAsset(String file) throws IOException {
        try (InputStream input = activity.getAssets().open(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private String messages() {
        Map<String, String> labels = new HashMap<>();
        labels.put("bridge_preview_required", getString(R.string.bridge_preview_required));
        labels.put("bridge_preview_incomplete", getString(R.string.bridge_preview_incomplete));
        labels.put("bridge_marker_area_missing", getString(R.string.bridge_marker_area_missing));
        labels.put("bridge_preview_moved", getString(R.string.bridge_preview_moved));
        labels.put("bridge_preview_covered", getString(R.string.bridge_preview_covered));
        labels.put("bridge_capture_in_progress", getString(R.string.bridge_capture_in_progress));
        labels.put("bridge_preview_failed", getString(R.string.bridge_preview_failed));
        labels.put("bridge_page_hidden", getString(R.string.bridge_page_hidden));
        labels.put("bridge_request_too_large", getString(R.string.bridge_request_too_large));
        labels.put("bridge_browser_disconnected", getString(R.string.bridge_browser_disconnected));
        labels.put("bridge_browser_click_connect", getString(R.string.bridge_browser_click_connect));
        labels.put("bridge_invalid_filename", getString(R.string.bridge_invalid_filename));
        labels.put("bridge_invalid_contents", getString(R.string.bridge_invalid_contents));
        labels.put("preview_changing_window", getString(R.string.preview_changing_window));
        labels.put("files_selection_canceled", getString(R.string.files_selection_canceled));
        return new JSONObject(labels).toString();
    }

    void languageChanged() {
        if (address.matches(view.getUrl())) {
            view.evaluateJavascript("window.dispatchEvent(new CustomEvent('gtools-app-language', {detail:"
                    + messages() + "}))", null);
        }
    }

    private String startupScript() throws IOException {
        StringBuilder script = new StringBuilder("(() => { 'use strict';\n");
        script.append("if (window !== top || location.origin !== ").append(JSONObject.quote(address.origin))
                .append(" || location.pathname !== ").append(JSONObject.quote(address.path)).append(") return;\n");
        // 原生端口对来源内的网页可见，只有文档启动脚本的闭包持有调用凭证。
        script.append("const guard = '").append(guard).append("';\n");
        script.append("const messages = ").append(messages()).append(";\n");
        script.append("const landscapeCss = ").append(JSONObject.quote(readAsset("landscape.css"))).append(";\n");
        for (String file : MODULES) script.append(readAsset(file)).append('\n');
        return script.append(readAsset("start.js")).append("\n})();\n//# sourceURL=")
                .append(RequestLog.SCRIPT_URL).toString();
    }

    private void receive(String data, JavaScriptReplyProxy proxy) {
        if (data == null || data.length() > 1048576) return;
        final EditorFiles session = files;
        final int id;
        final String op;
        final JSONObject args;
        try {
            JSONObject request = new JSONObject(data);
            if (!Objects.equals(guard, request.optString("guard"))) return;
            id = request.getInt("id");
            op = request.getString("op");
            args = request.getJSONObject("args");
        } catch (JSONException invalid) {
            return;
        }
        BrowserAutomation browser = Objects.equals("browser", op) ? activity.browser.automation() : null;
        Reply reply = createReply(session, id, proxy, browser);
        if (op.startsWith("fs.")) {
            io.execute(() -> {
                if (session == files) session.handle(op, args, reply);
            });
        } else if ("browser".equals(op)) {
            if (browser == null) reply.error("NotAllowedError", getString(R.string.assistant_connect_first));
            else browser.handle(args, reply);
        } else if (op.startsWith("preview.")) {
            capture.handle(op, args, reply);
        } else {
            handlePageMessage(op, args, reply);
        }
    }

    private Reply createReply(EditorFiles session, int id, JavaScriptReplyProxy proxy, BrowserAutomation browser) {
        return new Reply() {
            private void send(Object value, String error, String message) {
                try {
                    String result = new JSONObject().put("id", id).put("value", value)
                            .put("error", error).put("message", message).toString();
                    main.post(() -> {
                        // 重新连接仍在同一文档中，旧会话的异步结果不能交给新连接。
                        if (browser != null && browser != activity.browser.automation()) return;
                        if (session == files && address.matches(view.getUrl())) proxy.postMessage(result);
                    });
                } catch (JSONException invalid) {
                    throw new IllegalStateException(invalid);
                }
            }
            @Override public void success(Object value) { send(value, null, null); }
            @Override public void error(String name, String message) { send(null, name, message); }
        };
    }

    private void handlePageMessage(String op, JSONObject args, Reply reply) {
        switch (op) {
            case "browser.connect":
                if (!activity.editorVisible()) {
                    reply.error("NotAllowedError", getString(R.string.assistant_connect_in_editor));
                    return;
                }
                activity.browser.connect(io);
                break;
            case "browser.disconnect":
                activity.browser.disconnect();
                break;
            case "request":
                activity.requests.record(args);
                break;
            case "request.body":
                activity.requests.appendBody(args);
                break;
            case "exception":
                activity.requests.exception(args);
                break;
            case "pair":
                activity.local.pair(args.optString("url"), args.optString("status"));
                break;
            case "ai.busy":
                activity.tasks.busy(args.optBoolean("busy"));
                break;
            case "edges":
                activity.setEdgeColors(args.optInt("left") | 0xff000000, args.optInt("right") | 0xff000000);
                break;
            case "wake":
                keepScreenOn(args.optBoolean("enabled"));
                break;
            case "copy":
                copyText(args.optString("text"), reply);
                return;
            case "runtime.result":
                if (args.optInt("check") == runtimeCheck) finishRuntime(args.optJSONObject("result"));
                break;
            case "reload.done":
                // 先回复当前文档，再让重载回调销毁旧 WebView。
                reply.success(true);
                main.post(() -> finishClear(args.optBoolean("cleared")));
                return;
            default:
                reply.error("NotAllowedError", getString(R.string.editor_action_unavailable));
                return;
        }
        reply.success(true);
    }

    private void keepScreenOn(boolean enabled) {
        int flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        activity.getWindow().setFlags(enabled ? flag : 0, flag);
    }

    private void copyText(String text, Reply reply) {
        if (!activity.editorVisible()) {
            reply.error("NotAllowedError", getString(R.string.editor_action_unavailable));
        } else if (activity.copyText(text)) {
            reply.success(true);
        } else {
            reply.error("NotAllowedError", getString(R.string.clipboard_write_failed));
        }
    }

    void setBackgroundPreview(boolean enabled) {
        capture.setBackground(enabled);
    }

    void checkRuntime(Consumer<JSONObject> callback) {
        main.removeCallbacks(runtimeTimeout);
        onRuntime = callback;
        main.postDelayed(runtimeTimeout, 5000);
        // 重新检测后，旧页面或上一次检测的异步结果不再更新面板。
        view.evaluateJavascript("window.dispatchEvent(new CustomEvent('gtools-check-runtime', {detail:"
                + (++runtimeCheck) + "}))", null);
    }

    private void finishRuntime(JSONObject result) {
        Consumer<JSONObject> callback = onRuntime;
        if (callback == null) return;
        onRuntime = null;
        main.removeCallbacks(runtimeTimeout);
        callback.accept(result);
    }

    void clearOfflineCache(Consumer<Boolean> callback) {
        if (onCleared != null) return;
        onCleared = callback;
        main.postDelayed(clearTimeout, 5000);
        view.evaluateJavascript("window.dispatchEvent(new Event('gtools-clear-resources'))", null);
    }

    private void finishClear(boolean cleared) {
        Consumer<Boolean> callback = onCleared;
        if (callback == null) return;
        onCleared = null;
        main.removeCallbacks(clearTimeout);
        callback.accept(cleared);
    }

    void onResult(int request, int result, Intent data) {
        if (files != null) files.onResult(request, result, data);
    }

    void reset() {
        clear();
        files = new EditorFiles(activity, io, address.origin);
    }

    private void clear() {
        finishRuntime(null);
        EditorFiles old = files;
        files = null;
        if (old != null) io.execute(old::close);
        capture.stop();
        keepScreenOn(false);
    }

    @Override public void close() {
        onCleared = null;
        main.removeCallbacks(clearTimeout);
        clear();
        io.shutdown();
    }
}
