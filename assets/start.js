// EditorBridge 已在脚本开头核对顶层窗口、配置的来源和路径。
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
        pending.set(id, {resolve, reject});
        try {
            const data = serialize({__proto__: null, guard, id, op, args});
            if (data.length > 1048576) throw new DOMException('请求数据过大', 'QuotaExceededError');
            post(data);
        } catch (error) {
            pending.delete(id);
            reject(error);
        }
    });
}
installDevice(call);
installFiles(call);
installCapture(call);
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
