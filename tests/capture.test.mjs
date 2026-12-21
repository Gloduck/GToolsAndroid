import {getEventListeners} from 'node:events';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
import {webcrypto} from 'node:crypto';
import {createPreviewCapture} from '../../GTools/frontend/src/shared/preview/capture.js';

const source = readFileSync(new URL('../assets/capture.js', import.meta.url), 'utf8');

// 用真实预览模块驱动兼容层，模拟 WebView 和原生端。不替代设备上 PixelCopy 的像素检查。
function setup(onFrame, onHold, onRelease) {
    const calls = [];
    const pane = {
        setAttribute(name) { this.attribute = name; },
        removeAttribute() { delete this.attribute; },
    };
    const frame = {
        isConnected: true,
        matches: selector => selector === 'iframe[sandbox]',
        closest: selector => selector === '.preview-pane' ? pane : null,
        setAttribute(name) { this.attribute = name; },
        removeAttribute() { delete this.attribute; },
        getBoundingClientRect: () => ({
            left: 40, right: 360, top: 300, bottom: 500, width: 320, height: 200,
        }),
    };
    const track = Object.assign(new EventTarget(), {
        stop() {}, getSettings: () => ({}), requestFrame() {}, readyState: 'live',
    });
    const stream = {getVideoTracks: () => [track], getTracks: () => [track]};
    class Video {
        play() {}
        pause() {}
        requestVideoFrameCallback(callback) { return setTimeout(callback, 0); }
        cancelVideoFrameCallback(id) { clearTimeout(id); }
        // 模拟视频中已有可用画面，验证等待新帧时不会回退到旧画面。
        get readyState() { return 4; }
        get videoWidth() { return 640; }
        get videoHeight() { return 400; }
    }
    const drawn = [];
    class Image { async decode() {} }
    const document = Object.assign(new EventTarget(), {
        hidden: false,
        head: {append(style) { document.css = style.textContent; }},
        body: {append(marker) { document.marker = marker; }},
        elementFromPoint: () => frame,
        createElement: name => name === 'video' ? new Video() : {
            style: {}, remove() { if (document.marker === this) delete document.marker; },
            captureStream: () => stream, toBlob: resolve => resolve(new Blob()),
            getContext: () => ({
                drawImage(image) { if (image instanceof Image) drawn.push(image.src); },
                fillRect() {},
            }),
        },
    });
    frame.ownerDocument = document;
    const navigator = {mediaDevices: {}, userActivation: {isActive: true}};
    const window = Object.assign(new EventTarget(), {
        devicePixelRatio: 2, visualViewport: {width: 360, height: 600, offsetLeft: 0, offsetTop: 0, scale: 1},
    });
    const install = runInNewContext(source + '\ninstallCapture', {
        navigator, window, document, HTMLVideoElement: Video, DOMException, Event, Image,
        crypto: webcrypto,
    });
    install(async (method, args) => {
        calls.push([method, args]);
        if (method === 'preview.hold') {
            assert.equal(frame.attribute, undefined);
            await onHold?.();
        } else if (method === 'preview.frame') {
            assert.equal(frame.attribute, 'data-gtools-preview');
            assert.ok(document.marker);
            await onFrame?.();
        } else if (method === 'preview.release') {
            assert.equal(frame.attribute, undefined);
            assert.equal(pane.attribute, undefined);
            assert.equal(document.marker, undefined);
            if (args.read === true) return onRelease ? onRelease() : 'image';
        }
        return 'value';
    }, {});
    Object.defineProperty(globalThis, 'navigator', {value: navigator, configurable: true});
    Object.assign(globalThis, {document, CropTarget: window.CropTarget});
    return {frame, pane, calls, drawn, viewport: window.visualViewport, capture: createPreviewCapture(() => frame, () => {})};
}

const operations = calls => calls.map(([op]) => op);
const oneFrame = ['preview.hold', 'preview.frame', 'preview.release'];

test('只在截图时保留原画面，提交预览边界和色标，始终不隐藏整个页面', async () => {
    const {capture, calls, frame} = setup();
    await capture.start();
    assert.doesNotMatch(document.css, /\bbody\b/);
    assert.deepEqual(operations(calls), ['preview.start']);
    for (let i = 0; i < 2; i++) {
        const shot = await capture.screenshot({}, () => true);
        assert.equal(shot.width, 640);
        assert.equal(frame.attribute, undefined);
        assert.equal(calls.at(-3)[1].top, 600);
        assert.ok(Number.isInteger(calls.at(-2)[1].color));
    }
    capture.stop();
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame, ...oneFrame, 'preview.stop']);
});

