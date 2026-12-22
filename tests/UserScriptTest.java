package cn.mxecy.gtools;

import java.util.Arrays;
import java.util.Objects;

public final class UserScriptTest {
    public static void main(String[] args) {
        String url = "https://example.org/scripts/main.user.js";
        String start = "// ==UserScript==\r\n// @name 页面增强\r\n// @namespace demo\r\n";
        String end = "// ==/UserScript==\r\n// @grant GM_setValue\r\n";
        UserScript script = UserScript.parse(start
                + "// @match https://example.org/*\n// @match https://*.example.org/blog/*\n"
                + "// @require ../lib.js\n// @require util.js\n// @grant GM_addStyle\n"
                + "// @run-at document-start\n// @noframes\n// @updateURL main.meta.js\n// @downloadURL latest.user.js\n" + end, url);
        equal("页面增强", script.name);
        equal(Arrays.asList("https://example.org/*", "https://*.example.org/blog/*"), script.matches);
        equal(Arrays.asList("https://example.org/lib.js", "https://example.org/scripts/util.js"), script.requires);
        equal(Arrays.asList("GM_addStyle"), script.grants);
        UserScript granted = UserScript.parse(start + "// @grant GM.cookie\n// @grant GM_cookie\n"
                + "// @grant GM_cookie\n// @grant GM_info\n// @grant unsafeWindow\n// @grant GM_bad-name\n" + end, url);
        equal("GM, GM_info, GM_cookie, unsafeWindow", granted.parameters());
        equal("document-start", script.runAt);
        equal(true, script.noFrames);
        equal("https://example.org/scripts/main.meta.js", script.updateUrl);
        equal("https://example.org/scripts/latest.user.js", script.downloadUrl);
        UserScript pinned = UserScript.parse(start + "// @updateURL main.meta.js\n// @downloadURL none\n" + end, url);
        equal("", pinned.downloadUrl);
        equal("", pinned.updateUrl);

        UserScript next = UserScript.parse(start + "// @version 2.0\n" + end, url);
        equal(script.id(), next.id());
        equal(url, next.updateUrl);
        equal(url, next.downloadUrl);
        equal("document-idle", next.runAt);
        UserScript local = UserScript.parse(start + "// @updateURL none\n// @connect api.example.org\n" + end, url);
        equal("", local.updateUrl);
        equal(true, local.canConnect("blog.test", "blog.test"));
        equal(true, local.canConnect("blog.test", "v2.api.example.org"));
        equal(false, local.canConnect("blog.test", "notapi.example.org"));

        for (String invalid : new String[]{"alert(1)", start, "// ==UserScript==\n" + end}) {
            try {
                UserScript.parse(invalid, url);
                throw new AssertionError("Accepted invalid header: " + invalid);
            } catch (IllegalArgumentException expected) {
                // 缺少元数据、结束标记或名称时不能安装。
            }
        }
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
