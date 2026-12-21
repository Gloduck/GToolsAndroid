package cn.mxecy.gtools;

import static cn.mxecy.gtools.AppLanguage.getString;

import dalvik.system.InMemoryDexClassLoader;
import dev.executor.core.ShellRuntime;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** 复用站点发布的 Android 执行器。原生只承载当前用户明确启动的一次会话。 */
final class ExecutorEngine implements Closeable {
    private final EditorAddress address;
    private final File directory;
    private final boolean root;
    // 长时间运行时分批移走最早的日志，保留当前输出的上下文。
    private final ByteArrayOutputStream recent = new ByteArrayOutputStream() {
        private static final int WINDOW = 256 * 1024;

        @Override public synchronized void write(byte[] bytes, int offset, int length) {
            if (count + length > WINDOW) {
                int drop = Math.min(count, Math.max(WINDOW / 4, count + length - WINDOW));
                while (drop < count && (buf[drop] & 0xc0) == 0x80) drop++;
                System.arraycopy(buf, drop, buf, 0, count - drop);
                count -= drop;
            }
            super.write(bytes, offset, length);
        }
    };
    private volatile boolean stopped;
    private volatile HttpURLConnection loading;
    private AutoCloseable server;

    ExecutorEngine(EditorAddress address, File directory, boolean root) {
        this.address = address;
        this.directory = directory;
        this.root = root;
    }

    /** 只交付配对所需的字段，不让启动服务返回的其他数据进入页面。 */
    static final class Connection {
        final String url;
        final String token;

        Connection(JSONObject info) throws IOException, JSONException {
            url = info.getString("url");
            token = info.getString("token");
            if (!url.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}") || !token.matches("[a-zA-Z0-9_-]{32,128}")) {
                throw new IOException(getString(R.string.executor_invalid_connection));
            }
        }
    }

    private void checkRunning() throws IOException {
        if (stopped) throw new IOException(getString(R.string.executor_stopped));
    }

    private byte[] read(String url, int max) throws IOException {
        // 不随跳转切换代码来源，不带 WebView 的登录凭据。
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        loading = http;
        try {
            http.setConnectTimeout(10000);
            http.setReadTimeout(15000);
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setRequestProperty("Cache-Control", "no-cache");
            checkRunning();
            int code = http.getResponseCode();
            if (code != 200) throw new IOException(getString(R.string.executor_download_failed, code));
            try (InputStream input = http.getInputStream(); ByteArrayOutputStream data = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkRunning();
                    if (data.size() + count > max) throw new IOException(getString(R.string.executor_file_too_large));
                    data.write(buffer, 0, count);
                }
                return data.toByteArray();
            }
        } finally {
            loading = null;
            http.disconnect();
        }
    }

    private byte[] download() throws Exception {
        String base = address.executorBase();
        byte[] dex = read(base + "executor.dex", 1048576);
        String checksum = new String(read(base + "executor.dex.sha256", 256), StandardCharsets.US_ASCII).trim();
        StringBuilder sum = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(dex)) {
            sum.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        if (!checksum.equalsIgnoreCase(sum + "  executor.dex") || dex.length < 112 ||
                dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n') {
            throw new IOException(getString(R.string.executor_file_invalid));
        }
        return dex;
    }

    Connection start() throws Exception {
        if (!directory.isDirectory() || !directory.canRead()) throw new IOException(getString(R.string.executor_check_directory));
        // 用内存加载替代终端脚本依赖的 curl/wget 和磁盘上可写的 DEX。
        byte[] dex = download();
        checkRunning();
        ClassLoader loader = new InMemoryDexClassLoader(ByteBuffer.wrap(dex), getClass().getClassLoader());
        Class<?> configClass = loader.loadClass("dev.executor.core.ExecutorConfig");
        Object config = configClass.getConstructor(String.class, String.class, int.class, File.class,
                String.class, String.class, String.class).newInstance(address.origin, "127.0.0.1", 0, directory, "", "", "zh-CN");
        ShellRuntime shell = (ShellRuntime) loader.loadClass("dev.executor.android.AndroidShell").getConstructor().newInstance();
        if (root) shell = new RootSession(shell);
        Class<?> serverClass = loader.loadClass("dev.executor.core.ExecutorServer");
        PrintStream terminal = new PrintStream(recent, true, "UTF-8");
        synchronized (this) {
            checkRunning();
            server = (AutoCloseable) serverClass.getConstructor(configClass, ShellRuntime.class, PrintStream.class)
                    .newInstance(config, shell, terminal);
            serverClass.getMethod("startExecutor").invoke(server);
            return new Connection((JSONObject) serverClass.getMethod("connection").invoke(server));
        }
    }

    String logs() {
        return new String(recent.toByteArray(), StandardCharsets.UTF_8);
    }

    void cancel() { stopped = true; }

    @Override public void close() {
        cancel();
        HttpURLConnection http = loading;
        if (http != null) http.disconnect();
        AutoCloseable current;
        synchronized (this) {
            current = server;
            server = null;
        }
        if (current != null) {
            try { current.close(); } catch (Exception ignored) { /* 会话已失效，不再交付任何凭据。 */ }
        }
        recent.reset();
    }

    // 只在用户选择本次 Root 会话后使用设备已有的授权管理器，服务和网页本身仍按应用身份运行。
    private final class RootSession implements ShellRuntime {
        private final ShellRuntime delegate;
        RootSession(ShellRuntime delegate) throws IOException, InterruptedException {
            this.delegate = delegate;
            java.lang.Process probe;
            try {
                probe = new ProcessBuilder("su", "-c", "id -u").start();
            } catch (IOException e) {
                throw new IOException(getString(R.string.executor_no_root_manager));
            }
            try {
                if (!probe.waitFor(35, TimeUnit.SECONDS) || probe.exitValue() != 0 ||
                        probe.getInputStream().read() != '0') throw new IOException(getString(R.string.executor_root_denied));
            } finally {
                probe.destroy();
            }
        }

        @Override public String runtime() { return delegate.runtime(); }
        @Override public String platform() { return delegate.platform(); }
        @Override public java.lang.Process start(String command, File cwd) throws IOException {
            if (stopped) throw new IOException(getString(R.string.executor_session_closed));
            String script = "cd " + quote(cwd.getPath()) + " || exit 1\n" + command;
            return delegate.start("exec su -c " + quote(script), cwd);
        }
        private String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }
        @Override public void verifyGroup(int pid) throws IOException { delegate.verifyGroup(pid); }
        @Override public boolean hasBusinessProcesses(int group) throws IOException { return delegate.hasBusinessProcesses(group); }
    }
}
