import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/userscripts.js', import.meta.url), 'utf8');

function inject(scripts, url = 'https://example.org/news/item', frame = false) {
    const document = Object.assign(new EventTarget(), {readyState: 'loading'});
    document.createElement = tagName => ({tagName});
    class MutationObserver {
        constructor(callback) { this.callback = callback; }
        observe(node) { node.addEventListener('mutation', this.callback); }
        disconnect() { document.removeEventListener('mutation', this.callback); }
    }
    const page = {document, location: new URL(url), URL, console, setTimeout, clearTimeout, MutationObserver};
    const events = new EventTarget();
    page.addEventListener = events.addEventListener.bind(events);
    page.window = page.self = page;
    page.top = frame ? {} : page;
    const messages = [];
    const start = runInNewContext(source, page);
    const replies = {};
    for (const {id, ...options} of scripts) {
        const bridge = {postMessage(data) {
            const [guard, json] = data.split('\n');
            messages.push({guard, ...JSON.parse(json)});
        }};
        replies[id] = reply => bridge.onmessage({data: JSON.stringify(reply)});
        start({
            guard: id, name: id, version: '1', matches: [], includes: [], excludes: [], noFrames: false,
            runAt: 'document-start', grants: [], bindings: {}, values: null, revision: 0, ...options,
        }, bridge);
    }
    return {document, messages, replies, events};
}

test('匹配主域和子域，包含规则可以补充地址，排除规则优先', () => {
    const calls = [];
    const script = {
        id: 'news', matches: ['*://*.example.org/news/*'], includes: ['https://other.test/feed/*'],
        excludes: ['*://*/news/private/*'], noFrames: true, run: () => calls.push('news'),
    };
    inject([script]);
    inject([script], 'https://m.example.org/news/123?q=1');
    inject([script], 'https://other.test/feed/1');
    assert.equal(calls.length, 3);
    inject([script], 'https://example.org/news/private/item');
    inject([script], 'https://notexample.org/news/1');
    inject([script], 'https://example.org/other/');
    inject([script], undefined, true);
    assert.equal(calls.length, 3);
});

test('局域网 HTTP 网页按协议和端口匹配用户脚本', () => {
    const calls = [];
    const script = {id: 'lan', matches: ['http://192.168.1.10:8080/*'], run: () => calls.push('lan')};
    inject([script], 'http://192.168.1.10:8080/page');
    inject([script], 'https://192.168.1.10:8080/page');
    inject([script], 'http://192.168.1.10:8081/page');
    assert.deepEqual(calls, ['lan']);
});

test('按文档阶段执行，加载完成后不会重复注入', async () => {
    const calls = [];
    const {document} = inject(['document-start', 'document-end', 'document-idle'].map(runAt => ({
        id: runAt, runAt, run: () => calls.push(runAt),
    })));
    assert.deepEqual(calls, ['document-start']);
    document.readyState = 'interactive';
    document.dispatchEvent(new Event('DOMContentLoaded'));
    assert.deepEqual(calls, ['document-start', 'document-end']);
    document.readyState = 'complete';
    document.dispatchEvent(new Event('load'));
    await new Promise(resolve => setTimeout(resolve, 0));
    assert.deepEqual(calls, ['document-start', 'document-end', 'document-idle']);
});

test('文档启动阶段先返回样式节点，根节点出现后只挂载一次', () => {
    let style;
    const {document} = inject([{
        id: 'theme', grants: ['GM_addStyle'],
        run(api) { style = api.GM_addStyle('body { color: red }'); },
    }]);
    assert.deepEqual(style, {tagName: 'style', textContent: 'body { color: red }'});
    const nodes = [];
    document.documentElement = {appendChild: node => nodes.push(node)};
    document.dispatchEvent(new Event('mutation'));
    document.dispatchEvent(new Event('mutation'));
    assert.equal(nodes.length, 1);
    assert.equal(nodes[0], style);
});

test('同名键按脚本隔离，读写立刻生效，删除后返回默认值', () => {
    const values = [];
    const {messages} = inject([
        {
            id: 'one', values: {count: 0},
            bindings: {GM_getValue: 'get', GM_setValue: 'set', GM_listValues: 'list', GM_deleteValue: 'delete'},
            grants: ['GM_getValue', 'GM_setValue', 'GM_listValues', 'GM_deleteValue'],
            run(api) {
                values.push(api.GM_getValue('count', 1));
                api.GM_setValue('count', 2);
                values.push(api.GM_getValue('count'), [...api.GM_listValues()]);
                api.GM_deleteValue('count');
                values.push(api.GM_getValue('count', 3));
            },
        },
        {
            id: 'two', bindings: {GM_getValue: 'get'}, grants: ['GM_getValue'], values: {count: 4},
            run(api) { values.push(api.GM_getValue('count')); },
        },
    ]);
    assert.deepEqual(values, [0, 2, ['count'], 3, 4]);
    assert.deepEqual(messages.filter(item => item.op === 'set' || item.op === 'delete'), [
        {guard: 'one', op: 'set', id: 1, key: 'count', value: 2},
        {guard: 'one', op: 'delete', id: 2, key: 'count'},
    ]);
});

