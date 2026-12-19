package dev.sayhi.agent.hub.development;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 用户只提供需求。允许修改的文件和发布目标由维护者在本机配置。 */
@Component
class DevelopmentCli {
    private static final Logger log = LoggerFactory.getLogger(DevelopmentCli.class);
    record Plan(List<String> sources, List<String> files, String implementation, Long externalTokenLimit) {}
    record Profile(List<String> sources, List<String> files, String implementation, Long externalTokenLimit,
                   Long runTokenLimit, String title, String repository) {
        Plan plan() { return new Plan(sources, files, implementation, externalTokenLimit); }
    }

    private final ProjectProperties project;
    private final ObjectMapper json;
    private final Profile profile;
    private final String fingerprint;
    private final int port;
    private final int platformPort;

    DevelopmentCli(ProjectProperties project, ObjectMapper json, @Value("${server.port}") int port,
                   @Value("${sayhi.hub.platform-endpoint}") URI platform,
                   @Value("${sayhi.hub.self-review:false}") boolean self,
                   @Value("${SAYHI_DEV_PROFILE:}") String config) throws IOException {
        this.project = project;
        this.json = json;
        this.port = port;
        this.platformPort = platform.getPort();
        if (config.isBlank() || !self) {
            profile = null;
            fingerprint = null;
            return;
        }
        byte[] bytes = Files.readAllBytes(Path.of(config));
        fingerprint = ContentHash.sha256(bytes);
        profile = json.readValue(bytes, Profile.class);
        if (profile == null || profile.sources() == null || profile.files() == null || profile.implementation() == null
                || profile.externalTokenLimit() == null || profile.externalTokenLimit() < 1
                || profile.runTokenLimit() != null && profile.runTokenLimit() < 1
                || profile.title() == null || profile.title().isBlank() || profile.title().length() > 160
                || !profile.title().strip().equals(profile.title()) || profile.title().lines().count() != 1
                || !profile.title().equals(SecretRedactor.redact(profile.title()))
                || profile.repository() != null && !profile.repository().matches("[a-zA-Z0-9][\\w-]*/[a-zA-Z0-9][\\w.-]*")) {
            throw new IllegalArgumentException("请核对 SAYHI_DEV_PROFILE 的文件范围、预算、公开标题和 GitHub 仓库");
        }
    }

    boolean enabled() { return profile != null; }
    String fingerprint() { return fingerprint; }

    Profile profile() {
        if (!enabled()) throw new ResponseStatusException(HttpStatus.CONFLICT, "请在自评模式下配置 SAYHI_DEV_PROFILE");
        return profile;
    }

    synchronized JsonNode scope(String key) {
        try {
            return invoke(key, null, profile().plan(), "scope");
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请检查 Git 分支、工作区、授权文件和 Node 环境");
        }
    }

    JsonNode adopt(RunDetail run, String base, String target) {
        String scope = json.valueToTree(profile().plan()).toString();
        var binding = Map.of("runId", run.runId(), "threadId", run.threadId(), "submittedBy", run.submittedBy(),
                "messageSha", ContentHash.sha256(run.message()), "codeSha", run.codeSha(), "agentSha", run.agentSha(),
                "configHash", run.configHash(), "profileSha", ContentHash.sha256(scope));
        return invoke(run.requestId(), null, Map.of("base", base, "target", target, "profile", scope,
                "binding", binding), "adopt");
    }

    JsonNode execute(DevelopmentStore.Job job, String... args) {
        return invoke(job.key(), job, null, args);
    }

    private JsonNode invoke(String key, DevelopmentStore.Job job, Object input, String... args) {
        var command = new ArrayList<>(List.of("node", "scripts/develop.mjs", key));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(project.sourceDir().toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "USER", "LANG", "TMPDIR", "JAVA_HOME", "MAVEN_HOME"));
        env.put("SAYHI_DATA_DIR", project.dataDir().toAbsolutePath().toString());
        env.put("SAYHI_MODE", project.mode().name().toLowerCase(Locale.ROOT));
        env.put("SAYHI_HUB_PORT", Integer.toString(port));
        env.put("SAYHI_PLATFORM_PORT", Integer.toString(platformPort));
        env.put("SAYHI_PROJECT_ID", project.projectId());
        env.put("SAYHI_ENVIRONMENT", project.environment());
        if (job != null && job.phase() != DevelopmentStore.Phase.ADOPT) {
            env.put("SAYHI_DEV_EXPECT_JOB", job.board().required("jobSha").asText());
        }
        if (Set.of("approve", "publish", "pr").contains(args[0])) {
            String proof = job.board().required("review").required("critiqueSha").asText();
            if (!proof.matches("[a-f0-9]{64}")) throw new IllegalStateException("未取得复核回执摘要");
            env.put("SAYHI_DEV_EXPECT_CRITIQUE", proof);
        }
        if (args[0].equals("publish") || args[0].equals("pr")) {
            env.put("GIT_TERMINAL_PROMPT", "0");
            copyVariable(env, "SSH_AUTH_SOCK");
        }
        if (args[0].equals("pr") || args[0].equals("sync-pr")) copyVariable(env, "SAYHI_GITHUB_TOKEN");
        long seconds = switch (args[0]) {
            case "step", "critique" -> 3000;
            case "approve" -> 900;
            case "publish", "pr", "sync-pr" -> 150;
            default -> 60;
        };

        try {
            Path output = Files.createTempFile(project.dataDir(), "dev-", ".tmp");
            try {
                run(builder.redirectOutput(output.toFile()), input, seconds);
                if (Files.size(output) > 8 * 1024 * 1024) throw new IllegalStateException("开发回执过大");
                var result = json.readTree(output.toFile());
                if (result == null || !result.isObject()) throw new IllegalStateException("缺少阶段回执");
                return result;
            } finally {
                Files.deleteIfExists(output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("开发任务中断");
        } catch (IOException e) {
            throw new IllegalStateException("未取得开发回执");
        }
    }

    private void run(ProcessBuilder builder, Object input, long seconds) throws IOException, InterruptedException {
        Process process = builder.start();
        try {
            try (var stdin = process.getOutputStream()) {
                if (input != null) json.writeValue(stdin, input);
            }
            boolean finished = process.waitFor(seconds, TimeUnit.SECONDS);
            if (!finished || process.exitValue() != 0) {
                log.warn("开发调用 {} · {} · PID {} · {}", builder.command().get(2), builder.command().get(3),
                        process.pid(), finished ? "退出码 " + process.exitValue() : "执行超时");
                throw new IllegalStateException("开发阶段未完成");
            }
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    private static void copyVariable(Map<String, String> env, String key) {
        String value = System.getenv(key);
        if (value != null && !value.isBlank()) env.put(key, value);
    }

    String patch(String runId, String reviewId, String patchSha) {
        try {
            Path root = project.dataDir().toRealPath().resolve("git").resolve(runId);
            Path file = root.resolve("review-" + reviewId + ".patch");
            if (!file.equals(file.toRealPath()) || !Files.isRegularFile(file)) throw new IOException();
            String text = Files.readString(file);
            if (!ContentHash.sha256(text).equals(patchSha)) throw new IOException();
            return text;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "差异文件缺失或摘要已变化，请重新复核");
        }
    }
}
