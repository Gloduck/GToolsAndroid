import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import {runInNewContext} from 'node:vm';
import {parseLocalConnection} from '../../GTools/frontend/src/shared/local-executor/client.js';

const source = readFileSync(new URL('../assets/pair.js', import.meta.url), 'utf8');
const local = {url: 'http://127.0.0.1:34567', token: 'temporary_token'};
const remote = 'https://executor.example';

// 模拟 CodeEditorView 的临时连接表单和异步界面更新，连接 JSON 交给真实客户端解析。
function setup({endpoint = '', visible = false, fail = false, pending = false} = {}) {
    const window = new EventTarget();
    const observers = new Set();
    const results = [];
    const submitted = [];
    const stored = [];
    const storage = {setItem: (...args) => stored.push(args)};
    const state = {endpoint, visible, draft: visible ? '用户输入' : '', status: endpoint ? 'connected' : 'disconnected'};
    class MutationObserver {
        constructor(callback) { this.callback = callback; }
        observe() { observers.add(this); }
        disconnect() { observers.delete(this); }
    }
    function update(values) {
        Object.assign(state, values);
        queueMicrotask(() => {
            for (const observer of [...observers]) observer.callback();
        });
    }
    const button = {
        classList: {contains: name => name === 'local-status-' + state.status},
        click: () => update({visible: true}),
    };
    const textarea = new EventTarget();
    textarea.value = state.draft;
    textarea.addEventListener('input', () => { state.draft = textarea.value; });
    textarea.form = {
        requestSubmit() {
            const connection = parseLocalConnection(state.draft);
            submitted.push(connection);
            update({status: 'connecting'});
            if (!pending) queueMicrotask(() => update(fail ? {status: 'disconnected'} :
                {status: 'connected', endpoint: connection.url, draft: ''}));
        },
    };
    const dialog = {
        querySelector(selector) {
            switch (selector) {
                case 'form textarea:not([readonly])': return state.endpoint ? null : textarea;
                case '.workspace-card strong': return state.endpoint ? {textContent: state.endpoint} : null;
                case '.editor-dialog-header > button:only-of-type': return {click: () => update({visible: false, draft: ''})};
                case '.local-executor-content > button:only-of-type':
                    return {click: () => update({status: 'disconnected', endpoint: ''})};
                default: return null;
            }
        },
    };
    const document = {
        body: {}, documentElement: {},
        querySelector(selector) {
            if (selector === '.code-editor-view .local-status-button') return button;
            if (selector === '.local-executor-dialog' && state.visible) return dialog;
            return null;
        },
    };
    Object.assign(window, {document, localStorage: storage, sessionStorage: storage, Event,
        MutationObserver, URL, clearTimeout, setTimeout, queueMicrotask});
    window.window = window;
    const install = runInNewContext(source + '\ninstallPairing', window);
    install(async (op, data) => { results.push([op, structuredClone(data)]); });

    async function send(action, connection = local) {
        const detail = action === 'pair' ? {...connection} : {url: connection.url};
        window.dispatchEvent(Object.assign(new Event('gtools-' + action), {detail}));
        await settle();
        assert.deepEqual(stored, []);
        assert.doesNotMatch(JSON.stringify(results), /temporary_token/);
    }
    return {state, submitted, results, send, update};
}

test('自动配对只提交临时表单，收到断开事件后关闭本机连接', async () => {
    const {state, submitted, results, send} = setup();
    await send('pair');
    assert.deepEqual(submitted, [local]);
    assert.equal(state.endpoint, local.url);
    assert.equal(state.visible, false);
    assert.equal(state.draft, '');
    await send('unpair');
    assert.equal(state.endpoint, '');
    assert.equal(state.visible, false);
    assert.deepEqual(results, [
        ['pair', {url: local.url, status: 'connected'}],
        ['pair', {url: local.url, status: 'disconnected'}],
    ]);
});

test('已有外部连接时不覆盖，断开事件也不会关闭外部连接', async () => {
    const {state, submitted, results, send} = setup({endpoint: remote});
    await send('pair');
    assert.equal(results[0][1].status, 'occupied');
    await send('unpair');
    assert.equal(state.endpoint, remote);
    assert.equal(state.visible, false);
    assert.deepEqual(submitted, []);
});

test('用户正在编辑连接表单时保留未提交内容', async () => {
    const {state, submitted, send} = setup({visible: true});
    await send('pair');
    assert.equal(state.visible, true);
    assert.equal(state.draft, '用户输入');
    assert.deepEqual(submitted, []);
});

test('连接失败后清空临时凭据并回报失败', async () => {
    const {state, submitted, results, send} = setup({fail: true});
    await send('pair');
    assert.deepEqual(submitted, [local]);
    assert.equal(state.endpoint, '');
    assert.equal(state.draft, '');
    assert.deepEqual(results, [['pair', {url: local.url, status: 'failed'}]]);
});

test('等待配对时清空令牌，忽略重复请求和其他地址的断开，取消后不保留迟到的连接', async () => {
    const {state, update, submitted, results, send} = setup({pending: true});
    await send('pair');
    assert.equal(state.status, 'connecting');
    await send('pair');
    await send('unpair', {url: remote});
    assert.deepEqual(submitted, [local]);
    assert.deepEqual(results, []);
    assert.equal(state.draft, '');
    await send('unpair');
    update({endpoint: local.url, status: 'connected'});
    await settle();
    assert.equal(state.endpoint, '');
    assert.equal(state.visible, false);
    assert.deepEqual(results, [['pair', {url: local.url, status: 'disconnected'}]]);
});

test('心跳暂时失败保持配对，用户主动断开后不尝试重连', async () => {
    const {submitted, update, results, send} = setup();
    await send('pair');
    update({status: 'unreachable'});
    await settle();
    assert.equal(results.length, 1);
    update({status: 'disconnected', endpoint: ''});
    await settle();
    assert.deepEqual(results.map(([, data]) => data.status), ['connected', 'disconnected']);
    assert.deepEqual(submitted, [local]);
});

test('用户已切换到其他执行器时，旧配对不能断开新连接', async () => {
    const {state, update, results, send} = setup();
    await send('pair');
    update({endpoint: remote});
    await send('unpair');
    assert.equal(state.endpoint, remote);
    assert.equal(results.at(-1)[1].status, 'occupied');
});

test('拒绝自动配对非回环地址和无效端口', async () => {
    const {state, submitted, send} = setup();
    for (const url of [remote, 'http://127.0.0.1.example:1234', 'http://127.0.0.1:65536']) {
        await send('pair', {...local, url});
    }
    assert.deepEqual(submitted, []);
    assert.equal(state.visible, false);
});
