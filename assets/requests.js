// 仅观察编辑器主页面发出的 HTTP(S) 请求。
function installRequests(call) {
    const now = performance.now.bind(performance);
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

    function headersText(headers) {
        return Array.from(headers, ([name, value]) => name + ': ' + value).join('\n');
    }

    function begin(info, requestHeaders) {
        const start = now();
        const id = ++nextId;
        let finished = false;
        let status = 0;
        let sse = false;
        function report(phase, fields = {}) {
            if (finished) return;
            if (phase !== 'start' && phase !== 'headers') finished = true;
            const elapsed = Math.round(now() - start);
            call('request', {id, ...info, phase, status, sse, elapsed, ...fields}).catch(() => {});
        }
        function headers(code, statusText, responseUrl, responseHeaders, type) {
            status = code;
            sse = /^text\/event-stream\b/i.test(type);
            report('headers', {statusText, responseUrl, responseHeaders});
        }
        function end(phase, error, code) {
            if (code) status = code;
            report(phase, error == null ? {} : {error: error.stack || String(error)});
        }
        // 桥接限制的是 JSON 转义后的消息长度。正文分片只发一次，不随进度重复传输。
        function append(field, text) {
            for (let offset = 0; offset < text.length;) {
                let end = Math.min(offset + 65536, text.length);
                if (end < text.length && /[\uD800-\uDBFF]/.test(text[end - 1])) end--;
                call('request.body', {id, field, text: text.slice(offset, end)}).catch(() => {});
                offset = end;
            }
        }
        report(info.kind === 'resource' ? 'error' : 'start', {requestHeaders});
        return {headers, end, append};
    }

    function failure(error) {
        if (error?.name === 'AbortError') return 'abort';
        if (error?.name === 'TimeoutError') return 'timeout';
        return 'error';
    }

    function textType(type) {
        return /^(?:text\/|application\/(?:[\w.-]+\+)?(?:json|xml|x-www-form-urlencoded)\b)/i.test(type);
    }

    function binary(type) {
        return /^(?:image\/(?!svg)|audio\/|video\/|font\/|application\/(?:octet-stream|pdf|zip|gzip|wasm))/i.test(type);
    }

    function fileInfo(file) {
        return [file.name, file.type, file.size + ' bytes'].filter(Boolean).join(' · ');
    }

    function bodyText(value, type) {
        if (value == null) return '';
        if (typeof value === 'string') return value;
        if (value instanceof URLSearchParams) return value.toString();
        if (value instanceof FormData) {
            return Array.from(value, ([key, item]) =>
                key + ': ' + (typeof item === 'string' ? item : fileInfo(item))).join('\n');
        }
        if (value instanceof Blob) return binary(type || value.type) ? fileInfo(value) : value.text();
        if (value instanceof ArrayBuffer || ArrayBuffer.isView(value)) {
            return binary(type) ? value.byteLength + ' bytes' : new TextDecoder().decode(value);
        }
        if (value instanceof Request) return value.text();
        if (value instanceof ReadableStream) return 'ReadableStream';
        if (globalThis.Document && value instanceof Document) return new XMLSerializer().serializeToString(value);
        return typeof value === 'object' ? '' : String(value);
    }

    function capture(log, field, value, type) {
        try {
            const text = bodyText(value, type);
            if (typeof text === 'string') log.append(field, text);
            else text.then(result => log.append(field, result)).catch(() => {});
        } catch { /* 无法读取的正文不应阻止发送请求或更新状态。 */ }
    }

    // 只观察网页实际使用的流和读取器，保留原始对象、Promise 和取消行为。
    function after(target, name, observe) {
        const original = target[name];
        if (typeof original !== 'function' || !Object.isExtensible(target)) return;
        Object.defineProperty(target, name, {
            configurable: true, writable: true,
            value: function (...args) {
                const result = original.apply(this, args);
                if (this === target) {
                    try { observe(result, args[0]); } catch { /* 不干预调用方 */ }
                }
                return result;
            },
        });
    }

    function watchStream(stream, log, type) {
        let reading = false;
        const decoder = binary(type) ? null : new TextDecoder();
        let bytes = 0;
        let closed = false;
        function end(phase, error) {
            if (closed) return;
            closed = true;
            if (decoder) log.append('responseBody', decoder.decode());
            else if (bytes) log.append('responseBody', bytes + ' bytes');
            log.end(phase, error);
        }
        const done = () => end('done');
        const failed = error => end(failure(error), error);
        // 读完业务消息也会主动结束流。无原因的 cancel 只表示停止读取，不能据此判为请求失败。
        const cancelled = (_, reason) => {
            if (reason === undefined) end('cancel');
            else if (reason?.name) failed(reason);
            else end('abort', reason);
        };
        function watch(body) {
            after(body, 'getReader', reader => {
                let released = false;
                after(reader, 'read', promise => promise.then(({value, done}) => {
                    if (done || !value) return;
                    reading = true;
                    if (typeof value === 'string') log.append('responseBody', value);
                    else if (decoder) log.append('responseBody', decoder.decode(value, {stream: true}));
                    else bytes += value.byteLength;
                }).catch(() => {}));
                after(reader, 'cancel', cancelled);
                after(reader, 'releaseLock', () => { released = true; });
                // closed 可能先于最后一个 read 的回调执行。释放锁后还可换读取器继续读。
                reader.closed.then(() => Promise.resolve().then(done), error => {
                    if (!released) failed(error);
                });
            });
            after(body, 'cancel', cancelled);
            after(body, 'pipeTo', promise => promise.then(done, failed));
            after(body, 'pipeThrough', watch);
        }
        watch(stream);
        return () => reading;
    }

    function responseReceived(response, log) {
        const type = response.headers.get('content-type');
        log.headers(response.status, response.statusText, response.url, headersText(response.headers), type);
        if (!response.body) return log.end('done');
        // 仅预读小型文档和错误 JSON。AI 图片等大响应必须跟随页面消费，才能在取消时停止下载。
        const length = Number(response.headers.get('content-length'));
        const smallText = length > 0 && length <= 1048576 && textType(type);
        const errorJson = !response.ok && /^application\/(?:[\w.-]+\+)?json(?:\s*;|$)/i.test(type);
        if (!/^text\/event-stream\b/i.test(type) && (smallText || errorJson)) {
            const copy = response.clone();
            copy.text().then(text => {
                log.append('responseBody', text);
                log.end('done');
            }, error => log.end(failure(error), error));
            return;
        }
        const readingStream = watchStream(response.body, log, type);
        for (const method of ['text', 'blob', 'bytes', 'arrayBuffer', 'formData']) {
            after(response, method, promise => promise.then(value => {
                if (!readingStream()) capture(log, 'responseBody', value, type);
                log.end('done');
            }, error => log.end(failure(error), error)));
        }
        // 仅在页面调用 json() 时读取副本。保留原文中的格式、数字以及解析失败时的响应。
        const json = response.json;
        response.json = function () {
            if (this === response && !response.bodyUsed && !response.body.locked) {
                try {
                    response.clone().text().then(text => log.append('responseBody', text)).catch(() => {});
                } catch { /* 读取副本失败不应改变 json() 的行为。 */ }
            }
            const result = json.apply(this, arguments);
            if (this === response) result.then(() => log.end('done'), error => {
                if (error?.name === 'SyntaxError') log.end('done');
                else log.end(failure(error), error);
            });
            return result;
        };
    }

    function requestHeaders(source) {
        if (source instanceof Headers) return source;
        if (Array.isArray(source)) return new Headers(source);
        const headers = new Headers();
        // 迭代器可能只能读一次，属性也可能由 getter 生成，留给原生 fetch 消费。
        if (!source || Symbol.iterator in Object(source)) return headers;
        for (const key of Object.keys(source)) {
            const value = Object.getOwnPropertyDescriptor(source, key)?.value;
            if (value !== undefined && typeof value !== 'object') headers.append(key, value);
        }
        return headers;
    }

    // 不重复触发 RequestInit 中的自定义 getter。传入 Request 时必须在 fetch 取走正文前复制。
    function describeFetch(input, init) {
        const request = input instanceof Request ? input : null;
        const option = key => init && Object.getOwnPropertyDescriptor(init, key)?.value;
        const info = describe('fetch', option('method') ?? request?.method ?? 'GET', request?.url ?? input);
        if (!info) return null;
        const headers = requestHeaders(option('headers') ?? request?.headers);
        const type = headers.get('content-type');
        let body = option('body');
        if (body == null && request?.body && !request.bodyUsed && !request.body.locked) {
            // 无类型的 Request 可能是流式上传，避免为了日志拉取整个输入流。
            body = textType(type) ? request.clone() : type || 'ReadableStream';
        }
        const log = begin(info, headersText(headers));
        capture(log, 'requestBody', body, type);
        return log;
    }

    const fetch = globalThis.fetch;
    if (fetch) globalThis.fetch = function (input, init) {
        let log;
        try { log = describeFetch(input, init); } catch { /* 保留原生参数校验和错误。 */ }
        const promise = fetch.apply(this, arguments);
        if (log) promise.then(
            response => responseReceived(response, log),
            error => log.end(failure(error), error),
        ).catch(() => {});
        return promise;
    };

    const xhr = globalThis.XMLHttpRequest?.prototype;
    if (xhr) {
        const requests = new WeakMap();
        const {open, setRequestHeader, send} = xhr;
        xhr.open = function (method, url) {
            const result = open.apply(this, arguments);
            requests.get(this)?.finish?.('abort');
            requests.set(this, {info: describe('xhr', method, url), headers: new Headers()});
            return result;
        };
        xhr.setRequestHeader = function (name, value) {
            const result = setRequestHeader.apply(this, arguments);
            if (typeof name === 'string' && typeof value === 'string') {
                requests.get(this)?.headers.append(name, value);
            }
            return result;
        };
        xhr.send = function (body) {
            const request = requests.get(this);
            if (!request?.info || request.finish) return send.apply(this, arguments);
            const log = begin(request.info, headersText(request.headers));
            capture(log, 'requestBody', body, request.headers.get('content-type'));
            const events = ['readystatechange', 'load', 'error', 'abort', 'timeout', 'loadend'];
            const finish = (phase, error) => {
                for (const event of events) this.removeEventListener(event, changed, {capture: true});
                requests.delete(this);
                log.end(phase, error, this.status);
            };
            const changed = event => {
                if (event.type === 'readystatechange') {
                    if (this.readyState === 2) {
                        log.headers(this.status, this.statusText, this.responseURL, this.getAllResponseHeaders(),
                            this.getResponseHeader('content-type'));
                    }
                } else if (event.type === 'load' || event.type === 'loadend') {
                    let value = this.response;
                    if (!this.responseType || this.responseType === 'text') value = this.responseText;
                    if (this.responseType === 'json') value = JSON.stringify(value);
                    capture(log, 'responseBody', value, this.getResponseHeader('content-type'));
                    finish(this.status ? 'done' : 'error');
                } else {
                    finish(event.type);
                }
            };
            request.finish = finish;
            for (const event of events) this.addEventListener(event, changed, {capture: true});
            try {
                return send.apply(this, arguments);
            } catch (error) {
                finish(failure(error), error);
                throw error;
            }
        };
    }

    globalThis.addEventListener?.('error', event => {
        const element = event.target;
        if (!['IMG', 'LINK', 'SCRIPT', 'VIDEO', 'AUDIO', 'SOURCE'].includes(element?.tagName)) return;
        const url = element.currentSrc || element.src || element.href;
        const info = url && describe('resource', 'GET', url);
        if (info) begin(info);
    }, true);
}
