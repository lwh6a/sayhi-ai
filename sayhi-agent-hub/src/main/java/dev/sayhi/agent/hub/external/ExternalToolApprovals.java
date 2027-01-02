package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 只接受 Hub 固定的隔离工具。API 不接收可执行文件、参数、角色或目标路径。 */
final class ExternalToolApprovals {
  static final String PENDING = "TOOL_REQUIRES_ACTION";
  static final String DENIED = "TOOL_DENIED";

  record Decision(String batchId, String callId, String parameterHash, String decision) {}
  record View(String batchId, String callId, String actor, String stage, String action, String reason,
      String tool, String target, String parameterHash,
      String status, String requestedAt, String expiresAt, String decidedAt, String consumedAt,
      boolean canReapply) {}
  record Target(String batchId, String tool, String commit, String parameterHash) {}

  static Target target(String project, String run, JsonNode manifest, String tool, String root,
      String commit, String worktree) {
    String source = "prepare".equals(tool) ? "design" : "develop";
    String parent = manifest.path("stages").path(source).path("attemptId").asText("");
    String batch = digest(project, run, "develop", parent);
    return new Target(batch, tool, commit, digest(project, run, "develop", tool, parent, root, commit, worktree));
  }

  private static String digest(String... fields) {
    try {
      byte[] raw = String.join("\0", fields).getBytes(StandardCharsets.UTF_8);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static ObjectNode pending(ObjectNode state) {
    String id = state.path("pendingTool").asText("");
    if (id.isBlank()) return null;
    for (JsonNode row : state.path("toolCalls")) {
      if (row instanceof ObjectNode call && id.equals(call.path("callId").asText(""))) return call;
    }
    return null;
  }

  static void retire(ObjectNode state) {
    ObjectNode call = pending(state);
    state.remove("pendingTool");
    if (call == null) return;
    state.put("closedTool", call.path("callId").asText(""));
    if (Set.of("requires_action", "approved").contains(call.path("status").asText(""))) {
      call.put("status", "expired".equals(status(call)) ? "expired" : "invalidated");
    }
  }

  static boolean canReapply(JsonNode state, JsonNode call) {
    return "paused".equals(state.path("status").asText(""))
        && "develop".equals(state.path("currentStage").asText(""))
        && state.path("reasonCode").asText("").startsWith("TOOL_")
        && !state.has("pendingTool")
        && call.path("callId").asText("").equals(state.path("closedTool").asText("-"))
        && Set.of("denied", "expired", "invalidated").contains(status(call));
  }

  static ObjectNode request(ObjectNode state, Target target) {
    if (state.has("pendingTool")) {
      ObjectNode call = pending(state);
      if (call == null || !Set.of("requires_action", "approved").contains(status(call))
          || !target.batchId().equals(call.path("batchId").asText(""))
          || !target.tool().equals(call.path("tool").asText(""))
          || !target.parameterHash().equals(call.path("parameterHash").asText(""))) throw conflict();
      return call;
    }
    // 同批次重规划也要获得独立的新调用号。旧决定只用于审计和重复提交查询。
    state.remove("closedTool");
    Instant now = Instant.now();
    return state.withArray("toolCalls").addObject().put("batchId", target.batchId()).put("callId", UUID.randomUUID().toString())
        .put("tool", target.tool()).put("commit", target.commit()).put("parameterHash", target.parameterHash())
        .put("status", "requires_action").put("requestedAt", now.toString())
        .put("expiresAt", now.plusSeconds(1800).toString());
  }

  private static String timestamp(JsonNode call, String key) {
    String value = call.path(key).asText("");
    if (value.isBlank()) return "";
    try {
      return Instant.parse(value).toString();
    } catch (DateTimeParseException invalid) {
      return "";
    }
  }

  static String status(JsonNode call) {
    String status = call.path("status").asText("");
    if ("requires_action".equals(status) || "approved".equals(status)) {
      String expiry = timestamp(call, "expiresAt");
      if (expiry.isEmpty() || !Instant.now().isBefore(Instant.parse(expiry))) return "expired";
      return status;
    }
    return Set.of("denied", "consumed", "expired", "invalidated").contains(status) ? status : "unknown";
  }

  private static boolean validIds(String batch, String call, String hash) {
    return batch != null && batch.matches("[a-f0-9]{64}")
        && call != null && call.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        && hash != null && hash.matches("[a-f0-9]{64}");
  }

  static List<View> history(JsonNode state) {
    List<View> rows = new ArrayList<>();
    if (state == null) return rows;
    for (JsonNode call : state.path("toolCalls")) {
      String tool = call.path("tool").asText("");
      if (!"prepare".equals(tool) && !"collect".equals(tool)) continue;
      if (!validIds(call.path("batchId").asText(""), call.path("callId").asText(""),
          call.path("parameterHash").asText(""))) continue;
      String sha = call.path("commit").asText("");
      String target = "本单隔离工作区 · 基线 " + (sha.matches("[a-f0-9]{40,64}") ? sha.substring(0, 12) : "未知");
      rows.add(new View(call.path("batchId").asText(), call.path("callId").asText(),
          "Hub", "develop", "prepare".equals(tool) ? "write" : "read",
          "项目工具策略要求执行前逐次确认", tool, target,
          call.path("parameterHash").asText(), status(call), timestamp(call, "requestedAt"),
          timestamp(call, "expiresAt"), timestamp(call, "decidedAt"), timestamp(call, "consumedAt"),
          canReapply(state, call)));
    }
    return rows;
  }

  static ObjectNode match(JsonNode state, Decision body) {
    if (body == null || body.decision() == null || !Set.of("allow", "deny", "reapply").contains(body.decision())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择允许、拒绝或重新申请");
    }
    if (!validIds(body.batchId(), body.callId(), body.parameterHash())) throw conflict();
    for (JsonNode row : state.path("toolCalls")) {
      if (row.path("callId").asText().equals(body.callId())
          && row.path("batchId").asText().equals(body.batchId())
          && row.path("parameterHash").asText().equals(body.parameterHash())) return (ObjectNode) row;
    }
    throw conflict();
  }

  static ResponseStatusException conflict() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "工具申请已变化、过期或决定冲突，请刷新核对");
  }
}
