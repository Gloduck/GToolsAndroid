// 仅注入 APK 的编辑器主页面。跨桥只传原生端签发的句柄和分块数据。
function installFiles(call, messages) {
    const chunkSize = 144 * 1024;
    const encoder = new TextEncoder();

    function checkName(name) {
        if (typeof name !== 'string' || !name || name === '.' || name === '..' || /[\\/\0]/.test(name)) {
            throw new TypeError(messages.bridge_invalid_filename);
        }
        return name;
    }

    function decode(data) {
        const binary = atob(data);
        const bytes = new Uint8Array(binary.length);
        for (let i = 0; i < bytes.length; i++) bytes[i] = binary.charCodeAt(i);
        return bytes;
    }

    function encode(bytes) {
        let binary = '';
        for (let i = 0; i < bytes.length; i += 8192) {
            binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
        }
        return btoa(binary);
    }

    function readStream(id, skip = 0, remaining = Infinity) {
        let streamId;
        let finished = false;
        async function close() {
            finished = true;
            if (!streamId) return;
            const closing = streamId;
            streamId = null;
            await call('fs.closeRead', {streamId: closing});
        }
        return new ReadableStream({
            async pull(controller) {
                try {
                    if (!streamId) streamId = await call('fs.openRead', {id});
                    if (finished) return close();
                    while (remaining > 0) {
                        const data = await call('fs.read', {streamId});
                        if (finished) return;
                        if (!data) break;
                        const bytes = decode(data);
                        if (skip >= bytes.length) {
                            skip -= bytes.length;
                            continue;
                        }
                        const part = bytes.subarray(skip, skip + remaining);
                        skip = 0;
                        remaining -= part.length;
                        controller.enqueue(part);
                        if (remaining) return;
                    }
                    await close();
                    controller.close();
                } catch (error) {
                    await close().catch(() => {});
                    throw error;
                }
            },
            cancel: close,
        }, {highWaterMark: 0});
    }

    // 浏览器提供器在列目录时也会逐个调 getFile() 取元数据。此处复用 SAF
    // 目录查询的结果，真正读文件时才打开流，避免遍历项目时读取所有文件。
    class ListedFile extends File {
        constructor(entry, start = 0, size = entry.size, type = entry.type) {
            super([], entry.name, {lastModified: entry.lastModified, type});
            this.entry = entry;
            this.start = start;
            this.length = size;
        }

        get size() { return this.length; }
        stream() { return readStream(this.entry.id, this.start, this.size); }
        arrayBuffer() { return new Response(this.stream()).arrayBuffer(); }
        text() { return new Response(this.stream()).text(); }
        async bytes() { return new Uint8Array(await this.arrayBuffer()); }

        slice(start = 0, end = this.size, type = '') {
            const offset = value => value < 0 ? Math.max(this.size + value, 0) : Math.min(value, this.size);
            const from = offset(start);
            return new ListedFile(this.entry, this.start + from, Math.max(offset(end) - from, 0), type);
        }
    }

    async function writeBytes(streamId, bytes) {
        for (let i = 0; i < bytes.length; i += chunkSize) {
            await call('fs.write', {streamId, data: encode(bytes.subarray(i, i + chunkSize))});
        }
    }

    async function writeBlob(streamId, blob) {
        const reader = blob.stream().getReader();
        try {
            while (true) {
                const {value, done} = await reader.read();
                if (done) return;
                await writeBytes(streamId, value);
            }
        } finally {
            await reader.cancel().catch(() => {});
        }
    }

    function asBytes(chunk) {
        if (typeof chunk === 'string') return encoder.encode(chunk);
        if (ArrayBuffer.isView(chunk)) return new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength);
        if (chunk instanceof ArrayBuffer) return new Uint8Array(chunk);
        throw new TypeError(messages.bridge_invalid_contents);
    }

    async function writeChunk(streamId, chunk) {
        if (chunk?.type === 'seek') return call('fs.seek', {streamId, position: chunk.position});
        if (chunk?.type === 'truncate') return call('fs.truncate', {streamId, size: chunk.size});
        if (chunk?.type === 'write') {
            if (chunk.position != null) await call('fs.seek', {streamId, position: chunk.position});
            chunk = chunk.data;
        }
        if (chunk instanceof Blob) return writeBlob(streamId, chunk);
        return writeBytes(streamId, asBytes(chunk));
    }

    class FileWriter extends WritableStream {
        constructor(streamId) {
            const abort = () => call('fs.abort', {streamId});
            super({
                async write(chunk) {
                    try {
                        await writeChunk(streamId, chunk);
                    } catch (error) {
                        // 流自身写入失败时，Web Streams 不再调用底层 abort。
                        await abort().catch(() => {});
                        throw error;
                    }
                },
                close: () => call('fs.commit', {streamId}),
                abort,
            });
        }

        async write(chunk) {
            const writer = this.getWriter();
            try {
                return writer.write(chunk);
            } finally {
                writer.releaseLock();
            }
        }

        seek(position) { return this.write({type: 'seek', position}); }
        truncate(size) { return this.write({type: 'truncate', size}); }
    }

    class Handle {
        constructor({id, name, kind}) {
            this.__gtoolsSaf = id;
            this.name = name;
            this.kind = kind;
        }

        async isSameEntry(other) {
            if (!(other instanceof Handle) || this.kind !== other.kind) return false;
            return this.__gtoolsSaf === other.__gtoolsSaf ||
                call('fs.same', {id: this.__gtoolsSaf, target: other.__gtoolsSaf});
        }

        queryPermission({mode = 'read'} = {}) {
            return call('fs.permission', {id: this.__gtoolsSaf, writable: mode === 'readwrite'});
        }

        async requestPermission(options) {
            const status = await this.queryPermission(options);
            if (status === 'granted' || this.kind !== 'directory') return status;
            // 用户撤回旧授权后须重新选中原目录，不可把另一目录当作历史工作区。
            const selected = await globalThis.showDirectoryPicker(options);
            return await this.isSameEntry(selected) ? selected.queryPermission(options) : 'denied';
        }
    }

    class FileHandle extends Handle {
        constructor(entry, listed = false) {
            super(entry);
            this.listed = listed ? entry : null;
        }

        async getFile() {
            if (this.listed?.size != null) return new ListedFile(this.listed);
            const id = this.__gtoolsSaf;
            const {name, type, lastModified} = await call('fs.stat', {id});
            // 交给浏览器消费流，图片、上传及其他原生 Blob API 需要真实文件。
            const blob = await new Response(readStream(id)).blob();
            return new File([blob], name, {type, lastModified});
        }

        async createWritable({keepExistingData = false} = {}) {
            this.listed = null;
            const streamId = await call('fs.openWrite', {id: this.__gtoolsSaf, keepExistingData});
            return new FileWriter(streamId);
        }
    }

    function list(directory) {
        return call('fs.list', {id: directory.__gtoolsSaf});
    }

    class DirectoryHandle extends Handle {
        async child(name, kind, {create = false} = {}) {
            const entry = await call('fs.child', {id: this.__gtoolsSaf, name: checkName(name), kind, create});
            return handle(entry);
        }

        getDirectoryHandle(name, options) { return this.child(name, 'directory', options); }
        getFileHandle(name, options) { return this.child(name, 'file', options); }
        [Symbol.asyncIterator]() { return this.entries(); }

        async *entries() {
            for (const entry of await list(this)) yield [entry.name, handle(entry, true)];
        }

        async *values() {
            // values() 的调用方会直接使用原生文件，仅 entries() 的目录遍历延迟读取。
            for (const entry of await list(this)) yield handle(entry);
        }

        async *keys() {
            for (const entry of await list(this)) yield entry.name;
        }

        async removeEntry(name, {recursive = false} = {}) {
            await call('fs.remove', {id: this.__gtoolsSaf, name: checkName(name), recursive});
        }

        async resolve(other) {
            if (!(other instanceof Handle)) return null;
            return call('fs.resolve', {id: this.__gtoolsSaf, target: other.__gtoolsSaf});
        }
    }

    function handle(entry, listed = false) {
        return entry.kind === 'directory' ? new DirectoryHandle(entry) : new FileHandle(entry, listed);
    }

    async function pick(mode, {multiple = false, suggestedName = ''} = {}) {
        const entries = await call('fs.pick', {mode, multiple, suggestedName});
        if (!entries.length) throw new DOMException(messages.files_selection_canceled, 'AbortError');
        return entries.map(entry => handle(entry));
    }

    globalThis.showDirectoryPicker = async options => (await pick('directory', options))[0];
    globalThis.showOpenFilePicker = options => pick('open', options);
    globalThis.showSaveFilePicker = async options => (await pick('save', options))[0];

    // IndexedDB 结构化克隆会丢失自定义原型。只恢复编辑器历史表内的 SAF
    // 目录句柄，保留原始请求、事务和其他数据库（包括会话记录）的行为。
    if (!globalThis.IDBObjectStore) return;
    const getAll = IDBObjectStore.prototype.getAll;
    IDBObjectStore.prototype.getAll = function (...args) {
        const request = getAll.apply(this, args);
        if (this.name === 'recentWorkspaces' && this.transaction.db.name === 'browser-code-editor') {
            request.addEventListener('success', () => {
                for (const {handle} of request.result) {
                    if (handle?.kind === 'directory' && typeof handle.__gtoolsSaf === 'string') {
                        Object.setPrototypeOf(handle, DirectoryHandle.prototype);
                    }
                }
            });
        }
        return request;
    };
}
