package cn.mxecy.gtools;

import android.net.Uri;
import android.webkit.CookieManager;

import androidx.webkit.CookieManagerCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import cn.mxecy.gtools.BrowserCookies.Cookie;
import cn.mxecy.gtools.ScriptBinding.Call;

import static cn.mxecy.gtools.AppLanguage.getString;

/** GM_cookie 与编辑器共用属性解析和写入校验。只有授权脚本自己的回调能接收值。 */
final class ScriptCookies {
    private interface Operation {
        void apply(ScriptCookies cookies) throws JSONException;
    }

    private static final Map<String, Operation> OPERATIONS = new HashMap<>();
    static {
        OPERATIONS.put("list", ScriptCookies::list);
        OPERATIONS.put("set", ScriptCookies::set);
        OPERATIONS.put("delete", ScriptCookies::delete);
    }

    private final CookieManager manager = CookieManager.getInstance();
    private final Call call;
    private final JSONObject details;
    private final Uri url;

    private ScriptCookies(Call call) throws JSONException {
        this.call = call;
        details = call.data.getJSONObject("details");
        url = Uri.parse(call.data.getString("url"));
    }

    static void handle(Call call) throws JSONException {
        Operation operation = OPERATIONS.get(call.data.getString("operation"));
        ScriptCookies cookies = new ScriptCookies(call);
        // WebView 只提供指定 URL 下的 Cookie。父域 Cookie 用实际来源或对应父域 URL 访问。
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            call.fail(getString(R.string.browser_cookie_update_webview));
            return;
        }
        if (operation == null || !BrowserTabs.allowedUrl(cookies.url.toString())
                || !within(call.origin.getHost(), cookies.url.getHost())) {
            call.fail(getString(R.string.browser_cookie_invalid_arguments));
            return;
        }
        operation.apply(cookies);
    }

    private static boolean within(String host, String domain) {
        return Objects.equals(host, domain) || host.endsWith("." + domain);
    }

    private static String hostname(String domain) {
        return domain.startsWith(".") ? domain.substring(1) : domain;
    }

    private boolean matches(Cookie cookie) {
        String domain = hostname(details.optString("domain")).toLowerCase(Locale.ROOT);
        return (domain.isEmpty() || within(hostname(cookie.domain), domain))
                && (!details.has("name") || Objects.equals(details.optString("name"), cookie.name))
                && (!details.has("path") || Objects.equals(details.optString("path"), cookie.path));
    }

    private void list() throws JSONException {
        JSONArray result = new JSONArray();
        for (String line : CookieManagerCompat.getCookieInfo(manager, url.toString())) {
            Cookie cookie = BrowserCookies.parse(line);
            if (cookie == null || !matches(cookie)) continue;
            JSONObject item = new JSONObject().put("name", cookie.name)
                    .put("value", line.substring(line.indexOf('=') + 1, line.indexOf(';')))
                    .put("domain", cookie.domain).put("path", cookie.path)
                    .put("hostOnly", !cookie.domain.startsWith(".")).put("secure", cookie.secure)
                    .put("httpOnly", cookie.httpOnly).put("session", cookie.expires == null)
                    .put("expirationDate", cookie.expires).put("sameSite", cookie.sameSite);
            result.put(item);
        }
        call.success(result);
    }

    private void set() throws JSONException {
        String host = url.getHost();
        String domain = hostname(details.optString("domain", host)).toLowerCase(Locale.ROOT);
        if (!within(host, domain)) throw new BrowserCookies.InvalidCookie(BrowserCookies.Reason.INVALID_DOMAIN);
        boolean hostOnly = details.optBoolean("hostOnly", !details.has("domain"));
        if (hostOnly && !Objects.equals(host, domain)) throw new BrowserCookies.InvalidCookie(BrowserCookies.Reason.INVALID_DOMAIN);
        String path = details.optString("path", "/");
        Map<String, Object> options = new HashMap<>();
        options.put("name", details.getString("name"));
        options.put("value", details.getString("value"));
        options.put("path", path);
        options.put("domain", hostOnly ? domain : "." + domain);
        options.put("secure", details.opt("secure"));
        options.put("http_only", details.opt("httpOnly"));
        if (details.has("expirationDate")) options.put("expires", details.getLong("expirationDate"));
        String sameSite = details.optString("sameSite").toLowerCase(Locale.ROOT);
        if ("strict".equals(sameSite)) options.put("same_site", "Strict");
        if ("none".equals(sameSite) || "no_restriction".equals(sameSite)) options.put("same_site", "None");
        BrowserCookies scope = new BrowserCookies(domain, path, Objects.equals(url.getScheme(), "https"), Collections.emptyList());
        Cookie target = scope.target(options::get, true);
        write(target, details.getString("value"));
    }

    private void delete() throws JSONException {
        String name = details.getString("name");
        String domain = details.optString("domain").toLowerCase(Locale.ROOT);
        Cookie selected = null;
        for (String line : CookieManagerCompat.getCookieInfo(manager, url.toString())) {
            Cookie cookie = BrowserCookies.parse(line);
            if (cookie == null || !Objects.equals(name, cookie.name) || !matches(cookie)) continue;
            if (domain.isEmpty() || Objects.equals(domain, cookie.domain)) {
                selected = cookie;
                break;
            }
            // 写入 Domain 时可以省略前导点，WebView 列举时会补上。
            if (Objects.equals("." + domain, cookie.domain)) selected = cookie;
        }
        if (selected == null) call.success(null);
        else write(selected, null);
    }

    private void write(Cookie cookie, String value) {
        String address = url.toString();
        manager.setCookie(address, BrowserCookies.header(cookie, value), saved -> {
            // 删除通过写入过期 Cookie 完成，按域名、路径和名称核对实际结果。
            if (value == null) {
                BrowserCookies remaining = new BrowserCookies(hostname(cookie.domain), cookie.path,
                        Objects.equals(url.getScheme(), "https"), CookieManagerCompat.getCookieInfo(manager, address));
                saved = remaining.find(cookie.name, cookie.domain, cookie.path) == null;
            }
            if (saved) call.success(null);
            else call.fail(getString(R.string.browser_cookie_not_saved));
        });
    }
}
