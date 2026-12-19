package dev.sayhi.agent.worker.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.git.GitRepository;
import dev.sayhi.agent.worker.ProjectProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 启动时固定本次运行的代码与角色资料。示例按内容取版本，外部仓库只读取已提交的文件。 */
@Component
public class WorkspaceProvider {
    private final ProjectProperties settings;
    private final Revision revision;
    private final Path snapshots;

    public record Revision(String codeSha, String agentSha, String configHash, String piVersion) {}

    public WorkspaceProvider(ProjectProperties settings, ObjectMapper json,
                             @Value("${sayhi.hub.self-review:false}") boolean selfReview)
            throws IOException, InterruptedException {
        this.settings = settings;
        snapshots = settings.dataDir().toAbsolutePath().resolve("workspaces");
        Files.createDirectories(snapshots);
        boolean demo = empty(settings.sourceDir());
        if (demo != empty(settings.definitionsDir())) {
            throw new IllegalArgumentException("请同时设置 SAYHI_SOURCE_DIR 和 SAYHI_DEFINITIONS_DIR，或同时留空使用示例");
        }
        String code;
        String agents;
        if (selfReview || demo) {
            Path sourceRoot = selfReview ? settings.sourceDir() : Path.of("examples/notes");
            var files = selfReview ? GitRepository.workingFiles(sourceRoot).stream().filter(this::reviewSource).toList()
                    : List.of("AGENTS.md", "src/main/java/dev/sayhi/notes/NoteService.java");
            code = snapshot("source", sourceRoot, files);
            var documents = new ArrayList<>(settings.requiredDocs());
            for (var role : settings.roles().values()) {
                documents.add("agents/" + role.directory() + "/AGENTS.md");
            }
            agents = snapshot("definitions", selfReview ? settings.definitionsDir() : Path.of("sayhi-agents"), documents);
        } else {
            code = GitRepository.head(settings.sourceDir());
            agents = GitRepository.head(settings.definitionsDir());
        }
        String version = piVersion(json);
        String config = "review-v1|" + new TreeMap<>(settings.roles()) + "|" + settings.requiredDocs() + "|" + version;
        revision = new Revision(code, agents, ContentHash.sha256(config), version);
        if (!demo && !selfReview) {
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

    // 只复制清单中的公开源码。示例与自评均以文件内容作为版本。
    private String snapshot(String type, Path directory, List<String> files) throws IOException {
        Path root = directory.toRealPath();
        var contents = new TreeMap<String, String>();
        for (String name : files) {
            Path file = root.resolve(name).toRealPath();
            if (!file.equals(root.resolve(name)) || !file.startsWith(root)) {
                throw new IOException("快照只允许目录内的普通文件");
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

    // Hub 启动时只读取版本资料。首个角色真正发言前，不执行 Pi。
    private String piVersion(ObjectMapper json) throws IOException {
        Path executable = settings.piExecutable().toRealPath();
        if (!Files.isExecutable(executable)) throw new IOException("Pi 文件不可执行，请检查 SAYHI_PI_EXECUTABLE");
        if (executable.endsWith("dist/bundle/cli.js")) {
            Path manifest = executable.resolveSibling("../../package.json").normalize();
            return json.readTree(manifest.toFile()).required("version").asText();
        }
        // 自定义启动脚本或独立二进制没有标准 npm 清单，按文件内容区分版本。
        return "custom-" + ContentHash.sha256(executable).substring(0, 16);
    }

    private boolean reviewSource(String name) {
        return List.of("AGENTS.md", "README.md", "pom.xml", "scripts/handoff.mjs", "scripts/handoff-report.mjs",
                "scripts/handoff-guard.mjs", "scripts/handoff-evidence.mjs", "scripts/handoff-chain.mjs",
                "scripts/handoff-snapshot.mjs", "scripts/handoff-git.mjs", "scripts/develop.mjs",
                "scripts/handoff-hub.mjs", "scripts/handoff-release.mjs", "scripts/handoff-client.mjs",
                "scripts/handoff-delivery.mjs", "scripts/handoff-board.mjs", "scripts/handoff-pr.mjs").contains(name)
                || name.matches("sayhi-agent-[a-z-]+/pom\\.xml")
                || name.matches("sayhi-agent-[a-z-]+/src/main/java/dev/sayhi/agent/[a-zA-Z0-9_/]+\\.java")
                || name.matches("sayhi-agent-(hub|platform)/src/main/resources/schema\\.sql")
                || name.matches("sayhi-agent-web/src/main/resources/(static/|platform/)?[a-zA-Z0-9-]+\\.(js|html|css)")
                || name.equals("sayhi-agent-tools/src/main/resources/pi/read-scope.mjs");
    }
}
