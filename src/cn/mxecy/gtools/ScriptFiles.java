package cn.mxecy.gtools;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** 每个脚本占用一个目录，源码、依赖和来源信息一起替换。 */
final class ScriptFiles {
    private static final String BACKUP = ".old-";
    private static final String TEMPORARY = ".tmp-";
    private static final String SOURCE = "main.user.js";
    private static final String DEPENDENCIES = "dependencies.js";
    private static final String METADATA = "metadata.json";
    private final Path root;

    ScriptFiles(File filesDir) {
        root = filesDir.toPath().resolve("userscripts");
    }

    // 名称和命名空间可能包含路径分隔符，也可能超过文件名长度限制。
    Path directory(String id) {
        return root.resolve(UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString());
    }

    List<Path> installed() throws IOException {
        List<Path> scripts = new ArrayList<>();
        if (!Files.exists(root)) return scripts;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.startsWith(BACKUP)) {
                    // 改名时新旧 ID 不同，只有目标目录尚未就位才恢复原目录。
                    int separator = name.lastIndexOf('.');
                    Path original = root.resolve(name.substring(BACKUP.length(), separator));
                    Path target = root.resolve(name.substring(separator + 1));
                    if (Files.exists(target)) discard(entry);
                    else Files.move(entry, original, ATOMIC_MOVE);
                } else if (name.startsWith(TEMPORARY)) {
                    discard(entry);
                }
            }
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                if (!entry.getFileName().toString().startsWith(".") && Files.isDirectory(entry)) scripts.add(entry);
            }
        }
        return scripts;
    }

    static String source(Path path) throws IOException { return read(path.resolve(SOURCE)); }
    static String metadata(Path path) throws IOException { return read(path.resolve(METADATA)); }

    static String dependencies(Path path) throws IOException {
        Path file = path.resolve(DEPENDENCIES);
        return Files.exists(file) ? read(file) : "";
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    Path prepare(String source, String dependencies, String metadata) throws IOException {
        Files.createDirectories(root);
        Path staged = Files.createTempDirectory(root, TEMPORARY);
        try {
            Files.write(staged.resolve(SOURCE), source.getBytes(StandardCharsets.UTF_8));
            if (!dependencies.isEmpty()) {
                Files.write(staged.resolve(DEPENDENCIES), dependencies.getBytes(StandardCharsets.UTF_8));
            }
            Files.write(staged.resolve(METADATA), metadata.getBytes(StandardCharsets.UTF_8));
            return staged;
        } catch (IOException error) {
            discard(staged);
            throw error;
        }
    }

    void install(Path staged, String id, String previousId) throws IOException {
        Path target = directory(id);
        if (previousId == null) {
            Files.move(staged, target, ATOMIC_MOVE);
            return;
        }
        Path previous = directory(previousId);
        Path backup = root.resolve(BACKUP + previous.getFileName() + "." + target.getFileName());
        Files.move(previous, backup, ATOMIC_MOVE);
        try {
            Files.move(staged, target, ATOMIC_MOVE);
        } catch (IOException error) {
            Files.move(backup, previous, ATOMIC_MOVE);
            throw error;
        }
        discard(backup);
    }

    void remove(String id) throws IOException {
        Path path = directory(id);
        Path removed = root.resolve(TEMPORARY + path.getFileName());
        Files.move(path, removed, ATOMIC_MOVE);
        discard(removed);
    }

    // 只清理本模块写入的文件。清理未完成的临时目录在下次启动时重试。
    static void discard(Path path) {
        for (String name : new String[]{SOURCE, DEPENDENCIES, METADATA}) path.resolve(name).toFile().delete();
        path.toFile().delete();
    }
}
