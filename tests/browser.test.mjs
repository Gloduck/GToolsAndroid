import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';
import {runBrowserTool} from '../../GTools/frontend/src/shared/browser/index.js';

const source = readFileSync(new URL('../assets/start.js', import.meta.url), 'utf8');

function setup() {
    const calls = [];
    const port = {postMessage(data) { calls.push(JSON.parse(data)); }};
    const window = Object.assign(new EventTarget(), {GToolsEditor: port});
    const navigator = {userActivation: {isActive: true}};
    const events = [];
    window.addEventListener('gtools-browser-change', () => events.push(typeof window.gtoolsBrowser));
    runInNewContext(source, {
        window, navigator, Event, DOMException, guard: 'test', messages: {}, document: {addEventListener() {}},
        installDevice() {}, installFiles() {}, installCapture() {}, installConsole() {},
        installRequests() {}, installPairing() {},
    });
    const reply = (request, value = true, error) => {
        port.onmessage({data: JSON.stringify({id: request.id, value, error, message: error})});
    };
    return {window, calls, navigator, events, reply};
}

test('静默检查不授权，主动连接等待原生确认，失败后可重试', async () => {
    const {window, calls, navigator, events, reply} = setup();
    assert.equal(await window.gtoolsBrowserConnect(false), false);
    navigator.userActivation.isActive = false;
    await assert.rejects(window.gtoolsBrowserConnect(true), {name: 'NotAllowedError'});
    assert.deepEqual(calls, []);
    navigator.userActivation.isActive = true;
    const denied = window.gtoolsBrowserConnect(true);
    assert.equal(window.gtoolsBrowser, undefined);
    reply(calls[0], false, 'NotAllowedError');
    await assert.rejects(denied, {name: 'NotAllowedError'});
    assert.deepEqual(events, []);
    const connected = window.gtoolsBrowserConnect(true);
    reply(calls[1]);
    assert.equal(await connected, true);
    assert.equal(await window.gtoolsBrowserConnect(false), true);
    assert.deepEqual(calls.map(request => request.op), ['browser.connect', 'browser.connect']);
    assert.deepEqual(events, ['function']);
});

test('断开时拒绝待处理截图，重连后旧方法与迟到回复不能影响新连接', async () => {
    const {window, calls, events, reply} = setup();
    const connected = window.gtoolsBrowserConnect(true);
    reply(calls[0]);
    await connected;
    const previous = window.gtoolsBrowser;
    const screenshot = previous('screenshot', {tab_id: 'page'});
    assert.deepEqual(calls[1].args, {action: 'screenshot', tab_id: 'page'});
    previous.disconnectExtension();
    assert.equal(calls[2].op, 'browser.disconnect');
    assert.equal(window.gtoolsBrowser, undefined);
    await assert.rejects(screenshot, {name: 'InvalidStateError'});
    const reconnect = window.gtoolsBrowserConnect(true);
    reply(calls[3]);
    await reconnect;
    previous.disconnectExtension();
    await assert.rejects(previous('close', {tab_id: 'page'}), {name: 'InvalidStateError'});
    const list = window.gtoolsBrowser('list');
    assert.equal(calls[4].args.action, 'list');
    reply(calls[1], 'old');
    reply(calls[2]);
    reply(calls[4], [{tab_id: 'page'}]);
    assert.equal((await list)[0].tab_id, 'page');
    window.dispatchEvent(new Event('pagehide'));
    assert.equal(calls[5].op, 'browser.disconnect');
    assert.deepEqual(events, ['function', 'undefined', 'function', 'undefined']);
});

test('连接等待期间离开文档，不允许迟到的授权重新生效', async () => {
    const {window, calls, events, reply} = setup();
    const connecting = window.gtoolsBrowserConnect(true);
    window.dispatchEvent(new Event('pagehide'));
    reply(calls[0]);
    assert.equal(await connecting, false);
    assert.equal(window.gtoolsBrowser, undefined);
    assert.deepEqual(events, []);
    assert.equal(calls[1].op, 'browser.disconnect');
});

test('网页工具通过同一连接列举已有页、后台新建和显示网页', async () => {
    const {window, calls, reply} = setup();
    const connected = window.gtoolsBrowserConnect(true);
    reply(calls[0]);
    await connected;
    const run = (name, args) => runBrowserTool(name, args, null, [], {call: window.gtoolsBrowser});
    const listed = run('browser_tabs', {action: 'list'});
    assert.deepEqual(calls[1].args, {action: 'list'});
    reply(calls[1], [{tab_id: 'manual'}]);
    assert.equal((await listed).tabs[0].tab_id, 'manual');
    const url = 'https://example.org/';
    const opened = run('browser_open', {url});
    assert.deepEqual(calls[2].args, {action: 'open', url});
    reply(calls[2], {url, tab_id: 'new'});
    const {tab_id} = await opened;
    const shown = run('browser_tabs', {action: 'show', tab_id});
    assert.deepEqual(calls[3].args, {action: 'show', tab_id: 'new'});
    reply(calls[3]);
    await shown;
});

test('应用切换语言后，已连接的浏览器会话保留并使用新提示', async () => {
    const {window, calls, reply, events} = setup();
    const connected = window.gtoolsBrowserConnect(true);
    reply(calls[0]);
    await connected;
    const session = window.gtoolsBrowser;
    const message = 'Browser Assistant disconnected';
    window.dispatchEvent(Object.assign(new Event('gtools-app-language'), {
        detail: {bridge_browser_disconnected: message},
    }));
    assert.equal(window.gtoolsBrowser, session);
    assert.deepEqual(events, ['function']);
    const list = session('list');
    reply(calls[1], [{tab_id: 'existing'}]);
    assert.equal((await list)[0].tab_id, 'existing');
    session.disconnectExtension();
    await assert.rejects(session('list'), {name: 'InvalidStateError', message});
});

test('后台新标签已提交文档但尚未布局时，截图等视口就绪后再取帧', async () => {
    const calls = [];
    const images = [];
    const call = async (op, args) => {
        calls.push(op);
        assert.equal(args.tab_id, 'hidden');
        if (op === 'state') {
            return {url: 'https://example.org/', revision: 1, visible: false, navigating: calls.length === 1};
        }
        assert.equal(args.revision, 1);
        if (op === 'evaluate') return {width: 360, height: 652};
        if (op === 'screenshot') return {width: 720, height: 1304, data: 'png'};
        assert.fail(op);
    };
    const result = await runBrowserTool('browser_screenshot', {tab_id: 'hidden'}, null, images, {call});
    assert.deepEqual(calls, ['state', 'state', 'evaluate', 'screenshot']);
    assert.deepEqual(result.viewport_css, {width: 360, height: 652});
    assert.equal(images.length, 1);
});
