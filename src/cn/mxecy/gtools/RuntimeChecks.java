package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.util.Objects;

/** 运行时检测只在用户打开面板或启动时缺少必要组件时显示。 */
final class RuntimeChecks {
    private static final int ACCENT = Color.rgb(104, 222, 199);
    private static final int MUTED = Color.rgb(184, 192, 202);
    private static final int WARNING = Color.rgb(255, 185, 118);
    private static final String DOWNLOAD_PACKAGE = "com.google.android.webview";
    private static final Uri DOWNLOAD = Uri.parse(
            "https://androidapks.com/android-system-webview/com-google-android-webview/");

    private final MainActivity activity;
    private final PackageInfo provider;
    private final boolean scripts;
    private final boolean messages;

    RuntimeChecks(MainActivity activity) {
        this.activity = activity;
        provider = WebView.getCurrentWebViewPackage();
        scripts = provider != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
        messages = provider != null && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER);
    }

    boolean canStart() {
        return scripts && messages;
    }

    void show(EditorBridge bridge) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = column();
        int padding = activity.dp(22);
        content.setPadding(padding, activity.dp(8), padding, activity.dp(8));
        scroll.addView(content);
        content.addView(label("Android " + Build.VERSION.RELEASE + "  ·  API " + Build.VERSION.SDK_INT
                + "  ·  " + Build.SUPPORTED_ABIS[0], 13, MUTED));

        LinearLayout web = group(content, "WebView", true);
        if (provider == null) {
            web.addView(label("未找到可用的 WebView，请在系统设置中启用组件。", 14, WARNING));
        } else {
            web.addView(label(provider.versionName + "\n" + provider.packageName, 14, MUTED));
            support(web, "文档启动脚本", scripts);
            support(web, "原生消息通道", messages);
            if (!canStart()) web.addView(label("缺少启动所需的接口，请更新 WebView 后重新打开应用。", 14, WARNING));
        }
        LinearLayout capabilities = column();
        web.addView(capabilities);
        Button download = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        download.setText("下载 WebView · AndroidAPKsFree ↗");
        download.setTextColor(ACCENT);
        download.setAllCaps(false);
        download.setOnClickListener(v -> activity.openLink(DOWNLOAD));
        web.addView(download);
        if (provider == null || !Objects.equals(DOWNLOAD_PACKAGE, provider.packageName)) {
            web.addView(label("下载页提供 " + DOWNLOAD_PACKAGE + "，无法直接覆盖其他组件。", 13, WARNING));
        } else {
            web.addView(label("请先保存编辑内容，再按系统版本和架构选择安装包。", 13, MUTED));
        }

        LinearLayout editor = bridge == null ? null : group(content, "应用适配", false);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("运行时检测")
                .setView(scroll).setCancelable(canStart())
                .setNegativeButton("关闭", (d, w) -> { if (!canStart()) activity.finish(); })
                .setPositiveButton("重新检测", null).show();
        Button retry = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (bridge == null) {
            retry.setOnClickListener(v -> {
                dialog.dismiss();
                activity.recreate();
            });
            return;
        }
        Runnable refresh = () -> {
            retry.setEnabled(false);
            capabilities.removeAllViews();
            editor.removeAllViews();
            capabilities.addView(label("正在检测当前页面…", 14, MUTED));
            bridge.checkRuntime(result -> {
                if (!dialog.isShowing()) return;
                retry.setEnabled(true);
                capabilities.removeAllViews();
                if (result == null) {
                    capabilities.addView(label("未取得页面结果，请在加载完成后重新检测。", 14, WARNING));
                    editor.addView(label("未取得页面结果", 14, MUTED));
                    return;
                }
                showWebFeatures(capabilities, result.optJSONObject("web"));
                showEditorFeatures(editor, result.optJSONObject("editor"));
            });
        };
        retry.setOnClickListener(v -> refresh.run());
        refresh.run();
    }

    private void showWebFeatures(LinearLayout parent, JSONObject web) {
        row(parent, "当前页面", web.optBoolean("secure") ? "安全上下文" : "非安全上下文",
                web.optBoolean("secure") ? ACCENT : WARNING);
        switch (web.optString("opfs")) {
            case "available":
                row(parent, "浏览器文件夹 OPFS", "可打开", ACCENT);
                break;
            case "missing":
                row(parent, "浏览器文件夹 OPFS", "不支持", WARNING);
                parent.addView(label("当前内核缺少 getDirectory 接口，请更新 WebView。", 13, WARNING));
                break;
            case "insecure":
                row(parent, "浏览器文件夹 OPFS", "需要安全上下文", WARNING);
                break;
            default:
                row(parent, "浏览器文件夹 OPFS", "打开失败", WARNING);
                parent.addView(label(web.optString("error"), 13, WARNING));
        }
        support(parent, "持久存储申请", web.optBoolean("persist"));
        row(parent, "站点存储", !web.has("persisted") ? "无法查询"
                : web.optBoolean("persisted") ? "已持久化" : "未持久化", MUTED);
        support(parent, "本地数据库 IndexedDB", web.optBoolean("indexedDB"));
        support(parent, "脚本线程 Worker", web.optBoolean("worker"));
        support(parent, "流式响应", web.optBoolean("stream"));
        support(parent, "WebSocket", web.optBoolean("socket"));
        support(parent, "跨窗口通信", web.optBoolean("broadcast"));
        support(parent, "Web Crypto 摘要", web.optBoolean("digest"));
        support(parent, "Service Worker", web.optBoolean("serviceWorker"));
    }

    private void showEditorFeatures(LinearLayout parent, JSONObject editor) {
        support(parent, "选择本地目录", editor.optBoolean("folder"));
        support(parent, "文件另存为", editor.optBoolean("save"));
        support(parent, "预览截图共享", editor.optBoolean("preview"));
        support(parent, "写入剪贴板", editor.optBoolean("clipboard"));
        support(parent, "屏幕常亮", editor.optBoolean("wake"));
    }

    private LinearLayout group(LinearLayout parent, String name, boolean expanded) {
        TextView title = label(name, 17, ACCENT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setMinHeight(activity.dp(48));
        title.setFocusable(true);
        parent.addView(title);
        LinearLayout body = column();
        parent.addView(body);
        toggle(title, body, expanded);
        title.setOnClickListener(v -> toggle(title, body, body.getVisibility() != View.VISIBLE));
        return body;
    }

    private void toggle(TextView title, LinearLayout body, boolean expanded) {
        body.setVisibility(expanded ? View.VISIBLE : View.GONE);
        title.setCompoundDrawablesWithIntrinsicBounds(0, 0,
                expanded ? android.R.drawable.arrow_up_float : android.R.drawable.arrow_down_float, 0);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void support(LinearLayout parent, String name, boolean supported) {
        row(parent, name, supported ? "支持" : "不支持", supported ? ACCENT : WARNING);
    }

    private void row(LinearLayout parent, String name, String value, int color) {
        LinearLayout line = new LinearLayout(activity);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(label(name, 14, Color.WHITE), new LinearLayout.LayoutParams(0, -2, 1));
        line.addView(label(value, 14, color));
        parent.addView(line);
    }

    private TextView label(String text, int size, int color) {
        TextView label = new TextView(activity);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setPadding(0, activity.dp(4), 0, activity.dp(4));
        return label;
    }
}
