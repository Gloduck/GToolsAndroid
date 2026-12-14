package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.text.Layout;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.ConsoleMessage.MessageLevel;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 仅在主线程保存当前编辑器的最近请求和控制台日志，不落盘，不保留桥接消息本身。 */
final class RequestLog {
    static final String SCRIPT_URL = "gtools://editor/startup.js";
    private static final int LIMIT = 100;
    // 请求条数无法限制大文件占用。按可用堆大小控制正文总量，内存不足时先释放旧正文。
    private static final long BODY_CHAR_LIMIT = Runtime.getRuntime().maxMemory() / 16;
    private long bodyChars;
    private final ArrayDeque<Issue> issues = new ArrayDeque<>();
    private long nextIssueId;
    private long revision;
    // 按首次发起顺序淘汰最早的请求，后续响应更新不能改变顺序。
    private final LinkedHashMap<Integer, Entry> entries = new LinkedHashMap<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);

    private abstract static class Line {
        final long id;
        final String time;

        Line(long id, String time) {
            this.id = id;
            this.time = time;
        }

        boolean pending() { return false; }
        abstract boolean failed();
        abstract String heading();
        abstract String text();
        abstract String detail();

        String fullText() {
            return heading() + "\n" + detail() + "\n\n" + text();
        }
    }

    private static final class Entry extends Line {
        final String kind;
        final String method;
        final String url;
        int status;
        boolean sse;
        String phase;
        String statusText = "";
        String requestHeaders;
        String responseHeaders;
        String responseUrl;
        String error;
        StringBuilder requestBody = new StringBuilder();
        StringBuilder responseBody = new StringBuilder();
        boolean released;
        long headers = -1;
        long elapsed;
        long updated;

        Entry(int id, String time, String kind, String method, String url) {
            super(id, time);
            this.kind = kind;
            this.method = method;
            this.url = url;
        }

        @Override boolean pending() {
            return "start".equals(phase) || "headers".equals(phase);
        }

        @Override boolean failed() {
            return status >= 400 || "error".equals(phase) || "timeout".equals(phase) || "abort".equals(phase);
        }

        private String statusLine() {
            return status + (statusText.isEmpty() ? "" : " " + statusText);
        }

        private boolean redirected() {
            return !TextUtils.isEmpty(responseUrl) && !Objects.equals(url, responseUrl);
        }

        @Override String heading() {
            String code = status > 0 ? "   " + statusLine() : "";
            String state = pending() ? "pending" : "done".equals(phase) ? "" : phase;
            return method + code + (state.isEmpty() ? "" : "   " + state);
        }

        @Override String text() { return url; }

        @Override String fullText() {
            StringBuilder text = new StringBuilder(super.fullText());
            if (redirected()) {
                text.append("\n\n响应地址\n").append(responseUrl);
            }
            if (!TextUtils.isEmpty(error)) text.append("\n\n").append(error);
            if (!TextUtils.isEmpty(requestHeaders)) text.append("\n\n请求头\n").append(requestHeaders);
            if (!TextUtils.isEmpty(responseHeaders)) text.append("\n\n响应头\n").append(responseHeaders);
            return text.toString();
        }

        String messageText(boolean response) {
            StringBuilder text = new StringBuilder();
            if (response) {
                text.append(status > 0 ? statusLine() : phase);
                if (redirected()) text.append('\n').append(responseUrl);
            } else {
                text.append(method).append(' ').append(url);
            }
            String fields = response ? responseHeaders : requestHeaders;
            if (!TextUtils.isEmpty(fields)) text.append('\n').append(fields);
            if (response && !TextUtils.isEmpty(error)) text.append("\n\n").append(error);
            // 剪贴板只包含实际保留的内容，正文释放提示仅在详情中显示。
            CharSequence body = response ? responseBody : requestBody;
            if (body.length() > 0) text.append("\n\n").append(body);
            return text.toString();
        }

        int bodyLength() {
            return requestBody.length() + responseBody.length();
        }

        @Override String detail() {
            String label = "resource".equals(kind) ? "资源" : "xhr".equals(kind) ? "XHR" : "fetch";
            if (sse) label += " · SSE";
            if ("resource".equals(kind)) return time + "   " + label;
            long duration = elapsed + (pending() ? SystemClock.elapsedRealtime() - updated : 0);
            String timing = headers < 0 ? "" : "响应头 " + headers + " ms   ";
            return time + "   " + label + "   " + timing + (pending() ? "已用 " : "耗时 ") + duration + " ms";
        }
    }

    void record(JSONObject args) {
        int id = args.optInt("id");
        String phase = args.optString("phase");
        String kind = args.optString("kind");
        Entry entry = entries.get(id);
        if ("start".equals(phase) || ("resource".equals(kind) && "error".equals(phase))) {
            entry = new Entry(id, clock.format(new Date()), kind, args.optString("method"), args.optString("url"));
            entry.requestHeaders = args.optString("requestHeaders");
            Entry old = entries.put(id, entry);
            if (entries.size() > LIMIT) old = entries.remove(entries.keySet().iterator().next());
            if (old != null) bodyChars -= old.bodyLength();
        } else if (entry == null || !entry.pending()) {
            // 清空或淘汰之后，长连接的迟到事件不得把旧请求加回来。
            return;
        }
        revision++;
        entry.phase = phase;
        entry.sse = args.optBoolean("sse");
        entry.status = args.optInt("status");
        entry.updated = SystemClock.elapsedRealtime();
        entry.elapsed = args.optLong("elapsed");
        entry.error = args.optString("error");
        if ("headers".equals(phase)) {
            entry.headers = entry.elapsed;
            entry.statusText = args.optString("statusText");
            entry.responseUrl = args.optString("responseUrl");
            entry.responseHeaders = args.optString("responseHeaders");
        }
    }

    void appendBody(JSONObject args) {
        // JSON 和 Blob 的副本可能晚于完成事件到达，已清空的条目不再创建。
        Entry entry = entries.get(args.optInt("id"));
        if (entry == null || entry.released) return;
        String text = args.optString("text");
        if (bodyChars + text.length() > BODY_CHAR_LIMIT) {
            for (Entry old : entries.values()) {
                if (old.bodyLength() == 0) continue;
                bodyChars -= old.bodyLength();
                old.requestBody = new StringBuilder();
                old.responseBody = new StringBuilder();
                old.released = true;
                if (bodyChars + text.length() <= BODY_CHAR_LIMIT) break;
            }
            if (entry.released) return;
        }
        StringBuilder body = "requestBody".equals(args.optString("field")) ? entry.requestBody : entry.responseBody;
        body.append(text);
        bodyChars += text.length();
    }

    private static final class Issue extends Line {
        final MessageLevel level;
        final String category;
        String message;
        String location;
        String stack;
        final boolean consoleCall;
        final long received = SystemClock.elapsedRealtime();
        boolean paired;

        Issue(long id, String time, MessageLevel level, String category, String message, String location, String stack,
              boolean consoleCall) {
            super(id, time);
            this.level = level;
            this.category = category;
            this.message = message;
            this.location = location;
            this.stack = stack;
            this.consoleCall = consoleCall;
        }

        @Override boolean failed() { return level == MessageLevel.ERROR; }
        boolean fromPage() { return stack != null; }
        @Override String heading() { return category + "   " + time; }
        @Override String text() {
            int lineBreak = message.indexOf('\n');
            return lineBreak < 0 ? message : message.substring(0, lineBreak);
        }
        @Override String detail() { return location; }
        @Override String fullText() {
            return heading() + "\n" + location + "\n\n" + message + (TextUtils.isEmpty(stack) ? "" : "\n\n" + stack);
        }
    }

    void console(ConsoleMessage message) {
        String category;
        switch (message.messageLevel()) {
            case ERROR: category = "错误"; break;
            case WARNING: category = "警告"; break;
            case DEBUG: category = "调试"; break;
            case TIP: category = "提示"; break;
            default: category = "日志";
        }
        issue(message.messageLevel(), category, message.message(), message.sourceId(), message.lineNumber(), 0, null,
                message.messageLevel() == MessageLevel.ERROR && SCRIPT_URL.equals(message.sourceId()));
    }

    void exception(JSONObject args) {
        boolean consoleCall = args.optBoolean("console");
        String category = consoleCall ? "错误" : args.optBoolean("rejected") ? "未处理的 Promise 拒绝" : "未捕获的异常";
        issue(MessageLevel.ERROR, category,
                args.optString("message"), args.optString("source"), args.optInt("line"), args.optInt("column"),
                args.optString("stack"), consoleCall);
    }

    private void issue(MessageLevel level, String category, String message, String source, int line, int column,
                       String stack, boolean consoleCall) {
        String location = TextUtils.isEmpty(source) ? "网页脚本" : source;
        if (line > 0) location += "  第 " + line + " 行";
        if (column > 0) location += "，第 " + column + " 列";
        revision++;
        Issue current = new Issue(--nextIssueId, clock.format(new Date()), level, category, message, location, stack, consoleCall);
        // console.error 的原文和调用栈分两路到达，同一来源按调用顺序配对，允许连续打印相同消息。
        if (consoleCall) {
            for (Issue other : issues) {
                if (!other.consoleCall || other.paired || other.fromPage() == current.fromPage()) continue;
                if (current.received - other.received > 2000) continue;
                if (current.fromPage()) {
                    other.location = location;
                    other.stack = stack;
                } else {
                    other.message = message;
                }
                other.paired = true;
                return;
            }
        }
        // WebView 和页面会分别上报同一次异常。仅在两路之间一对一合并，保留页面的堆栈。
        if (!consoleCall && current.failed() && (current.fromPage() || message.startsWith("Uncaught "))) {
            for (Iterator<Issue> it = issues.descendingIterator(); it.hasNext();) {
                Issue other = it.next();
                if (current.received - other.received > 2000) break;
                if (other.consoleCall || other.paired || !other.failed() || other.fromPage() == current.fromPage()) continue;
                Issue page = current.fromPage() ? current : other;
                Issue nativeLog = current.fromPage() ? other : current;
                if (!nativeLog.message.startsWith("Uncaught ")) continue;
                if (!Objects.equals(nativeLog.message, page.message)
                        && !Objects.equals(nativeLog.message, "Uncaught (in promise) " + page.message)) continue;
                if (Objects.equals(page.location, "网页脚本")) page.location = nativeLog.location;
                else if (!page.location.startsWith(nativeLog.location)) continue;
                page.paired = true;
                if (page == other) return;
                it.remove();
                break;
            }
        }
        if (issues.size() == LIMIT) issues.removeFirst();
        issues.addLast(current);
    }

    void clear() {
        revision++;
        clearRequests();
        issues.clear();
    }

    private void clearRequests() {
        entries.clear();
        bodyChars = 0;
    }

    private static RadioButton addTab(RadioGroup group, String label) {
        RadioButton tab = new RadioButton(group.getContext());
        tab.setText(label);
        group.addView(tab, new RadioGroup.LayoutParams(0, -2, 1));
        return tab;
    }

    private static void showDetail(MainActivity activity, Line item, int padding) {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        RadioGroup tabs = new RadioGroup(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(padding, 0, padding, 0);
        RadioButton overview = addTab(tabs, "概览");
        RadioButton request = addTab(tabs, "请求体");
        addTab(tabs, "响应体");
        overview.setChecked(true);
        Entry entry = item instanceof Entry ? (Entry) item : null;
        boolean network = entry != null && !Objects.equals("resource", entry.kind);
        if (network) panel.addView(tabs);

        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setPadding(padding, padding, padding, padding);
        list.setFastScrollEnabled(true);
        DetailRows rows = new DetailRows();
        list.setAdapter(rows);
        // 请求和响应长短差异很大，切换时保持标签栏位置不变。
        int height = Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.52f);
        panel.addView(list, new LinearLayout.LayoutParams(-1, height, 1));
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(entry == null ? "控制台详情" : "请求详情")
                .setView(panel).setPositiveButton("关闭", null);
        if (network) builder.setNeutralButton("复制请求", null).setNegativeButton("复制响应", null);
        AlertDialog dialog = builder.show();
        if (!network) {
            rows.update(item.fullText());
            return;
        }

        // 复制整条请求或响应，不受当前标签和滚动位置影响。
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> copyMessage(activity, entry, false));
        View copyResponse = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        copyResponse.setOnClickListener(view -> copyMessage(activity, entry, true));
        Runnable refresh = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing()) return;
                if (overview.isChecked()) rows.update(entry.fullText());
                else if (entry.released) rows.update("正文已从内存中释放");
                else rows.update(request.isChecked() ? entry.requestBody : entry.responseBody);
                copyResponse.setEnabled(!Objects.equals("start", entry.phase));
                // 完成后概览不再变化，但 JSON 或 Blob 正文仍可能稍后到达。
                if (entry.pending() || !overview.isChecked()) list.postDelayed(this, 1000);
            }
        };
        tabs.setOnCheckedChangeListener((group, id) -> {
            list.removeCallbacks(refresh);
            refresh.run();
            list.setSelection(0);
        });
        dialog.setOnDismissListener(ignored -> list.removeCallbacks(refresh));
        refresh.run();
    }

    private static void copyMessage(MainActivity activity, Entry entry, boolean response) {
        if (!activity.copyText(entry.messageText(response))) {
            Toast.makeText(activity, "无法写入剪贴板", Toast.LENGTH_SHORT).show();
        } else if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(activity, response ? "已复制响应" : "已复制请求", Toast.LENGTH_SHORT).show();
        }
    }

    // 长正文只排版当前可见的文本块，在标签内连续滚动。
    private static final class DetailRows extends BaseAdapter {
        private static final int BLOCK_SIZE = 2048;
        private CharSequence content = "";
        private int length;

        void update(CharSequence value) {
            // 流式正文会在原 StringBuilder 上追加，列表项数只在通知刷新时更新。
            if (length == value.length() && Objects.equals(content, value)) return;
            content = value;
            length = value.length();
            notifyDataSetChanged();
        }

        private int boundary(int offset) {
            if (offset >= length) return length;
            if (offset > 0 && Character.isSurrogatePair(content.charAt(offset - 1), content.charAt(offset))) return offset - 1;
            return offset;
        }

        @Override public int getCount() { return (length + BLOCK_SIZE - 1) / BLOCK_SIZE; }
        @Override public long getItemId(int position) { return position; }

        @Override public CharSequence getItem(int position) {
            return content.subSequence(boundary(position * BLOCK_SIZE), boundary((position + 1) * BLOCK_SIZE));
        }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            TextView text = (TextView) recycled;
            if (text == null) {
                text = new TextView(parent.getContext());
                text.setTextIsSelectable(true);
                text.setTypeface(Typeface.MONOSPACE);
                text.setTextSize(14);
                text.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
                text.setIncludeFontPadding(false);
            }
            CharSequence part = getItem(position);
            if (!TextUtils.equals(text.getText(), part)) text.setText(part);
            return text;
        }
    }

    void show(MainActivity activity) {
        int padding = activity.dp(16);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(padding, 0, padding, 0);
        RadioGroup tabs = new RadioGroup(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton network = addTab(tabs, "网络请求");
        RadioButton console = addTab(tabs, "控制台");
        network.setChecked(true);
        panel.addView(tabs);
        LinearLayout filters = new LinearLayout(activity);
        filters.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox failures = new CheckBox(activity);
        failures.setText("仅看失败");
        TextView total = new TextView(activity);
        filters.addView(total, new LinearLayout.LayoutParams(0, -2, 1));
        filters.addView(failures);
        panel.addView(filters);
        TextView note = new TextView(activity);
        note.setText("每页在内存中保留最近 " + LIMIT + " 条，点按查看全文。");
        note.setTextSize(12);
        panel.addView(note);
        ListView list = new ListView(activity);
        TextView empty = new TextView(activity);
        empty.setGravity(Gravity.CENTER);
        int height = Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.48f);
        FrameLayout content = new FrameLayout(activity);
        content.addView(list);
        content.addView(empty);
        panel.addView(content, new LinearLayout.LayoutParams(-1, height, 1));
        list.setEmptyView(empty);
        Rows rows = new Rows(padding);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, position, id) -> showDetail(activity, rows.getItem(position), padding));
        Runnable refresh = () -> {
            boolean debugging = console.isChecked();
            boolean failedOnly = failures.isChecked();
            int errors = rows.update(debugging ? issues : entries.values(), failedOnly);
            int count = debugging ? issues.size() : entries.size();
            total.setText("共 " + count + " 条，" + (debugging ? "错误 " : "失败 ") + errors + " 条");
            empty.setText(debugging ? (failedOnly ? "暂无错误" : "暂无控制台记录")
                    : (failedOnly ? "暂无失败请求" : "暂无请求"));
        };
        failures.setOnCheckedChangeListener((button, checked) -> refresh.run());
        tabs.setOnCheckedChangeListener((group, id) -> {
            failures.setText(console.isChecked() ? "仅看错误" : "仅看失败");
            if (failures.isChecked()) failures.setChecked(false);
            else refresh.run();
            list.setSelection(0);
        });
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("调试工具").setView(panel)
                .setNeutralButton("清空本页", null).setNegativeButton("刷新", null)
                .setPositiveButton("关闭", null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            if (console.isChecked()) issues.clear(); else clearRequests();
            refresh.run();
        });
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view -> refresh.run());
        // 有新记录或正在显示请求耗时时才刷新列表，空闲时不重复排版。
        Runnable tick = new Runnable() {
            private long lastRevision = -1;
            @Override public void run() {
                if (!dialog.isShowing()) return;
                if (lastRevision != revision || rows.hasPending) {
                    lastRevision = revision;
                    refresh.run();
                }
                panel.postDelayed(this, 1000);
            }
        };
        dialog.setOnDismissListener(ignored -> panel.removeCallbacks(tick));
        tick.run();
    }

    private static final class Rows extends BaseAdapter {
        private final List<Line> items = new ArrayList<>();
        private boolean hasPending;
        private final int padding;

        Rows(int padding) { this.padding = padding; }

        int update(Iterable<? extends Line> records, boolean failedOnly) {
            items.clear();
            hasPending = false;
            int errors = 0;
            for (Line line : records) {
                boolean failed = line.failed();
                if (failed) errors++;
                if (failedOnly && !failed) continue;
                items.add(line);
                hasPending |= line.pending();
            }
            Collections.reverse(items);
            notifyDataSetChanged();
            return errors;
        }

        @Override public int getCount() { return items.size(); }
        @Override public Line getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return getItem(position).id; }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = new LinearLayout(parent.getContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(0, padding / 2, 0, padding / 2);
                TextView heading = new TextView(parent.getContext());
                heading.setTypeface(Typeface.DEFAULT_BOLD);
                row.addView(heading);
                TextView text = new TextView(parent.getContext());
                text.setSingleLine();
                text.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(text);
                TextView detail = new TextView(parent.getContext());
                detail.setSingleLine();
                detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                detail.setTextSize(12);
                row.addView(detail);
            }
            Line entry = getItem(position);
            boolean warning = entry instanceof Issue && ((Issue) entry).level == MessageLevel.WARNING;
            boolean cancelled = entry instanceof Entry && "cancel".equals(((Entry) entry).phase);
            TextView heading = (TextView) row.getChildAt(0);
            heading.setText(entry.heading());
            heading.setTextColor(entry.failed() ? Color.rgb(255, 146, 146)
                    : cancelled ? Color.LTGRAY
                    : warning || entry.pending() ? Color.rgb(255, 208, 120) : Color.rgb(104, 222, 199));
            ((TextView) row.getChildAt(1)).setText(entry.text());
            ((TextView) row.getChildAt(2)).setText(entry.detail());
            return row;
        }
    }
}
