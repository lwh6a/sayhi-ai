package dev.sayhi.agent.hub.external;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 独立本机 Controller：只读 CLI 数据、列任务、展示过程与差异、记录本人审批。
 * 只读接口不触发任何模型请求；没有控制命令、代批或内部工单写入接口。
 */
@RestController
public class ExternalHubController {

  private static final Pattern LOOPBACK_HOST =
      Pattern.compile("^(127\\.0\\.0\\.1|localhost|\\[::1\\])(:\\d{1,5})?$");
  private static final java.util.Set<String> FORBIDDEN_OVERRIDE_PARAMS =
      java.util.Set.of(
          "path",
          "root",
          "repo",
          "repository",
          "branch",
          "targetbranch",
          "ref",
          "targetref",
          "remote",
          "url",
          "source",
          "sourcesfile",
          "snapshot",
          "snapshotfile",
          "mirror",
          "mirrorpath",
          "locationref",
          "token",
          "credential",
          "credentials",
          "auth",
          "config");

  private final ExternalHubService service;
  private final ExternalQueueService queueService;
  private final ExternalAutonomyService autonomyService;
  private final ExternalDeliveryPreflightService preflightService;
  private final ExternalReleaseRecordService releaseRecordService;

  public ExternalHubController(ExternalHubService service) {
    this(service, null, null, null, null);
  }

  public ExternalHubController(ExternalHubService service, ExternalQueueService queueService) {
    this(service, queueService, null, null, null);
  }

  public ExternalHubController(
      ExternalHubService service,
      ExternalQueueService queueService,
      ExternalAutonomyService autonomyService) {
    this(service, queueService, autonomyService, null, null);
  }

  public ExternalHubController(
      ExternalHubService service,
      ExternalQueueService queueService,
      ExternalAutonomyService autonomyService,
      ExternalDeliveryPreflightService preflightService) {
    this(service, queueService, autonomyService, preflightService, null);
  }

  @Autowired
  public ExternalHubController(
      ExternalHubService service,
      @Autowired(required = false) ExternalQueueService queueService,
      @Autowired(required = false) ExternalAutonomyService autonomyService,
      @Autowired(required = false) ExternalDeliveryPreflightService preflightService,
      @Autowired(required = false) ExternalReleaseRecordService releaseRecordService) {
    this.service = service;
    this.queueService = queueService;
    this.autonomyService = autonomyService;
    this.preflightService = preflightService;
    this.releaseRecordService = releaseRecordService;
  }

