package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 仅核验管理员独立保存的 Codex 原生复核证据，不使用时间线事件授权。 */
final class CodexReviewEvidence {
  private static final int MAX_BYTES = 1024 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private CodexReviewEvidence() {}

  static boolean verifies(
      JsonNode manifest,
      JsonNode receipt,
      byte[] receiptBytes,
      String patchSha,
      String receiptSha) {
    try {
      String directory = System.getenv("SAYHI_CODEX_REVIEW_DIR");
      String scopeSha = System.getenv("SAYHI_CODEX_REVIEW_SCOPE");
      if (directory == null || directory.isBlank() || !hex(scopeSha, 64)) {
        return false;
      }
      Path root = Path.of(directory);
      if (!root.isAbsolute() || root.getParent() == null || !root.equals(root.normalize())
          || !root.equals(root.toRealPath())
          || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      byte[] scopeBytes = read(root, root.resolve("scope.json"));
      if (!scopeSha.equals(hash(scopeBytes)) || !hex(patchSha, 64)
          || receiptBytes.length > MAX_BYTES || !receiptSha.equals(hash(receiptBytes))
          || !receipt.equals(parse(receiptBytes))) {
        return false;
      }

      String project = string(manifest, "projectId");
      String run = uuid(manifest, "runId");
      JsonNode job = authorizedJob(parse(scopeBytes), project, run, patchSha);
      if (job == null || !string(job, "title").equals(string(manifest, "title"))) {
        return false;
      }
      String model = string(job, "model");
      String attempt = uuid(receipt, "attemptId");
      String session = uuid(receipt, "sessionId");
      JsonNode stages = manifest.path("stages");
      JsonNode review = stages.path("review");
      if (!"native-review".equals(string(receipt, "source"))
          || !"CODEX_CLI".equals(string(receipt, "runtime"))
          || !"codex".equals(string(receipt, "agent"))
          || !"SUCCESS".equals(string(receipt, "status"))
          || !"PASS".equals(string(receipt, "verdict"))
          || !project.equals(string(receipt, "projectId"))
          || !run.equals(string(receipt, "runId"))
          || !patchSha.equals(string(receipt, "patchSha256"))
          || !model.equals(string(receipt, "model"))
          || !model.equals(string(receipt, "requestedModel"))
          || !integer(receipt, "turns", 1) || !integer(receipt, "tools", 0)
          || !integer(receipt, "denied", 0) || !integer(receipt, "exitCode", 0)
          || !integer(receipt, "blocking", 0)
          || !"codex".equals(string(review, "client"))
          || !"done".equals(string(review, "status"))
          || !"result".equals(string(review, "terminal"))
          || !integer(review, "exitCode", 0)
          || !attempt.equals(string(review, "attemptId"))
          || !session.equals(string(review, "sessionId"))
          || !model.equals(string(review, "model"))) {
        return false;
      }
      for (String stage : List.of("design", "develop")) {
        if (session.equalsIgnoreCase(string(stages.path(stage), "sessionId"))) {
          return false;
        }
      }

      Path folder = root.resolve(run);
      Path dir = folder.resolve(attempt);
      JsonNode intent = parse(read(root, folder.resolve(patchSha + ".intent.json")));
      JsonNode verified = parse(read(root, dir.resolve("verified.json")));
      byte[] exitBytes = read(root, dir.resolve("exit.json"));
      JsonNode exit = parse(exitBytes);
      byte[] stream = read(root, dir.resolve("native.jsonl"));
      byte[] invocationBytes = read(root, dir.resolve("invocation.json"));
      JsonNode invocation = parse(invocationBytes);
      for (String key : List.of("projectId", "runId", "patchSha256", "attemptId", "model")) {
        String value = string(receipt, key);
        if (!value.equals(string(intent, key)) || !value.equals(string(verified, key))) {
          return false;
        }
      }
      String tag = string(intent, "tag");
      String prefix = "云端调度标识 " + tag + "\n";
      String brief = string(manifest, "brief");
      if (!hex(tag, 24) || !brief.startsWith(prefix)) {
        return false;
      }
      String original = brief.substring(prefix.length());
      String briefSha = string(job, "brief");
      if (original.isBlank() || !briefSha.equals(briefHash(original))
          || !briefSha.equals(string(intent, "brief"))
          || !"read-only".equals(string(intent, "sandbox"))
          || !intent.path("ephemeral").isBoolean() || !intent.path("ephemeral").booleanValue()
          || !receiptSha.equals(string(verified, "receiptSha256"))
          || !hash(stream).equals(string(verified, "streamSha256"))
          || !hash(invocationBytes).equals(string(verified, "invocationSha256"))
          || !hash(exitBytes).equals(string(verified, "exitSha256"))
          || !attempt.equals(string(exit, "attemptId"))
          || !integer(exit, "code", 0) || !exit.path("signal").isNull()
          || !"".equals(exit.path("fault").textValue()) || !integer(exit, "parseErrors", 0)) {
        return false;
      }
      String promptSha = string(intent, "promptSha256");
      if (!hex(promptSha, 64) || !promptSha.equals(string(invocation, "promptSha256"))
          || !validInvocation(invocation, model, root, dir)) {
        return false;
      }
      return validStream(stream, receipt, session);
    } catch (IOException | RuntimeException e) {
      // 配置和证据错误只阻断本次复核，不影响 Hub 启动或其他客户端。
      return false;
    }
  }

  private static JsonNode authorizedJob(
      JsonNode scope, String project, String run, String patch) {
    if (!scope.isArray() || scope.isEmpty()) {
      return null;
    }
    Set<String> entries = new HashSet<>();
    JsonNode match = null;
    for (JsonNode job : scope) {
      String jobRun = uuid(job, "runId");
      String jobProject = string(job, "projectId");
      String jobPatch = string(job, "patch");
      String model = string(job, "model");
      string(job, "title");
      if (!hex(jobPatch, 64) || !hex(string(job, "brief"), 64)
          || model.startsWith("-") || !model.equals(model.strip())
          || !entries.add(jobRun + "/" + jobPatch)) {
        return null;
      }
      if (run.equals(jobRun) && patch.equals(jobPatch) && project.equals(jobProject)) {
        match = job;
      }
    }
    return match;
  }

  private static boolean validInvocation(JsonNode invocation, String model, Path root, Path dir)
      throws IOException {
    String binary = string(invocation, "binary");
    Path executable = Path.of(binary);
    JsonNode start = invocation.path("start");
    boolean validStart = (start.isTextual() && !start.textValue().isBlank())
        || (start.isIntegralNumber() && start.canConvertToLong() && start.longValue() > 0);
    if (invocation.size() != 4 || !validStart || !executable.isAbsolute()
        || executable.getFileName() == null || !binary.equals(executable.normalize().toString())) {
      return false;
    }

    Path schema = dir.resolve("response-schema.json");
    // 逐项核对真实进程参数，禁止恢复会话、追加参数或覆盖配置。
    List<String> expected = List.of(
        "exec", "--model", model,
        "--effort", "medium",
        "--sandbox", "read-only",
        "--ephemeral", "--ignore-user-config", "--no-read-memories", "--no-subagents",
        "--web-search", "disabled",
        "--reasoning-summary", "none",
        "--disable", "shell_tool",
        "--disable", "hooks",
        "--disable", "plugins",
        "--disable", "apps",
        "--disable", "unified_exec",
        "-c", "approval_policy=\"never\"",
        "-c", "project_doc_max_bytes=0",
        "--skip-git-repo-check",
        "--color", "never",
        "--output-schema", schema.toString(),
        "--json", "-");
    JsonNode args = invocation.path("args");
    if (!args.isArray() || args.size() != expected.size()) {
      return false;
    }
    for (int i = 0; i < expected.size(); i++) {
      if (!expected.get(i).equals(args.get(i).textValue())) {
        return false;
      }
    }
    return parse(read(root, schema)).isObject();
  }

  private static boolean validStream(byte[] stream, JsonNode receipt, String session)
      throws IOException {
    int state = 0;
    JsonNode answer = null;
    var lines = utf8(stream).lines().iterator();
    while (lines.hasNext()) {
      String line = lines.next();
      if (line.isBlank()) {
        return false;
      }
      JsonNode event = JSON.readTree(line);
      String type = string(event, "type");
      JsonNode item = event.path("item");
      if (state == 2 && "reasoning".equals(item.path("type").textValue())
          && ("item.started".equals(type) || "item.completed".equals(type))) {
        continue;
      }
      switch (state) {
        case 0 -> {
          if (!"thread.started".equals(type) || !session.equals(string(event, "thread_id"))) {
            return false;
          }
        }
        case 1 -> {
          if (!"turn.started".equals(type)) {
            return false;
          }
        }
        case 2 -> {
          if (!"item.completed".equals(type) || !"agent_message".equals(string(item, "type"))) {
            return false;
          }
          answer = JSON.readTree(string(item, "text"));
        }
        case 3 -> {
          JsonNode usage = event.path("usage");
          if (!"turn.completed".equals(type) || !validUsage(usage)
              || !usage.equals(receipt.path("usage"))) {
            return false;
          }
        }
        default -> {
          return false;
        }
      }
      state++;
    }
    if (state != 4 || answer == null || !answer.isObject()) {
      return false;
    }
    for (String key : List.of("projectId", "runId", "patchSha256", "attemptId", "verdict")) {
      if (!string(receipt, key).equals(string(answer, key))) {
        return false;
      }
    }
    JsonNode blockers = answer.path("blockers");
    return blockers.isArray() && blockers.isEmpty()
        && !string(answer, "summary").isBlank();
  }

  private static boolean validUsage(JsonNode usage) {
    if (!usage.isObject() || !usage.has("input_tokens") || !usage.has("output_tokens")
        || !usage.has("cached_input_tokens")) {
      return false;
    }
    for (JsonNode value : usage) {
      if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
        return false;
      }
    }
    return usage.path("input_tokens").longValue() > 0
        && usage.path("output_tokens").longValue() > 0
        && usage.path("cached_input_tokens").longValue() <= usage.path("input_tokens").longValue();
  }