test('菜单命令按脚本回调，注销后不再执行', () => {
    const calls = [];
    const {messages, replies} = inject(['one', 'two'].map(id => ({
        id, grants: ['GM_registerMenuCommand', 'GM_unregisterMenuCommand'],
        run(api) {
            const command = api.GM_registerMenuCommand('切换', () => {
                calls.push(id);
                api.GM_unregisterMenuCommand(command);
            });
        },
    })));
    const menu = messages.find(item => item.guard === 'two' && item.items.length);
    const command = menu.items[0].id;
    replies.two({command});
    assert.deepEqual(messages.at(-1), {guard: 'two', op: 'menu', items: []});
    replies.two({command});
    assert.deepEqual(calls, ['two']);
});

test('请求支持相对地址、JSON 回调和 Promise，取消后忽略迟到响应', async () => {
    const calls = [];
    let handle, pending;
    const {messages, replies} = inject([{
        id: 'net', bindings: {GM_xmlhttpRequest: 'request', 'GM.xmlHttpRequest': 'request'}, grants: ['GM_xmlhttpRequest', 'GM.xmlHttpRequest'],
        run(api) {
            api.GM_xmlhttpRequest({url: './data', responseType: 'json', onload: e => calls.push(e.response.value)});
            pending = api.GM.xmlHttpRequest({url: '/other', anonymous: true});
            handle = api.GM_xmlhttpRequest({url: '/last', onabort: () => calls.push('abort'), onload: () => calls.push('late')});
        },
    }]);
    const [data, other, last] = messages.filter(item => item.op === 'request');
    assert.equal(data.url, 'https://example.org/news/data');
    assert.equal(other.anonymous, true);
    handle.abort();
    assert.deepEqual(messages.at(-1), {guard: 'net', op: 'abort', id: last.id});
    for (const {id} of [last, other, data]) replies.net({id, event: 'load', responseText: '{"value":42}'});
    assert.equal((await pending).response, '{"value":42}');
    assert.deepEqual(calls, ['abort', 42]);
});

test('仅暴露声明的接口，Cookie 操作沿用脚本的匹配和排除规则', async () => {
    let basic, api;
    const {messages} = inject([
        {id: 'plain', run(value) { basic = value; }},
        {
            id: 'scoped', bindings: {'GM.cookie': 'cookie'}, grants: ['GM.cookie'], matches: ['https://example.org/news/*'],
            excludes: ['*/private/*'], run(value) { api = value; },
        },
    ]);
    assert.equal(basic.GM_cookie, undefined);
    assert.equal(basic.GM.cookie, undefined);
    assert.equal(basic.GM_setClipboard, undefined);
    assert.equal(basic.GM.setClipboard, undefined);
    assert.equal(api.GM_cookie, undefined);
    for (const url of ['https://other.test/news/1', '/news/private/1', '/shop/1']) {
        await assert.rejects(api.GM.cookie.list({url}), /outside script scope/);
    }
    await assert.rejects(api.GM.cookie.list({path: '/news/private/'}), /outside script scope/);
    assert.equal(messages.some(item => item.op === 'cookie'), false);
});

test('Cookie 和剪贴板支持回调及 Promise，结果按请求编号返回', async () => {
    let api;
    const {messages, replies} = inject([{
        bindings: {GM_cookie: 'cookie', 'GM.cookie': 'cookie', GM_setClipboard: 'clipboard', 'GM.setClipboard': 'clipboard'},
        id: 'tools', grants: ['GM_cookie', 'GM.cookie', 'GM_setClipboard', 'GM.setClipboard'],
        run(value) { api = value; },
    }]);
    const item = {name: 'theme', value: 'dark'};
    const list = new Promise(resolve => api.GM_cookie.list({}, (items, error) => resolve([items[0]?.value, error])));
    const save = api.GM.cookie.set(item);
    const remove = new Promise(resolve => api.GM_cookie.delete({name: 'theme'}, resolve));
    const copied = new Promise(resolve => api.GM_setClipboard('sample', 'text', resolve));
    const failed = api.GM.setClipboard('another');
    const [read, write, del, copy, other] = messages.filter(m => m.op !== 'menu');
    assert.deepEqual([read.operation, write.operation, del.operation], ['list', 'set', 'delete']);
    assert.equal(read.url, 'https://example.org/news/item');
    assert.deepEqual(write.details, item);
    assert.deepEqual([copy.op, copy.text, other.text], ['clipboard', 'sample', 'another']);
    replies.tools({id: other.id, error: 'unavailable'});
    replies.tools({id: copy.id});
    replies.tools({id: del.id, error: 'missing'});
    replies.tools({id: write.id, value: true});
    replies.tools({id: read.id, value: [item]});
    await assert.rejects(failed, /unavailable/);
    await copied;
    assert.equal(await remove, 'missing');
    assert.equal(await save, true);
    assert.deepEqual(await list, ['dark', null]);
});

