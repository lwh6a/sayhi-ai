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

  private final ExternalHubService service;
  private final ExternalQueueService queueService;

  public ExternalHubController(ExternalHubService service) {
    this(service, null);
  }

  @Autowired
  public ExternalHubController(ExternalHubService service, ExternalQueueService queueService) {
    this.service = service;
    this.queueService = queueService;
  }

  /** 仅允许本机回环 Host 与实际来源，且带 Origin 时必须同源。 */
  private void guard(HttpServletRequest request) {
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
    return service.detail(projectId, runId, after);
  }

  /** 主/子任务只读汇总；不包含也不接受任何审批写入。 */
  @GetMapping("/api/external/projects/{projectId}/runs/{runId}/aggregate")
  public ExternalHubModels.RunAggregate aggregate(
      HttpServletRequest request, @PathVariable String projectId, @PathVariable String runId) {
    guard(request);
    return service.aggregate(projectId, runId);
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
