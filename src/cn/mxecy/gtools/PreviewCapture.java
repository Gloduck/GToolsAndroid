package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;
import android.webkit.WebView;
import android.widget.ImageView;
import android.widget.PopupWindow;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/** 用户授权限定在当前预览。只在收到单次截图请求时读取窗口像素。 */
final class PreviewCapture {
    private static final int FRAME_TIMEOUT_MS = 3500;
    private static final int STILL_TIMEOUT_MS = 5000;
    private static final long MAX_FRAME_PIXELS = 8_000_000L;

    private final MainActivity activity;
    private final WebView view;
    private final Executor worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AlertDialog prompt;
    private volatile String token;
    private PreviewDisplay display;
    private boolean background;
    private Bitmap captured;
    private Reply pending;
    private Reply releasing;
    private Runnable takeFrame;
    private Window pendingWindow;
    private final Runnable timeout = () -> fail(pending, getString(R.string.preview_webview_timeout));
    private PopupWindow still;
    private Rect previewArea;
    private int markerLeft;
    private final Runnable dismiss = () -> {
        if (releasing == null && pending != null) fail(pending, getString(R.string.preview_timeout));
        finishRelease();
    };

    PreviewCapture(MainActivity activity, WebView view, Executor worker) {
        this.activity = activity;
        this.view = view;
        this.worker = worker;
    }

    void setBackground(boolean enabled) {
        if (token == null) return;
        background = enabled;
        if (enabled && display == null) {
            // 只在新窗口可用时沿用本次请求的区域和色标。
            if (releasing != null) finishRelease();
            else removeStill();
            display = PreviewDisplay.open(activity, view, () -> setBackground(false));
            if (display == null) {
                if (pending != null) fail(pending, getString(R.string.preview_background_unavailable));
                finishRelease();
                return;
            }
        } else if (!enabled && display != null) {
            if (pending != null) fail(pending, getString(R.string.preview_changing_window));
            // 已经临时显示预览时，先在原窗口提交恢复后的页面，再挂回前台。
            if (previewArea == null || display.window() == null) finishRelease();
        }
        resumeCapture();
    }

    private Window captureWindow() {
        if (display != null) return display.window();
        return activity.editorVisible() ? activity.getWindow() : null;
    }

    void stop() {
        if (pending != null) fail(pending, getString(R.string.preview_sharing_stopped));
        token = null;
        background = false;
        recycleCapture();
        finishRelease();
        if (prompt != null) prompt.dismiss();
    }

    void handle(String op, JSONObject args, Reply reply) {
        String authorization = args.optString("token");
        boolean authorized = Objects.equals(authorization, token);
        // 页面失焦时也要允许已发出的请求撤下静帧、停止共享。
        if ("preview.stop".equals(op)) {
            if (authorized) stop();
            reply.success(true);
        } else if ("preview.release".equals(op)) {
            if (authorized) releaseStill(args.optBoolean("read"), reply);
            else reply.success(true);
        } else if ("preview.start".equals(op) && prompt == null && token == null) {
            if (activity.editorVisible()) requestPermission(reply);
            else reply.error("NotAllowedError", getString(R.string.preview_return_to_editor));
        } else if (!authorized || pending != null) {
            reply.error("NotAllowedError", getString(R.string.preview_share_again));
        } else if (!activity.started() && display == null) {
            reply.error("NotAllowedError", getString(R.string.preview_return_to_editor));
        } else if ("preview.hold".equals(op) && (previewArea == null || releasing != null)) {
            begin(reply, () -> hold(args, reply));
        } else if ("preview.frame".equals(op) && previewArea != null && releasing == null) {
            begin(reply, () -> captureFrame(args.optInt("color", -1), reply));
        } else {
            reply.error("NotReadableError", getString(R.string.preview_not_ready));
        }
    }

    private void requestPermission(Reply reply) {
        prompt = new AlertDialog.Builder(activity).setTitle(getString(R.string.preview_permission))
                .setMessage(getString(R.string.preview_permission_help))
                .setPositiveButton(getString(R.string.action_allow), (dialog, which) -> {
                    token = UUID.randomUUID().toString();
                    reply.success(token);
                })
                .setNegativeButton(getString(R.string.action_cancel), (dialog, which) -> dialog.cancel())
                .setOnCancelListener(dialog -> reply.error("NotAllowedError", getString(R.string.preview_sharing_canceled)))
                .setOnDismissListener(dialog -> prompt = null).show();
    }

