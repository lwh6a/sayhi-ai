package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 对外只读投影。即使本地历史清单含自定义字段，也不直接回传 JSON。 */
record ExternalAttemptConfig(
    int ordinal, String attemptId, String previousAttemptId, String startedAt,
    String trigger, String role, String client, String model, String reportedModel,
    String permissions, boolean quotaPolicy, boolean split, String baseline, String configVersion) {

  private static final Pattern UUID = Pattern.compile("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
  private static final Pattern MODEL = Pattern.compile(
      "(?i)(?=.{1,96}$)(?:gemini-\\d+(?:\\.\\d+)?(?:-(?:neon|carbon|flash|pro|preview))?|(?:minimax/)?MiniMax-M\\d+(?:\\.\\d+)?|(?:gpt-|kimi-k|glm-?|qwen|deepseek-v)\\d+(?:[.-]\\d+)?|claude-(?:opus|sonnet|haiku)-\\d+(?:[.-]\\d+)?|doubao-seed-evolving)(?:-(?:codex|pro|fast|thinking|flash|plus|medium|low|xhigh|high|max|preview|\\d{2,8})){0,6}");

  private static String valid(JsonNode value, Pattern rule) {
    String text = value.asText("");
    return rule.matcher(text).matches() ? text : "";
  }

  private static String choice(JsonNode node, String key, String... options) {
    String value = node.path(key).asText("");
    return List.of(options).contains(value) ? value : "";
  }

  static List<ExternalAttemptConfig> history(JsonNode manifest) {
    List<ExternalAttemptConfig> rows = new ArrayList<>();
    JsonNode configs = manifest.path("attemptConfigs");
    if (!configs.isArray()) return rows;
    for (JsonNode config : configs) {
      String attempt = valid(config.path("attemptId"), UUID);
      String version = config.path("configVersion").asText("");
      if (attempt.isBlank() || !version.matches("[0-9a-f]{64}")) continue;
      String time = config.path("startedAt").asText("");
      String base = config.path("baseline").asText("");
      rows.add(new ExternalAttemptConfig(
          config.path("ordinal").asInt(), attempt, valid(config.path("previousAttemptId"), UUID),
          time.matches("[0-9TZ:.\\-]{20,30}") ? time : "",
          choice(config, "trigger", "initial", "retry", "read-denied", "revision", "quota"),
          choice(config, "role", "design", "develop", "revision", "review"),
          choice(config, "client", "mcode", "agy", "claude", "codex"),
          valid(config.path("model"), MODEL), valid(manifest.path("reportedModels").path(attempt), MODEL),
          choice(config, "permissions", "no-tools", "lightweight", "plain-text", "client-default", "smart", "workspace-edit", "unknown"),
          config.path("quotaPolicy").asBoolean(), config.path("split").asBoolean(),
          base.matches("[0-9a-f]{40}|[0-9a-f]{64}") ? base : "", version));
    }
    return rows;
  }
}
