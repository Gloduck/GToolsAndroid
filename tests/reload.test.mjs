import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/start.js', import.meta.url), 'utf8');

function setup(fail, environment = {}) {
    const events = {};
    const calls = [];
    const port = {postMessage(data) {
        const {id, op, args} = JSON.parse(data);
        calls.push([op, args]);
        port.onmessage({data: JSON.stringify({id, value: true})});
    }};
    const window = {GToolsEditor: port, addEventListener(name, listener) { events[name] = listener; }};
    const caches = {
        async keys() { return ['shell', 'runtime']; },
        async delete(name) {
            if (fail) throw new Error('storage unavailable');
            calls.push(name);
        },
    };
    const serviceWorker = {async getRegistration() {
        return {async unregister() { calls.push('unregistered'); }};
    }};
    runInNewContext(source, {
        window, navigator: {serviceWorker},
        caches, location: {href: 'https://editor.example/app'}, guard: 'test', messages: {},
        installDevice() {}, installFiles() {}, installCapture() {},
        installRequests() {}, installConsole() {}, installPairing() {}, installTasks() {},
        ...environment,
        document: {addEventListener: window.addEventListener, ...environment.document},
    });
    return {calls, reload: events['gtools-clear-resources'], ready: events.DOMContentLoaded};
}

test('只在请求强制重载后释放当前网页的离线缓存，并等待清理完成', async () => {
    const {calls, reload} = setup(false);
    assert.deepEqual(calls, []);
    await reload();
    assert.deepEqual(calls, ['unregistered', 'shell', 'runtime', ['reload.done', {cleared: true}]]);
});

test('离线缓存清理失败时通知原生端，不假报成功', async () => {
    const {calls, reload} = setup(true);
    await reload();
    assert.deepEqual(calls.at(-1), ['reload.done', {cleared: false}]);
});

for (const delayed of [false, true]) {
    test(`编辑器${delayed ? '异步' : '直接'}挂载后，仅在主题色改变时更新窗口边缘`, () => {
        const colors = {'--activity': '#181818', '--editor': '#1e1e1e'};
        const editor = {};
        const observers = new Map();
        let mounted = !delayed;
        const document = {
            body: {}, head: {append() {}}, createElement: () => ({}),
            querySelector: () => mounted ? editor : null,
        };
        class MutationObserver {
            constructor(callback) { this.callback = callback; }
            observe(node) { this.node = node; observers.set(node, this.callback); }
            disconnect() { observers.delete(this.node); }
        }
        const {calls, ready} = setup(false, {
            document, MutationObserver, landscapeCss: '', setTimeout, clearTimeout,
            getComputedStyle: () => ({getPropertyValue: name => colors[name]}),
        });
        ready();
        if (delayed) {
            assert.deepEqual(calls, []);
            mounted = true;
            observers.get(document.body)();
        }
        assert.equal(observers.has(document.body), false);
        observers.get(editor)();
        colors['--editor'] = '#ffffff';
        observers.get(editor)();
        assert.deepEqual(calls, [
            ['edges', {left: 0x181818, right: 0x1e1e1e}],
            ['edges', {left: 0x181818, right: 0xffffff}],
        ]);
    });
}