  private static byte[] read(Path root, Path file) throws IOException {
    if (!file.startsWith(root) || !file.equals(file.normalize())) {
      throw new IOException("证据路径越界");
    }
    Path current = root;
    for (Path part : root.relativize(file.getParent())) {
      current = current.resolve(part);
      if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("证据目录无效");
      }
    }
    BasicFileAttributes attributes = Files.readAttributes(
        file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attributes.isRegularFile() || attributes.size() <= 0 || attributes.size() > MAX_BYTES
        || !file.equals(file.toRealPath())) {
      throw new IOException("证据文件无效");
    }
    try (InputStream input = Files.newInputStream(
        file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = input.readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES || bytes.length != attributes.size()) {
        throw new IOException("证据文件大小异常");
      }
      return bytes;
    }
  }

  private static JsonNode parse(byte[] bytes) throws IOException {
    return JSON.readTree(utf8(bytes));
  }

  private static String utf8(byte[] bytes) throws IOException {
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
  }

  private static String string(JsonNode node, String key) {
    String value = node.path(key).textValue();
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("缺少有效文本字段");
    }
    return value;
  }

  private static String uuid(JsonNode node, String key) {
    String value = string(node, key);
    if (!UUID.fromString(value).toString().equals(value)) {
      throw new IllegalArgumentException("UUID 格式无效");
    }
    return value;
  }

  private static boolean integer(JsonNode node, String key, int expected) {
    JsonNode value = node.path(key);
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == expected;
  }

  private static boolean hex(String value, int length) {
    if (value == null || value.length() != length) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      char c = value.charAt(i);
      if (!(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f')) {
        return false;
      }
    }
    return true;
  }

  private static String briefHash(String original) throws IOException {
    // 禁止编码器将孤立代理项替换为问号，确保摘要只对应原文。
    ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(CharBuffer.wrap(original));
    byte[] bytes = new byte[encoded.remaining()];
    encoded.get(bytes);
    return hash(bytes);
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
