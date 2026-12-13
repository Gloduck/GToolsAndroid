import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/console.js', import.meta.url), 'utf8');

function setup(fail = false) {
    const logs = [];
    const listeners = {};
    const page = {performance: {now: () => 0}, addEventListener: (type, listener) => { listeners[type] = listener; }};
    const install = runInNewContext(source + '\ninstallConsole', page);
    install(async (operation, args) => {
        logs.push([operation, structuredClone(args)]);
        if (fail) throw new Error('日志不可用');
    });
    return {logs, ...listeners};
}

test('脚本异常保留多行消息、完整来源和堆栈，资源错误由网络页处理', () => {
    const {logs, error} = setup();
    const source = 'https://editor.example/app/assets/main.js?key=test#section';
    const message = 'TypeError: fetch failed https://api.example/docs?id=123\nAuthorization: Bearer sample';
    const stack = message + '\n    at load (' + source + ':13:7)\n    at render (https://editor.example/app.js:20:4)';
    error({target: {tagName: 'SCRIPT', src: '/missing.js'}});
    error({filename: source, lineno: 13, colno: 7, message, error: {stack}});
    assert.deepEqual(logs, [['exception', {rejected: false, message, source, line: 13, column: 7, stack}]]);
});

test('Promise 错误提取首帧完整位置，保留所有调用帧和换行', () => {
    const {logs, unhandledrejection} = setup();
    const source = 'https://api.example:8443/project/file.mjs?token=sample';
    const message = 'Failed to fetch\nHTTP 403';
    const stack = `TypeError: ${message}\n    at load (${source}:102:3)` +
        '\n    at run (https://editor.example/scripts/run.js:9:2)'.repeat(150);
    unhandledrejection({reason: {name: 'TypeError', message, stack}});
    assert.deepEqual(logs, [['exception', {
        rejected: true, message: 'TypeError: ' + message, source, line: 102, column: 3, stack,
    }]]);
});

test('字符串拒绝原因原样保留，含循环引用的对象保留消息', () => {
    const {logs, unhandledrejection} = setup();
    const message = 'HTTP 403\n{"code":"sample"}';
    const detail = {code: 403, detail: {url: 'https://api.example/v1?key=test'}};
    unhandledrejection({reason: message});
    unhandledrejection({reason: detail});
    assert.equal(logs[0][1].message, message);
    assert.deepEqual(JSON.parse(logs[1][1].message), detail);
    const circular = {message: '连接异常'};
    circular.self = circular;
    unhandledrejection({reason: circular});
    assert.equal(logs[2][1].message, circular.message);
});

test('同一秒内的长消息均完整上报，日志写入失败不会触发额外拒绝', async () => {
    const {logs, unhandledrejection} = setup(true);
    const messages = Array.from({length: 30}, (_, index) => index + '断开连接\n'.repeat(1000));
    for (const reason of messages) unhandledrejection({reason});
    await settle();
    assert.deepEqual(logs.map(([, args]) => args.message), messages);
});
