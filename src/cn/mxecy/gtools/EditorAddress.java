package cn.mxecy.gtools;

import java.net.IDN;
import java.net.URI;
import java.util.Locale;
import java.util.Objects;

/** 入口、原生桥和预览窗口使用同一套来源及路径判断。 */
final class EditorAddress {
    final String url;
    final String origin;
    final String path;

    private EditorAddress(String origin, String path, String suffix) {
        this.origin = origin;
        this.path = path;
        this.url = origin + path + suffix;
    }

    static EditorAddress parse(String input) {
        if (input == null) throw new IllegalArgumentException();
        String value = input.trim();
        if (value.isEmpty() || value.indexOf('\\') >= 0) throw new IllegalArgumentException();
        URI uri = URI.create(value);
        String origin = parseOrigin(uri);
        URI ascii = URI.create(uri.toASCIIString());
        String path = parsePath(ascii);
        String query = ascii.getRawQuery() == null ? "" : "?" + ascii.getRawQuery();
        String fragment = ascii.getRawFragment() == null ? "" : "#" + ascii.getRawFragment();
        return new EditorAddress(origin, path, query + fragment);
    }

    private static String parseOrigin(URI uri) {
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty() || authority.indexOf('@') >= 0
                || authority.indexOf('%') >= 0 || authority.endsWith(":")) throw new IllegalArgumentException();

        String scheme = uri.getScheme();
        boolean secure = "https".equalsIgnoreCase(scheme);
        if (!secure && !"http".equalsIgnoreCase(scheme)) throw new IllegalArgumentException();
        // 端口与 IPv6 方括号交给 URI 解析，国际化域名先转为 ASCII。
        if (uri.getHost() == null) {
            String domain = authority.split(":", 2)[0];
            String ascii = IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES);
            uri = URI.create(scheme + "://" + ascii + authority.substring(domain.length()));
        }
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null || host.endsWith(".") || host.length() > 253 || port == 0 || port > 65535) {
            throw new IllegalArgumentException();
        }
        int standardPort = secure ? 443 : 80;
        String origin = (secure ? "https://" : "http://") + host.toLowerCase(Locale.ROOT);
        return port < 0 || port == standardPort ? origin : origin + ":" + port;
    }

    private static String parsePath(URI ascii) {
        String path = ascii.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        for (String segment : path.split("/")) {
            // WebView 会在加载前折叠编码过的点段，不能让它改变授权范围。
            String normalized = segment.replace("%2e", ".").replace("%2E", ".");
            if (".".equals(normalized) || "..".equals(normalized)) throw new IllegalArgumentException();
        }
        return path;
    }

    // 普通编辑器和 PWA 共用部署目录下的执行器资源。
    String executorBase() {
        String entry = path.replaceFirst("/codeEditor(?:/pwa)?/?$", "/");
        return origin + entry.substring(0, entry.lastIndexOf('/') + 1) + "local-executor/";
    }

    boolean sameOrigin(String source) {
        if (Objects.equals(origin, source)) return true;
        try {
            return Objects.equals(origin, parse(source).origin);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    boolean matches(String address) {
        if (Objects.equals(url, address)) return true;
        try {
            EditorAddress other = parse(address);
            return Objects.equals(origin, other.origin) && Objects.equals(path, other.path);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }
}
