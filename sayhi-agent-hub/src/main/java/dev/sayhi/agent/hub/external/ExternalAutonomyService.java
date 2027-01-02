package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 仅由本机 CLI autonomy submit 触发的固定状态机。没有 Web 提交接口，不接受需求中的程序、参数或 cwd。
 * 每次启动先落 launch 意图；重启只核对原 PID/启动时刻和 CLI 真实清单，绝不盲目重发。
 */
@Service
public class ExternalAutonomyService {
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Pattern UUID_RE =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final String QUOTA_5H = "QUOTA_5H";
  private static final String QUOTA_EXHAUSTED = "QUOTA_EXHAUSTED";
  private static final String AUTH_ERROR = "AUTH_ERROR";
  private static final String NOT_SENT_CONFIRMED = "NOT_SENT_CONFIRMED";
  private static final String REJECTED = "REJECTED";
  private static final String BUDGET_PAUSED = ExternalBudgetEvaluator.REASON_BUDGET_PAUSED;
  private static final String HUMAN_REJECTED = "HUMAN_REJECTED";
  private static final String CHUNK_MISSING = "CHUNK_MISSING";
  private static final String DIGEST_MISMATCH = "DIGEST_MISMATCH";
  private static final String HANDOFF_MISMATCH = "HANDOFF_MISMATCH";
  private static final String NO_NEW_DIFF = "NO_NEW_DIFF";
  private static final String REPEATED_BLOCKER = "REPEATED_BLOCKER";
  /** SH-22：备用路线也明确额度耗尽时只标明待接管，不二次切换，也不代表已调用任何外部渠道。 */
  private static final String PENDING_CODEX = "PENDING_CODEX";
  private static final String MAX_REVISIONS_REACHED = "MAX_REVISIONS_REACHED";
  private static final String REVIEW_ALREADY_DISPATCHED = "REVIEW_ALREADY_DISPATCHED";
  private static final String BUDGET_EXHAUSTED = "BUDGET_EXHAUSTED";
  private static final String DESIGN_READ_DENIED = "DESIGN_READ_DENIED";
  private static final String EVIDENCE_READ_ONLY_TOOL_DENIED = "READ_ONLY_TOOL_DENIED";
  private static final Set<String> READ_ONLY_TOOLS = Set.of(
      "read_file",
      "view_file",
      "view_file_outline",
      "view_code_item",
      "list_dir",
      "list_directory",
      "find_by_name",
      "glob",
      "grep",
      "grep_search",
      "search_files",
      "read_directory");
  private static final String NEON_MODEL = "gemini-4-neon-high";
  private static final String DEVELOP_FALLBACK_MODEL = NEON_MODEL;
  private static final String REVIEW_FALLBACK_MODEL = "claude-opus-5-5-high";
  private static final String REVIEW_NEON_FALLBACK_MODEL = NEON_MODEL;
  private static final String ROUTE_FALLBACK = "fallback";
  private static final String ROUTE_FALLBACK_NEON = "fallback-neon";
  private static final Duration MAX_QUOTA_5H_WINDOW = Duration.ofHours(5).plusMinutes(5);
  private static final long DESIGN_RECHECK_TIMEOUT_MS = 15_000L;
  private static final int DESIGN_RECHECK_MAX_BYTES = 64 * 1024;
  private static final Pattern QUOTA_5H_BODY =
      Pattern.compile(
          "^API Error: Request rejected \\(429\\) · You have exceeded the 5-hour usage quota\\. It will reset at "
              + "((\\d{4}-\\d{2}-\\d{2})[ T](\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)"
              + "(?: ?(Z|[+-]\\d{2}:?\\d{2}))(?: [A-Za-z0-9_+.-]{1,16})?)"
              + "\\.(?: [^\\r\\n]*)?$");

  private final ObjectMapper mapper;
  private final ExternalHubService hubService;
  private final boolean enabled;
  private final Path root;
  private final String allowedProject;
  private final String nodeBin;
  private final String cliBin;
  private final String gitBin;
  private ExternalEnvironments.Catalog environments = new ExternalEnvironments.Catalog(null, null);
  private final String claudeBin;
  private final String agyBin;
  private final String designModel;
  private final String developModel;
  private final String reviewModel;
  private final long timeoutMs;
  private final boolean splitReview;
  private final boolean neonOnly;
  private ExternalAutonomyRouteMatrix routeMatrix = ExternalAutonomyRouteMatrix.disabled();
  private String mcodeBin = "";
  private String revisionRouteSource = ExternalAutonomyReadinessModels.SOURCE_DEVELOP;
  private final Map<String, Context> contexts = new HashMap<>();
  private final Set<String> evaluatedHistoricalRechecks = new HashSet<>();
  @Value("${sayhi.hub.autonomy.prepare-permission:allow}")
  private String preparePermission = "allow";
  @Value("${sayhi.hub.autonomy.collect-permission:allow}")
  private String collectPermission = "allow";
  @Value("${sayhi.hub.autonomy.recheck-design-run-id:}")
  private String recheckDesignRunId = "";
  @Value("${sayhi.hub.autonomy.max-auto-revisions:2}")
  private int maxAutoRevisions = 2;
  @Value("${sayhi.hub.autonomy.max-revision-tokens:0}")
  private long maxRevisionTokens = 0L;

  public ExternalAutonomyService(
      ObjectMapper mapper,
      ExternalHubService hubService,
      String mode,
      String dir,
      boolean enabled,
      String allowedProject,
      String nodeBin,
      String cliBin,
      String gitBin,
      String claudeBin,
      String agyBin,
      String designModel,
      String developModel,
      String reviewModel,
      long timeoutMs,
      boolean splitReview) {
    this(
        mapper,
        hubService,
        mode,
        dir,
        enabled,
        allowedProject,
        nodeBin,
        cliBin,
        gitBin,
        claudeBin,
        agyBin,
        designModel,
        developModel,
        reviewModel,
        timeoutMs,
        splitReview,
        false);
  }

  @Autowired
  public ExternalAutonomyService(
      ObjectMapper mapper,
      ExternalHubService hubService,
      @Value("${sayhi.hub.mode:off}") String mode,
      @Value("${SAYHI_EXTERNAL_DIR:}") String dir,
      @Value("${sayhi.hub.autonomy.enabled:false}") boolean enabled,
      @Value("${sayhi.hub.autonomy.project-id:}") String allowedProject,
      @Value("${sayhi.hub.autonomy.node-bin:}") String nodeBin,
      @Value("${sayhi.hub.autonomy.cli:}") String cliBin,
      @Value("${sayhi.hub.autonomy.git-bin:}") String gitBin,
      @Value("${sayhi.hub.autonomy.claude-bin:}") String claudeBin,
      @Value("${sayhi.hub.autonomy.agy-bin:}") String agyBin,
      @Value("${sayhi.hub.autonomy.design-model:gemini-4-neon-high}") String designModel,
      @Value("${sayhi.hub.autonomy.develop-model:kimi-k3-1-pro-261024}") String developModel,
      @Value("${sayhi.hub.autonomy.review-model:glm-5-4-261123}") String reviewModel,
      @Value("${sayhi.hub.autonomy.timeout-ms:7200000}") long timeoutMs,
      @Value("${sayhi.hub.autonomy.split-review:false}") boolean splitReview,
      @Value("${sayhi.hub.autonomy.neon-only:false}") boolean neonOnly) {
    this.mapper = mapper;
    this.hubService = hubService;
    this.allowedProject = allowedProject == null ? "" : allowedProject.trim();
    this.nodeBin = clean(nodeBin);
    this.cliBin = clean(cliBin);
    this.gitBin = clean(gitBin);
    this.claudeBin = clean(claudeBin);
    this.agyBin = clean(agyBin);
    this.designModel = clean(designModel);
    this.developModel = clean(developModel);
    this.reviewModel = clean(reviewModel);
    this.timeoutMs = timeoutMs;
    this.splitReview = splitReview;
    this.neonOnly = neonOnly;
    Path resolved = null;
    if ("standalone".equalsIgnoreCase(clean(mode)) && !clean(dir).isEmpty()) {
      try {
        resolved = Paths.get(clean(dir)).toRealPath();
      } catch (IOException ignored) {
        resolved = null;
      }
    }
    this.root = resolved;
    this.enabled = enabled && resolved != null;
  }

  // 配置只在容器初始化时读取；保留已有的构造器和未启用时的运行路径。
  @Autowired
  void configureStageRoutes(Environment environment) {
    environments = ExternalEnvironments.read(environment);
    routeMatrix = ExternalAutonomyRouteMatrix.read(environment, neonOnly);
    if (routeMatrix.usesMcode()) {
      mcodeBin = clean(environment.getProperty("sayhi.hub.autonomy.mcode-bin"));
    }
    revisionRouteSource = readRevisionRouteSource(environment);
  }

  /** 只记录修订阶段配置项是否成对出现，供只读就绪查询说明继承来源；不保留也不回显任何配置原文。 */
  private static String readRevisionRouteSource(Environment environment) {
    String client = clean(environment.getProperty("sayhi.hub.autonomy.stage-revision-client"));
    String model = clean(environment.getProperty("sayhi.hub.autonomy.stage-revision-model"));
    if (client.isEmpty() && model.isEmpty()) return ExternalAutonomyReadinessModels.SOURCE_DEVELOP;
    if (client.isEmpty() || model.isEmpty()) {
      return ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION_INCOMPLETE;
    }
    return ExternalAutonomyReadinessModels.SOURCE_STAGE_REVISION;
  }

  private static String clean(String value) {
    return value == null ? "" : value.trim();
  }

  private ExternalEnvironments.Check checkEnvironment(String pid, String rid, JsonNode state) {
    Path project = null;
    JsonNode worktree = null;
    String problem = "";
    if (!allowedProject.equals(pid) || isReadOnlyProject(pid)) {
      problem = "当前项目不在可派发范围";
    } else if (!configurationProblem().isEmpty() || !executable(nodeBin) || !executable(gitBin)) {
      problem = "自主调度、客户端或 Git 依赖未就绪，请检查派发就绪信息";
    } else {
      try {
        JsonNode registered = hubService.readProjectRecord(pid).orElseThrow(IOException::new);
        if (!pid.equals(registered.path("projectId").asText())) throw new IOException();
        project = Path.of(registered.path("root").asText(""));
      } catch (IOException | IllegalArgumentException e) {
        problem = "项目登记不可读";
      }
      Path record = manifestFile(pid, rid).resolveSibling("autonomy-worktree.json");
      if (!Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) {
        try {
          worktree = readJson(record, 262144);
        } catch (IOException invalidRecord) {
          worktree = mapper.nullNode(); // 已有登记损坏，仅阻断该单，绝不按没有工作区处理。
        }
      }
    }
    var location = new ExternalEnvironments.Location(root, project, gitBin, pid, rid, worktree);
    return ExternalEnvironments.inspect(environments, location, state, problem);
  }

  ExternalEnvironments.View environmentView(String pid, String rid) {
    if (!ID.matcher(pid).matches() || !UUID_RE.matcher(rid).matches()
        || hubService.readManifestReadOnly(pid, rid) == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不可读");
    }
    JsonNode state = hubService.readRawAutonomyState(pid, rid);
    return checkEnvironment(pid, rid, state).view();
  }

  private String configurationProblem() {
    ConfigIssue issue = configIssue();
    return issue == null ? "" : issue.reason();
  }

