package dev.sayhi.agent.hub.external;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * SH-21 只读就绪结果的组装与脱敏。
 *
 * <p>只把自主服务按真实配置与派发逻辑得出的结论整理成中文响应；不读取本机路径、账户或外部服务，
 * 也不回显任何无效配置原文。取值未通过脱敏校验时一律按“未解析”处理，绝不标成生效。
 *
 * <p>脱敏分两级：客户端代号只放行单个标识符；展示名与模型名放行空格、括号与中文，
 * 但拦截控制字符与路径特征（多段分隔符、. 与 .. 段、常见目录名、可执行扩展名）。
 * 两种取值都只在静态校验通过后才填写，因此不会把未验证的输入原文输出为生效值。
 */
final class ExternalAutonomyReadiness {

  /** 客户端代号：单个标识符，不含空白与路径分隔符。 */
  private static final Pattern SAFE_CODE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

  /** 可展示名称：首字符为字母或数字，允许空格、括号与中文，不含控制字符与路径符号。 */
  private static final Pattern SAFE_DISPLAY =
      Pattern.compile("^[\\p{L}\\p{N}][\\p{L}\\p{N} ._+\\-/()（）·]{0,63}$");

  /** 路径特征：. 与 .. 段、连续分隔符、常见目录名或可执行文件扩展名。 */
  private static final Pattern PATH_LIKE =
      Pattern.compile(
          "(^|/)\\.{1,2}(/|$)|//|(^|/)(bin|sbin|usr|opt|home|var|etc|tmp|local|lib|node_modules|scripts?)(/|$)"
              + "|\\.(sh|bash|zsh|js|mjs|cjs|py|exe|cmd|bat|app|dll|so|dylib)$",
          Pattern.CASE_INSENSITIVE);

  /** 至多允许一个分隔符（厂商/模型）；出现多个分隔符即按路径片段拦截。 */
  private static final Pattern PATH_SEGMENTS = Pattern.compile("^[^/]*(/[^/]*)?$");

  private static final List<String> LIMITS =
      List.of(
          "本查询只做本机静态检查：未探测任何外部服务、未执行任何程序、未发起或变更任何派发。",
          "静态检查无法判断客户端登录状态、套餐额度和实时空闲情况。",
          "默认模式下按工单运行态切换的备用路线与暂停恢复，不在本查询范围内。",
          "响应不包含可执行文件路径、私有项目标识、账户、密钥与无效配置原文。");

  private ExternalAutonomyReadiness() {}

