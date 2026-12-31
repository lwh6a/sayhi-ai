package dev.sayhi.agent.hub.external;

import java.util.List;

/**
 * SH-21 本机自主调度派单前只读就绪查询数据模型。
 *
 * <p>仅用于展示运行中服务已加载的配置与派发选择结果；不承载任何派发、模型调用、工单写入或审批操作。
 */
public final class ExternalAutonomyReadinessModels {

  private ExternalAutonomyReadinessModels() {}

  public static final String MODE_MIXED = "mixed";
  public static final String MODE_NEON_ONLY = "neon-only";
  public static final String MODE_DEFAULT = "default";
  public static final String MODE_UNKNOWN = "unknown";

  public static final String STAGE_DESIGN = "design";
  public static final String STAGE_DEVELOP = "develop";
  public static final String STAGE_REVISION = "revision";
  public static final String STAGE_REVIEW = "review";

  public static final String SOURCE_DEVELOP = "develop";
  public static final String SOURCE_STAGE_REVISION = "stage-revision";
  public static final String SOURCE_STAGE_REVISION_INCOMPLETE = "stage-revision-incomplete";

  public static final String ISSUE_SERVICE_DISABLED = "SERVICE_DISABLED";
  public static final String ISSUE_PROJECT_NOT_CONFIGURED = "PROJECT_NOT_CONFIGURED";
  public static final String ISSUE_ROUTE_CONFIG_INVALID = "ROUTE_CONFIG_INVALID";
  public static final String ISSUE_DEPENDENCY_UNAVAILABLE = "DEPENDENCY_UNAVAILABLE";
  public static final String ISSUE_MODEL_CONFIG_INVALID = "MODEL_CONFIG_INVALID";
  public static final String ISSUE_TIMEOUT_INVALID = "TIMEOUT_INVALID";
  public static final String ISSUE_ROUTE_SELECTION_FAILED = "ROUTE_SELECTION_FAILED";

  /** 由派发前的同一套路由选择得到的客户端与模型；只含展示用名称，不含路径、账户或配置原文。 */
  public record RouteSelection(String client, String clientLabel, String model) {}

  /** 单阶段就绪结论：仅当服务启用、静态校验通过且路由选择完成时才填写客户端与模型。 */
  public record StageReadiness(
      String stage,
      String stageLabel,
      boolean enabled,
      boolean routeResolved,
      boolean dispatchable,
      String client,
      String model,
      String note) {}

  /** 修订阶段的继承来源、是否覆盖与继承结果。 */
  public record RevisionInheritance(
      String source, String sourceLabel, boolean inherited, boolean overridden, String result) {}

  /** 静态配置或依赖异常：稳定类别、中文原因与下一步。 */
  public record Issue(String category, String categoryLabel, String reason, String nextStep) {}

  /** 只读就绪查询完整结果；limits 为固定声明，任何情况下都不省略。 */
  public record AutonomyReadiness(
      String checkedAt,
      String mode,
      String modeLabel,
      boolean hubEnabled,
      boolean autonomyEnabled,
      boolean dispatchable,
      String conclusion,
      StageReadiness design,
      StageReadiness develop,
      StageReadiness revision,
      StageReadiness review,
      RevisionInheritance revisionInheritance,
      List<Issue> issues,
      List<String> limits) {}

  /** 组装就绪结果的只读输入；由自主服务按运行中的真实配置与派发逻辑填入。 */
  public record Input(
      boolean hubEnabled,
      boolean autonomyEnabled,
      boolean mixedMode,
      boolean neonOnly,
      String issueCategory,
      String issueReason,
      String issueNextStep,
      RouteSelection design,
      RouteSelection develop,
      RouteSelection revision,
      RouteSelection review,
      String revisionSource,
      boolean routeSelectionFailed) {}
}
