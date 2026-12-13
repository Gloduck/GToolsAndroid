import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/requests.js', import.meta.url), 'utf8');

function setup(fetch, rejectLog = false) {
    const logs = [];
    class XMLHttpRequest extends EventTarget {
        open(method, url) {
            this.method = method;
            this.url = url;
            this.readyState = 1;
            this.status = 0;
        }
        send(body) { this.body = body; }
        getResponseHeader() { return 'application/json'; }
        headers(status) {
            this.status = status;
            this.readyState = 2;
            this.dispatchEvent(new Event('readystatechange'));
        }
    }
    const page = Object.assign(new EventTarget(), {
        fetch, XMLHttpRequest, URL, Request, Response, Headers, ReadableStream, performance: {now: () => 0},
        location: new URL('https://editor.example/app/index.html'),
    });
    page.window = page;
    const install = runInNewContext(source + '\ninstallRequests', page);
    install(async (op, data) => {
        if (op === 'request') logs.push(structuredClone(data));
        if (rejectLog) throw new Error('日志不可用');
    });
    return {page, logs};
}

test('Fetch 保留请求、Promise 和响应，记录完整 URL 和自定义方法', async () => {
    const request = new Request('https://api.example:8443/project/docs/file.txt?key=test%20value&v=1#section', {
        method: 'Custom-Method', headers: {Authorization: 'Bearer authExample'}, body: 'bodyExample',
    });
    const response = new Response('responseExample', {status: 201, headers: {'X-Token': 'headerExample'}});
    const result = Promise.resolve(response);
    const {page, logs} = setup(input => {
        assert.equal(input, request);
        return result;
    });
    const promise = page.fetch(request);
    assert.equal(promise, result);
    assert.equal(await promise, response);
    assert.equal(request.bodyUsed, false);
    assert.equal(response.bodyUsed, false);
    assert.equal(await response.text(), 'responseExample');
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'done']);
    assert.equal(logs.at(-1).status, 201);
    for (const log of logs) {
        assert.equal(log.id, logs[0].id);
        assert.equal(log.kind, 'fetch');
        assert.equal(log.method, 'Custom-Method');
        assert.equal(log.url, request.url);
    }
});

test('SSE 到达响应头后不抢读、不锁流，页面读完后才记录完成', async () => {
    let pulls = 0;
    const stream = new ReadableStream({
        pull(controller) {
            pulls++;
            controller.enqueue(new TextEncoder().encode('data: streamExample\n\n'));
            controller.close();
        },
    }, {highWaterMark: 0});
    const response = new Response(stream, {headers: {'Content-Type': 'text/event-stream; charset=utf-8'}});
    const {page, logs} = setup(async () => response);
    const result = await page.fetch('/v1/chat/completions?token=sample', {method: 'POST'});
    await settle();
    assert.equal(pulls, 0);
    assert.equal(result.body.locked, false);
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers']);
    assert.equal(logs.at(-1).sse, true);
    assert.equal(logs.at(-1).url, 'https://editor.example/v1/chat/completions?token=sample');
    const reader = result.body.getReader();
    assert.equal(new TextDecoder().decode((await reader.read()).value), 'data: streamExample\n\n');
    assert.equal((await reader.read()).done, true);
    await settle();
    assert.equal(logs.at(-1).phase, 'done');
});

test('HTTP 错误保留状态和正文，断网时原样抛出异常，即使日志写入失败', async () => {
    const offline = new TypeError('offlineExample');
    const {page, logs} = setup(async url => {
        if (url === '/offline') throw offline;
        return new Response('errorExample', {status: 503});
    }, true);
    const response = await page.fetch('/busy');
    assert.equal(response.status, 503);
    assert.equal(await response.text(), 'errorExample');
    await assert.rejects(page.fetch('/offline'), error => error === offline);
    await settle();
    assert.ok(logs.some(log => log.status === 503));
    assert.equal(logs.at(-1).phase, 'error');
    assert.notEqual(logs.at(-1).id, logs[0].id);
});