  static ExternalAutonomyReadinessModels.AutonomyReadiness assemble(ExternalAutonomyReadinessModels.Input in) {
    boolean configOk = in.issueCategory() == null || in.issueCategory().isEmpty();
    boolean serviceOn = in.hubEnabled() && in.autonomyEnabled();
    // 与运行服务的校验与派发优先级保持一致：混合模式优先，其次全 Neon 模式，最后默认模式。
    String mode =
        in.mixedMode()
            ? ExternalAutonomyReadinessModels.MODE_MIXED
            : in.neonOnly()
                ? ExternalAutonomyReadinessModels.MODE_NEON_ONLY
                : ExternalAutonomyReadinessModels.MODE_DEFAULT;

    List<ExternalAutonomyReadinessModels.Issue> issues = new ArrayList<>();
    if (!configOk) {
      issues.add(configIssue(in.issueCategory(), in.issueReason(), in.issueNextStep()));
    }
    if (in.routeSelectionFailed()) {
      issues.add(
          issue(
              ExternalAutonomyReadinessModels.ISSUE_ROUTE_SELECTION_FAILED,
              "同一套路由选择未能在当前配置下完成",
              "核对各阶段路线配置后重启 Hub，再重新查询"));
    }

    boolean enabled = serviceOn && configOk;
    ExternalAutonomyReadinessModels.StageReadiness design =
        stage(ExternalAutonomyReadinessModels.STAGE_DESIGN, "设计", enabled, in.design());
    ExternalAutonomyReadinessModels.StageReadiness develop =
        stage(ExternalAutonomyReadinessModels.STAGE_DEVELOP, "开发", enabled, in.develop());
    ExternalAutonomyReadinessModels.StageReadiness revision =
        stage(ExternalAutonomyReadinessModels.STAGE_REVISION, "修订", enabled, in.revision());
    ExternalAutonomyReadinessModels.StageReadiness review =
        stage(ExternalAutonomyReadinessModels.STAGE_REVIEW, "独立复核", enabled, in.review());

    boolean stagesReady =
        design.dispatchable() && develop.dispatchable() && revision.dispatchable() && review.dispatchable();
    if (enabled && !in.routeSelectionFailed() && !stagesReady) {
      // 静态校验通过但仍有阶段未能解析时，必须给出中文原因与下一步，不能出现“不可派发却无异常项”。
      issues.add(
          issue(
              ExternalAutonomyReadinessModels.ISSUE_ROUTE_SELECTION_FAILED,
              "部分阶段的路线未能解析完成，当前不可派发",
              "核对各阶段客户端与模型配置后重启 Hub，再重新查询"));
    }

    boolean dispatchable = enabled && !in.routeSelectionFailed() && stagesReady;

    String conclusion =
        dispatchable
            ? "本机自主调度静态检查通过：服务已启用、配置有效，四个阶段均可由同一套路由逻辑解析。"
            : "本机自主调度当前不可派发："
                + (issues.isEmpty() ? "路由选择未完成" : issues.get(0).reason())
                + "。";

    return new ExternalAutonomyReadinessModels.AutonomyReadiness(
        Instant.now().toString(),
        mode,
        modeLabel(mode),
        in.hubEnabled(),
        in.autonomyEnabled(),
        dispatchable,
        conclusion,
        design,
        develop,
        revision,
        review,
        inheritance(in.revisionSource(), in.mixedMode(), enabled, revision),
        List.copyOf(issues),
        LIMITS);
  }

  private static ExternalAutonomyReadinessModels.StageReadiness stage(
      String stage, String label, boolean enabled, ExternalAutonomyReadinessModels.RouteSelection selection) {
    String client = enabled ? safeCode(selection == null ? null : selection.client()) : "";
    String model = enabled ? safeDisplay(selection == null ? null : selection.model()) : "";
    String clientLabel = enabled ? safeDisplay(selection == null ? null : selection.clientLabel()) : "";
    // 路线是否解析只取决于客户端代号与模型；展示名格式不合规时退回代号，不因此判为未解析。
    boolean resolved = enabled && !client.isEmpty() && !model.isEmpty();
    String note =
        !enabled
            ? "服务未启用或配置未通过静态校验，不可派发"
            : resolved ? "静态检查通过，可按此路线派发" : "路由选择未完成或取值未通过脱敏校验，不可派发";
    return new ExternalAutonomyReadinessModels.StageReadiness(
        stage,
        label,
        enabled,
        resolved,
        resolved,
        resolved ? (clientLabel.isEmpty() ? client : clientLabel) : "",
        resolved ? model : "",
        note);
  }

  private static ExternalAutonomyReadinessModels.RevisionInheritance inheritance(
      String source,
      boolean mixedMode,
      boolean enabled,
      ExternalAutonomyReadinessModels.StageReadiness revision) {
    if (ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION_INCOMPLETE.equals(source)) {
      return new ExternalAutonomyReadinessModels.RevisionInheritance(
          ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION_INCOMPLETE,
          "修订阶段配置不完整",
          false,
          true,
          "修订只配置了客户端或模型其中一项，配置无效，不可派发");
    }
    // 只有服务启用、配置通过静态校验且修订阶段路线确实解析完成，才把继承或覆盖表述为已生效。
    boolean effective = enabled && revision != null && revision.dispatchable();
    String route = effective ? revision.client() + " / " + revision.model() : "";
    if (ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION.equals(source)) {
      return new ExternalAutonomyReadinessModels.RevisionInheritance(
          ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION,
          "修订阶段显式配置",
          false,
          effective,
          effective
              ? "修订已显式配置并通过静态校验，覆盖开发阶段路线（" + route + "）"
              : "修订已显式配置，但服务未启用或配置未通过静态校验，路线未生效，不可派发");
    }
    return new ExternalAutonomyReadinessModels.RevisionInheritance(
        ExternalAutonomyReadinessModels.SOURCE_DEVELOP,
        "开发阶段",
        effective,
        false,
        effective
            ? (mixedMode
                    ? "修订未单独配置，继承开发阶段路线（"
                    : "当前模式修订沿用开发阶段的同一选择逻辑（")
                + route
                + "）"
            : "服务未启用或配置未通过静态校验，修订阶段路线未生效，不可派发");
  }

