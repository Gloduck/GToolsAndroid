// 仅观察编辑器主页面发出的 HTTP(S) 请求。
function installRequests(call) {
    const now = performance.now.bind(performance);
    const isEventStream = type => /^text\/event-stream\b/i.test(type || '');
    let nextId = 0;

    function describe(kind, method, input) {
        try {
            if (typeof input !== 'string' && !(input instanceof URL)) return null;
            const url = new URL(input, globalThis.document?.baseURI || globalThis.location?.href);
            if (url.protocol !== 'https:' && url.protocol !== 'http:') return null;
            return {kind, method: String(method), url: url.href};
        } catch {
            return null;
        }
    }

    function begin(info) {
        if (!info) return null;
        const start = now();
        const id = ++nextId;
        let finished = false;
        let status = 0;
        let sse = false;
        function report(phase, code, streaming) {
            if (finished) return;
            if (phase !== 'start' && phase !== 'headers') finished = true;
            if (code) status = code;
            if (streaming) sse = true;
            const elapsed = Math.round(now() - start);
            call('request', {id, ...info, phase, status, sse, elapsed}).catch(() => {});
        }
        report(info.kind === 'resource' ? 'error' : 'start');
        return report;
    }

    function failure(error) {
        if (error?.name === 'AbortError') return 'abort';
        if (error?.name === 'TimeoutError') return 'timeout';
        return 'error';
    }

    // 只观察实际调用过的方法，保留原对象和原 Promise，不克隆响应、不主动读取或锁定流。
    function after(target, name, observe) {
        const original = target[name];
        if (typeof original !== 'function' || !Object.isExtensible(target)) return;
        Object.defineProperty(target, name, {
            configurable: true, writable: true,
            value: function (...args) {
                const result = original.apply(this, args);
                if (this === target) {
                    try { observe(result); } catch { /* 不干预调用方 */ }
                }
                return result;
            },
        });
    }

    function responseReceived(response, report) {
        report('headers', response.status, isEventStream(response.headers?.get('content-type')));
        if (!response.body) return report('done');
        const done = () => report('done');
        const failed = error => report(failure(error));
        const cancelled = () => report('abort');
        function watch(stream) {
            after(stream, 'getReader', reader => {
                after(reader, 'cancel', cancelled);
                // 主动释放读取锁并不代表流出错，下一位读取者仍可继续消费。
                let released = false;
                after(reader, 'releaseLock', () => { released = true; });
                reader.closed.then(done, error => { if (!released) failed(error); });
            });
            after(stream, 'cancel', cancelled);
            after(stream, 'pipeTo', promise => promise.then(done, failed));
            after(stream, 'pipeThrough', watch);
        }
        watch(response.body);
        for (const method of ['text', 'json', 'blob', 'bytes', 'arrayBuffer', 'formData']) {
            after(response, method, promise => promise.then(done, error => {
                if (error?.name === 'SyntaxError') done();
                else failed(error);
            }));
        }
    }

    const fetch = globalThis.fetch;
    if (fetch) globalThis.fetch = function (input, init) {
        const promise = fetch.apply(this, arguments);
        try {
            const request = globalThis.Request && input instanceof Request ? input : null;
            // 不重复触发 RequestInit 中的自定义 getter。
            const method = init && Object.getOwnPropertyDescriptor(init, 'method')?.value;
            const report = begin(describe('fetch', method ?? request?.method ?? 'GET', request?.url ?? input));
            if (report) promise.then(
                response => responseReceived(response, report),
                error => report(failure(error)),
            ).catch(() => {});
        } catch { /* 观测失败时仍返回原 Promise */ }
        return promise;
    };

    const xhr = globalThis.XMLHttpRequest?.prototype;
    if (xhr) {
        const requests = new WeakMap();
        const {open, send} = xhr;
        xhr.open = function (method, url) {
            const result = open.apply(this, arguments);
            requests.get(this)?.finish?.('abort');
            requests.set(this, {info: describe('xhr', method, url)});
            return result;
        };
        xhr.send = function () {
            const request = requests.get(this);
            const report = request && !request.finish && begin(request.info);
            if (!report) return send.apply(this, arguments);
            const events = ['readystatechange', 'load', 'error', 'abort', 'timeout', 'loadend'];
            const finish = phase => {
                for (const event of events) this.removeEventListener(event, changed, true);
                requests.delete(this);
                report(phase, this.status);
            };
            const changed = event => {
                if (event.type === 'readystatechange') {
                    if (this.readyState === 2) {
                        report('headers', this.status, isEventStream(this.getResponseHeader?.('content-type')));
                    }
                } else if (event.type === 'load' || event.type === 'loadend') {
                    finish(this.status ? 'done' : 'error');
                } else {
                    finish(event.type);
                }
            };
            request.finish = finish;
            for (const event of events) this.addEventListener(event, changed, true);
            try {
                return send.apply(this, arguments);
            } catch (error) {
                finish(failure(error));
                throw error;
            }
        };
    }

    globalThis.addEventListener?.('error', event => {
        const element = event.target;
        if (!['IMG', 'LINK', 'SCRIPT', 'VIDEO', 'AUDIO', 'SOURCE'].includes(element?.tagName)) return;
        const url = element.currentSrc || element.src || element.href;
        if (url) begin(describe('resource', 'GET', url));
    }, true);
}
