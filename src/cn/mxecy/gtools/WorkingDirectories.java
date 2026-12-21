package cn.mxecy.gtools;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;

/** 普通和 Root 执行器都要先由应用进程进入真实目录，不能使用 SAF 的文档 URI。 */
final class WorkingDirectories {
    enum Problem { ABSOLUTE_PATH_REQUIRED, UNAVAILABLE, ACCESS_DENIED, CREATE_FAILED }

    static final class DirectoryError extends IOException {
        final Problem problem;

        DirectoryError(Problem problem) {
            super(problem.name());
            this.problem = problem;
        }
    }

    final File projects;

    WorkingDirectories(File projects) {
        this.projects = projects;
    }

    private static File path(String input) throws IOException {
        if (input.indexOf('\0') >= 0) throw new DirectoryError(Problem.ABSOLUTE_PATH_REQUIRED);
        // 目录名可以包含末尾空格，先按原路径查找，再兼容手输或粘贴时多出的空格。
        File candidate = new File(input);
        if (!candidate.isAbsolute() || !candidate.exists()) candidate = new File(input.trim());
        if (!candidate.isAbsolute()) throw new DirectoryError(Problem.ABSOLUTE_PATH_REQUIRED);
        return candidate;
    }

    private static File accessible(File directory) throws IOException {
        if (!directory.isDirectory()) throw new DirectoryError(Problem.UNAVAILABLE);
        if (!directory.canRead() || !directory.canExecute()) throw new DirectoryError(Problem.ACCESS_DENIED);
        return directory;
    }

    private boolean missingProjects(File directory) {
        return Objects.equals(projects, directory) && !directory.exists();
    }

    File initial(String input) {
        try {
            return accessible(path(input));
        } catch (IOException | SecurityException invalid) {
            return projects;
        }
    }

    File[] children(File directory) throws IOException {
        // 浏览和取消不创建目录，首次启动时再创建应用项目目录。
        if (missingProjects(directory)) return new File[0];
        File[] children = accessible(directory).listFiles(File::isDirectory);
        if (children == null) throw new DirectoryError(Problem.ACCESS_DENIED);
        Arrays.sort(children, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        return children;
    }

    File prepare(String input) throws IOException {
        File directory = path(input);
        if (missingProjects(directory) && !directory.mkdir() && !directory.isDirectory()) {
            throw new DirectoryError(Problem.CREATE_FAILED);
        }
        return accessible(directory);
    }
}
