package dev.sayhi.agent.hub.external;

import java.util.List;

/** 外部执行时间线的对外数据形状；与内部工单模型无关，不引用旧工程类。 */
public final class ExternalHubModels {

  private ExternalHubModels() {}

  public record Enabled(boolean enabled, String reason) {}

  public record ProjectView(String projectId, String name, String externalId) {}

  public record RunSummary(
      String projectId,
      String runId,
      String title,
      String state,
      String currentStage,
      String createdAt,
      String updatedAt) {}

  public record TokenView(
      boolean known,
      long total,
      long input,
      long output,
      long cacheRead,
      long cacheCreation,
      boolean cacheIncluded,
      String note) {}

  public record StageView(
      String stage,
      String status,
      String client,
      String model,
      String sessionId,
      String attemptId,
      String startedAt,
      String endedAt,
      Integer exitCode,
      String terminal,
      String reason,
      TokenView tokens,
      String source) {}

  /** 按会话拆分的真实终态用量；imported 表示来自外部导入。 */
  public record UsageRow(
      String agent,
      String stage,
      String sessionId,
      String model,
      boolean imported,
      String time,
      TokenView tokens) {}

  /** 单个 Agent 的已知小计；known=false 表示尚无已知用量，不得按 0 显示。 */
  public record AgentUsage(String agent, boolean known, TokenView tokens, int rows) {}

  public record UsageView(
      TokenView total,
      List<UsageRow> rows,
      int terminals,
      List<AgentUsage> agents,
      boolean codexCaptured) {}

  public record EventView(
      String eventId,
      String time,
      String agent,
      String stage,
      String attemptId,
      String type,
      String title,
      String body,
      String model,
      TokenView tokens,
      String sessionId,
      boolean nativeSession,
      String provenance,
      String source,
      String nativeId) {}

  public record ArtifactView(
      String kind, String sha256, String file, String stage, String label, long bytes, String createdAt) {}

  public record DiffLine(String kind, Integer oldLine, Integer newLine, String text) {}

  public record ReviewView(
      boolean present,
      String verdict,
      String patchSha256,
      String model,
      String sessionId,
      String runtime,
      int turns,
      int tools,
      int denied,
      int exitCode,
      int blocking,
      String body,
      String sha256,
      String receivedAt,
      String source) {}

  public record DecisionView(
      String decisionId,
      String decision,
      String note,
      String patchSha256,
      String reviewSha256,
      String createdAt,
      boolean valid) {}

  public record Gate(
      boolean ready, boolean blocked, String patchSha256, String reviewSha256, String summary, List<String> problems) {}

  public record RunDetail(
      ProjectView project,
      RunSummary run,
      String brief,
      List<StageView> stages,
      List<EventView> events,
      List<ArtifactView> artifacts,
      List<DiffLine> diff,
      ReviewView review,
      Gate gate,
      List<DecisionView> decisions,
      String cursor,
      String url,
      int eventsTotal,
      UsageView usage) {}

  public record DecisionRequest(
      String decision, String note, String patchSha256, String reviewSha256, Boolean acknowledged) {}
}