test('原生接口由下发的绑定决定，网页接口仍按声明提供', () => {
    let script;
    const {messages} = inject([{
        id: 'local', grants: ['GM_setValue', 'GM.cookie', 'GM_log', 'GM.log'],
        run(api) { script = api; },
    }]);
    assert.equal(script.GM_setValue, undefined);
    assert.equal(script.GM.cookie, undefined);
    assert.equal(typeof script.GM_log, 'function');
    assert.equal(typeof script.GM.log, 'function');
    assert.deepEqual(messages.map(m => m.op), ['menu']);
});

function storageTab() {
    let api;
    const bindings = {GM_getValue: 'get', GM_listValues: 'list', 'GM.setValue': 'set', 'GM.deleteValue': 'delete'};
    const {messages, replies, events} = inject([{
        id: 'sync', grants: Object.keys(bindings), bindings, values: {theme: 'light'}, revision: 3,
        run(value) { api = value; },
    }]);
    return {api, messages, events, reply: replies.sync};
}

test('同一脚本的标签页接收增量，区分 null 和删除，不回写通知', async () => {
    const a = storageTab();
    const b = storageTab();
    const deliver = async write => {
        const {id, key, value} = a.messages.at(-1);
        b.reply({change: {key, value}});
        a.reply({id});
        await write;
    };
    assert.deepEqual(b.messages[0], {guard: 'sync', op: 'subscribe', revision: 3});
    await deliver(a.api.GM.setValue('theme', 'dark'));
    assert.equal(b.api.GM_getValue('theme'), 'dark');
    await deliver(a.api.GM.setValue('theme', null));
    assert.equal(b.api.GM_getValue('theme', 'fallback'), null);
    await deliver(a.api.GM.deleteValue('theme'));
    assert.equal(b.api.GM_getValue('theme', 'fallback'), 'fallback');
    assert.deepEqual([...b.api.GM_listValues()], []);
    assert.deepEqual(b.messages.map(m => m.op), ['subscribe', 'menu']);
});

test('连续写入只由最后一次确认解除保护，订阅补发不覆盖本地修改', async () => {
    const {api, messages, reply} = storageTab();
    const first = api.GM.setValue('theme', 'dark');
    const one = messages.at(-1).id;
    const second = api.GM.setValue('theme', 'blue');
    const two = messages.at(-1).id;
    reply({snapshot: {theme: 'light', count: 2}});
    assert.equal(api.GM_getValue('count'), 2);
    reply({id: one});
    await first;
    reply({change: {key: 'theme', value: 'red'}});
    assert.equal(api.GM_getValue('theme'), 'blue');
    reply({id: two});
    await second;
    reply({change: {key: 'theme', value: 'green'}});
    assert.equal(api.GM_getValue('theme'), 'green');
});

test('离开时退订，从页面缓存恢复后获取最新配置并移除已删除键', () => {
    const {events, messages, api, reply} = storageTab();
    events.dispatchEvent(new Event('pageshow'));
    assert.equal(messages.filter(m => m.op === 'subscribe').length, 1);
    events.dispatchEvent(new Event('pagehide'));
    assert.equal(messages.at(-1).op, 'unsubscribe');
    events.dispatchEvent(Object.assign(new Event('pageshow'), {persisted: true}));
    assert.deepEqual(messages.at(-2), {guard: 'sync', op: 'subscribe', revision: -1});
    assert.equal(messages.at(-1).op, 'menu');
    reply({snapshot: {language: 'zh'}});
    assert.deepEqual([...api.GM_listValues()], ['language']);
});

test('无存储授权的页面从缓存恢复时重新关联原菜单，无需重新运行脚本', () => {
    let starts = 0;
    const {events, messages} = inject([{
        id: 'menu', grants: ['GM_registerMenuCommand'],
        run(api) {
            starts++;
            api.GM_registerMenuCommand('设置', () => {});
        },
    }]);
    const original = messages.at(-1);
    events.dispatchEvent(new Event('pagehide'));
    events.dispatchEvent(Object.assign(new Event('pageshow'), {persisted: true}));
    assert.equal(starts, 1);
    assert.deepEqual(messages.at(-1), original);
    assert.deepEqual(messages.map(m => m.op), ['menu', 'menu', 'menu']);
});
