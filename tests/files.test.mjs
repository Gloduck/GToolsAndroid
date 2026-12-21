import assert from 'node:assert/strict';
import {File} from 'node:buffer';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import {runInThisContext} from 'node:vm';
import {BrowserHandleProvider} from '../../GTools/frontend/src/shared/file-system/providers/browser-handle-provider.js';
import {EditorDatabase} from '../../GTools/frontend/src/shared/editor-database.js';

globalThis.File ??= File;
if (!globalThis.navigator) globalThis.navigator = {};
globalThis.window = globalThis;
const source = readFileSync(new URL('../assets/files.js', import.meta.url), 'utf8');
const installFiles = runInThisContext(`(() => { ${source}\nreturn installFiles })()`);

// 只模拟原生端，读写仍经过编辑器实际使用的文件提供器和 Web Streams。
function nativeFiles() {
    const root = {kind: 'directory', name: '项目', id: 'root'};
    const file = {kind: 'file', name: '图.bin', id: 'doc', type: 'application/octet-stream', lastModified: 123};
    let saved = Buffer.alloc(0);
    let pending;
    let position;
    const calls = [];
    async function call(method, args) {
        calls.push([method, args]);
        const {id, streamId} = args;
        switch (method) {
            case 'fs.pick': return [args.mode === 'directory' ? root : file];
            case 'fs.permission': return 'granted';
            case 'fs.same': return id === args.target;
            case 'fs.list': return [file];
            case 'fs.child':
                assert.equal(id, root.id);
                if (args.name !== file.name) throw new DOMException('', 'NotFoundError');
                if (args.kind !== file.kind) throw new DOMException('', 'TypeMismatchError');
                return file;
            case 'fs.stat':
                assert.equal(id, file.id);
                return {...file, size: saved.length};
            case 'fs.openWrite':
                assert.equal(id, file.id);
                pending = [];
                return 'w';
            case 'fs.write':
                assert.equal(streamId, 'w');
                assert.ok(args.data.length <= 192 * 1024);
                pending.push(Buffer.from(args.data, 'base64'));
                return;
            case 'fs.commit':
                assert.equal(streamId, 'w');
                saved = Buffer.concat(pending);
                file.size = saved.length;
                return;
            case 'fs.abort':
                assert.equal(streamId, 'w');
                pending = undefined;
                return;
            case 'fs.openRead':
                assert.equal(id, file.id);
                position = 0;
                return 'r';
            case 'fs.read': {
                assert.equal(streamId, 'r');
                // 故意在非三字节边界分块，每块都应独立解码。
                const chunk = saved.subarray(position, position + 16384);
                position += chunk.length;
                return chunk.toString('base64');
            }
            case 'fs.closeRead':
                assert.equal(streamId, 'r');
                return;
            default: assert.fail(method);
        }
    }
    dispatch = call;
    return {calls, file};
}

test('编辑器保存二进制文件后，重新选择目录仍可读取完整内容', async () => {
    const {calls, file} = nativeFiles();
    const root = await showDirectoryPicker({mode: 'readwrite'});
    const provider = new BrowserHandleProvider({root});
    await provider.checkAccess('', {writable: true});
    const bytes = Buffer.alloc(512 * 1024 + 1);
    for (let i = 0; i < bytes.length; i++) bytes[i] = i % 256;
    const result = await provider.write(file.name, new Blob([bytes]));
    assert.equal(result.size, bytes.length);
    const reopened = await showDirectoryPicker();
    assert.equal(await reopened.isSameEntry(root), true);
    const next = new BrowserHandleProvider({root: reopened});
    calls.length = 0;
    const entries = await next.list();
    assert.deepEqual(entries.map(entry => entry.name), [file.name]);
    assert.equal(entries[0].size, bytes.length);
    assert.ok(!calls.some(([method]) => method === 'fs.openRead'), '列出元数据不应读取文件内容');
    const {blob} = await next.openRead(file.name);
    assert.deepEqual(Buffer.from(await blob.arrayBuffer()), bytes);
    assert.ok(calls.some(([method]) => method === 'fs.closeRead'));
});

test('取消写入保留原内容，保存空文件会清空原内容', async () => {
    const {calls, file} = nativeFiles();
    const provider = new BrowserHandleProvider({root: await showDirectoryPicker()});
    await provider.write(file.name, new Blob(['原文']));
    const draft = await provider.openWrite(file.name);
    await new Blob(['草稿']).stream().pipeTo(draft.stream, {preventClose: true});
    await draft.abort();
    assert.ok(calls.some(([method]) => method === 'fs.abort'));
    assert.equal(await (await provider.openRead(file.name)).blob.text(), '原文');
    await provider.write(file.name, new Blob([]));
    assert.equal((await provider.openRead(file.name)).blob.size, 0);
});

