package cn.mxecy.gtools;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.SystemClock;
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
import android.widget.ScrollView;
import android.widget.TextView;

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
    private static final int LIMIT = 100;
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

        @Override String heading() {
            return method + (status > 0 ? "   " + status : "") + "   " + description();
        }

        @Override String text() { return url; }

        String description() {
            switch (status) {
                case 400: return "请求参数有误";
                case 401: return "身份验证失败";
                case 403: return "服务器拒绝访问";
                case 404: return "未找到资源";
                case 408: return "请求超时";
                case 413: return "请求过大";
                case 429: return "请求过于频繁";
                case 500: return "服务器内部错误";
                case 502: return "网关错误";
                case 503: return "服务不可用";
                case 504: return "网关超时";
            }
            switch (phase) {
                case "start": return "请求中";
                case "headers": return sse ? "接收流中" : "已收响应头";
                case "done": return failed() ? "请求失败" : sse ? "流已结束" : "已完成";
                case "timeout": return "超时";
                case "abort": return "已取消";
                default: return "resource".equals(kind) ? "资源加载失败" : status == 0 ? "未收到响应" : "响应读取失败";
            }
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
            entries.put(id, entry);
            if (entries.size() > LIMIT) entries.remove(entries.keySet().iterator().next());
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
        if ("headers".equals(phase)) entry.headers = entry.elapsed;
    }

    private static final class Issue extends Line {
        final MessageLevel level;
        final String category;
        final String message;
        String location;
        final String stack;
        final long received = SystemClock.elapsedRealtime();
        boolean paired;

        Issue(long id, String time, MessageLevel level, String category, String message, String location, String stack) {
            super(id, time);
            this.level = level;
            this.category = category;
            this.message = message;
            this.location = location;
            this.stack = stack;
        }

        @Override boolean failed() { return level == MessageLevel.ERROR; }
        boolean fromPage() { return stack != null; }
        @Override String heading() { return category + "   " + time; }
        @Override String text() { return message; }
        @Override String detail() { return location; }
        @Override String fullText() {
            return TextUtils.isEmpty(stack) ? super.fullText() : super.fullText() + "\n\n" + stack;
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
        issue(message.messageLevel(), category, message.message(), message.sourceId(), message.lineNumber(), 0, null);
    }

    void exception(JSONObject args) {
        issue(MessageLevel.ERROR, args.optBoolean("rejected") ? "未处理的 Promise 拒绝" : "未捕获的异常",
                args.optString("message"), args.optString("source"), args.optInt("line"), args.optInt("column"),
                args.optString("stack"));
    }

    private void issue(MessageLevel level, String category, String message, String source, int line, int column, String stack) {
        String location = TextUtils.isEmpty(source) ? "网页脚本" : source;
        if (line > 0) location += "  第 " + line + " 行";
        if (column > 0) location += "，第 " + column + " 列";
        revision++;
        Issue current = new Issue(--nextIssueId, clock.format(new Date()), level, category, message, location, stack);
        // WebView 和页面会分别上报同一次异常。仅在两路之间一对一合并，保留页面的堆栈。
        if (current.failed() && (current.fromPage() || message.startsWith("Uncaught "))) {
            for (Iterator<Issue> it = issues.descendingIterator(); it.hasNext();) {
                Issue other = it.next();
                if (current.received - other.received > 2000) break;
                if (other.paired || !other.failed() || other.fromPage() == current.fromPage()) continue;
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
        entries.clear();
        issues.clear();
    }

    private static void showDetail(MainActivity activity, Line item, int padding) {
        TextView text = new TextView(activity);
        text.setPadding(padding, padding, padding, padding);
        text.setText(item.fullText());
        text.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(text);
        new AlertDialog.Builder(activity).setTitle(item instanceof Issue ? "控制台详情" : "请求详情")
                .setView(scroll).setPositiveButton("关闭", null).show();
    }

    void show(MainActivity activity) {
        int padding = activity.dp(16);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(padding, 0, padding, 0);
        RadioGroup tabs = new RadioGroup(activity);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton network = new RadioButton(activity);
        network.setText("网络请求");
        RadioButton console = new RadioButton(activity);
        console.setText("控制台");
        tabs.addView(network, new RadioGroup.LayoutParams(0, -2, 1));
        tabs.addView(console, new RadioGroup.LayoutParams(0, -2, 1));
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
            if (console.isChecked()) issues.clear(); else entries.clear();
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
                text.setMaxLines(3);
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
            TextView heading = (TextView) row.getChildAt(0);
            heading.setText(entry.heading());
            heading.setTextColor(entry.failed() ? Color.rgb(255, 146, 146)
                    : warning || entry.pending() ? Color.rgb(255, 208, 120) : Color.rgb(104, 222, 199));
            ((TextView) row.getChildAt(1)).setText(entry.text());
            ((TextView) row.getChildAt(2)).setText(entry.detail());
            return row;
        }
    }
}