    private void releaseStill(boolean read, Reply reply) {
        if (pending != null) fail(pending, getString(R.string.preview_capture_canceled));
        if (releasing != null) {
            reply.success(true);
            return;
        }
        if (!read) recycleCapture();
        if (read && captured == null) {
            finishRelease();
            reply.error("NotReadableError", getString(R.string.preview_frame_expired));
            return;
        }
        releasing = reply;
        if (previewArea == null || (display == null && !activity.editorVisible())) {
            finishRelease();
            return;
        }
        afterWebFrame(() -> {
            if (releasing == reply) finishRelease();
        });
    }

    private void recycleCapture() {
        if (captured != null) captured.recycle();
        captured = null;
    }

    private void finishRelease() {
        main.removeCallbacks(dismiss);
        removeStill();
        if (!background && display != null) {
            display.close();
            display = null;
        }
        Reply reply = releasing;
        releasing = null;
        if (reply == null) {
            recycleCapture();
        } else if (captured == null) {
            reply.success(true);
        } else {
            Bitmap pixels = captured;
            int cropLeft = previewArea.left - markerLeft;
            String authorization = token;
            captured = null;
            worker.execute(() -> encodePreview(pixels, cropLeft, authorization, reply));
        }
        previewArea = null;
        resumeCapture();
    }

    private void hold(JSONObject args, Reply reply) {
        int width = view.getWidth(), height = view.getHeight();
        Rect area = new Rect(args.optInt("left", -1), args.optInt("top", -1),
                Math.min(width, args.optInt("right", -1)), Math.min(height, args.optInt("bottom", -1)));
        markerLeft = args.optInt("markerLeft", -1);
        if (markerLeft < 0 || area.left - markerLeft < 6 || area.top < 0 || area.isEmpty()
                || (long) (area.right - markerLeft) * area.height() > MAX_FRAME_PIXELS) {
            fail(reply, getString(R.string.preview_invalid_area));
            return;
        }
        // 私有显示器不向用户展示，无需再复制一张静帧遮盖页面。
        if (display != null) {
            holdReady(area, reply);
            return;
        }
        // WebView 合成时会对视口和 iframe 边界分别取整，静帧多盖一个 dp。
        int edge = (int) Math.ceil(view.getResources().getDisplayMetrics().density);
        Rect band = windowRect(Math.max(0, markerLeft - edge), Math.max(0, area.top - edge),
                Math.min(width, area.right + edge), Math.min(height, area.bottom + edge));
        copyWindow(band, reply, getString(R.string.preview_frame_unavailable), (result, pixels) -> {
            if (result != PixelCopy.SUCCESS || width != view.getWidth() || height != view.getHeight()) {
                pixels.recycle();
                fail(reply, getString(R.string.preview_hold_failed));
                return;
            }
            showStill(area, band, pixels, reply);
        });
    }

    private void showStill(Rect area, Rect band, Bitmap pixels, Reply reply) {
        // 独立窗口只用于本机显示。后续 PixelCopy 读取底层 Activity，静帧不传给网页。
        ImageView image = new ImageView(activity);
        image.setImageBitmap(pixels);
        still = new PopupWindow(image, band.width(), band.height(), false);
        still.setAnimationStyle(0);
        still.setClippingEnabled(false);
        still.showAtLocation(view, Gravity.TOP | Gravity.LEFT, band.left, band.top);
        image.post(() -> afterCommit(image, () -> {
            if (pending == reply && still != null) holdReady(area, reply);
        }));
    }

    private void holdReady(Rect area, Reply reply) {
        previewArea = area;
        main.postDelayed(dismiss, STILL_TIMEOUT_MS);
        finish();
        reply.success(true);
    }

    private void removeStill() {
        if (still != null) still.dismiss();
        still = null;
    }

    private void afterWebFrame(Runnable done) {
        view.postVisualStateCallback(0, new WebView.VisualStateCallback() {
            @Override public void onComplete(long id) {
                afterCommit(view, done);
            }
        });
    }

