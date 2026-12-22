// 每个脚本在自己的闭包内执行。注入与 GM_cookie 使用相同的网址规则。
(function (script, bridge) {
    'use strict';
    const {matches, includes, excludes, grants, runAt} = script;
    const glob = (pattern, value) => new RegExp('^' + pattern.replace(/[.+?^$(){}|[\]\\]/g, '\\$&')
        .replace(/\*/g, '.*') + '$').test(value);
    function match(pattern, url) {
        if (pattern === '<all_urls>') return true;
        const parts = /^(\*|https?):\/\/([^/]+)(\/.*)$/i.exec(pattern);
        if (!parts || (parts[1] !== '*' && parts[1].toLowerCase() + ':' !== url.protocol)) return false;
        const host = parts[2].toLowerCase();
        const target = host.includes(':') ? url.host : url.hostname;
        return (host === '*' || host === target || (host.startsWith('*.') &&
            (target === host.slice(2) || target.endsWith(host.slice(1))))) && glob(parts[3], url.pathname + url.search);
    }
    function include(pattern, url) {
        if (pattern.startsWith('/') && pattern.endsWith('/')) return new RegExp(pattern.slice(1, -1)).test(url.href);
        return glob(pattern, url.href);
    }
    function allows(url) {
        return (url.protocol === 'https:' || url.protocol === 'http:') &&
            (!(matches.length || includes.length) || matches.some(p => match(p, url)) || includes.some(p => include(p, url))) &&
            !excludes.some(p => include(p, url));
    }
    if ((script.noFrames && window !== top) || !allows(location)) return;

    const post = bridge.postMessage.bind(bridge);
    const encode = JSON.stringify;
    const parse = JSON.parse;
    const send = (op, params) => post(script.guard + '\n' + encode({op, ...params}));
    const pending = new Map();
    const commands = new Map();
    let serial = 0;
    bridge.onmessage = ({data}) => {
        const reply = parse(data);
        if (reply.command) {
            commands.get(reply.command)?.callback();
            return;
        }
        if (reply.change) {
            if (!writes.has(reply.change.key)) applyChange(reply.change);
            return;
        }
        if (reply.snapshot) {
            for (const key of values.keys()) if (!writes.has(key)) values.delete(key);
            for (const [key, value] of Object.entries(reply.snapshot)) if (!writes.has(key)) values.set(key, value);
            return;
        }
        const done = pending.get(reply.id);
        pending.delete(reply.id);
        done?.(reply);
    };
    function call(op, params, done) {
        const id = ++serial;
        send(op, {id, ...params});
        pending.set(id, done);
        return id;
    }
    function invoke(op, params) {
        return new Promise((resolve, reject) => call(op, params, ({value, error}) =>
            error ? reject(new Error(error)) : resolve(value)));
    }

    // document-start 时根节点和 body 都可能尚未创建。
    function whenPresent(element, action) {
        if (element()) return action(element());
        const observer = new MutationObserver(() => {
            if (!element()) return;
            observer.disconnect();
            action(element());
        });
        observer.observe(document, {childList: true, subtree: true});
    }
    function addStyle(css) {
        const style = document.createElement('style');
        style.textContent = css;
        whenPresent(() => document.head || document.documentElement, parent => parent.appendChild(style));
        return style;
    }

    function menus() {
        send('menu', {items: Array.from(commands, ([id, {title}]) => ({id, title}))});
    }
    function registerMenuCommand(title, callback) {
        const id = ++serial;
        commands.set(id, {title, callback});
        menus();
        return id;
    }
    function unregisterMenuCommand(id) {
        commands.delete(id);
        menus();
    }

    function request(options, complete) {
        const {url, method = 'GET', headers, data, timeout, responseType, anonymous} = options;
        const address = new URL(url, location.href).href;
        const id = call('request', {url: address, method, headers, data, timeout, anonymous}, reply => {
            if (reply.event === 'load') {
                reply.response = reply.responseText;
                if (responseType === 'json') {
                    try { reply.response = parse(reply.responseText); }
                    catch { reply.response = null; }
                }
            }
            complete?.(reply);
            options['on' + reply.event]?.(reply);
            options.onloadend?.(reply);
        });
        return {abort() {
            if (!pending.delete(id)) return;
            send('abort', {id});
            complete?.({event: 'abort', status: 0});
            options.onabort?.();
            options.onloadend?.();
        }};
    }
    function asyncRequest(options) {
        let handle;
        const promise = new Promise((resolve, reject) => {
            handle = request(options, result => {
                if (result.event === 'load') resolve(result);
                else reject(result);
            });
        });
        promise.abort = () => handle.abort();
        return promise;
    }

    async function cookie(operation, details = {}) {
        const target = new URL(details.url || location.href, location.href);
        if (details.path) target.pathname = details.path;
        if (!allows(target)) throw new Error('Cookie URL outside script scope');
        return invoke('cookie', {operation, url: target.href, details});
    }
    const cookieApi = {
        list: details => cookie('list', details),
        set: details => cookie('set', details),
        delete: details => cookie('delete', details)
    };
    const legacyCookies = {
        list(details, done) {
            cookieApi.list(details).then(items => done(items, null), error => done([], error.message));
        },
        set(details, done) {
            cookieApi.set(details).then(() => done?.(null), error => done?.(error.message));
        },
        delete(details, done) {
            cookieApi.delete(details).then(() => done?.(null), error => done?.(error.message));
        }
    };
    const clipboard = text => invoke('clipboard', {text: String(text)});
    function setClipboard(text, info, callback) {
        const done = typeof info === 'function' ? info : callback;
        clipboard(text).then(() => done?.(), error => console.error(error));
    }

    const values = new Map(Object.entries(script.values || {}));
    const writes = new Map();
    const copy = value => parse(encode(value));
    function applyChange(change) {
        if (Object.hasOwn(change, 'value')) values.set(change.key, change.value);
        else values.delete(change.key);
    }
    function write(change) {
        applyChange(change);
        const op = Object.hasOwn(change, 'value') ? 'set' : 'delete';
        // 本地立即可读。同一个键最后一次写入确认前，较早的通知不能回滚本地值。
        return new Promise((resolve, reject) => {
            const id = call(op, change, reply => {
                if (writes.get(change.key) === id) writes.delete(change.key);
                if (reply.error) reject(new Error(reply.error));
                else resolve();
            });
            writes.set(change.key, id);
        });
    }
    if (script.values) {
        send('subscribe', {revision: script.revision});
        window.addEventListener('pagehide', () => send('unsubscribe'));
    }
    // 从后退缓存恢复时，原生文档已换过，重新关联菜单和配置即可。
    window.addEventListener('pageshow', event => {
        if (!event.persisted) return;
        if (script.values) send('subscribe', {revision: -1});
        menus();
    });

    const {name, namespace, version, description} = script;
    const info = {scriptHandler: 'GTools', script: {name, namespace, version, description,
        matches, includes, excludes, 'run-at': runAt, grant: grants}};
    const api = {GM_info: info, GM: {info}};
    // 纯网页接口由运行时提供。原生接口仅按 Android 下发的操作名选择调用方式。
    const local = {addStyle, registerMenuCommand, unregisterMenuCommand, log: (...args) => console.log(...args)};
    for (const [key, fn] of Object.entries(local)) {
        if (grants.includes('GM_' + key)) api['GM_' + key] = fn;
        if (grants.includes('GM.' + key)) api.GM[key] = async (...args) => fn(...args);
    }
    if (grants.includes('unsafeWindow')) api.unsafeWindow = window;

    const get = (key, fallback) => values.has(key) ? copy(values.get(key)) : fallback;
    const list = () => [...values.keys()];
    const save = (key, value) => write({key, value: copy(value)});
    const remove = key => write({key});
    const legacy = {
        get, list,
        set(key, value) { save(key, value).catch(error => console.error(error)); },
        delete(key) { remove(key).catch(error => console.error(error)); },
        cookie: legacyCookies, request, clipboard: setClipboard
    };
    const modern = {
        get: async (key, fallback) => get(key, fallback), list: async () => list(),
        set: save, delete: remove, cookie: cookieApi, request: asyncRequest, clipboard
    };
    for (const [grant, op] of Object.entries(script.bindings)) {
        if (grant.startsWith('GM.')) api.GM[grant.slice(3)] = modern[op];
        else api[grant] = legacy[op];
    }

    const run = () => script.run.call(window, api);
    function afterDom(action) {
        if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', action, {once: true});
        else action();
    }
    const phases = {
        'document-start': run,
        'document-body': () => whenPresent(() => document.body, run),
        'document-end': () => afterDom(run),
        'document-idle': () => afterDom(() => setTimeout(run, 0)),
        'context-menu': () => registerMenuCommand(name, run)
    };
    menus();
    const start = Object.hasOwn(phases, runAt) ? phases[runAt] : phases['document-idle'];
    start();
})
