package dev.sayhi.agent.hub.external;

import dev.sayhi.agent.hub.external.ExternalBatchDeliveryPreflightModels.BatchPreflightView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * SH-19 独立只读入口：批量交付前查出互相影响的工单。
 *
 * <p>与现有外部工作台相同的本机授权限制（回环 Host、回环来源、同源 Origin、禁止覆盖路径/仓库/分支/凭据参数）；
 * 仅新增本入口，不改动原控制器、配置、公共文件与单单判断逻辑；不提供任何写入接口。
 */
@RestController
public class ExternalBatchDeliveryPreflightController {

  private static final Pattern LOOPBACK_HOST =
      Pattern.compile("^(127\\.0\\.0\\.1|localhost|\\[::1\\])(:\\d{1,5})?$");

  private static final Set<String> FORBIDDEN_OVERRIDE_PARAMS =
      Set.of(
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

  /** 查询参数名白名单：仅接受 project 与重复的 ticketId，其余一律拒绝而不是静默忽略。 */
  private static final Set<String> ALLOWED_QUERY_PARAMS = Set.of("project", "ticketId");

  private final ExternalBatchDeliveryPreflightService batchService;

  @Autowired
  public ExternalBatchDeliveryPreflightController(ExternalBatchDeliveryPreflightService batchService) {
    this.batchService = batchService;
  }

  /**
   * 批量只读预检：同一明确项目 + 2 至 8 个不同工单编号，按输入顺序返回中文结论。
   *
   * <p>输入缺失或非法时返回 400 且整体不得成功；存在阻断项时返回 200 并标记 blocked。
   * 外部工作台未启用或项目未获本机授权时按 403 拦截，不降级为业务视图。
   */
  @GetMapping("/api/external/batch-preflight")
  public ResponseEntity<BatchPreflightView> batchPreflight(HttpServletRequest request) {
    guard(request);
    rejectOverrideQueryParams(request);
    rejectUnknownQueryParams(request);

    // 读取原始重复参数值：出现多个 project 时必须拒绝，不得静默只取首个项目。
    String[] rawProjects = request.getParameterValues("project");
    if (rawProjects != null && rawProjects.length > 1) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅接受一个 project 参数");
    }
    String project = rawProjects == null || rawProjects.length == 0 ? null : rawProjects[0];
    // 直接读取原始重复参数值，避免框架对列表参数做拆分或去重。
    String[] rawTickets = request.getParameterValues("ticketId");
    List<String> ticketIds = rawTickets == null ? null : Arrays.asList(rawTickets);

    BatchPreflightView view = batchService.batchPreflight(project, ticketIds);
    HttpStatus status = view.inputIssues().isEmpty() ? HttpStatus.OK : HttpStatus.BAD_REQUEST;
    return ResponseEntity.status(status).body(view);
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

  /** 严禁从请求参数指定或覆盖本机路径、仓库、分支、核验来源地址或凭据。 */
  private void rejectOverrideQueryParams(HttpServletRequest request) {
    if (request == null) return;
    Map<String, String[]> params = request.getParameterMap();
    if (params == null || params.isEmpty()) return;
    for (String key : params.keySet()) {
      if (key == null) continue;
      String normalized = key.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
      if (FORBIDDEN_OVERRIDE_PARAMS.contains(normalized)) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "不允许通过请求参数指定或覆盖路径、仓库、分支、核验来源地址或凭据");
      }
    }
  }

  /**
   * 查询参数名白名单校验：仅接受 {@code project} 与重复的 {@code ticketId}。
   *
   * <p>误传的 {@code ticketIds}、{@code ticket_id}、{@code projectId} 或其他覆盖参数一律拒绝，
   * 不得静默忽略而造成漏单或返回无阻断的成功结论。
   */
  private void rejectUnknownQueryParams(HttpServletRequest request) {
    if (request == null) return;
    Map<String, String[]> params = request.getParameterMap();
    if (params == null || params.isEmpty()) return;
    for (String key : params.keySet()) {
      if (key == null) continue;
      if (!ALLOWED_QUERY_PARAMS.contains(key)) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "仅接受 project 与重复的 ticketId 两个参数");
      }
    }
  }
}
