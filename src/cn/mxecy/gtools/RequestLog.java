package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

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
            String state;
            switch (phase) {
                case "start":
                case "headers": state = getString(R.string.log_pending); break;
                case "done": state = ""; break;
                case "error": state = getString(R.string.log_error); break;
                case "abort": state = getString(R.string.log_aborted); break;
                case "cancel": state = getString(R.string.log_cancelled); break;
                case "timeout": state = getString(R.string.log_timeout); break;
                default: state = phase;
            }
            return method + code + (state.isEmpty() ? "" : "   " + state);
        }

        @Override String text() { return url; }

        @Override String fullText() {
            StringBuilder text = new StringBuilder(super.fullText());
            if (redirected()) {
                text.append("\n\n").append(getString(R.string.log_response_url)).append('\n').append(responseUrl);
            }
            if (!TextUtils.isEmpty(error)) text.append("\n\n").append(error);
            if (!TextUtils.isEmpty(requestHeaders)) {
                text.append("\n\n").append(getString(R.string.log_request_headers)).append('\n').append(requestHeaders);
            }
            if (!TextUtils.isEmpty(responseHeaders)) {
                text.append("\n\n").append(getString(R.string.log_response_headers)).append('\n').append(responseHeaders);
            }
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
            if ("resource".equals(kind)) return time + "   " + getString(R.string.log_resource);
            String label = "xhr".equals(kind) ? "XHR" : "fetch";
            if (sse) label += " · SSE";
            long duration = elapsed + (pending() ? SystemClock.elapsedRealtime() - updated : 0);
            String timing = headers < 0 ? "" : getString(R.string.log_headers_time, headers) + "   ";
            return time + "   " + label + "   " + timing
                    + getString(pending() ? R.string.log_elapsed_time : R.string.log_total_time, duration);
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
        final int category;
        String message;
        String source;
        int line;
        int column;
        String stack;
        final boolean consoleCall;
        final long received = SystemClock.elapsedRealtime();
        boolean paired;

        Issue(long id, String time, MessageLevel level, int category, String message, String source,
              int line, int column, String stack, boolean consoleCall) {
            super(id, time);
            this.level = level;
            this.category = category;
            this.message = message;
            this.source = source;
            this.line = line;
            this.column = column;
            this.stack = stack;
            this.consoleCall = consoleCall;
        }

        @Override boolean failed() { return level == MessageLevel.ERROR; }
        boolean fromPage() { return stack != null; }
        void copyLocation(Issue other) {
            source = other.source;
            line = other.line;
            column = other.column;
        }

        @Override String heading() { return getString(category) + "   " + time; }
        @Override String text() {
            int lineBreak = message.indexOf('\n');
            return lineBreak < 0 ? message : message.substring(0, lineBreak);
        }
        @Override String detail() {
            String location = TextUtils.isEmpty(source) ? getString(R.string.log_page_script) : source;
            if (line > 0) location += "  " + getString(R.string.log_source_line, line);
            if (column > 0) location += getString(R.string.log_source_column, column);
            return location;
        }
        @Override String fullText() {
            return heading() + "\n" + detail() + "\n\n" + message + (TextUtils.isEmpty(stack) ? "" : "\n\n" + stack);
        }
    }

    void console(ConsoleMessage message) {
        int category;
        switch (message.messageLevel()) {
            case ERROR: category = R.string.log_error; break;
            case WARNING: category = R.string.log_warning; break;
            case DEBUG: category = R.string.log_debug; break;
            case TIP: category = R.string.log_tip; break;
            default: category = R.string.log_message;
        }
        issue(message.messageLevel(), category, message.message(), message.sourceId(), message.lineNumber(), 0, null,
                message.messageLevel() == MessageLevel.ERROR && SCRIPT_URL.equals(message.sourceId()));
    }

    void exception(JSONObject args) {
        boolean consoleCall = args.optBoolean("console");
        int category = consoleCall ? R.string.log_error
                : args.optBoolean("rejected") ? R.string.log_unhandled_rejection : R.string.log_uncaught_exception;
        issue(MessageLevel.ERROR, category,
                args.optString("message"), args.optString("source"), args.optInt("line"), args.optInt("column"),
                args.optString("stack"), consoleCall);
    }

    private void issue(MessageLevel level, int category, String message, String source, int line, int column,
                       String stack, boolean consoleCall) {
        revision++;
        Issue current = new Issue(--nextIssueId, clock.format(new Date()), level, category, message,
                source, line, column, stack, consoleCall);
        // console.error 的原文和调用栈分两路到达，同一来源按调用顺序配对，允许连续打印相同消息。
        if (consoleCall) {
            for (Issue other : issues) {
                if (!other.consoleCall || other.paired || other.fromPage() == current.fromPage()) continue;
                if (current.received - other.received > 2000) continue;
                if (current.fromPage()) {
                    other.copyLocation(current);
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
                // 只按原始来源和行号匹配，切换语言不会改变配对结果。
                if (TextUtils.isEmpty(page.source) && page.line <= 0 && page.column <= 0) page.copyLocation(nativeLog);
                else if (!Objects.equals(page.source, nativeLog.source)
                        || nativeLog.line > 0 && page.line != nativeLog.line) continue;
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
        tab.setTextSize(13);
        group.addView(tab, new RadioGroup.LayoutParams(0, -2, 1));
        return tab;
    }

    private static void showDetail(MainActivity activity, Line item, int padding) {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        RadioGroup tabs = new RadioGroup(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(padding / 2, 0, padding / 2, 0);
        RadioButton overview = addTab(tabs, getString(R.string.log_overview));
        RadioButton request = addTab(tabs, getString(R.string.log_request_body));
        addTab(tabs, getString(R.string.log_response_body));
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
                .setTitle(getString(entry == null ? R.string.log_console_details : R.string.log_request_details))
                .setView(panel).setPositiveButton(getString(R.string.action_close), null);
        if (network) {
            builder.setNeutralButton(getString(R.string.log_copy_request), null)
                    .setNegativeButton(getString(R.string.log_copy_response), null);
        }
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
                else if (entry.released) rows.update(getString(R.string.log_body_released));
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
            Toast.makeText(activity, getString(R.string.clipboard_write_failed), Toast.LENGTH_SHORT).show();
        } else if (Build.VERSION.SDK_INT < 33) {
            int message = response ? R.string.log_response_copied : R.string.log_request_copied;
            Toast.makeText(activity, getString(message), Toast.LENGTH_SHORT).show();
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
        RadioButton network = addTab(tabs, getString(R.string.log_network));
        RadioButton console = addTab(tabs, getString(R.string.log_console));
        network.setChecked(true);
        panel.addView(tabs);
        LinearLayout filters = new LinearLayout(activity);
        filters.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox failures = new CheckBox(activity);
        failures.setText(getString(R.string.log_failures_only));
        TextView total = new TextView(activity);
        filters.addView(total, new LinearLayout.LayoutParams(0, -2, 1));
        filters.addView(failures);
        panel.addView(filters);
        TextView note = new TextView(activity);
        note.setText(getString(R.string.log_retention, LIMIT));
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
            int summary = debugging ? R.string.log_console_counts : R.string.log_network_counts;
            total.setText(getString(summary, count, errors));
            int message = debugging ? (failedOnly ? R.string.log_no_errors : R.string.log_no_messages)
                    : (failedOnly ? R.string.log_no_failures : R.string.log_no_requests);
            empty.setText(getString(message));
        };
        failures.setOnCheckedChangeListener((button, checked) -> refresh.run());
        tabs.setOnCheckedChangeListener((group, id) -> {
            failures.setText(getString(console.isChecked() ? R.string.log_errors_only : R.string.log_failures_only));
            if (failures.isChecked()) failures.setChecked(false);
            else refresh.run();
            list.setSelection(0);
        });
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(getString(R.string.debug_tools)).setView(panel)
                .setNeutralButton(getString(R.string.log_clear_tab), null)
                .setNegativeButton(getString(R.string.action_refresh), null)
                .setPositiveButton(getString(R.string.action_close), null).show();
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
