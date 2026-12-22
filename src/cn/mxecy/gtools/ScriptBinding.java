package cn.mxecy.gtools;

import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.util.Log;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;

import cn.mxecy.gtools.BrowserTabs.Tab;
import cn.mxecy.gtools.UserScripts.Command;

/** 每个脚本独立注册。语法错误只影响自身，菜单和请求随文档销毁。 */
final class ScriptBinding {
    private interface Action {
        void run(Call call) throws JSONException;
    }

    static final class Call {
        final JSONObject data;
        final Uri origin;
        private final Page page;
        private final boolean mainFrame;
        private final JavaScriptReplyProxy proxy;

        Call(JSONObject data, Uri origin, Page page, boolean mainFrame, JavaScriptReplyProxy proxy) {
            this.data = data;
            this.origin = origin;
            this.page = page;
            this.mainFrame = mainFrame;
            this.proxy = proxy;
        }

        void success(Object value) { reply("value", value); }
        void fail(String message) { reply("error", message); }

        private void reply(String key, Object value) {
            Map<String, Object> response = new HashMap<>();
            response.put("id", data.optInt("id"));
            response.put(key, value);
            proxy.postMessage(new JSONObject(response).toString());
        }
    }

    private final Map<String, String> bindings = new HashMap<>();
    private final Map<String, Action> actions = new HashMap<>();

    private static final class Page {
        ScriptHandler handler;
        final Set<JavaScriptReplyProxy> subscribers = new HashSet<>();
        final List<Command> commands = new ArrayList<>();
        final Map<JavaScriptReplyProxy, Map<Integer, ScriptRequest>> requests = new HashMap<>();

        void clear() {
            subscribers.clear();
            commands.clear();
            for (Map<Integer, ScriptRequest> frame : requests.values()) {
                for (ScriptRequest request : frame.values()) request.cancel();
            }
            requests.clear();
        }
    }

    UserScript script;
    private final SharedPreferences state;
    private final ExecutorService worker;
    private final Handler main;
    private final String port = "GToolsScript" + UUID.randomUUID().toString().replace("-", "");
    private final String guard = UUID.randomUUID().toString();
    private final String prefix, suffix, valueKey;
    private long revision;
    private final Map<Tab, Page> pages = new HashMap<>();
    private final List<Runnable> notifications = new ArrayList<>();

    ScriptBinding(UserScript script, String dependencies, String runtime, SharedPreferences state,
                  ExecutorService worker, Handler main, Predicate<String> copy) {
        this.script = script;
        this.state = state;
        this.worker = worker;
        this.main = main;
        valueKey = Uri.encode(script.id());
        // 授权名称只在这里声明。脚本收到的接口和原生允许的操作来自同一次注册。
        actions.put("menu", this::menu);
        expose("get", "GM_getValue", "GM.getValue");
        expose("list", "GM_listValues", "GM.listValues");
        if (bindings.containsValue("get") || bindings.containsValue("list")) {
            actions.put("subscribe", this::subscribe);
            actions.put("unsubscribe", call -> call.page.subscribers.remove(call.proxy));
        }
        register("set", this::changeValue, "GM_setValue", "GM.setValue");
        register("delete", this::changeValue, "GM_deleteValue", "GM.deleteValue");
        if (register("request", this::request, "GM_xmlhttpRequest", "GM.xmlHttpRequest")) {
            actions.put("abort", this::abort);
        }
        register("cookie", ScriptCookies::handle, "GM_cookie", "GM.cookie");
        register("clipboard", call -> {
            if (copy.test(call.data.getString("text"))) call.success(null);
            else call.fail(AppLanguage.getString(R.string.browser_copy_failed));
        }, "GM_setClipboard", "GM.setClipboard");

        Map<String, Object> meta = new HashMap<>();
        meta.put("name", script.name);
        meta.put("namespace", script.namespace);
        meta.put("version", script.version);
        meta.put("description", script.description);
        meta.put("matches", script.matches);
        meta.put("includes", script.includes);
        meta.put("excludes", script.excludes);
        meta.put("grants", script.grants);
        meta.put("bindings", bindings);
        meta.put("noFrames", script.noFrames);
        meta.put("runAt", script.runAt);
        meta.put("guard", guard);
        // 只在启动闭包中保留端口和调用凭证，用户代码只接收本脚本声明的 API。
        prefix = "((bridge, script, run) => { delete window." + port + ";\n"
                + "script.run = run;\n(" + runtime + ")(script, bridge);\n})(window." + port
                + ", Object.assign(" + new JSONObject(meta) + ", {revision:";
        suffix = ")}), function(api) { const {" + script.parameters() + "} = api;\n(function() {\n" + dependencies
                + script.source + "\n}).call(window);\n});\n//# sourceURL=gtools-user-script/" + Uri.encode(script.name) + ".js";
    }

    private void expose(String operation, String... grants) {
        for (String grant : grants) {
            if (script.grants.contains(grant)) bindings.put(grant, operation);
        }
    }

    private boolean register(String operation, Action handler, String... grants) {
        expose(operation, grants);
        if (!bindings.containsValue(operation)) return false;
        actions.put(operation, handler);
        return true;
    }

