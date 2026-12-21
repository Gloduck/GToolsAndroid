// EditorBridge 已在脚本开头核对顶层窗口、配置的来源和路径。
// 仅更新兼容脚本自身的提示，不改网页的语言或内容。
window.addEventListener('gtools-app-language', event => Object.assign(messages, event.detail));
const port = window.GToolsEditor;
const post = port.postMessage.bind(port);
const serialize = JSON.stringify;
const pending = new Map();
let sequence = 0;
port.onmessage = event => {
    const {id, value, error, message} = JSON.parse(event.data);
    const request = pending.get(id);
    if (!request) return;
    pending.delete(id);
    if (error) request.reject(new DOMException(message, error));
    else request.resolve(value);
};
function call(op, args = {}) {
    return new Promise((resolve, reject) => {
        const id = ++sequence;
        pending.set(id, {op, resolve, reject});
        try {
            const data = serialize({__proto__: null, guard, id, op, args});
            if (data.length > 1048576) throw new DOMException(messages.bridge_request_too_large, 'QuotaExceededError');
            post(data);
        } catch (error) {
            pending.delete(id);
            reject(error);
        }
    });
}
// 只有用户主动连接后才提供操作接口，切换文档时撤销整次连接。
let browserSession;
function browserDisconnected() {
    return new DOMException(messages.bridge_browser_disconnected, 'InvalidStateError');
}
function disconnectBrowser() {
    if (!browserSession) return;
    browserSession = null;
    for (const [id, request] of pending) {
        if (request.op !== 'browser' && request.op !== 'browser.connect') continue;
        pending.delete(id);
        request.reject(browserDisconnected());
    }
    call('browser.disconnect').catch(() => {});
    if (window.gtoolsBrowser) {
        delete window.gtoolsBrowser;
        window.dispatchEvent(new Event('gtools-browser-change'));
    }
}

Object.defineProperty(window, 'gtoolsBrowserConnect', {value: async interactive => {
    if (window.gtoolsBrowser) return true;
    if (interactive !== true || browserSession) return false;
    if (!navigator.userActivation?.isActive) throw new DOMException(messages.bridge_browser_click_connect, 'NotAllowedError');
    const session = (action, args = {}) => {
        if (browserSession !== session) return Promise.reject(browserDisconnected());
        return call('browser', {...args, action});
    };
    browserSession = session;
    try {
        await call('browser.connect');
    } catch (error) {
        if (browserSession !== session) return false;
        browserSession = null;
        throw error;
    }
    if (browserSession !== session) return false;
    session.disconnectExtension = () => {
        if (browserSession === session) disconnectBrowser();
    };
    window.gtoolsBrowser = session;
    window.dispatchEvent(new Event('gtools-browser-change'));
    return true;
}});
window.addEventListener('pagehide', disconnectBrowser);

installDevice(call, messages);
installFiles(call, messages);
installCapture(call, messages);
installConsole(call);
installRequests(call);
installPairing(call);
window.addEventListener('gtools-check-runtime', async event => {
    let result;
    try {
        result = await inspectRuntime();
    } catch {
        result = null;
    }
    await call('runtime.result', {check: event.detail, result});
});
// 清理当前站点的离线资源，不碰 IndexedDB、OPFS、Cookie 和网页设置。
window.addEventListener('gtools-clear-resources', async () => {
    let cleared = false;
    try {
        const worker = await navigator.serviceWorker?.getRegistration(location.href);
        if (worker) await worker.unregister();
        if (globalThis.caches) {
            const names = await caches.keys();
            await Promise.all(names.map(name => caches.delete(name)));
        }
        cleared = true;
    } catch {
        // 原生端将提示缓存未完全清除，仍尝试通过网络重新加载。
    }
    await call('reload.done', {cleared});
});
function attachEditor(root) {
    const style = document.createElement('style');
    style.textContent = landscapeCss;
    document.head.append(style);
    installTasks(call, root);

    // 侧栏开合与拖动也会改变根组件的 class，只有配色变化才重绘原生安全区。
    let lastLeft, lastRight;
    const updateEdges = () => {
        const css = getComputedStyle(root);
        const left = css.getPropertyValue('--activity').trim();
        const right = css.getPropertyValue('--editor').trim();
        if (left === lastLeft && right === lastRight) return;
        if (![left, right].every(color => /^#[0-9a-f]{6}$/i.test(color))) return;
        lastLeft = left;
        lastRight = right;
        call('edges', {left: parseInt(left.slice(1), 16), right: parseInt(right.slice(1), 16)});
    };
    new MutationObserver(updateEdges).observe(root, {attributes: true, attributeFilter: ['class']});
    updateEdges();
}

document.addEventListener('DOMContentLoaded', () => {
    // 仅在编辑器路由尚未挂载时短暂观察页面。
    const findEditor = () => document.querySelector('.code-editor-view');
    const root = findEditor();
    if (root) return attachEditor(root);
    const mounted = new MutationObserver(() => {
        const editor = findEditor();
        if (!editor) return;
        mounted.disconnect();
        clearTimeout(timeout);
        attachEditor(editor);
    });
    const timeout = setTimeout(() => mounted.disconnect(), 30000);
    mounted.observe(document.body, {childList: true, subtree: true});
}, {once: true});