  /**
   * 静态配置异常：路由矩阵类错误只输出受控中文原因与下一步，不回显配置原文或无效输入；
   * 其余类别沿用服务给出的固定文案。
   */
  private static ExternalAutonomyReadinessModels.Issue configIssue(
      String category, String reason, String nextStep) {
    if (ExternalAutonomyReadinessModels.ISSUE_ROUTE_CONFIG_INVALID.equals(category)) {
      return issue(
          category,
          "阶段路线配置未通过静态校验（客户端与模型组合无效，或模式开关相互冲突）",
          "核对各阶段客户端与模型是否成对且属于允许组合，并确认混合模式与全 Neon 模式未同时开启，修正后重启 Hub");
    }
    return issue(category, reason, nextStep);
  }

  private static ExternalAutonomyReadinessModels.Issue issue(
      String category, String reason, String nextStep) {
    return new ExternalAutonomyReadinessModels.Issue(
        category == null ? "" : category,
        categoryLabel(category),
        reason == null ? "" : reason,
        nextStep == null ? "" : nextStep);
  }

  private static String categoryLabel(String category) {
    if (category == null) return "";
    return switch (category) {
      case ExternalAutonomyReadinessModels.ISSUE_SERVICE_DISABLED -> "服务未启用";
      case ExternalAutonomyReadinessModels.ISSUE_PROJECT_NOT_CONFIGURED -> "项目标识未配置";
      case ExternalAutonomyReadinessModels.ISSUE_ROUTE_CONFIG_INVALID -> "阶段路线配置无效";
      case ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE -> "本机依赖不可用";
      case ExternalAutonomyReadinessModels.ISSUE_MODEL_CONFIG_INVALID -> "模型与固定渠道不一致";
      case ExternalAutonomyReadinessModels.ISSUE_TIMEOUT_INVALID -> "超时配置无效";
      case ExternalAutonomyReadinessModels.ISSUE_ROUTE_SELECTION_FAILED -> "路由选择未完成";
      default -> "未分类异常";
    };
  }

  private static String modeLabel(String mode) {
    return switch (mode) {
      case ExternalAutonomyReadinessModels.MODE_MIXED -> "混合模式";
      case ExternalAutonomyReadinessModels.MODE_NEON_ONLY -> "全 Neon 模式";
      case ExternalAutonomyReadinessModels.MODE_DEFAULT -> "默认模式";
      default -> "未知模式";
    };
  }

  /** 客户端代号：只放行单个标识符，其余一律置空。 */
  private static String safeCode(String value) {
    if (value == null) return "";
    String trimmed = value.trim();
    return SAFE_CODE.matcher(trimmed).matches() ? trimmed : "";
  }

  /** 展示名与模型名：放行空格、括号与中文，拦截控制字符与路径特征，其余一律置空。 */
  private static String safeDisplay(String value) {
    if (value == null) return "";
    String trimmed = value.trim();
    if (!SAFE_DISPLAY.matcher(trimmed).matches()) return "";
    if (!PATH_SEGMENTS.matcher(trimmed).matches()) return "";
    return PATH_LIKE.matcher(trimmed).find() ? "" : trimmed;
  }
}
