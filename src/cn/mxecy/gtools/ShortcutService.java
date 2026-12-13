package cn.mxecy.gtools;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;

/** 无障碍服务只为有焦点的编辑器请求按键过滤，不订阅窗口内容事件。 */
public final class ShortcutService extends AccessibilityService {
    private static WeakReference<MainActivity> foreground = new WeakReference<>(null);
    private static ShortcutService connected;
    private final Set<Long> pressed = new HashSet<>();

    static boolean isConnected() {
        return connected != null;
    }

    static void setForeground(MainActivity activity, boolean focused) {
        // 相同的前台状态无需重新注册过滤器，也不应清空仍在按下的组合键。
        boolean wasFocused = foreground.get() == activity;
        if (focused == wasFocused) return;
        foreground = new WeakReference<>(focused ? activity : null);
        if (connected != null) connected.updateFiltering();
    }

    @Override protected void onServiceConnected() {
        connected = this;
        updateFiltering();
    }

    private void updateFiltering() {
        pressed.clear();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return;
        if (foreground.get() != null) info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        else info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        setServiceInfo(info);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        MainActivity activity = foreground.get();
        if (activity == null || !activity.editorVisible() || !event.isFromSource(InputDevice.SOURCE_KEYBOARD)) {
            return false;
        }
        if (!handlesKey(event)) return false;
        activity.forwardShortcut(event);
        return true;
    }

    private boolean handlesKey(KeyEvent event) {
        long key = ((long) event.getDeviceId() << 32) | (event.getKeyCode() & 0xffffffffL);
        // 同一组合键的松开事件必须交给同一个接收者，即使先松开了修饰键。
        switch (event.getAction()) {
            case KeyEvent.ACTION_DOWN:
                if (event.getRepeatCount() > 0) return pressed.contains(key);
                if (!isEditorShortcut(event)) {
                    pressed.remove(key);
                    return false;
                }
                pressed.add(key);
                return true;
            case KeyEvent.ACTION_UP:
                return pressed.remove(key);
            default:
                return false;
        }
    }

    private static boolean isEditorShortcut(KeyEvent event) {
        int code = event.getKeyCode();
        if (event.isCtrlPressed() || event.isMetaPressed()) {
            return (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z)
                    || (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9)
                    || (code >= KeyEvent.KEYCODE_DPAD_UP && code <= KeyEvent.KEYCODE_DPAD_RIGHT)
                    || code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_LEFT_BRACKET || code == KeyEvent.KEYCODE_RIGHT_BRACKET
                    || code == KeyEvent.KEYCODE_SLASH || code == KeyEvent.KEYCODE_BACKSLASH
                    || code == KeyEvent.KEYCODE_SPACE;
        }
        return event.isShiftPressed() && (code == KeyEvent.KEYCODE_F12
                || (event.isAltPressed() && code == KeyEvent.KEYCODE_F));
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { pressed.clear(); }

    @Override public void onDestroy() {
        if (connected == this) connected = null;
        pressed.clear();
        super.onDestroy();
    }
}