  /** 仅允许本机回环 Host 与实际来源，且带 Origin 时必须同源。 */
  static void guard(HttpServletRequest request) {
    String host = request.getHeader("Host");
    if (host == null || !LOOPBACK_HOST.matcher(host).matches()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅允许本机回环访问");
    }
    String addr = request.getRemoteAddr();
    if (addr == null
        || !(addr.startsWith("127.") || addr.equals("::1") || addr.equals("0:0:0:0:0:0:0:1"))) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅允许本机回环来源");
    }
    String origin = request.getHeader("Origin");
    if (origin != null && !origin.isBlank()) {
      boolean sameOrigin = origin.equals("http://" + host) || origin.equals("https://" + host);
      if (!sameOrigin) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝跨源请求");
      }
    }
  }

  /** 决定接口的额外闸门：必须带同源 Origin 与 application/json。 */
  private void guardDecision(HttpServletRequest request) {
    guard(request);
    String host = request.getHeader("Host");
    String origin = request.getHeader("Origin");
    if (origin == null || origin.isBlank()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少 Origin");
    }
    String scheme = request.getScheme() == null ? "http" : request.getScheme().toLowerCase();
    if (!origin.equals(scheme + "://" + host)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝跨源请求");
    }
    String ct = request.getContentType();
    if (ct == null || !ct.toLowerCase().startsWith("application/json")) {
      throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "仅接受 application/json");
    }
  }

  /** 严禁从请求参数指定或覆盖本机路径、仓库、分支、核验来源地址或凭据。 */
  private void rejectOverrideQueryParams(HttpServletRequest request) {
    if (request == null) return;
    java.util.Map<String, String[]> params = request.getParameterMap();
    if (params == null || params.isEmpty()) return;
    for (String key : params.keySet()) {
      if (key == null) continue;
      String normalized = key.trim().toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
      if (FORBIDDEN_OVERRIDE_PARAMS.contains(normalized)) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "不允许通过请求参数指定或覆盖路径、仓库、分支、核验来源地址或凭据");
      }
    }
  }

  @GetMapping("/api/external/enabled")
  public ExternalHubModels.Enabled enabled(HttpServletRequest request) {
    guard(request);
    return new ExternalHubModels.Enabled(service.isEnabled(), service.reason());
  }

  @GetMapping("/api/external/projects")
  public List<ExternalHubModels.ProjectView> projects(HttpServletRequest request) {
    guard(request);
    return service.listProjects();
  }

  /** 跨已授权项目的统一轻量收件箱；只读，不下载全量事件与差异。 */
  @GetMapping("/api/external/inbox")
  public ExternalHubModels.InboxView inbox(
      HttpServletRequest request,
      @RequestParam(name = "project", required = false) String projectId) {
    guard(request);
    return service.inbox(projectId);
  }

  /** 长任务顺序队列只读视图；不触发模型、不创建工单、不改状态，拒绝越权切换项目。 */
  @GetMapping("/api/external/queue")
  public ExternalQueueModels.QueueView queue(
      HttpServletRequest request,
      @RequestParam(name = "project", required = false) String projectId) {
    guard(request);
    if (queueService == null) {
      service.requireQueueProjectAccess(projectId);
      return new ExternalQueueModels.QueueView(
          Instant.now().toString(),
          service.primaryProjectId(),
          false,
          List.of(),
          new ExternalQueueModels.QueueCounts(0, 0, 0, 0, 0, 0, 0, 0),
          List.of());
    }
    return queueService.queueView(projectId);
  }

  @GetMapping("/api/external/projects/{projectId}/runs")
  public List<ExternalHubModels.RunSummary> runs(
      HttpServletRequest request, @PathVariable String projectId) {
    guard(request);
    return service.listRuns(projectId);
  }

  @GetMapping("/api/external/projects/{projectId}/runs/{runId}")
  public ExternalHubModels.RunDetail detail(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestParam(name = "after", required = false) String after) {
    guard(request);
    ExternalHubModels.RunDetail base = service.detail(projectId, runId, after);
    return autonomyService == null ? base : autonomyService.enrichDetail(base, after);
  }

  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/attempt-configs")
  public List<ExternalAttemptConfig> attemptConfigs(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId) {
    guard(request);
    service.requireQueueProjectAccess(projectId);
    var manifest = service.readManifestReadOnly(projectId, runId);
    if (manifest == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不可读");
    return ExternalAttemptConfig.history(manifest);
  }

  /** 统一中断恢复操作：只读回查原会话 / 补读原生终态收口 / 经确认的单阶段风险重试。 */
  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/recovery")
  public ExternalHubModels.RecoveryActionResult recover(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestBody ExternalHubModels.RecoveryActionRequest body) {
    guardDecision(request);
    if (autonomyService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "自主调度恢复服务不可用");
    }
    return autonomyService.executeRecovery(projectId, runId, body);
  }

  /** SH-21 派单前只读就绪查询：以运行中服务的实际配置与派发选择为准，不派发、不触发模型、不创建工单。 */
  @GetMapping("/api/external/autonomy/readiness")
  public ExternalAutonomyReadinessModels.AutonomyReadiness autonomyReadiness(HttpServletRequest request) {
    guard(request);
    rejectOverrideQueryParams(request);
    if (autonomyService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "自主调度就绪查询服务不可用");
    }
    return autonomyService.readiness();
  }

  /** SH-05 单工单软预算只读快照：不改写额度、不触发调用。 */
  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/budget")
  public ExternalHubModels.BudgetSnapshot budget(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId) {
    guard(request);
    String allowed = autonomyService == null ? "" : autonomyService.allowedProject();
    return service.budgetSnapshot(projectId, runId, allowed);
  }

  /** SH-05 单工单软预算显式调整：同源 JSON 保护 + 绝对值 + 乐观锁版本 + 仅当前单生效。 */
  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/budget")
  public ExternalHubModels.BudgetSnapshot updateBudget(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestBody ExternalHubModels.BudgetUpdateRequest body) {
    guardDecision(request);
    String allowed = autonomyService == null ? "" : autonomyService.allowedProject();
    return service.updateBudget(projectId, runId, body, allowed);
  }

  /** 主/子任务只读汇总；不包含也不接受任何审批写入。 */
  public ExternalHubModels.RunAggregate aggregate(
      HttpServletRequest request, String projectId, String runId) {
    return aggregate(request, projectId, runId, "", "", "");
  }

  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/environments")
  public ExternalEnvironments.View environments(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId) {
    guard(request);
    service.requireQueueProjectAccess(projectId);
    if (autonomyService == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "调度器不可用");
    return autonomyService.environmentView(projectId, runId);
  }

  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/aggregate")
  public ExternalHubModels.RunAggregate aggregate(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestParam(name = "mode", required = false, defaultValue = "") String mode,
      @RequestParam(name = "version", required = false, defaultValue = "") String version,
      @RequestParam(name = "after", required = false, defaultValue = "") String after) {
    guard(request);
    if (mode == null || mode.isBlank()) {
      return service.aggregate(projectId, runId);
    }
    return service.aggregate(projectId, runId, mode, version, after);
  }

  /** SH-08 只读交付预检（结构化结果 + 同源中文报告）；绝不合并、提交、推送、建 PR、部署或改写原记录。 */
  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/preflight")
  public ExternalDeliveryPreflightModels.PreflightReport preflight(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId) {
    guard(request);
    rejectOverrideQueryParams(request);
    if (preflightService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "交付预检服务不可用");
    }
    return preflightService.preflight(projectId, runId);
  }

  /** SH-08 只读交付预检规范中文报告（纯文本同源输出）。 */
  @GetMapping(
      value = "/api/external/projects/{projectId}/runs/{runId}/preflight/report",
      produces = "text/plain;charset=UTF-8")
  public String preflightReport(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId) {
    guard(request);
    rejectOverrideQueryParams(request);
    if (preflightService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "交付预检服务不可用");
    }
    return preflightService.preflight(projectId, runId).reportText();
  }

  /** SH-09 只读发布记录（本机 Hub 与工作台同源；严格只读，不建分支、不建 PR、不推送、不修改原记录）。 */
  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/release")
  public ExternalReleaseRecordModels.ReleaseRecord releaseRecord(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId) {
    guard(request);
    rejectOverrideQueryParams(request);
    if (releaseRecordService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "只读发布记录服务不可用");
    }
    return releaseRecordService.releaseRecord(projectId, runId);
  }

  /** SH-09 只读发布记录同源中文报告（纯文本输出）。 */
  @GetMapping(
      value = "/api/external/projects/{projectId}/runs/{runId}/release/report",
      produces = "text/plain;charset=UTF-8")
  public String releaseRecordReport(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId) {
    guard(request);
    rejectOverrideQueryParams(request);
    if (releaseRecordService == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "只读发布记录服务不可用");
    }
    return releaseRecordService.releaseRecord(projectId, runId).reportText();
  }

  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/decisions")
  public ExternalHubModels.DecisionView decide(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestBody ExternalHubModels.DecisionRequest body) {
    guardDecision(request);
    return service.decide(projectId, runId, body);
  }

  /** 单张异常工单可撤销归档：复用同源与 JSON 防护，仅写独立归档标记。 */
  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/archive")
  public ExternalHubModels.InboxItem archive(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestBody ExternalHubModels.ArchiveRequest body) {
    guardDecision(request);
    return service.archiveInboxItem(projectId, runId, body);
  }

  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/tool-calls")
  public List<ExternalToolApprovals.View> toolCalls(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId) {
    guard(request);
    service.requireQueueProjectAccess(projectId);
    if (service.readManifestReadOnly(projectId, runId) == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不可读");
    }
    return ExternalToolApprovals.history(service.readRawAutonomyState(projectId, runId));
  }

  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/tool-calls/decision")
  public List<ExternalToolApprovals.View> decideTool(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId,
      @RequestBody ExternalToolApprovals.Decision body) throws java.io.IOException {
    guardDecision(request);
    rejectOverrideQueryParams(request);
    if (autonomyService == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "自主调度不可用");
    service.requireQueueProjectAccess(projectId);
    return autonomyService.decideTool(projectId, runId, body);
  }

  /** 单张已归档工单恢复：复用同源与 JSON 防护，仅移除归档标记，不重试不调度。 */
  @PostMapping("/api/external/projects/{projectId}/runs/{runId}/unarchive")
  public ExternalHubModels.InboxItem unarchive(
      HttpServletRequest request,
      @PathVariable String projectId,
      @PathVariable String runId,
      @RequestBody ExternalHubModels.UnarchiveRequest body) {
    guardDecision(request);
    return service.unarchiveInboxItem(projectId, runId, body);
  }

  /** 让设计文档里的 /projects/P/runs/R 链接可直接打开静态页面。 */
  @GetMapping("/projects/{projectId}/runs/{runId}")
  public ResponseEntity<Void> redirect(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId) {
    guard(request);
    if (!service.isEnabled()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "外部执行未启用");
    }
    String target =
        "/external.html?project="
            + URLEncoder.encode(projectId, StandardCharsets.UTF_8).replace("+", "%20")
            + "&run="
            + URLEncoder.encode(runId, StandardCharsets.UTF_8).replace("+", "%20");
    return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).build();
  }
}
