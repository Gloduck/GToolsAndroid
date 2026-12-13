import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

const source = readFileSync(new URL('../assets/tasks.js', import.meta.url), 'utf8');

function setup(mounted = true) {
    const signals = [], callbacks = {};
    let stop = null;
    class MutationObserver {
        constructor(callback) { this.callback = callback; }
        observe(element) { this.element = element; element.changed = this.callback; }
        disconnect() { if (this.element) delete this.element.changed; }
    }
    const actions = {
        querySelector(selector) {
            assert.equal(selector, '.codicon-debug-stop');
            return stop && {closest: () => stop};
        },
    };
    const root = {
        querySelector(selector) {
            assert.equal(selector, '.ai-header-actions');
            return mounted ? actions : null;
        },
    };
    const document = {
        hidden: false,
        addEventListener(name, callback) { callbacks[name] = callback; },
    };
    const install = runInNewContext(source + '\ninstallTasks', {window: document, document, MutationObserver});
    install(async (name, {busy}) => signals.push([name, busy]), root);
    return {
        signals, document, callbacks, actions,
        setStop(button) {
            stop = button;
            actions.changed();
            return stop;
        },
    };
}

test('仅在 AI 停止键状态变化时报告，切到桌面仍保持任务，返回后结束可释放', () => {
    const {signals, document, actions, setStop} = setup();
    const button = setStop({disabled: true});
    assert.deepEqual(signals, []);
    button.disabled = false;
    actions.changed();
    document.hidden = true;
    actions.changed();
    assert.deepEqual(signals, [['ai.busy', true]]);
    document.hidden = false;
    button.disabled = true;
    actions.changed();
    assert.deepEqual(signals, [['ai.busy', true], ['ai.busy', false]]);
});

test('按钮被替换后不重复申请，页面关闭立即释放且移除观察器', () => {
    const {signals, actions, setStop, callbacks} = setup();
    setStop({disabled: false});
    setStop({disabled: false});
    callbacks.pagehide();
    assert.deepEqual(signals, [['ai.busy', true], ['ai.busy', false]]);
    assert.equal(actions.changed, undefined);
});

test('网页没有 AI 操作栏时不监听其他元素', () => {
    const {signals, actions, callbacks} = setup(false);
    assert.deepEqual(signals, []);
    assert.equal(actions.changed, undefined);
    assert.equal(callbacks.pagehide, undefined);
});

test('后台任务结束移除停止按钮时释放，下一次任务仍可重新申请', () => {
    const {signals, document, setStop, callbacks} = setup();
    setStop({disabled: false});
    document.hidden = true;
    setStop(null);
    assert.deepEqual(signals, [['ai.busy', true], ['ai.busy', false]]);
    document.hidden = false;
    setStop({disabled: false});
    setStop({disabled: true});
    callbacks.pagehide();
    assert.deepEqual(signals.map(([, busy]) => busy), [true, false, true, false]);
});
