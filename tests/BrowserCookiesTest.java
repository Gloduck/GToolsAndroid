package cn.mxecy.gtools;

import cn.mxecy.gtools.BrowserCookies.Cookie;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public final class BrowserCookiesTest {
    public static void main(String[] args) {
        String host = "shop.example.org";
        BrowserCookies page = new BrowserCookies(host, "/cart/item", true, Arrays.asList(
                "theme=dummy==; domain=shop.example.org; path=/; secure; httponly; samesite=strict",
                "theme=demo; Domain=.shop.example.org; Path=/cart; Expires=Sun, 01 Jan 2040 00:00:00 GMT; Secure; SameSite=None",
                "parent=demo; domain=.example.org; path=/",
                "foreign=demo; domain=other.example.org; path=/",
                "unrelated=demo; domain=shop.example.org; path=/car",
                "partition=demo; domain=shop.example.org; path=/; secure; partitioned",
                "no-name; domain=shop.example.org; path=/"));
        equal(2, page.entries.size());
        Cookie parent = BrowserCookies.parse("theme=dummy==; Domain=.example.org; Path=/; HttpOnly; Secure");
        equal(".example.org", parent.domain);
        equal(true, parent.httpOnly);
        equal(true, parent.secure);
        equal(null, page.find("theme", parent.domain, parent.path));
        equal("theme=; Max-Age=0; Path=/; Domain=.example.org; Secure; HttpOnly", BrowserCookies.header(parent, null));
        Cookie root = page.entries.get(0);
        equal(null, root.expires);
        equal("theme=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Strict", BrowserCookies.header(root, null));
        Cookie cart = page.entries.get(1);
        equal(2208988800L, cart.expires);
        equal("theme=; Max-Age=0; Path=/cart; Domain=.shop.example.org; Secure; SameSite=None", BrowserCookies.header(cart, null));

        Map<String, Object> request = new HashMap<>();
        request.put("name", "theme");
        reject(() -> page.target(request::get, false));
        request.put("path", "/cart");
        equal(cart, page.target(request::get, false));
        request.put("domain", host);
        equal(null, page.target(request::get, false));
        request.clear();
        request.put("name", "theme");
        reject(() -> page.target(request::get, true));
        request.put("value", "");
        equal("theme=; Path=/; Secure; HttpOnly; SameSite=Strict", BrowserCookies.header(page.target(request::get, true), ""));
        request.put("http_only", false);
        reject(() -> page.target(request::get, true));
        // 同名同路径的域 Cookie 和仅主机 Cookie 互不继承 HttpOnly。
        request.put("domain", "." + host);
        equal(false, page.target(request::get, true).httpOnly);
        request.remove("http_only");
        equal(false, page.target(request::get, true).httpOnly);
        request.remove("domain");
        request.put("name", "mode");
        equal("mode=dark; Path=/; Secure; SameSite=Lax", BrowserCookies.header(page.target(request::get, true), "dark"));
        request.put("domain", "." + host);
        request.put("path", "/cart");
        request.put("expires", 2208988800L);
        String saved = BrowserCookies.header(page.target(request::get, true), "dark");
        equal("mode=dark; Expires=Sun, 1 Jan 2040 00:00:00 GMT; Path=/cart; Domain=.shop.example.org; Secure; SameSite=Lax", saved);

        for (Object[] invalid : new Object[][]{
                {"domain", ".example.org"}, {"domain", "other.example.org"}, {"path", "/car"}, {"path", "/unrelated"},
                {"path", "/;Domain=.example.org"}, {"name", "bad=key"}, {"name", "bad\r\nkey"},
                {"value", "bad;domain=.example.org"}, {"value", "bad\nvalue"}, {"secure", "true"},
                {"same_site", "Strict;Partitioned"}, {"expires", 1}, {"expires", 2208988800.5}
        }) {
            String key = (String) invalid[0];
            Object previous = request.put(key, invalid[1]);
            reject(() -> page.target(request::get, true));
            request.put(key, previous);
        }
        request.put("secure", false);
        request.put("same_site", "None");
        reject(() -> page.target(request::get, true));

        BrowserCookies local = new BrowserCookies("localhost", "/", false, Collections.emptyList());
        request.clear();
        request.put("name", "pref");
        request.put("value", "");
        equal("pref=; Path=/; SameSite=Lax", BrowserCookies.header(local.target(request::get, true), ""));
        request.put("domain", ".localhost");
        equal("localhost", local.target(request::get, true).domain);
        request.put("secure", true);
        reject(() -> local.target(request::get, true));
        BrowserCookies localProtected = new BrowserCookies("127.0.0.1", "/", false,
                Collections.singletonList("pref=demo; domain=127.0.0.1; path=/; httponly"));
        request.put("domain", ".127.0.0.1");
        request.put("secure", false);
        request.put("http_only", false);
        reject(() -> localProtected.target(request::get, true));
    }

    private static void reject(Runnable action) {
        try {
            action.run();
            throw new AssertionError("应当拒绝无效的 Cookie 操作");
        } catch (IllegalArgumentException expected) {
            // 预期参数校验失败。
        }
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
    }
}
