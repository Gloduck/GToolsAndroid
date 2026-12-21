package cn.mxecy.gtools;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.PixelCopy;
import android.view.Window;
import android.webkit.WebView;

import cn.mxecy.gtools.BrowserTabs.Tab;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;

import static cn.mxecy.gtools.AppLanguage.getString;

/** 可见页只复制网页区域。后台页在独立窗口合成，不能截到前面的编辑器或其他网页。 */
final class BrowserCapture {
    private final MainActivity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io;
    private final Runnable timeout = () -> fail(getString(R.string.browser_capture_timeout));
    private PreviewDisplay display;
    private Reply pending;

    BrowserCapture(MainActivity activity, ExecutorService io) {
        this.activity = activity;
        this.io = io;
    }

    void start(Tab tab, Reply reply) {
        WebView view = tab.view;
        if (pending != null || view.getWidth() == 0 || view.getHeight() == 0) {
            reply.error("InvalidStateError", getString(R.string.browser_capture_not_ready));
            return;
        }
        pending = reply;
        int revision = tab.revision;
        if (activity.browser.currentView() != view || !activity.started()) {
            display = PreviewDisplay.open(activity, view, this::cancel);
            if (display == null) {
                fail(getString(R.string.browser_capture_window_failed));
                return;
            }
        }
        main.postDelayed(timeout, 5000);
        view.postVisualStateCallback(0, new WebView.VisualStateCallback() {
            @Override public void onComplete(long id) {
                view.postOnAnimation(() -> view.postOnAnimation(() -> {
                    if (pending == reply) copy(tab, revision, reply);
                }));
            }
        });
    }

    private boolean valid(Tab tab, int revision) {
        return activity.browser.shared(tab) && tab.revision == revision && (display != null ||
                (activity.browser.currentView() == tab.view && activity.started()));
    }

    private void copy(Tab tab, int revision, Reply reply) {
        WebView view = tab.view;
        Window window = display == null ? activity.getWindow() : display.window();
        if (window == null || !valid(tab, revision) || view.getWidth() <= 0 || view.getHeight() <= 0) {
            cancel();
            return;
        }
        int[] offset = new int[2];
        view.getLocationInWindow(offset);
        int width = view.getWidth();
        int height = view.getHeight();
        Rect area = new Rect(offset[0], offset[1], offset[0] + width, offset[1] + height);
        Bitmap pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(window, area, pixels, status -> {
                if (pending != reply || !valid(tab, revision) || status != PixelCopy.SUCCESS) {
                    pixels.recycle();
                    if (pending == reply) fail(getString(R.string.browser_capture_failed, status));
                    return;
                }
                io.execute(() -> encode(pixels, tab, revision, reply));
            }, main);
        } catch (IllegalArgumentException error) {
            pixels.recycle();
            fail(error.getMessage());
        }
    }

    private void encode(Bitmap pixels, Tab tab, int revision, Reply reply) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, bytes)) {
                throw new IllegalStateException(getString(R.string.browser_capture_encode_failed));
            }
            JSONObject image = new JSONObject().put("width", pixels.getWidth()).put("height", pixels.getHeight())
                    .put("data", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
            // PNG 编码期间用户仍可断开连接、关闭或切换网页。
            main.post(() -> {
                if (pending != reply) return;
                if (!valid(tab, revision)) {
                    cancel();
                    return;
                }
                finish();
                reply.success(image);
            });
        } catch (JSONException | IllegalStateException error) {
            main.post(() -> {
                if (pending == reply) fail(error.getMessage());
            });
        } finally {
            pixels.recycle();
        }
    }

    void cancel() {
        if (pending != null) fail(getString(R.string.browser_capture_cancelled));
    }

    private void fail(String message) {
        Reply reply = pending;
        finish();
        reply.error("InvalidStateError", message);
    }

    private void finish() {
        pending = null;
        main.removeCallbacks(timeout);
        if (display != null) {
            display.close();
            display = null;
        }
    }
}
