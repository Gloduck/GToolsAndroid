import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {setImmediate as settle, setTimeout as delay} from 'node:timers/promises';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/requests.js', import.meta.url), 'utf8');

function setup(fetch, rejectLog = false) {
    const logs = [];
    const chunks = [];
    const body = (id, field) => chunks.filter(chunk => chunk.id === id && chunk.field === field)
        .map(chunk => chunk.text).join('');
    // 请求或响应副本的读取可能晚于网页消费完成，不限制分片数量或具体时机。
    async function checkBody(id, field, expected) {
        const deadline = Date.now() + 1000;
        while (body(id, field).length < expected.length && Date.now() < deadline) await delay(5);
        const actual = body(id, field);
        assert.equal(actual.length, expected.length, field + ' 长度不匹配');
        assert.equal(actual, expected);
    }
    class XMLHttpRequest extends EventTarget {
        open(method, url) {
            this.method = method;
            this.url = url;
            this.readyState = 1;
            this.status = 0;
            this.requestHeaders = new Headers();
            this.responseType = '';
            this.responseText = '';
            this.statusText = '';
            this.responseURL = '';
        }
        setRequestHeader(name, value) { this.requestHeaders.append(name, value); }
        getAllResponseHeaders() { return this.rawHeaders || ''; }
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
        TextDecoder, TextEncoder, URLSearchParams, FormData, Blob, ArrayBuffer, Uint8Array, DOMException,
        location: new URL('https://editor.example/app/index.html'),
    });
    page.window = page;
    const install = runInNewContext(source + '\ninstallRequests', page);
    install(async (op, data) => {
        if (op === 'request') logs.push(structuredClone(data));
        if (op === 'request.body') chunks.push(structuredClone(data));
        if (rejectLog) throw new Error('日志不可用');
    });
    return {page, logs, chunks, body, checkBody};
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
    assert.ok(logs.at(-1).error?.includes(offline.stack), '断网日志缺少原始异常堆栈');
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
    assert.ok(logs.at(-1).error?.includes(error.stack), '流错误日志缺少原始异常堆栈');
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
    const {page, logs, checkBody} = setup(async () => new Response('<html>错误页</html>', {status: 502}));
    page.document = {baseURI: 'https://cdn.example/other/'};
    const response = await page.fetch('data.json');
    await assert.rejects(response.json(), SyntaxError);
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'done']);
    assert.equal(logs.at(-1).url, 'https://cdn.example/other/data.json');
    assert.equal(logs.at(-1).status, 502);
    await checkBody(logs[0].id, 'responseBody', '<html>错误页</html>');
});

test('Fetch 记录请求与响应头、重定向后的地址及 JSON 原文', async () => {
    const payload = '{"query":"中文"}';
    const raw = '{\n  "result": "通过", "amount": 1.00\n}\n';
    const response = new Response(raw, {
        status: 201, statusText: 'Created',
        headers: {'Content-Type': 'application/json', 'X-Trace': 'trace-123'},
    });
    Object.defineProperty(response, 'url', {value: 'https://api.example/result?id=3'});
    const {page, logs, checkBody} = setup(async () => response);
    const result = await page.fetch('/submit', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Client': 'editor'}, body: payload,
    });
    assert.deepEqual(await result.json(), JSON.parse(raw));
    await settle();
    const start = logs.find(log => log.phase === 'start');
    const headers = logs.find(log => log.phase === 'headers');
    assert.match(start.requestHeaders, /x-client:\s*editor/i);
    assert.match(start.requestHeaders, /content-type:\s*application\/json/i);
    assert.match(headers.responseHeaders, /x-trace:\s*trace-123/i);
    assert.equal(headers.responseUrl, response.url);
    assert.equal(headers.statusText, 'Created');
    await checkBody(start.id, 'requestBody', payload);
    await checkBody(start.id, 'responseBody', raw);
});

test('传入 Request 时网页仍可立即发送正文，日志保留请求头和原始文本', async () => {
    const payload = '第一行\n第二行';
    const request = new Request('https://editor.example/notes', {
        method: 'PUT', headers: new Headers({'X-Note': 'sample'}), body: payload,
    });
    const {page, logs, checkBody} = setup(async input => {
        assert.equal(await input.text(), payload);
        return new Response(null, {status: 204});
    });
    await page.fetch(request);
    const start = logs.find(log => log.phase === 'start');
    assert.match(start.requestHeaders, /x-note:\s*sample/i);
    await checkBody(start.id, 'requestBody', payload);
});

