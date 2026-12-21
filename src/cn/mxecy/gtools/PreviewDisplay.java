package cn.mxecy.gtools;

import android.app.Activity;
import android.app.Presentation;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;

/** 后台预览临时借用原 WebView，保留页面和正在执行的任务。 */
final class PreviewDisplay implements AutoCloseable {
    private final WebView view;
    private final ViewGroup parent;
    private final int index;
    private final ViewGroup.LayoutParams layout;
    private ImageReader reader;
    private VirtualDisplay display;
    private Presentation presentation;

    private PreviewDisplay(WebView view, ViewGroup parent) {
        this.view = view;
        this.parent = parent;
        index = parent.indexOfChild(view);
        layout = view.getLayoutParams();
    }

    static PreviewDisplay open(Activity activity, WebView view, Runnable onDismiss) {
        ViewParent parent = view.getParent();
        if (!(parent instanceof ViewGroup) || view.getWidth() <= 0 || view.getHeight() <= 0) return null;
        PreviewDisplay preview = new PreviewDisplay(view, (ViewGroup) parent);
        try {
            if (preview.show(activity)) {
                preview.presentation.setOnDismissListener(dialog -> {
                    if (preview.presentation != null) onDismiss.run();
                });
                return preview;
            }
        } catch (RuntimeException unavailable) {
            // 设备可能拒绝创建虚拟显示，或在窗口挂载前移除显示。
        }
        preview.close();
        return null;
    }

    private boolean show(Activity activity) {
        int width = view.getWidth();
        int height = view.getHeight();
        int density = view.getResources().getDisplayMetrics().densityDpi;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        // 截图直接读取窗口。及时归还显示帧，避免缓冲区占满后停绘。
        reader.setOnImageAvailableListener(source -> {
            Image frame = source.acquireLatestImage();
            if (frame != null) frame.close();
        }, null);
        DisplayManager manager = activity.getSystemService(DisplayManager.class);
        display = manager.createVirtualDisplay("GTools Preview", width, height, density, reader.getSurface(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
        if (display == null) return false;

        presentation = new Presentation(activity, display.getDisplay());
        Window window = presentation.getWindow();
        if (window == null) return false;
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        parent.removeView(view);
        presentation.setContentView(view, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        presentation.show();
        return presentation.isShowing();
    }

    Window window() {
        return presentation != null && presentation.isShowing() ? presentation.getWindow() : null;
    }

    @Override
    public void close() {
        try {
            if (presentation != null) {
                ViewParent current = view.getParent();
                if (current != parent) {
                    if (current instanceof ViewGroup) ((ViewGroup) current).removeView(view);
                    parent.addView(view, Math.min(index, parent.getChildCount()), layout);
                }
                presentation.dismiss();
                presentation = null;
            }
        } finally {
            if (display != null) {
                display.release();
                display = null;
            }
            if (reader != null) {
                reader.close();
                reader = null;
            }
        }
    }
}
