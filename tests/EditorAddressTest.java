package cn.mxecy.gtools;

public final class EditorAddressTest {
    public static void main(String[] args) {
        EditorAddress editor = EditorAddress.parse("  HTTPS://Editor.Example:8443/App/index.html?q=a%20b#code  ");
        equal("https://editor.example:8443/App/index.html?q=a%20b#code", editor.url);
        equal("https://editor.example:8443", editor.origin);
        equal("/App/index.html", editor.path);
        equal("https://editor.example:8443/App/local-executor/", editor.executorBase());
        for (String entry : new String[] {"codeEditor", "codeEditor/", "codeEditor/pwa", "codeEditor/pwa/", "#/codeEditor"}) {
            equal("https://editor.example/sub/local-executor/",
                    EditorAddress.parse("https://editor.example/sub/" + entry).executorBase());
        }
        equal("https://editor.example/local-executor/", EditorAddress.parse("https://editor.example/codeEditor").executorBase());

        // 路由和查询参数允许变化，域名、端口与页面路径必须保持一致。
        checkMatch(editor, true, "https://EDITOR.EXAMPLE:8443/App/index.html");
        checkMatch(editor, true, "https://editor.example:8443/App/index.html?mode=edit#/file");
        checkMatch(editor, false, "https://editor.example/App/index.html");
        checkMatch(editor, false, "https://editor.example:8444/App/index.html");
        checkMatch(editor, false, "https://editor.example:8443/app/index.html");
        checkMatch(editor, false, "https://editor.example:8443/App/index.html/other");
        checkMatch(editor, false, "https://editor.example.evil.test:8443/App/index.html");
        checkMatch(editor, false, "https://editor.example:8443@evil.test/App/index.html");
        checkMatch(editor, false, "https://evil.test@editor.example:8443/App/index.html");
        checkMatch(editor, false, "https://editor.example:8443/other/../App/index.html");

        EditorAddress standard = EditorAddress.parse("https://EXAMPLE.org:443/");
        equal("https://example.org/", standard.url);
        equal("https://example.org", standard.origin);
        checkMatch(standard, true, "https://example.org/?x=1");
        checkMatch(standard, true, "https://example.org:443/#home");

        EditorAddress local = EditorAddress.parse("HTTP://LOCALHOST:80/editor");
        equal("http://localhost/editor", local.url);
        equal("http://localhost", local.origin);
        checkMatch(local, false, "https://localhost/editor");
        checkMatch(local, false, "http://127.0.0.1/editor");
        equal("http://127.0.0.1:8080/editor", EditorAddress.parse("http://127.0.0.1:8080/editor").url);

        EditorAddress remote = EditorAddress.parse("HTTP://Example.org:80/editor");
        equal("http://example.org/editor", remote.url);
        checkMatch(remote, true, "http://example.org/editor?lang=en");
        checkMatch(remote, false, "https://example.org/editor");
        checkMatch(remote, false, "http://example.org:8080/editor");
        checkMatch(local, false, "http://localhost.example.org/editor");
        EditorAddress lan = EditorAddress.parse("http://192.168.1.10:8080/sub/codeEditor");
        equal("http://192.168.1.10:8080", lan.origin);
        equal("http://192.168.1.10:8080/sub/local-executor/", lan.executorBase());

        equal("http://[::1]/editor", EditorAddress.parse("http://[::1]/editor").url);
        EditorAddress ipv6 = EditorAddress.parse("http://[2001:db8::1]:8080/editor");
        equal("http://[2001:db8::1]:8080", ipv6.origin);
        checkMatch(ipv6, false, "http://[2001:db8::1]:8081/editor");
        equal("http://xn--fsqu00a.org:8080/editor", EditorAddress.parse("http://例子.org:8080/editor").url);

        for (String invalid : new String[] {
                "", "   ", "example.org/editor", "//example.org/editor", "https:///editor",
                "file:///editor", "javascript:alert(1)", "ftp://localhost/editor",
                "https://user:password@example.org/", "https://user@example.org/",
                "https://example.org/a/../editor", "https://example.org/%2e%2e/editor",
                "https://example.org/dir\\editor", "https://example.org\\@evil.test/",
                "https://example.org:0/", "https://example.org:65536/", "https://example.org:-1/",
                "https://example.org:abc/", "https://*.example.org/"
        }) {
            expectInvalid(invalid);
        }
    }

    private static void equal(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static void checkMatch(EditorAddress editor, boolean expected, String address) {
        if (editor.matches(address) != expected) {
            throw new AssertionError("Expected matches(" + address + ") to be " + expected + " for " + editor.url);
        }
    }

    private static void expectInvalid(String input) {
        try {
            EditorAddress.parse(input);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid address: " + input);
    }
}