test('复用 XHR 时请求头、响应头和双向正文按本次请求独立记录', async () => {
    const {page, logs, checkBody} = setup();
    const xhr = new page.XMLHttpRequest();
    for (const name of ['first', 'second']) {
        xhr.open('POST', '/upload/' + name);
        xhr.setRequestHeader('X-' + name, 'example');
        xhr.send('send-' + name);
        assert.equal(xhr.requestHeaders.get('X-' + name), 'example');
        xhr.rawHeaders = 'Content-Type: application/json\r\nX-Trace: ' + name + '\r\n';
        xhr.responseURL = 'https://api.example/upload/' + name;
        xhr.statusText = 'Accepted';
        xhr.headers(202);
        xhr.responseText = xhr.response = JSON.stringify({name});
        xhr.readyState = 4;
        xhr.dispatchEvent(new Event('load'));
        xhr.dispatchEvent(new Event('loadend'));
    }
    await settle();
    const starts = logs.filter(log => log.phase === 'start');
    assert.equal(starts.length, 2);
    assert.doesNotMatch(starts[1].requestHeaders, /x-first/i);
    for (const [index, name] of ['first', 'second'].entries()) {
        const start = starts[index];
        const headers = logs.find(log => log.id === start.id && log.phase === 'headers');
        assert.match(start.requestHeaders, new RegExp('x-' + name + ':\\s*example', 'i'));
        assert.match(headers.responseHeaders, new RegExp('x-trace:\\s*' + name, 'i'));
        assert.equal(headers.statusText, 'Accepted');
        assert.equal(headers.responseUrl, 'https://api.example/upload/' + name);
        await checkBody(start.id, 'requestBody', 'send-' + name);
        await checkBody(start.id, 'responseBody', JSON.stringify({name}));
    }
});

test('SSE 逐字节读取时保留跨块的中文和表情，网页读取结果不变', async () => {
    const raw = 'data: 中文🌍\n\ndata: [DONE]\n\n';
    const bytes = new TextEncoder().encode(raw);
    const stream = new ReadableStream({
        start(controller) {
            for (const byte of bytes) controller.enqueue(Uint8Array.of(byte));
            controller.close();
        },
    });
    const {page, logs, checkBody} = setup(async () => new Response(stream, {
        headers: {'Content-Type': 'text/event-stream'},
    }));
    const reader = (await page.fetch('/stream')).body.getReader();
    const received = [];
    for (;;) {
        const {done, value} = await reader.read();
        if (done) break;
        received.push(...value);
    }
    await settle();
    assert.deepEqual(Uint8Array.from(received), bytes);
    await checkBody(logs[0].id, 'responseBody', raw);
});

test('超过 1 MiB 的双向正文分片传输，拼接后内容不缺失也不重复', async () => {
    const payload = '请求:' + 'abc🌍'.repeat(230000);
    const responseText = '响应:' + 'xyz🌍'.repeat(230000);
    const {page, logs, chunks, checkBody} = setup(async () => new Response(responseText));
    const response = await page.fetch('/large', {method: 'POST', body: payload});
    assert.equal(await response.text(), responseText);
    await settle();
    for (const [field, text] of [['requestBody', payload], ['responseBody', responseText]]) {
        await checkBody(logs[0].id, field, text);
        assert.ok(chunks.filter(chunk => chunk.field === field).length > 1);
    }
});

test('记录 Fetch 不会让原生请求重复读取选项的 getter', async () => {
    const reads = {method: 0, headers: 0, body: 0};
    const {page} = setup(async (_, {method, headers, body}) => {
        assert.equal(method, 'POST');
        assert.equal(headers['X-Id'], 'sample');
        assert.equal(body, '正文');
        return new Response(null, {status: 204});
    });
    await page.fetch('/submit', {
        get method() { reads.method++; return 'POST'; },
        get headers() { reads.headers++; return {'X-Id': 'sample'}; },
        get body() { reads.body++; return '正文'; },
    });
    assert.deepEqual(reads, {method: 1, headers: 1, body: 1});
});

test('XHR 的 JSON 响应使用已解析对象，不访问会抛错的 responseText', async () => {
    const {page, logs, body} = setup();
    const xhr = new page.XMLHttpRequest();
    xhr.open('GET', '/details');
    xhr.responseType = 'json';
    let textReads = 0;
    Object.defineProperty(xhr, 'responseText', {
        get() {
            textReads++;
            throw new DOMException('当前响应不是文本', 'InvalidStateError');
        },
    });
    const result = {items: ['示例', 42]};
    let received;
    xhr.addEventListener('load', () => { received = xhr.response; });
    xhr.send();
    xhr.headers(200);
    xhr.response = result;
    xhr.readyState = 4;
    xhr.dispatchEvent(new Event('load'));
    xhr.dispatchEvent(new Event('loadend'));
    await settle();
    assert.equal(textReads, 0);
    assert.equal(received, result);
    assert.deepEqual(JSON.parse(body(logs[0].id, 'responseBody')), result);
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'done']);
});

