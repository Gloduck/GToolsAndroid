package cn.mxecy.gtools;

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
    private Reply pending;
    private final Runnable timeout = () -> fail(pending, "等待 WebView 提交画面超时或页面已关闭");
    private PopupWindow still;
    private Rect previewArea;
    private int markerLeft;
    private final Runnable dismiss = this::dismissStill;

    PreviewCapture(MainActivity activity, WebView view, Executor worker) {
        this.activity = activity;
        this.view = view;
        this.worker = worker;
    }

    void stop() {
        token = null;
        if (pending != null) timeout.run();
        dismissStill();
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
            if (authorized && still != null) releaseStill(reply);
            else reply.success(true);
        } else if (!activity.editorVisible()) {
            reply.error("NotAllowedError", "请先返回编辑器");
        } else if ("preview.start".equals(op) && prompt == null && token == null) {
            requestPermission(reply);
        } else if (!authorized || pending != null) {
            reply.error("NotAllowedError", "请重新共享预览");
        } else if ("preview.hold".equals(op) && still == null) {
            hold(args, reply);
        } else if ("preview.frame".equals(op) && still != null) {
            captureFrame(args.optInt("color", -1), authorization, reply);
        } else {
            reply.error("NotReadableError", "预览尚未就绪");
        }
    }

    private void requestPermission(Reply reply) {
        prompt = new AlertDialog.Builder(activity).setTitle("允许 AI 截取本次预览？")
                .setMessage("编辑器可按需截取当前预览区域并发送给 AI。点停止共享或关闭预览即可撤销。")
                .setPositiveButton("允许", (dialog, which) -> {
                    token = UUID.randomUUID().toString();
                    reply.success(token);
                })
                .setNegativeButton("取消", (dialog, which) -> dialog.cancel())
                .setOnCancelListener(dialog -> reply.error("NotAllowedError", "已取消预览共享"))
                .setOnDismissListener(dialog -> prompt = null).show();
    }

    private void releaseStill(Reply reply) {
        // 等原来的页面重新提交后再撤下静帧，避免最后一帧露出预览。
        PopupWindow current = still;
        afterWebFrame(() -> {
            if (current == still) dismissStill();
            reply.success(true);
        });
    }

    private void hold(JSONObject args, Reply reply) {
        int width = view.getWidth(), height = view.getHeight();
        Rect area = new Rect(args.optInt("left", -1), args.optInt("top", -1),
                Math.min(width, args.optInt("right", -1)), Math.min(height, args.optInt("bottom", -1)));
        markerLeft = args.optInt("markerLeft", -1);
        if (markerLeft < 0 || area.left - markerLeft < 6 || area.top < 0 || area.isEmpty()
                || (long) (area.right - markerLeft) * area.height() > MAX_FRAME_PIXELS) {
            reply.error("NotReadableError", "预览区域无效或过大");
            return;
        }
        // WebView 合成时会对视口和 iframe 边界分别取整，静帧多盖一个 dp。
        int edge = (int) Math.ceil(view.getResources().getDisplayMetrics().density);
        Rect band = windowRect(Math.max(0, markerLeft - edge), Math.max(0, area.top - edge),
                Math.min(width, area.right + edge), Math.min(height, area.bottom + edge));
        begin(reply);
        copyWindow(band, reply, "窗口暂时无法取帧", (result, pixels) -> {
            if (result != PixelCopy.SUCCESS || !activity.editorVisible()
                    || width != view.getWidth() || height != view.getHeight()) {
                pixels.recycle();
                fail(reply, "无法保留当前画面");
                return;
            }
            previewArea = area;
            showStill(band, pixels, reply);
        });
    }

    private void showStill(Rect band, Bitmap pixels, Reply reply) {
        // 独立窗口只用于本机显示。后续 PixelCopy 读取底层 Activity，静帧不传给网页。
        ImageView image = new ImageView(activity);
        image.setImageBitmap(pixels);
        still = new PopupWindow(image, band.width(), band.height(), false);
        still.setAnimationStyle(0);
        still.setClippingEnabled(false);
        still.showAtLocation(view, Gravity.TOP | Gravity.LEFT, band.left, band.top);
        main.postDelayed(dismiss, STILL_TIMEOUT_MS);
        image.post(() -> afterCommit(image, () -> {
            if (pending != reply) return;
            finish();
            reply.success(true);
        }));
    }

    private void dismissStill() {
        main.removeCallbacks(dismiss);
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

    private void begin(Reply reply) {
        pending = reply;
        main.postDelayed(timeout, FRAME_TIMEOUT_MS);
    }

    private void finish() {
        main.removeCallbacks(timeout);
        pending = null;
    }

    private void fail(Reply reply, String message) {
        finish();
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
        Bitmap pixels = Bitmap.createBitmap(source.width(), source.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(activity.getWindow(), source, pixels, result -> {
                if (pending == reply) onCopy.accept(result, pixels);
                else pixels.recycle();
            }, main);
        } catch (IllegalArgumentException error) {
            pixels.recycle();
            fail(reply, invalidMessage);
        }
    }

    private void captureFrame(int color, String authorization, Reply reply) {
        if (color < 0) {
            reply.error("NotReadableError", "预览尚未就绪");
            return;
        }
        begin(reply);
        afterWebFrame(() -> {
            if (pending != reply) return;
            if (!activity.editorVisible() || still == null) {
                fail(reply, "窗口已切换");
                return;
            }
            Rect area = previewArea;
            int cropLeft = area.left - markerLeft;
            Rect source = windowRect(markerLeft, area.top, area.right, area.bottom);
            copyWindow(source, reply, "窗口暂时无法取帧，或取帧区域无效", (result, pixels) -> {
                String reason = null;
                if (result != PixelCopy.SUCCESS) reason = "PixelCopy 错误码 " + result;
                else if (!Objects.equals(authorization, token) || !activity.editorVisible()) reason = "预览已关闭或窗口失去焦点";
                else if (!matchesMarker(pixels.getPixel(3, pixels.getHeight() / 2), color)) reason = "预览帧校验色标不匹配";
                if (reason != null) {
                    pixels.recycle();
                    fail(reply, reason);
                    return;
                }
                finish();
                worker.execute(() -> encodePreview(pixels, cropLeft, authorization, reply));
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
                reply.error("AbortError", "截图已取消");
            }
        } finally {
            preview.recycle();
        }
    }
}
