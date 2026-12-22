package cn.mxecy.gtools;

import android.webkit.CookieManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static cn.mxecy.gtools.AppLanguage.getString;

/** 脚本下载与 GM 请求共用传输和重定向逻辑，只有非匿名 GM 请求使用 WebView 会话。 */
final class ScriptRequest {
    private final UserScript script;
    private final String origin;
    private final JSONObject options;
    private final CookieManager cookies;
    private volatile HttpURLConnection connection;
    private volatile boolean canceled;

    ScriptRequest(UserScript script, String origin, JSONObject options) {
        this.script = script;
        this.origin = origin;
        this.options = options;
        cookies = script == null || options.optBoolean("anonymous") ? null : CookieManager.getInstance();
    }

    static String readText(InputStream stream) throws IOException {
        if (stream == null) throw new IOException(getString(R.string.script_download_failed));
        try (InputStream input = stream) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int size;
            while ((size = input.read(buffer)) != -1) output.write(buffer, 0, size);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private interface Response<T> {
        T read(HttpURLConnection http, int status, String headers) throws IOException;
    }

    static String download(String url) throws IOException {
        ScriptRequest request = new ScriptRequest(null, null, new JSONObject());
        return request.fetch(new URL(url), (http, status, headers) -> {
            if (status >= 400) throw new IOException("HTTP " + status + " " + http.getResponseMessage());
            return readText(http.getInputStream());
        });
    }

    void cancel() {
        canceled = true;
        HttpURLConnection active = connection;
        if (active != null) active.disconnect();
    }

    String execute() {
        Map<String, Object> result;
        try {
            result = fetch(new URL(options.optString("url")), ScriptRequest::response);
            result.put("event", "load");
        } catch (IOException | IllegalArgumentException error) {
            result = new HashMap<>();
            result.put("event", error instanceof SocketTimeoutException ? "timeout" : "error");
            result.put("status", 0);
            result.put("error", error.getMessage());
        }
        result.put("id", options.optInt("id"));
        result.put("readyState", 4);
        return new JSONObject(result).toString();
    }

    private static Map<String, Object> response(HttpURLConnection http, int status, String headers) throws IOException {
        InputStream input = status >= 400 ? http.getErrorStream() : http.getInputStream();
        Map<String, Object> result = new HashMap<>();
        result.put("status", status);
        result.put("statusText", http.getResponseMessage());
        result.put("finalUrl", http.getURL().toString());
        result.put("responseHeaders", headers);
        result.put("responseText", input == null ? "" : readText(input));
        return result;
    }

    private void send(HttpURLConnection http, String method, JSONObject headers) throws IOException {
        int timeout = options.optInt("timeout", 30000);
        http.setInstanceFollowRedirects(false);
        http.setUseCaches(false);
        http.setConnectTimeout(timeout);
        http.setReadTimeout(timeout);
        http.setRequestMethod(method);

        // 每一跳重新按目标域名、路径和协议取 Cookie，避免把上一跳的会话转发给新地址。
        if (cookies != null) {
            String cookie = cookies.getCookie(http.getURL().toString());
            if (cookie != null) http.setRequestProperty("Cookie", cookie);
        }
        if (headers != null) {
            for (Iterator<String> it = headers.keys(); it.hasNext();) {
                String key = it.next();
                if (cookies == null && ("Cookie".equalsIgnoreCase(key) || "Cookie2".equalsIgnoreCase(key))) continue;
                http.setRequestProperty(key, headers.optString(key));
            }
        }
        if (options.isNull("data") || Objects.equals(method, "GET") || Objects.equals(method, "HEAD")) return;
        http.setDoOutput(true);
        try (OutputStream body = http.getOutputStream()) {
            body.write(options.optString("data").getBytes(StandardCharsets.UTF_8));
        }
    }

    private String receiveHeaders(HttpURLConnection http) {
        StringBuilder fields = new StringBuilder();
        for (int index = 0; ; index++) {
            String value = http.getHeaderField(index);
            if (value == null) break;
            String name = http.getHeaderFieldKey(index);
            if (name == null) continue;
            // 工作线程上按响应顺序同步写入，下一跳可以立即使用。脚本不接收 Set-Cookie 原文。
            if ("Set-Cookie".equalsIgnoreCase(name)) {
                if (cookies != null) cookies.setCookie(http.getURL().toString(), value);
            } else if (!"Set-Cookie2".equalsIgnoreCase(name)) {
                fields.append(name).append(": ").append(value).append("\r\n");
            }
        }
        return fields.toString();
    }

    private <T> T fetch(URL target, Response<T> response) throws IOException {
        String method = options.optString("method", "GET").toUpperCase(Locale.ROOT);
        JSONObject headers = options.optJSONObject("headers");
        for (int redirects = 0; redirects <= 10; redirects++) {
            if (!BrowserTabs.allowedUrl(target.toString())) throw new IOException(getString(R.string.browser_complete_url_required));
            if (script != null && !script.canConnect(origin, target.getHost())) {
                throw new IOException("Missing @connect " + target.getHost());
            }
            HttpURLConnection http = (HttpURLConnection) target.openConnection();
            connection = http;
            try {
                checkCanceled();
                send(http, method, headers);
                int status = http.getResponseCode();
                checkCanceled();
                String fields = receiveHeaders(http);
                String location = http.getHeaderField("Location");
                if (location == null || !isRedirect(status)) return response.read(http, status, fields);

                URL next = new URL(target, location);
                if (!Objects.equals(target.getProtocol(), next.getProtocol())
                        || !Objects.equals(target.getAuthority(), next.getAuthority())) headers = null;
                if (status == 303 || ((status == 301 || status == 302) && Objects.equals(method, "POST"))) method = "GET";
                target = next;
            } finally {
                http.disconnect();
                connection = null;
            }
        }
        throw new IOException("Too many redirects");
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private void checkCanceled() throws IOException {
        if (canceled || Thread.currentThread().isInterrupted()) throw new IOException("Aborted");
    }
}
