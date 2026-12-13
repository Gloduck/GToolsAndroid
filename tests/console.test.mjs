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

function consolePage(bridgeFails = false) {
    const calls = [];
    const logs = [];
    const page = {
        DOMException,
        console: {
            error(...args) {
                calls.push({receiver: this, args});
                return '原始返回值';
            },
            warn() { return '警告'; },
        },
        addEventListener() {},
    };
    const warn = page.console.warn;
    const install = runInNewContext(source + '\ninstallConsole\n//# sourceURL=gtools://editor/startup.js', page);
    install(async (op, args) => {
        logs.push([op, structuredClone(args)]);
        if (bridgeFails) throw new Error('日志不可用');
    });
    assert.equal(page.console.warn, warn);
    return {page, calls, logs};
}

test('console.error 保留原调用和多行消息，并定位到网页的调用位置', () => {
    const {page, calls, logs} = consolePage();
    const filename = 'https://editor.example/a/main.js?version=7#debug';
    const result = runInNewContext('function render() {\n  return console.error("第一行\\n第二行", 42, false);\n}\nrender()', page, {filename});
    assert.equal(result, '原始返回值');
    assert.equal(calls.length, 1);
    assert.equal(calls[0].receiver, page.console);
    assert.deepEqual(calls[0].args, ['第一行\n第二行', 42, false]);
    assert.equal(logs.length, 1);
    const [[operation, info]] = logs;
    assert.equal(operation, 'exception');
    assert.equal(info.console, true);
    assert.deepEqual(Object.keys(info).sort(), ['column', 'console', 'line', 'source', 'stack']);
    assert.equal(info.source, filename);
    assert.equal(info.line, 2);
    assert.ok(info.column > 0);
    assert.match(info.stack, /at render /);
    assert.doesNotMatch(info.stack, /gtools:\/\/editor\/startup\.js/);
});

test('打印多个 Error 时保留各自的完整原始堆栈和另一个脚本的打印位置', () => {
    const {page, logs, calls} = consolePage();
    runInNewContext('this.first = new TypeError("第一处"); this.second = new Error("第二处");',
        page, {filename: 'https://editor.example/origin.js'});
    const first = page.first.stack;
    const second = page.second.stack;
    const filename = 'https://editor.example/reporter.js';
    runInNewContext('console.error("任务失败", first, second)', page, {filename});
    assert.equal(calls[0].args[1], page.first);
    assert.equal(calls[0].args[2], page.second);
    const [[, info]] = logs;
    assert.equal(info.source, filename);
    assert.equal('message' in info, false);
    assert.ok(info.stack.includes(first));
    assert.ok(info.stack.includes(second));
    assert.ok(info.stack.includes(filename));
});

test('原样转交格式与对象，脚本不遍历对象或读取普通对象的 stack 属性', () => {
    const {page, calls, logs} = consolePage();
    let reads = 0;
    const item = new Proxy({get stack() { reads++; }}, {ownKeys() { reads++; return []; }});
    page.console.error('对象 %o', item);
    assert.equal(reads, 0);
    assert.equal(calls[0].args[0], '对象 %o');
    assert.equal(calls[0].args[1], item);
    assert.equal('message' in logs[0][1], false);
});

test('缺少 captureStackTrace 时保留 DOMException 堆栈并定位到调用语句', () => {
    const {page, logs} = consolePage();
    const filename = 'https://editor.example/reporter.js';
    page.exception = new DOMException('读取失败', 'NotReadableError');
    runInNewContext('Error.captureStackTrace = undefined;\nconsole.error(exception)', page, {filename});
    const [[, info]] = logs;
    assert.equal(info.source, filename);
    assert.equal(info.line, 2);
    assert.ok(info.stack.includes(page.exception.stack));
    assert.ok(info.stack.includes(filename));
    assert.doesNotMatch(info.stack, /gtools:\/\/editor\/startup\.js/);
});

test('桥接失败时仍逐次执行原控制台，不影响其返回值或接收对象', async () => {
    const {page, calls, logs} = consolePage(true);
    const receiver = {};
    const original = page.console.error;
    assert.equal(original.call(receiver, '同一条消息'), '原始返回值');
    assert.equal(original.call(receiver, '同一条消息'), '原始返回值');
    await settle();
    assert.equal(calls.length, 2);
    assert.equal(calls[0].receiver, receiver);
    assert.equal(logs.length, 2);
});