    private static void afterCommit(View target, Runnable done) {
        if (Build.VERSION.SDK_INT >= 29 && target.isHardwareAccelerated()) {
            target.getViewTreeObserver().registerFrameCommitCallback(done);
            target.invalidate();
        } else {
            target.postOnAnimation(() -> target.postOnAnimation(done));
        }
    }

    private void begin(Reply reply, Runnable action) {
        pending = reply;
        takeFrame = action;
        resumeCapture();
    }

    private void resumeCapture() {
        // 取消后可立即请求下一帧，等上次遮罩撤下再取图。
        if (pending == null || releasing != null) return;
        Window window = captureWindow();
        if (pendingWindow != null && pendingWindow == window) return;
        // 换窗口后重新等待该窗口的提交，网页原有的总超时和取消仍会结束本次请求。
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, FRAME_TIMEOUT_MS);
        pendingWindow = window;
        if (window != null) takeFrame.run();
    }

    private void finish() {
        main.removeCallbacks(timeout);
        pending = null;
        takeFrame = null;
        pendingWindow = null;
    }

    private void fail(Reply reply, String message) {
        finish();
        // 静帧未提交时，网页不会调用 release，重试前必须撤下它。
        if (previewArea == null) removeStill();
        reply.error("NotReadableError", message);
    }

    // WebView 坐标不包括状态栏和挖孔留白。两次取图和静帧定位都使用窗口坐标。
    private Rect windowRect(int left, int top, int right, int bottom) {
        int[] location = new int[2];
        view.getLocationInWindow(location);
        Rect rect = new Rect(left, top, right, bottom);
        rect.offset(location[0], location[1]);
        return rect;
    }

    private void copyWindow(Rect source, Reply reply, String invalidMessage, BiConsumer<Integer, Bitmap> onCopy) {
        Window window = pendingWindow;
        Bitmap pixels = Bitmap.createBitmap(source.width(), source.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(window, source, pixels, result -> {
                if (pending != reply || window != pendingWindow) {
                    pixels.recycle();
                } else if (window != captureWindow()) {
                    // 失焦到 onStop 之间尚无可用窗口，等切换完成或前台重新获焦。
                    pendingWindow = null;
                    pixels.recycle();
                } else {
                    onCopy.accept(result, pixels);
                }
            }, main);
        } catch (IllegalArgumentException error) {
            pixels.recycle();
            fail(reply, invalidMessage);
        }
    }

    private void captureFrame(int color, Reply reply) {
        if (color < 0) {
            fail(reply, getString(R.string.preview_not_ready));
            return;
        }
        Window window = pendingWindow;
        afterWebFrame(() -> {
            if (pending != reply || window != pendingWindow) return;
            if (previewArea == null) {
                fail(reply, getString(R.string.preview_window_changed));
                return;
            }
            Rect area = previewArea;
            Rect source = windowRect(markerLeft, area.top, area.right, area.bottom);
            copyWindow(source, reply, getString(R.string.preview_invalid_frame), (result, pixels) -> {
                String reason = null;
                if (result != PixelCopy.SUCCESS) reason = getString(R.string.preview_pixelcopy_error, result);
                else if (!matchesMarker(pixels.getPixel(3, pixels.getHeight() / 2), color)) reason = getString(R.string.preview_marker_mismatch);
                if (reason != null) {
                    pixels.recycle();
                    fail(reply, reason);
                    return;
                }
                // 像素已独立，通知网页立即撤下色标。只在它确认读取后编码。
                captured = pixels;
                finish();
                reply.success(true);
            });
        });
    }

    private static boolean matchesMarker(int pixel, int color) {
        return Math.abs(Color.red(pixel) - Color.red(color)) <= 3
                && Math.abs(Color.green(pixel) - Color.green(color)) <= 3
                && Math.abs(Color.blue(pixel) - Color.blue(color)) <= 3;
    }

    private void encodePreview(Bitmap pixels, int cropLeft, String authorization, Reply reply) {
        Bitmap preview = Bitmap.createBitmap(pixels, cropLeft, 0, pixels.getWidth() - cropLeft, pixels.getHeight());
        pixels.recycle();
        try {
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            if (preview.compress(Bitmap.CompressFormat.PNG, 100, png) && Objects.equals(authorization, token)) {
                reply.success(Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
            } else {
                reply.error("AbortError", getString(R.string.preview_capture_canceled));
            }
        } finally {
            preview.recycle();
        }
    }
}