test('文件类型错误和缺失可区分，用户取消选择不会返回句柄', async () => {
    const {file} = nativeFiles();
    const root = await showDirectoryPicker();
    await assert.rejects(root.getDirectoryHandle(file.name), {name: 'TypeMismatchError'});
    await assert.rejects(new BrowserHandleProvider({root}).openRead('missing'), {code: 'FILE_NOT_FOUND'});
    dispatch = async () => { throw new DOMException('', 'AbortError'); };
    await assert.rejects(showDirectoryPicker(), {name: 'AbortError'});
});

// IndexedDB 读写时会克隆记录，普通 JS 对象的原型不会随记录保存。
class IDBObjectStore {
    constructor(transaction) {
        this.name = 'recentWorkspaces';
        this.transaction = transaction;
    }

    put(record) {
        const records = this.transaction.db.records;
        const id = record.id ?? records.size + 1;
        records.set(id, structuredClone({...record, id}));
        queueMicrotask(() => this.transaction.oncomplete());
        return {result: id};
    }

    getAll() {
        const request = new EventTarget();
        request.result = structuredClone([...this.transaction.db.records.values()]);
        queueMicrotask(() => {
            request.dispatchEvent(new Event('success'));
            request.onsuccess();
        });
        return request;
    }
}

globalThis.IDBObjectStore = IDBObjectStore;
let dispatch;
installFiles((...args) => dispatch(...args), {});

test('最近工作区经过结构化克隆后仍可打开，同一目录只保留一条记录', async () => {
    const {file} = nativeFiles();
    const database = {
        name: 'browser-code-editor',
        records: new Map(),
        transaction() {
            return {db: this, objectStore() { return new IDBObjectStore(this); }};
        },
    };
    const editor = new EditorDatabase();
    editor.open = async () => database;
    const id = await editor.rememberWorkspace(await showDirectoryPicker());
    assert.equal(await editor.rememberWorkspace(await showDirectoryPicker()), id);
    const records = await editor.listRecentWorkspaces();
    assert.equal(records.length, 1);
    assert.equal(records[0].id, id);
    const provider = new BrowserHandleProvider({root: records[0].handle});
    assert.equal((await provider.list())[0].name, file.name);
});

test('打开与另存为使用对应的选择模式，并传递建议文件名', async () => {
    const {calls, file} = nativeFiles();
    const [opened] = await showOpenFilePicker({multiple: true});
    const saved = await showSaveFilePicker({suggestedName: file.name});
    assert.equal(opened.kind, 'file');
    assert.equal(saved.name, file.name);
    const picks = calls.filter(([method]) => method === 'fs.pick').map(([, args]) => args);
    assert.deepEqual(picks.map(pick => pick.mode), ['open', 'save']);
    assert.equal(picks[0].multiple, true);
    assert.equal(picks[1].suggestedName, file.name);
});

async function firstListedFile(root) {
    const {value: [, handle]} = await root.entries().next();
    return handle.getFile();
}

test('目录条目按需读取跨块片段，提前结束时关闭原生流', async () => {
    const {calls, file} = nativeFiles();
    const root = await showDirectoryPicker();
    const writer = await (await root.getFileHandle(file.name)).createWritable();
    await writer.write('a'.repeat(16382) + '中文结尾');
    await writer.close();
    const listed = await firstListedFile(root);
    assert.equal(await listed.slice(16382, -6).text(), '中文');
    assert.equal(calls.at(-1)[0], 'fs.closeRead');
});

test('原生读写失败时释放流且不提交部分文件', async () => {
    const {calls, file} = nativeFiles();
    const original = dispatch;
    dispatch = async (method, args) => {
        if (method === 'fs.write' || method === 'fs.read') throw new DOMException('', 'NotReadableError');
        return original(method, args);
    };
    const handle = await (await showDirectoryPicker()).getFileHandle(file.name);
    await assert.rejects(handle.getFile(), {name: 'NotReadableError'});
    assert.equal(calls.at(-1)[0], 'fs.closeRead');
    const writer = await handle.createWritable();
    await assert.rejects(writer.write('草稿'), {name: 'NotReadableError'});
    assert.equal(calls.at(-1)[0], 'fs.abort');
    assert.ok(!calls.some(([method]) => method === 'fs.commit'));
});

test('原生端尚未返回读取句柄时取消，只关闭迟到的流且不读取数据', async () => {
    const {calls, file} = nativeFiles();
    const root = await showDirectoryPicker();
    await new BrowserHandleProvider({root}).write(file.name, new Blob(['内容']));
    const listed = await firstListedFile(root);
    const reader = listed.stream().getReader();
    const original = dispatch;
    let opened;
    dispatch = async (method, args) => {
        if (method === 'fs.openRead') await new Promise(resolve => { opened = resolve; });
        return original(method, args);
    };
    calls.length = 0;
    const read = reader.read();
    await settle();
    await reader.cancel();
    opened();
    assert.equal((await read).done, true);
    await settle();
    assert.deepEqual(calls.map(([op]) => op), ['fs.openRead', 'fs.closeRead']);
});
