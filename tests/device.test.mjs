import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInThisContext} from 'node:vm';

globalThis.window = new EventTarget();
globalThis.document = new EventTarget();
document.visibilityState = 'visible';
document.hidden = false;
Object.defineProperty(globalThis, 'navigator', {value: {}, configurable: true});

const source = readFileSync(new URL('../assets/device.js', import.meta.url), 'utf8');
const installDevice = runInThisContext(`(() => { ${source}\nreturn installDevice })()`);
const calls = [];
installDevice(async (method, args) => { calls.push([method, args]); });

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
