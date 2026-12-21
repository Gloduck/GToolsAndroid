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
        boolean local = "http".equalsIgnoreCase(scheme);
        if (!secure && !local) throw new IllegalArgumentException();
        int colon = authority.lastIndexOf(':');
        String domain = colon < 0 ? authority : authority.substring(0, colon);
        String host = IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.endsWith(".") || host.length() > 253
                || (local && !"localhost".equals(host) && !"127.0.0.1".equals(host))) {
            throw new IllegalArgumentException();
        }
        int standardPort = secure ? 443 : 80;
        int port = standardPort;
        if (colon >= 0) {
            String number = authority.substring(colon + 1);
            if (!number.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
            port = Integer.parseInt(number);
            if (port < 1 || port > 65535) throw new IllegalArgumentException();
        }
        return (secure ? "https://" : "http://") + host + (port == standardPort ? "" : ":" + port);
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
