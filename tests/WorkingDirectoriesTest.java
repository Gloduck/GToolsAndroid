package cn.mxecy.gtools;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;

public final class WorkingDirectoriesTest {
    public static void main(String[] args) throws IOException {
        // 使用容器内的临时目录，直接验证选择器和手输路径共用的文件系统行为。
        File root = Files.createTempDirectory("executor-paths").toFile();
        File projects = new File(root, "projects");
        WorkingDirectories directories = new WorkingDirectories(projects);
        File shared = directory(root, "共享 空间");
        File hidden = directory(shared, ".hidden");
        File beta = directory(shared, "Beta");
        File alpha = directory(shared, "alpha");
        File plain = directory(shared, "测试 项目");
        File spaced = directory(shared, "测试 项目 ");
        File document = Files.createFile(shared.toPath().resolve("readme.txt")).toFile();

        equal(shared, directories.initial(shared.getPath()));
        String pasted = "  " + shared.getPath() + "  ";
        equal(shared, directories.initial(pasted));
        equal(shared, directories.prepare(pasted));
        equal(spaced, directories.initial(spaced.getPath()));
        File[] entries = directories.children(shared);
        File[] expected = {hidden, alpha, beta, plain, spaced};
        if (!Arrays.equals(entries, expected)) {
            throw new AssertionError("Unexpected directory listing: " + Arrays.toString(entries));
        }
        for (File entry : entries) equal(entry, directories.prepare(entry.getPath()));
        expectFailure(document.getPath(), () -> directories.children(document));

        File missing = new File(shared, "missing");
        for (String input : new String[] {"", "   ", "relative/path", "content://example/tree/123",
                shared.getPath() + "\0invalid", document.getPath(), missing.getPath()}) {
            equal(projects, directories.initial(input));
            expectFailure(input, () -> directories.prepare(input));
        }
        if (missing.exists()) throw new AssertionError("Unexpected creation of " + missing);

        // 浏览默认目录时不能写入磁盘，只有确认启动后才创建。
        equal(projects, directories.initial(projects.getPath()));
        if (directories.children(projects).length != 0 || projects.exists()) {
            throw new AssertionError("Default directory created while browsing");
        }
        equal(projects, directories.prepare(projects.getPath()));
        if (!projects.isDirectory()) throw new AssertionError("Default directory missing");
        equal(projects, directories.prepare(projects.getPath()));
    }

    private static File directory(File parent, String name) throws IOException {
        return Files.createDirectory(parent.toPath().resolve(name)).toFile();
    }

    private static void equal(File expected, File actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static void expectFailure(String input, Operation operation) {
        try {
            operation.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected IOException for invalid working directory " + input);
    }

    private interface Operation {
        void run() throws IOException;
    }
}