  /**
   * 派发前的静态配置与依赖校验（纯只读）。reason 与原有文案、判定顺序逐字一致，
   * category 与 nextStep 仅供 SH-21 只读就绪查询展示，不参与任何派发判定。
   */
  private ConfigIssue configIssue() {
    if (!enabled || !hubService.isEnabled()) {
      return new ConfigIssue(
          ExternalAutonomyReadinessModels.ISSUE_SERVICE_DISABLED,
          "自主调度未明确启用或 standalone 数据目录不可用",
          "确认本机以 standalone 模式启动、外部数据目录可用并显式开启自主调度开关，然后重启 Hub");
    }
    if (!ID.matcher(allowedProject).matches()) {
      return new ConfigIssue(
          ExternalAutonomyReadinessModels.ISSUE_PROJECT_NOT_CONFIGURED,
          "未配置唯一的 sayhi.hub.autonomy.project-id",
          "配置唯一的自主调度项目标识后重启 Hub；本查询不会回显该标识");
    }
    if (routeMatrix.enabled()) {
      if (!routeMatrix.problem().isEmpty()) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_ROUTE_CONFIG_INVALID,
            routeMatrix.problem(),
            "核对各阶段客户端与模型是否成对且属于允许组合，修正后重启 Hub");
      }
      if (!executable(nodeBin) || !program(cliBin) || !executable(gitBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "混合执行需要可执行的 node、git 与可读的 CLI 脚本，请使用绝对路径",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
      if (!executable(agyBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "混合执行需要可执行的 agy-bin",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
      if (routeMatrix.usesMcode() && !executable(mcodeBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "选用 M4 时需要可执行的 mcode-bin",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
      if (routeMatrix.quotaFailover() && !executable(claudeBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "开启额度接续时需要可执行的 claude-bin（复核备用路线）",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
    } else if (neonOnly) {
      if (!program(nodeBin) || !program(cliBin) || !program(gitBin) || !program(agyBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "全 Neon 模式需要 node、CLI、git、agy 都配置为可读的绝对普通文件",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
      boolean validDevelop = NEON_MODEL.equals(developModel) || "kimi-k3-1-pro-261024".equals(developModel);
      boolean validReview = NEON_MODEL.equals(reviewModel) || "glm-5-4-261123".equals(reviewModel);
      if (!NEON_MODEL.equals(designModel) || !validDevelop || !validReview) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_MODEL_CONFIG_INVALID,
            "自主调度模型与固定渠道不一致",
            "按当前模式核对设计、开发、复核的模型配置后重启 Hub");
      }
    } else {
      if (!program(nodeBin) || !program(cliBin) || !program(gitBin) || !program(claudeBin) || !program(agyBin)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_DEPENDENCY_UNAVAILABLE,
            "node、CLI、git、claude、agy 都必须配置为可读的绝对普通文件",
            "补齐所需本机依赖的绝对路径后重启 Hub；本查询不会回显任何路径");
      }
      if (!NEON_MODEL.equals(designModel)
          || !"kimi-k3-1-pro-261024".equals(developModel)
          || !"glm-5-4-261123".equals(reviewModel)) {
        return new ConfigIssue(
            ExternalAutonomyReadinessModels.ISSUE_MODEL_CONFIG_INVALID,
            "自主调度模型与固定渠道不一致",
            "按当前模式核对设计、开发、复核的模型配置后重启 Hub");
      }
    }
    if (timeoutMs < 0) {
      return new ConfigIssue(
          ExternalAutonomyReadinessModels.ISSUE_TIMEOUT_INVALID,
          "timeout-ms 不能为负数",
          "把超时配置调整为非负值后重启 Hub");
    }
    return null;
  }

  /**
   * SH-21 派单前只读就绪查询：复用派发前的静态校验与同一套路由选择，不派发、不触发模型、
   * 不写任何状态、不探测外部服务，也不回显路径、项目标识或配置原文。
   */
  ExternalAutonomyReadinessModels.AutonomyReadiness readiness() {
    ConfigIssue issue = configIssue();
    ExternalAutonomyReadinessModels.RouteSelection design = null;
    ExternalAutonomyReadinessModels.RouteSelection develop = null;
    ExternalAutonomyReadinessModels.RouteSelection revision = null;
    ExternalAutonomyReadinessModels.RouteSelection review = null;
    boolean selectionFailed = false;
    if (issue == null) {
      try {
        design = selection(effectiveDesignClient(), effectiveDesignModel());
        Action developAction = developmentAction(mapper.createObjectNode(), 0);
        develop = selection(developAction.client(), developAction.model());
        Action revisionAction = developmentAction(mapper.createObjectNode(), 2);
        revision = selection(revisionAction.client(), revisionAction.model());
        ReviewTarget reviewTarget = staticReviewTarget();
        review = reviewTarget == null ? null : selection(reviewTarget.client(), reviewTarget.model());
      } catch (RuntimeException e) {
        // 选择失败一律按不可派发处理，且不把异常原文暴露给查询方。
        selectionFailed = true;
      }
    }
    return ExternalAutonomyReadiness.assemble(
        new ExternalAutonomyReadinessModels.Input(
            hubService.isEnabled(),
            enabled,
            routeMatrix.enabled(),
            neonOnly,
            issue == null ? "" : issue.category(),
            issue == null ? "" : issue.reason(),
            issue == null ? "" : issue.nextStep(),
            design,
            develop,
            revision,
            review,
            routeMatrix.enabled()
                ? revisionRouteSource
                : ExternalAutonomyReadinessModels.SOURCE_DEVELOP,
            selectionFailed));
  }

  private static ExternalAutonomyReadinessModels.RouteSelection selection(String client, String model) {
    return new ExternalAutonomyReadinessModels.RouteSelection(client, agentDisplayName(client), model);
  }

  /**
   * 独立复核的静态主路线，沿用派发时使用的同一批常量与路由矩阵选择；
   * 默认模式按工单运行态切换的备用路线仍只在派发前由 resolveReviewTarget 决定。
   */
  private ReviewTarget staticReviewTarget() {
    if (routeMatrix.enabled()) {
      var target = routeMatrix.review();
      return target == null ? null : new ReviewTarget(target.client(), target.cliModel());
    }
    if (neonOnly) return new ReviewTarget("agy", NEON_MODEL);
    return new ReviewTarget("claude", reviewModel);
  }

  private record ConfigIssue(String category, String reason, String nextStep) {}

  private static boolean executable(String file) {
    return program(file) && Files.isExecutable(Paths.get(file));
  }

  private String effectiveDesignClient() {
    return routeMatrix.enabled() && routeMatrix.problem().isEmpty() ? routeMatrix.design().client() : "agy";
  }

  private String effectiveDesignModel() {
    return routeMatrix.enabled() && routeMatrix.problem().isEmpty() ? routeMatrix.design().cliModel() : designModel;
  }

  private String clientBin(String client) {
    return switch (client == null ? "" : client) {
      case "claude" -> claudeBin;
      case "agy" -> agyBin;
      case "mcode" -> mcodeBin;
      default -> "";
    };
  }

  private static String agentDisplayName(String client) {
    return switch (client == null ? "" : client) {
      case "agy" -> "Antigravity";
      case "mcode" -> "MiniMax Code";
      case "claude" -> "Claude Code";
      default -> client == null ? "" : client;
    };
  }

  private static boolean program(String value) {
    try {
      Path p = Paths.get(value);
      return p.isAbsolute() && Files.isRegularFile(p) && Files.isReadable(p);
    } catch (java.nio.file.InvalidPathException e) {
      return false;
    }
  }

  private Path requestRoot() {
    return root.resolve("autonomy").resolve("requests");
  }

  private Path stateFile(String projectId, String runId) {
    return root.resolve("autonomy").resolve("state").resolve(projectId).resolve(runId + ".json");
  }

  private Path manifestFile(String projectId, String runId) {
    return root.resolve("projects").resolve(projectId).resolve("runs").resolve(runId).resolve("manifest.json");
  }

  private JsonNode readJson(Path file, long maxBytes) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > maxBytes) {
      throw new IOException("unsafe or missing json");
    }
    return mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
  }

  private void writeJsonAtomic(Path file, JsonNode value) throws IOException {
    Files.createDirectories(file.getParent());
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp-" + UUID.randomUUID());
    Files.writeString(
        tmp,
        mapper.writeValueAsString(value) + "\n",
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  @Scheduled(fixedDelayString = "${sayhi.hub.autonomy.poll-ms:2000}", initialDelay = 1000)
  public synchronized void tick() {
    if (!enabled || !Files.isDirectory(requestRoot(), LinkOption.NOFOLLOW_LINKS)) return;
    List<Path> requests = new ArrayList<>();
    try (DirectoryStream<Path> projects = Files.newDirectoryStream(requestRoot())) {
      for (Path project : projects) {
        if (!Files.isDirectory(project, LinkOption.NOFOLLOW_LINKS)
            || !ID.matcher(project.getFileName().toString()).matches()) continue;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(project, "*.json")) {
          for (Path file : files) requests.add(file);
        }
      }
    } catch (IOException ignored) {
      return; // 下一轮重试读取目录；不发起任何模型。
    }
    requests.sort(Comparator.comparing(Path::toString));
    for (Path request : requests) {
      try {
        processRequest(request);
      } catch (Exception ignored) {
        // 单个坏请求或 I/O 异常不得影响其它项目；已有 launch 记录会在下轮继续核实。
      }
    }
  }

  boolean isEnabled() {
    return enabled;
  }

  String allowedProject() {
    return allowedProject;
  }

  String gitBin() {
    return gitBin;
  }

  Path root() {
    return root;
  }

  synchronized boolean isRunBusyInMemory(String projectId, String runId) {
    return contexts.containsKey(projectId + "/" + runId);
  }

  synchronized <T> T withSchedulerLock(java.util.function.Supplier<T> action) {
    return action.get();
  }

  boolean isNeonOnly() {
    return neonOnly;
  }

  boolean isReadOnlyProject(String projectId) {
    JsonNode projectJson = hubService.readProjectRecord(projectId).orElse(null);
    return hubService.isReadOnlyProject(projectId, projectJson, allowedProject);
  }

  /** 为工单详情补充含运行时路线与互斥状态的统一中断恢复诊断（纯只读）。 */
  public ExternalHubModels.RunDetail enrichDetail(ExternalHubModels.RunDetail detail) {
    return enrichDetail(detail, true);
  }

  public ExternalHubModels.RunDetail enrichDetail(ExternalHubModels.RunDetail detail, String after) {
    return enrichDetail(detail, after != null && !after.isBlank());
  }

  private ExternalHubModels.RunDetail enrichDetail(ExternalHubModels.RunDetail detail, boolean reloadAllEvents) {
    if (detail == null || detail.project() == null || detail.run() == null) {
      return detail;
    }
    String pid = detail.project().projectId();
    String rid = detail.run().runId();
    JsonNode manifest = hubService.readManifestReadOnly(pid, rid);
    JsonNode rawState = hubService.readRawAutonomyState(pid, rid);
    List<ExternalHubModels.EventView> allEvents =
        (reloadAllEvents || detail.events() == null)
            ? hubService.listAllEventsReadOnly(pid, rid)
            : detail.events();
    boolean readOnly = isReadOnlyProject(pid);
    boolean managed = enabled && !readOnly && ID.matcher(allowedProject).matches() && allowedProject.equals(pid);
    boolean busy = isRunBusyInMemory(pid, rid);
    ExternalHubModels.BudgetSnapshot budgetSnapshot =
        hubService.budgetSnapshotForDetail(detail, allowedProject);
    String budgetTargetStage =
        detail.autonomy() != null && detail.autonomy().present() && !detail.autonomy().currentStage().isBlank()
            ? detail.autonomy().currentStage()
            : detail.run().currentStage();
    boolean budgetAllowsStage =
        ExternalBudgetEvaluator.isStageAllowed(budgetSnapshot, budgetTargetStage);
    ExternalHubModels.RecoveryView recovery =
        ExternalRecoveryEvaluator.evaluate(
            pid,
            rid,
            manifest,
            rawState,
            detail.autonomy(),
            detail.stages(),
            allEvents,
            detail.gate(),
            detail.review(),
            detail.decisions(),
            detail.run().state(),
            new ExternalRecoveryEvaluator.RuntimeContext(
                readOnly, enabled, managed, neonOnly, busy, budgetAllowsStage));
    return hubService.withRecoveryAndBudget(detail, recovery, budgetSnapshot);
  }

  /**
   * 统一恢复操作入口（SH-04）：
   * <ul>
   *   <li>PROBE：只读回查原会话（无新模型调用），若已存在受信任终态则自动补读收口；</li>
   *   <li>RECONCILE：仅补读既有原生终态并收口（无新模型调用，不改写原始回执）；</li>
   *   <li>RETRY_STAGE：仅针对符合条件的单个失败阶段，强制校验风险确认、项目、阶段、证据、尝试号、pauseId 与幂等键，复用既有互斥与调度通道。</li>
   * </ul>
   */
  public ExternalHubModels.RecoveryActionResult executeRecovery(
      String projectId, String runId, ExternalHubModels.RecoveryActionRequest req) {
    if (!enabled || !hubService.isEnabled() || root == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "本机自主调度未启用，无法执行恢复操作");
    }
    if (projectId == null || !ID.matcher(projectId).matches() || runId == null || !UUID_RE.matcher(runId).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法项目或工单标识");
    }
    if (!hubService.isAllowedProject(projectId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该项目未在当前外部工作台授权范围内");
    }
    if (isReadOnlyProject(projectId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前为只读历史项目，不可写入、不可收口、不可重派");
    }
    if (!ID.matcher(allowedProject).matches() || !allowedProject.equals(projectId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该项目不在自主调度执行白名单中");
    }
    if (req == null || req.action() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少恢复操作类型");
    }
    String action = req.action().trim().toUpperCase();
    if (!ExternalRecoveryEvaluator.ACTION_PROBE.equals(action)
        && !ExternalRecoveryEvaluator.ACTION_RECONCILE.equals(action)
        && !ExternalRecoveryEvaluator.ACTION_RETRY_STAGE.equals(action)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的恢复操作：" + action);
    }

    return withSchedulerLock(
        () -> {
          String key = projectId + "/" + runId;
          if (contexts.containsKey(key)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该工单正在处理中，请稍后再试");
          }
          Context context = lockContext(projectId, runId);
          if (context == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "无法获取工单互斥锁，可能正在处理中");
          }
          contexts.put(key, context);
          try {
            ExternalHubModels.RunDetail detail = hubService.detail(projectId, runId, null);
            JsonNode manifest = readJson(manifestFile(projectId, runId), 2 * 1024 * 1024);
            if (!projectId.equals(manifest.path("projectId").asText(""))
                || !runId.equals(manifest.path("runId").asText(""))) {
              throw new ResponseStatusException(HttpStatus.FORBIDDEN, "工单清单归属不匹配");
            }
            if (isExplicitlyHumanRejected(context, manifest, detail.decisions())) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启或恢复");
            }
            ExternalHubModels.RecoveryView current =
                evaluateRecoveryForLockedRun(projectId, runId, manifest, context.state, detail);
            if (current.completed() || !current.visible()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "当前工单已完成、待审批或未中断，无需恢复操作");
            }
            if (current.readOnlyProject()) {
              throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只读历史项目不可写入或重派");
            }
            if (current.processAlive()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "检测到原有调用进程仍在运行，禁止重复发起");
            }
            String reqStage = clean(req.stage());
            if (reqStage.isEmpty() || !reqStage.equals(current.stage())) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "目标阶段已变化（当前：" + current.stage() + "），请刷新页面后核对");
            }
            if (req.expectedAttemptNo() == null || req.expectedAttemptNo().intValue() != current.attemptNo()) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "尝试编号已变化（当前：#" + current.attemptNo() + "），请刷新页面后核对");
            }
            String reqAttemptId = clean(req.expectedAttemptId());
            boolean requireAttemptIdMatch =
                !ExternalRecoveryEvaluator.ACTION_PROBE.equals(action);
            if (!current.attemptId().isEmpty()
                && ((requireAttemptIdMatch && reqAttemptId.isEmpty())
                    || (!reqAttemptId.isEmpty() && !reqAttemptId.equals(current.attemptId())))) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "尝试标识不匹配或缺失，请刷新页面后核对");
            }
            String reqCategory = clean(req.expectedCategory()).toUpperCase();
            if (!reqCategory.isEmpty() && !reqCategory.equals(current.recoveryCategory())) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "中断分类已更新为 " + current.categoryLabel() + "，请刷新页面后核对");
            }
            if (!current.allowedActions().contains(action)) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "当前状态不允许执行该操作（推荐：" + current.recommendedActionLabel() + "）");
            }

            if (ExternalRecoveryEvaluator.ACTION_PROBE.equals(action)) {
              return handleRecoveryProbeLocked(context, projectId, runId, current);
            }
            if (ExternalRecoveryEvaluator.ACTION_RECONCILE.equals(action)) {
              return handleRecoveryReconcileLocked(context, projectId, runId, current);
            }
            return handleRecoveryRetryLocked(context, projectId, runId, manifest, current, req);
          } catch (ResponseStatusException e) {
            throw e;
          } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "读取或保存恢复状态失败");
          } finally {
            release(key, context);
          }
        });
  }

  private ExternalHubModels.RecoveryView evaluateRecoveryForLockedRun(
      String projectId,
      String runId,
      JsonNode manifest,
      ObjectNode rawState,
      ExternalHubModels.RunDetail detail) {
    boolean readOnly = isReadOnlyProject(projectId);
    boolean managed = enabled && !readOnly && ID.matcher(allowedProject).matches() && allowedProject.equals(projectId);
    ExternalHubModels.BudgetSnapshot budgetSnapshot =
        hubService.budgetSnapshotForDetail(detail, allowedProject);
    String budgetTargetStage =
        detail.autonomy() != null && detail.autonomy().present() && !detail.autonomy().currentStage().isBlank()
            ? detail.autonomy().currentStage()
            : detail.run().currentStage();
    boolean budgetAllowsStage =
        ExternalBudgetEvaluator.isStageAllowed(budgetSnapshot, budgetTargetStage);
    return ExternalRecoveryEvaluator.evaluate(
        projectId,
        runId,
        manifest,
        rawState,
        detail.autonomy(),
        detail.stages(),
        detail.events(),
        detail.gate(),
        detail.review(),
        detail.decisions(),
        detail.run().state(),
        new ExternalRecoveryEvaluator.RuntimeContext(
            readOnly, enabled, managed, neonOnly, false, budgetAllowsStage));
  }

  private ExternalHubModels.RecoveryActionResult handleRecoveryProbeLocked(
      Context context, String projectId, String runId, ExternalHubModels.RecoveryView current)
      throws IOException {
    JsonNode report =
        runCliJsonCommand(
            List.of(
                nodeBin,
                cliBin,
                "autonomy",
                "probe",
                "--project",
                projectId,
                "--run",
                runId,
                "--stage",
                current.stage(),
                "--json"),
            "autonomy-recovery-probe");
    if (report == null
        || !"readonly-probe".equals(report.path("mode").asText(""))
        || !projectId.equals(report.path("projectId").asText(""))
        || !runId.equals(report.path("runId").asText(""))) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "只读回查原会话未能返回有效结果，未发起模型调用");
    }

    String probedAt = report.path("probedAt").asText(Instant.now().toString());
    String probeCategory = report.path("recoveryCategory").asText("").trim();
    if (probeCategory.isEmpty()) {
      probeCategory = ExternalRecoveryEvaluator.CAT_DISPATCHED_NO_TERMINAL;
    }
    String shortReason = ExternalRecoveryEvaluator.sanitizeText(report.path("shortReason").asText(""), 160);
    String recoveryHint = ExternalRecoveryEvaluator.sanitizeText(report.path("recoveryHint").asText(""), 180);
    String quotaResetAt = ExternalRecoveryEvaluator.extractQuotaResetText(report.path("quotaResetAt").asText(""));
    boolean dispatchedNoTerminal =
        ExternalRecoveryEvaluator.CAT_DISPATCHED_NO_TERMINAL.equalsIgnoreCase(probeCategory);
    boolean canReconcile = !dispatchedNoTerminal && report.path("canReconcile").asBoolean(false);
    boolean nativeTerminalFound =
        !dispatchedNoTerminal && report.path("nativeTerminalFound").asBoolean(false);
    boolean processAlive = report.path("processAlive").asBoolean(false);

    if (context.state != null) {
      ObjectNode probeNode = context.state.putObject("recoveryProbe");
      probeNode.put("stage", current.stage());
      probeNode.put("attemptNo", current.attemptNo());
      probeNode.put("attemptId", current.attemptId());
      probeNode.put("probedAt", probedAt);
      probeNode.put("recoveryCategory", probeCategory);
      probeNode.put("hasNativeResult", report.path("hasNativeResult").asText("UNKNOWN"));
      probeNode.put("canReconcile", canReconcile);
      probeNode.put("nativeTerminalFound", nativeTerminalFound);
      probeNode.put("processAlive", processAlive);
      probeNode.put("shortReason", shortReason);
      probeNode.put("recoveryHint", recoveryHint);
      probeNode.put("quotaResetAt", quotaResetAt);
      saveState(context);
    }

    event(
        projectId,
        runId,
        current.stage(),
        "meta",
        "只读回查原会话：" + current.stage(),
        "仅只读核查既有记录与原生会话元数据（未调用模型、未改写原始回执）："
            + (shortReason.isEmpty() ? probeCategory : shortReason)
            + "（"
            + current.evidence().safeLocation()
            + "）。",
        "");

    String reportStage = report.path("stage").asText("");
    String reportAttemptId = report.path("attemptId").asText("");
    boolean probeTargetMatches =
        (reportStage.isEmpty() || current.stage().equals(reportStage))
            && (reportAttemptId.isEmpty()
                || current.attemptId().isEmpty()
                || current.attemptId().equals(reportAttemptId));
    if (!processAlive && canReconcile && nativeTerminalFound && probeTargetMatches) {
      return handleRecoveryReconcileLocked(context, projectId, runId, current);
    }

    ExternalHubModels.RunDetail refreshedDetail = hubService.detail(projectId, runId, null);
    JsonNode refreshedManifest = readJson(manifestFile(projectId, runId), 2 * 1024 * 1024);
    ExternalHubModels.RecoveryView updated =
        evaluateRecoveryForLockedRun(projectId, runId, refreshedManifest, context.state, refreshedDetail);
    String msg =
        processAlive
            ? "回查显示原调用进程仍在运行，已继续等待，未发起重调。"
            : "只读回查完成（未调用模型）：" + updated.shortReason();
    return new ExternalHubModels.RecoveryActionResult(true, ExternalRecoveryEvaluator.ACTION_PROBE, msg, false, updated);
  }

  private ExternalHubModels.RecoveryActionResult handleRecoveryReconcileLocked(
      Context context, String projectId, String runId, ExternalHubModels.RecoveryView current)
      throws IOException {
    List<String> cmd = new ArrayList<>(List.of(
        nodeBin, cliBin, "autonomy", "reconcile", "--project", projectId, "--run", runId, "--stage", current.stage()));
    if (!current.attemptId().isEmpty()) {
      cmd.add("--expected-attempt");
      cmd.add(current.attemptId());
    }
    cmd.add("--json");
    JsonNode report = runCliJsonCommand(cmd, "autonomy-recovery-reconcile");
    if (report == null
        || !"reconcile-no-model-call".equals(report.path("mode").asText(""))
        || !projectId.equals(report.path("projectId").asText(""))
        || !runId.equals(report.path("runId").asText(""))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "未找到可补读的受信任原生终态，已保持暂停（未调用模型）");
    }

    String stageStatus = report.path("stageStatus").asText("");
    String reconciledReasonCode = report.path("reasonCode").asText("");
    ExternalHubModels.RunDetail afterDetail = hubService.detail(projectId, runId, null);
    JsonNode afterManifest = readJson(manifestFile(projectId, runId), 2 * 1024 * 1024);

    if (context.state != null) {
      context.state.putObject("launch");
      ExternalHubModels.Gate gate = afterDetail.gate();
      ExternalHubModels.ReviewView reviewView = afterDetail.review();
      String decided = validDecisionState(afterDetail.decisions());
      if (decided.isEmpty() && isGatePassReady(gate, reviewView, gate.patchSha256())) {
        context.state.put("lastPatchSha256", gate.patchSha256());
        awaitUser(
            context,
            "review",
            "已补读原生终态并核验审批闸门通过，等待你在原工单审批；未重新调用模型、不会代批或合并。");
      } else if ("done".equals(stageStatus) && !"review".equals(current.stage())) {
        String nextStage =
            "design".equals(current.stage())
                ? "develop"
                : "develop".equals(current.stage()) ? "review" : "review";
        pause(
            context,
            nextStage,
            "已补读阶段 " + current.stage() + " 的原生成功终态并收口（未重新调用模型）；原产物与用量已完整保留",
            "STAGE_RECONCILED");
      } else if ("done".equals(stageStatus) && "review".equals(current.stage())) {
        if (!decided.isEmpty()) {
          if (!gate.patchSha256().isBlank()) context.state.put("lastPatchSha256", gate.patchSha256());
          pause(
              context,
              "review",
              "原工单对当前补丁与复核已有用户最终决定（" + decided + "），未进入人工审批（未重新调用模型）",
              "USER_DECIDED");
        } else {
          pause(
              context,
              "review",
              "复核阶段已完成但未通过工作台审批闸门校验，未进入人工审批（未重新调用模型）" + problemSuffix(gate),
              "RECEIPT_INVALID");
        }
      } else {
        String nextCode = reconciledReasonCode.isEmpty() ? "STAGE_NOT_CONFIRMED" : reconciledReasonCode;
        pause(
            context,
            current.stage(),
            "已补读阶段 " + current.stage() + " 的原生失败终态并收口（未重新调用模型）；请核查后决定下一步",
            nextCode);
      }
    }

    ExternalHubModels.RunDetail finalDetail = hubService.detail(projectId, runId, null);
    ExternalHubModels.RecoveryView updated =
        evaluateRecoveryForLockedRun(projectId, runId, afterManifest, context.state, finalDetail);
    String message = ExternalRecoveryEvaluator.sanitizeText(report.path("message").asText(""), 180);
    if (message.isEmpty()) {
      message = "已完成只读补读与收口（未重新调用模型）。";
    }
    return new ExternalHubModels.RecoveryActionResult(
        true, ExternalRecoveryEvaluator.ACTION_RECONCILE, message, false, updated);
  }

  private ExternalHubModels.RecoveryActionResult handleRecoveryRetryLocked(
      Context context,
      String projectId,
      String runId,
      JsonNode manifest,
      ExternalHubModels.RecoveryView current,
      ExternalHubModels.RecoveryActionRequest req)
      throws IOException {
    if (!Boolean.TRUE.equals(req.billingRiskConfirmed())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "付费重试必须明确勾选并确认计费风险");
    }
    if (context.state == null || !"paused".equals(context.state.path("status").asText(""))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "当前工单未处于自主调度暂停态，拒绝通过网页重试");
    }
    String problem = configurationProblem();
    if (!problem.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "本机自主调度配置不可用：" + problem);
    }
    ensurePauseMetadata(context);
    String pauseId = context.state.path("pauseId").asText("");
    String expectedPauseId = clean(req.expectedPauseId());
    if (!UUID_RE.matcher(pauseId).matches()
        || !pauseId.equals(expectedPauseId)
        || pauseId.equals(context.state.path("lastConsumedPauseId").asText(""))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "暂停状态已变化或已消费，请刷新页面后重新核对");
    }
    if (ExternalRecoveryEvaluator.CAT_TERMINAL_SUCCESS.equals(current.recoveryCategory())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "当前阶段已有原生成功终态，请走只读补读收口，禁止付费重试");
    }
    if ("done".equalsIgnoreCase(manifest.path("stages").path(current.stage()).path("status").asText(""))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "已成功阶段锁定不可重试");
    }
    if (isMarkedSplitChangesBlocked(context)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "当前补丁复核结论为需修改，禁止原补丁重试，请登记新补丁");
    }
    if (ExternalRecoveryEvaluator.CAT_DISPATCHED_NO_TERMINAL.equals(current.recoveryCategory())
        && !current.probeCompletedForAttempt()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "未知终态必须先执行只读回查原会话，确认无结果后再决定是否重试");
    }

    // SH-05：恢复重试发起前先用当前可核实预算快照检查；余额不足直接拒绝，不写无效请求、不丢失原任务。
    ExternalHubModels.BudgetSnapshot budgetSnap =
        hubService.budgetSnapshot(projectId, runId, allowedProject);
    if (!ExternalBudgetEvaluator.isStageAllowed(budgetSnap, current.stage())) {
      ExternalHubModels.BudgetPauseInfo pauseInfo =
          ExternalBudgetEvaluator.buildPauseInfoForBlockedDispatch(
              budgetSnap,
              current.stage(),
              current.stage(),
              ExternalBudgetEvaluator.pendingStepsFromManifest(manifest, current.stage()),
              pauseId,
              Instant.now().toString());
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          pauseInfo.summaryMessage() + "；请先明确调整本单预算后再确认恢复");
    }

    String idempotencyKey =
        "retry|" + runId + "|" + current.stage() + "|" + current.attemptNo() + "|" + pauseId;
    if (idempotencyKey.equals(context.state.path("lastRecoveryIdempotencyKey").asText(""))
        || idempotencyKey.equals(context.state.path("lastConsumedRecoveryKey").asText(""))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "该次单阶段重试请求已提交，请勿重复触发");
    }

    // 若清单仍保留已死亡进程的 activeAttemptId，先调用既有只读安全清理 run resume 标记为 interrupted（不调用模型）。
    if (!manifest.path("activeAttemptId").asText("").isEmpty()) {
      boolean resumed =
          runCliSimpleCommand(
              List.of(nodeBin, cliBin, "run", "resume", "--project", projectId, "--run", runId),
              "autonomy-recovery-resume");
      if (!resumed) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "清理旧中断尝试占位失败（可能仍有锁或存活进程），未发起重试");
      }
    }

    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Instant pausedAt = parseInstant(context.state.path("pausedAt").asText(""));
    Instant lastReqAt = parseInstant(context.state.path("lastRequestCreatedAt").asText(""));
    if (pausedAt != null && !now.isAfter(pausedAt)) {
      now = pausedAt.plusMillis(1);
    }
    if (lastReqAt != null && !now.isAfter(lastReqAt)) {
      now = lastReqAt.plusMillis(1);
    }

    ObjectNode requestDoc = mapper.createObjectNode();
    requestDoc.put("version", 1);
    requestDoc.put("projectId", projectId);
    requestDoc.put("runId", runId);
    requestDoc.put("confirmRetry", true);
    requestDoc.put("pauseId", pauseId);
    requestDoc.put("retryStage", current.stage());
    requestDoc.put("expectedAttemptNo", current.attemptNo());
    if (!current.attemptId().isEmpty()) {
      requestDoc.put("expectedAttemptId", current.attemptId());
    }
    requestDoc.put("idempotencyKey", idempotencyKey);
    requestDoc.put("createdAt", now.toString());

    context.state.put("lastRecoveryIdempotencyKey", idempotencyKey);
    saveState(context);
    writeJsonAtomic(requestRoot().resolve(projectId).resolve(runId + ".json"), requestDoc);

    event(
        projectId,
        runId,
        current.stage(),
        "meta",
        "本人确认计费风险：申请单阶段重试（" + current.stage() + "）",
        "已核验项目、阶段（"
            + current.stage()
            + "）、尝试 #"
            + current.attemptNo()
            + " 与当前暂停绑定；复用同一工单、互斥与防重键接续该单个阶段，已成功阶段不重跑。",
        "");

    ExternalHubModels.RunDetail afterDetail = hubService.detail(projectId, runId, null);
    JsonNode afterManifest = readJson(manifestFile(projectId, runId), 2 * 1024 * 1024);
    ExternalHubModels.RecoveryView updated =
        evaluateRecoveryForLockedRun(projectId, runId, afterManifest, context.state, afterDetail);
    return new ExternalHubModels.RecoveryActionResult(
        true,
        ExternalRecoveryEvaluator.ACTION_RETRY_STAGE,
        "已登记单阶段重试请求（阶段：" + current.stage() + "），Hub 将在核验后接续该阶段；已成功阶段不会重跑。",
        true,
        updated);
  }

  private void processRequest(Path file) throws IOException {
    JsonNode request = readJson(file, 16384);
    String projectId = request.path("projectId").asText("");
    String runId = request.path("runId").asText("");
    String requestCreatedAt = request.path("createdAt").asText("");
    if (!ID.matcher(projectId).matches()
        || !UUID_RE.matcher(runId).matches()
        || !projectId.equals(file.getParent().getFileName().toString())
        || !(runId + ".json").equals(file.getFileName().toString())
        || requestCreatedAt.isBlank()) return;
    if (!ID.matcher(allowedProject).matches() || !allowedProject.equals(projectId)) return; // 非受信项目永不执行。

    String key = projectId + "/" + runId;
    Context context = contexts.get(key);
    if (context == null) {
      context = lockContext(projectId, runId);
      if (context == null) return;
      contexts.put(key, context);
    }
    ObjectNode state = context.state;
    boolean requestConfirmRetry = request.path("confirmRetry").asBoolean(false);
    if (state == null) {
      if (requestConfirmRetry) {
        release(key, context);
        return;
      }
      state = initialState(projectId, runId);
      context.state = state;
      state.put("lastRequestCreatedAt", requestCreatedAt);
      // 首次接单前先核实混合配置，异常时直接保存暂停及其依据，不发布接单成功事件。
      if (routeMatrix.enabled() && pauseIfInvalidConfiguration(context, "design")) return;
      saveState(context);
      event(projectId, runId, "design", "meta", "本机自主调度已接单",
          "等待 Hub 核实已完成阶段并交接"
              + (routeMatrix.enabled()
                  ? "（混合执行路线：" + routeSummary(state) + "）"
                  : neonOnly ? "（全 Neon 路线：agy / " + NEON_MODEL + "）" : "")
              + "；不会由页面或普通 run create 触发。", "");
    }

    String status = state.path("status").asText("queued");
    boolean freshRequest = !requestCreatedAt.equals(state.path("lastRequestCreatedAt").asText(""));
    if ("awaiting_user".equals(status)) {
      if (!freshRequest || requestConfirmRetry || !resumeForNewPatchIfEligible(context, requestCreatedAt, true)) {
        if (freshRequest && requestConfirmRetry) {
          state.put("lastRequestCreatedAt", requestCreatedAt);
          saveState(context);
        }
        release(key, context);
        return;
      }
    } else if ("paused".equals(status)) {
      ensurePauseMetadata(context);
      // 未决时不能用阶段重试代替工具决定。失效后保留历史，让新确认能重新规划。
      if (state.has("pendingTool")) {
        ObjectNode call = ExternalToolApprovals.pending(state);
        boolean active = call != null && "requires_action".equals(ExternalToolApprovals.status(call))
            && "ask".equals(toolPermission(call.path("tool").asText(""))) && !mixedRouteChanged(state);
        if (active) {
          if (freshRequest) {
            state.put("lastRequestCreatedAt", requestCreatedAt);
            saveState(context);
          }
          release(key, context);
          return;
        }
        if (toolRunArchived(projectId, runId)) {
          release(key, context);
          return;
        }
        ExternalToolApprovals.retire(state);
        state.put("reasonCode", "TOOL_EXPIRED").put("pauseReason", "工具申请过期或策略已变化，须在本机重新确认恢复");
        saveState(context);
        event(projectId, runId, "develop", "meta", "原工具授权失效", "旧申请已关闭，未执行工具。", "TOOL_EXPIRED");
      }
      if (!freshRequest) {
        if (tryHandlePausedDesignRecheck(context, file, request)) {
          return;
        }
        release(key, context);
        return;
      }
      if (requestConfirmRetry) {
        if (HUMAN_REJECTED.equals(state.path("reasonCode").asText(""))
            || !isValidPauseConfirmation(state, request, requestCreatedAt)
            || isMarkedSplitChangesBlocked(context)) {
          state.put("lastRequestCreatedAt", requestCreatedAt);
          saveState(context);
          release(key, context);
          return;
        }
        String reqRetryStage = request.path("retryStage").asText("").trim();
        String currentPausedStage = state.path("currentStage").asText("design");
        if (!reqRetryStage.isEmpty() && !reqRetryStage.equals(currentPausedStage)) {
          state.put("lastRequestCreatedAt", requestCreatedAt);
          saveState(context);
          release(key, context);
          return;
        }
        String reqIdemKey = request.path("idempotencyKey").asText("").trim();
        if (!reqIdemKey.isEmpty() && reqIdemKey.equals(state.path("lastConsumedRecoveryKey").asText(""))) {
          state.put("lastRequestCreatedAt", requestCreatedAt);
          saveState(context);
          release(key, context);
          return;
        }
        if (request.has("expectedAttemptNo") && request.path("expectedAttemptNo").isIntegralNumber()) {
          int expectedAttemptNo = request.path("expectedAttemptNo").asInt(-1);
          try {
            JsonNode currentManifest = readJson(manifestFile(projectId, runId), 2 * 1024 * 1024);
            if (expectedAttemptNo >= 0 && currentManifest.path("attemptSeq").asInt(-1) != expectedAttemptNo) {
              state.put("lastRequestCreatedAt", requestCreatedAt);
              saveState(context);
              release(key, context);
              return;
            }
            if ("done".equalsIgnoreCase(currentManifest.path("stages").path(currentPausedStage).path("status").asText(""))) {
              state.put("lastRequestCreatedAt", requestCreatedAt);
              saveState(context);
              release(key, context);
              return;
            }
          } catch (IOException e) {
            release(key, context);
            return;
          }
        }
        // 配置有误时不能消耗原调用、改绑路线，或将这次确认留给未来的配置。
        state.put("lastRequestCreatedAt", requestCreatedAt);
        if ((routeMatrix.enabled() || ExternalRecoveryEvaluator.isMixedStageRoute(state.path("route").asText("")))
            && pauseIfInvalidConfiguration(context, currentPausedStage)) {
          release(key, context);
          return;
        }
        String confirmedPauseId = state.path("pauseId").asText("");
        if (!reqIdemKey.isEmpty()) {
          state.put("lastConsumedRecoveryKey", reqIdemKey);
        }
        JsonNode oldLaunch = state.path("launch");
        if (!oldLaunch.path("action").asText("").isEmpty()) {
          if (!oldLaunch.path("exited").asBoolean(false)) {
            if (context.process != null && context.process.isAlive()) {
              pause(context, oldLaunch.path("stage").asText("design"), "旧调用仍存活，拒绝恢复重发", "PROCESS_ALIVE");
              return;
            }
            long oldPid = oldLaunch.path("pid").asLong(0);
            String expectedStart = oldLaunch.path("processStartedAt").asText("");
            if (oldPid <= 0 || expectedStart.isBlank()) {
              pause(context, oldLaunch.path("stage").asText("design"),
                  "旧发起记录缺少进程身份；即使显式重试也不能排除孤儿调用，请先人工核查", "LAUNCH_UNKNOWN");
              return;
            }
            Optional<ProcessHandle> oldProcess = ProcessHandle.of(oldPid);
            if (oldProcess.isPresent() && oldProcess.get().isAlive()) {
              String actualStart = oldProcess.get().info().startInstant().map(Instant::toString).orElse("");
              if (expectedStart.equals(actualStart)) {
                pause(context, oldLaunch.path("stage").asText("design"), "旧调用仍存活，拒绝恢复重发", "PROCESS_ALIVE");
                return;
              }
            }
          }
          state.putObject("launch");
        }
        state.put("lastConsumedPauseId", confirmedPauseId);
        state.remove("pauseId");
        state.remove("pausedAt");
        state.put("status", "queued");
        state.put("waitingOn", "hub");
        state.put("reasonCode", "");
        // 仅当前 pauseId 的显式确认能重新绑定路线，不能把确认沿用到下次重启后的新配置。
        state.put("route", routeSummary(state));
        state.put("confirmRetry", true);
        state.put("retryStage", state.path("currentStage").asText("design"));
        state.remove("pauseReason");
        state.remove("budgetPause");
        clearPendingDesignRecheck(state);
        saveState(context);
        event(projectId, runId, state.path("currentStage").asText("design"), "meta", "本机已显式确认恢复",
            "只接续首个未完成阶段；已确认 done 与既有真实用量保持不变。", "");
      } else if (syncReviewedNewPatchIfEligible(context, requestCreatedAt)) {
        release(key, context);
        return;
      } else if (!resumeForNewPatchIfEligible(context, requestCreatedAt, false)) {
        release(key, context);
        return;
      }
    } else if (freshRequest && requestConfirmRetry) {
      // queued / launching / running 期间到达的 confirmRetry=true 立即丢弃，绝不遗留到后续任一暂停后生效。
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
    }

    advance(context);
  }

  private boolean pauseIfInvalidConfiguration(Context context, String stage) throws IOException {
    String problem = configurationProblem();
    if (problem.isEmpty()) return false;
    if ("paused".equals(context.state.path("status").asText(""))) {
      // 只记下此次无效请求，不覆盖已存在的 pauseId、暂停原因、路线和原调用记录。
      saveState(context);
      event(context.projectId, context.runId, stage, "meta", "本机配置未通过，原工单继续暂停",
          problem + "。修正配置后须重新确认，本次没有发起调用。", "CONFIGURATION");
      return true;
    }
    pause(context, stage, problem, "CONFIGURATION");
    return true;
  }

  private ObjectNode initialState(String projectId, String runId) {
    ObjectNode state = mapper.createObjectNode();
    state.put("version", 1);
    state.put("projectId", projectId);
    state.put("runId", runId);
    state.put("status", "queued");
    state.put("waitingOn", "hub");
    state.put("currentStage", "design");
    state.put("reasonCode", "");
    state.put("confirmRetry", false);
    state.putObject("launch");
    state.putObject("routes");
    state.putObject("fallbacks");
    state.put("route", routeSummary(state));
    state.put("updatedAt", Instant.now().toString());
    return state;
  }

  private Context lockContext(String projectId, String runId) {
    try {
      Path lockPath = root.resolve("autonomy").resolve("locks").resolve(projectId + "-" + runId + ".lock");
      Files.createDirectories(lockPath.getParent());
      FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      try {
        FileLock lock = channel.tryLock();
        if (lock == null) {
          channel.close();
          return null;
        }
        ObjectNode state = null;
        Path statePath = stateFile(projectId, runId);
        if (Files.exists(statePath, LinkOption.NOFOLLOW_LINKS)) {
          JsonNode loaded = readJson(statePath, 131072);
          if (loaded instanceof ObjectNode object
              && projectId.equals(object.path("projectId").asText())
              && runId.equals(object.path("runId").asText())) {
            state = object;
          } else {
            throw new IOException("corrupt autonomy state"); // 损坏状态绝不重建后重发。
          }
        }
        return new Context(projectId, runId, channel, lock, state);
      } catch (OverlappingFileLockException e) {
        channel.close();
        return null;
      } catch (Exception e) {
        channel.close();
        return null;
      }
    } catch (IOException e) {
      return null;
    }
  }

  private void saveState(Context context) throws IOException {
    context.state.put("updatedAt", Instant.now().toString());
    writeJsonAtomic(stateFile(context.projectId, context.runId), context.state);
  }

  private void release(String key, Context context) {
    contexts.remove(key);
    try {
      context.lock.release();
    } catch (IOException ignored) {
    }
    try {
      context.channel.close();
    } catch (IOException ignored) {
    }
  }

  private boolean mixedRouteChanged(JsonNode state) {
    String previous = state.path("route").asText("");
    return (routeMatrix.enabled() || ExternalRecoveryEvaluator.isMixedStageRoute(previous))
        && !previous.equals(routeSummary(state));
  }

  private void advance(Context context) throws IOException {
    ObjectNode state = context.state;
    if (pauseIfInvalidConfiguration(context, state.path("currentStage").asText("design"))) return;
    if (!state.path("launch").path("action").asText("").isEmpty()) {
      reconcileLaunch(context);
      return;
    }
    if (mixedRouteChanged(state)) {
      pause(context, state.path("currentStage").asText("design"),
          "阶段配置已变更，请核对新路线后显式确认接续。未发起新调用。", "CONFIGURATION");
      return;
    }
    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      pause(context, "design", "原工单清单不可读，未发起模型", "MANIFEST_UNKNOWN");
      return;
    }
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      pause(context, "design", "原工单清单归属不匹配，未发起模型", "MANIFEST_UNKNOWN");
      return;
    }
    if (!manifest.path("activeAttemptId").asText("").isEmpty()) {
      pause(context, manifest.path("currentStage").asText("design"), "存在非本调度器核实的进行中尝试，先人工检查", "ATTEMPT_UNKNOWN");
      return;
    }
    String manifestState = manifest.path("state").asText("");
    if ("rejected".equals(manifestState)) {
      clearRevisionLoopState(state);
      pause(context, "review", "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启", HUMAN_REJECTED);
      return;
    }
    if ("approved".equals(manifestState)) {
      clearRevisionLoopState(state);
      pause(context, "review", "原工单已有用户最终决定（approved），自主调度不再执行", "USER_DECIDED");
      return;
    }

    // 若已进入受控自动修订阶段，先核查是否被人工终结，再按修订阶段（develop -> collect）推进，不落入旧补丁复核分支。
    String revisionPhase = state.path("revisionPhase").asText("");
    if (!revisionPhase.isEmpty()) {
      ExternalHubModels.RunDetail revDetail;
      try {
        revDetail = hubService.detail(context.projectId, context.runId, null);
      } catch (ResponseStatusException e) {
        pause(context, "develop", "修订推进前核验工单详情失败，已暂停", "GATE_UNKNOWN");
        return;
      }
      if (isExplicitlyHumanRejected(context, manifest, revDetail.decisions())) {
        clearRevisionLoopState(state);
        pause(context, "review", "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启", HUMAN_REJECTED);
        return;
      }
      String revDecided = validDecisionState(revDetail.decisions());
      if (!revDecided.isEmpty()) {
        clearRevisionLoopState(state);
        pause(context, "review", "原工单已有用户最终决定（" + revDecided + "），自主调度不再执行", "USER_DECIDED");
        return;
      }
      if ("develop".equals(revisionPhase)) {
        int nextRound = Math.max(2, state.path("activeRevisionRound").asInt(2));
        context.state.put("currentStage", "develop");
        if (!Files.isRegularFile(worktreeFile(context), LinkOption.NOFOLLOW_LINKS)) {
          clearRevisionLoopState(state);
          pause(context, "develop", "自动修订缺少本调度器隔离副本，已停止自动修订", "PATCH_UNKNOWN");
          return;
        }
        if (!Files.isRegularFile(revisionHandoffFile(context), LinkOption.NOFOLLOW_LINKS)) {
          clearRevisionLoopState(state);
          pause(context, "develop", "缺少修订退回交接清单（HANDOFF_MISMATCH），已停止推进，请人工核对", HANDOFF_MISMATCH);
          return;
        }
        JsonNode devNode = manifest.path("stages").path("develop");
        if (!retryAllowed(context, devNode)) return;
        start(context, developmentAction(state, nextRound), manifest);
        return;
      }
      if ("collect".equals(revisionPhase)) {
        context.state.put("currentStage", "develop");
        if (!Files.isRegularFile(worktreeFile(context), LinkOption.NOFOLLOW_LINKS)) {
          clearRevisionLoopState(state);
          pause(context, "develop", "自动修订采集缺少隔离副本，已停止", "PATCH_UNKNOWN");
          return;
        }
        start(context, new Action("collect", "develop", "hub", "", ""), manifest);
        return;
      }
      clearRevisionLoopState(state);
    }

    JsonNode design = manifest.path("stages").path("design");
    JsonNode develop = manifest.path("stages").path("develop");
    JsonNode review = manifest.path("stages").path("review");
    boolean designDone = "done".equals(design.path("status").asText());
    boolean developDone = "done".equals(develop.path("status").asText());
    JsonNode latestPatch = latestArtifact(manifest, "patch");
    boolean patchPresent = latestPatch != null;
    String manifestPatchSha = latestPatch == null ? "" : latestPatch.path("sha256").asText("");
    boolean reviewDone = "done".equals(review.path("status").asText());
    JsonNode latestReceipt = latestArtifact(manifest, "receipt");
    boolean receiptPresent = latestReceipt != null;

    if (patchPresent || receiptPresent || reviewDone
        || "awaiting_user".equals(manifestState) || "changes_requested".equals(manifestState)) {
      ExternalHubModels.RunDetail detail;
      try {
        detail = hubService.detail(context.projectId, context.runId, null);
      } catch (ResponseStatusException e) {
        pause(context, "review", "工作台详情与审批闸门核验失败，未发起复核或进入待批", "GATE_UNKNOWN");
        return;
      }
      ExternalHubModels.Gate gate = detail.gate();
      ExternalHubModels.ReviewView reviewView = detail.review();
      if (isExplicitlyHumanRejected(context, manifest, detail.decisions())) {
        if (!gate.patchSha256().isBlank()) state.put("lastPatchSha256", gate.patchSha256());
        pause(context, "review", "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启", HUMAN_REJECTED);
        return;
      }
      String decidedState = validDecisionState(detail.decisions());
      if (!decidedState.isEmpty()) {
        if (!gate.patchSha256().isBlank()) state.put("lastPatchSha256", gate.patchSha256());
        pause(context, "review", "原工单对当前补丁与复核已有用户最终决定（" + decidedState + "），自主调度不再执行", "USER_DECIDED");
        return;
      }
      if (!patchPresent) {
        if ("changes_requested".equals(manifestState)) {
          pause(context, "review", "独立复核结论为 CHANGES_REQUESTED，请打开原工单查看复核意见并决定后续修改，未进入人工审批", "CHANGES_REQUESTED");
          return;
        }
        if ("awaiting_user".equals(manifestState) || reviewDone) {
          pause(context, "review", "清单声称已完成复核或待审批，但缺少有效补丁产物，请打开原工单人工核查" + problemSuffix(gate), "PATCH_MISSING");
          return;
        }
      } else {
        String verifiedPatchSha = gate.patchSha256();
        if (verifiedPatchSha.isBlank()
            || (!manifestPatchSha.isBlank() && !manifestPatchSha.equals(verifiedPatchSha))
            || hasPatchProblem(gate)) {
          if (!manifestPatchSha.isBlank()) state.put("lastPatchSha256", manifestPatchSha);
          pause(context, "review", "当前补丁产物缺失、不可读或摘要校验未通过，未发起复核或进入待批" + problemSuffix(gate), "PATCH_INVALID");
          return;
        }
        state.put("lastPatchSha256", verifiedPatchSha);
        recordKnownPatchSha(state, verifiedPatchSha);
        boolean reviewMatchesPatch = reviewView.present()
            && verifiedPatchSha.equals(reviewView.patchSha256())
            && !gate.reviewSha256().isBlank();
        boolean currentReceiptBroken = receiptPresent
            && !reviewView.present()
            && isAtOrAfter(latestReceipt.path("createdAt").asText(""), latestPatch.path("createdAt").asText(""));

        String integrityCode = detectIntegrityMismatchFromGate(
            gate, isStaleHistoryReceiptOnSplitEarlyBlock(context, manifest, detail, verifiedPatchSha));
        if (!integrityCode.isEmpty() && (reviewDone || "awaiting_user".equals(manifestState) || reviewMatchesPatch || currentReceiptBroken)) {
          pause(context, "review",
              "复核结果触发完整性或交接一致性异常（" + integrityCode + "），已停止推进，请人工核对" + problemSuffix(gate),
              integrityCode);
          return;
        }

        if ("changes_requested".equals(manifestState)
            || (reviewMatchesPatch && "CHANGES_REQUESTED".equals(reviewView.verdict()))) {
          tryStartAutoRevision(
              context,
              manifest,
              detail,
              verifiedPatchSha,
              "独立复核结论为 CHANGES_REQUESTED");
          return;
        }
        if (reviewMatchesPatch && isGatePassReady(gate, reviewView, verifiedPatchSha)) {
          awaitUser(context, "review", "独立复核结论为 PASS，完整补丁与回执均已通过工作台审批闸门校验，等待你在原工单审批；不会代批或合并。");
          return;
        }
        if ("awaiting_user".equals(manifestState) || reviewDone || reviewMatchesPatch || currentReceiptBroken) {
          if (!receiptPresent || !reviewView.present()) {
            pause(context, "review", "复核回执缺失或不可读，未通过审批闸门校验，请打开原工单人工核查" + problemSuffix(gate), "RECEIPT_MISSING");
          } else if (!reviewMatchesPatch) {
            pause(context, "review", "复核回执与当前补丁摘要不匹配（DIGEST_MISMATCH / 陈旧回执），已停止推进，请人工核对" + problemSuffix(gate), DIGEST_MISMATCH);
          } else {
            pause(context, "review", "当前补丁的复核回执未通过工作台审批闸门校验，未进入人工审批" + problemSuffix(gate), "RECEIPT_INVALID");
          }
          return;
        }
      }
    }

    // 已有完整补丁的工单不再启动设计/开发/采集，只启动缺的独立复核。
    if (!patchPresent) {
      if (!designDone) {
        context.state.put("currentStage", "design");
        if (!retryAllowed(context, design)) return;
        start(context, new Action("design", "design", effectiveDesignClient(), effectiveDesignModel(),
            UUID.randomUUID().toString()), manifest);
        return;
      }
      if (!hasArtifact(manifest, "design") && !developDone) {
        pause(context, "develop", "设计阶段虽标 done，但缺少真实完整设计产物，拒绝无依据交接", "HANDOFF_MISSING");
        return;
      }
      if (!developDone) {
        context.state.put("currentStage", "develop");
        if (!retryAllowed(context, develop)) return;
        if (!Files.isRegularFile(worktreeFile(context), LinkOption.NOFOLLOW_LINKS)) {
          if (!checkBudgetBeforeDispatch(context, new Action("develop", "develop", "hub", "", ""), manifest)) {
            return;
          }
          start(context, new Action("prepare", "develop", "hub", "", ""), manifest);
        } else {
          start(context, developmentAction(state, 0), manifest);
        }
        return;
      }
      if (!Files.isRegularFile(worktreeFile(context), LinkOption.NOFOLLOW_LINKS)) {
        pause(context, "develop", "开发已完成但没有本调度器隔离副本，不能从原工程猜补丁", "PATCH_UNKNOWN");
        return;
      }
      start(context, new Action("collect", "develop", "hub", "", ""), manifest);
      return;
    }

    context.state.put("currentStage", "review");
    boolean reviewRetryConfirmed = context.state.path("confirmRetry").asBoolean(false)
        && "review".equals(context.state.path("retryStage").asText(""));
    String currentPatchSha = !manifestPatchSha.isBlank()
        ? manifestPatchSha
        : context.state.path("lastPatchSha256").asText("");
    boolean markedSplitChanges = isMarkedSplitChangesRequested(review, currentPatchSha)
        || hasMarkedSplitChangesEvent(context, currentPatchSha);
    if (markedSplitChanges
        || ("failed".equals(review.path("status").asText(""))
            && !reviewRetryConfirmed
            && isSplitPartChangesRequested(review.path("reason").asText("")))) {
      tryStartAutoRevision(
          context,
          manifest,
          null,
          currentPatchSha,
          "分片独立复核提前返回 CHANGES_REQUESTED 或含 BLOCK（" + review.path("reason").asText("") + "）");
      return;
    }
    String reviewStageReasonCode = review.path("reasonCode").asText("");
    if (CHUNK_MISSING.equals(reviewStageReasonCode)
        || DIGEST_MISMATCH.equals(reviewStageReasonCode)
        || HANDOFF_MISMATCH.equals(reviewStageReasonCode)) {
      pause(context, "review",
          "复核阶段检测到完整性或交接异常（" + reviewStageReasonCode + "：" + review.path("reason").asText("")
              + "），已停止推进，请人工核对",
          reviewStageReasonCode);
      return;
    }
    if (!currentPatchSha.isBlank()
        && !reviewRetryConfirmed
        && state.path("dispatchedReviews").has(currentPatchSha)) {
      pause(context, "review",
          "当前补丁（" + shortSha(currentPatchSha)
              + "）本轮已发起过一次独立复核请求，每轮只发起一次复核，禁止重复发起；请核对原复核结果或回执",
          REVIEW_ALREADY_DISPATCHED);
      return;
    }
    if (!retryAllowed(context, review)) return;
    if (routeMatrix.enabled()) {
      var reviewTarget = routeMatrix.review();
      start(context, new Action("review", "review", reviewTarget.client(), reviewTarget.cliModel(),
          UUID.randomUUID().toString()), manifest);
      return;
    }
    if (neonOnly) {
      start(context, new Action("review", "review", "agy", NEON_MODEL, UUID.randomUUID().toString()), manifest);
      return;
    }
    ReviewTarget target = resolveReviewTarget(context, manifest, currentPatchSha);
    start(context, new Action("review", "review", target.client(), target.model(), UUID.randomUUID().toString()), manifest);
  }

  private void ensurePauseMetadata(Context context) throws IOException {
    ObjectNode state = context.state;
    String pauseId = state.path("pauseId").asText("");
    Instant pausedAt = parseInstant(state.path("pausedAt").asText(""));
    if (UUID_RE.matcher(pauseId).matches() && pausedAt != null) return;
    state.put("pauseId", UUID.randomUUID().toString());
    state.put("pausedAt", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
    state.put("confirmRetry", false);
    state.remove("retryStage");
    saveState(context);
  }

  private static boolean isValidPauseConfirmation(ObjectNode state, JsonNode request, String requestCreatedAt) {
    String expectedPauseId = state.path("pauseId").asText("");
    String requestPauseId = request.path("pauseId").asText("");
    if (!UUID_RE.matcher(expectedPauseId).matches() || !expectedPauseId.equals(requestPauseId)) {
      return false;
    }
    if (expectedPauseId.equals(state.path("lastConsumedPauseId").asText(""))) {
      return false;
    }
    Instant pausedAt = parseInstant(state.path("pausedAt").asText(""));
    Instant reqAt = parseInstant(requestCreatedAt);
    return pausedAt != null && reqAt != null && reqAt.isAfter(pausedAt);
  }

  private static boolean isFreshStage(JsonNode stage) {
    String name = stage.path("status").asText("pending");
    return stage.path("attemptId").asText("").isEmpty() && ("pending".equals(name) || name.isEmpty());
  }

  private static boolean isUnresolvedStage(JsonNode stage) {
    String name = stage.path("status").asText("");
    return "running".equals(name) || "interrupted".equals(name);
  }

  private static boolean isUnknownCallPause(String code) {
    return "LAUNCH_UNKNOWN".equals(code)
        || "SPAWN_UNKNOWN".equals(code)
        || "PROCESS_ALIVE".equals(code)
        || "PROCESS_IDENTITY".equals(code)
        || "RECEIPT_UNKNOWN".equals(code)
        || "ATTEMPT_UNKNOWN".equals(code)
        || "ATTEMPT_INTERRUPTED".equals(code)
        || "ATTEMPT_MISMATCH".equals(code)
        || "MANIFEST_UNKNOWN".equals(code)
        || "GATE_UNKNOWN".equals(code)
        || "USER_DECIDED".equals(code)
        || HUMAN_REJECTED.equals(code);
  }

  private boolean retryAllowed(Context context, JsonNode stage) throws IOException {
    String name = stage.path("status").asText("pending");
    if (isFreshStage(stage) || "done".equals(name)) return true;
    String currentStage = context.state.path("currentStage").asText("design");
    if (context.state.path("confirmRetry").asBoolean(false)
        && currentStage.equals(context.state.path("retryStage").asText(""))) {
      return true;
    }
    pause(context, currentStage,
        "阶段已有失败、中断或未核实发起记录；请核查后用 CLI autonomy retry --confirm-retry", "RETRY_CONFIRMATION");
    return false;
  }

  private Path worktreeFile(Context context) {
    return root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("autonomy-worktree.json");
  }

  private static boolean hasArtifact(JsonNode manifest, String kind) {
    return latestArtifact(manifest, kind) != null;
  }

  private static JsonNode latestArtifact(JsonNode manifest, String kind) {
    JsonNode latest = null;
    for (JsonNode artifact : manifest.path("artifacts")) {
      if (kind.equals(artifact.path("kind").asText())) latest = artifact;
    }
    return latest;
  }

  private String routeSummary(JsonNode state) {
    if (routeMatrix.enabled()) {
      // 如果配置异常，保留工单上一次的有效路线，供重启后核对原发起记录。
      if (routeMatrix.problem().isEmpty()) return routeMatrix.routeSummary();
      String previous = state.path("route").asText("");
      return previous.isBlank() ? ExternalAutonomyRouteMatrix.WAITING_CONFIGURATION : previous;
    }
    if (neonOnly) {
      return "design=agy/" + NEON_MODEL
          + ";develop=agy/" + NEON_MODEL
          + ";review=agy/" + NEON_MODEL;
    }
    boolean devFb = ROUTE_FALLBACK.equals(state.path("routes").path("develop").asText(""));
    String revRoute = state.path("routes").path("review").asText("");
    String revPart = ROUTE_FALLBACK_NEON.equals(revRoute)
        ? "agy/" + REVIEW_NEON_FALLBACK_MODEL
        : ROUTE_FALLBACK.equals(revRoute)
            ? "agy/" + REVIEW_FALLBACK_MODEL
            : "claude/" + reviewModel;
    return "design=agy/" + designModel
        + ";develop=" + (devFb ? "agy/" + DEVELOP_FALLBACK_MODEL : "claude/" + developModel)
        + ";review=" + revPart;
  }

  private void resetOpusReviewFallback(ObjectNode state) {
    ensureObject(state, "fallbacks").put("reviewOpus", 0);
    state.remove("reviewOpusFallbackPatchSha");
    if (ROUTE_FALLBACK_NEON.equals(state.path("routes").path("review").asText(""))) {
      if (state.path("fallbacks").path("review").asInt(0) > 0) {
        ensureObject(state, "routes").put("review", ROUTE_FALLBACK);
      } else {
        ensureObject(state, "routes").remove("review");
      }
    }
  }

  private boolean resumeForNewPatchIfEligible(Context context, String requestCreatedAt, boolean fromAwaitingUser)
      throws IOException {
    ObjectNode state = context.state;
    if (!state.path("launch").path("action").asText("").isEmpty()) {
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
      return false;
    }
    if (!fromAwaitingUser && isUnknownCallPause(state.path("reasonCode").asText(""))) {
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
      return false;
    }
    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      return false;
    }
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      return false;
    }
    String manifestState = manifest.path("state").asText("");
    JsonNode stages = manifest.path("stages");
    JsonNode review = stages.path("review");
    JsonNode latestPatch = latestArtifact(manifest, "patch");
    String newPatchSha = latestPatch == null ? "" : latestPatch.path("sha256").asText("");
    boolean anyUnresolvedStage = isUnresolvedStage(stages.path("design"))
        || isUnresolvedStage(stages.path("develop"))
        || isUnresolvedStage(review);
    boolean resetByNewPatch = manifest.path("activeAttemptId").asText("").isEmpty()
        && !anyUnresolvedStage
        && "in_progress".equals(manifestState)
        && "pending".equals(review.path("status").asText(""))
        && review.path("attemptId").asText("").isEmpty()
        && !newPatchSha.isBlank();
    if (!resetByNewPatch) {
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
      return false;
    }

    ExternalHubModels.RunDetail detail;
    try {
      detail = hubService.detail(context.projectId, context.runId, null);
    } catch (ResponseStatusException e) {
      return false;
    }
    if (!newPatchSha.equals(detail.gate().patchSha256())
        || hasPatchProblem(detail.gate())
        || isExplicitlyHumanRejected(context, manifest, detail.decisions())
        || !validDecisionState(detail.decisions()).isEmpty()
        || (detail.review().present() && newPatchSha.equals(detail.review().patchSha256()))) {
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
      return false;
    }

    String previousPatchSha = state.path("lastPatchSha256").asText("");
    if (previousPatchSha.isBlank() && detail.review().present()) {
      previousPatchSha = detail.review().patchSha256();
    }
    if (previousPatchSha.isBlank()) {
      JsonNode prevPatch = previousArtifact(manifest, "patch");
      if (prevPatch != null) previousPatchSha = prevPatch.path("sha256").asText("");
    }
    boolean requireDifferentPrevious = fromAwaitingUser || "review".equals(state.path("currentStage").asText(""));
    if ((requireDifferentPrevious && previousPatchSha.isBlank())
        || (!previousPatchSha.isBlank() && previousPatchSha.equals(newPatchSha))) {
      state.put("lastRequestCreatedAt", requestCreatedAt);
      saveState(context);
      return false;
    }

    clearRevisionLoopState(state);
    state.put("lastRequestCreatedAt", requestCreatedAt);
    state.put("status", "queued");
    state.put("waitingOn", "hub");
    state.put("currentStage", "review");
    state.put("reasonCode", "");
    state.put("confirmRetry", false);
    state.remove("retryStage");
    state.remove("pauseId");
    state.remove("pausedAt");
    state.remove("pauseReason");
    state.remove("budgetPause");
    resetOpusReviewFallback(state);
    state.put("route", routeSummary(state));
    saveState(context);
    event(context.projectId, context.runId, "review", "meta", "本机已提交新补丁待复核",
        "已核实本机按新补丁重置规则登记新补丁（摘要 " + shortSha(newPatchSha)
            + "），仅接力新版本独立复核，不重跑已完成开发或旧补丁。", "");
    return true;
  }

  private boolean syncReviewedNewPatchIfEligible(Context context, String requestCreatedAt) throws IOException {
    ObjectNode state = context.state;
    if (!"CHANGES_REQUESTED".equals(state.path("reasonCode").asText(""))) return false;
    if (!state.path("launch").path("action").asText("").isEmpty()) return false;

    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      return false;
    }
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      return false;
    }
    if (!manifest.path("activeAttemptId").asText("").isEmpty()) return false;
    if (!"awaiting_user".equals(manifest.path("state").asText(""))) return false;

    JsonNode stages = manifest.path("stages");
    JsonNode design = stages.path("design");
    JsonNode develop = stages.path("develop");
    JsonNode review = stages.path("review");
    if (isUnresolvedStage(design) || isUnresolvedStage(develop) || isUnresolvedStage(review)) {
      return false;
    }
    if (!isDoneOrFreshPending(design)
        || !isDoneOrFreshPending(develop)
        || !"done".equals(review.path("status").asText(""))
        || review.path("attemptId").asText("").isBlank()) {
      return false;
    }
    if (!review.path("exitCode").isMissingNode()
        && !review.path("exitCode").isNull()
        && review.path("exitCode").asInt(-1) != 0) {
      return false;
    }

    JsonNode latestPatch = latestArtifact(manifest, "patch");
    JsonNode latestReceipt = latestArtifact(manifest, "receipt");
    String newPatchSha = latestPatch == null ? "" : latestPatch.path("sha256").asText("");
    String manifestReceiptSha = latestReceipt == null ? "" : latestReceipt.path("sha256").asText("");
    if (newPatchSha.isBlank() || manifestReceiptSha.isBlank()) return false;

    String previousPatchSha = state.path("lastPatchSha256").asText("");
    if (previousPatchSha.isBlank()) {
      JsonNode prevPatch = previousArtifact(manifest, "patch");
      if (prevPatch != null) previousPatchSha = prevPatch.path("sha256").asText("");
    }
    if (previousPatchSha.isBlank() || previousPatchSha.equals(newPatchSha)) return false;

    ExternalHubModels.RunDetail detail;
    try {
      detail = hubService.detail(context.projectId, context.runId, null);
    } catch (ResponseStatusException e) {
      return false;
    }
    ExternalHubModels.Gate gate = detail.gate();
    ExternalHubModels.ReviewView reviewView = detail.review();
    if (isExplicitlyHumanRejected(context, manifest, detail.decisions())) return false;
    if (!validDecisionState(detail.decisions()).isEmpty()) return false;
    if (!newPatchSha.equals(gate.patchSha256()) || hasPatchProblem(gate)) return false;
    if (!manifestReceiptSha.equals(gate.reviewSha256())) return false;
    if (!isGatePassReady(gate, reviewView, newPatchSha)) return false;

    state.put("lastRequestCreatedAt", requestCreatedAt);
    state.put("lastPatchSha256", newPatchSha);
    awaitUser(context, "review",
        "已核实新补丁（摘要 " + shortSha(newPatchSha)
            + "）的独立复核已完成且结论为 PASS，完整补丁与回执均已通过工作台审批闸门校验，未重新发起客户端，等待你在原工单审批；不会代批或合并。");
    return true;
  }

  private static boolean isDoneOrFreshPending(JsonNode stage) {
    String name = stage.path("status").asText("");
    if ("done".equals(name)) {
      return stage.path("exitCode").isMissingNode()
          || stage.path("exitCode").isNull()
          || stage.path("exitCode").asInt(-1) == 0;
    }
    return isFreshStage(stage)
        && stage.path("sessionId").asText("").isEmpty()
        && stage.path("startedAt").asText("").isEmpty()
        && stage.path("endedAt").asText("").isEmpty()
        && stage.path("reasonCode").asText("").isEmpty()
        && (stage.path("exitCode").isMissingNode() || stage.path("exitCode").isNull());
  }

  private static boolean isGatePassReady(
      ExternalHubModels.Gate gate, ExternalHubModels.ReviewView reviewView, String verifiedPatchSha) {
    if (gate == null || reviewView == null || verifiedPatchSha == null || verifiedPatchSha.isBlank()) {
      return false;
    }
    boolean hasProblems = gate.problems() != null && !gate.problems().isEmpty();
    return gate.ready()
        && !gate.blocked()
        && !hasProblems
        && reviewView.present()
        && verifiedPatchSha.equals(reviewView.patchSha256())
        && !gate.reviewSha256().isBlank()
        && "PASS".equals(reviewView.verdict())
        && reviewView.blocking() == 0;
  }

  private ReviewTarget resolveReviewTarget(Context context, JsonNode manifest, String currentPatchSha)
      throws IOException {
    ObjectNode state = context.state;
    Instant now = Instant.now();
    String revRoute = state.path("routes").path("review").asText("");
    String fallbackSource = state.path("reviewFallbackSource").asText("");
    if (ROUTE_FALLBACK_NEON.equals(revRoute)) {
      String opusPatchSha = state.path("reviewOpusFallbackPatchSha").asText("");
      if (!currentPatchSha.isBlank() && !opusPatchSha.isBlank() && !currentPatchSha.equals(opusPatchSha)) {
        resetOpusReviewFallback(state);
        revRoute = state.path("routes").path("review").asText("");
        state.put("route", routeSummary(state));
        saveState(context);
      }
    }
    if (ROUTE_FALLBACK.equals(revRoute)) {
      Instant resetAt = parseInstant(state.path("reviewQuotaResetAt").asText(""));
      boolean recovered = false;
      String recoverReason = "";
      if ("develop_quota_5h".equals(fallbackSource)) {
        QuotaEvidence active = activeDevelopQuotaFallback(context, manifest, now);
        if (active == null) {
          recovered = true;
          recoverReason = resetAt != null && !now.isBefore(resetAt)
              ? "已过记录的 5h 限额重置时刻（" + resetAt + "），本次新复核按主路线 claude / " + reviewModel + " 发起。"
              : "原开发 5h 限额证据已恢复或不再有效，本次新复核按主路线 claude / " + reviewModel + " 发起。";
        }
      } else if (resetAt != null && !now.isBefore(resetAt)) {
        recovered = true;
        recoverReason = "已过记录的 5h 限额重置时刻（" + resetAt + "），本次新复核按主路线 claude / " + reviewModel + " 发起。";
      }
      if (recovered) {
        ensureObject(state, "routes").remove("review");
        ensureObject(state, "fallbacks").put("review", 0);
        ensureObject(state, "fallbacks").put("reviewOpus", 0);
        state.remove("reviewQuotaResetAt");
        state.remove("reviewFallbackSource");
        state.remove("reviewOpusFallbackPatchSha");
        state.put("route", routeSummary(state));
        if (QUOTA_5H.equals(state.path("reasonCode").asText(""))) {
          state.put("reasonCode", "");
        }
        saveState(context);
        event(context.projectId, context.runId, "review", "meta", "五小时限额已恢复：切回主复核路线", recoverReason, "");
        revRoute = "";
      }
    }
    if (ROUTE_FALLBACK_NEON.equals(revRoute)) {
      return new ReviewTarget("agy", REVIEW_NEON_FALLBACK_MODEL);
    }
    if (ROUTE_FALLBACK.equals(revRoute)) {
      return new ReviewTarget("agy", REVIEW_FALLBACK_MODEL);
    }
    QuotaEvidence devQuota = activeDevelopQuotaFallback(context, manifest, now);
    if (devQuota != null) {
      ensureObject(state, "fallbacks").put("review", 1);
      ensureObject(state, "routes").put("review", ROUTE_FALLBACK);
      state.put("reviewQuotaResetAt", devQuota.resetAt().toString());
      state.put("reviewFallbackSource", "develop_quota_5h");
      state.put("route", routeSummary(state));
      state.put("reasonCode", QUOTA_5H);
      saveState(context);
      event(context.projectId, context.runId, "review", "meta", "同套餐五小时限额：直接切换独立复核",
          "已核实本工单原生 Claude 开发 5h 限额失败（重置时刻 " + devQuota.rawResetText()
              + "，尚未到期）且开发已由 agy / " + DEVELOP_FALLBACK_MODEL
              + " 真实完成；不再调用受限 GLM，直接派给固定备用独立复核 agy / " + REVIEW_FALLBACK_MODEL + "。",
          QUOTA_5H);
      return new ReviewTarget("agy", REVIEW_FALLBACK_MODEL);
    }
    return new ReviewTarget("claude", reviewModel);
  }

  private QuotaEvidence activeDevelopQuotaFallback(Context context, JsonNode manifest, Instant now) {
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      return null;
    }
    JsonNode develop = manifest.path("stages").path("develop");
    if (!"done".equals(develop.path("status").asText(""))
        || !"agy".equals(develop.path("client").asText(""))
        || !DEVELOP_FALLBACK_MODEL.equals(develop.path("model").asText(""))) {
      return null;
    }
    String devAttemptId = develop.path("attemptId").asText("");
    String devSessionId = develop.path("sessionId").asText("");
    if (devAttemptId.isBlank() || devSessionId.isBlank()) return null;
    if (!develop.path("exitCode").isMissingNode()
        && !develop.path("exitCode").isNull()
        && develop.path("exitCode").asInt(-1) != 0) {
      return null;
    }
    Instant devEndedAt = parseInstant(develop.path("endedAt").asText(""));
    if (devEndedAt == null || devEndedAt.isAfter(now)) return null;
    Instant devStartedAt = parseInstant(develop.path("startedAt").asText(""));
    if (devStartedAt != null && devEndedAt.isBefore(devStartedAt)) return null;
    Instant runCreatedAt = parseInstant(manifest.path("createdAt").asText(""));

    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return null;

    QuotaEvidence latestQuota = null;
    Instant latestClaudeSuccess = null;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!isNativeClaudeTerminalEvent(ev, context.projectId, context.runId)) continue;
        String model = ev.path("model").asText("");
        String title = ev.path("title").asText("");
        Instant evTime = parseInstant(ev.path("time").asText(""));
        if (evTime == null || evTime.isAfter(now)) continue;

        if ((developModel.equals(model) || reviewModel.equals(model)) && title.startsWith("阶段完成：")) {
          if (latestClaudeSuccess == null || evTime.isAfter(latestClaudeSuccess)) {
            latestClaudeSuccess = evTime;
          }
          continue;
        }

        if (!"develop".equals(ev.path("stage").asText(""))
            || !developModel.equals(model)
            || !"阶段未成功：develop".equals(title)) {
          continue;
        }
        String attemptId = ev.path("attemptId").asText("");
        if (attemptId.isBlank() || attemptId.equals(devAttemptId)
            || ev.path("sessionId").asText("").equals(devSessionId)) {
          continue;
        }
        if (!QUOTA_5H.equals(ev.path("reasonCode").asText(""))) continue;
        if (runCreatedAt != null && evTime.isBefore(runCreatedAt)) continue;
        if (!evTime.isBefore(devEndedAt)) continue;
        if (devStartedAt != null && evTime.isAfter(devStartedAt)) continue;

        ParsedReset parsed = parseQuota5hReset(ev.path("body").asText(""));
        if (parsed == null) continue;
        Duration window = Duration.between(evTime, parsed.resetAt());
        if (window.isNegative() || window.isZero() || window.compareTo(MAX_QUOTA_5H_WINDOW) > 0) continue;
        if (!now.isBefore(parsed.resetAt())) continue;

        if (latestQuota == null
            || evTime.isAfter(latestQuota.failTime())
            || (evTime.equals(latestQuota.failTime()) && parsed.resetAt().isAfter(latestQuota.resetAt()))) {
          latestQuota = new QuotaEvidence(evTime, parsed.resetAt(), parsed.rawText());
        }
      }
    } catch (IOException ignored) {
      return null;
    }

    if (latestQuota == null) return null;
    if (latestClaudeSuccess != null && !latestClaudeSuccess.isBefore(latestQuota.failTime())) {
      return null;
    }
    return latestQuota;
  }

  private Instant findAttemptQuotaResetAt(Context context, String stageName, String attemptId, Instant now) {
    if (attemptId == null || attemptId.isBlank()) return null;
    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return null;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!isNativeClaudeTerminalEvent(ev, context.projectId, context.runId)) continue;
        if (!stageName.equals(ev.path("stage").asText(""))
            || !attemptId.equals(ev.path("attemptId").asText(""))
            || !QUOTA_5H.equals(ev.path("reasonCode").asText(""))) {
          continue;
        }
        Instant evTime = parseInstant(ev.path("time").asText(""));
        if (evTime == null || evTime.isAfter(now)) continue;
        ParsedReset parsed = parseQuota5hReset(ev.path("body").asText(""));
        if (parsed == null) continue;
        Duration window = Duration.between(evTime, parsed.resetAt());
        if (!window.isNegative() && !window.isZero() && window.compareTo(MAX_QUOTA_5H_WINDOW) <= 0
            && now.isBefore(parsed.resetAt())) {
          return parsed.resetAt();
        }
      }
    } catch (IOException ignored) {
      return null;
    }
    return null;
  }

  private boolean hasTrustedAgyOpusQuota5hEvent(
      Context context, String attemptId, JsonNode stage, String currentPatchSha) {
    if (attemptId == null || attemptId.isBlank() || stage == null) return false;
    if (!"agy".equals(stage.path("client").asText(""))
        || !REVIEW_FALLBACK_MODEL.equals(stage.path("model").asText(""))
        || !"result".equals(stage.path("terminal").asText(""))) {
      return false;
    }
    JsonNode exitCode = stage.path("exitCode");
    if (exitCode.isMissingNode() || exitCode.isNull() || !exitCode.isIntegralNumber() || exitCode.asInt(0) == 0) {
      return false;
    }
    String sessionId = stage.path("sessionId").asText("");
    if (!UUID_RE.matcher(sessionId).matches()) return false;
    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return false;
    String splitPrefix =
        currentPatchSha != null && !currentPatchSha.isBlank()
            ? "review-part|" + currentPatchSha + "|"
            : "";
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (isNativeAgyOpusReviewQuotaEvent(
            ev, context.projectId, context.runId, attemptId, sessionId, splitPrefix)) {
          return true;
        }
      }
    } catch (IOException ignored) {
      return false;
    }
    return false;
  }

  private static boolean isNativeAgyOpusReviewQuotaEvent(
      JsonNode ev,
      String projectId,
      String runId,
      String attemptId,
      String sessionId,
      String splitPrefix) {
    if (ev == null || !ev.isObject()) return false;
    if (!"external".equals(ev.path("namespace").asText(""))) return false;
    if (!projectId.equals(ev.path("projectId").asText(""))
        || !runId.equals(ev.path("runId").asText(""))) {
      return false;
    }
    if (!"terminal".equals(ev.path("type").asText(""))
        || !"review".equals(ev.path("stage").asText(""))
        || !"agy".equals(ev.path("agent").asText(""))
        || !"live".equals(ev.path("provenance").asText(""))
        || !"result".equals(ev.path("nativeId").asText(""))) {
      return false;
    }
    if (!ev.path("nativeSession").isBoolean() || !ev.path("nativeSession").asBoolean(false)) {
      return false;
    }
    if (!attemptId.equals(ev.path("attemptId").asText(""))
        || !sessionId.equals(ev.path("sessionId").asText(""))
        || !REVIEW_FALLBACK_MODEL.equals(ev.path("model").asText(""))
        || !QUOTA_5H.equals(ev.path("reasonCode").asText(""))) {
      return false;
    }
    String source = ev.path("source").asText("");
    String dedupKey = ev.path("dedupKey").asText("");
    if ("cli:agy".equals(source)) {
      return ("live|" + attemptId + "|terminal").equals(dedupKey);
    }
    if (!splitPrefix.isEmpty() && source.startsWith(splitPrefix)) {
      return dedupKey.startsWith("live|" + attemptId + "|part-") && dedupKey.endsWith("|terminal");
    }
    return false;
  }

  private static ReadDeniedEvidence parseTrustedReadDeniedEvidence(
      JsonNode evidence, String expectedModel, String expectedSessionId, int exitCode) {
    if (evidence == null || !evidence.isObject()) return null;
    if (!EVIDENCE_READ_ONLY_TOOL_DENIED.equals(evidence.path("code").asText(""))) return null;
    JsonNode executedNode = evidence.path("executedTools");
    if (!executedNode.isIntegralNumber() || executedNode.asInt(-1) != 0) return null;
    JsonNode sideEffectsNode = evidence.path("hasSideEffects");
    if (!sideEffectsNode.isBoolean() || sideEffectsNode.asBoolean(true)) return null;
    String model = evidence.path("model").asText("");
    String sessionId = evidence.path("sessionId").asText("");
    if (!expectedModel.equals(model) || !expectedSessionId.equals(sessionId)) return null;
    String terminalStatus = evidence.path("terminalStatus").asText("");
    boolean terminalStatusOk = ("SUCCESS".equals(terminalStatus) && exitCode == 0)
        || "ERROR".equals(terminalStatus)
        || "DENIED".equals(terminalStatus)
        || "PERMISSION_DENIED".equals(terminalStatus);
    if (!terminalStatusOk) return null;
    JsonNode toolsNode = evidence.path("deniedTools");
    if (!toolsNode.isArray() || toolsNode.isEmpty()) return null;
    List<String> tools = new ArrayList<>();
    for (JsonNode item : toolsNode) {
      if (!item.isTextual()) return null;
      String name = item.asText("").trim().toLowerCase();
      if (!READ_ONLY_TOOLS.contains(name)) return null;
      if (!tools.contains(name)) tools.add(name);
    }
    if (tools.isEmpty()) return null;
    tools.sort(String::compareTo);
    return new ReadDeniedEvidence(List.copyOf(tools), terminalStatus, model, sessionId);
  }

  private ReadDeniedEvidence findTrustedDesignReadDeniedEvidence(
      Context context, String attemptId, String expectedModel, JsonNode stage) {
    if (attemptId == null || attemptId.isBlank()
        || expectedModel == null || expectedModel.isBlank()
        || stage == null) {
      return null;
    }
    if (!"failed".equals(stage.path("status").asText(""))
        || !DESIGN_READ_DENIED.equals(stage.path("reasonCode").asText(""))
        || !"agy".equals(stage.path("client").asText(""))
        || !expectedModel.equals(stage.path("model").asText(""))
        || !"result".equals(stage.path("terminal").asText(""))) {
      return null;
    }
    JsonNode exitCodeNode = stage.path("exitCode");
    if (exitCodeNode.isMissingNode() || exitCodeNode.isNull() || !exitCodeNode.isIntegralNumber()) {
      return null;
    }
    int exitCode = exitCodeNode.asInt();
    String sessionId = stage.path("sessionId").asText("");
    if (!UUID_RE.matcher(sessionId).matches()) return null;
    ReadDeniedEvidence stageEvidence =
        parseTrustedReadDeniedEvidence(stage.path("evidence"), expectedModel, sessionId, exitCode);
    if (stageEvidence == null) return null;

    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return null;
    String expectedDedup = "live|" + attemptId + "|terminal";
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!ev.isObject()) continue;
        if (!"external".equals(ev.path("namespace").asText(""))
            || !context.projectId.equals(ev.path("projectId").asText(""))
            || !context.runId.equals(ev.path("runId").asText(""))) {
          continue;
        }
        if (!"terminal".equals(ev.path("type").asText(""))
            || !"design".equals(ev.path("stage").asText(""))
            || !"agy".equals(ev.path("agent").asText(""))
            || !"cli:agy".equals(ev.path("source").asText(""))
            || !"live".equals(ev.path("provenance").asText(""))
            || !"result".equals(ev.path("nativeId").asText(""))) {
          continue;
        }
        if (!ev.path("nativeSession").isBoolean() || !ev.path("nativeSession").asBoolean(false)) {
          continue;
        }
        if (!attemptId.equals(ev.path("attemptId").asText(""))
            || !sessionId.equals(ev.path("sessionId").asText(""))
            || !expectedModel.equals(ev.path("model").asText(""))
            || !DESIGN_READ_DENIED.equals(ev.path("reasonCode").asText(""))
            || !expectedDedup.equals(ev.path("dedupKey").asText(""))) {
          continue;
        }
        ReadDeniedEvidence eventEvidence =
            parseTrustedReadDeniedEvidence(ev.path("evidence"), expectedModel, sessionId, exitCode);
        if (eventEvidence != null && eventEvidence.equals(stageEvidence)) {
          return eventEvidence;
        }
      }
    } catch (IOException ignored) {
      return null;
    }
    return null;
  }

  private static boolean hasDesignReadDeniedRecheck(ObjectNode state) {
    JsonNode node = state.path("designReadDeniedRecheck");
    return node.isObject() && !node.isEmpty();
  }

  private static void clearPendingDesignRecheck(ObjectNode state) {
    state.remove("designReadDeniedRecheckPending");
    state.remove("designReadDeniedRecheckTargetAttemptId");
  }

  private static boolean isStateEligibleForDesignRecheck(ObjectNode state) {
    String code = state.path("reasonCode").asText("");
    return "paused".equals(state.path("status").asText(""))
        && "design".equals(state.path("currentStage").asText(""))
        && ("STAGE_NOT_CONFIRMED".equals(code)
            || (REJECTED.equals(code) && state.path("designReadDeniedRecheckPending").asBoolean(false)))
        && state.path("launch").path("action").asText("").isEmpty()
        && !state.path("confirmRetry").asBoolean(false)
        && state.path("designReadDeniedRetries").asInt(0) == 0;
  }

  private boolean matchesHistoricalDesignRecheckRun(String runId) {
    String configured = clean(recheckDesignRunId);
    return !configured.isEmpty() && UUID_RE.matcher(configured).matches() && configured.equals(runId);
  }

  private boolean tryHandlePausedDesignRecheck(Context context, Path requestFile, JsonNode request) throws IOException {
    ObjectNode state = context.state;
    boolean pendingAuto = state.path("designReadDeniedRecheckPending").asBoolean(false);
    String key = context.projectId + "/" + context.runId;
    boolean historicalConfigured = !pendingAuto
        && matchesHistoricalDesignRecheckRun(context.runId)
        && !evaluatedHistoricalRechecks.contains(key);
    if (!pendingAuto && !historicalConfigured) {
      return false;
    }
    if (historicalConfigured) {
      evaluatedHistoricalRechecks.add(key);
    }
    if (hasDesignReadDeniedRecheck(state)
        || !isStateEligibleForDesignRecheck(state)
        || request.path("confirmRetry").asBoolean(false)
        || !configurationProblem().isEmpty()) {
      if (pendingAuto) {
        clearPendingDesignRecheck(state);
        saveState(context);
      }
      return false;
    }

    String targetAttemptId = pendingAuto ? state.path("designReadDeniedRecheckTargetAttemptId").asText("") : "";
    if (pendingAuto && targetAttemptId.isBlank()) {
      clearPendingDesignRecheck(state);
      saveState(context);
      return false;
    }

    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      if (pendingAuto) {
        clearPendingDesignRecheck(state);
        saveState(context);
      }
      return false;
    }
    DesignRecheckCandidate candidate = findDesignRecheckCandidate(context, manifest, targetAttemptId);
    if (candidate == null) {
      if (pendingAuto) {
        clearPendingDesignRecheck(state);
        saveState(context);
      }
      return false;
    }

    // 核对命令读取磁盘状态前仅落盘独立占用字段，不影响 status、launch、confirmRetry 与 designReadDeniedRetries。
    clearPendingDesignRecheck(state);
    ObjectNode recheck = state.putObject("designReadDeniedRecheck");
    recheck.put("attemptId", candidate.attemptId());
    recheck.put("source", historicalConfigured ? "config" : "auto");
    recheck.put("startedAt", Instant.now().toString());
    recheck.put("status", "running");
    saveState(context);

    JsonNode report = runDesignInspectCommand(context.projectId, context.runId);
    if (report == null) {
      recheck.put("status", "failed");
      recheck.put("finishedAt", Instant.now().toString());
      saveState(context);
      return false;
    }

    // 原子重读最新请求与工单清单，防止补核期间并发请求、用户决定或新尝试造成误触。
    JsonNode latestRequest;
    JsonNode latestManifest;
    try {
      latestRequest = readJson(requestFile, 16384);
      latestManifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      recheck.put("status", "failed");
      recheck.put("finishedAt", Instant.now().toString());
      saveState(context);
      return false;
    }
    String expectedCreatedAt = state.path("lastRequestCreatedAt").asText("");
    if (!context.projectId.equals(latestRequest.path("projectId").asText(""))
        || !context.runId.equals(latestRequest.path("runId").asText(""))
        || !expectedCreatedAt.equals(latestRequest.path("createdAt").asText(""))
        || latestRequest.path("confirmRetry").asBoolean(false)
        || !isStateEligibleForDesignRecheck(state)) {
      recheck.put("status", "rejected");
      recheck.put("finishedAt", Instant.now().toString());
      saveState(context);
      return false;
    }
    DesignRecheckCandidate latestCandidate = findDesignRecheckCandidate(context, latestManifest, candidate.attemptId());
    if (latestCandidate == null || !latestCandidate.equals(candidate)) {
      recheck.put("status", "rejected");
      recheck.put("finishedAt", Instant.now().toString());
      saveState(context);
      return false;
    }

    String deniedTool = verifyDesignInspectReport(report, context, latestCandidate);
    if (deniedTool == null) {
      recheck.put("status", "rejected");
      recheck.put("finishedAt", Instant.now().toString());
      saveState(context);
      return false;
    }

    String consumedPauseId = state.path("pauseId").asText("");
    if (UUID_RE.matcher(consumedPauseId).matches()) {
      state.put("lastConsumedPauseId", consumedPauseId);
    }
    state.remove("pauseId");
    state.remove("pausedAt");
    state.remove("pauseReason");
    recheck.put("status", "confirmed");
    recheck.put("finishedAt", Instant.now().toString());
    recheck.put("tool", deniedTool);
    state.putObject("launch");
    state.put("status", "queued");
    state.put("waitingOn", "hub");
    state.put("designReadDeniedRetries", 1);
    state.put("designReadDeniedAttemptId", latestCandidate.attemptId());
    state.put("designReadDeniedSessionId", latestCandidate.sessionId());
    state.put("designReadDeniedTools", deniedTool);
    state.put("confirmRetry", false);
    state.remove("retryStage");
    state.put("reasonCode", DESIGN_READ_DENIED);
    saveState(context);
    String activeDesignModel = effectiveDesignModel();
    event(context.projectId, context.runId, "design", "meta",
        "原生补核确认设计读取被拒，自动接续一次",
        "原生补核确认设计读取被拒，自动接续一次 · Agent=Antigravity · 调用方式=CLI 全新纯文本只读续跑（1/1） · 模型="
            + activeDesignModel
            + " · 说明=只读离线补核已核实首次设计（attempt " + shortSha(latestCandidate.attemptId())
            + "，会话 " + shortSha(latestCandidate.sessionId())
            + "，模型 " + latestCandidate.model()
            + "）仅因只读工具权限被拒（" + deniedTool
            + "）；已保留原失败尝试与真实用量，自动发起唯一一次全新纯文本设计会话。",
        DESIGN_READ_DENIED);
    start(context, new Action("design", "design", "agy", activeDesignModel, UUID.randomUUID().toString(), true),
        latestManifest, true);
    return true;
  }

  private DesignRecheckCandidate findDesignRecheckCandidate(
      Context context, JsonNode manifest, String expectedAttemptId) {
    if (!"agy".equals(effectiveDesignClient())) return null;
    String activeDesignModel = effectiveDesignModel();
    if (manifest == null || !manifest.isObject()) return null;
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      return null;
    }
    if (!manifest.path("activeAttemptId").asText("").isEmpty()) return null;
    String manifestState = manifest.path("state").asText("");
    if ("approved".equals(manifestState)
        || "rejected".equals(manifestState)
        || "awaiting_user".equals(manifestState)
        || "changes_requested".equals(manifestState)) {
      return null;
    }
    if (manifest.path("attempts").isArray() && manifest.path("attempts").size() != 1) {
      return null;
    }
    if (hasArtifact(manifest, "design")
        || hasArtifact(manifest, "patch")
        || hasArtifact(manifest, "receipt")) {
      return null;
    }
    if (!isFreshStage(manifest.path("stages").path("develop"))
        || !isFreshStage(manifest.path("stages").path("review"))) {
      return null;
    }
    JsonNode stage = manifest.path("stages").path("design");
    String stageReason = stage.path("reasonCode").asText("");
    if (!"failed".equals(stage.path("status").asText(""))
        || !"agy".equals(stage.path("client").asText(""))
        || !activeDesignModel.equals(stage.path("model").asText(""))
        || !"result".equals(stage.path("terminal").asText(""))
        || (!stageReason.isEmpty() && !REJECTED.equals(stageReason))) {
      return null;
    }
    String attemptId = stage.path("attemptId").asText("");
    if (attemptId.isBlank()
        || (expectedAttemptId != null && !expectedAttemptId.isBlank() && !expectedAttemptId.equals(attemptId))) {
      return null;
    }
    String sessionId = stage.path("sessionId").asText("");
    if (!UUID_RE.matcher(sessionId).matches()) return null;
    JsonNode exitCodeNode = stage.path("exitCode");
    if (exitCodeNode.isMissingNode() || exitCodeNode.isNull() || !exitCodeNode.isIntegralNumber()) {
      return null;
    }
    int exitCode = exitCodeNode.asInt();

    ExternalHubModels.RunDetail detail;
    try {
      detail = hubService.detail(context.projectId, context.runId, null);
    } catch (ResponseStatusException e) {
      return null;
    }
    if (detail == null || !validDecisionState(detail.decisions()).isEmpty()) {
      return null;
    }

    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return null;
    String expectedDedup = "live|" + attemptId + "|terminal";
    int terminalCount = 0;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 512 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!ev.isObject() || !"terminal".equals(ev.path("type").asText(""))) continue;
        terminalCount++;
        if (terminalCount > 1) return null;
        if (!"external".equals(ev.path("namespace").asText(""))
            || !context.projectId.equals(ev.path("projectId").asText(""))
            || !context.runId.equals(ev.path("runId").asText(""))) {
          return null;
        }
        if (!"design".equals(ev.path("stage").asText(""))
            || !"agy".equals(ev.path("agent").asText(""))
            || !"cli:agy".equals(ev.path("source").asText(""))
            || !"live".equals(ev.path("provenance").asText(""))
            || !"result".equals(ev.path("nativeId").asText(""))) {
          return null;
        }
        if (!ev.path("nativeSession").isBoolean() || !ev.path("nativeSession").asBoolean(false)) {
          return null;
        }
        String evReason = ev.path("reasonCode").asText("");
        if (!attemptId.equals(ev.path("attemptId").asText(""))
            || !sessionId.equals(ev.path("sessionId").asText(""))
            || !activeDesignModel.equals(ev.path("model").asText(""))
            || !expectedDedup.equals(ev.path("dedupKey").asText(""))
            || (!evReason.isEmpty() && !REJECTED.equals(evReason))) {
          return null;
        }
      }
    } catch (IOException ignored) {
      return null;
    }
    if (terminalCount != 1) return null;
    return new DesignRecheckCandidate(attemptId, sessionId, activeDesignModel, exitCode);
  }

  private JsonNode runDesignInspectCommand(String projectId, String runId) {
    if (!ID.matcher(projectId).matches()
        || !allowedProject.equals(projectId)
        || !UUID_RE.matcher(runId).matches()) {
      return null;
    }
    return runCliJsonCommand(
        List.of(
            nodeBin, cliBin, "autonomy", "inspect-design",
            "--project", projectId,
            "--run", runId,
            "--json"),
        "autonomy-design-inspect");
  }

  private JsonNode runCliJsonCommand(List<String> command, String threadName) {
    if (!program(nodeBin) || !program(cliBin) || root == null) {
      return null;
    }
    Process process;
    try {
      ProcessBuilder builder = new ProcessBuilder(command);
      builder.environment().put("SAYHI_EXTERNAL_DIR", root.toString());
      builder.redirectErrorStream(false);
      builder.redirectError(ProcessBuilder.Redirect.DISCARD);
      process = builder.start();
    } catch (Exception e) {
      return null;
    }
    final Process proc = process;
    try {
      proc.getOutputStream().close();
    } catch (IOException ignored) {
    }
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    AtomicBoolean truncated = new AtomicBoolean(false);
    AtomicBoolean readError = new AtomicBoolean(false);
    Thread reader = new Thread(() -> {
      try (InputStream in = proc.getInputStream()) {
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
          int remaining = DESIGN_RECHECK_MAX_BYTES - stdout.size();
          if (remaining > 0) {
            stdout.write(buf, 0, Math.min(n, remaining));
          }
          if (n > remaining) {
            truncated.set(true);
            proc.destroyForcibly();
            break;
          }
        }
      } catch (IOException e) {
        readError.set(true);
      }
    }, threadName);
    reader.setDaemon(true);
    reader.start();

    boolean finished;
    try {
      finished = proc.waitFor(DESIGN_RECHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      proc.destroyForcibly();
      return null;
    }
    if (!finished) {
      proc.destroyForcibly();
      try {
        proc.waitFor(1000, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      try {
        reader.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return null;
    }
    try {
      reader.join(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
    if (reader.isAlive() || truncated.get() || readError.get() || proc.exitValue() != 0) {
      return null;
    }

    String text = stdout.toString(StandardCharsets.UTF_8).trim();
    if (text.isEmpty() || !text.startsWith("{") || !text.endsWith("}")) {
      return null;
    }
    try (JsonParser parser = mapper.getFactory().createParser(text)) {
      JsonNode parsed = mapper.<JsonNode>readTree(parser);
      if (parsed == null || !parsed.isObject() || parser.nextToken() != null) {
        return null;
      }
      return parsed;
    } catch (Exception e) {
      return null;
    }
  }

  private boolean runCliSimpleCommand(List<String> command, String threadName) {
    if (!program(nodeBin) || !program(cliBin) || root == null) {
      return false;
    }
    try {
      ProcessBuilder builder = new ProcessBuilder(command);
      builder.environment().put("SAYHI_EXTERNAL_DIR", root.toString());
      builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
      builder.redirectError(ProcessBuilder.Redirect.DISCARD);
      Process proc = builder.start();
      try {
        proc.getOutputStream().close();
      } catch (IOException ignored) {
      }
      boolean finished = proc.waitFor(DESIGN_RECHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      if (!finished) {
        proc.destroyForcibly();
        return false;
      }
      return proc.exitValue() == 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception e) {
      return false;
    }
  }

  private String verifyDesignInspectReport(
      JsonNode report, Context context, DesignRecheckCandidate candidate) {
    if (report == null || !report.isObject()) return null;
    if (!"readonly-offline-inspect".equals(report.path("mode").asText(""))
        || !context.projectId.equals(report.path("projectId").asText(""))
        || !context.runId.equals(report.path("runId").asText(""))) {
      return null;
    }
    if (!report.path("confirmed").isBoolean() || !report.path("confirmed").asBoolean(false)) {
      return null;
    }
    if (!DESIGN_READ_DENIED.equals(report.path("classification").asText(""))
        || !DESIGN_READ_DENIED.equals(report.path("reasonCode").asText(""))) {
      return null;
    }
    JsonNode design = report.path("design");
    if (!design.isObject()) return null;
    if (!"failed".equals(design.path("status").asText(""))
        || !"agy".equals(design.path("client").asText(""))
        || !candidate.model().equals(design.path("model").asText(""))
        || !candidate.attemptId().equals(design.path("attemptId").asText(""))
        || !candidate.sessionId().equals(design.path("sessionId").asText(""))
        || !"result".equals(design.path("terminal").asText(""))) {
      return null;
    }
    JsonNode exitCodeNode = design.path("exitCode");
    if (exitCodeNode.isMissingNode()
        || exitCodeNode.isNull()
        || !exitCodeNode.isIntegralNumber()
        || exitCodeNode.asInt() != candidate.exitCode()) {
      return null;
    }
    JsonNode nativeEvidence = report.path("nativeEvidence");
    if (!nativeEvidence.isObject()) return null;
    if (!nativeEvidence.path("checked").isBoolean()
        || !nativeEvidence.path("checked").asBoolean(false)
        || !nativeEvidence.path("confirmed").isBoolean()
        || !nativeEvidence.path("confirmed").asBoolean(false)
        || !nativeEvidence.path("publicProjectFile").isBoolean()
        || !nativeEvidence.path("publicProjectFile").asBoolean(false)) {
      return null;
    }
    String tool = nativeEvidence.path("tool").asText("").trim().toLowerCase();
    if (!READ_ONLY_TOOLS.contains(tool)) {
      return null;
    }
    if (nativeEvidence.path("targetRelPath").asText("").isBlank()) {
      return null;
    }
    return tool;
  }

  private static boolean isNativeClaudeTerminalEvent(JsonNode ev, String projectId, String runId) {
    if (ev == null || !ev.isObject()) return false;
    if (!"external".equals(ev.path("namespace").asText(""))) return false;
    if (!projectId.equals(ev.path("projectId").asText(""))
        || !runId.equals(ev.path("runId").asText(""))) {
      return false;
    }
    if (!"terminal".equals(ev.path("type").asText(""))
        || !"claude".equals(ev.path("agent").asText(""))
        || !"cli:claude".equals(ev.path("source").asText(""))
        || !"live".equals(ev.path("provenance").asText(""))) {
      return false;
    }
    if (!ev.path("nativeSession").isBoolean() || !ev.path("nativeSession").asBoolean(false)) {
      return false;
    }
    String sessionId = ev.path("sessionId").asText("");
    return UUID_RE.matcher(sessionId).matches() && !ev.path("attemptId").asText("").isBlank();
  }

  private static ParsedReset parseQuota5hReset(String body) {
    if (body == null || body.isEmpty()) return null;
    String normalized = body.replaceFirst("[\\r\\n]+$", "");
    Matcher m = QUOTA_5H_BODY.matcher(normalized);
    if (!m.matches()) return null;
    try {
      LocalDate date = LocalDate.parse(m.group(2));
      LocalTime time = LocalTime.parse(m.group(3));
      String offsetText = m.group(4);
      String normOffset = offsetText.length() == 5
          ? offsetText.substring(0, 3) + ":" + offsetText.substring(3)
          : offsetText;
      Instant resetAt = OffsetDateTime.of(date, time, ZoneOffset.of(normOffset)).toInstant();
      return new ParsedReset(resetAt, m.group(1));
    } catch (DateTimeException e) {
      return null;
    }
  }

  private static Instant parseInstant(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return Instant.parse(value.trim());
    } catch (DateTimeException e) {
      return null;
    }
  }

  private static String validDecisionState(List<ExternalHubModels.DecisionView> decisions) {
    if (decisions == null) return "";
    String decided = "";
    for (ExternalHubModels.DecisionView d : decisions) {
      if (!d.valid()) continue;
      if ("approve".equals(d.decision())) {
        decided = "approved";
      } else if ("reject".equals(d.decision())) {
        decided = "rejected";
      }
    }
    return decided;
  }

  private static boolean hasPatchProblem(ExternalHubModels.Gate gate) {
    if (gate == null || gate.problems() == null) return false;
    for (String p : gate.problems()) {
      if (p != null && (p.startsWith("补丁") || p.contains("补丁产物") || p.contains("缺少补丁"))) {
        return true;
      }
    }
    return false;
  }

  private static String problemSuffix(ExternalHubModels.Gate gate) {
    if (gate == null || gate.problems() == null || gate.problems().isEmpty()) return "";
    return "（" + String.join("；", gate.problems()) + "）";
  }

  private static JsonNode previousArtifact(JsonNode manifest, String kind) {
    JsonNode previous = null;
    JsonNode latest = null;
    for (JsonNode artifact : manifest.path("artifacts")) {
      if (kind.equals(artifact.path("kind").asText())) {
        previous = latest;
        latest = artifact;
      }
    }
    return previous;
  }

  private static boolean isAtOrAfter(String a, String b) {
    Instant ia = parseInstant(a);
    Instant ib = parseInstant(b);
    return ia != null && ib != null && !ia.isBefore(ib);
  }

  private static String shortSha(String sha) {
    return sha.length() <= 12 ? sha : sha.substring(0, 12);
  }

  private static boolean isSplitPartChangesRequested(String reason) {
    return reason != null
        && reason.contains("片为 ")
        && (reason.contains("片为 CHANGES_REQUESTED 或含 BLOCK，已立即停止")
            || reason.contains("或含 BLOCK，已立即停止；后续片不会把它覆盖成 PASS"));
  }

  private boolean isMarkedSplitChangesBlocked(Context context) {
    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      return false;
    }
    if (!context.projectId.equals(manifest.path("projectId").asText(""))
        || !context.runId.equals(manifest.path("runId").asText(""))) {
      return false;
    }
    JsonNode latestPatch = latestArtifact(manifest, "patch");
    String latestPatchSha = latestPatch == null ? "" : latestPatch.path("sha256").asText("");
    return isMarkedSplitChangesRequested(manifest.path("stages").path("review"), latestPatchSha)
        || hasMarkedSplitChangesEvent(context, latestPatchSha);
  }

  private static boolean isMarkedSplitChangesRequested(JsonNode review, String patchSha) {
    return review != null
        && "failed".equals(review.path("status").asText(""))
        && "CHANGES_REQUESTED".equals(review.path("reasonCode").asText(""))
        && patchSha != null
        && !patchSha.isBlank()
        && patchSha.equals(review.path("patchSha256").asText(""));
  }

  private boolean hasMarkedSplitChangesEvent(Context context, String patchSha) {
    if (patchSha == null || patchSha.isBlank()) return false;
    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return false;
    String prefix = "review-part|" + patchSha + "|";
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!"external".equals(ev.path("namespace").asText(""))
            || !context.projectId.equals(ev.path("projectId").asText(""))
            || !context.runId.equals(ev.path("runId").asText(""))) {
          continue;
        }
        String agent = ev.path("agent").asText("");
        if ("live".equals(ev.path("provenance").asText(""))
            && "terminal".equals(ev.path("type").asText(""))
            && "review".equals(ev.path("stage").asText(""))
            && ("agy".equals(agent) || "claude".equals(agent))
            && "CHANGES_REQUESTED".equals(ev.path("reasonCode").asText(""))
            && UUID_RE.matcher(ev.path("sessionId").asText("")).matches()
            && !ev.path("model").asText("").isBlank()
            && ev.path("source").asText("").startsWith(prefix)) {
          return true;
        }
      }
    } catch (IOException ignored) {
      return false;
    }
    return false;
  }

  private static ObjectNode ensureObject(ObjectNode parent, String field) {
    JsonNode existing = parent.get(field);
    if (existing instanceof ObjectNode object) return object;
    return parent.putObject(field);
  }

  private static String patchDigest(JsonNode manifest) {
    JsonNode patch = latestArtifact(manifest, "patch");
    return patch == null ? "" : patch.path("sha256").asText("");
  }

  /** 只接受当前发起的原生失败终态。导入事件、模型正文、超时和预算暂停均不能触发付费切换。 */
  private boolean hasQuotaTerminal(
      Context context, String stageName, JsonNode stage, String patch) {
    String attempt = stage.path("attemptId").asText("");
    String session = stage.path("sessionId").asText("");
    String client = stage.path("client").asText("");
    String terminal = "mcode".equals(client) ? "exec.completed" : "result";
    if (attempt.isBlank() || session.isBlank() || !terminal.equals(stage.path("terminal").asText())
        || !stage.path("exitCode").isIntegralNumber()) return false;

    Path dir = manifestFile(context.projectId, context.runId).resolveSibling("events");
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
      for (Path file : files) {
        JsonNode e = readJson(file, 512 * 1024);
        if (!attempt.equals(e.path("attemptId").asText()) || !"terminal".equals(e.path("type").asText())
            || !stage.path("reasonCode").equals(e.path("reasonCode"))) continue;
        String source = e.path("source").asText("");
        String key = e.path("dedupKey").asText("");
        String eventId = sha256Hex(key).substring(0, 32);
        boolean original = source.equals("cli:" + client) && key.equals("live|" + attempt + "|terminal");
        boolean part = "review".equals(stageName) && source.startsWith("review-part|" + patch + "|")
            && key.startsWith("live|" + attempt + "|part-") && key.endsWith("|terminal");
        if ((original || part) && file.getFileName().toString().equals(eventId + ".json")
            && eventId.equals(e.path("eventId").asText()) && "external".equals(e.path("namespace").asText())
            && context.projectId.equals(e.path("projectId").asText()) && context.runId.equals(e.path("runId").asText())
            && "live".equals(e.path("provenance").asText()) && stageName.equals(e.path("stage").asText())
            && client.equals(e.path("agent").asText()) && stage.path("model").equals(e.path("model"))
            && terminal.equals(e.path("nativeId").asText()) && e.path("nativeSession").asBoolean()
            && session.equals(e.path("sessionId").asText())) return true;
      }
    } catch (IOException ignored) {
      // 缺少可读的原始事件时沿用原暂停路径。
    }
    return false;
  }

  private static boolean reviewDispatchMatches(JsonNode state, JsonNode launch, String patch) {
    JsonNode dispatch = state.path("dispatchedReviews").path(patch);
    int round = launch.path("reviewRound").asInt(0);
    return !patch.isBlank() && round > 0 && round == state.path("autoRevisionCount").asInt(0) + 1
        && dispatch.path("round").asInt(0) == round && dispatch.path("attemptId").equals(launch.path("attemptId"));
  }

  private boolean handleQuotaFailover(Context context, JsonNode manifest, JsonNode launch, JsonNode stage)
      throws IOException {
    if (!routeMatrix.quotaFailover() || !launch.path("quotaPolicy").asBoolean()
        || !"failed".equals(stage.path("status").asText()) || !"failed".equals(manifest.path("state").asText())
        || !context.projectId.equals(manifest.path("projectId").asText())
        || !context.runId.equals(manifest.path("runId").asText())) return false;
    String reason = stage.path("reasonCode").asText("");
    if (!QUOTA_5H.equals(reason) && !QUOTA_EXHAUSTED.equals(reason)) return false;
    String name = launch.path("stage").asText("");
    String patch = patchDigest(manifest);
    int round = launch.path("revisionRound").asInt(0);
    if (!name.equals(launch.path("action").asText()) || !name.equals(manifest.path("currentStage").asText())
        || !patch.equals(launch.path("patchSha").asText("!"))
        || ("review".equals(name) && !reviewDispatchMatches(context.state, launch, patch))
        || ("develop".equals(name) && round != context.state.path("activeRevisionRound").asInt(0))
        || !hasQuotaTerminal(context, name, stage, patch)) return false;

    String attempt = launch.path("attemptId").asText();
    String client = launch.path("client").asText();
    String model = launch.path("model").asText();
    var backup = routeMatrix.backup(name, round >= 2);
    if (backup == null) return false;
    JsonNode previous = context.state.path("quotaFailovers").path(name);
    if (launch.path("quotaFailover").asBoolean()) {
      if (!attempt.equals(previous.path("backupAttemptId").asText())
          || !backup.client().equals(client) || !backup.model().equals(model)
          || !model.equals(stage.path("model").asText())) return false;
      context.state.putObject("launch");
      pause(context, name, "两条路线额度均已耗尽，待 Codex 接管（未自动调用）。阶段 " + name
          + "，原尝试 " + shortSha(previous.path("fromAttemptId").asText()) + "，备用尝试 " + shortSha(attempt)
          + (round >= 2 ? "，修订第 " + round + " 轮" : "")
          + ("review".equals(name) ? "，复核第 " + launch.path("reviewRound").asInt() + " 轮" : "")
          + (patch.isBlank() ? "" : "，补丁 " + shortSha(patch)), PENDING_CODEX);
      return true;
    }
    var primary = routeMatrix.target(name, round >= 2);
    if (!previous.isMissingNode() || !primary.matches(client, model)
        || !primary.accepts(stage.path("model").asText())) return false;

    // 预算和配置复核完成后才记录切换，跟备用 launch 一次保存，期间崩溃仍可依据原终态核对。
    start(context, new Action(name, name, backup.client(), backup.model(),
        UUID.randomUUID().toString(), false, round, true), manifest, true);
    return true;
  }

  private void recordQuotaFailover(ObjectNode state, JsonNode original, Action action, String reason) {
    ObjectNode record = ensureObject(state, "quotaFailovers").putObject(action.stage);
    record.put("fromAttemptId", original.path("attemptId").asText());
    record.put("reasonCode", reason);
    record.put("fromClient", original.path("client").asText());
    record.put("fromModel", original.path("model").asText());
    record.put("backupAttemptId", action.attemptId);
    record.put("backupClient", action.client);
    record.put("backupModel", action.model);
    record.put("revisionRound", action.revisionRound());
    if ("review".equals(action.stage)) record.put("reviewRound", original.path("reviewRound").asInt());
    record.put("patchSha", original.path("patchSha").asText());
    record.put("switchedAt", Instant.now().toString());
  }

  private void reconcileLaunch(Context context) throws IOException {
    ObjectNode launch = (ObjectNode) context.state.path("launch");
    String action = launch.path("action").asText();
    String stageName = launch.path("stage").asText("design");
    if (context.process != null && context.process.isAlive()) {
      return; // 本实例持有的子进程仍在运行，优先等待。
    }
    boolean confirmedExited = launch.path("exited").asBoolean(false)
        || (context.process != null && !context.process.isAlive());
    if (!confirmedExited) {
      long pid = launch.path("pid").asLong(0);
      String expected = launch.path("processStartedAt").asText("");
      if (pid <= 0 || expected.isBlank()) {
        pause(context, stageName, "发起记录缺少可核实的进程身份，未重发", "LAUNCH_UNKNOWN");
        return;
      }
      Optional<ProcessHandle> found = ProcessHandle.of(pid);
      if (found.isPresent() && found.get().isAlive()) {
        String actual = found.get().info().startInstant().map(Instant::toString).orElse("");
        if (!expected.equals(actual)) {
          pause(context, stageName, "进程身份与发起记录不一致，未重发", "PROCESS_IDENTITY");
        }
        return; // 原调用仍在运行，只等待。
      }
    }
    context.process = null;

    JsonNode manifest;
    try {
      manifest = readJson(manifestFile(context.projectId, context.runId), 2 * 1024 * 1024);
    } catch (IOException e) {
      pause(context, stageName, "调用已结束但清单无法核实，未重发", "RECEIPT_UNKNOWN");
      return;
    }

    if ("prepare".equals(action)) {
      if (Files.isRegularFile(worktreeFile(context), LinkOption.NOFOLLOW_LINKS)) {
        context.state.putObject("launch");
        context.state.put("status", "queued");
        context.state.put("waitingOn", "hub");
        if (isFreshStage(manifest.path("stages").path("develop"))) {
          context.state.put("confirmRetry", false);
          context.state.remove("retryStage");
        }
        saveState(context);
        event(context.projectId, context.runId, stageName, "meta", "隔离开发副本已核实",
            "后续开发只允许在该副本工作；不会提交。", "");
        return;
      }
      context.state.putObject("launch");
      pause(context, stageName, "隔离开发副本未能创建或核实，未重发", "WORKTREE_FAILED");
      return;
    }
    if ("collect".equals(action)) {
      JsonNode latestPatch = latestArtifact(manifest, "patch");
      String prevPatchCreatedAt = launch.path("previousPatchCreatedAt").asText("");
      String launchStartedAt = launch.path("startedAt").asText("");
      boolean newPatchRecorded = latestPatch != null
          && !latestPatch.path("createdAt").asText("").isEmpty()
          && !latestPatch.path("createdAt").asText("").equals(prevPatchCreatedAt);
      if (newPatchRecorded) {
        String newPatchSha = latestPatch.path("sha256").asText("");
        String revBaseSha = context.state.path("revisionBasePatchSha").asText("");
        boolean repeatedPatch = !newPatchSha.isBlank()
            && (newPatchSha.equals(revBaseSha) || arrayContains(context.state.path("knownPatchShas"), newPatchSha));
        context.state.putObject("launch");
        clearRevisionLoopState(context.state);
        if (repeatedPatch) {
          pause(context, stageName,
              "自动修订采集的补丁摘要（" + shortSha(newPatchSha) + "）与本根单历史补丁完全一致，无新差异，已停止自动重派",
              NO_NEW_DIFF);
          return;
        }
        recordKnownPatchSha(context.state, newPatchSha);
        context.state.put("lastPatchSha256", newPatchSha);
        context.state.put("status", "queued");
        context.state.put("waitingOn", "hub");
        context.state.put("confirmRetry", false);
        context.state.remove("retryStage");
        saveState(context);
        event(context.projectId, context.runId, stageName, "meta", "完整补丁已登记",
            "已检查 Git 补丁与疑似凭据（摘要 " + shortSha(newPatchSha) + "）；下一步由新会话只读复核整份实际差异。", "");
        return;
      }
      context.state.putObject("launch");
      boolean noNewDiff = hasRecentEventWithReasonCode(context, NO_NEW_DIFF, launchStartedAt);
      clearRevisionLoopState(context.state);
      if (noNewDiff) {
        pause(context, stageName,
            "自动修订后无新差异或补丁摘要与本根单历史版本完全一致（NO_NEW_DIFF），已停止自动修订，禁止无限重派",
            NO_NEW_DIFF);
        return;
      }
      pause(context, stageName, "完整补丁未能采集或未通过检查，保留隔离副本现场并暂停", "COLLECT_FAILED");
      return;
    }

    String expectedAttemptId = launch.path("attemptId").asText("");
    if (expectedAttemptId.isBlank()) {
      pause(context, stageName, "发起记录缺少本次 attempt 绑定，拒绝推断阶段结果", "LAUNCH_UNKNOWN");
      return;
    }
    if (!manifest.path("activeAttemptId").asText("").isEmpty()) {
      context.state.putObject("launch");
      pause(context, stageName, "调用已退出但清单仍保留进行中尝试，未核实终态，不自动重试或切换", "ATTEMPT_INTERRUPTED");
      return;
    }

    if ("develop".equals(stageName)
        && hasRecentEventWithReasonCode(context, HANDOFF_MISMATCH, launch.path("startedAt").asText(""))) {
      context.state.putObject("launch");
      clearRevisionLoopState(context.state);
      pause(context, stageName,
          "修订退回交接核验未通过（HANDOFF_MISMATCH：轮次、基线、补丁摘要或交接摘要不匹配），已停止推进，请人工核对",
          HANDOFF_MISMATCH);
      return;
    }

    JsonNode stage = manifest.path("stages").path(stageName);
    String actualAttemptId = stage.path("attemptId").asText("");
    String launchClient = launch.path("client").asText("");
    String stageClient = stage.path("client").asText("");
    if (!expectedAttemptId.equals(actualAttemptId) || !launchClient.equals(stageClient)) {
      context.state.putObject("launch");
      pause(context, stageName, "本次发起未在清单中形成对应 attempt 记录，拒绝沿用旧状态或旧 QUOTA_5H", "ATTEMPT_MISMATCH");
      return;
    }

    String stageStatus = stage.path("status").asText("");
    String priorDesignSessionId = context.state.path("designReadDeniedSessionId").asText("");
    if ("done".equals(stageStatus)
        && "design".equals(stageName)
        && !priorDesignSessionId.isBlank()
        && priorDesignSessionId.equals(stage.path("sessionId").asText(""))) {
      context.state.putObject("launch");
      pause(context, stageName,
          "设计阶段自动纯文本续跑复用了首次失败会话（非全新会话），未采信结果；保留各次尝试并暂停等待人工核查",
          "STAGE_NOT_CONFIRMED");
      return;
    }
    if (launch.path("quotaFailover").asBoolean()) {
      JsonNode record = context.state.path("quotaFailovers").path(stageName);
      if (!expectedAttemptId.equals(record.path("backupAttemptId").asText())
          || !launchClient.equals(record.path("backupClient").asText())
          || !launch.path("model").equals(record.path("backupModel"))
          || launch.path("revisionRound").asInt(0) != record.path("revisionRound").asInt(-1)
          || !patchDigest(manifest).equals(record.path("patchSha").asText("!"))
          || ("review".equals(stageName) && (!launch.path("reviewRound").equals(record.path("reviewRound"))
              || !reviewDispatchMatches(context.state, launch, patchDigest(manifest))))) {
        context.state.putObject("launch");
        pause(context, stageName, "额度接续的尝试、模型、修订轮次或补丁不一致，请人工核对", HANDOFF_MISMATCH);
        return;
      }
    }
    if ("done".equals(stageStatus)) {
      String realModel = stage.path("model").asText("");
      String expectedLaunchModel = launch.path("model").asText("");
      // 重启后仍按发起记录核对真实模型，不用当前配置改写已完成阶段的归属。
      if (ExternalRecoveryEvaluator.isMixedStageRoute(context.state.path("route").asText(""))
          && !ExternalAutonomyRouteMatrix.matchesReceipt(launchClient, expectedLaunchModel, realModel)
          && !(launch.path("quotaFailover").asBoolean()
              && "review".equals(stageName) && "claude".equals(launchClient)
              && "MiniMax-M4".equals(expectedLaunchModel) && expectedLaunchModel.equals(realModel))) {
        context.state.putObject("launch");
        clearRevisionLoopState(context.state);
        pause(context, stageName, "回执模型与本轮发起记录不一致，已停止推进，请人工核对", HANDOFF_MISMATCH);
        return;
      }
      int revRound = launch.path("revisionRound").asInt(0);
      context.state.putObject("launch");
      context.state.put("status", "queued");
      context.state.put("waitingOn", "hub");
      context.state.put("reasonCode", "");
      context.state.put("confirmRetry", false);
      context.state.remove("retryStage");
      if ("develop".equals(stageName)
          && (revRound >= 2 || "develop".equals(context.state.path("revisionPhase").asText("")))) {
        context.state.put("revisionPhase", "collect");
      }
      saveState(context);
      event(context.projectId, context.runId, stageName, "meta", "阶段真实完成：" + stageName,
          "已核实本次 attempt 与 CLI 清单终态"
              + (realModel.isEmpty() ? "" : "（模型=" + realModel + "）")
              + (revRound >= 2 ? "（第 " + revRound + " 轮受控修订）" : "")
              + "；保留实际用量，继续下一项。", "");
      return;
    }

    // 已发起的失败先保留，不因重启后的新配置进入旧渠道的自动重试逻辑。
    if (mixedRouteChanged(context.state)) {
      context.state.putObject("launch");
      pause(context, stageName, "原调用未通过且阶段配置已变更，请核对后显式接续。", "CONFIGURATION");
      return;
    }
    boolean quota = "failed".equals(stageStatus) && QUOTA_5H.equals(stage.path("reasonCode").asText());
    String launchModel = launch.path("model").asText("");
    String stageRoute = context.state.path("routes").path(stageName).asText("");
    boolean canFallback = !neonOnly
        && !routeMatrix.enabled()
        && ("develop".equals(action) || "review".equals(action))
        && "claude".equals(launchClient)
        && context.state.path("fallbacks").path(stageName).asInt(0) == 0
        && !ROUTE_FALLBACK.equals(stageRoute)
        && !ROUTE_FALLBACK_NEON.equals(stageRoute);
    if (quota && canFallback) {
      int fallbackRevRound = launch.path("revisionRound").asInt(0);
      context.state.putObject("launch");
      ensureObject(context.state, "fallbacks").put(stageName, 1);
      ensureObject(context.state, "routes").put(stageName, ROUTE_FALLBACK);
      if ("review".equals(action)) {
        Instant resetAt = findAttemptQuotaResetAt(context, stageName, expectedAttemptId, Instant.now());
        if (resetAt != null) {
          context.state.put("reviewQuotaResetAt", resetAt.toString());
        } else {
          context.state.remove("reviewQuotaResetAt");
        }
        context.state.put("reviewFallbackSource", "review_quota_5h");
      }
      context.state.put("route", routeSummary(context.state));
      context.state.put("confirmRetry", false);
      context.state.remove("retryStage");
      context.state.put("reasonCode", QUOTA_5H);
      saveState(context);
      String fallbackModel = "develop".equals(action) ? DEVELOP_FALLBACK_MODEL : REVIEW_FALLBACK_MODEL;
      event(context.projectId, context.runId, stageName, "meta", "五小时限额：单次切换 Antigravity",
          "已核实本次 Claude 唯一可信 5h 限额失败终态；保留原失败用量和全部编辑，仅此阶段切换一次到 agy / " + fallbackModel + "。",
          QUOTA_5H);
      start(context, new Action(action, stageName, "agy", fallbackModel, UUID.randomUUID().toString(), false, fallbackRevRound), manifest, true);
      return;
    }

    JsonNode latestPatch = latestArtifact(manifest, "patch");
    String latestPatchSha = latestPatch == null ? "" : latestPatch.path("sha256").asText("");
    boolean canOpusReviewFallback = !neonOnly
        && !routeMatrix.enabled()
        && "review".equals(action)
        && "review".equals(stageName)
        && "agy".equals(launchClient)
        && REVIEW_FALLBACK_MODEL.equals(launchModel)
        && REVIEW_FALLBACK_MODEL.equals(stage.path("model").asText(""))
        && context.state.path("fallbacks").path("reviewOpus").asInt(0) == 0
        && !ROUTE_FALLBACK_NEON.equals(stageRoute)
        && !latestPatchSha.isBlank()
        && !latestPatchSha.equals(context.state.path("reviewOpusFallbackPatchSha").asText(""))
        && hasTrustedAgyOpusQuota5hEvent(context, expectedAttemptId, stage, latestPatchSha);
    if (quota && canOpusReviewFallback) {
      context.state.putObject("launch");
      ensureObject(context.state, "fallbacks").put("reviewOpus", 1);
      ensureObject(context.state, "routes").put("review", ROUTE_FALLBACK_NEON);
      context.state.put("reviewOpusFallbackPatchSha", latestPatchSha);
      context.state.put("lastPatchSha256", latestPatchSha);
      context.state.put("route", routeSummary(context.state));
      context.state.put("confirmRetry", false);
      context.state.remove("retryStage");
      context.state.put("reasonCode", QUOTA_5H);
      saveState(context);
      event(context.projectId, context.runId, stageName, "meta", "Opus 五小时限额：单次切换 Neon 复核",
          "已核实本次 Antigravity 独立复核（" + REVIEW_FALLBACK_MODEL
              + "）可信 5h 限额失败终态；保留原失败记录、会话与真实用量，不重跑设计或开发，同工单新会话切换一次到 agy / "
              + REVIEW_NEON_FALLBACK_MODEL + "。",
          QUOTA_5H);
      start(context, new Action("review", "review", "agy", REVIEW_NEON_FALLBACK_MODEL, UUID.randomUUID().toString()),
          manifest, true);
      return;
    }

    if (handleQuotaFailover(context, manifest, launch, stage)) {
      return;
    }

    String activeDesignModel = effectiveDesignModel();
    boolean isDesignAgy = "design".equals(action)
        && "design".equals(stageName)
        && "agy".equals(effectiveDesignClient())
        && "agy".equals(launchClient)
        && activeDesignModel.equals(launchModel);
    int priorDesignReadDeniedRetries = context.state.path("designReadDeniedRetries").asInt(0);
    ReadDeniedEvidence readDeniedEvidence = isDesignAgy && priorDesignReadDeniedRetries == 0
        ? findTrustedDesignReadDeniedEvidence(context, expectedAttemptId, launchModel, stage)
        : null;
    if (readDeniedEvidence != null) {
      String deniedToolsText = String.join(", ", readDeniedEvidence.deniedTools());
      context.state.putObject("launch");
      context.state.put("designReadDeniedRetries", 1);
      context.state.put("designReadDeniedAttemptId", expectedAttemptId);
      context.state.put("designReadDeniedSessionId", readDeniedEvidence.sessionId());
      context.state.put("designReadDeniedTools", deniedToolsText);
      context.state.put("confirmRetry", false);
      context.state.remove("retryStage");
      context.state.put("reasonCode", DESIGN_READ_DENIED);
      saveState(context);
      event(context.projectId, context.runId, stageName, "meta", "交接：设计只读拒权自动纯文本续跑（1/1）",
          "Agent=Antigravity · 调用方式=CLI 全新纯文本只读续跑（1/1） · 模型=" + activeDesignModel
              + " · 任务=仅基于公开需求直接输出完整设计（禁止工具）"
              + " · 说明=已核实首次设计（attempt " + shortSha(expectedAttemptId)
              + "，会话 " + shortSha(readDeniedEvidence.sessionId())
              + "，模型 " + readDeniedEvidence.model()
              + "）在确认失败终态（" + readDeniedEvidence.terminalStatus()
              + "）仅因只读工具权限被拒（" + deniedToolsText
              + "），零已执行工具、零副作用；已保留原失败尝试、原因与真实用量，自动发起唯一一次全新纯文本设计会话。",
          DESIGN_READ_DENIED);
      start(context, new Action("design", "design", "agy", activeDesignModel, UUID.randomUUID().toString(), true),
          manifest, true);
      return;
    }

    context.state.putObject("launch");
    if ("review".equals(stageName)
        && ("agy".equals(launchClient) || "claude".equals(launchClient))
        && "failed".equals(stageStatus)
        && (isMarkedSplitChangesRequested(stage, latestPatchSha)
            || hasMarkedSplitChangesEvent(context, latestPatchSha)
            || isSplitPartChangesRequested(stage.path("reason").asText("")))) {
      if (!latestPatchSha.isBlank()) {
        context.state.put("lastPatchSha256", latestPatchSha);
      }
      tryStartAutoRevision(
          context,
          manifest,
          null,
          latestPatchSha,
          "分片独立复核提前返回 CHANGES_REQUESTED 或含 BLOCK（" + stage.path("reason").asText("") + "）");
      return;
    }
    String stageReasonCode = stage.path("reasonCode").asText("");
    if (CHUNK_MISSING.equals(stageReasonCode)
        || DIGEST_MISMATCH.equals(stageReasonCode)
        || HANDOFF_MISMATCH.equals(stageReasonCode)) {
      clearRevisionLoopState(context.state);
      String detailReason = stage.path("reason").asText("");
      pause(
          context,
          stageName,
          (CHUNK_MISSING.equals(stageReasonCode)
              ? "分片复核存在缺片或未完整覆盖（CHUNK_MISSING）"
              : DIGEST_MISMATCH.equals(stageReasonCode)
                  ? "复核回执补丁摘要与实际差异不符（DIGEST_MISMATCH）"
                  : "交接上下文或会话归属错配（HANDOFF_MISMATCH）")
              + (detailReason.isBlank() ? "" : "：" + detailReason)
              + "；已立即停止推进，请人工核对",
          stageReasonCode);
      return;
    }
    if (BUDGET_PAUSED.equals(stageReasonCode)) {
      ExternalHubModels.BudgetSnapshot snap =
          hubService.budgetSnapshot(context.projectId, context.runId, allowedProject);
      if (snap != null && snap.configured() && !ExternalBudgetEvaluator.isStageAllowed(snap, stageName)) {
        pauseForBudget(context, stageName, action, manifest, snap);
        return;
      }
      pause(
          context,
          stageName,
          stage.path("reason").asText("").isBlank()
              ? "本单预算余额不足，已暂停下一次调用（保留已完成阶段与已回传分片）"
              : stage.path("reason").asText(""),
          BUDGET_PAUSED);
      return;
    }
    boolean designReadDenied = "design".equals(stageName)
        && DESIGN_READ_DENIED.equals(stageReasonCode);
    boolean quotaExhausted = quota || ("failed".equals(stageStatus) && QUOTA_EXHAUSTED.equals(stageReasonCode));
    boolean authError = "failed".equals(stageStatus) && AUTH_ERROR.equals(stageReasonCode);
    boolean notSentConfirmed = "failed".equals(stageStatus) && NOT_SENT_CONFIRMED.equals(stageReasonCode);
    boolean explicitRejected = "failed".equals(stageStatus) && REJECTED.equals(stageReasonCode);
    String stageQuotaReset = ExternalRecoveryEvaluator.extractQuotaResetText(stage.path("quotaResetAt").asText(""));
    String pauseMessage;
    String pauseCode;
    if (quotaExhausted && neonOnly) {
      pauseCode = quota ? QUOTA_5H : QUOTA_EXHAUSTED;
      pauseMessage = stageQuotaReset.isEmpty()
          ? "全 Neon 路线遇额度受限已暂停，不会自动更换模型；请等待额度恢复后再由本人确认继续本阶段"
          : "全 Neon 路线遇额度受限已暂停，不会自动更换模型；已知恢复时间：" + stageQuotaReset + "，请在恢复后再由本人确认继续";
    } else if (quotaExhausted && routeMatrix.enabled()) {
      pauseCode = quota ? QUOTA_5H : QUOTA_EXHAUSTED;
      pauseMessage = stageQuotaReset.isEmpty()
          ? "混合执行路线遇额度受限已暂停，不会自动更换模型或连发；请等待额度恢复后再由本人显式确认恢复本阶段"
          : "混合执行路线遇额度受限已暂停，不会自动更换模型或连发；已知恢复时间：" + stageQuotaReset + "，请在恢复后再由本人显式确认恢复";
    } else if (quotaExhausted) {
      pauseCode = quota ? QUOTA_5H : QUOTA_EXHAUSTED;
      pauseMessage = stageQuotaReset.isEmpty()
          ? "额度受限且不满足单次切换条件，保留失败用量与编辑，等待人工"
          : "额度受限且不满足单次切换条件（已知恢复时间：" + stageQuotaReset + "），保留失败用量与编辑，等待人工";
    } else if (authError) {
      pauseCode = AUTH_ERROR;
      pauseMessage = "客户端登录或鉴权异常，已暂停；请先在本机对应客户端重新登录并验证鉴权后，再手动确认重试本阶段";
    } else if (notSentConfirmed) {
      pauseCode = NOT_SENT_CONFIRMED;
      pauseMessage = "已确认请求在启动外部客户端前被阻断（未发起模型调用）；排查后可手动确认重试本阶段";
    } else if (explicitRejected) {
      pauseCode = REJECTED;
      pauseMessage = "请求被策略或权限明确拒绝，已暂停；保留原尝试与用量，请核查后再决定下一步";
    } else if (designReadDenied && priorDesignReadDeniedRetries > 0) {
      pauseCode = "STAGE_NOT_CONFIRMED";
      pauseMessage = "设计阶段自动纯文本续跑（1/1）仍因只读工具权限被拒未成功，已达自动续跑上限；保留各次尝试与真实用量，暂停等待人工核查";
    } else if (designReadDenied) {
      pauseCode = "STAGE_NOT_CONFIRMED";
      pauseMessage = "设计阶段未通过只读拒权自动续跑核验（证据不足、存在已执行工具/副作用或模型/终态不匹配）；保留原尝试与真实用量，暂停等待人工核查";
    } else if (isDesignAgy && priorDesignReadDeniedRetries > 0) {
      pauseCode = "STAGE_NOT_CONFIRMED";
      pauseMessage = "设计阶段在首次只读拒权后已执行一次自动纯文本续跑，但续跑仍未成功；保留全部尝试与真实用量，暂停等待人工核查";
    } else {
      pauseCode = "STAGE_NOT_CONFIRMED";
      pauseMessage = "阶段未成功、缺真实终态或回执未通过；不自动重试、不切换渠道";
    }
    if (isDesignAgy
        && !quotaExhausted
        && !authError
        && !notSentConfirmed
        && !designReadDenied
        && priorDesignReadDeniedRetries == 0
        && !hasDesignReadDeniedRecheck(context.state)
        && findDesignRecheckCandidate(context, manifest, expectedAttemptId) != null) {
      context.state.put("designReadDeniedRecheckPending", true);
      context.state.put("designReadDeniedRecheckTargetAttemptId", expectedAttemptId);
    }
    pause(context, stageName, pauseMessage, pauseCode);
  }

  // 工作台的决定只解锁一个已登记的工具调用。执行仍由下一次调度按原门禁完成。
  synchronized List<ExternalToolApprovals.View> decideTool(
      String pid, String rid, ExternalToolApprovals.Decision body) throws IOException {
    if (!enabled || !ID.matcher(pid).matches() || !UUID_RE.matcher(rid).matches()
        || !allowedProject.equals(pid) || !hubService.isAllowedProject(pid) || isReadOnlyProject(pid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前项目不能决定工具调用");
    }
    String key = pid + "/" + rid;
    Context current = contexts.get(key);
    Context context = current != null ? current : lockContext(pid, rid);
    if (context == null) throw ExternalToolApprovals.conflict();
    try {
      ObjectNode state = context.state;
      if (state == null || toolRunArchived(pid, rid)) throw ExternalToolApprovals.conflict();
      ObjectNode call = ExternalToolApprovals.match(state, body);
      boolean reapply = "reapply".equals(body.decision());
      if (reapply && call.has("replacedBy")) return ExternalToolApprovals.history(state);
      if (!reapply && call.has("decision")) {
        if (!body.decision().equals(call.path("decision").asText())) throw ExternalToolApprovals.conflict();
        return ExternalToolApprovals.history(state);
      }
      if (!reapply && (!"paused".equals(state.path("status").asText())
          || !ExternalToolApprovals.PENDING.equals(state.path("reasonCode").asText())
          || !body.callId().equals(state.path("pendingTool").asText("")))) throw ExternalToolApprovals.conflict();
      JsonNode manifest = hubService.readManifestReadOnly(pid, rid);
      String tool = call.path("tool").asText();
      if (manifest == null || !pid.equals(manifest.path("projectId").asText(""))
          || !rid.equals(manifest.path("runId").asText(""))
          || !manifest.path("activeAttemptId").asText("").isBlank()
          || Set.of("approved", "rejected").contains(manifest.path("state").asText(""))) {
        throw ExternalToolApprovals.conflict();
      }
      boolean valid = "ask".equals(toolPermission(tool)) && !mixedRouteChanged(state);
      if (reapply) {
        if (!valid || !ExternalToolApprovals.canReapply(state, call)
            || !state.path("launch").path("action").asText("").isEmpty()) throw ExternalToolApprovals.conflict();
        ExternalToolApprovals.Target target;
        try {
          target = toolTarget(context, tool, manifest);
        } catch (IOException | java.nio.file.InvalidPathException error) {
          throw ExternalToolApprovals.conflict();
        }
        // 仅能对同一前置尝试重新申请。仍暂停，绝不在 HTTP 请求中直接执行。
        if (!target.batchId().equals(body.batchId())) throw ExternalToolApprovals.conflict();
        ObjectNode next = ExternalToolApprovals.request(state, target);
        String nextId = next.path("callId").asText();
        call.put("replacedBy", nextId);
        state.put("pendingTool", nextId);
        pause(context, "develop", "已重新申请，请重新核对目标并单独决定", ExternalToolApprovals.PENDING);
        return ExternalToolApprovals.history(state);
      }
      boolean allow = "allow".equals(body.decision());
      if (valid && allow) {
        try {
          ExternalToolApprovals.Target target = toolTarget(context, tool, manifest);
          valid = target.batchId().equals(body.batchId()) && target.parameterHash().equals(body.parameterHash());
        } catch (IOException | java.nio.file.InvalidPathException error) {
          valid = false;
        }
      }
      if (!valid || !"requires_action".equals(ExternalToolApprovals.status(call))) {
        pause(context, "develop", "工具申请已逾期或目标、策略无法核实，原授权已关闭", "TOOL_TARGET_CHANGED");
        throw ExternalToolApprovals.conflict();
      }
      call.put("decision", body.decision()).put("decidedAt", Instant.now().toString())
          .put("status", allow ? "approved" : "denied");
      if (allow) {
        state.put("status", "queued").put("waitingOn", "hub").put("reasonCode", "");
        state.remove("pauseReason");
      } else {
        ExternalToolApprovals.retire(state);
        state.put("reasonCode", ExternalToolApprovals.DENIED).put("pauseReason", "本人已拒绝本次工具调用，显式恢复须重新规划");
      }
      saveState(context);
      event(pid, rid, "develop", "meta", allow ? "本人允许一次工具调用" : "本人拒绝本次工具调用",
          "工具 " + tool + " · 参数摘要 " + shortSha(body.parameterHash()) + "。不含代码或发布授权。", "");
      return ExternalToolApprovals.history(state);
    } catch (IOException failure) {
      // 丢弃尚未落盘的决定，下一轮按持久状态核查。
      if (current != null) release(key, context);
      throw failure;
    } finally {
      if (current == null) release(key, context);
    }
  }

  private boolean toolRunArchived(String pid, String rid) {
    var ledger = hubService.detail(pid, rid, "").usage().ledger();
    return ledger != null && ledger.entries().stream().anyMatch(ExternalHubModels.UsageTraceEntry::archived);
  }

  private String toolPermission(String tool) {
    return switch (tool) {
      case "prepare" -> preparePermission;
      case "collect" -> collectPermission;
      default -> "deny";
    };
  }

  private ExternalToolApprovals.Target toolTarget(Context context, String tool, JsonNode manifest)
      throws IOException {
    JsonNode project = hubService.readProjectRecord(context.projectId).orElseThrow(IOException::new);
    String directory = project.path("root").asText("");
    if (directory.isBlank() || !Path.of(directory).isAbsolute()) throw new IOException("项目目录不可用");
    String commit;
    String workspace = "";
    if ("prepare".equals(tool)) {
      // 只读解析可信项目的 HEAD；实际创建副本前 CLI 会重新核对目标摘要。
      Process git = new ProcessBuilder(gitBin, "-C", directory, "rev-parse", "--verify", "HEAD")
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      try {
        if (!git.waitFor(5, TimeUnit.SECONDS) || git.exitValue() != 0) throw new IOException("基线不可读");
        commit = new String(git.getInputStream().readNBytes(80), StandardCharsets.UTF_8).trim();
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new IOException(error);
      } finally {
        if (git.isAlive()) git.destroyForcibly();
      }
    } else {
      JsonNode wt = readJson(worktreeFile(context), 262144);
      if (!context.projectId.equals(wt.path("projectId").asText()) || !context.runId.equals(wt.path("runId").asText())) {
        throw new IOException("隔离目标不匹配");
      }
      commit = wt.path("baseRevision").asText("");
      workspace = wt.path("cwd").asText("");
    }
    if (!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IOException("基线不可用");
    return ExternalToolApprovals.target(context.projectId, context.runId, manifest, tool, directory, commit, workspace);
  }

  private boolean authorizeTool(Context context, Action action, JsonNode manifest) throws IOException {
    ObjectNode state = context.state;
    String tool = action.action;
    String policy = toolPermission(tool);
    if (!"develop".equals(action.stage) || !"hub".equals(action.client) || isReadOnlyProject(context.projectId)
        || !Set.of("allow", "ask").contains(policy)) {
      pause(context, action.stage, "策略不允许该工具操作", ExternalToolApprovals.DENIED);
      return false;
    }
    if (toolRunArchived(context.projectId, context.runId)) return false;
    if ("allow".equals(policy) && !state.has("pendingTool")) return true;
    ExternalToolApprovals.Target target;
    try {
      target = toolTarget(context, tool, manifest);
    } catch (IOException | java.nio.file.InvalidPathException error) {
      pause(context, action.stage, "无法确认工具目标，未执行", "TOOL_TARGET_UNKNOWN");
      return false;
    }
    ObjectNode call;
    try {
      call = ExternalToolApprovals.request(state, target);
    } catch (ResponseStatusException changed) {
      pause(context, action.stage, "批次或工具已变化，不复用旧申请", "TOOL_TARGET_CHANGED");
      return false;
    }
    String id = call.path("callId").asText();
    if (!"ask".equals(policy) || !id.equals(state.path("pendingTool").asText(id))
        || !target.parameterHash().equals(call.path("parameterHash").asText())) {
      pause(context, action.stage, "工具参数或策略已变化，原授权无效", "TOOL_TARGET_CHANGED");
      return false;
    }
    String status = ExternalToolApprovals.status(call);
    if ("requires_action".equals(status)) {
      state.put("pendingTool", id);
      pause(context, action.stage, "请核对本单隔离工作区工具申请，仅授权这一次调用", ExternalToolApprovals.PENDING);
      return false;
    }
    if (!"approved".equals(status) || !id.equals(state.path("pendingTool").asText())
        || toolRunArchived(context.projectId, context.runId)) {
      pause(context, action.stage, "工具申请已失效、已拒绝或已消费，禁止重放", ExternalToolApprovals.DENIED);
      return false;
    }
    // 与 launch 标记同一次原子落盘，先消费后启动；崩溃不自动补发。
    call.put("status", "consumed").put("consumedAt", Instant.now().toString());
    state.remove("pendingTool");
    state.put("toolTargetHash", target.parameterHash());
    return true;
  }

  private void start(Context context, Action action, JsonNode manifest) throws IOException {
    start(context, action, manifest, false);
  }

  private void start(Context context, Action action, JsonNode manifest, boolean forceConfirmRetry) throws IOException {
    boolean hubAction = "prepare".equals(action.action) || "collect".equals(action.action);
    if (routeMatrix.enabled() && pauseIfInvalidConfiguration(context, action.stage)) return;
    if (mixedRouteChanged(context.state)) {
      pause(context, action.stage, "阶段配置已变更，请核对新路线后显式确认接续。未发起新调用。", "CONFIGURATION");
      return;
    }
    var environment = checkEnvironment(context.projectId, context.runId, context.state);
    if (!environment.view().blocked().isEmpty()) {
      pause(context, action.stage, environment.view().blocked(), "ENVIRONMENT_UNAVAILABLE");
      return;
    }
    if (!hubAction && routeMatrix.enabled()) {
      var expected = routeMatrix.target(action.stage, action.revisionRound() >= 2);
      boolean allowed = expected.matches(action.client, action.model);
      if (action.quotaFailover()) {
        var backup = routeMatrix.backup(action.stage, action.revisionRound() >= 2);
        allowed = backup != null && backup.client().equals(action.client) && backup.model().equals(action.model)
            && !context.state.path("quotaFailovers").has(action.stage);
      }
      if (!allowed) {
        pause(context, action.stage, "阶段与客户端或模型不匹配，未发起调用", "CONFIGURATION");
        return;
      }
    }
    String resolvedClientBin = hubAction ? "" : clientBin(action.client);
    if (!hubAction && !checkBudgetBeforeDispatch(context, action, manifest)) {
      return;
    }
    ObjectNode state = context.state;
    if (hubAction && !authorizeTool(context, action, manifest)) return;
    if (!hubAction && state.has("pendingTool")) {
      pause(context, action.stage, "工具申请与当前步骤不符，未执行", "TOOL_TARGET_CHANGED");
      return;
    }
    state.remove("budgetPause");
    boolean passConfirmRetry = !hubAction
        && (forceConfirmRetry
            || (state.path("confirmRetry").asBoolean(false)
                && action.stage.equals(state.path("retryStage").asText(""))));
    boolean keepForPendingDevelopRetry = "prepare".equals(action.action)
        && state.path("confirmRetry").asBoolean(false)
        && "develop".equals(state.path("retryStage").asText(""))
        && !isFreshStage(manifest.path("stages").path("develop"));
    if (!keepForPendingDevelopRetry) {
      state.put("confirmRetry", false);
      state.remove("retryStage");
    }
    clearPendingDesignRecheck(state);
    if (action.quotaFailover()) {
      String reason = manifest.path("stages").path(action.stage).path("reasonCode").asText();
      recordQuotaFailover(state, state.path("launch"), action, reason);
      state.put("reasonCode", reason);
    }
    ObjectNode launch = state.putObject("launch");
    if (hubAction && state.has("toolTargetHash")) launch.set("toolTargetHash", state.remove("toolTargetHash"));
    launch.put("action", action.action);
    launch.put("stage", action.stage);
    launch.put("client", action.client);
    launch.put("model", action.model);
    launch.put("attemptId", action.attemptId);
    launch.put("startedAt", Instant.now().toString());
    launch.put("pid", 0);
    launch.put("processStartedAt", "");
    launch.put("exited", false);
    if (action.revisionRound() >= 2) {
      launch.put("revisionRound", action.revisionRound());
    }
    if (!hubAction && routeMatrix.quotaFailover()) {
      launch.put("quotaPolicy", true);
      launch.put("patchSha", patchDigest(manifest));
    }
    if (action.quotaFailover()) {
      launch.put("quotaFailover", true);
      launch.put(
          "quotaFailoverFrom",
          context.state.path("quotaFailovers").path(action.stage).path("fromAttemptId").asText(""));
    }
    if ("collect".equals(action.action)) {
      JsonNode prevPatch = latestArtifact(manifest, "patch");
      launch.put("previousPatchCreatedAt", prevPatch == null ? "" : prevPatch.path("createdAt").asText(""));
    }
    if ("review".equals(action.action) && "review".equals(action.stage)) {
      JsonNode curPatch = latestArtifact(manifest, "patch");
      String curPatchSha = curPatch == null ? "" : curPatch.path("sha256").asText("");
      if (!curPatchSha.isBlank()) {
        ObjectNode rec = ensureObject(state, "dispatchedReviews").putObject(curPatchSha);
        rec.put("attemptId", action.attemptId);
        rec.put("dispatchedAt", Instant.now().toString());
        int reviewRound = Math.max(1, state.path("autoRevisionCount").asInt(0) + 1);
        rec.put("round", reviewRound);
        if (routeMatrix.quotaFailover()) launch.put("reviewRound", reviewRound);
      }
    }
    state.put("status", "launching");
    state.put("waitingOn", "hub");
    state.put("currentStage", action.stage);
    state.put("route", routeSummary(state));
    String currentReasonCode = state.path("reasonCode").asText("");
    if (!action.quotaFailover() && !QUOTA_5H.equals(currentReasonCode) && !DESIGN_READ_DENIED.equals(currentReasonCode)) {
      state.put("reasonCode", "");
    }
    ExternalEnvironments.bind(state, environment.candidate());
    saveState(context); // 必须先于 ProcessBuilder.start，崩溃也只会暂停而不会盲目重发。
    if (action.quotaFailover()) {
      JsonNode handoff = state.path("quotaFailovers").path(action.stage);
      event(context.projectId, context.runId, action.stage, "meta", "当前阶段额度耗尽，切换一次备用模型",
          handoff.path("fromModel").asText() + " → " + action.model
              + "，保留原尝试 " + shortSha(handoff.path("fromAttemptId").asText()) + " 和已产生用量。"
              + ("review".equals(action.stage) ? "新会话重新覆盖完整补丁。" : "保留已有工作，不重复已完成阶段。"),
          handoff.path("reasonCode").asText());
    }
    boolean useSplitReview = splitReview
        && "review".equals(action.action)
        && "review".equals(action.stage)
        && ("agy".equals(action.client) || "claude".equals(action.client));
    event(context.projectId, context.runId, action.stage, "step", "调度交接：" + action.action,
        switch (action.action) {
          case "design" -> action.designPlainRetry()
              ? "Agent=" + agentDisplayName(action.client) + " · 调用方式=CLI 全新纯文本只读续跑（1/1） · 模型=" + action.model
                  + " · 任务=仅基于公开需求直接输出完整设计（禁止工具）"
              : "Agent=" + agentDisplayName(action.client) + " · 调用方式=CLI 新会话只读 · 模型=" + action.model + " · 任务=形成完整设计交接";
          case "develop" -> "Agent=" + agentDisplayName(action.client)
              + " · 调用方式=CLI 新会话 · 模型=" + action.model
              + (action.revisionRound() >= 2
                  ? " · 任务=受控修订第 " + action.revisionRound() + " 轮（仅针对复核确切阻断与受影响文件），禁止提交"
                  : " · 任务=仅在隔离副本开发，禁止提交");
          case "review" -> "Agent=" + agentDisplayName(action.client)
              + " · 调用方式=" + (useSplitReview ? "CLI 全新只读单会话（超限时严格分片独立会话）" : "CLI 全新只读单会话")
              + " · 模型=" + action.model + " · 任务=完整补丁独立复核";
          case "prepare" -> "Hub · 调用方式=固定 CLI prepare · 任务=创建并核实独立 worktree";
          default -> "Hub · 调用方式=固定 CLI collect · 任务=采集含新增文件的完整 Git 补丁并检查";
        }, state.path("reasonCode").asText(""));

    List<String> command = new ArrayList<>();
    command.add(nodeBin);
    command.add(cliBin);
    if (hubAction) {
      command.addAll(List.of("autonomy", action.action, "--project", context.projectId, "--run", context.runId,
          "--git-bin", gitBin, "--bound-base", environment.candidate().baseRevision()));
    } else {
      command.addAll(List.of("run", "start", "--project", context.projectId, "--run", context.runId,
          "--stage", action.stage, "--client", action.client, "--bin", resolvedClientBin,
          "--model", action.model, "--autonomy", "--attempt-id", action.attemptId,
          "--timeout-ms", Long.toString(timeoutMs), "--bound-base", environment.candidate().baseRevision()));
      if (useSplitReview) command.add("--split-review");
      if (passConfirmRetry) command.add("--confirm-retry");
      if (action.designPlainRetry()) command.add("--design-plain-retry");
      if (action.revisionRound() >= 2) {
        command.add("--revision-round");
        command.add(Integer.toString(action.revisionRound()));
      }
      if (action.quotaFailover()) {
        // 备用路线只能由 Hub 记录的这一次接续发起，CLI 会再核对原尝试与客户端。
        command.add("--quota-failover");
        command.add("--quota-failover-from");
        command.add(launch.path("quotaFailoverFrom").asText(""));
      }
    }
    Process process;
    try {
      ProcessBuilder builder = new ProcessBuilder(command);
      builder.environment().put("SAYHI_EXTERNAL_DIR", root.toString());
      builder.environment().remove("SAYHI_APPROVED_TOOL_TARGET");
      if (hubAction && launch.has("toolTargetHash")) {
        builder.environment().put("SAYHI_APPROVED_TOOL_TARGET", launch.path("toolTargetHash").asText());
      }
      builder.environment().put("SAYHI_HUB_QUOTA_FAILOVER", routeMatrix.quotaFailover() ? "1" : "0");
      builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
      builder.redirectError(ProcessBuilder.Redirect.DISCARD);
      process = builder.start();
    } catch (Exception e) {
      // builder.start 未创建进程，清除 launch 占用再暂停，避免留下无法恢复的 LAUNCH_UNKNOWN。
      state.putObject("launch");
      pause(context, action.stage, "本机程序未能启动（未创建子进程）；请核查配置后显式恢复", "SPAWN_FAILED");
      return;
    }
    try {
      launch.put("pid", process.pid());
      String processStartedAt = process.info().startInstant().map(Instant::toString).orElse("");
      launch.put("processStartedAt", processStartedAt);
      if (processStartedAt.isBlank() && !process.isAlive()) {
        launch.put("exited", true);
      }
      context.process = process;
      state.put("status", "running");
      saveState(context);
    } catch (Exception e) {
      // 进程已创建但身份落盘失败，保留 launch 占位防止误重发。
      context.process = process;
      try {
        pause(context, action.stage, "子进程已创建但进程身份无法持久化；未重发，请先核查进程状态", "SPAWN_UNKNOWN");
      } catch (IOException ignored) {
        // 磁盘上已在启动前保留 launching + launch 记录，重启后仍会暂停而不会盲目重发。
      }
    }
  }

  /**
   * SH-05 下发前软预算闸门：在所有付费模型调用发起前用当前可核实的 SH-01 账本快照检查。
   * 未配置时直接放行；余额不足时只暂停下一次调用，保留原任务、待完成步骤与单条清晰提示，不写入 launch 占位。
   */
  private boolean checkBudgetBeforeDispatch(Context context, Action action, JsonNode manifest)
      throws IOException {
    ExternalHubModels.BudgetSnapshot snap;
    try {
      snap = hubService.budgetSnapshot(context.projectId, context.runId, allowedProject);
    } catch (RuntimeException ignored) {
      pause(context, action.stage, "预算检查异常，已暂停下发模型调用", "BUDGET_CHECK_FAILED");
      return false;
    }
    if (snap == null || !snap.configured() || ExternalBudgetEvaluator.isStageAllowed(snap, action.stage)) {
      return true;
    }
    pauseForBudget(context, action.stage, action.action, manifest, snap);
    return false;
  }

  private void pauseForBudget(
      Context context,
      String stage,
      String actionName,
      JsonNode manifest,
      ExternalHubModels.BudgetSnapshot snap)
      throws IOException {
    ObjectNode state = context.state;
    state.putObject("launch");
    List<String> pendingSteps = ExternalBudgetEvaluator.pendingStepsFromManifest(manifest, stage);
    boolean isReview = "review".equals(stage);
    long softLimit = snap.softLimitTokens() == null ? 0L : snap.softLimitTokens();
    long reserve = snap.reviewReserveTokens() == null ? 0L : snap.reviewReserveTokens();
    long used = snap.countedUsageTokens();
    long expectedDeficit =
        isReview ? Math.max(0L, used - softLimit) : Math.max(0L, used + reserve - softLimit);

    JsonNode existingBp = state.path("budgetPause");
    if ("paused".equals(state.path("status").asText(""))
        && BUDGET_PAUSED.equals(state.path("reasonCode").asText(""))
        && UUID_RE.matcher(state.path("pauseId").asText("")).matches()
        && existingBp.isObject()
        && stage.equals(existingBp.path("blockedStage").asText(""))
        && existingBp.path("budgetVersionAtPause").asInt(-1) == snap.version()
        && existingBp.path("deficitTokens").asLong(-1L) == expectedDeficit) {
      return; // 相同状态与版本已暂停，保持唯一一条清晰提示，不重复落盘或追加事件
    }

    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Instant prevPaused = parseInstant(state.path("pausedAt").asText(""));
    if (prevPaused != null && !now.isAfter(prevPaused)) now = prevPaused.plusMillis(1);
    String pauseId = UUID.randomUUID().toString();
    String pausedAt = now.toString();
    ExternalHubModels.BudgetPauseInfo info =
        ExternalBudgetEvaluator.buildPauseInfoForBlockedDispatch(
            snap, stage, actionName, pendingSteps, pauseId, pausedAt);

    ExternalToolApprovals.retire(state);
    state.put("status", "paused");
    state.put("waitingOn", "human-check");
    state.put("currentStage", stage);
    state.put("route", routeSummary(state));
    state.put("pauseReason", info.summaryMessage());
    state.put("reasonCode", BUDGET_PAUSED);
    state.put("pauseId", pauseId);
    state.put("pausedAt", pausedAt);
    state.put("confirmRetry", false);
    state.remove("retryStage");
    ObjectNode bp = state.putObject("budgetPause");
    bp.put("pausedAt", pausedAt);
    bp.put("pauseId", pauseId);
    bp.put("blockedStage", info.blockedStage());
    bp.put("blockedAction", info.blockedAction());
    bp.put("reasonCode", info.reasonCode());
    bp.put("deficitTokens", info.deficitTokens());
    bp.put("overrunTokens", info.overrunTokens());
    bp.put("summaryMessage", info.summaryMessage());
    bp.put("nextStep", info.nextStep());
    bp.put("budgetVersionAtPause", info.budgetVersionAtPause());
    com.fasterxml.jackson.databind.node.ArrayNode stepsNode = bp.putArray("pendingSteps");
    for (String step : info.pendingSteps()) {
      stepsNode.add(step);
    }
    saveState(context);
    event(
        context.projectId,
        context.runId,
        stage,
        "meta",
        "预算暂停：" + ExternalBudgetEvaluator.stageLabel(stage),
        info.summaryMessage()
            + "。待完成步骤："
            + ExternalBudgetEvaluator.formatStepsZh(info.pendingSteps())
            + "。"
            + info.nextStep(),
        BUDGET_PAUSED);
  }

  private void pause(Context context, String stage, String reason, String code) throws IOException {
    if (!ExternalToolApprovals.PENDING.equals(code)) ExternalToolApprovals.retire(context.state);
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Instant prevPaused = parseInstant(context.state.path("pausedAt").asText(""));
    if (prevPaused != null && !now.isAfter(prevPaused)) now = prevPaused.plusMillis(1);
    context.state.put("status", "paused");
    context.state.put("waitingOn", "human-check");
    context.state.put("currentStage", stage);
    if (!"CONFIGURATION".equals(code)) context.state.put("route", routeSummary(context.state));
    context.state.put("pauseReason", reason);
    context.state.put("reasonCode", code);
    context.state.put("pauseId", UUID.randomUUID().toString());
    context.state.put("pausedAt", now.toString());
    context.state.put("confirmRetry", false);
    context.state.remove("retryStage");
    if (!BUDGET_PAUSED.equals(code)) {
      context.state.remove("budgetPause");
    }
    saveState(context);
    event(context.projectId, context.runId, stage, "meta", "自主调度暂停：" + code,
        reason + (ExternalToolApprovals.PENDING.equals(code)
            ? "。请在原工单「工具授权」中决定。" : "。请在原工单核查；显式恢复只使用本机 CLI。"), code);
  }

  private void awaitUser(Context context, String stage, String reason) throws IOException {
    ExternalToolApprovals.retire(context.state);
    context.state.putObject("launch");
    context.state.put("status", "awaiting_user");
    context.state.put("waitingOn", "user");
    context.state.put("currentStage", stage);
    context.state.put("route", routeSummary(context.state));
    context.state.put("reasonCode", "WAITING_APPROVAL");
    context.state.put("confirmRetry", false);
    context.state.remove("retryStage");
    context.state.remove("pauseId");
    context.state.remove("pausedAt");
    context.state.remove("pauseReason");
    context.state.remove("budgetPause");
    saveState(context);
    event(context.projectId, context.runId, stage, "meta", "等待人工审批",
        reason, "WAITING_APPROVAL");
  }

  /** 只写固定生成的非终态调度事件（model 留空），不转发子进程输出，也不计入模型 terminal 未上报用量。 */
  private void event(String projectId, String runId, String stage, String type, String title, String body,
      String reasonCode) {
    try {
      String now = Instant.now().toString();
      String id = UUID.randomUUID().toString().replace("-", "");
      ObjectNode e = mapper.createObjectNode();
      e.put("version", 1);
      e.put("namespace", "external");
      e.put("eventId", id);
      e.put("time", now);
      e.put("receivedAt", now);
      e.put("projectId", projectId);
      e.put("runId", runId);
      e.put("attemptId", "");
      e.put("agent", "Hub");
      e.put("stage", stage);
      e.put("type", type);
      e.put("title", title);
      e.put("body", body);
      e.put("model", "");
      ObjectNode tokens = e.putObject("tokens");
      tokens.put("known", false);
      tokens.put("total", 0);
      tokens.put("input", 0);
      tokens.put("output", 0);
      tokens.put("cacheRead", 0);
      tokens.put("cacheCreation", 0);
      tokens.put("cacheIncluded", false);
      tokens.put("note", "Hub 调度无模型计量");
      e.put("sessionId", "");
      e.put("nativeSession", false);
      e.put("provenance", "live");
      e.put("source", "hub-autonomy");
      e.put("nativeId", "");
      e.put("reasonCode", reasonCode);
      e.put("dedupKey", "hub-autonomy|" + id);
      Path dir = root.resolve("projects").resolve(projectId).resolve("runs").resolve(runId).resolve("events");
      Files.createDirectories(dir);
      Files.writeString(dir.resolve(id + ".json"), mapper.writeValueAsString(e) + "\n", StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    } catch (Exception ignored) {
      // 展示事件失败不改变真实阶段或触发重试。
    }
  }

  @PreDestroy
  void close() {
    for (String key : List.copyOf(contexts.keySet())) {
      Context context = contexts.get(key);
      if (context != null) release(key, context);
    }
  }

  private Path revisionHandoffFile(Context context) {
    return root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("autonomy-revision-handoff.json");
  }

  private boolean isExplicitlyHumanRejected(
      Context context, JsonNode manifest, List<ExternalHubModels.DecisionView> decisions) {
    if (ExternalHubService.hasExplicitHumanRejection(manifest, decisions)) {
      return true;
    }
    return context != null
        && context.state != null
        && HUMAN_REJECTED.equals(context.state.path("reasonCode").asText(""));
  }

  private static void clearRevisionLoopState(ObjectNode state) {
    if (state == null) return;
    state.remove("revisionPhase");
    state.remove("revisionBasePatchSha");
    state.remove("activeRevisionRound");
  }

  private static ArrayNode ensureArray(ObjectNode parent, String field) {
    JsonNode existing = parent.get(field);
    if (existing instanceof ArrayNode arr) return arr;
    return parent.putArray(field);
  }

  private static boolean arrayContains(JsonNode arr, String value) {
    if (arr == null || !arr.isArray() || value == null || value.isBlank()) return false;
    for (JsonNode item : arr) {
      if (value.equals(item.asText(""))) return true;
    }
    return false;
  }

  private static void recordKnownPatchSha(ObjectNode state, String patchSha) {
    if (state == null || patchSha == null || patchSha.isBlank()) return;
    ArrayNode known = ensureArray(state, "knownPatchShas");
    if (!arrayContains(known, patchSha)) {
      known.add(patchSha);
    }
  }

  private static String detectIntegrityMismatchFromGate(ExternalHubModels.Gate gate) {
    return detectIntegrityMismatchFromGate(gate, false);
  }

  private static String detectIntegrityMismatchFromGate(
      ExternalHubModels.Gate gate, boolean ignoreStaleReceipt) {
    if (gate == null || gate.problems() == null) return "";
    for (String p : gate.problems()) {
      if (p == null) continue;
      if (p.contains(CHUNK_MISSING) || p.contains("缺片") || p.contains("分片复核覆盖")) {
        return CHUNK_MISSING;
      }
      if (p.contains(HANDOFF_MISMATCH) || p.contains("错配") || p.contains("复用了本任务")) {
        return HANDOFF_MISMATCH;
      }
      if (p.contains(DIGEST_MISMATCH) || p.contains("摘要与实际字节不一致")
          || (!ignoreStaleReceipt && p.contains("另一份补丁"))) {
        return DIGEST_MISMATCH;
      }
    }
    return "";
  }

  private boolean isStaleHistoryReceiptOnSplitEarlyBlock(
      Context context, JsonNode manifest, ExternalHubModels.RunDetail detail, String patchSha) {
    if (manifest == null || detail == null || detail.gate() == null
        || patchSha == null || patchSha.isBlank()
        || !patchSha.equals(detail.gate().patchSha256()) || hasPatchProblem(detail.gate())) {
      return false;
    }
    JsonNode reviewStage = manifest.path("stages").path("review");
    if ("awaiting_user".equals(manifest.path("state").asText(""))
        || "done".equals(reviewStage.path("status").asText(""))
        || (detail.review() != null && detail.review().present()
            && patchSha.equals(detail.review().patchSha256()))) {
      return false;
    }
    JsonNode latestPatch = latestArtifact(manifest, "patch");
    JsonNode latestReceipt = latestArtifact(manifest, "receipt");
    if (latestPatch == null || latestReceipt == null
        || !patchSha.equals(latestPatch.path("sha256").asText(""))) {
      return false;
    }
    Instant receiptAt = parseInstant(latestReceipt.path("createdAt").asText(""));
    Instant patchAt = parseInstant(latestPatch.path("createdAt").asText(""));
    return receiptAt != null && patchAt != null && receiptAt.isBefore(patchAt)
        && (isMarkedSplitChangesRequested(reviewStage, patchSha)
            || hasMarkedSplitChangesEvent(context, patchSha));
  }

  private boolean hasRecentEventWithReasonCode(Context context, String reasonCode, String sinceIso) {
    if (reasonCode == null || reasonCode.isBlank()) return false;
    Path eventsDir = root.resolve("projects").resolve(context.projectId).resolve("runs").resolve(context.runId)
        .resolve("events");
    if (!Files.isDirectory(eventsDir, LinkOption.NOFOLLOW_LINKS)) return false;
    Instant since = parseInstant(sinceIso);
    try (DirectoryStream<Path> files = Files.newDirectoryStream(eventsDir, "*.json")) {
      for (Path file : files) {
        JsonNode ev;
        try {
          ev = readJson(file, 256 * 1024);
        } catch (IOException ignored) {
          continue;
        }
        if (!"external".equals(ev.path("namespace").asText(""))
            || !context.projectId.equals(ev.path("projectId").asText(""))
            || !context.runId.equals(ev.path("runId").asText(""))) {
          continue;
        }
        if (!reasonCode.equals(ev.path("reasonCode").asText(""))) {
          continue;
        }
        if (since != null) {
          Instant evTime = parseInstant(ev.path("time").asText(""));
          if (evTime != null && evTime.isBefore(since.minusSeconds(2))) {
            continue;
          }
        }
        return true;
      }
    } catch (IOException ignored) {
      return false;
    }
    return false;
  }

  private static String sha256Hex(String text) {
    try {
      return HexFormat.of().formatHex(
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static String computeRevisionHandoffDigest(
      String projectId,
      String runId,
      int round,
      String baseline,
      String previousPatchSha256,
      String previousReviewSha256,
      List<ExternalHubModels.BlockerItem> blockers,
      List<String> affectedFiles,
      List<String> diffFiles) {
    List<String> lines = new ArrayList<>();
    lines.add("revision-handoff-v1");
    lines.add(projectId);
    lines.add(runId);
    lines.add(Integer.toString(round));
    lines.add(baseline);
    lines.add(previousPatchSha256);
    lines.add(previousReviewSha256 == null ? "" : previousReviewSha256);
    lines.add("affected:" + String.join(",", affectedFiles));
    lines.add("diff:" + String.join(",", diffFiles));
    for (ExternalHubModels.BlockerItem b : blockers) {
      lines.add("blocker:" + b.origin() + "|" + b.blockerKey() + "|" + b.filePath() + "|" + b.text());
    }
    return sha256Hex(String.join("\n", lines));
  }

  /**
   * 复核阻断后进入受控自动修订止损闸门：
   * 仅当未人工拒绝/终结、无完整性错配、存在隔离副本与确切阻断项、非重复补丁、阻断未重复卡死、未超自动修订轮数且预算充足时，
   * 才写入最小精准退回交接包并启动下一轮受控修订；否则立即停止并说明清晰原因。
   */
  private void tryStartAutoRevision(
      Context context,
      JsonNode manifest,
      ExternalHubModels.RunDetail existingDetail,
      String patchSha,
      String blockContextSummary)
      throws IOException {
    ObjectNode state = context.state;
    ExternalHubModels.RunDetail detail = existingDetail;
    if (detail == null) {
      try {
        detail = hubService.detail(context.projectId, context.runId, null);
      } catch (ResponseStatusException e) {
        pause(context, "review", blockContextSummary + "；但读取工单详情失败，已暂停等待人工处理", "CHANGES_REQUESTED");
        return;
      }
    }
    if (isExplicitlyHumanRejected(context, manifest, detail.decisions())) {
      clearRevisionLoopState(state);
      pause(context, "review", "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启", HUMAN_REJECTED);
      return;
    }
    String decidedState = validDecisionState(detail.decisions());
    if (!decidedState.isEmpty()) {
      clearRevisionLoopState(state);
      pause(context, "review", "原工单已有用户最终决定（" + decidedState + "），自主调度不再执行", "USER_DECIDED");
      return;
    }
    String integrityCode = detectIntegrityMismatchFromGate(
        detail.gate(), isStaleHistoryReceiptOnSplitEarlyBlock(context, manifest, detail, patchSha));
    if (!integrityCode.isEmpty()) {
      clearRevisionLoopState(state);
      pause(context, "review",
          "复核存在完整性或交接异常（" + integrityCode + "），已停止推进，请人工核对" + problemSuffix(detail.gate()),
          integrityCode);
      return;
    }

    Path wtFile = worktreeFile(context);
    if (!Files.isRegularFile(wtFile, LinkOption.NOFOLLOW_LINKS)) {
      pause(context, "review",
          blockContextSummary + "，请打开原工单查看复核意见并决定后续修改，未进入人工审批",
          "CHANGES_REQUESTED");
      return;
    }
    String baseline;
    try {
      JsonNode wt = readJson(wtFile, 262144);
      baseline = wt.path("baseRevision").asText("");
    } catch (IOException e) {
      pause(context, "review",
          blockContextSummary + "；隔离副本元数据不可读，已停止自动修订",
          "CHANGES_REQUESTED");
      return;
    }
    if (baseline.isBlank()) {
      pause(context, "review",
          blockContextSummary + "；隔离副本缺少基线记录，已停止自动修订",
          "CHANGES_REQUESTED");
      return;
    }

    List<ExternalHubModels.RevisionRecord> revisions =
        detail.revisions() == null ? List.of() : detail.revisions();
    ExternalHubModels.RevisionRecord currentRev = null;
    ExternalHubModels.RevisionRecord prevBlockedRev = null;
    for (ExternalHubModels.RevisionRecord r : revisions) {
      if (patchSha != null && patchSha.equals(r.patchSha256())) {
        currentRev = r;
        break;
      }
      if (r.blockers() != null && !r.blockers().isEmpty()) {
        prevBlockedRev = r;
      }
    }
    if (currentRev == null || currentRev.blockers() == null || currentRev.blockers().isEmpty()) {
      pause(context, "review",
          blockContextSummary + "；未解析到确切 BLOCK 阻断项，已停止自动修订，请打开原工单人工核查复核意见",
          "CHANGES_REQUESTED");
      return;
    }

    if (arrayContains(state.path("revisedFromPatchShas"), patchSha)) {
      clearRevisionLoopState(state);
      pause(context, "review",
          "已基于补丁（" + shortSha(patchSha) + "）执行过自动修订且未产生新差异（NO_NEW_DIFF），已停止自动重派",
          NO_NEW_DIFF);
      return;
    }

    Set<String> curKeys = new LinkedHashSet<>();
    for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
      curKeys.add(b.blockerKey());
    }
    ObjectNode blockerCounts = ensureObject(state, "blockerKeyCounts");
    boolean repeatedBlocker = false;
    List<String> repeatedTexts = new ArrayList<>();
    if (prevBlockedRev != null && prevBlockedRev.blockers() != null && !prevBlockedRev.blockers().isEmpty()) {
      Set<String> prevKeys = new LinkedHashSet<>();
      for (ExternalHubModels.BlockerItem pb : prevBlockedRev.blockers()) {
        prevKeys.add(pb.blockerKey());
      }
      if (curKeys.equals(prevKeys)
          || (currentRev.legacyBlockerCount() > 0 && currentRev.resolvedBlockerCount() == 0)) {
        repeatedBlocker = true;
        for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
          if ("LEGACY".equals(b.origin()) || prevKeys.contains(b.blockerKey())) {
            repeatedTexts.add((b.filePath().isBlank() ? "" : b.filePath() + ": ") + b.text());
          }
        }
      }
    }
    if (!repeatedBlocker) {
      for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
        if (blockerCounts.path(b.blockerKey()).asInt(0) >= 2) {
          repeatedBlocker = true;
          repeatedTexts.add((b.filePath().isBlank() ? "" : b.filePath() + ": ") + b.text());
        }
      }
    }
    if (repeatedBlocker) {
      clearRevisionLoopState(state);
      String summary = repeatedTexts.isEmpty()
          ? "阻断项与上一轮完全一致"
          : String.join("；", repeatedTexts.subList(0, Math.min(3, repeatedTexts.size())));
      if (summary.length() > 220) {
        summary = summary.substring(0, 218) + "…";
      }
      pause(context, "review",
          "复核阻断项重复未收敛（REPEATED_BLOCKER：" + summary + "），已触发止损并停止自动修订，禁止无限重派",
          REPEATED_BLOCKER);
      return;
    }

    int usedRevisions = state.path("autoRevisionCount").asInt(0);
    if (maxAutoRevisions <= 0 || usedRevisions >= maxAutoRevisions) {
      clearRevisionLoopState(state);
      pause(context, "review",
          "已达到自动修订轮数上限（" + usedRevisions + "/" + Math.max(0, maxAutoRevisions)
              + " 轮，MAX_REVISIONS_REACHED），已停止自动重派；请人工审阅修订谱系与阻断项",
          MAX_REVISIONS_REACHED);
      return;
    }

    ExternalHubModels.BudgetSnapshot snap;
    try {
      snap = hubService.budgetSnapshot(context.projectId, context.runId, allowedProject);
    } catch (RuntimeException ignored) {
      pause(context, "develop", "自动修订前预算检查异常，已停止自动重派", "BUDGET_CHECK_FAILED");
      return;
    }
    if (snap != null && snap.configured() && !ExternalBudgetEvaluator.isStageAllowed(snap, "develop")) {
      clearRevisionLoopState(state);
      pauseForBudget(context, "develop", "develop", manifest, snap);
      return;
    }
    if (maxRevisionTokens > 0L && snap != null && snap.countedUsageTokens() >= maxRevisionTokens) {
      clearRevisionLoopState(state);
      pause(context, "review",
          "本单累计用量（" + snap.countedUsageTokens() + " Token）已达自动修订用量上限（"
              + maxRevisionTokens + " Token，BUDGET_EXHAUSTED），已停止自动重派",
          BUDGET_EXHAUSTED);
      return;
    }

    int nextRound = Math.max(currentRev.round() + 1, usedRevisions + 2);
    Set<String> affectedSet = new LinkedHashSet<>();
    for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
      if (b.filePath() != null && !b.filePath().isBlank()) {
        affectedSet.add(b.filePath());
      }
    }
    List<String> diffFiles = currentRev.diffFiles() == null ? List.of() : currentRev.diffFiles();
    List<String> affectedFiles = affectedSet.isEmpty() ? diffFiles : List.copyOf(affectedSet);
    String prevReviewSha = currentRev.reviewSha256() == null ? "" : currentRev.reviewSha256();
    String handoffDigest = computeRevisionHandoffDigest(
        context.projectId,
        context.runId,
        nextRound,
        baseline,
        patchSha,
        prevReviewSha,
        currentRev.blockers(),
        affectedFiles,
        diffFiles);

    ObjectNode handoffDoc = mapper.createObjectNode();
    handoffDoc.put("version", 1);
    handoffDoc.put("projectId", context.projectId);
    handoffDoc.put("runId", context.runId);
    handoffDoc.put("round", nextRound);
    handoffDoc.put("baseline", baseline);
    handoffDoc.put("previousPatchSha256", patchSha);
    handoffDoc.put("previousReviewSha256", prevReviewSha);
    ArrayNode blockersNode = handoffDoc.putArray("blockers");
    for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
      ObjectNode bn = blockersNode.addObject();
      bn.put("blockerKey", b.blockerKey());
      bn.put("origin", b.origin());
      bn.put("filePath", b.filePath());
      bn.put("text", b.text());
    }
    ArrayNode affNode = handoffDoc.putArray("affectedFiles");
    for (String f : affectedFiles) affNode.add(f);
    ArrayNode diffNode = handoffDoc.putArray("diffFiles");
    for (String f : diffFiles) diffNode.add(f);
    handoffDoc.put("handoffDigest", handoffDigest);
    handoffDoc.put("createdAt", Instant.now().toString());
    writeJsonAtomic(revisionHandoffFile(context), handoffDoc);

    state.put("autoRevisionCount", usedRevisions + 1);
    ArrayNode revisedFrom = ensureArray(state, "revisedFromPatchShas");
    if (!arrayContains(revisedFrom, patchSha)) {
      revisedFrom.add(patchSha);
    }
    recordKnownPatchSha(state, patchSha);
    for (ExternalHubModels.BlockerItem b : currentRev.blockers()) {
      blockerCounts.put(b.blockerKey(), blockerCounts.path(b.blockerKey()).asInt(0) + 1);
    }
    state.put("activeRevisionRound", nextRound);
    state.put("revisionPhase", "develop");
    state.put("revisionBasePatchSha", patchSha);
    state.put("currentStage", "develop");
    state.put("status", "queued");
    state.put("waitingOn", "hub");
    state.put("reasonCode", "");
    state.put("confirmRetry", false);
    state.remove("retryStage");
    state.remove("pauseId");
    state.remove("pausedAt");
    state.remove("pauseReason");
    state.remove("budgetPause");
    saveState(context);

    event(context.projectId, context.runId, "develop", "meta",
        "触发受控自动修订：第 " + nextRound + " 轮",
        "已基于补丁 " + shortSha(patchSha) + " 的独立复核阻断（新增 " + currentRev.newBlockerCount()
            + " / 遗留 " + currentRev.legacyBlockerCount() + "）生成最小精准退回交接包（仅含确切阻断与受影响文件 "
            + affectedFiles.size() + " 个；已用自动修订 " + (usedRevisions + 1) + "/" + maxAutoRevisions
            + " 轮；交接摘要 " + shortSha(handoffDigest) + "）。",
        "");

    start(context, developmentAction(state, nextRound), manifest);
  }

  // 首次开发、退回修订、重启后的接续从同一处选择客户端。
  private Action developmentAction(JsonNode state, int round) {
    String id = UUID.randomUUID().toString();
    if (routeMatrix.enabled()) {
      var target = routeMatrix.target("develop", round >= 2);
      return new Action("develop", "develop", target.client(), target.cliModel(), id, false, round);
    }
    if (neonOnly) return new Action("develop", "develop", "agy", NEON_MODEL, id, false, round);
    boolean fallback = ROUTE_FALLBACK.equals(state.path("routes").path("develop").asText(""));
    return new Action("develop", "develop", fallback ? "agy" : "claude",
        fallback ? DEVELOP_FALLBACK_MODEL : developModel, id, false, round);
  }

  private record Action(
      String action,
      String stage,
      String client,
      String model,
      String attemptId,
      boolean designPlainRetry,
      int revisionRound,
      boolean quotaFailover) {
    Action(String action, String stage, String client, String model, String attemptId) {
      this(action, stage, client, model, attemptId, false, 0);
    }

    Action(String action, String stage, String client, String model, String attemptId, boolean designPlainRetry) {
      this(action, stage, client, model, attemptId, designPlainRetry, 0);
    }

    Action(
        String action,
        String stage,
        String client,
        String model,
        String attemptId,
        boolean designPlainRetry,
        int revisionRound) {
      this(action, stage, client, model, attemptId, designPlainRetry, revisionRound, false);
    }
  }

  private record ReviewTarget(String client, String model) {}

  private record ParsedReset(Instant resetAt, String rawText) {}

  private record QuotaEvidence(Instant failTime, Instant resetAt, String rawResetText) {}

  private record ReadDeniedEvidence(
      List<String> deniedTools, String terminalStatus, String model, String sessionId) {}

  private record DesignRecheckCandidate(
      String attemptId, String sessionId, String model, int exitCode) {}

  private static final class Context {
    final String projectId;
    final String runId;
    final FileChannel channel;
    final FileLock lock;
    ObjectNode state;
    Process process;

    Context(String projectId, String runId, FileChannel channel, FileLock lock, ObjectNode state) {
      this.projectId = projectId;
      this.runId = runId;
      this.channel = channel;
      this.lock = lock;
      this.state = state;
    }
  }
}
