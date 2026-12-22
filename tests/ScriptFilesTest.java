package cn.mxecy.gtools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Stream;

public final class ScriptFilesTest {
    public static void main(String[] args) throws IOException {
        Path root = Files.createTempDirectory("script-files-test");
        try {
            checkStorage(root);
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    private static void checkStorage(Path root) throws IOException {
        ScriptFiles files = new ScriptFiles(root.toFile());
        String id = "../../父目录\n../脚本/一";
        Path first = files.directory(id);
        equal(root.resolve("userscripts"), first.normalize().getParent());
        equal(Collections.emptyList(), files.installed());

        String source = "console.log('中文');";
        String dependency = "const label = '依赖';";
        String metadata = "{\"name\":\"测试\"}";
        files.install(files.prepare(source, dependency, metadata), id, null);
        files.prepare("unfinished", "", "{}");
        files = new ScriptFiles(root.toFile());
        equal(first, files.directory(id));
        equal(Collections.singletonList(first), files.installed());
        equal(source, ScriptFiles.source(first));
        equal(dependency, ScriptFiles.dependencies(first));
        equal(metadata, ScriptFiles.metadata(first));
        equal(source, new String(Files.readAllBytes(first.resolve("main.user.js")), StandardCharsets.UTF_8));

        files.install(files.prepare("other", dependency, metadata), "other", null);
        Path other = files.directory("other");
        files.install(files.prepare("second", "", "{}"), id, id);
        equal("second", ScriptFiles.source(first));
        equal("", ScriptFiles.dependencies(first));
        equal("{}", ScriptFiles.metadata(first));

        // 在正式切换前模拟暂存目录丢失，安装失败时旧版本应立即可用。
        Path staged = files.prepare("broken", "", "{}");
        ScriptFiles.discard(staged);
        try {
            files.install(staged, id, id);
            throw new AssertionError("Installed missing files");
        } catch (IOException expected) {
            equal("second", ScriptFiles.source(first));
        }
        // 改名时分别模拟切换前和切换后退出，重开时只允许一个版本生效。
        Path renamed = files.directory("new");
        Path backup = first.resolveSibling(".old-" + first.getFileName() + "." + renamed.getFileName());
        Files.move(first, backup);
        equal(2, files.installed().size());
        equal("second", ScriptFiles.source(first));
        Files.move(first, backup);
        files.install(files.prepare("ready", "", "{}"), "new", null);
        equal(2, files.installed().size());
        equal(false, Files.exists(first));
        equal(false, Files.exists(backup));
        equal("ready", ScriptFiles.source(renamed));

        files.install(files.prepare("renamed", "", "{}"), id, "new");
        equal(false, Files.exists(renamed));
        equal("renamed", ScriptFiles.source(first));
        files.remove(id);
        files = new ScriptFiles(root.toFile());
        equal(Collections.singletonList(other), files.installed());
        equal("other", ScriptFiles.source(other));
        equal(dependency, ScriptFiles.dependencies(other));
        equal(metadata, ScriptFiles.metadata(other));
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