test('分栏截图只在取帧期间排除预览拖动条，结束后恢复拖动', async () => {
    const {frame, pane, capture, calls} = setup();
    // 拖动条覆盖预览左侧 3px，只有取帧样式生效时左边缘才命中 iframe。
    const resizer = {};
    const {left, top} = frame.getBoundingClientRect();
    document.elementFromPoint = x => x < left + 3 && pane.attribute !== 'data-gtools-capturing' ? resizer : frame;
    await capture.start();
    assert.match(document.css, /\.preview-pane\[data-gtools-capturing\] > \.preview-pane-resizer\s*\{\s*pointer-events: none/);
    assert.equal(document.elementFromPoint(left + 1, top + 1), resizer);
    await capture.screenshot({timeoutMs: 300}, () => true);
    assert.equal(document.elementFromPoint(left + 1, top + 1), resizer);
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame]);
    capture.stop();
});

test('原生静帧还没显示时取消请求立即释放，迟到的确认不影响下一次取帧', async () => {
    let confirmHold, finishFrame;
    const {capture, calls, frame, pane} = setup(
        () => new Promise(resolve => { finishFrame = resolve; }),
        () => { if (!confirmHold) return new Promise(resolve => { confirmHold = resolve; }); },
    );
    await capture.start();
    await assert.rejects(capture.screenshot({timeoutMs: 120}, () => true), /Timed out/);
    const cancelled = ['preview.start', 'preview.hold', 'preview.release'];
    assert.deepEqual(operations(calls), cancelled);
    assert.notEqual(calls.at(-1)[1].read, true);
    assert.equal(frame.attribute, undefined);

    const next = capture.screenshot({}, () => true);
    await settle();
    assert.equal(calls.at(-1)[0], 'preview.frame');
    confirmHold();
    await settle();
    assert.equal(frame.attribute, 'data-gtools-preview');
    assert.equal(pane.attribute, 'data-gtools-capturing');
    assert.equal(calls.at(-1)[0], 'preview.frame');
    finishFrame();
    assert.equal((await next).width, 640);
    capture.stop();
    assert.deepEqual(operations(calls), [...cancelled, ...oneFrame, 'preview.stop']);
});

test('只绑定页面交给 CropTarget 的沙箱预览，拒绝其他文档、已移除或非沙箱的元素', async () => {
    const {frame} = setup();
    await assert.rejects(CropTarget.fromElement({...frame, ownerDocument: {}}));
    await assert.rejects(CropTarget.fromElement({...frame, isConnected: false}));
    await assert.rejects(CropTarget.fromElement({...frame, matches: () => false}));
    const stream = await navigator.mediaDevices.getDisplayMedia({preferCurrentTab: true});
    const track = stream.getVideoTracks()[0];
    await track.cropTo(await CropTarget.fromElement(frame));
    await assert.rejects(track.cropTo(await CropTarget.fromElement({...frame})));
    track.stop();
});

test('无用户操作不能开启共享，预览被遮挡时不读取像素，恢复后可直接重试', async () => {
    const {capture, calls, frame} = setup();
    navigator.userActivation.isActive = false;
    await assert.rejects(capture.start());
    assert.equal(calls.length, 0);
    navigator.userActivation.isActive = true;
    await capture.start();
    document.elementFromPoint = () => null;
    await assert.rejects(capture.screenshot({timeoutMs: 150}, () => true), /Timed out/);
    assert.equal(frame.attribute, undefined);
    assert.equal(capture.getState().status, 'active');
    assert.deepEqual(operations(calls), ['preview.start', 'preview.hold', 'preview.release', 'preview.hold', 'preview.release']);
    document.elementFromPoint = () => frame;
    await capture.screenshot({}, () => true);
    capture.stop();
    assert.deepEqual(operations(calls.slice(-4)), [...oneFrame, 'preview.stop']);
});

test('合成器第一次未就绪时重新请求新帧，不要求用户重新授权', async () => {
    let attempts = 0;
    const {capture, calls} = setup(() => {
        if (++attempts === 1) throw new DOMException('画面变化', 'NotReadableError');
    });
    await capture.start();
    await capture.screenshot({}, () => true);
    assert.equal(attempts, 2);
    const releases = calls.filter(([op]) => op === 'preview.release');
    assert.notEqual(releases[0][1].read, true);
    assert.equal(releases[1][1].read, true);
    assert.equal(capture.getState().status, 'active');
    capture.stop();
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame, ...oneFrame, 'preview.stop']);
});

test('窄屏预览宽度四舍五入后超出半个 CSS 像素，截图边界仍落在可视区内', async () => {
    const {capture, calls, frame, viewport} = setup();
    // 815 个物理像素、2 倍密度，左侧导航占 44 CSS 像素。
    Object.assign(viewport, {width: 407.5, height: 687});
    frame.getBoundingClientRect = () => ({
        left: 44, top: 437, width: 364, height: 224, right: 408, bottom: 661,
    });
    await capture.start();
    await capture.screenshot({}, () => true);
    const rect = calls.at(-3)[1];
    assert.equal(rect.right, 815);
    capture.stop();
});

