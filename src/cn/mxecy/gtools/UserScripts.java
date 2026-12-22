package cn.mxecy.gtools;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static cn.mxecy.gtools.AppLanguage.getString;

/** 管理浏览器私有脚本。安装时保存依赖，网页加载时不再请求依赖服务器。 */
final class UserScripts {
    static final class Command {
        final String name, title;
        final Runnable run;

        Command(String name, String title, Runnable run) {
            this.name = name;
            this.title = title;
            this.run = run;
        }
    }

    private final MainActivity context;
    private final BrowserTabs browser;
    private final ScriptFiles files;
    private final SharedPreferences state;
    private final Map<String, ScriptBinding> installed = new LinkedHashMap<>();
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private String runtime;

    UserScripts(MainActivity context, BrowserTabs browser) {
        this.context = context;
        this.browser = browser;
        files = new ScriptFiles(context.getFilesDir());
        state = context.getSharedPreferences("browser-script-state", Context.MODE_PRIVATE);
        List<Path> directories;
        try {
            directories = files.installed();
        } catch (IOException error) {
            Log.e("UserScripts", "Cannot list scripts", error);
            return;
        }
        for (Path directory : directories) {
            try {
                JSONObject metadata = new JSONObject(ScriptFiles.metadata(directory));
                UserScript script = UserScript.parse(ScriptFiles.source(directory), metadata.getString("url"));
                boolean enabled = state.getBoolean("enabled:" + Uri.encode(script.id()), true);
                installed.put(script.id(), bind(script.withEnabled(enabled), ScriptFiles.dependencies(directory)));
            } catch (JSONException | IllegalArgumentException | IOException error) {
                Log.e("UserScripts", "Cannot load " + directory.getFileName(), error);
            }
        }
    }

    private ScriptBinding bind(UserScript script, String dependencies) throws IOException {
        if (runtime == null) runtime = ScriptRequest.readText(context.getAssets().open("userscripts.js"));
        return new ScriptBinding(script, dependencies, runtime, state, worker, main, context::copyText);
    }

    void attach(BrowserTabs.Tab tab) {
        for (ScriptBinding binding : installed.values()) binding.attach(tab);
    }

    void detach(BrowserTabs.Tab tab) {
        for (ScriptBinding binding : installed.values()) binding.detach(tab);
    }

    void navigating(BrowserTabs.Tab tab) {
        for (ScriptBinding binding : installed.values()) binding.navigating(tab);
    }

    void close() {
        worker.shutdownNow();
    }

    List<UserScript> list() {
        List<UserScript> scripts = new ArrayList<>();
        for (ScriptBinding binding : installed.values()) scripts.add(binding.script);
        return scripts;
    }

    UserScript find(String id) {
        ScriptBinding binding = installed.get(id);
        return binding == null ? null : binding.script;
    }

    List<Command> commands(BrowserTabs.Tab tab) {
        List<Command> commands = new ArrayList<>();
        for (ScriptBinding binding : installed.values()) binding.commands(tab, commands);
        return commands;
    }

    private <T> void async(Callable<T> work, Consumer<T> success, Consumer<Exception> failure) {
        worker.execute(() -> {
            try {
                T value = work.call();
                main.post(() -> {
                    if (!worker.isShutdown()) success.accept(value);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (!worker.isShutdown()) failure.accept(error);
                });
            }
        });
    }

    void read(Uri uri, Consumer<String> success, Consumer<Exception> failure) {
        async(() -> Objects.equals(ContentResolver.SCHEME_CONTENT, uri.getScheme())
                ? ScriptRequest.readText(context.getContentResolver().openInputStream(uri))
                : ScriptRequest.download(uri.toString()), success, failure);
    }

    void checkUpdate(UserScript script, Consumer<UserScript> success, Consumer<Exception> failure) {
        async(() -> {
            String header = ScriptRequest.download(script.updateUrl);
            UserScript metadata = UserScript.parse(header, script.updateUrl);
            if (!metadata.version.isEmpty() && Objects.equals(script.version, metadata.version)) return null;
            // @updateURL 可能只返回元数据，安装时必须使用完整的脚本。
            String url = script.downloadUrl;
            String source = Objects.equals(url, script.updateUrl) ? header : ScriptRequest.download(url);
            return Objects.equals(source, script.source) ? null : UserScript.parse(source, url);
        }, success, failure);
    }

    void save(UserScript script, UserScript previous, Runnable success, Consumer<Exception> failure) {
        StringBuilder dependencies = new StringBuilder();
        async(() -> {
            for (String url : script.requires) dependencies.append(ScriptRequest.download(url)).append("\n;\n");
            String metadata = new JSONObject().put("url", script.url).toString();
            return files.prepare(script.source, dependencies.toString(), metadata);
        }, staged -> {
            // 下载期间可能完成了另一笔安装，只有用户选中的脚本可以被替换。
            UserScript current = previous == null ? null : find(previous.id());
            UserScript existing = find(script.id());
            if (existing != null && existing != current) {
                ScriptFiles.discard(staged);
                failure.accept(new IllegalArgumentException(getString(R.string.script_duplicate)));
                return;
            }
            UserScript next = script.withEnabled(current == null || current.enabled);
            ScriptBinding binding;
            try {
                binding = bind(next, dependencies.toString());
                files.install(staged, next.id(), previous == null ? null : previous.id());
            } catch (IOException error) {
                ScriptFiles.discard(staged);
                failure.accept(error);
                return;
            }
            SharedPreferences.Editor settings = state.edit();
            String key = Uri.encode(next.id());
            if (previous != null) {
                unregister(previous);
                String old = Uri.encode(previous.id());
                if (!Objects.equals(old, key)) {
                    settings.remove("enabled:" + old).remove(old).putString(key, state.getString(old, "{}"));
                }
            }
            settings.putBoolean("enabled:" + key, next.enabled).apply();
            installed.put(next.id(), binding);
            for (BrowserTabs.Tab tab : browser.list()) binding.attach(tab);
            success.run();
        }, failure);
    }

    void enable(UserScript script, boolean enabled) {
        ScriptBinding binding = installed.get(script.id());
        if (binding == null || binding.script.enabled == enabled) return;
        binding.script = binding.script.withEnabled(enabled);
        state.edit().putBoolean("enabled:" + Uri.encode(script.id()), enabled).apply();
        for (BrowserTabs.Tab tab : browser.list()) {
            if (enabled) binding.attach(tab);
            else binding.detach(tab);
        }
    }

    private void unregister(UserScript script) {
        ScriptBinding binding = installed.remove(script.id());
        if (binding != null) for (BrowserTabs.Tab tab : browser.list()) binding.detach(tab);
    }

    void remove(UserScript script) throws IOException {
        files.remove(script.id());
        unregister(script);
        String key = Uri.encode(script.id());
        state.edit().remove("enabled:" + key).remove(key).apply();
    }
}
