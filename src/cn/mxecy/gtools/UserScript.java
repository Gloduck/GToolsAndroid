package cn.mxecy.gtools;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 安装、编辑和更新共用同一份脚本头。 */
final class UserScript {
    private static final Pattern HEADER = Pattern.compile("(?m)^\\h*//\\h*==UserScript==\\h*$([\\s\\S]*?)^\\h*//\\h*==/UserScript==\\h*$");
    private static final Pattern ENTRY = Pattern.compile("(?m)^\\h*//\\h*@(\\S+)\\h*(.*)$");

    final String source, url, name, namespace, version, description, runAt, updateUrl, downloadUrl;
    final List<String> matches, includes, excludes, grants, requires, connects;
    final boolean noFrames, enabled;

    static UserScript parse(String source, String url) {
        return new UserScript(source, url, true);
    }

    UserScript(String source, String url, boolean enabled) {
        this.source = source;
        this.url = url;
        this.enabled = enabled;
        Matcher header = HEADER.matcher(source.startsWith("\ufeff") ? source.substring(1) : source);
        if (!header.find()) throw new IllegalArgumentException("Missing UserScript header");
        Map<String, List<String>> fields = new HashMap<>();
        Matcher entry = ENTRY.matcher(header.group(1));
        while (entry.find()) {
            String key = entry.group(1).toLowerCase(Locale.ROOT);
            fields.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry.group(2).trim());
        }
        name = first(fields, "name", "");
        if (name.isEmpty()) throw new IllegalArgumentException("Missing @name");
        namespace = first(fields, "namespace", "");
        version = first(fields, "version", "");
        description = first(fields, "description", "");
        runAt = first(fields, "run-at", "document-idle");
        noFrames = fields.containsKey("noframes");
        matches = fields.getOrDefault("match", Collections.emptyList());
        includes = fields.getOrDefault("include", Collections.emptyList());
        excludes = fields.getOrDefault("exclude", Collections.emptyList());
        grants = fields.getOrDefault("grant", Collections.emptyList());
        connects = fields.getOrDefault("connect", Collections.emptyList());
        requires = new ArrayList<>();
        for (String link : fields.getOrDefault("require", Collections.<String>emptyList())) {
            requires.add(resolve(link));
        }
        downloadUrl = resolve(first(fields, "downloadurl", url));
        updateUrl = downloadUrl.isEmpty() ? "" : resolve(first(fields, "updateurl", downloadUrl));
    }

    private static String first(Map<String, List<String>> fields, String key, String fallback) {
        return fields.containsKey(key) ? fields.get(key).get(0) : fallback;
    }

    private String resolve(String link) {
        if (link.isEmpty() || "none".equalsIgnoreCase(link)) return "";
        try {
            return new URL(url.isEmpty() ? null : new URL(url), link).toString();
        } catch (MalformedURLException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 只有声明的合法变量名才能进入参数列表。GM.* 共用 GM 对象。
    String parameters() {
        List<String> names = new ArrayList<>();
        names.add("GM");
        names.add("GM_info");
        for (String grant : grants) {
            if (grant.matches("GM_[A-Za-z0-9_]+|unsafeWindow") && !names.contains(grant)) names.add(grant);
        }
        return String.join(", ", names);
    }

    UserScript withEnabled(boolean value) {
        return enabled == value ? this : new UserScript(source, url, value);
    }

    String id() {
        return namespace + "\n" + name;
    }

    // @connect 的域名包含其子域，重定向后的主机也按同一规则检查。
    boolean canConnect(String origin, String host) {
        if (host.equalsIgnoreCase(origin)) return true;
        for (String rule : connects) {
            if (Objects.equals(rule, "*")) return true;
            if (Objects.equals(rule, "self")) continue;
            String domain = rule.startsWith("*.") ? rule.substring(2) : rule;
            if (host.equalsIgnoreCase(domain)
                    || host.toLowerCase(Locale.ROOT).endsWith("." + domain.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }
}