    void attach(Tab tab) {
        if (!script.enabled) return;
        Page page = new Page();
        pages.put(tab, page);
        WebViewCompat.addWebMessageListener(tab.view, port, Collections.singleton("*"),
                (view, incoming, origin, mainFrame, proxy) -> {
                    if (pages.get(tab) != page || incoming.getType() != WebMessageCompat.TYPE_STRING) return;
                    String data = incoming.getData();
                    if (data == null || !data.startsWith(guard + "\n")) return;
                    try {
                        JSONObject message = new JSONObject(data.substring(guard.length() + 1));
                        Action action = actions.get(message.getString("op"));
                        if (action == null) return;
                        Call call = new Call(message, origin, page, mainFrame, proxy);
                        try {
                            action.run(call);
                        } catch (JSONException | RuntimeException error) {
                            call.fail(error.getMessage());
                        }
                    } catch (JSONException error) {
                        Log.e("UserScripts", script.name, error);
                    }
                });
        inject(tab, page, source());
    }

    private String source() {
        String values = actions.containsKey("subscribe") ? state.getString(valueKey, "{}") : "null";
        return prefix + revision + ", values: JSON.parse(" + JSONObject.quote(values) + suffix;
    }

    private void inject(Tab tab, Page page, String source) {
        if (page.handler != null) page.handler.remove();
        page.handler = WebViewCompat.addDocumentStartJavaScript(tab.view, source, Collections.singleton("*"));
    }

    void detach(Tab tab) {
        Page page = pages.remove(tab);
        if (page == null) return;
        page.clear();
        page.handler.remove();
        WebViewCompat.removeWebMessageListener(tab.view, port);
    }

    void navigating(Tab tab) {
        Page page = pages.get(tab);
        if (page != null) page.clear();
    }

    void commands(Tab tab, List<Command> result) {
        Page page = pages.get(tab);
        if (page != null) result.addAll(page.commands);
    }

    private void menu(Call call) throws JSONException {
        if (!call.mainFrame) return;
        JSONArray items = call.data.getJSONArray("items");
        List<Command> commands = call.page.commands;
        commands.clear();
        if (items.length() == 0) commands.add(new Command(script.name, "", null));
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String action = new JSONObject().put("command", item.getInt("id")).toString();
            commands.add(new Command(script.name, item.getString("title"), () -> call.proxy.postMessage(action)));
        }
    }

    private void subscribe(Call call) throws JSONException {
        call.page.subscribers.add(call.proxy);
        // 文档创建与订阅之间可能有其他标签写入，此时补齐最新快照。
        if (call.data.getLong("revision") != revision) {
            JSONObject snapshot = new JSONObject(state.getString(valueKey, "{}"));
            call.proxy.postMessage(new JSONObject().put("snapshot", snapshot).toString());
        }
    }

    private void changeValue(Call call) throws JSONException {
        JSONObject values = new JSONObject(state.getString(valueKey, "{}"));
        String name = call.data.getString("key");
        JSONObject change = new JSONObject().put("key", name);
        if ("set".equals(call.data.getString("op"))) {
            Object value = call.data.get("value");
            values.put(name, value);
            change.put("value", value);
        } else {
            values.remove(name);
        }
        state.edit().putString(valueKey, values.toString()).apply();
        if (!actions.containsKey("subscribe")) {
            call.success(null);
            return;
        }
        revision++;
        String message = new JSONObject().put("change", change).toString();
        if (notifications.isEmpty()) main.post(this::publish);
        notifications.add(() -> notifyChange(call, message));
    }

    // 连续写入共用一份启动快照。先更新后续导航，再按原顺序确认写入和通知其他页面。
    private void publish() {
        String source = source();
        pages.forEach((tab, page) -> inject(tab, page, source));
        for (Runnable notify : notifications) notify.run();
        notifications.clear();
    }

    private void notifyChange(Call call, String message) {
        call.success(null);
        for (Page page : pages.values()) {
            for (JavaScriptReplyProxy subscriber : page.subscribers) {
                if (!subscriber.equals(call.proxy)) subscriber.postMessage(message);
            }
        }
    }

    private void abort(Call call) throws JSONException {
        Map<Integer, ScriptRequest> frame = call.page.requests.get(call.proxy);
        if (frame == null) return;
        ScriptRequest request = frame.remove(call.data.getInt("id"));
        if (request != null) request.cancel();
    }

    private void request(Call call) throws JSONException {
        int id = call.data.getInt("id");
        Page page = call.page;
        JavaScriptReplyProxy proxy = call.proxy;
        Map<Integer, ScriptRequest> frame = page.requests.computeIfAbsent(proxy, ignored -> new HashMap<>());
        ScriptRequest request = new ScriptRequest(script, call.origin.getHost(), call.data);
        frame.put(id, request);
        worker.execute(() -> {
            String result = request.execute();
            main.post(() -> {
                if (page.requests.get(proxy) == frame && frame.remove(id) == request) proxy.postMessage(result);
            });
        });
    }
}