test('复用 XHR 时每次请求只记录一次结束，保留网页事件和原始上传数据', async () => {
    const {page, logs} = setup();
    const xhr = new page.XMLHttpRequest();
    const url = 'http://example.test:8080/upload/archive?remotePath=%2Fdemo%2Ffile';
    const events = [];
    for (const event of ['load', 'error', 'abort', 'timeout']) {
        xhr.addEventListener(event, () => events.push(event));
        xhr.open('POST', url);
        xhr.send('uploadBodyExample');
        assert.equal(xhr.url, url);
        assert.equal(xhr.body, 'uploadBodyExample');
        if (event === 'load') xhr.headers(200);
        xhr.dispatchEvent(new Event(event));
        xhr.dispatchEvent(new Event('loadend'));
    }
    await settle();
    assert.deepEqual(events, ['load', 'error', 'abort', 'timeout']);
    assert.deepEqual(logs.map(log => log.phase), [
        'start', 'headers', 'done', 'start', 'error', 'start', 'abort', 'start', 'timeout',
    ]);
    assert.equal(new Set(logs.map(log => log.id)).size, 4);
    assert.equal(logs[2].status, 200);
    assert.ok(logs.every(log => log.kind === 'xhr'));
    assert.ok(logs.every(log => log.url === url));
});

test('忽略本地资源，HTTP 204 无需等待页面读取正文', async () => {
    const {page, logs} = setup(async () => new Response(null, {status: 204}));
    await page.fetch('data:text/plain,localExample');
    await page.fetch('blob:https://editor.example/localExample');
    await settle();
    assert.equal(logs.length, 0);
    const response = await page.fetch('/empty');
    assert.equal(response.body, null);
    await settle();
    assert.equal(logs.at(-1).phase, 'done');
    assert.equal(logs.at(-1).status, 204);
});

test('切换读取者后主动取消响应流，不应记录成断网或正常结束', async () => {
    const response = new Response(new ReadableStream());
    const {page, logs} = setup(async () => response);
    const {body} = await page.fetch('/stream');
    body.getReader().releaseLock();
    const reader = body.getReader();
    await settle();
    assert.equal(logs.at(-1).phase, 'headers');
    await reader.cancel('cancelExample');
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'abort']);
});

test('资源加载失败记录完整地址，忽略非资源错误', () => {
    const {page, logs} = setup();
    page.dispatchEvent(new Event('error'));
    const event = new Event('error');
    Object.defineProperty(event, 'target', {value: {tagName: 'IMG', src: '/assets/logo.png?token=sample'}});
    page.dispatchEvent(event);
    assert.equal(logs.length, 1);
    assert.equal(logs[0].kind, 'resource');
    assert.equal(logs[0].phase, 'error');
    assert.equal(logs[0].url, 'https://editor.example/assets/logo.png?token=sample');
});

test('响应头返回后连接中断，页面仍收到原始流错误', async () => {
    const error = new TypeError('streamExample');
    const stream = new ReadableStream({
        pull(controller) { controller.error(error); },
    }, {highWaterMark: 0});
    const {page, logs} = setup(async () => new Response(stream));
    const response = await page.fetch('/stream');
    const reader = response.body.getReader();
    await assert.rejects(reader.read(), reason => reason === error);
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'error']);
});

test('同一秒内的连续请求均有完整记录，长地址不截断', async () => {
    const {page, logs} = setup(async () => new Response(null, {status: 204}));
    const urls = Array.from({length: 60}, (_, index) =>
        `https://api.example/items/${index}?filter=${'x'.repeat(4096)}`);
    await Promise.all(urls.map(url => page.fetch(url)));
    await settle();
    for (const phase of ['start', 'done']) {
        assert.deepEqual(logs.filter(log => log.phase === phase).map(log => log.url), urls);
    }
});

test('网页解析 JSON 失败仍属于已完成的 HTTP 请求，地址按文档基准解析', async () => {
    const {page, logs} = setup(async () => new Response('<html>错误页</html>', {status: 502}));
    page.document = {baseURI: 'https://cdn.example/other/'};
    const response = await page.fetch('data.json');
    await assert.rejects(response.json(), SyntaxError);
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'done']);
    assert.equal(logs.at(-1).url, 'https://cdn.example/other/data.json');
    assert.equal(logs.at(-1).status, 502);
});
