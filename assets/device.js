function installDevice(call, messages) {
    function requireVisible() {
        if (document.visibilityState !== 'visible') throw new DOMException(messages.bridge_page_hidden, 'NotAllowedError');
    }

    let percent = 100;
    let originalViewport;
    function applyZoom() {
        let viewport = document.querySelector('meta[name="viewport"]');
        if (!viewport) {
            // 启用宽视口后，无声明的页面会按 980px 排版，默认仍应适配手机宽度。
            viewport = document.createElement('meta');
            viewport.name = 'viewport';
            viewport.content = 'width=device-width, initial-scale=1';
            document.head.append(viewport);
        }
        if (percent === 100) {
            if (originalViewport !== undefined) viewport.content = originalViewport;
            originalViewport = undefined;
            return;
        }
        if (originalViewport === undefined) originalViewport = viewport.content;
        // 只设最小宽度，让内核按实际窗口和比例计算布局宽度。
        viewport.content = 'width=1, initial-scale=' + percent / 100;
    }

    // 首次恢复比例可能早于页面的 viewport 声明，等文档解析完成再应用。
    document.addEventListener('DOMContentLoaded', applyZoom, {once: true});
    window.addEventListener('gtools-zoom', ({detail}) => {
        if (percent === detail) return;
        percent = detail;
        if (document.readyState !== 'loading') applyZoom();
    });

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
