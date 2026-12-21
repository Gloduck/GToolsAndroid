import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const probe = readFileSync(new URL('../assets/runtime.js', import.meta.url), 'utf8');
const start = readFileSync(new URL('../assets/start.js', import.meta.url), 'utf8');

function setup(storage, overrides = {}) {
    const events = {};
    const calls = [];
    const port = {postMessage(data) {
        const {id, op, args} = JSON.parse(data);
        calls.push({op, args});
        port.onmessage({data: JSON.stringify({id, value: true})});
    }};
    const page = {
        GToolsEditor: port, isSecureContext: true, navigator: {storage}, guard: 'test', messages: {},
        addEventListener(name, listener) { events[name] = listener; },
        document: {addEventListener() {}},
        installDevice() {}, installFiles() {}, installCapture() {},
        installRequests() {}, installConsole() {}, installPairing() {},
        ...overrides,
    };
    page.window = page;
    runInNewContext(probe + '\n' + start, page);
    return {calls, async check(detail = 1) {
        await events['gtools-check-runtime']({detail});
        const {op, args} = calls.at(-1);
        assert.equal(op, 'runtime.result');
        assert.equal(args.check, detail);
        return args.result;
    }};
}

test('按需检测，旧内核提供持久化接口也可能缺少 OPFS', async () => {
    const {calls, check} = setup({persist() {}, persisted: async () => false});
    assert.equal(calls.length, 0);
    const {web} = await check();
    assert.equal(web.opfs, 'missing');
    assert.equal(web.persist, true);
    assert.equal(web.persisted, false);
});

test('非安全上下文单独提示，不尝试打开目录', async () => {
    let reads = 0;
    const {check} = setup({getDirectory() { reads++; }}, {isSecureContext: false});
    assert.equal((await check()).web.opfs, 'insecure');
    assert.equal(reads, 0);
});

test('重新检测实际取得目录句柄和持久化状态，无写入和权限申请', async () => {
    let persisted = false;
    const operations = [];
    const {check} = setup({
        async getDirectory() {
            operations.push('getDirectory');
            return {getFileHandle() { operations.push('file'); }};
        },
        async persisted() { operations.push('persisted'); return persisted; },
        async persist() { operations.push('persist'); },
    });
    assert.deepEqual(operations, []);
    const first = await check();
    assert.equal(first.web.opfs, 'available');
    assert.equal(first.web.persisted, false);
    persisted = true;
    const next = await check(2);
    assert.equal(next.web.persisted, true);
    assert.deepEqual(operations, ['getDirectory', 'persisted', 'getDirectory', 'persisted']);
});

test('目录打开异常与缺少接口分开报告，持久化查询异常不覆盖其他结果', async () => {
    const {check} = setup({
        async getDirectory() { throw Object.assign(new Error('denied'), {name: 'SecurityError'}); },
        async persisted() { throw new Error('unavailable'); },
    }, {WebSocket: class {}});
    const {web} = await check();
    assert.equal(web.opfs, 'failed');
    assert.equal(web.error, 'SecurityError');
    assert.equal('persisted' in web, false);
    assert.equal(web.socket, true);
});

test('应用适配接口与 WebView 检测结果分组，检测不触发交互', async () => {
    const unexpected = () => assert.fail('不应调用交互接口');
    const {check} = setup(undefined, {
        navigator: {clipboard: {writeText: unexpected}, wakeLock: {request: unexpected},
            mediaDevices: {getDisplayMedia: unexpected}, serviceWorker: {getRegistration: unexpected}},
        showDirectoryPicker: unexpected, showSaveFilePicker: unexpected,
        CropTarget: {fromElement: unexpected}, indexedDB: {open: unexpected},
        Worker: class {}, BroadcastChannel: class {}, fetch: unexpected, Response, ReadableStream,
        crypto: {subtle: {digest: unexpected}},
    });
    const {web, editor} = await check();
    assert.deepEqual(editor, {folder: true, save: true, preview: true, clipboard: true, wake: true});
    for (const name of ['indexedDB', 'worker', 'stream', 'broadcast', 'digest', 'serviceWorker']) {
        assert.equal(web[name], true, name);
    }
    assert.equal('folder' in web, false);
});
