function installDevice(call) {
    function requireVisible() {
        if (document.visibilityState !== 'visible') throw new DOMException('页面不可见', 'NotAllowedError');
    }

    const clipboard = navigator.clipboard || {};
    const writeText = clipboard.writeText?.bind(clipboard);
    clipboard.writeText = async text => {
        if (writeText) {
            try {
                return await writeText(text);
            } catch (error) {
                // 系统对话框关闭后，前台 WebView 有时仍报告文档未聚焦。
                if (error.name !== 'NotAllowedError') throw error;
            }
        }
        requireVisible();
        await call('copy', {text: String(text)});
    };
    if (!navigator.clipboard) Object.defineProperty(navigator, 'clipboard', {value: clipboard});

    // WebView 的原生常亮接口随系统版本不同。所有请求共用同一个窗口标志。
    const locks = new Set();
    let acquiring;
    class ScreenLock extends EventTarget {
        get type() { return 'screen'; }
        get released() { return !locks.has(this); }
        async release() {
            if (!locks.delete(this)) return;
            const done = !locks.size && call('wake', {enabled: false});
            this.dispatchEvent(new Event('release'));
            await done;
        }
    }
    const wakeLock = {
        async request(type = 'screen') {
            if (type !== 'screen') throw new TypeError('Only screen wake locks are available');
            requireVisible();
            const lock = new ScreenLock();
            if (!locks.size) acquiring = call('wake', {enabled: true});
            locks.add(lock);
            try {
                await acquiring;
                return lock;
            } catch (error) {
                locks.delete(lock);
                throw error;
            }
        }
    };
    Object.defineProperty(navigator, 'wakeLock', {value: wakeLock});
    function releaseAll() {
        for (const lock of locks) lock.release().catch(() => {});
    }
    document.addEventListener('visibilitychange', () => {
        if (document.visibilityState !== 'visible') releaseAll();
    });
    window.addEventListener('pagehide', releaseAll);
}