test('FormData 保留文本字段和二进制文件元数据，不读取文件内容', async () => {
    const form = new FormData();
    form.append('title', '文档附件');
    form.append('attachment', new Blob(['sample-data'], {type: 'application/octet-stream'}), 'demo.bin');
    const file = form.get('attachment');
    // 读取异常可能被日志层捕获，因此单独统计是否触发过读取。
    const reads = [];
    for (const method of ['arrayBuffer', 'stream', 'text', 'slice', 'bytes']) {
        file[method] = () => { reads.push(method); throw new Error('不应读取文件'); };
    }
    const {page, logs, body} = setup(async (_, init) => {
        assert.equal(init.body, form);
        return new Response(null, {status: 204});
    });
    await page.fetch('/upload', {method: 'POST', body: form});
    await settle();
    assert.deepEqual(reads, []);
    const text = body(logs[0].id, 'requestBody');
    for (const value of ['title', '文档附件', 'attachment', file.name, file.type, String(file.size)]) {
        assert.ok(text.includes(value), '表单日志缺少 ' + value);
    }
    assert.doesNotMatch(text, /sample-data/);
});

test('请求头迭代器和字段 getter 只交给浏览器消费一次', async () => {
    let reads = 0;
    const {page} = setup(async (_, init) => {
        assert.equal(new Headers(init.headers).get('X-Name'), 'sample');
        return new Response(null, {status: 204});
    });
    const headers = new Map([['X-Name', 'sample']]).entries();
    await page.fetch('/iterator', {headers});
    await page.fetch('/getter', {headers: {get 'X-Name'() { reads++; return 'sample'; }}});
    assert.equal(reads, 1);
});

test('读取前释放 reader 不影响随后读取整个文本', async () => {
    const {page, logs, checkBody} = setup(async () => new Response('原始内容'));
    const response = await page.fetch('/file');
    response.body.getReader().releaseLock();
    assert.equal(await response.text(), '原始内容');
    await checkBody(logs[0].id, 'responseBody', '原始内容');
});

test('流式上传不会因为记录请求而提前读取', async () => {
    let pulls = 0;
    const stream = new ReadableStream({
        pull(controller) { pulls++; controller.close(); },
    }, {highWaterMark: 0});
    const input = new Request('https://editor.example/upload', {method: 'POST', body: stream, duplex: 'half'});
    const {page} = setup(async () => new Response(null, {status: 204}));
    await page.fetch(input);
    await settle();
    assert.equal(pulls, 0);
    assert.equal(input.body.locked, false);
});

test('页面只查看状态时也保留 JSON 错误原文，不占用网页的响应体', async () => {
    const raw = '{ "reason": "请求失败", "amount": 1.00 }';
    const {page, logs, checkBody} = setup(async () => new Response(raw, {
        status: 422, headers: {'Content-Type': 'application/problem+json; charset=utf-8'},
    }));
    const result = await page.fetch('/status-only');
    assert.equal(result.status, 422);
    await checkBody(logs[0].id, 'responseBody', raw);
    assert.equal(result.bodyUsed, false);
    assert.equal(await result.text(), raw);
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'done']);
});

test('大 JSON 流跟随页面消费，取消后不会有日志副本继续拉取', async () => {
    let pulls = 0;
    let canceled = false;
    const stream = new ReadableStream({
        pull(controller) {
            if (++pulls > 1) controller.close();
            else controller.enqueue(new TextEncoder().encode('{"data":['));
        },
        cancel() { canceled = true; },
    }, {highWaterMark: 0});
    const {page, logs, checkBody} = setup(async () => new Response(stream, {
        headers: {'Content-Type': 'application/json', 'Content-Length': '37500000'},
    }));
    const response = await page.fetch('/image');
    await settle();
    assert.equal(pulls, 0);
    const reader = response.body.getReader();
    await reader.read();
    await reader.cancel();
    assert.ok(canceled);
    await settle();
    assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', 'cancel']);
    await checkBody(logs[0].id, 'responseBody', '{"data":[');
});

for (const [scenario, reason, phase] of [
    ['收到结束消息后主动停止读取', undefined, 'cancel'],
    ['因业务错误停止读取', new Error('解析事件失败'), 'error'],
    ['用户中止请求', new DOMException('已中止', 'AbortError'), 'abort'],
]) {
    test('SSE ' + scenario + '，只记录一次结束并保留已读正文', async () => {
        const text = reason ? 'data: 部分结果\n\n' : 'data: 完整结果\n\ndata: [DONE]\n\n';
        // 服务端尚未关闭连接，页面根据已收到的事件决定何时停止读取。
        const stream = new ReadableStream({
            start(controller) { controller.enqueue(new TextEncoder().encode(text)); },
        });
        const {page, logs, checkBody} = setup(async () => new Response(stream, {
            headers: {'Content-Type': 'text/event-stream'},
        }));
        const reader = (await page.fetch('/stream')).body.getReader();
        const {done, value} = await reader.read();
        assert.equal(done, false);
        assert.equal(new TextDecoder().decode(value), text);
        if (reason === undefined) await reader.cancel();
        else await reader.cancel(reason);
        await reader.closed;
        await settle();
        assert.deepEqual(logs.map(log => log.phase), ['start', 'headers', phase]);
        const end = logs.at(-1);
        assert.equal(end.status, 200);
        assert.equal(end.sse, true);
        if (phase === 'error') assert.ok(end.error?.includes(reason.stack), '缺少业务错误的原始堆栈');
        await checkBody(logs[0].id, 'responseBody', text);
    });
}
