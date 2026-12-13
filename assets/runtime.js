// 仅检查当前主页面，读取目录句柄和持久化状态，不创建测试文件或申请权限。
async function inspectRuntime() {
    const secure = window.isSecureContext;
    const storage = navigator.storage;
    const web = {
        secure,
        indexedDB: typeof globalThis.indexedDB?.open === 'function',
        worker: typeof Worker === 'function',
        stream: typeof fetch === 'function' && typeof ReadableStream === 'function' &&
            typeof Response === 'function' && 'body' in Response.prototype,
        socket: typeof WebSocket === 'function',
        broadcast: typeof BroadcastChannel === 'function',
        digest: typeof globalThis.crypto?.subtle?.digest === 'function',
        serviceWorker: typeof navigator.serviceWorker?.getRegistration === 'function',
        persist: typeof storage?.persist === 'function',
    };
    if (!secure) {
        web.opfs = 'insecure';
    } else if (typeof storage?.getDirectory !== 'function') {
        web.opfs = 'missing';
    } else {
        try {
            await storage.getDirectory();
            web.opfs = 'available';
        } catch (error) {
            web.opfs = 'failed';
            web.error = error.name;
        }
    }
    if (typeof storage?.persisted === 'function') {
        try {
            web.persisted = await storage.persisted();
        } catch {
            // 持久化状态与目录能否打开是两项独立的检测。
        }
    }
    // 以下接口在编辑器中由 APK 补充，不能作为内核原生支持的依据。
    const editor = {
        folder: typeof globalThis.showDirectoryPicker === 'function',
        save: typeof globalThis.showSaveFilePicker === 'function',
        preview: typeof globalThis.CropTarget?.fromElement === 'function' &&
            typeof navigator.mediaDevices?.getDisplayMedia === 'function',
        clipboard: typeof navigator.clipboard?.writeText === 'function',
        wake: typeof navigator.wakeLock?.request === 'function',
    };
    return {web, editor};
}
