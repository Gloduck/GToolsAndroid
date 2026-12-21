package cn.mxecy.gtools;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 只管理当前网页主机的普通 Cookie。父域和分区 Cookie 不参与查询、覆盖或清除。 */
final class BrowserCookies {
    private static final Pattern NAME = Pattern.compile("[!#$%&'*+.^_\\x60|~0-9A-Za-z-]+");
    // RFC 6265 cookie-octet，禁止值中的分隔符被解释成附加属性。
    private static final Pattern VALUE = Pattern.compile("[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*");
    private static final DateTimeFormatter DATE = DateTimeFormatter.RFC_1123_DATE_TIME;

    static final class Cookie {
        final String name;
        final String domain;
        final String path;
        final boolean secure;
        final boolean httpOnly;
        final String sameSite;
        final Long expires;

        Cookie(String name, String domain, String path, boolean secure, boolean httpOnly, String sameSite, Long expires) {
            this.name = name;
            this.domain = domain;
            this.path = path;
            this.secure = secure;
            this.httpOnly = httpOnly;
            this.sameSite = sameSite;
            this.expires = expires;
        }
    }

    static String header(Cookie cookie, String value) {
        StringBuilder text = new StringBuilder(cookie.name).append('=');
        if (value == null) text.append("; Max-Age=0");
        else {
            text.append(value);
            if (cookie.expires != null) {
                Instant expires = Instant.ofEpochSecond(cookie.expires);
                text.append("; Expires=").append(DATE.format(expires.atZone(ZoneOffset.UTC)));
            }
        }
        text.append("; Path=").append(cookie.path);
        if (cookie.domain.startsWith(".")) text.append("; Domain=").append(cookie.domain);
        if (cookie.secure) text.append("; Secure");
        if (cookie.httpOnly) text.append("; HttpOnly");
        if (cookie.sameSite != null) text.append("; SameSite=").append(cookie.sameSite);
        return text.toString();
    }

    final List<Cookie> entries = new ArrayList<>();
    private final String host;
    private final String pagePath;
    private final boolean https;

    BrowserCookies(String host, String pagePath, boolean https, List<String> headers) {
        this.host = host;
        this.pagePath = pagePath.isEmpty() ? "/" : pagePath;
        this.https = https;
        for (String header : headers) read(header);
    }

    private boolean matchesPath(String path) {
        return path.startsWith("/") && pagePath.startsWith(path)
                && (pagePath.length() == path.length() || path.endsWith("/") || pagePath.charAt(path.length()) == '/');
    }

    // WebView 返回 Set-Cookie 格式，只提取名称和属性，值不进入结果对象。
    private void read(String header) {
        int separator = header.indexOf(';');
        int equals = header.indexOf('=');
        if (equals <= 0 || equals >= separator) return;
        String name = header.substring(0, equals);
        if (!NAME.matcher(name).matches()) return;
        String domain = null, path = null, sameSite = null;
        boolean secure = false, httpOnly = false;
        Long expires = null;
        for (String item : header.substring(separator + 1).split(";")) {
            int split = item.indexOf('=');
            String key = (split < 0 ? item : item.substring(0, split)).trim().toLowerCase(Locale.ROOT);
            String value = item.substring(split + 1).trim();
            switch (key) {
                case "partitioned": return;
                case "domain": domain = value; break;
                case "path": path = value; break;
                case "secure": secure = true; break;
                case "httponly": httpOnly = true; break;
                case "expires": expires = ZonedDateTime.parse(value, DATE).toEpochSecond(); break;
                case "samesite":
                    if ("strict".equalsIgnoreCase(value)) sameSite = "Strict";
                    if ("lax".equalsIgnoreCase(value)) sameSite = "Lax";
                    if ("none".equalsIgnoreCase(value)) sameSite = "None";
                    break;
            }
        }
        if ((Objects.equals(host, domain) || Objects.equals("." + host, domain)) && path != null && matchesPath(path)) {
            entries.add(new Cookie(name, domain, path, secure, httpOnly, sameSite, expires));
        }
    }

    Cookie find(String name, String domain, String path) {
        Cookie result = null;
        for (Cookie entry : entries) {
            if (!Objects.equals(name, entry.name) || domain != null && !Objects.equals(domain, entry.domain)
                    || path != null && !Objects.equals(path, entry.path)) continue;
            if (result != null) throw new IllegalArgumentException("存在同名 Cookie，请指定 domain 和 path");
            result = entry;
        }
        return result;
    }

    private static boolean flag(Object value, boolean fallback) {
        if (value == null) return fallback;
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("Cookie 标志须为布尔值");
        return (Boolean) value;
    }

    Cookie target(Function<String, Object> args, boolean set) {
        Object value = args.apply("value");
        if (set && (!(value instanceof String) || !VALUE.matcher((String) value).matches())) {
            throw new IllegalArgumentException("Cookie 值格式无效");
        }
        String name = (String) args.apply("name");
        if (name == null || !NAME.matcher(name).matches()) throw new IllegalArgumentException("Cookie 名称无效");
        String domain = (String) args.apply("domain");
        String path = (String) args.apply("path");
        if (domain != null) {
            domain = domain.toLowerCase(Locale.ROOT);
            if (!Objects.equals(host, domain) && !Objects.equals("." + host, domain)) {
                throw new IllegalArgumentException("Cookie 域名必须是当前网页主机");
            }
        }
        // Chromium 会忽略超过 1024 字节的 Path 并使用默认路径。
        if (path != null && (path.length() > 1024 || !matchesPath(path) || !path.matches("[\\x21-\\x3A\\x3C-\\x7E]+"))) {
            throw new IllegalArgumentException("Cookie 路径必须匹配当前网页");
        }
        if (!set) return find(name, domain, path);
        // Chromium 会将 IP 地址和 localhost 的 Domain 规范化为仅主机。
        if (domain == null || !host.contains(".") || host.matches("[0-9.]+")) domain = host;
        if (path == null) path = "/";
        Cookie old = find(name, domain, path);
        boolean secure = flag(args.apply("secure"), https || old != null && old.secure);
        boolean protectedCookie = old != null && old.httpOnly;
        boolean httpOnly = flag(args.apply("http_only"), protectedCookie);
        if (protectedCookie && !httpOnly) throw new IllegalArgumentException("不能取消 HttpOnly");
        if (secure && !https) throw new IllegalArgumentException("Secure 需要 HTTPS 网页");
        String sameSite = (String) args.apply("same_site");
        if (sameSite == null) sameSite = old != null && old.sameSite != null ? old.sameSite : "Lax";
        if (!Objects.equals("Strict", sameSite) && !Objects.equals("Lax", sameSite) && !Objects.equals("None", sameSite)) {
            throw new IllegalArgumentException("SameSite 须为 Strict、Lax 或 None");
        }
        if (Objects.equals("None", sameSite) && !secure) throw new IllegalArgumentException("SameSite=None 需要 Secure");
        Number time = (Number) args.apply("expires");
        Long expires = old == null ? null : old.expires;
        if (time != null) {
            expires = time.longValue();
            if (expires != time.doubleValue() || expires <= Instant.now().getEpochSecond() || expires > 253402300799L) {
                throw new IllegalArgumentException("expires 须为未来的 Unix 秒数");
            }
        }
        return new Cookie(name, domain, path, secure, httpOnly, sameSite, expires);
    }
}
