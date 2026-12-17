package dev.sayhi.agent.worker.workspace;

import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.git.GitRepository;
import dev.sayhi.agent.worker.ProjectProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/** 启动时固定本次运行的代码与角色资料。示例按内容取版本，外部仓库只读取已提交的文件。 */
@Component
public class WorkspaceProvider {
    private final ProjectProperties settings;
    private final Revision revision;
    private final Path snapshots;

    public record Revision(String codeSha, String agentSha, String configHash, String piVersion) {}

    public WorkspaceProvider(ProjectProperties settings) throws IOException, InterruptedException {
        this.settings = settings;
        snapshots = settings.dataDir().toAbsolutePath().resolve("workspaces");
        Files.createDirectories(snapshots);
        boolean demo = empty(settings.sourceDir());
        if (demo != empty(settings.definitionsDir())) {
            throw new IllegalArgumentException("请同时设置 SAYHI_SOURCE_DIR 和 SAYHI_DEFINITIONS_DIR，或同时留空使用示例");
        }
        String code;
        String agents;
        if (demo) {
            code = example("source", Path.of("examples/notes"),
                    List.of("AGENTS.md", "src/main/java/dev/sayhi/notes/NoteService.java"));
            var documents = new ArrayList<>(settings.requiredDocs());
            for (var role : settings.roles().values()) {
                documents.add("agents/" + role.directory() + "/AGENTS.md");
            }
            agents = example("definitions", Path.of("sayhi-agents"), documents);
        } else {
            code = GitRepository.head(settings.sourceDir());
            agents = GitRepository.head(settings.definitionsDir());
        }
        String version = piVersion();
        String config = "review-v1|" + new TreeMap<>(settings.roles()) + "|" + settings.requiredDocs() + "|" + version;
        revision = new Revision(code, agents, ContentHash.sha256(config), version);
        if (!demo) {
            var paths = Files.isRegularFile(settings.sourceDir().resolve("AGENTS.md"))
                    ? List.of("*.java", "AGENTS.md") : List.of("*.java");
            GitRepository.export(settings.sourceDir(), code, source(), paths, this::included);
            GitRepository.export(settings.definitionsDir(), agents, definitions(), List.of("*.md"), this::included);
        }
        for (String name : List.of("pm", "backend", "qa")) {
            if (!settings.roles().containsKey(name)) {
                throw new IllegalStateException("缺少评审角色 " + name);
            }
        }
        for (var role : settings.roles().values()) {
            requireFile(definitions().resolve("agents").resolve(role.directory()).resolve("AGENTS.md"));
            if (role.includeProjectGuide()) {
                requireFile(source().resolve("AGENTS.md"));
            }
        }
        for (String document : settings.requiredDocs()) {
            requireFile(definitions().resolve(document));
        }
    }

    public Revision revision() {
        return revision;
    }

    public Path source() {
        return snapshots.resolve("source-" + revision.codeSha());
    }

    public Path definitions() {
        return snapshots.resolve("definitions-" + revision.agentSha());
    }

    public Path runDirectory(String runId) {
        return settings.dataDir().toAbsolutePath().resolve("runs").resolve(runId);
    }

    public Path attachment(String runId, int fileNo) {
        return runDirectory(runId).resolve("attachments").resolve(fileNo + ".txt");
    }

    private void requireFile(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("缺少评审资料 " + file);
        }
    }

    private boolean empty(Path directory) {
        return directory == null || directory.toString().isBlank();
    }

    // 只复制列出的示例文件，解压源码包后无需初始化 Git，也不会扫描用户的工作目录。
    private String example(String type, Path directory, List<String> files) throws IOException {
        Path root = directory.toRealPath();
        var contents = new TreeMap<String, String>();
        for (String name : files) {
            Path file = root.resolve(name).toRealPath();
            if (!file.startsWith(root)) {
                throw new IOException("示例文件超出目录范围");
            }
            contents.put(root.relativize(file).toString(), Files.readString(file));
        }
        var fingerprint = new StringBuilder();
        contents.forEach((name, text) -> fingerprint.append(name).append('=').append(ContentHash.sha256(text)).append('\n'));
        String sha = ContentHash.sha256(fingerprint.toString());
        Path target = snapshots.resolve(type + "-" + sha);
        if (!Files.isDirectory(target)) {
            Path staging = Files.createTempDirectory(snapshots, "staging-");
            for (var entry : contents.entrySet()) {
                Path file = staging.resolve(entry.getKey());
                Files.createDirectories(file.getParent());
                Files.writeString(file, entry.getValue());
            }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        }
        return sha;
    }

    private boolean included(String name) {
        return name.endsWith(".java") || name.equals("AGENTS.md") || settings.requiredDocs().contains(name)
                || name.startsWith("shared/") || name.matches("agents/[^/]+/(AGENTS\\.md|rules/.+\\.md)");
    }

    private String piVersion() throws IOException, InterruptedException {
        String executable = settings.piExecutable().toAbsolutePath().toString();
        Process pi = new ProcessBuilder(executable, "--version").start();
        String version = new String(pi.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (pi.waitFor() != 0 || version.isBlank()) {
            throw new IOException("无法获取版本，请检查 " + executable + " 和仓库配置");
        }
        return version;
    }
}
