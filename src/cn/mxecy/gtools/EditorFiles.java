package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** 只允许访问系统选择器授权的文档及其子项。除选择器回调外，状态均由同一 IO 线程维护。 */
final class EditorFiles implements Closeable {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String FILE_MIME = "application/octet-stream";
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final String[] COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
    };
    private static final AtomicInteger NEXT_PICKER = new AtomicInteger();

    private final Activity activity;
    private final Executor io;
    private final ContentResolver resolver;
    private final SharedPreferences roots;
    private final AtomicReference<Picker> picker = new AtomicReference<>();
    private final Map<String, Uri> documents = new HashMap<>();
    private final Map<Uri, String> ids = new HashMap<>();
    private final Map<String, InputStream> readers = new HashMap<>();
    private final Map<String, Draft> writers = new HashMap<>();
    private final byte[] buffer = new byte[144 * 1024];
    private volatile boolean closed;

    EditorFiles(Activity activity, Executor io, String origin) {
        this.activity = activity;
        this.io = io;
        resolver = activity.getContentResolver();
        roots = activity.getSharedPreferences(treeStore(origin), Activity.MODE_PRIVATE);
    }

    private static String treeStore(String origin) {
        // 历史版本只允许原站点使用目录句柄。其他来源按规范化 origin 独立存储。
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(origin.getBytes(StandardCharsets.UTF_8));
            String key = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if ("-7eJSZI6-ElPKCm7ok3LOzQ7xKT2LtISF0Gg5OLucpE".equals(key)) return "editor-trees";
            return "editor-trees-" + key;
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static final class Picker {
        final int requestCode;
        final boolean directory;
        final Reply reply;

        Picker(boolean directory, Reply reply) {
            // 页面重载后不能把旧选择器的结果交给新页面。
            requestCode = 500 + NEXT_PICKER.getAndIncrement() % 10;
            this.directory = directory;
            this.reply = reply;
        }
    }

    private static final class FileError extends IOException {
        final String name;

        FileError(String name, String message) {
            super(message);
            this.name = name;
        }
    }

    private static void fail(Reply reply, Exception error) {
        if (error instanceof FileError) reply.error(((FileError) error).name, error.getMessage());
        else if (error instanceof SecurityException) reply.error("NotAllowedError", getString(R.string.files_access_denied));
        else if (error instanceof FileNotFoundException) reply.error("NotFoundError", getString(R.string.files_not_found));
        else if (error instanceof JSONException || error instanceof IllegalArgumentException) {
            reply.error("TypeError", getString(R.string.files_invalid_arguments));
        } else reply.error("OperationError", getString(R.string.files_operation_failed));
    }

    void handle(String op, JSONObject args, Reply reply) {
        try {
            if (closed) throw new FileError("AbortError", getString(R.string.files_page_closed));
            if ("fs.pick".equals(op)) pick(args, reply);
            else reply.success(execute(op, args));
        } catch (Exception error) {
            fail(reply, error);
        }
    }

    private Intent pickerIntent(String mode, JSONObject args) {
        Intent intent;
        switch (mode) {
            case "directory":
                intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                // 初次优先定位到文档目录，之后沿用系统选择器记住的位置。
                if (roots.getAll().isEmpty()) {
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:" + Environment.DIRECTORY_DOCUMENTS));
                }
                break;
            case "open":
                intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, args.optBoolean("multiple"));
                break;
            case "save":
                intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(FILE_MIME);
                String suggested = args.optString("suggestedName");
                if (!suggested.isEmpty()) intent.putExtra(Intent.EXTRA_TITLE, checkName(suggested));
                break;
            default:
                throw new IllegalArgumentException();
        }
        return intent.addFlags(READ | WRITE);
    }

    private void pick(JSONObject args, Reply reply) throws JSONException, FileError {
        String mode = args.getString("mode");
        Intent intent = pickerIntent(mode, args);
        Picker pending = new Picker("directory".equals(mode), reply);
        if (!picker.compareAndSet(null, pending)) throw new FileError("InvalidStateError", getString(R.string.files_picker_open));
        activity.runOnUiThread(() -> {
            if (closed || picker.get() != pending) return;
            try {
                activity.startActivityForResult(intent, pending.requestCode);
            } catch (RuntimeException error) {
                if (picker.compareAndSet(pending, null)) reply.error("NotSupportedError", getString(R.string.files_picker_unavailable));
            }
        });
    }

    void onResult(int requestCode, int resultCode, Intent data) {
        Picker pending = picker.get();
        if (pending == null || pending.requestCode != requestCode || !picker.compareAndSet(pending, null)) return;
        if (resultCode != Activity.RESULT_OK || data == null) {
            pending.reply.error("AbortError", getString(R.string.files_selection_canceled));
            return;
        }
        try {
            io.execute(() -> completePick(pending, data));
        } catch (RejectedExecutionException error) {
            pending.reply.error("AbortError", getString(R.string.files_page_closed));
        }
    }

    private void completePick(Picker pending, Intent data) {
        if (closed) return;
        try {
            JSONArray entries = new JSONArray();
            ClipData clip = data.getClipData();
            if (pending.directory || clip == null) {
                entries.put(selected(data.getData(), pending.directory, data.getFlags()));
            } else {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    entries.put(selected(clip.getItemAt(i).getUri(), false, data.getFlags()));
                }
            }
            pending.reply.success(entries);
        } catch (Exception error) {
            fail(pending.reply, error);
        }
    }

    private JSONObject selected(Uri uri, boolean directory, int flags) throws IOException, JSONException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new SecurityException();
        if (directory) {
            if (!DocumentsContract.isTreeUri(uri)) throw new SecurityException();
            // 仅目录会被写入最近工作区。单文件导入和另存为无需占用持久授权名额。
            if ((flags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                resolver.takePersistableUriPermission(uri, flags & (READ | WRITE));
            }
            uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
            String key = uri.toString();
            String id = roots.getString(key, null);
            if (id == null) {
                id = UUID.randomUUID().toString();
                roots.edit().putString(key, id).putString(id, key).apply();
            }
            register(id, uri);
        } else if (!DocumentsContract.isDocumentUri(activity, uri)) {
            throw new SecurityException();
        }
        return stat(uri);
    }

    private void register(String id, Uri uri) {
        documents.put(id, uri);
        ids.put(uri, id);
    }

    private Uri lookup(String id) {
        Uri uri = documents.get(id);
        if (uri != null) return uri;
        // 页面只能回传随机句柄，不能直接传入路径或任意 content URI。
        if (id.length() != 36 || id.indexOf(':') >= 0) return null;
        String saved = roots.getString(id, null);
        if (saved == null) return null;
        uri = Uri.parse(saved);
        register(id, uri);
        return uri;
    }

    private Uri document(String id) {
        Uri uri = lookup(id);
        if (uri == null) throw new SecurityException();
        return uri;
    }

    private boolean permitted(Uri uri, boolean writable) {
        return uri != null && activity.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                writable ? READ | WRITE : READ) == PackageManager.PERMISSION_GRANTED;
    }

    private Object execute(String op, JSONObject args) throws IOException, JSONException {
        if ("fs.permission".equals(op)) {
            return permitted(lookup(args.getString("id")), args.optBoolean("writable")) ? "granted" : "denied";
        }
        if (args.has("streamId")) return stream(op, args);
        Uri uri = document(args.getString("id"));
        switch (op) {
            case "fs.stat": return stat(uri);
            case "fs.list": return list(uri);
            case "fs.child": return child(uri, args);
            case "fs.remove": return remove(uri, args);
            case "fs.same": return same(uri, document(args.getString("target")));
            case "fs.resolve": return resolve(uri, document(args.getString("target")));
            case "fs.openRead": return openStream(readers, input(uri));
            case "fs.openWrite":
                if (!permitted(uri, true)) throw new SecurityException();
                return openStream(writers, draft(uri, args.optBoolean("keepExistingData")));
            default: throw new FileError("NotSupportedError", getString(R.string.files_unsupported_operation));
        }
    }

    private static boolean same(Uri left, Uri right) {
        return Objects.equals(left.getAuthority(), right.getAuthority())
                && Objects.equals(DocumentsContract.getDocumentId(left), DocumentsContract.getDocumentId(right));
    }

    private Object resolve(Uri parent, Uri child) throws IOException, JSONException {
        if (same(parent, child)) return new JSONArray();
        if (!Objects.equals(parent.getAuthority(), child.getAuthority())) return JSONObject.NULL;
        if (Build.VERSION.SDK_INT >= 29 && !DocumentsContract.isChildDocument(resolver, parent, child)) {
            return JSONObject.NULL;
        }
        // 两个选择器可能分别选中父目录和子目录，需要在父目录授权下重新解析目标路径。
        Uri target = DocumentsContract.buildDocumentUriUsingTree(parent, DocumentsContract.getDocumentId(child));
        DocumentsContract.Path path;
        try {
            path = DocumentsContract.findDocumentPath(resolver, target);
        } catch (SecurityException | FileNotFoundException error) {
            // Android 9 没有公开 isChildDocument，树外的目标会被提供器拒绝。
            if (Build.VERSION.SDK_INT < 29 && permitted(parent, false)) return JSONObject.NULL;
            throw error;
        }
        if (path == null) throw new IOException();
        List<String> segments = path.getPath();
        int start = segments.indexOf(DocumentsContract.getDocumentId(parent));
        if (start < 0) return JSONObject.NULL;
        JSONArray names = new JSONArray();
        for (int i = start + 1; i < segments.size(); i++) {
            Uri segment = DocumentsContract.buildDocumentUriUsingTree(parent, segments.get(i));
            names.put(stat(segment).getString("name"));
        }
        return names;
    }

    private static String checkName(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(0) >= 0) {
            throw new IllegalArgumentException();
        }
        return name;
    }

    private JSONObject entry(Cursor cursor, Uri uri) throws JSONException {
        String type = cursor.getString(2);
        String id = ids.get(uri);
        if (id == null) {
            id = UUID.randomUUID().toString();
            register(id, uri);
        }
        return new JSONObject().put("id", id).put("name", checkName(cursor.getString(1)))
                .put("kind", Document.MIME_TYPE_DIR.equals(type) ? "directory" : "file")
                .put("type", type == null ? "" : type)
                .put("size", cursor.isNull(3) ? JSONObject.NULL : cursor.getLong(3))
                .put("lastModified", cursor.getLong(4));
    }

    private JSONObject stat(Uri uri) throws IOException, JSONException {
        try (Cursor cursor = resolver.query(uri, COLUMNS, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new FileNotFoundException();
            return entry(cursor, uri);
        }
    }

    private Cursor children(Uri parent) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
        Cursor cursor = resolver.query(uri, COLUMNS, null, null, null);
        if (cursor == null) throw new FileNotFoundException();
        if (cursor.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)
                || cursor.getExtras().containsKey(DocumentsContract.EXTRA_ERROR)) {
            cursor.close();
            throw new FileError("NotReadableError", getString(R.string.files_loading_directory));
        }
        return cursor;
    }

    private JSONObject childEntry(Cursor cursor, Uri parent) throws JSONException {
        return entry(cursor, DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0)));
    }

    private JSONArray list(Uri parent) throws IOException, JSONException {
        JSONArray entries = new JSONArray();
        try (Cursor cursor = children(parent)) {
            while (cursor.moveToNext()) entries.put(childEntry(cursor, parent));
        }
        return entries;
    }

    private JSONObject find(Uri parent, String name) throws IOException, JSONException {
        try (Cursor cursor = children(parent)) {
            while (cursor.moveToNext()) {
                if (Objects.equals(name, cursor.getString(1))) return childEntry(cursor, parent);
            }
        }
        return null;
    }

    private JSONObject child(Uri parent, JSONObject args) throws IOException, JSONException {
        String name = checkName(args.getString("name"));
        String kind = args.getString("kind");
        JSONObject result = find(parent, name);
        if (result == null) {
            if (!args.optBoolean("create")) throw new FileNotFoundException();
            String type = "directory".equals(kind) ? Document.MIME_TYPE_DIR : FILE_MIME;
            Uri created = DocumentsContract.createDocument(resolver, parent, type, name);
            if (created == null) throw new IOException();
            result = stat(created);
            // 部分提供器会自动给文件重命名。Git 索引、对象和锁文件必须严格同名。
            if (!Objects.equals(name, result.getString("name"))) {
                DocumentsContract.deleteDocument(resolver, created);
                throw new FileError("InvalidModificationError", getString(R.string.files_invalid_name));
            }
        }
        if (!Objects.equals(kind, result.getString("kind"))) throw new FileError("TypeMismatchError", getString(R.string.files_type_mismatch));
        return result;
    }

    private boolean remove(Uri parent, JSONObject args) throws IOException, JSONException {
        JSONObject result = find(parent, checkName(args.getString("name")));
        if (result == null) throw new FileNotFoundException();
        Uri uri = document(result.getString("id"));
        if ("directory".equals(result.getString("kind")) && !args.optBoolean("recursive")) {
            try (Cursor cursor = children(uri)) {
                if (cursor.moveToFirst()) throw new FileError("InvalidModificationError", getString(R.string.files_directory_not_empty));
            }
        }
        if (!DocumentsContract.deleteDocument(resolver, uri)) throw new IOException();
        return true;
    }

    private InputStream input(Uri uri) throws IOException {
        InputStream stream = resolver.openInputStream(uri);
        if (stream == null) throw new IOException();
        return stream;
    }

    private static final class Draft implements Closeable {
        final Uri target;
        final RandomAccessFile content;

        Draft(Uri target, RandomAccessFile content) {
            this.target = target;
            this.content = content;
        }

        @Override
        public void close() throws IOException {
            content.close();
        }
    }

    private Draft draft(Uri uri, boolean keepExistingData) throws IOException {
        // SAF 没有统一的事务式文件替换。写入先暂存在私有目录，提交前不截断原文档。
        File file = File.createTempFile("editor-", ".tmp", activity.getCacheDir());
        RandomAccessFile content = new RandomAccessFile(file, "rw");
        try {
            // 打开后立即移除目录项，关闭描述符或进程退出时自动释放暂存内容。
            if (!file.delete()) throw new IOException();
            if (keepExistingData) {
                try (InputStream existing = input(uri)) {
                    int count;
                    while ((count = existing.read(buffer)) != -1) content.write(buffer, 0, count);
                }
                content.seek(0);
            }
            return new Draft(uri, content);
        } catch (IOException | RuntimeException error) {
            content.close();
            throw error;
        }
    }

    private void commit(Draft draft) throws IOException {
        try (Draft pending = draft) {
            pending.content.seek(0);
            try (OutputStream out = resolver.openOutputStream(pending.target, "wt")) {
                if (out == null) throw new IOException();
                int count;
                while ((count = pending.content.read(buffer)) != -1) out.write(buffer, 0, count);
            }
        }
    }

    private static long offset(JSONObject args, String key) throws JSONException {
        long value = args.getLong(key);
        if (value < 0 || value > MAX_SAFE_INTEGER || value != args.getDouble(key)) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static <T extends Closeable> String openStream(Map<String, T> streams, T resource) {
        String id = UUID.randomUUID().toString();
        streams.put(id, resource);
        return id;
    }

    private String readChunk(String id) throws IOException {
        InputStream reader = readers.get(id);
        if (reader == null) throw new FileError("InvalidStateError", getString(R.string.files_reader_closed));
        int count = reader.read(buffer);
        return count == -1 ? "" : Base64.encodeToString(buffer, 0, count, Base64.NO_WRAP);
    }

    private Object stream(String op, JSONObject args) throws IOException, JSONException {
        String id = args.getString("streamId");
        if ("fs.read".equals(op)) return readChunk(id);
        if ("fs.closeRead".equals(op) || "fs.abort".equals(op)) {
            Closeable resource = "fs.closeRead".equals(op) ? readers.remove(id) : writers.remove(id);
            if (resource != null) resource.close();
            return true;
        }
        Draft pending = writers.get(id);
        if (pending == null) throw new FileError("InvalidStateError", getString(R.string.files_writer_closed));
        switch (op) {
            case "fs.write":
                String data = args.getString("data");
                if (data.length() > buffer.length / 3 * 4) throw new IllegalArgumentException();
                pending.content.write(Base64.decode(data, Base64.NO_WRAP));
                break;
            case "fs.seek":
                pending.content.seek(offset(args, "position"));
                break;
            case "fs.truncate":
                pending.content.setLength(offset(args, "size"));
                break;
            case "fs.commit":
                writers.remove(id);
                commit(pending);
                break;
            default: throw new FileError("NotSupportedError", getString(R.string.files_unsupported_stream_action));
        }
        return true;
    }

    private static void closeAll(Map<String, ? extends Closeable> resources) {
        for (Closeable resource : resources.values()) {
            try {
                resource.close();
            } catch (IOException ignored) {
                // 页面销毁时仍需继续释放其余句柄。
            }
        }
        resources.clear();
    }

    @Override
    public void close() {
        closed = true;
        Picker pending = picker.getAndSet(null);
        if (pending != null) pending.reply.error("AbortError", getString(R.string.files_page_closed));
        closeAll(readers);
        closeAll(writers);
        documents.clear();
        ids.clear();
    }
}
