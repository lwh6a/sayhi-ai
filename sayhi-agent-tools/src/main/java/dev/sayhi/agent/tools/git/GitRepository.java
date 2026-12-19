package dev.sayhi.agent.tools.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 只读访问指定提交。快照在完整解压后才对执行中的角色可见。 */
public final class GitRepository {
    private GitRepository() {}

    public static String head(Path repo) throws IOException, InterruptedException {
        Process git = new ProcessBuilder("git", "-C", repo.toString(), "rev-parse", "HEAD").start();
        String sha = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (git.waitFor() != 0 || sha.isBlank()) {
            throw new IOException("无法获取版本，请检查 git 和仓库配置");
        }
        return sha;
    }

    public static void export(Path repo, String sha, Path target, List<String> paths, Predicate<String> included)
            throws IOException, InterruptedException {
        if (Files.isDirectory(target)) {
            return;
        }
        Path snapshots = target.getParent();
        Path staging = Files.createTempDirectory(snapshots, "staging-");
        Path archive = Files.createTempFile(snapshots, "archive-", ".zip");
        try {
            ProcessBuilder git = new ProcessBuilder("git", "-C", repo.toString(), "archive", "--format=zip",
                    "--output=" + archive, sha, "--");
            git.command().addAll(paths);
            if (git.start().waitFor() != 0) {
                throw new IOException("无法从指定提交导出源码或角色文档 " + repo);
            }
            try (var zip = new ZipInputStream(Files.newInputStream(archive))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (entry.isDirectory() || !included.test(name)) {
                        continue;
                    }
                    Path dest = staging.resolve(name).normalize();
                    if (!dest.startsWith(staging)) {
                        throw new IOException("归档路径越界");
                    }
                    Files.createDirectories(dest.getParent());
                    Files.copy(zip, dest);
                }
            }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(archive);
        }
    }

    /** 包含未提交的新源码，不改动索引。 */
    public static List<String> workingFiles(Path repo) throws IOException, InterruptedException {
        Process git = new ProcessBuilder("git", "-C", repo.toString(), "ls-files", "--cached", "--others",
                "--exclude-standard", "-z").start();
        String names = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (git.waitFor() != 0) throw new IOException("请在 sayhi-ai 的 Git 工作目录启动自评");
        return Arrays.stream(names.split("\0")).filter(name -> Files.isRegularFile(repo.resolve(name))).toList();
    }
}
