package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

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
            web.addView(label(getString(R.string.runtime_webview_missing), 14, WARNING));
        } else {
            web.addView(label(provider.versionName + "\n" + provider.packageName, 14, MUTED));
            support(web, getString(R.string.runtime_start_script), scripts);
            support(web, getString(R.string.runtime_native_messaging), messages);
            if (!canStart()) {
                web.addView(label(getString(R.string.runtime_webview_update), 14, WARNING));
            }
        }
        LinearLayout capabilities = column();
        web.addView(capabilities);
        Button download = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        download.setText(getString(R.string.runtime_download_webview));
        download.setTextColor(ACCENT);
        download.setAllCaps(false);
        download.setOnClickListener(v -> activity.openLink(DOWNLOAD));
        web.addView(download);
        if (provider == null || !Objects.equals(DOWNLOAD_PACKAGE, provider.packageName)) {
            web.addView(label(getString(R.string.runtime_webview_package, DOWNLOAD_PACKAGE), 13, WARNING));
        } else {
            web.addView(label(getString(R.string.runtime_download_hint), 13, MUTED));
        }

        LinearLayout editor = bridge == null ? null : group(content, getString(R.string.runtime_app_features), false);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.runtime_checks))
                .setView(scroll).setCancelable(canStart())
                .setNegativeButton(getString(R.string.action_close), (d, w) -> { if (!canStart()) activity.finish(); })
                .setPositiveButton(getString(R.string.runtime_recheck), null).show();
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
            capabilities.addView(label(getString(R.string.runtime_checking), 14, MUTED));
            bridge.checkRuntime(result -> {
                if (!dialog.isShowing()) return;
                retry.setEnabled(true);
                capabilities.removeAllViews();
                if (result == null) {
                    capabilities.addView(label(getString(R.string.runtime_no_result_retry), 14, WARNING));
                    editor.addView(label(getString(R.string.runtime_no_result), 14, MUTED));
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
        boolean secure = web.optBoolean("secure");
        row(parent, getString(R.string.runtime_current_page),
                getString(secure ? R.string.runtime_secure : R.string.runtime_insecure), secure ? ACCENT : WARNING);
        String opfs = getString(R.string.runtime_opfs);
        switch (web.optString("opfs")) {
            case "available":
                row(parent, opfs, getString(R.string.runtime_opfs_available), ACCENT);
                break;
            case "missing":
                row(parent, opfs, getString(R.string.runtime_unsupported), WARNING);
                parent.addView(label(getString(R.string.runtime_opfs_update), 13, WARNING));
                break;
            case "insecure":
                row(parent, opfs, getString(R.string.runtime_opfs_insecure), WARNING);
                break;
            default:
                row(parent, opfs, getString(R.string.runtime_opfs_failed), WARNING);
                parent.addView(label(web.optString("error"), 13, WARNING));
        }
        support(parent, getString(R.string.runtime_persist_request), web.optBoolean("persist"));
        int storage = !web.has("persisted") ? R.string.runtime_unknown
                : web.optBoolean("persisted") ? R.string.runtime_persisted : R.string.runtime_not_persisted;
        row(parent, getString(R.string.runtime_site_storage), getString(storage), MUTED);
        support(parent, getString(R.string.runtime_indexed_db), web.optBoolean("indexedDB"));
        support(parent, getString(R.string.runtime_worker), web.optBoolean("worker"));
        support(parent, getString(R.string.runtime_stream), web.optBoolean("stream"));
        support(parent, "WebSocket", web.optBoolean("socket"));
        support(parent, getString(R.string.runtime_broadcast), web.optBoolean("broadcast"));
        support(parent, getString(R.string.runtime_digest), web.optBoolean("digest"));
        support(parent, "Service Worker", web.optBoolean("serviceWorker"));
    }

    private void showEditorFeatures(LinearLayout parent, JSONObject editor) {
        support(parent, getString(R.string.runtime_choose_folder), editor.optBoolean("folder"));
        support(parent, getString(R.string.runtime_save_as), editor.optBoolean("save"));
        support(parent, getString(R.string.runtime_share_preview), editor.optBoolean("preview"));
        support(parent, getString(R.string.runtime_clipboard), editor.optBoolean("clipboard"));
        support(parent, getString(R.string.runtime_keep_awake), editor.optBoolean("wake"));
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
        row(parent, name, getString(supported ? R.string.runtime_supported : R.string.runtime_unsupported),
                supported ? ACCENT : WARNING);
    }

    private void row(LinearLayout parent, String name, String value, int color) {
        LinearLayout line = new LinearLayout(activity);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(label(name, 14, Color.WHITE), new LinearLayout.LayoutParams(0, -2, 1));
        TextView status = label(value, 14, color);
        status.setPadding(activity.dp(8), status.getPaddingTop(), 0, status.getPaddingBottom());
        line.addView(status);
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
