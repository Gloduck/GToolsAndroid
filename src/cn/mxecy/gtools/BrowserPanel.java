package cn.mxecy.gtools;

import android.app.Dialog;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import cn.mxecy.gtools.BrowserTabs.Tab;

import static cn.mxecy.gtools.AppLanguage.getString;

/** 浏览器操作仅显示在浏览器和设置侧栏内，编辑器保留完整的可用区域。 */
final class BrowserPanel {
    private static final int MINT = 0xff79e1cc;
    static final int WHITE = 0xfff1f6f8;
    private static final int MUTED = 0xffadb6c0;
    private static final int DARK = 0xff25292f;
    private final MainActivity activity;
    private final BrowserTabs browser;
    final BrowserMenu menu;
    final FrameLayout toolbar;
    final LinearLayout welcome;
    private final LinearLayout nav;
    private TextView control;
    private TextView address;
    private TextView reload;
    private TextView counter;
    private TextView shortcutTitle;
    private LinearLayout find;
    private Runnable updateFindLabels;
    private TextView recent;
    private TextView total;
    private Dialog dialog;

    BrowserPanel(MainActivity activity, BrowserTabs browser, BrowserLibrary library) {
        this.activity = activity;
        this.browser = browser;
        menu = new BrowserMenu(activity, browser, library, this);
        toolbar = new FrameLayout(activity);
        toolbar.setBackgroundColor(0xff1a1d22);
        nav = row();
        toolbar.addView(nav);
        welcome = column();
        welcome.setGravity(Gravity.CENTER);
        welcome.setClickable(true);
        welcome.setBackgroundColor(0xff1a1d22);
        buildControls();
    }

    // 只更新浏览器控件，保留网页、播放状态和标签历史。
    void languageChanged() {
        nav.removeAllViews();
        welcome.removeAllViews();
        buildControls();
        if (shortcutTitle != null) shortcutTitle.setText(getString(R.string.browser_title));
        refresh();
        if (updateFindLabels != null) updateFindLabels.run();
        if (dialog instanceof Sheet && dialog.isShowing()) {
            Runnable redraw = ((Sheet) dialog).redraw;
            if (redraw != null) redraw.run();
        }
    }

    private void buildControls() {
        TextView editor = button(getString(R.string.editor_title), R.drawable.browser_code, browser::hide);
        editor.setTextSize(13);
        nav.addView(editor);
        LinearLayout pill = row();
        pill.setBackground(round(0xff343940, 24));
        control = text("AI", 14, MINT);
        control.setContentDescription(getString(R.string.browser_ai_access));
        control.setTooltipText(getString(R.string.browser_ai_disconnect_hint));
        control.setTypeface(Typeface.DEFAULT_BOLD);
        control.setPadding(dp(12), 0, 0, 0);
        pill.addView(control);
        address = button(getString(R.string.browser_search_or_enter_url), 0, this::address);
        address.setGravity(Gravity.CENTER_VERTICAL);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setTextColor(WHITE);
        pill.addView(address, grow());
        reload = icon(R.drawable.browser_refresh, getString(R.string.action_refresh), this::reload);
        pill.addView(reload, dp(42), -1);
        nav.addView(pill, new LinearLayout.LayoutParams(0, dp(40), 1));
        counter = countButton(() -> tabs(null));
        nav.addView(counter, dp(46), dp(46));
        nav.addView(icon(R.drawable.browser_more, getString(R.string.browser_more), menu::open), dp(42), -1);

        welcome.addView(text(getString(R.string.browser_welcome), 24, WHITE));
        TextView search = button(getString(R.string.browser_search_or_enter_url), R.drawable.browser_search, this::address);
        search.setBackground(round(0xff343940, 24));
        LinearLayout.LayoutParams field = new LinearLayout.LayoutParams(dp(260), dp(48));
        field.setMargins(0, dp(22), 0, dp(10));
        welcome.addView(search, field);
        LinearLayout links = row();
        links.addView(button(getString(R.string.browser_bookmarks), R.drawable.browser_star, () -> menu.entries(true)));
        links.addView(button(getString(R.string.browser_history), R.drawable.browser_history, () -> menu.entries(false)));
        welcome.addView(links);
    }

