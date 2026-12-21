import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext, runInThisContext} from 'node:vm';

globalThis.window = new EventTarget();
globalThis.document = new EventTarget();
document.visibilityState = 'visible';
document.hidden = false;
Object.defineProperty(globalThis, 'navigator', {value: {}, configurable: true});

const source = readFileSync(new URL('../assets/device.js', import.meta.url), 'utf8');
const installDevice = runInThisContext(`(() => { ${source}\nreturn installDevice })()`);
const calls = [];
installDevice(async (method, args) => { calls.push([method, args]); }, {});

test('多个锁共享屏幕常亮，最后一个锁释放后才关闭', async () => {
    calls.length = 0;
    const first = await navigator.wakeLock.request('screen');
    const second = await navigator.wakeLock.request('screen');
    let released = 0;
    first.addEventListener('release', () => released++);
    assert.equal(first.released, false);
    await first.release();
    await first.release();
    assert.equal(released, 1);
    assert.equal(first.released, true);
    assert.equal(second.released, false);
    assert.deepEqual(calls, [['wake', {enabled: true}]]);
    await second.release();
    assert.deepEqual(calls, [['wake', {enabled: true}], ['wake', {enabled: false}]]);
});

test('页面隐藏后自动释放屏幕锁', async () => {
    calls.length = 0;
    const lock = await navigator.wakeLock.request('screen');
    document.visibilityState = 'hidden';
    document.hidden = true;
    await assert.rejects(navigator.wakeLock.request('screen'), {name: 'NotAllowedError'});
    document.dispatchEvent(new Event('visibilitychange'));
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(lock.released, true);
    assert.deepEqual(calls, [['wake', {enabled: true}], ['wake', {enabled: false}]]);
    document.visibilityState = 'visible';
    document.hidden = false;
});

test('没有浏览器剪贴板时将原文交给原生端', async () => {
    calls.length = 0;
    const text = '文本\n💡';
    await navigator.clipboard.writeText(text);
    assert.deepEqual(calls, [['copy', {text}]]);
});

function zoomPage() {
    const window = new EventTarget();
    const document = new EventTarget();
    document.readyState = 'loading';
    const tags = [];
    document.createElement = tag => ({tag});
    document.head = {append: tag => tags.push(tag)};
    document.querySelector = selector => selector === 'meta[name="viewport"]'
        ? tags.find(tag => tag.tag === 'meta' && tag.name === 'viewport') : null;
    runInNewContext(source + '\ninstallDevice()', {window, document, navigator: {}, EventTarget});
    return {
        tags,
        zoom: detail => window.dispatchEvent(Object.assign(new Event('gtools-zoom'), {detail})),
        ready() {
            document.readyState = 'interactive';
            document.dispatchEvent(new Event('DOMContentLoaded'));
        },
    };
}

test('在页面解析完成前只记住最后一次缩放，重置后还原站点视口', () => {
    const {tags, zoom, ready} = zoomPage();
    zoom(65);
    zoom(80);
    assert.equal(tags.length, 0);
    const original = 'width=device-width, initial-scale=1, viewport-fit=cover';
    const viewport = {tag: 'meta', name: 'viewport', content: original};
    tags.push(viewport);
    ready();
    assert.equal(viewport.content, 'width=1, initial-scale=0.8');
    zoom(125);
    assert.equal(viewport.content, 'width=1, initial-scale=1.25');
    zoom(100);
    assert.equal(viewport.content, original);
    assert.equal(tags.length, 1);
});

test('无视口声明的页面默认适配手机宽度，多次调节复用同一声明', () => {
    const {tags, zoom, ready} = zoomPage();
    ready();
    assert.equal(tags[0].content, 'width=device-width, initial-scale=1');
    zoom(50);
    assert.equal(tags[0].content, 'width=1, initial-scale=0.5');
    zoom(200);
    assert.equal(tags[0].content, 'width=1, initial-scale=2');
    zoom(100);
    assert.equal(tags[0].content, 'width=device-width, initial-scale=1');
    assert.equal(tags.length, 1);
});