test('按实际像素密度和页面缩放裁剪，不带入预览上方的聊天像素', async () => {
    const {capture, calls, frame, viewport} = setup();
    Object.assign(viewport, {width: 408.302, height: 687.17, scale: 1.325});
    frame.getBoundingClientRect = () => ({
        left: 44, top: 437.099, width: 364, height: 224, right: 408, bottom: 661.099,
    });
    await capture.start();
    await capture.screenshot({}, () => true);
    const rect = calls.at(-3)[1];
    assert.equal(rect.markerLeft, 92);
    assert.equal(rect.left, 117);
    assert.equal(rect.top, 1159);
    assert.equal(rect.bottom, 1751);
    capture.stop();
});

test('共享的实际预览被移除时停止，不转移到另一个 iframe', async () => {
    const {capture, calls, frame} = setup();
    await capture.start();
    frame.isConnected = false;
    await assert.rejects(capture.screenshot({}, () => true));
    assert.equal(capture.getState().status, 'ended');
    assert.deepEqual(operations(calls), ['preview.start', 'preview.stop']);
});

test('取消取帧后复用共享，迟到的旧帧不能提前释放新帧', async () => {
    const pending = [];
    const {capture, calls, frame, pane} = setup(() => new Promise(resolve => pending.push(resolve)));
    await capture.start();
    // 让网页主动取消第一次等待，但原生端仍在取帧。
    await assert.rejects(capture.screenshot({}, () => false), /Preview or capture changed/);
    assert.equal(frame.attribute, undefined);
    assert.equal(pane.attribute, undefined);
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame]);
    assert.notEqual(calls.at(-1)[1].read, true);

    const next = capture.screenshot({}, () => true);
    await settle();
    assert.equal(pending.length, 2);
    pending[0]();
    await settle();
    assert.equal(frame.attribute, 'data-gtools-preview');
    assert.equal(pane.attribute, 'data-gtools-capturing');
    assert.equal(calls.at(-1)[0], 'preview.frame');
    pending[1]();
    assert.equal((await next).width, 640);
    capture.stop();
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame, ...oneFrame, 'preview.stop']);
});

test('切换窗口时首次保留画面失败，沿用授权并按新尺寸重新取帧', async () => {
    let attempts = 0;
    const {capture, calls, frame} = setup(null, () => {
        if (++attempts !== 1) return;
        frame.getBoundingClientRect = () => ({
            left: 40, right: 300, top: 240, bottom: 500, width: 260, height: 260,
        });
        throw new DOMException('窗口切换', 'NotReadableError');
    });
    await capture.start();
    navigator.userActivation.isActive = false;
    await capture.screenshot({}, () => true);
    assert.deepEqual(operations(calls), ['preview.start', 'preview.hold', ...oneFrame]);
    const bounds = calls.filter(([op]) => op === 'preview.hold').map(([, rect]) => [rect.right, rect.top]);
    assert.deepEqual(bounds, [[720, 600], [600, 480]]);
    capture.stop();
});

test('已授权预览暂时隐藏时等待可见，恢复后继续本次截图', async () => {
    const {capture, calls} = setup();
    await capture.start();
    document.hidden = true;
    const shot = capture.screenshot({timeoutMs: 500}, () => true);
    await settle();
    assert.deepEqual(operations(calls), ['preview.start']);
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
    await shot;
    assert.equal(getEventListeners(document, 'visibilitychange').length, 0);
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame]);
    capture.stop();
});

test('隐藏期间取消截图会移除监听，恢复可见后仅响应新请求', async () => {
    const {capture, calls} = setup();
    await capture.start();
    document.hidden = true;
    let valid = true;
    const cancelled = assert.rejects(capture.screenshot({}, () => valid), /Preview or capture changed/);
    await settle();
    const waiting = getEventListeners(document, 'visibilitychange').length;
    valid = false;
    await cancelled;
    assert.equal(waiting, 1);
    assert.equal(getEventListeners(document, 'visibilitychange').length, 0);
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
    await settle();
    assert.deepEqual(operations(calls), ['preview.start']);
    await capture.screenshot({}, () => true);
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame]);
    capture.stop();
});

test('清理预览和色标后才读取图片，取消后迟到的图片不会成为新截图', async () => {
    const pending = [];
    const {capture, calls, frame, pane, drawn} = setup(null, null,
        () => new Promise(resolve => pending.push(resolve)));
    await capture.start();
    await assert.rejects(capture.screenshot({}, () => false), /Preview or capture changed/);
    assert.equal(pending.length, 1);

    const next = capture.screenshot({}, () => true);
    await settle();
    assert.equal(pending.length, 2);
    assert.equal(frame.attribute, undefined);
    assert.equal(pane.attribute, undefined);
    assert.equal(document.marker, undefined);
    pending[0]('b2xk');
    await settle();
    pending[1]('bmV3');
    await next;
    assert.deepEqual(drawn, ['data:image/png;base64,bmV3']);
    capture.stop();
    assert.deepEqual(operations(calls), ['preview.start', ...oneFrame, ...oneFrame, 'preview.stop']);
});