    private int dp(int value) { return activity.dp(value); }
    private Tab tab() { return browser.selected(); }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(activity);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    static LinearLayout.LayoutParams grow() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    TextView text(String title, int size, int color) {
        TextView label = new TextView(activity);
        label.setText(title);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }

    private void clickable(View view, Runnable action) {
        TypedValue background = new TypedValue();
        activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true);
        view.setBackgroundResource(background.resourceId);
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
    }

    private Drawable image(int resource, int color) {
        Drawable icon = activity.getDrawable(resource).mutate();
        icon.setTint(color);
        return icon;
    }

    TextView button(String label, int resource, Runnable action) {
        TextView button = text(label, 14, MINT);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setMinHeight(dp(44));
        if (resource != 0) {
            button.setCompoundDrawablesWithIntrinsicBounds(image(resource, MINT), null, null, null);
            button.setCompoundDrawablePadding(dp(6));
        }
        clickable(button, action);
        return button;
    }

    private TextView icon(int resource, String description, Runnable action) {
        TextView button = button("", 0, action);
        button.setCompoundDrawablesWithIntrinsicBounds(null, null, image(resource, WHITE), null);
        button.setContentDescription(description);
        return button;
    }

    private TextView countButton(Runnable action) {
        TextView number = button("0", 0, action);
        number.setTypeface(Typeface.DEFAULT_BOLD);
        number.setTextColor(WHITE);
        GradientDrawable border = round(0, 6);
        border.setStroke(dp(2), WHITE);
        android.graphics.drawable.InsetDrawable box = new android.graphics.drawable.InsetDrawable(border, dp(11));
        number.setForeground(box);
        return number;
    }

    View shortcut(Runnable dismissDrawer) {
        LinearLayout card = row();
        GradientDrawable box = round(0xff203b39, 13);
        box.setStroke(dp(1), 0xff33524f);
        card.setBackground(box);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(dp(14), dp(6), dp(14), dp(4));
        card.setLayoutParams(params);
        LinearLayout open = row();
        open.setPadding(dp(14), dp(12), 0, dp(12));
        open.addView(imageLabel(R.drawable.browser_globe));
        LinearLayout title = column();
        shortcutTitle = text(getString(R.string.browser_title), 16, WHITE);
        shortcutTitle.setTypeface(Typeface.DEFAULT_BOLD);
        title.addView(shortcutTitle);
        recent = text("", 12, 0xffb6d1cc);
        title.addView(recent);
        open.addView(title, grow());
        clickable(open, () -> {
            dismissDrawer.run();
            browser.showSelected();
        });
        card.addView(open, grow());
        total = countButton(() -> tabs(dismissDrawer));
        card.addView(total, dp(48), dp(48));
        refresh();
        return card;
    }

    private TextView imageLabel(int resource) {
        TextView label = text("", 1, MINT);
        label.setCompoundDrawablesWithIntrinsicBounds(image(resource, MINT), null, null, null);
        label.setPadding(0, 0, dp(10), 0);
        return label;
    }

    void refresh() {
        String count = Integer.toString(browser.list().size());
        counter.setText(count);
        counter.setContentDescription(getString(R.string.browser_tab_count, count));
        if (total != null) {
            total.setText(count);
            total.setContentDescription(counter.getContentDescription());
            recent.setText(tab() == null ? getString(R.string.browser_open_new_tab) : tab().title());
        }
        if (!browser.visible()) return;
        String url = tab().url();
        boolean blank = url.isEmpty() && !tab().loading;
        welcome.setVisibility(blank ? View.VISIBLE : View.GONE);
        if (blank) welcome.bringToFront();
        address.setText(url.isEmpty() ? getString(R.string.browser_search_or_enter_url) : url);
        control.setVisibility(browser.shared(tab()) ? View.VISIBLE : View.GONE);
        reload.setCompoundDrawablesWithIntrinsicBounds(null, null,
                image(tab().loading ? R.drawable.browser_close : R.drawable.browser_refresh, WHITE), null);
        reload.setContentDescription(getString(tab().loading ? R.string.browser_stop_loading : R.string.action_refresh));
    }

    void layoutChanged() {
        if (dialog instanceof Sheet) ((Sheet) dialog).resize();
    }

    void dismiss() { if (dialog != null) dialog.dismiss(); }

    void leave() {
        endFind();
        dismiss();
    }

    void present(Dialog next) {
        dismiss();
        dialog = next;
        next.setOnDismissListener(d -> { if (dialog == d) dialog = null; });
        next.show();
    }

    final class Sheet extends Dialog {
        final LinearLayout body = column();
        Runnable redraw;

        Sheet() {
            super(activity, android.R.style.Theme_Material_Dialog_NoActionBar);
            setCanceledOnTouchOutside(true);
            Window window = getWindow();
            window.setGravity(Gravity.BOTTOM | Gravity.END);
            window.setBackgroundDrawable(round(DARK, 18));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            ScrollView scroll = new ScrollView(activity);
            body.setPadding(dp(14), dp(10), dp(14), dp(12));
            View grip = new View(activity);
            grip.setBackground(round(0xff616771, 2));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(38), dp(4));
            params.gravity = Gravity.CENTER_HORIZONTAL;
            params.bottomMargin = dp(8);
            body.addView(grip, params);
            scroll.addView(body, -1, -2);
            setContentView(scroll);
            // 浮动窗口安装内容时会重置为按内容测量，之后再指定面板宽度。
            resize();
        }

        void resize() {
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            getWindow().setLayout(Math.min(width, dp(470)), WindowManager.LayoutParams.WRAP_CONTENT);
        }

        void title(String title, String action, Runnable click) {
            LinearLayout header = row();
            header.addView(text(title, 17, WHITE), grow());
            header.addView(button(action, 0, click));
            body.addView(header);
        }

        void option(int label, int graphic, Runnable action) {
            option(getString(label), graphic, action);
        }

        void option(String name, int graphic, Runnable action) {
            TextView item = button(name, 0, () -> { dismiss(); action.run(); });
            item.setTextColor(WHITE);
            item.setSingleLine(false);
            item.setMaxLines(2);
            item.setGravity(Gravity.CENTER_VERTICAL);
            if (graphic != 0) {
                item.setCompoundDrawablesWithIntrinsicBounds(image(graphic, MUTED), null, null, null);
                item.setCompoundDrawablePadding(dp(13));
            }
            body.addView(item);
        }

        void info(String value) {
            TextView message = text(value, 13, MUTED);
            message.setSingleLine(false);
            message.setPadding(dp(10), dp(6), dp(10), dp(6));
            body.addView(message);
        }

        void open() { present(this); }
    }

    private void tabs(Runnable drawer) {
        Sheet sheet = new Sheet();
        sheet.redraw = () -> tabs(drawer);
        Runnable done = () -> {
            sheet.dismiss();
            if (drawer != null) drawer.run();
        };
        sheet.title(getString(R.string.browser_tabs_heading, browser.list().size()), getString(R.string.browser_add_tab), () -> {
            done.run();
            browser.openManual(null);
        });
        if (browser.list().isEmpty()) sheet.info(getString(R.string.browser_no_tabs));
        for (Tab item : browser.list()) {
            LinearLayout row = row();
            boolean active = tab() == item;
            GradientDrawable background = round(active ? 0xff253e3f : 0xff31353c, 12);
            if (active) background.setStroke(dp(1), MINT);
            row.setBackground(background);
            LinearLayout page = row();
            page.setPadding(dp(12), dp(9), 0, dp(9));
            boolean shared = browser.shared(item);
            page.addView(imageLabel(shared ? R.drawable.browser_ai : R.drawable.browser_globe));
            LinearLayout label = column();
            String title = item.title();
            String url = item.url();
            if (url.isEmpty()) url = getString(R.string.browser_blank_page);
            label.addView(text(title, 15, WHITE));
            label.addView(text(shared ? getString(R.string.browser_ai_tab_summary, url) : url, 12, shared ? MINT : MUTED));
            page.addView(label, grow());
            clickable(page, () -> {
                done.run();
                browser.show(item);
            });
            row.addView(page, grow());
            row.addView(icon(R.drawable.browser_close, getString(R.string.browser_close_tab, title), () -> {
                sheet.dismiss();
                browser.close(item);
                if (browser.list().isEmpty()) done.run();
                else tabs(drawer);
            }), dp(46), dp(46));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = dp(8);
            sheet.body.addView(row, params);
        }
        sheet.body.addView(button(getString(R.string.browser_back_to_editor), 0, () -> { done.run(); browser.hide(); }));
        if (browser.list().size() > 1) {
            sheet.option(R.string.browser_close_all_tabs, R.drawable.browser_close, () ->
                    menu.confirm(getString(R.string.browser_close_all_tabs_confirm),
                            getString(R.string.browser_unsaved_changes_lost), () -> {
                        done.run();
                        browser.closeAll();
                    }));
        }
        sheet.open();
    }

    void reload() {
        if (tab().loading) tab().view.stopLoading();
        else if (tab().url().isEmpty()) address();
        else tab().view.reload();
    }

    void tool(LinearLayout row, Sheet sheet, int label, int icon, boolean enabled, Runnable click) {
        TextView button = button(getString(label), 0, () -> { sheet.dismiss(); click.run(); });
        button.setTextSize(13);
        button.setSingleLine(false);
        button.setMaxLines(2);
        button.setPadding(0, dp(8), 0, dp(8));
        button.setCompoundDrawablesWithIntrinsicBounds(null, image(icon, WHITE), null, null);
        button.setTextColor(WHITE);
        button.setEnabled(enabled);
        if (!enabled) button.setAlpha(0.4f);
        row.addView(button, grow());
    }

    EditText input(String hint, String value) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setSingleLine();
        input.setTextSize(16);
        input.setText(value);
        input.setSelectAllOnFocus(true);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return input;
    }

    private void address() {
        Sheet sheet = new Sheet();
        sheet.title(getString(R.string.browser_search_or_enter_url), getString(R.string.action_cancel), sheet::dismiss);
        EditText input = input(getString(R.string.browser_search_or_enter_url), tab().url());
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_GO);
        Runnable go = () -> {
            String value = input.getText().toString().trim();
            if (value.isEmpty()) return;
            String url = menu.resolve(value);
            if (url == null) {
                input.setError(getString(R.string.browser_url_required));
                return;
            }
            sheet.dismiss();
            if (!browser.offerScript(url)) tab().view.loadUrl(url);
        };
        input.setOnEditorActionListener((v, id, event) -> { go.run(); return true; });
        LinearLayout line = row();
        line.addView(input, grow());
        line.addView(button(getString(R.string.browser_go), 0, go));
        sheet.body.addView(line);
        sheet.option(R.string.browser_bookmarks, R.drawable.browser_star, () -> menu.entries(true));
        sheet.option(R.string.browser_history, R.drawable.browser_history, () -> menu.entries(false));
        input.requestFocus();
        sheet.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        sheet.open();
    }

    boolean finding() { return find != null; }

    void endFind() {
        if (find == null) return;
        tab().view.setFindListener(null);
        tab().view.clearMatches();
        activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(find.getWindowToken(), 0);
        toolbar.removeView(find);
        find = null;
        updateFindLabels = null;
        nav.setVisibility(View.VISIBLE);
    }

    void find() {
        WebView view = tab().view;
        nav.setVisibility(View.GONE);
        find = row();
        toolbar.addView(find);
        EditText query = input("", "");
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        TextView match = text("", 12, MUTED);
        view.setFindListener((index, total, done) -> match.setText(total == 0 ? "0" : (index + 1) + "/" + total));
        query.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable text) {
                if (text.length() > 0) view.findAllAsync(text.toString());
                else {
                    view.clearMatches();
                    match.setText("");
                }
            }
        });
        query.setOnEditorActionListener((v, id, event) -> { view.findNext(true); return true; });
        find.addView(query, grow());
        find.addView(match);
        TextView previous = icon(R.drawable.browser_back, "", () -> view.findNext(false));
        TextView next = icon(R.drawable.browser_next, "", () -> view.findNext(true));
        TextView close = icon(R.drawable.browser_close, "", this::endFind);
        find.addView(previous);
        find.addView(next);
        find.addView(close);
        updateFindLabels = () -> {
            query.setHint(getString(R.string.browser_find_on_page));
            previous.setContentDescription(getString(R.string.browser_previous_match));
            next.setContentDescription(getString(R.string.browser_next_match));
            close.setContentDescription(getString(R.string.browser_close_find));
        };
        updateFindLabels.run();
        query.requestFocus();
        query.post(() -> activity.getSystemService(InputMethodManager.class)
                .showSoftInput(query, InputMethodManager.SHOW_IMPLICIT));
    }
}
