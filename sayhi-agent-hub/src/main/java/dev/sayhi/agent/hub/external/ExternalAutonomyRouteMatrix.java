package dev.sayhi.agent.hub.external;

import org.springframework.core.env.Environment;

/** 仅在 Hub 启动时读取一次。客户端、实际启动参数和允许的回执名由同一项决定。 */
record ExternalAutonomyRouteMatrix(
    boolean enabled, Combination design, Combination develop, Combination revision, Combination review,
    String problem, boolean quotaFailover) {

  static final String WAITING_CONFIGURATION = "混合模式（等待有效配置，未派发）";
  private static final String PREFIX = "sayhi.hub.autonomy.";

  /** SH-22 固定备用组合：主路线的 M4 接续到 Antigravity Carbon High，复核的 Carbon High 接续到本机 Claude Code 的 M4。 */
  static final String BACKUP_M4_CLIENT = "agy";
  static final String BACKUP_M4_MODEL = "gemini-4-carbon-high";
  static final String BACKUP_REVIEW_CLIENT = "claude";
  static final String BACKUP_REVIEW_MODEL = "MiniMax-M4";

  /** 额度接续的备用路线；工单、请求与网页都不能指定或改写。 */
  record Backup(String client, String model) {}

  enum Combination {
    NEON("agy", "gemini-4-neon-high"),
    M4("mcode", "minimax/MiniMax-M4"),
    CARBON_LOW("agy", "gemini-4-carbon-low", true),
    CARBON_HIGH("agy", "gemini-4-carbon-high", true);

    private final String client;
    private final String cliModel;
    private final boolean reviewOnly;

    Combination(String client, String cliModel) {
      this(client, cliModel, false);
    }

    Combination(String client, String cliModel, boolean reviewOnly) {
      this.client = client;
      this.cliModel = cliModel;
      this.reviewOnly = reviewOnly;
    }

    String client() {
      return client;
    }

    String cliModel() {
      return cliModel;
    }

    /** 仅独立复核可用：设计、开发与修订一律拒绝。 */
    boolean reviewOnly() {
      return reviewOnly;
    }

    private String label() {
      return client + "/" + cliModel;
    }

    boolean matches(String requestedClient, String requestedModel) {
      return client.equals(requestedClient) && cliModel.equals(requestedModel);
    }

    boolean accepts(String receiptModel) {
      return cliModel.equals(receiptModel) || (this == M4 && "MiniMax-M4".equals(receiptModel));
    }
  }

  static ExternalAutonomyRouteMatrix disabled() {
    return new ExternalAutonomyRouteMatrix(false, null, null, null, null, "", false);
  }

  static ExternalAutonomyRouteMatrix read(Environment environment, boolean neonOnly) {
    boolean failover = environment.getProperty(PREFIX + "quota-failover", Boolean.class, false);
    if (!environment.getProperty(PREFIX + "mixed-enabled", Boolean.class, false)) {
      // 额度接续只在混合模式下有意义；单独开启属于配置错误，绝不静默改变默认路线。
      return failover ? invalid("额度接续仅可与 mixed-enabled 同时开启") : disabled();
    }
    if (neonOnly) return invalid("mixed-enabled 与 neon-only 不可同时开启");

    Combination design = pair(environment, "design", null);
    if (design == null) return invalid("请核对 stage-design 的客户端与模型组合");
    Combination develop = pair(environment, "develop", null);
    if (develop == null) return invalid("请核对 stage-develop 的客户端与模型组合");
    Combination revision = pair(environment, "revision", develop);
    if (revision == null) return invalid("stage-revision 的客户端与模型须成对配置或同时省略");
    Combination review = pair(environment, "review", null);
    if (review == null) return invalid("请核对 stage-review 的独立复核客户端与模型组合");
    if (failover
        && !(design == Combination.M4
            && develop == Combination.M4
            && revision == Combination.M4
            && review == Combination.CARBON_HIGH)) {
      return invalid("额度接续仅适用于 M4 设计/开发/修订与 Carbon High 独立复核的组合");
    }
    return new ExternalAutonomyRouteMatrix(true, design, develop, revision, review, "", failover);
  }

  private static ExternalAutonomyRouteMatrix invalid(String problem) {
    // 错误配置不能回退到其他付费渠道，也不把配置原文写入工单。
    return new ExternalAutonomyRouteMatrix(true, null, null, null, null, problem, false);
  }

  private static Combination pair(Environment environment, String stage, Combination fallback) {
    String key = PREFIX + "stage-" + stage;
    String client = environment.getProperty(key + "-client", "").trim();
    String model = environment.getProperty(key + "-model", "").trim();
    if (fallback != null && client.isEmpty() && model.isEmpty()) return fallback;

    for (Combination target : Combination.values()) {
      if (!target.matches(client, model)) continue;
      if ("review".equals(stage) && target == Combination.M4) break;
      if (!"review".equals(stage) && target.reviewOnly()) break;
      return target;
    }
    return null;
  }

  static boolean matchesReceipt(String client, String requestedModel, String actualModel) {
    for (Combination target : Combination.values()) {
      if (target.matches(client, requestedModel)) return target.accepts(actualModel);
    }
    return false;
  }

  boolean usesMcode() {
    return design == Combination.M4 || develop == Combination.M4 || revision == Combination.M4;
  }

  Combination target(String stage, boolean revising) {
    return switch (stage) {
      case "design" -> design;
      case "develop" -> revising ? revision : develop;
      case "review" -> review;
      default -> throw new IllegalArgumentException("未知的自主执行阶段");
    };
  }

  /** 只有显式开启额度接续且主路线匹配时才给出备用组合；其余情况一律返回 null。 */
  Backup backup(String stage, boolean revising) {
    if (!enabled || !problem.isEmpty() || !quotaFailover) return null;
    Combination primary = target(stage, revising);
    if (primary == Combination.M4) return new Backup(BACKUP_M4_CLIENT, BACKUP_M4_MODEL);
    if ("review".equals(stage) && primary == Combination.CARBON_HIGH) {
      return new Backup(BACKUP_REVIEW_CLIENT, BACKUP_REVIEW_MODEL);
    }
    return null;
  }

  String routeSummary() {
    if (!enabled || !problem.isEmpty()) return WAITING_CONFIGURATION;
    return "design=" + design.label() + ";develop=" + develop.label()
        + ";revision=" + revision.label() + ";review=" + review.label()
        + (quotaFailover ? ";quota-failover=enabled" : "");
  }
}
