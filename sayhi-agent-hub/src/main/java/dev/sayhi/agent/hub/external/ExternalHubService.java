package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 只读 CLI 私有目录并写 decisions/。不持有模型调度能力，不提供任意文件读取、控制命令或代批接口，
 * 不写内部工单。审批只记录外部意见。
 */
@Service
public class ExternalHubService {

  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Pattern UUID_RE =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final Pattern EVENT_FILE = Pattern.compile("^[a-f0-9]{32}\\.json$");
  private static final Pattern ARTIFACT_FILE = Pattern.compile("^[a-f0-9]{64}\\.(diff|json|md)$");
  private static final Pattern DECISION_FILE = Pattern.compile("^[0-9a-f]{64}\\.json$");
  private static final int MAX_ARCHIVE_REASON_LENGTH = 300;
  private static final int DEFAULT_INIT_ORDINARY_LIMIT = 160;
  private static final int DEFAULT_HISTORY_PAGE_LIMIT = 250;
  private static final int MAX_PAGE_LIMIT = 1000;
  private static final Pattern PRIVATE_REASONING_OPEN =
      Pattern.compile(
          "(?i)<(think|thinking|thought|reasoning|internal_reasoning|redacted_reasoning)\\b[^>]*>");
  private static final Pattern PATCH_SHA_LINE =
      Pattern.compile(
          "(?i)^(?:FULL_PATCH\\s*[:=\\s]\\s*|(?:full_?patch|patch)_?(?:sha256|hash)\\s*[:=]\\s*)([0-9a-f]{64})\\b.*");
  private static final Pattern REVIEW_SHA_LINE =
      Pattern.compile("(?i)^review_?(?:sha256|hash)\\s*[:=]\\s*([0-9a-f]{64})\\b.*");
  private static final Pattern PART_FRACTION =
      Pattern.compile("(?<![0-9/])(\\d{1,2})\\s*/\\s*(\\d{1,2})(?![0-9/])");
  private static final Pattern PEM_PRIVATE_KEY =
      Pattern.compile("(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
  private static final Pattern SECRET_BEARER =
      Pattern.compile("(?i)(Authorization\\s*[:=]\\s*Bearer\\s+|Bearer\\s+)([A-Za-z0-9._~+/=-]{12,})");
  private static final Pattern SECRET_PREFIXED_KEY =
      Pattern.compile(
          "\\b(sk-(?:ant-|proj-|live-|test-)?[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|glpat-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{10,})\\b");
  private static final Pattern SECRET_KV =
      Pattern.compile(
          "(?i)\\b((?:api|access|refresh|auth|client|session|private|secret)[_-]?(?:key|token|secret)|password|passwd|x-api-key|set-cookie|cookie)(\\s*[:=]\\s*)([\"']?)([^\\s,'\";\\r\\n]{8,})\\3");
  private static final Pattern REVIEW_PART_TITLE =
      Pattern.compile("^分片独立复核\\s*\\d+\\s*/\\s*\\d+.*|.*分片独立复核[\\s\\S]*非审批回执.*");
  private static final Pattern BLOCKER_LINE =
      Pattern.compile("(?i)^(?:[-*•]\\s*|\\d+[.)、]\\s*)?BLOCK\\s*[:：]\\s*(.+)$");
  private static final Pattern BLOCKER_LINE_NUM_NOISE =
      Pattern.compile("(?i)(?:[:#]L?\\d+(?:\\s*[-~]\\s*L?\\d+)?|\\bline\\s+\\d+|第\\s*\\d+(?:\\s*[-~到至]\\s*\\d+)?\\s*行)");
  private static final Pattern CODE_PATH_TOKEN =
      Pattern.compile("([A-Za-z0-9_./-]+\\.(?:java|mts|ts|tsx|js|jsx|json|html|css|md|yml|yaml|xml|properties|sh))");
  private static final List<String> STAGES = List.of("design", "develop", "review");
  private static final Set<String> EVENT_TYPES =
      Set.of("meta", "message", "tool", "step", "terminal", "file", "handoff", "review");
  private static final ExternalHubModels.EventView SKIPPED_EVENT =
      new ExternalHubModels.EventView(
          "", "", "", "", "", "", "", "", "", null, "", false, "", "", "", "", 0L);

  private final ObjectMapper mapper;
  private final String mode;
  private final String dir;
  private final String projectId;
  private final boolean extraProjectsConfigured;
  private final Set<String> extraProjectIds;
  private final long maxFileBytes;
  private final int maxEvents;
  private final int maxDiffLines;
  private final Path root;
  private final ExternalInboxArchiveStore archiveStore;
  private final ExternalBudgetStore budgetStore;
  private final String seqEpoch = Long.toString(System.currentTimeMillis(), 36);
  private final Map<String, Map<String, ExternalHubModels.EventView>> eventCache = new ConcurrentHashMap<>();
  private final Map<String, RunSeqTracker> seqTrackers = new ConcurrentHashMap<>();
  private final Map<String, PatchStat> patchStatCache = new ConcurrentHashMap<>();
  private final ThreadLocal<Boolean> eventsTruncated = new ThreadLocal<>();

  private static final class RunSeqTracker {
    private long nextSeq = 0L;
    private final Map<String, Long> keyToSeq = new LinkedHashMap<>();

    synchronized long seqFor(String key) {
      Long existing = keyToSeq.get(key);
      if (existing != null) {
        return existing;
      }
      nextSeq += 1L;
      keyToSeq.put(key, nextSeq);
      return nextSeq;
    }
  }

  private record EventLoadResult(
      List<ExternalHubModels.EventView> events,
      int totalUniqueScanned,
      int omittedTotal,
      int omittedEssential,
      int omittedOrdinary,
      boolean truncated,
      boolean scanCapped,
      String fullFromTime,
      String fullToTime,
      long fullFromSeq,
      long fullToSeq,
      String coveredFromTime,
      String coveredToTime,
      long coveredFromSeq,
      long coveredToSeq,
      String uncoveredRange) {}

  private record PatchStat(
      String sha256, int files, int adds, int dels, boolean truncated, List<String> sampleFiles) {}

  public ExternalHubService(
      ObjectMapper mapper,
      String mode,
      String dir,
      String projectId,
      long maxFileBytes,
      int maxEvents,
      int maxDiffLines) {
    this(mapper, mode, dir, projectId, "", maxFileBytes, maxEvents, maxDiffLines);
  }

  @Autowired
  public ExternalHubService(
      ObjectMapper mapper,
      @Value("${sayhi.hub.mode:off}") String mode,
      @Value("${SAYHI_EXTERNAL_DIR:}") String dir,
      @Value("${sayhi.hub.project-id:}") String projectId,
      @Value("${sayhi.hub.external.extra-projects:${SAYHI_EXTERNAL_EXTRA_PROJECTS:}}")
          String extraProjects,
      @Value("${sayhi.hub.max-file-bytes:2097152}") long maxFileBytes,
      @Value("${sayhi.hub.max-events:5000}") int maxEvents,
      @Value("${sayhi.hub.max-diff-lines:200000}") int maxDiffLines) {
    this.mapper = mapper;
    this.mode = mode == null ? "off" : mode.trim();
    this.dir = dir == null ? "" : dir.trim();
    this.projectId = projectId == null ? "" : projectId.trim();
    this.extraProjectsConfigured = extraProjects != null && !extraProjects.isBlank();
    this.extraProjectIds = parseExtraProjects(extraProjects);
    this.maxFileBytes = maxFileBytes;
    this.maxEvents = maxEvents;
    this.maxDiffLines = maxDiffLines;
    Path resolved = null;
    if ("standalone".equalsIgnoreCase(this.mode) && !this.dir.isEmpty()) {
      try {
        resolved = Paths.get(this.dir).toRealPath();
      } catch (IOException e) {
        resolved = null;
      }
    }
    this.root = resolved;
    this.archiveStore = new ExternalInboxArchiveStore(this.root, this.mapper, this.maxFileBytes);
    this.budgetStore = new ExternalBudgetStore(this.root, this.mapper, this.maxFileBytes);
  }

  private static Set<String> parseExtraProjects(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> out = new LinkedHashSet<>();
    for (String part : raw.split(",")) {
      String id = part == null ? "" : part.trim();
      if (!id.isEmpty() && ID.matcher(id).matches()) {
        out.add(id);
      }
    }
    return Set.copyOf(out);
  }

  private boolean isProjectAllowed(String pid) {
    if (pid == null || !ID.matcher(pid).matches()) {
      return false;
    }
    if (projectId.isEmpty() && !extraProjectsConfigured) {
      return true;
    }
    return (!projectId.isEmpty() && projectId.equals(pid)) || extraProjectIds.contains(pid);
  }

  public boolean isEnabled() {
    return root != null;
  }

  Path root() {
    return root;
  }

  String primaryProjectId() {
    return projectId;
  }

  boolean isPrimaryProject(String pid) {
    return !projectId.isBlank() && projectId.equals(pid);
  }

  boolean isExtraProject(String pid) {
    return pid != null && extraProjectIds.contains(pid);
  }

  static boolean isExplicitReadOnlyProject(JsonNode projectJson) {
    if (projectJson == null) {
      return false;
    }
    return projectJson.path("historical").asBoolean(false)
        || projectJson.path("archived").asBoolean(false)
        || projectJson.path("readOnly").asBoolean(false);
  }

  boolean isReadOnlyProject(String pid, JsonNode projectJson, String autonomyAllowedProject) {
    if (isExplicitReadOnlyProject(projectJson)) {
      return true;
    }
    if (isExtraProject(pid) && !isPrimaryProject(pid)) {
      return true;
    }
    if (!projectId.isBlank() && !projectId.equals(pid)) {
      return true;
    }
    if (autonomyAllowedProject != null
        && !autonomyAllowedProject.isBlank()
        && !autonomyAllowedProject.equals(pid)) {
      return true;
    }
    return false;
  }

  JsonNode readRawAutonomyState(String pid, String rid) {
    if (root == null) {
      return null;
    }
    try {
      JsonNode n = readJson(safeResolve("autonomy", "state", pid, rid + ".json"));
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        return null;
      }
      return n;
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  JsonNode readManifestReadOnly(String pid, String rid) {
    if (root == null) {
      return null;
    }
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      return m;
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  ExternalHubModels.RunDetail withRecovery(
      ExternalHubModels.RunDetail base, ExternalHubModels.RecoveryView recovery) {
    return withRecoveryAndBudget(base, recovery, base == null ? null : base.budget());
  }

  ExternalHubModels.RunDetail withRecoveryAndBudget(
      ExternalHubModels.RunDetail base,
      ExternalHubModels.RecoveryView recovery,
      ExternalHubModels.BudgetSnapshot budget) {
    if (base == null) {
      return null;
    }
    return new ExternalHubModels.RunDetail(
        base.project(),
        base.run(),
        base.brief(),
        base.stages(),
        base.events(),
        base.artifacts(),
        base.diff(),
        base.review(),
        base.gate(),
        base.decisions(),
        base.cursor(),
        base.url(),
        base.eventsTotal(),
        base.usage(),
        base.autonomy(),
        base.waitingOn(),
        recovery,
        budget,
        base.readOnlyProject(),
        base.overview(),
        base.reviewVersions(),
        base.eventWindow(),
        base.revisions(),
        base.control());
  }

  boolean isAllowedProject(String pid) {
    return isProjectAllowed(pid);
  }

  void requireQueueProjectAccess(String filterPid) {
    requireEnabled();
    String trimmed = filterPid == null ? "" : filterPid.trim();
    if (!trimmed.isEmpty()) {
      checkProjectAccess(trimmed);
    }
  }

  Optional<JsonNode> readProjectRecord(String pid) {
    if (root == null || pid == null || !ID.matcher(pid).matches()) {
      return Optional.empty();
    }
    try {
      Path projectsDir = safeResolve("projects");
      Path file = safeChild(projectsDir, pid + ".json");
      return Optional.of(readJson(file));
    } catch (RuntimeException ignored) {
      return Optional.empty();
    }
  }

  public String reason() {
    if (root != null) {
      return "已启用";
    }
    if (!"standalone".equalsIgnoreCase(mode)) {
      return "sayhi.hub.mode 不是 standalone";
    }
    if (dir.isEmpty()) {
      return "未设置 SAYHI_EXTERNAL_DIR";
    }
    return "SAYHI_EXTERNAL_DIR 不可用";
  }

  private void requireEnabled() {
    if (root == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "外部执行未启用");
    }
  }

  private void checkProjectAccess(String pid) {
    if (pid == null || !ID.matcher(pid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法项目标识");
    }
    if (!isProjectAllowed(pid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该项目未在当前外部工作台授权范围内");
    }
  }

  /** 逐段校验标识、拒绝符号链接、解析真实路径并确认未越界。 */
  private Path safeResolve(String... parts) {
    Path p = root;
    for (String s : parts) {
      if (s == null || !ID.matcher(s).matches()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法标识");
      }
      p = p.resolve(s);
      try {
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
            && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
        }
      } catch (IOException e) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
      }
    }
    Path real;
    try {
      real = p.toRealPath();
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在");
    }
    if (!real.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    return real;
  }

  /** 校验已解析目录下的子项：拒绝符号链接，且真实路径不得越界。 */
  private Path safeChild(Path parent, String name) {
    Path p = parent.resolve(name);
    try {
      if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
          && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
      }
      Path real = p.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      return real;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在");
    }
  }

  /** 逐段创建目录并拒绝符号链接，仅用于写入决定目录。 */
  private Path safeResolveCreate(String... parts) {
    Path p = root;
    for (String s : parts) {
      if (s == null || !ID.matcher(s).matches()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法标识");
      }
      p = p.resolve(s);
      try {
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
            && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
        }
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          Files.createDirectory(p);
        }
      } catch (IOException e) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
      }
    }
    Path real;
    try {
      real = p.toRealPath();
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
    }
    if (!real.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    return real;
  }

  /** 清单必须属于所请求的项目与运行。 */
  private static void checkOwnership(JsonNode m, String pid, String rid) {
    String mp = text(m, "projectId");
    if (!mp.isEmpty() && !mp.equals(pid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "清单不属于该项目");
    }
    String mr = text(m, "runId");
    if (!mr.isEmpty() && !mr.equals(rid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "清单不属于该运行");
    }
  }

  private byte[] readBytes(Path f) {
    try {
      if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "不是普通文件");
      }
      if (Files.size(f) > maxFileBytes) {
        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "文件过大");
      }
      return Files.readAllBytes(f);
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "读取失败");
    }
  }

  private JsonNode readJson(Path f) {
    try {
      return mapper.readTree(new String(readBytes(f), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "JSON 无法解析");
    }
  }

  private static String text(JsonNode n, String field) {
    return n == null ? "" : n.path(field).asText("");
  }

  /** 剥离模型私有推理段并对密钥/令牌执行保守脱敏（保留反引号/代码块字面量与普通 SHA-256 摘要）。 */
  private static String sanitizePublicText(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    String s = stripPrivateReasoning(raw);
    s = PEM_PRIVATE_KEY.matcher(s).replaceAll("[已隐藏私钥内容]");
    s = SECRET_BEARER.matcher(s).replaceAll("$1[已脱敏凭据]");
    s = SECRET_PREFIXED_KEY.matcher(s).replaceAll("[已脱敏密钥]");
    s = SECRET_KV.matcher(s).replaceAll("$1$2[已脱敏凭据]");
    return s;
  }

  private static String stripPrivateReasoning(String raw) {
    if (raw.indexOf('<') < 0) {
      return raw;
    }
    int n = raw.length();
    StringBuilder out = new StringBuilder(n);
    int i = 0;
    boolean lineStart = true;
    boolean onlyIndent = true;
    while (i < n) {
      char c = raw.charAt(i);
      if (lineStart) {
        int j = i;
        while (j < n && (raw.charAt(j) == ' ' || raw.charAt(j) == '\t')) j++;
        if (j < n && (raw.charAt(j) == '`' || raw.charAt(j) == '~')) {
          char fc = raw.charAt(j);
          int k = j;
          while (k < n && raw.charAt(k) == fc) k++;
          int flen = k - j;
          if (flen >= 3) {
            int nl = raw.indexOf('\n', k);
            int lineEnd = nl < 0 ? n : nl;
            if (fc != '`' || raw.indexOf('`', k) < 0 || raw.indexOf('`', k) >= lineEnd) {
              int scan = nl < 0 ? n : nl + 1;
              while (scan < n) {
                int nextNl = raw.indexOf('\n', scan);
                int le = nextNl < 0 ? n : nextNl;
                int p = scan;
                while (p < le && (raw.charAt(p) == ' ' || raw.charAt(p) == '\t')) p++;
                int q = p;
                while (q < le && raw.charAt(q) == fc) q++;
                int r = q;
                while (r < le && (raw.charAt(r) == ' ' || raw.charAt(r) == '\t' || raw.charAt(r) == '\r')) r++;
                scan = nextNl < 0 ? n : nextNl + 1;
                if (q - p >= flen && r == le) break;
              }
              out.append(raw, i, scan);
              i = scan;
              lineStart = true;
              onlyIndent = true;
              continue;
            }
          }
        }
      }
      if (c == '`') {
        int k = i;
        while (k < n && raw.charAt(k) == '`') k++;
        int close = findClosingBackticks(raw, k, k - i);
        if (close >= 0) {
          out.append(raw, i, close);
          i = close;
          lineStart = raw.charAt(close - 1) == '\n';
          onlyIndent = lineStart;
        } else {
          out.append(raw, i, k);
          i = k;
          lineStart = false;
          onlyIndent = false;
        }
        continue;
      }
      if (c == '<') {
        var m = PRIVATE_REASONING_OPEN.matcher(raw);
        m.region(i, n);
        if (m.lookingAt()) {
          int closeEnd = findClosingReasoningTag(raw, m.end(), m.group(1));
          if (closeEnd >= 0) {
            i = closeEnd;
            continue;
          }
          if (onlyIndent) break;
        }
      }
      out.append(c);
      if (c == '\n') {
        lineStart = true;
        onlyIndent = true;
      } else {
        lineStart = false;
        if (c != ' ' && c != '\t' && c != '\r') onlyIndent = false;
      }
      i++;
    }
    return out.toString();
  }

  private static int findClosingBackticks(String s, int from, int ticks) {
    int n = s.length();
    int i = from;
    while (i < n) {
      char c = s.charAt(i);
      if (c == '`') {
        int k = i;
        while (k < n && s.charAt(k) == '`') k++;
        if (k - i == ticks) return k;
        i = k;
      } else if (c == '\n') {
        int k = i + 1;
        while (k < n && (s.charAt(k) == ' ' || s.charAt(k) == '\t' || s.charAt(k) == '\r')) k++;
        if (k < n && s.charAt(k) == '\n') return -1;
        i++;
      } else {
        i++;
      }
    }
    return -1;
  }

  private static int findClosingReasoningTag(String s, int from, String tag) {
    int n = s.length();
    int tlen = tag.length();
    int i = from;
    while (i < n) {
      int lt = s.indexOf('<', i);
      if (lt < 0 || lt + 2 + tlen >= n) return -1;
      if (s.charAt(lt + 1) == '/' && s.regionMatches(true, lt + 2, tag, 0, tlen)) {
        int p = lt + 2 + tlen;
        while (p < n && (s.charAt(p) == ' ' || s.charAt(p) == '\t' || s.charAt(p) == '\r' || s.charAt(p) == '\n')) p++;
        if (p < n && s.charAt(p) == '>') return p + 1;
      }
      i = lt + 1;
    }
    return -1;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "摘要算法不可用");
    }
  }

  // 与 CLI 的安全整数范围一致。缺项、非法值都不能由 asLong(0) 变成已报零。
  private static Long tokenCount(JsonNode n) {
    long count;
    if (n.isIntegralNumber() && n.canConvertToLong()) {
      count = n.longValue();
    } else if (n.isTextual() && n.textValue().matches("[0-9]{1,16}")) {
      count = Long.parseLong(n.textValue());
    } else {
      return null;
    }
    return count >= 0 && count <= 9_007_199_254_740_991L ? count : null;
  }

  private static ExternalHubModels.TokenView tokens(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return new ExternalHubModels.TokenView(false, 0, 0, 0, 0, 0, false, "用量未知");
    }
    Long total = tokenCount(n.path("total"));
    Long input = tokenCount(n.path("input"));
    Long output = tokenCount(n.path("output"));
    Long read = tokenCount(n.path("cacheRead"));
    Long write = tokenCount(n.path("cacheCreation"));
    String status = text(n, "breakdownStatus");
    if (!status.isEmpty() && !"MISSING".equals(status)) {
      status = "CONFLICT";
    } else if (input == null || output == null || read == null || write == null
        || !n.path("cacheIncluded").isBoolean()) {
      status = n.hasNonNull("input") && n.hasNonNull("output") && n.hasNonNull("cacheRead")
              && n.hasNonNull("cacheCreation") && n.hasNonNull("cacheIncluded")
          ? "CONFLICT" : "MISSING";
    }
    return new ExternalHubModels.TokenView(
        n.path("known").asBoolean(false) && total != null, total == null ? 0 : total,
        status.isEmpty() ? input : null, status.isEmpty() ? output : null,
        status.isEmpty() ? read : null, status.isEmpty() ? write : null,
        n.path("cacheIncluded").asBoolean(false), text(n, "note"), status);
  }

  // ---------- 列表 ----------

  public List<ExternalHubModels.ProjectView> listProjects() {
    requireEnabled();
    List<ExternalHubModels.ProjectView> out = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeResolve("projects");
    } catch (ResponseStatusException e) {
      return out;
    }
    if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath, "*.json")) {
      for (Path f : ds) {
        String fileName = f.getFileName().toString();
        String id = fileName.substring(0, fileName.length() - ".json".length());
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        if (!isProjectAllowed(id)) {
          continue;
        }
        try {
          JsonNode n = readJson(safeChild(dirPath, fileName));
          out.add(new ExternalHubModels.ProjectView(id, text(n, "name"), text(n, "externalId")));
        } catch (RuntimeException ignored) {
          // 单个损坏文件不影响其它项目
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.ProjectView::projectId));
    return out;
  }

  public List<ExternalHubModels.RunSummary> listRuns(String pid) {
    requireEnabled();
    checkProjectAccess(pid);
    List<ExternalHubModels.RunSummary> out = new ArrayList<>();
    Path runsDir;
    try {
      runsDir = safeResolve("projects", pid, "runs");
    } catch (ResponseStatusException e) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
      for (Path f : ds) {
        String rid = f.getFileName().toString();
        if (!ID.matcher(rid).matches() || !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try {
          JsonNode m = readJson(safeChild(f, "manifest.json"));
          checkOwnership(m, pid, rid);
          Bundle bundle = review(f, m, null, false, true);
          List<ExternalHubModels.DecisionView> decisionViews =
              decisions(
                  pid,
                  rid,
                  bundle.gate().patchSha256(),
                  bundle.gate().reviewSha256(),
                  bundle.gate().ready());
          String decidedState = decisionState(decisionViews);
          List<ExternalHubModels.StageView> stages =
              deriveStages(
                  m,
                  List.of(),
                  List.of(),
                  currentReviewPassed(bundle),
                  currentReviewChanges(bundle));
          AutonomyState scheduler = autonomyState(pid, rid);
          var view = reconcileAutonomyView(scheduler, m, bundle, stages, text(m, "currentStage"));
          boolean readOnly = isExplicitReadOnlyProject(readProjectRecord(pid).orElse(null));
          Activity work = activity(pid, rid, m, bundle, decidedState, scheduler,
              canApproveSnapshot(m, bundle, decisionViews, stages, view, readOnly));
          out.add(summary(pid, rid, m, work.state(), work.stage()));
        } catch (RuntimeException ignored) {
          // 忽略损坏的 run
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.RunSummary::createdAt).reversed());
    return out;
  }

  /** 跨已授权项目的轻量统一收件箱：不加载全量事件或完整 diff 行。 */
  public ExternalHubModels.InboxView inbox(String filterProjectId) {
    requireEnabled();
    String filterPid = filterProjectId == null ? "" : filterProjectId.trim();
    if (!filterPid.isEmpty()) {
      checkProjectAccess(filterPid);
    }
    List<ExternalHubModels.ProjectView> projects = listProjects();
    List<ExternalHubModels.ProjectView> targets = new ArrayList<>();
    if (filterPid.isEmpty()) {
      targets.addAll(projects);
    } else {
      for (ExternalHubModels.ProjectView p : projects) {
        if (filterPid.equals(p.projectId())) {
          targets.add(p);
          break;
        }
      }
    }

    List<ExternalHubModels.InboxItem> items = new ArrayList<>();
    int pendingCount = 0;
    int runningCount = 0;
    int attentionCount = 0;
    int historyCount = 0;
    int archivedCount = 0;

    for (ExternalHubModels.ProjectView project : targets) {
      String pid = project.projectId();
      if (!isProjectAllowed(pid)) {
        continue;
      }
      Path runsDir;
      try {
        runsDir = safeResolve("projects", pid, "runs");
      } catch (ResponseStatusException e) {
        continue;
      }
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
        for (Path f : ds) {
          String rid = f.getFileName().toString();
          if (!ID.matcher(rid).matches() || !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
            continue;
          }
          try {
            ExternalHubModels.InboxItem item = buildInboxItem(project, rid, f);
            items.add(item);
            switch (item.bucket()) {
              case "pending_approval" -> pendingCount += 1;
              case "running" -> runningCount += 1;
              case "attention" -> attentionCount += 1;
              default -> historyCount += 1;
            }
            if (item.archived()) {
              archivedCount += 1;
            }
          } catch (RuntimeException ignored) {
            // 单个损坏 run 不影响收件箱其它项
          }
        }
      } catch (IOException ignored) {
        // 单个项目 runs 目录不可读不影响其它已授权项目
      }
    }

    items.sort(
        Comparator.comparingInt((ExternalHubModels.InboxItem it) -> bucketRank(it.bucket()))
            .thenComparing(ExternalHubService::inboxSortTime, Comparator.reverseOrder())
            .thenComparing(ExternalHubModels.InboxItem::createdAt, Comparator.reverseOrder())
            .thenComparing(ExternalHubModels.InboxItem::projectId)
            .thenComparing(ExternalHubModels.InboxItem::runId));

    ExternalHubModels.InboxCounts counts =
        new ExternalHubModels.InboxCounts(
            pendingCount, runningCount, attentionCount, historyCount, items.size(), archivedCount);
    return new ExternalHubModels.InboxView(
        Instant.now().toString(), projectId, projects, counts, items);
  }

  private record InboxEvaluation(
      ExternalHubModels.InboxItem baseItem,
      String rawBucket,
      String decidedState,
      boolean activeOrQueued,
      boolean eligibleForArchive,
      String stateVersion) {}

  private ExternalHubModels.InboxItem buildInboxItem(
      ExternalHubModels.ProjectView project, String rid, Path runDir) {
    InboxEvaluation eval = evaluateInboxItem(project, rid, runDir);
    ExternalInboxArchiveStore.ArchiveRecord activeArchive = null;
    if (eval.eligibleForArchive()) {
      Optional<ExternalInboxArchiveStore.ArchiveRecord> loaded =
          archiveStore.read(project.projectId(), rid);
      if (loaded.isPresent() && eval.stateVersion().equals(loaded.get().stateVersion())) {
        activeArchive = loaded.get();
      }
    }
    return applyArchiveToItem(eval, activeArchive);
  }

  private InboxEvaluation evaluateInboxItem(
      ExternalHubModels.ProjectView project, String rid, Path runDir) {
    String pid = project.projectId();
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);
    Bundle bundle = review(runDir, m, null, false, true);
    List<ExternalHubModels.DecisionView> decisionViews =
        decisions(
            pid,
            rid,
            bundle.gate().patchSha256(),
            bundle.gate().reviewSha256(),
            bundle.gate().ready());
    ExternalHubModels.DecisionView validDecision = latestValidDecision(decisionViews);
    String decidedState = decisionState(decisionViews);
    boolean reviewPassed = currentReviewPassed(bundle);
    boolean reviewChanges = currentReviewChanges(bundle);
    List<ExternalHubModels.StageView> stages =
        deriveStages(m, List.of(), List.of(), reviewPassed, reviewChanges);
    String currentStage = text(m, "currentStage");
    String manifestState = text(m, "state");
    String state = runState(m, bundle, decidedState, stages, null);

    AutonomyState autonomyState = autonomyState(pid, rid);
    String requestCreatedAt = readAutonomyRequestCreatedAt(pid, rid);
    ExternalHubModels.AutonomyView autonomy = autonomyState.view();
    if (!decidedState.isEmpty()) {
      if (autonomy.present()) {
        autonomy =
            viewOf(
                autonomy,
                decidedState,
                "",
                autonomy.currentStage(),
                "USER_DECIDED",
                autonomy.detail());
      }
    } else if (autonomy.present()) {
      autonomy = reconcileAutonomyView(autonomyState, m, bundle, stages, currentStage);
    }

    boolean stageRunning = false;
    boolean stageQueued = false;
    boolean stageAttention = false;
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if ("running".equals(st)) {
        stageRunning = true;
      } else if ("queued".equals(st)) {
        stageQueued = true;
      } else if (explicitFailureStatus(st)
          || "changes-requested".equals(st)
          || "changes_requested".equals(st)
          || "needs_changes".equals(st)) {
        stageAttention = true;
      }
    }
    JsonNode manifestStages = m.path("stages");
    for (String stageName : STAGES) {
      String mst = text(manifestStages.path(stageName), "status").trim().toLowerCase();
      if ("running".equals(mst)) {
        stageRunning = true;
      } else if ("queued".equals(mst)) {
        stageQueued = true;
      }
    }
    boolean activeAttempt = !text(m, "activeAttemptId").isBlank();
    boolean autonomyRunning =
        autonomy.present()
            && ("queued".equals(autonomy.status())
                || "launching".equals(autonomy.status())
                || "running".equals(autonomy.status()));
    boolean autonomyPaused = autonomy.present() && "paused".equals(autonomy.status());
    boolean pendingAutonomyRequest =
        !requestCreatedAt.isBlank()
            && !requestCreatedAt.equals(autonomyState.lastRequestCreatedAt());
    boolean explicitReadOnly = isExplicitReadOnlyProject(readProjectRecord(pid).orElse(null));

    boolean canApprove = canApproveSnapshot(m, bundle, decisionViews, stages, autonomy, explicitReadOnly);

    String approvalState;
    if ("approved".equals(decidedState)) {
      approvalState = "approved";
    } else if ("rejected".equals(decidedState)) {
      approvalState = "rejected";
    } else if (canApprove) {
      approvalState = "pending";
    } else if (reviewChanges
        || "changes-requested".equalsIgnoreCase(state)
        || "changes_requested".equalsIgnoreCase(state)
        || (autonomy.present()
            && "paused".equals(autonomy.status())
            && "CHANGES_REQUESTED".equals(autonomy.reasonCode()))) {
      approvalState = "changes_requested";
    } else if (latest(m, "patch") != null) {
      approvalState = "review_invalid";
    } else {
      approvalState = "none";
    }

    String rawBucket;
    if (canApprove) {
      rawBucket = "pending_approval";
    } else if (!decidedState.isEmpty()) {
      rawBucket = "history";
    } else if ("running".equalsIgnoreCase(state) || activeAttempt || autonomyRunning || stageRunning) {
      rawBucket = "running";
    } else if ("failed".equalsIgnoreCase(state)
        || "changes-requested".equalsIgnoreCase(state)
        || "changes_requested".equalsIgnoreCase(state)
        || "patch-unready".equalsIgnoreCase(state)
        || "interrupted".equalsIgnoreCase(state)
        || "blocked".equalsIgnoreCase(state)
        || "changes_requested".equals(approvalState)
        || autonomyPaused
        || stageAttention) {
      rawBucket = "attention";
    } else {
      rawBucket = "history";
    }

    boolean activeOrQueued =
        activeAttempt
            || autonomyRunning
            || stageRunning
            || stageQueued
            || pendingAutonomyRequest
            || "running".equalsIgnoreCase(state)
            || "queued".equalsIgnoreCase(state)
            || "running".equalsIgnoreCase(manifestState)
            || "queued".equalsIgnoreCase(manifestState);
    boolean eligibleForArchive =
        "attention".equals(rawBucket)
            && !canApprove
            && decidedState.isEmpty()
            && validDecision == null
            && !activeOrQueued
            && !"awaiting-approval".equalsIgnoreCase(state)
            && !"awaiting_user".equalsIgnoreCase(state)
            && (!autonomy.present() || !"awaiting_user".equals(autonomy.status()));

    String stateVersion =
        computeInboxStateVersion(
            pid,
            rid,
            m,
            rawBucket,
            state,
            currentStage,
            canApprove,
            approvalState,
            decidedState,
            stages,
            bundle,
            decisionViews,
            autonomy,
            autonomyState,
            requestCreatedAt);

    String patchSha = bundle.gate().patchSha256();
    String shortPatch = patchSha.isBlank() ? "" : shortSha(patchSha);
    String reviewSha = bundle.gate().reviewSha256();
    String projectName =
        project.name() == null || project.name().isBlank() ? pid : project.name();
    String updatedAt = text(m, "updatedAt");
    String createdAt = text(m, "createdAt");
    String title = text(m, "title");
    String goalSummary = extractGoalSummary(text(m, "brief"), title);
    // 归档版本、审批和恢复仍使用原始证据。此后只计算读者看到的当前进度。
    Activity work = activity(pid, rid, m, bundle, decidedState, autonomyState, canApprove);
    String bucket = work.bucket(rawBucket);
    String waitingOn = work.waitingOn();
    state = work.state();
    currentStage = work.stage();
    autonomy = work.display(autonomy);
    String activeClient = "";
    String activeModel = "";
    String lastCompletedStage = "";
    String lastCompletedClient = "";
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if ("running".equals(state) && currentStage.equals(sv.stage()) && "running".equals(st)) {
        activeClient = sv.client() == null ? "" : sv.client();
        activeModel = sv.model() == null ? "" : sv.model();
      }
      if (isStageDoneStatus(st)) {
        lastCompletedStage = sv.stage() == null ? "" : sv.stage();
        lastCompletedClient = sv.client() == null ? "" : sv.client();
      }
    }
    String autonomyAction = autonomy.action();
    String autonomyDetail = work.detail();
    String supersededByRunId =
        firstNonBlank(text(m, "supersededByRunId"), text(m, "supersededBy"), text(m, "successorRunId"));

    ExternalHubModels.InboxItem baseItem =
        new ExternalHubModels.InboxItem(
            pid,
            projectName,
            rid,
            shortSha(rid),
            title,
            state,
            currentStage,
            createdAt,
            updatedAt,
            text(m, "parentRunId"),
            bucket,
            canApprove,
            "changes_requested".equals(approvalState) && !reviewChanges
                ? "review_invalid" : approvalState,
            buildApprovalSummary(validDecision),
            validDecision == null ? "" : validDecision.createdAt(),
            patchSha,
            shortPatch,
            buildPatchSummary(bundle),
            bundle.files(),
            bundle.adds(),
            bundle.dels(),
            buildChangeStat(bundle),
            reviewSha,
            bundle.review().present() ? bundle.review().verdict() : "",
            bundle.review().present() ? bundle.review().blocking() : 0,
            bundle.review().present() ? bundle.review().model() : "",
            autonomy.status(),
            work.reasonCode(),
            "/external.html?project=" + pid + "&run=" + rid,
            false,
            eligibleForArchive,
            false,
            "",
            "",
            "",
            stateVersion,
            goalSummary,
            waitingOn,
            activeClient,
            activeModel,
            lastCompletedStage,
            lastCompletedClient,
            autonomyAction,
            autonomyDetail,
            supersededByRunId,
            work.title(),
            work.kind());
    return new InboxEvaluation(
        baseItem, rawBucket, decidedState, activeOrQueued, eligibleForArchive, stateVersion);
  }

  private static boolean isStageDoneStatus(String status) {
    return "done".equals(status)
        || "completed".equals(status)
        || "success".equals(status)
        || "succeeded".equals(status)
        || "finished".equals(status);
  }

  private static String firstNonBlank(String... values) {
    if (values == null) {
      return "";
    }
    for (String v : values) {
      if (v != null && !v.isBlank()) {
        return v.trim();
      }
    }
    return "";
  }

  private static String extractGoalSummary(String brief, String title) {
    if (brief == null || brief.isBlank()) {
      return "";
    }
    String[] lines = brief.split("\\r?\\n");
    StringBuilder kept = new StringBuilder();
    int keptLines = 0;
    for (String raw : lines) {
      String line = raw == null ? "" : raw.trim().replaceFirst("^#+\\s*", "");
      if (line.isEmpty()) {
        if (keptLines > 0) {
          break;
        }
        continue;
      }
      if (line.matches("^[-=*_]{3,}$")) {
        continue;
      }
      String stripped = line.replaceFirst("^(?:公开需求|公开简报|需求目标|目标)[：:]\\s*", "").trim();
      if (stripped.isEmpty()) {
        continue;
      }
      if (kept.length() > 0) {
        kept.append(' ');
      }
      kept.append(stripped);
      keptLines += 1;
      if (kept.length() >= 140 || keptLines >= 2) {
        break;
      }
    }
    String out = kept.toString().trim();
    if (out.isEmpty()) {
      return "";
    }
    if (title != null && out.equals(title.trim())) {
      return "";
    }
    return out.length() > 160 ? out.substring(0, 158) + " …" : out;
  }

  private static boolean isValidArchive(
      InboxEvaluation eval, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    ExternalHubModels.InboxItem base = eval.baseItem();
    return activeArchive != null
        && eval.eligibleForArchive()
        && eval.stateVersion().equals(activeArchive.stateVersion())
        && base.projectId().equals(activeArchive.projectId())
        && base.runId().equals(activeArchive.runId())
        && "attention".equals(activeArchive.originalBucket());
  }

  private static String archivedStateVersion(
      String baseStateVersion, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    StringBuilder sb = new StringBuilder(256);
    appendField(sb, "archived-v1");
    appendField(sb, baseStateVersion);
    appendField(sb, activeArchive.projectId());
    appendField(sb, activeArchive.runId());
    appendField(sb, activeArchive.originalBucket());
    appendField(sb, activeArchive.originalStatus());
    appendField(sb, activeArchive.reason());
    appendField(sb, activeArchive.archivedAt());
    return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static ExternalHubModels.InboxItem applyArchiveToItem(
      InboxEvaluation eval, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    ExternalHubModels.InboxItem base = eval.baseItem();
    if (!isValidArchive(eval, activeArchive)) {
      return base;
    }
    return new ExternalHubModels.InboxItem(
        base.projectId(),
        base.projectName(),
        base.runId(),
        base.shortRunId(),
        base.title(),
        base.state(),
        base.currentStage(),
        base.createdAt(),
        base.updatedAt(),
        base.parentRunId(),
        "history",
        base.canApprove(),
        base.approvalState(),
        base.approvalSummary(),
        base.decidedAt(),
        base.patchSha256(),
        base.shortPatchSha(),
        base.patchSummary(),
        base.changedFileCount(),
        base.linesAdded(),
        base.linesDeleted(),
        base.changeStat(),
        base.reviewSha256(),
        base.reviewVerdict(),
        base.reviewBlocking(),
        base.reviewModel(),
        "archived",
        "ARCHIVED",
        base.url(),
        true,
        false,
        true,
        activeArchive.reason(),
        activeArchive.archivedAt(),
        eval.rawBucket(),
        archivedStateVersion(eval.stateVersion(), activeArchive),
        base.goalSummary(),
        "", // 已归档，不再等待行动人
        "",
        "",
        base.lastCompletedStage(),
        base.lastCompletedClient(),
        "",
        "本单已归档，可查阅历史记录",
        base.supersededByRunId(),
        "已归档",
        "done");
  }

  /**
   * 仅基于 buildInboxItem 已有轻量元数据计算确定性版本指纹（不扫描事件目录），
   * 任何新尝试、状态变更、补丁/回执更新、决定变化或调度变化都会使旧指纹失效。
   */
  private static String computeInboxStateVersion(
      String pid,
      String rid,
      JsonNode manifest,
      String rawBucket,
      String state,
      String currentStage,
      boolean canApprove,
      String approvalState,
      String decidedState,
      List<ExternalHubModels.StageView> stages,
      Bundle bundle,
      List<ExternalHubModels.DecisionView> decisionViews,
      ExternalHubModels.AutonomyView autonomy,
      AutonomyState autonomyState,
      String requestCreatedAt) {
    StringBuilder sb = new StringBuilder(512);
    appendField(sb, "v1");
    appendField(sb, pid);
    appendField(sb, rid);
    appendField(sb, rawBucket);
    appendField(sb, state);
    appendField(sb, text(manifest, "state"));
    appendField(sb, currentStage);
    appendField(sb, text(manifest, "activeAttemptId"));
    appendField(sb, text(manifest, "updatedAt"));
    appendField(sb, text(manifest, "createdAt"));
    appendField(sb, text(manifest, "parentRunId"));
    appendField(sb, Boolean.toString(canApprove));
    appendField(sb, approvalState);
    appendField(sb, decidedState);

    JsonNode manifestStages = manifest.path("stages");
    for (String stageName : STAGES) {
      JsonNode s = manifestStages.path(stageName);
      appendField(sb, stageName);
      appendField(sb, text(s, "status"));
      appendField(sb, text(s, "attemptId"));
      appendField(sb, text(s, "sessionId"));
      appendField(sb, text(s, "client"));
      appendField(sb, text(s, "model"));
      appendField(sb, text(s, "startedAt"));
      appendField(sb, text(s, "endedAt"));
      appendField(sb, s.path("exitCode").isMissingNode() || s.path("exitCode").isNull() ? "" : s.path("exitCode").asText(""));
      appendField(sb, text(s, "terminal"));
      appendField(sb, text(s, "reasonCode"));
    }
    for (ExternalHubModels.StageView sv : stages) {
      appendField(sb, sv.stage());
      appendField(sb, sv.status());
      appendField(sb, sv.attemptId());
    }

    appendField(sb, Integer.toString(manifest.path("artifacts").size()));
    for (String kind : List.of("design", "patch", "summary", "review", "receipt")) {
      ArtifactRef ref = latest(manifest, kind);
      appendField(sb, kind);
      appendField(sb, ref == null ? "" : ref.sha256());
      appendField(sb, ref == null ? "" : ref.file());
      appendField(sb, ref == null ? "" : ref.createdAt());
    }

    appendField(sb, Boolean.toString(bundle.gate().ready()));
    appendField(sb, Boolean.toString(bundle.gate().blocked()));
    appendField(sb, bundle.gate().patchSha256());
    appendField(sb, bundle.gate().reviewSha256());
    appendField(sb, Boolean.toString(bundle.review().present()));
    appendField(sb, bundle.review().verdict());
    appendField(sb, Integer.toString(bundle.review().blocking()));
    appendField(sb, bundle.review().receivedAt());

    appendField(sb, Integer.toString(decisionViews.size()));
    for (ExternalHubModels.DecisionView dv : decisionViews) {
      appendField(sb, dv.decisionId());
      appendField(sb, dv.decision());
      appendField(sb, dv.patchSha256());
      appendField(sb, dv.reviewSha256());
      appendField(sb, Boolean.toString(dv.valid()));
      appendField(sb, dv.createdAt());
    }

    appendField(sb, Boolean.toString(autonomy.present()));
    appendField(sb, autonomy.status());
    appendField(sb, autonomy.waitingOn());
    appendField(sb, autonomy.currentStage());
    appendField(sb, autonomy.action());
    appendField(sb, autonomy.reasonCode());
    appendField(sb, autonomy.updatedAt());
    appendField(sb, autonomyState.lastPatchSha256());
    appendField(sb, autonomyState.lastRequestCreatedAt());
    appendField(sb, autonomyState.pauseId());
    appendField(sb, requestCreatedAt);

    return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void appendField(StringBuilder sb, String value) {
    String s = value == null ? "" : value;
    sb.append(s.length()).append(':').append(s).append('\n');
  }

  private ExternalHubModels.ProjectView findProjectView(String pid) {
    try {
      JsonNode n = readJson(safeResolve("projects", pid + ".json"));
      return new ExternalHubModels.ProjectView(pid, text(n, "name"), text(n, "externalId"));
    } catch (RuntimeException ignored) {
      return new ExternalHubModels.ProjectView(pid, pid, "");
    }
  }

  private String readAutonomyRequestCreatedAt(String pid, String rid) {
    if (root == null) {
      return "";
    }
    try {
      Path reqPath = safeResolve("autonomy", "requests", pid, rid + ".json");
      JsonNode n = readJson(reqPath);
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        return "";
      }
      return text(n, "createdAt");
    } catch (RuntimeException ignored) {
      return "";
    }
  }

  private static String normalizeArchiveReason(String raw) {
    if (raw == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写归档原因");
    }
    StringBuilder cleaned = new StringBuilder(raw.length());
    boolean inBreak = false;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '\r' || c == '\n' || c == '\t') {
        if (!inBreak) {
          cleaned.append(' ');
          inBreak = true;
        }
      } else if (Character.isISOControl(c)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "归档原因包含非法控制字符");
      } else {
        cleaned.append(c);
        inBreak = false;
      }
    }
    String normalized = cleaned.toString().trim();
    if (normalized.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "归档原因不能为空");
    }
    if (normalized.length() > MAX_ARCHIVE_REASON_LENGTH) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "归档原因不能超过 " + MAX_ARCHIVE_REASON_LENGTH + " 字");
    }
    return normalized;
  }

  /** 单张已停机的异常工单归档：项目+工单双重绑定、乐观锁校验、独立原子落盘。 */
  public ExternalHubModels.InboxItem archiveInboxItem(
      String pid, String rid, ExternalHubModels.ArchiveRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少归档请求内容");
    }
    String reason = normalizeArchiveReason(req.reason());
    String expectedVersion = req.stateVersion() == null ? "" : req.stateVersion().trim();
    if (expectedVersion.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工单状态版本，请刷新页面后重试");
    }

    return archiveStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
          if (!eval.stateVersion().equals(expectedVersion)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          if (!eval.eligibleForArchive()) {
            if ("pending_approval".equals(eval.rawBucket()) || eval.baseItem().canApprove()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "待审批工单不允许归档");
            }
            if (!eval.decidedState().isEmpty()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "已有有效审批决定的工单不允许归档");
            }
            if ("running".equals(eval.rawBucket()) || eval.activeOrQueued()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "正在运行或排队中的工单不允许归档");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "仅允许归档已停止的异常或待处理工单");
          }

          Optional<ExternalInboxArchiveStore.ArchiveRecord> existing =
              archiveStore.readForWrite(pid, rid);
          if (existing.isPresent() && isValidArchive(eval, existing.get())) {
            if (reason.equals(existing.get().reason())) {
              return applyArchiveToItem(eval, existing.get());
            }
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单已归档，请刷新页面后重试");
          }
          ExternalInboxArchiveStore.ArchiveRecord record =
              new ExternalInboxArchiveStore.ArchiveRecord(
                  1,
                  pid,
                  rid,
                  eval.stateVersion(),
                  eval.rawBucket(),
                  eval.baseItem().state(),
                  reason,
                  Instant.now().toString());
          ExternalInboxArchiveStore.ArchiveRecord saved = archiveStore.write(record);
          return applyArchiveToItem(eval, saved);
        });
  }

  /** 单张已归档工单恢复：仅移除独立归档标记，不重试、不调度、不改原始记录。 */
  public ExternalHubModels.InboxItem unarchiveInboxItem(
      String pid, String rid, ExternalHubModels.UnarchiveRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少恢复请求内容");
    }
    String expectedVersion = req.stateVersion() == null ? "" : req.stateVersion().trim();
    if (expectedVersion.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工单状态版本，请刷新页面后重试");
    }

    return archiveStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
          Optional<ExternalInboxArchiveStore.ArchiveRecord> existing =
              archiveStore.readForWrite(pid, rid);
          if (existing.isEmpty() || !isValidArchive(eval, existing.get())) {
            if (!eval.eligibleForArchive()) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "当前工单未处于可恢复的已归档状态");
            }
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          String currentArchiveVersion = archivedStateVersion(eval.stateVersion(), existing.get());
          if (!currentArchiveVersion.equals(expectedVersion)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          archiveStore.delete(pid, rid);
          return applyArchiveToItem(eval, null);
        });
  }

  private static int bucketRank(String bucket) {
    return switch (bucket == null ? "" : bucket) {
      case "pending_approval" -> 0;
      case "running" -> 1;
      case "attention" -> 2;
      default -> 3;
    };
  }

  private static String inboxSortTime(ExternalHubModels.InboxItem item) {
    if (item.updatedAt() != null && !item.updatedAt().isBlank()) {
      return item.updatedAt();
    }
    return item.createdAt() == null ? "" : item.createdAt();
  }

  private static ExternalHubModels.DecisionView latestValidDecision(
      List<ExternalHubModels.DecisionView> decisionViews) {
    ExternalHubModels.DecisionView best = null;
    for (ExternalHubModels.DecisionView d : decisionViews) {
      if (!d.valid()) {
        continue;
      }
      if ("approve".equals(d.decision()) || "reject".equals(d.decision())) {
        best = d;
      }
    }
    return best;
  }

  private static String buildApprovalSummary(ExternalHubModels.DecisionView decided) {
    if (decided == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    sb.append("approve".equals(decided.decision()) ? "已同意" : "已驳回");
    if (decided.patchSha256() != null && !decided.patchSha256().isBlank()) {
      sb.append(" · 补丁 ").append(shortSha(decided.patchSha256()));
    }
    if (decided.reviewSha256() != null && !decided.reviewSha256().isBlank()) {
      sb.append(" · 复核 ").append(shortSha(decided.reviewSha256()));
    }
    if (decided.note() != null && !decided.note().isBlank()) {
      String note = decided.note().trim();
      if (note.length() > 60) {
        note = note.substring(0, 58) + "…";
      }
      sb.append(" · 意见：").append(note);
    }
    return sb.toString();
  }

  private static String shortDisplayFile(String repoPath) {
    if (repoPath == null || repoPath.isBlank()) {
      return "";
    }
    String s = repoPath.replace('\\', '/').trim();
    int idx = s.lastIndexOf('/');
    String base = idx >= 0 && idx + 1 < s.length() ? s.substring(idx + 1) : s;
    return base.length() > 48 ? base.substring(0, 45) + "…" : base;
  }

  private static String buildPatchSummary(Bundle bundle) {
    String patchSha = bundle.gate().patchSha256();
    if (patchSha == null || patchSha.isBlank()) {
      return "";
    }
    List<String> names = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (String p : bundle.sampleFiles()) {
      String shortName = shortDisplayFile(p);
      if (!shortName.isEmpty() && seen.add(shortName)) {
        names.add(shortName);
      }
    }
    String filesText = "";
    if (!names.isEmpty()) {
      filesText = String.join("、", names);
      if (bundle.files() > names.size()) {
        filesText += " 等 " + bundle.files() + " 个文件";
      }
    }
    String label = bundle.patchLabel() == null ? "" : bundle.patchLabel().trim();
    boolean genericLabel =
        label.isEmpty()
            || "开发补丁".equals(label)
            || "补丁".equals(label)
            || "patch".equalsIgnoreCase(label)
            || "diff".equalsIgnoreCase(label)
            || "git diff".equalsIgnoreCase(label);
    if (!genericLabel && !filesText.isEmpty()) {
      return label + " · " + filesText;
    }
    if (!filesText.isEmpty()) {
      return filesText;
    }
    if (!genericLabel) {
      return label;
    }
    return "补丁 " + shortSha(patchSha);
  }

  private static String buildChangeStat(Bundle bundle) {
    String patchSha = bundle.gate().patchSha256();
    if (patchSha == null || patchSha.isBlank()) {
      return "";
    }
    return bundle.files()
        + " 个文件 · +"
        + bundle.adds()
        + " / −"
        + bundle.dels()
        + (bundle.truncated() ? "（差异已截断）" : "");
  }

  private static ExternalHubModels.RunSummary summary(String pid, String rid, JsonNode m) {
    return summary(pid, rid, m, text(m, "state"), text(m, "currentStage"));
  }

  private static ExternalHubModels.RunSummary summary(
      String pid, String rid, JsonNode m, String state, String stage) {
    return new ExternalHubModels.RunSummary(
        pid,
        rid,
        text(m, "title"),
        state,
        stage,
        text(m, "createdAt"),
        text(m, "updatedAt"),
        text(m, "parentRunId"));
  }

  // ---------- 详情 ----------

  private record Bundle(
      ExternalHubModels.Gate gate,
      ExternalHubModels.ReviewView review,
      List<ExternalHubModels.DiffLine> diff,
      int files,
      int adds,
      int dels,
      boolean truncated,
      List<String> sampleFiles,
      String patchLabel) {}

  private record ArtifactRef(String kind, String sha256, String file, String stage, String label, long bytes, String createdAt) {}

  private static ArtifactRef latest(JsonNode manifest, String kind) {
    ArtifactRef best = null;
    for (JsonNode a : manifest.path("artifacts")) {
      if (!kind.equals(text(a, "kind"))) {
        continue;
      }
      ArtifactRef ref =
          new ArtifactRef(
              kind,
              text(a, "sha256"),
              text(a, "file"),
              text(a, "stage"),
              text(a, "label"),
              a.path("bytes").asLong(0),
              text(a, "createdAt"));
      if (best == null || ref.createdAt().compareTo(best.createdAt()) >= 0) {
        best = ref;
      }
    }
    return best;
  }

  private static boolean isExactInt(JsonNode parent, String field) {
    JsonNode v = parent.path(field);
    return v.isIntegralNumber() && v.canConvertToInt();
  }

  private static int exactInt(JsonNode parent, String field, int fallback) {
    JsonNode v = parent.path(field);
    return v.isIntegralNumber() && v.canConvertToInt() ? v.intValue() : fallback;
  }

  private Bundle review(Path runDir, JsonNode manifest) {
    return review(runDir, manifest, null, false, false);
  }

  private Bundle review(
      Path runDir, JsonNode manifest, List<ExternalHubModels.EventView> loadedEvents) {
    return review(runDir, manifest, loadedEvents, true, false);
  }

  /** 放行只依据回执产物与补丁真实字节；只读时间线导入事件不能伪造放行。 */
  private Bundle review(
      Path runDir,
      JsonNode manifest,
      List<ExternalHubModels.EventView> loadedEvents,
      boolean includeDiffLines,
      boolean allowPatchCache) {
    List<String> problems = new ArrayList<>();
    List<ExternalHubModels.DiffLine> diff = List.of();
    List<String> sampleFiles = List.of();
    String patchSha = "";
    String patchLabel = "";
    Path verifiedPatchPath = null;
    String patchTextForCoverage = null;
    int files = 0;
    int adds = 0;
    int dels = 0;
    boolean truncated = false;

    ArtifactRef patch = latest(manifest, "patch");
    if (patch == null) {
      problems.add("缺少补丁产物");
    } else if (!ARTIFACT_FILE.matcher(patch.file()).matches()
        || patch.sha256().isBlank()
        || !patch.file().equalsIgnoreCase(patch.sha256() + ".diff")) {
      problems.add("补丁文件名非法");
    } else {
      patchLabel = patch.label() == null ? "" : patch.label();
      try {
        Path patchPath = safeChild(safeChild(runDir, "artifacts"), patch.file());
        verifiedPatchPath = patchPath;
        if (includeDiffLines) {
          byte[] bytes = readBytes(patchPath);
          patchSha = sha256(bytes);
          if (!patch.sha256().equalsIgnoreCase(patchSha)) {
            problems.add("清单登记的补丁摘要与实际字节不一致");
          }
          String patchText = new String(bytes, StandardCharsets.UTF_8);
          patchTextForCoverage = patchText;
          ExternalDiffParser.Parsed parsed =
              ExternalDiffParser.parseAll(patchText, maxDiffLines);
          diff = parsed.lines();
          files = parsed.files();
          adds = parsed.adds();
          dels = parsed.dels();
          truncated = parsed.truncated();
          List<String> extracted = new ArrayList<>();
          for (ExternalHubModels.DiffLine dl : diff) {
            if ("meta".equals(dl.kind()) && dl.text() != null && dl.text().startsWith("diff --git ")) {
              String name = ExternalDiffParser.extractFileName(dl.text());
              if (!name.isEmpty()) {
                extracted.add(name);
                if (extracted.size() >= 3) {
                  break;
                }
              }
            }
          }
          sampleFiles = List.copyOf(extracted);
        } else {
          PatchStat stat = null;
          String cacheKey = null;
          if (allowPatchCache) {
            try {
              BasicFileAttributes at =
                  Files.readAttributes(patchPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
              if (at.isRegularFile() && at.size() <= maxFileBytes) {
                cacheKey =
                    patchPath
                        + ":"
                        + at.size()
                        + ":"
                        + at.lastModifiedTime().toMillis()
                        + ":"
                        + maxDiffLines;
                stat = patchStatCache.get(cacheKey);
              }
            } catch (IOException ignored) {
              stat = null;
            }
          }
          if (stat == null) {
            byte[] bytes = readBytes(patchPath);
            String computedSha = sha256(bytes);
            String patchText = new String(bytes, StandardCharsets.UTF_8);
            patchTextForCoverage = patchText;
            ExternalDiffParser.Summary sum =
                ExternalDiffParser.summarize(patchText, maxDiffLines);
            stat =
                new PatchStat(
                    computedSha,
                    sum.files(),
                    sum.adds(),
                    sum.dels(),
                    sum.truncated(),
                    sum.sampleFiles());
            if (allowPatchCache && cacheKey != null) {
              if (patchStatCache.size() >= 1000) {
                patchStatCache.clear();
              }
              patchStatCache.put(cacheKey, stat);
            }
          }
          patchSha = stat.sha256();
          if (!patch.sha256().equalsIgnoreCase(patchSha)) {
            problems.add("清单登记的补丁摘要与实际字节不一致");
          }
          files = stat.files();
          adds = stat.adds();
          dels = stat.dels();
          truncated = stat.truncated();
          sampleFiles = stat.sampleFiles();
        }
        if (truncated) {
          problems.add("差异过长已截断，需人工查看完整补丁后再审批");
        }
      } catch (ResponseStatusException e) {
        problems.add("补丁产物不可读");
      }
    }

    ExternalHubModels.ReviewView review =
        new ExternalHubModels.ReviewView(false, "", "", "", "", "", 0, 0, 0, 0, 0, "", "", "", "");
    String reviewSha = "";
    boolean blocked = false;
    ArtifactRef rec = latest(manifest, "receipt");
    if (rec == null) {
      problems.add("缺少独立复核回执");
    } else if (!ARTIFACT_FILE.matcher(rec.file()).matches()
        || rec.sha256().isBlank()
        || !rec.file().equalsIgnoreCase(rec.sha256() + ".json")) {
      problems.add("回执文件名非法");
    } else if (!"review".equals(rec.stage())) {
      problems.add("回执未登记在复核阶段");
    } else {
      try {
        byte[] bytes = readBytes(safeChild(safeChild(runDir, "artifacts"), rec.file()));
        String actualReviewSha = sha256(bytes);
        boolean receiptDigestOk = rec.sha256().equalsIgnoreCase(actualReviewSha);
        if (!receiptDigestOk) {
          problems.add("清单登记的回执摘要与实际字节不一致");
        }
        JsonNode n = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        String claimed = text(n, "patchSha256");
        boolean validClaimed = claimed.matches("^[a-f0-9]{64}$");
        if (patchSha.isBlank()) {
          if (!validClaimed) {
            problems.add("回执 patchSha256 非完整摘要");
          }
          problems.add("无法核对补丁摘要");
        } else if (!validClaimed) {
          problems.add("回执 patchSha256 非完整摘要，无法核对当前补丁，需重新复核");
        } else if (!claimed.equals(patchSha)) {
          problems.add(
              "最新独立复核回执对应另一份补丁 "
                  + claimed.substring(0, 12)
                  + "，当前补丁 "
                  + patchSha.substring(0, 12)
                  + " 需重新复核");
        } else if (receiptDigestOk) {
          // 此分支已保证回执 patchSha256 与当前补丁一致，后续 attemptId 与 coverage 校验不会命中旧补丁回执
          reviewSha = actualReviewSha;
          String verdict = text(n, "verdict");
          String source = text(n, "source");
          String sessionId = text(n, "sessionId");
          String runtime = text(n, "runtime");
          String model = text(n, "model");
          String status = text(n, "status");
          boolean schedulerReceipt = "scheduler-review".equals(source);
          boolean nativeReceipt = "native-review".equals(source);
          boolean claudeNative = nativeReceipt && "CLAUDE_CODE".equals(runtime);
          boolean agyNative = nativeReceipt && "ANTIGRAVITY".equals(runtime);
          boolean codexNative = nativeReceipt && "CODEX_CLI".equals(runtime);
          boolean strictNative = claudeNative || codexNative;
          if (codexNative) {
            boolean verified = false;
            try {
              // 列表可能使用补丁统计缓存，授权时始终核对当前文件的真实字节。
              if (verifiedPatchPath != null && patch != null) {
                String actualPatchSha = sha256(readBytes(verifiedPatchPath));
                verified = actualPatchSha.equals(patchSha)
                    && actualPatchSha.equals(patch.sha256())
                    && CodexReviewEvidence.verifies(
                        manifest, n, bytes, actualPatchSha, actualReviewSha);
              }
            } catch (RuntimeException ignored) {
              verified = false;
            }
            if (!verified) {
              problems.add("Codex 独立复核未获当前补丁授权，或原生证据与清单、回执不一致");
            }
          }
          int turns = strictNative ? exactInt(n, "turns", -1) : n.path("turns").asInt(-1);
          int tools = strictNative ? exactInt(n, "tools", -1) : n.path("tools").asInt(-1);
          int denied = strictNative ? exactInt(n, "denied", -1) : n.path("denied").asInt(-1);
          int exitCode = strictNative ? exactInt(n, "exitCode", -1) : n.path("exitCode").asInt(-1);
          int blocking = strictNative ? exactInt(n, "blocking", -1) : n.path("blocking").asInt(0);
          review =
              new ExternalHubModels.ReviewView(
                  true,
                  verdict,
                  claimed,
                  model,
                  sessionId,
                  runtime,
                  turns,
                  tools,
                  denied,
                  exitCode,
                  blocking,
                  sanitizePublicText(text(n, "body")),
                  reviewSha,
                  text(n, "receivedAt"),
                  source);
          // Claude 和 Codex 仅接受本机原生复核，保留原有调度导入规则。
          if (!schedulerReceipt && !nativeReceipt) {
            problems.add("回执来源不可信");
          }
          if (schedulerReceipt && !"ANTIGRAVITY".equals(runtime)) {
            problems.add("调度导入回执 runtime 非 ANTIGRAVITY");
          }
          if (nativeReceipt && !agyNative && !strictNative) {
            problems.add("本机回执 runtime 不受信任");
          }
          if (!UUID_RE.matcher(sessionId).matches()) {
            problems.add("回执 sessionId 非 UUID");
          }
          if (model.isBlank()) {
            problems.add("回执缺少 model");
          }
          if (!"SUCCESS".equals(status)) {
            problems.add("回执 status 非 SUCCESS");
          }
          if (turns != 1) {
            problems.add("回执 turns 非 1");
          }
          if (tools != 0) {
            problems.add("回执 tools 非 0");
          }
          if (denied != 0) {
            problems.add("回执 denied 非 0");
          }
          if (exitCode != 0) {
            problems.add("回执 execution.exitCode 非 0");
          }
          String receiptPid = text(n, "projectId");
          String receiptRid = text(n, "runId");
          String manifestPidAll = text(manifest, "projectId");
          String manifestRidAll = text(manifest, "runId");
          if ((!receiptPid.isBlank() && !manifestPidAll.isBlank() && !manifestPidAll.equals(receiptPid))
              || (!receiptRid.isBlank() && !manifestRidAll.isBlank() && !manifestRidAll.equals(receiptRid))) {
            problems.add("回执归属项目或工单与当前清单错配（HANDOFF_MISMATCH）");
          }
          if (nativeReceipt) {
            // 严格原生回执额外绑定项目、run、attempt、指定模型和独立会话。
            JsonNode rs = manifest.path("stages").path("review");
            String expectedClient = codexNative ? "codex" : (claudeNative ? "claude" : "agy");
            if (!"done".equals(text(rs, "status"))) {
              problems.add("清单复核阶段未完成");
            }
            if (!expectedClient.equals(text(rs, "client"))) {
              problems.add("清单复核阶段客户端非 " + expectedClient);
            }
            if (sessionId.isBlank() || !sessionId.equals(text(rs, "sessionId"))) {
              problems.add("回执会话与清单复核阶段不一致");
            }
            if (model.isBlank() || !model.equals(text(rs, "model"))) {
              problems.add("回执模型与清单复核阶段不一致");
            }
            if (rs.path("exitCode").asInt(-1) != 0) {
              problems.add("清单复核阶段退出码非 0");
            }
            if (!"result".equals(text(rs, "terminal"))) {
              problems.add("清单复核阶段终态非 result");
            }
            if (agyNative) {
              String agyAttemptId = text(n, "attemptId");
              String stageAttemptId = text(rs, "attemptId");
              if (!agyAttemptId.isBlank()
                  && !stageAttemptId.isBlank()
                  && !agyAttemptId.equals(stageAttemptId)) {
                problems.add("复核回执 attemptId 与本轮清单不一致（HANDOFF_MISMATCH）");
              }
              if (!sessionId.isBlank()) {
                for (String earlier : List.of("design", "develop")) {
                  String earlierSession = text(manifest.path("stages").path(earlier), "sessionId");
                  if (!earlierSession.isBlank() && sessionId.equals(earlierSession)) {
                    problems.add("复核复用了本任务" + earlier + "会话（HANDOFF_MISMATCH）");
                  }
                }
              }
            }
            if (strictNative) {
              String label = codexNative ? "Codex" : "Claude";
              String attemptId = text(n, "attemptId");
              if (!expectedClient.equals(text(n, "agent"))) {
                problems.add(label + " 回执 agent 非 " + expectedClient);
              }
              if (text(manifest, "projectId").isBlank()
                  || !text(manifest, "projectId").equals(text(n, "projectId"))
                  || text(manifest, "runId").isBlank()
                  || !text(manifest, "runId").equals(text(n, "runId"))) {
                problems.add(label + " 回执未绑定当前项目与 run");
              }
              if (!UUID_RE.matcher(attemptId).matches()
                  || !attemptId.equals(text(rs, "attemptId"))) {
                problems.add(label + " 回执 attempt 与本轮清单不一致");
              }
              String requestedModel = text(n, "requestedModel");
              if (requestedModel.isBlank() || !requestedModel.equals(model)) {
                problems.add(label + " 回执真实模型与显式请求模型不一致");
              }
              if (!isExactInt(n, "blocking") || blocking < 0) {
                problems.add(label + " 回执缺少真实阻断项计数");
              }
              if (!isExactInt(rs, "exitCode")) {
                problems.add("清单复核阶段退出码非真实整数");
              }
              if (!sessionId.isBlank()) {
                Set<String> reusedStages = new java.util.LinkedHashSet<>();
                for (String earlier : List.of("design", "develop")) {
                  String earlierSession = text(manifest.path("stages").path(earlier), "sessionId");
                  if (sessionId.equals(earlierSession)
                      || (codexNative && sessionId.equalsIgnoreCase(earlierSession))) {
                    reusedStages.add(earlier);
                  }
                }
                if (reusedStages.isEmpty()) {
                  String manifestPid = text(manifest, "projectId");
                  String manifestRid = text(manifest, "runId");
                  List<ExternalHubModels.EventView> history =
                      loadedEvents != null
                          ? loadedEvents
                          : (!manifestPid.isBlank() && !manifestRid.isBlank()
                              ? events(runDir, manifestPid, manifestRid)
                              : List.of());
                  for (ExternalHubModels.EventView ev : history) {
                    String evStage = stageOf(ev);
                    if (("design".equals(evStage) || "develop".equals(evStage))
                        && (sessionId.equals(ev.sessionId())
                            || (codexNative && sessionId.equalsIgnoreCase(ev.sessionId())))) {
                      reusedStages.add(evStage);
                    }
                  }
                }
                for (String earlier : reusedStages) {
                  problems.add(label + " 复核复用了本任务" + earlier + "会话");
                }
              }
            }
          }
          JsonNode cov = n.path("coverage");
          if (!cov.isMissingNode() && !cov.isNull()) {
            String covScope = text(cov, "scope");
            int covParts = exactInt(cov, "parts", -1);
            JsonNode partArr = cov.path("partSha256");
            List<String> partShas = new ArrayList<>();
            boolean covShapeOk =
                "FULL_PATCH".equals(covScope)
                    && covParts >= 2
                    && covParts <= 8
                    && partArr.isArray()
                    && partArr.size() == covParts;
            if (covShapeOk) {
              for (JsonNode ps : partArr) {
                String s = ps == null ? "" : ps.asText("");
                if (!s.matches("^[a-f0-9]{64}$")) {
                  covShapeOk = false;
                  break;
                }
                partShas.add(s);
              }
            }
            if (!covShapeOk) {
              problems.add("分片复核覆盖清单不完整或格式非法（CHUNK_MISSING）");
            } else {
              String covPatchText = patchTextForCoverage;
              if (covPatchText == null && verifiedPatchPath != null) {
                try {
                  covPatchText = new String(readBytes(verifiedPatchPath), StandardCharsets.UTF_8);
                } catch (ResponseStatusException ignored) {
                  covPatchText = null;
                }
              }
              if (covPatchText == null || !verifySplitCoverageAgainstPatch(covPatchText, partShas)) {
                problems.add("分片复核覆盖与实际完整补丁不匹配或存在缺片（CHUNK_MISSING）");
              }
            }
          } else if (!patchSha.isBlank()) {
            List<ExternalHubModels.EventView> evList = loadedEvents;
            if (evList == null) {
              String mPid = text(manifest, "projectId");
              String mRid = text(manifest, "runId");
              evList = !mPid.isBlank() && !mRid.isBlank() ? events(runDir, mPid, mRid) : List.of();
            }
            if (hasSplitPartEvent(evList, patchSha)) {
              problems.add("检测到该补丁的分片复核记录，但回执缺少完整分片覆盖清单（CHUNK_MISSING）");
            }
          }
          if (!"PASS".equals(verdict)) {
            blocked = true;
            problems.add("复核结论为 " + (verdict.isBlank() ? "未知" : verdict));
          }
          if (blocking > 0) {
            blocked = true;
            problems.add("存在阻断项 " + blocking + " 条");
          }
        }
      } catch (IOException | ResponseStatusException e) {
        problems.add("回执产物不可读");
      }
    }
    String active = text(manifest, "activeAttemptId");
    if (!active.isBlank()) {
      problems.add("仍有进行中的尝试 " + active + "，尚未定稿");
    }
    // 只认 CLI 登记回执后写出的 awaiting_user：普通导入事件不能当审批凭证，新摘要到位前不准审批。
    if (!"awaiting_user".equals(text(manifest, "state"))) {
      problems.add("清单未处于待用户审批状态");
    }

    boolean ready = problems.isEmpty() && !blocked && !patchSha.isBlank() && !reviewSha.isBlank();
    String summary =
        "补丁 "
            + (patchSha.isBlank() ? "无" : patchSha.substring(0, 12))
            + " · 文件 "
            + files
            + " · +"
            + adds
            + " −"
            + dels
            + " · 评审 "
            + (review.present() ? review.verdict() : "无")
            + " · 阻断 "
            + review.blocking()
            + (truncated ? " · 差异已截断" : "");
    return new Bundle(
        new ExternalHubModels.Gate(ready, blocked, patchSha, reviewSha, summary, problems),
        review,
        diff,
        files,
        adds,
        dels,
        truncated,
        sampleFiles,
        patchLabel);
  }

  private static String decisionState(List<ExternalHubModels.DecisionView> decisionViews) {
    String state = "";
    for (ExternalHubModels.DecisionView d : decisionViews) {
      if (!d.valid()) {
        continue;
      }
      if ("approve".equals(d.decision())) {
        state = "approved";
      } else if ("reject".equals(d.decision())) {
        state = "rejected";
      }
    }
    return state;
  }

  /** 尊重明确的人工拒绝：任一历史或当前 reject 决定（或清单 rejected 状态）均视作人工终结。 */
  static boolean hasExplicitHumanRejection(
      JsonNode manifest, List<ExternalHubModels.DecisionView> decisionViews) {
    if (manifest != null && "rejected".equalsIgnoreCase(text(manifest, "state"))) {
      return true;
    }
    if (decisionViews != null) {
      for (ExternalHubModels.DecisionView d : decisionViews) {
        if (d != null && "reject".equals(d.decision())) {
          return true;
        }
      }
    }
    return false;
  }

  /** 按 diff --git 完整文件边界顺序校验分片 SHA-256 列表是否无损、无缺片覆盖整份实际补丁。 */
  static boolean verifySplitCoverageAgainstPatch(String patchText, List<String> partShas) {
    if (patchText == null || patchText.isEmpty() || partShas == null || partShas.size() < 2) {
      return false;
    }
    List<Integer> starts = new ArrayList<>();
    if (patchText.startsWith("diff --git ")) {
      starts.add(0);
    }
    int found = patchText.indexOf("\ndiff --git ");
    while (found >= 0) {
      starts.add(found + 1);
      found = patchText.indexOf("\ndiff --git ", found + 1);
    }
    if (starts.isEmpty()) {
      return false;
    }
    List<String> units = new ArrayList<>(starts.size());
    for (int i = 0; i < starts.size(); i++) {
      int from = i == 0 ? 0 : starts.get(i);
      int to = i + 1 < starts.size() ? starts.get(i + 1) : patchText.length();
      units.add(patchText.substring(from, to));
    }
    int unitIdx = 0;
    for (String expectedSha : partShas) {
      StringBuilder buf = new StringBuilder();
      boolean matched = false;
      while (unitIdx < units.size()) {
        buf.append(units.get(unitIdx));
        unitIdx += 1;
        String computed = sha256(buf.toString().getBytes(StandardCharsets.UTF_8));
        if (computed.equals(expectedSha)) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        return false;
      }
    }
    return unitIdx == units.size();
  }

  /** 提取复核正文中的 BLOCK 阻断项，计算稳定指纹并相对上一轮区分 NEW / LEGACY。 */
  static List<ExternalHubModels.BlockerItem> extractBlockers(
      String body, List<String> diffFiles, Set<String> prevBlockerKeys) {
    if (body == null || body.isBlank()) {
      return List.of();
    }
    List<String> files = diffFiles == null ? List.of() : diffFiles;
    List<ExternalHubModels.BlockerItem> out = new ArrayList<>();
    Set<String> seenKeys = new LinkedHashSet<>();
    for (String rawLine : body.split("\\r?\\n")) {
      var m = BLOCKER_LINE.matcher(rawLine.trim());
      if (!m.matches()) {
        continue;
      }
      String text = sanitizePublicText(m.group(1)).trim();
      if (text.isEmpty()) {
        continue;
      }
      String filePath = inferBlockerFilePath(text, files);
      String key = computeBlockerKey(filePath, text);
      if (!seenKeys.add(key)) {
        continue;
      }
      String origin = prevBlockerKeys != null && prevBlockerKeys.contains(key) ? "LEGACY" : "NEW";
      out.add(new ExternalHubModels.BlockerItem(key, origin, filePath, text));
    }
    return List.copyOf(out);
  }

  private static String inferBlockerFilePath(String blockerText, List<String> diffFiles) {
    String bestFull = "";
    if (diffFiles != null) {
      for (String f : diffFiles) {
        if (f != null && !f.isBlank() && blockerText.contains(f) && f.length() > bestFull.length()) {
          bestFull = f;
        }
      }
      if (!bestFull.isEmpty()) {
        return bestFull;
      }
      for (String f : diffFiles) {
        if (f == null || f.isBlank()) {
          continue;
        }
        String base = shortDisplayFile(f);
        if (!base.isEmpty() && !base.endsWith("…") && blockerText.contains(base)) {
          return f;
        }
      }
    }
    var m = CODE_PATH_TOKEN.matcher(blockerText);
    if (m.find()) {
      String token = m.group(1);
      if (diffFiles != null) {
        for (String f : diffFiles) {
          if (f != null && (f.equals(token) || f.endsWith("/" + token))) {
            return f;
          }
        }
      }
      return token;
    }
    return "";
  }

  private static String computeBlockerKey(String filePath, String text) {
    String stripped = BLOCKER_LINE_NUM_NOISE.matcher(text == null ? "" : text).replaceAll(" ");
    String normalized =
        stripped
            .toLowerCase()
            .replaceAll("[`\"'“”‘’()\\[\\]{}<>《》【】,:;，。；：!?！？]+", " ")
            .replaceAll("\\s+", " ")
            .trim();
    if (normalized.length() > 160) {
      normalized = normalized.substring(0, 160);
    }
    String fp = filePath == null ? "" : filePath.trim().toLowerCase();
    String full = sha256((fp + "|" + normalized).getBytes(StandardCharsets.UTF_8));
    return full.substring(0, 16);
  }

  private List<ExternalHubModels.DecisionView> decisions(
      String pid, String rid, String patchSha, String reviewSha, boolean ready) {
    List<ExternalHubModels.DecisionView> out = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeResolve("decisions", pid, rid);
    } catch (ResponseStatusException e) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath)) {
      for (Path f : ds) {
        if (!DECISION_FILE.matcher(f.getFileName().toString()).matches()) {
          continue;
        }
        try {
          JsonNode n = readJson(f);
          if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
            continue; // 不读取其它项目或同名运行的决定
          }
          String ps = text(n, "patchSha256");
          String rs = text(n, "reviewSha256");
          boolean valid = ready && ps.equals(patchSha) && rs.equals(reviewSha);
          out.add(
              new ExternalHubModels.DecisionView(
                  text(n, "decisionId"),
                  text(n, "decision"),
                  text(n, "note"),
                  ps,
                  rs,
                  text(n, "createdAt"),
                  valid));
        } catch (RuntimeException ignored) {
          // 忽略损坏的决定文件
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.DecisionView::createdAt));
    return out;
  }

  private List<ExternalHubModels.EventView> events(Path runDir, String pid, String rid) {
    return loadEventsWithMeta(runDir, pid, rid).events();
  }

  private static boolean hasSplitPartEvent(
      List<ExternalHubModels.EventView> eventList, String patchSha) {
    if (eventList == null || patchSha == null || patchSha.isBlank()) return false;
    String splitPrefix = "review-part|" + patchSha + "|";
    for (ExternalHubModels.EventView ev : eventList) {
      if (ev != null && ev.source() != null && ev.source().startsWith(splitPrefix)) {
        return true;
      }
    }
    return false;
  }

  static String previewEventId(ExternalHubModels.EventView e) {
    if (e.eventId() != null && e.eventId().matches("[a-f0-9]{32}")) return e.eventId();
    // 非标准或无 ID 的历史事件仍沿用详情去重依据，不能把会在重启后重排的 seq 当作固定身份。
    return "event-" + sha256(dedupKeyOf(e).getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static String dedupKeyOf(ExternalHubModels.EventView e) {
    return e.eventId() == null || e.eventId().isBlank()
        ? ("k:"
            + e.time()
            + "\n"
            + e.type()
            + "\n"
            + e.sessionId()
            + "\n"
            + e.attemptId()
            + "\n"
            + e.title())
        : ("id:" + e.eventId());
  }

  private static ExternalHubModels.EventView withSeq(ExternalHubModels.EventView e, long seq) {
    if (e.seq() == seq) {
      return e;
    }
    return new ExternalHubModels.EventView(
        e.eventId(),
        e.time(),
        e.agent(),
        e.stage(),
        e.attemptId(),
        e.type(),
        e.title(),
        e.body(),
        e.model(),
        e.tokens(),
        e.sessionId(),
        e.nativeSession(),
        e.provenance(),
        e.source(),
        e.nativeId(),
        e.reasonCode(),
        seq);
  }

  private EventLoadResult loadEventsWithMeta(Path runDir, String pid, String rid) {
    RunSeqTracker tracker = seqTrackers.computeIfAbsent(pid + "/" + rid, k -> new RunSeqTracker());
    synchronized (tracker) {
      return loadEventsWithMetaLocked(runDir, pid, rid, tracker);
    }
  }

  private EventLoadResult loadEventsWithMetaLocked(
      Path runDir, String pid, String rid, RunSeqTracker tracker) {
    Map<String, ExternalHubModels.EventView> cache =
        eventCache.computeIfAbsent(pid + "/" + rid, k -> new ConcurrentHashMap<>());
    List<ExternalHubModels.EventView> all = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeChild(runDir, "events");
    } catch (ResponseStatusException e) {
      return new EventLoadResult(List.of(), 0, 0, 0, 0, false, false, "", "", 0L, 0L, "", "", 0L, 0L, "");
    }
    if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS) || maxEvents <= 0) {
      return new EventLoadResult(List.of(), 0, 0, 0, 0, false, false, "", "", 0L, 0L, "", "", 0L, 0L, "");
    }
    int maxScan =
        maxEvents >= 200_000
            ? maxEvents
            : (int) Math.min(200_000L, Math.max(50_000L, (long) maxEvents * 10L));
    int maxDirEntries = (int) Math.min(400_000L, (long) maxScan * 2L);
    int dirEntries = 0;
    int scanned = 0;
    boolean scanCapped = false;
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath)) {
      for (Path f : ds) {
        dirEntries += 1;
        if (dirEntries > maxDirEntries) {
          scanCapped = true;
          break;
        }
        String name = f.getFileName().toString();
        if (!EVENT_FILE.matcher(name).matches()) {
          continue;
        }
        String ck;
        try {
          BasicFileAttributes at =
              Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
          if (!at.isRegularFile() || at.size() > maxFileBytes) {
            continue;
          }
          ck = name + ":" + at.size() + ":" + at.lastModifiedTime().toMillis();
        } catch (IOException e) {
          continue;
        }
        scanned += 1;
        if (scanned > maxScan) {
          scanCapped = true;
          break;
        }
        ExternalHubModels.EventView v = cache.get(ck);
        if (v == null) {
          try {
            JsonNode n = readJson(f);
            String ep = text(n, "projectId");
            String er = text(n, "runId");
            if ((!ep.isEmpty() && !ep.equals(pid)) || (!er.isEmpty() && !er.equals(rid))) {
              if (cache.size() < maxScan) {
                cache.put(ck, SKIPPED_EVENT);
              }
              continue; // 事件不属于该项目或该运行
            }
            String type = text(n, "type");
            boolean meter = isCodexMeter(n);
            if (!EVENT_TYPES.contains(type) && !meter) {
              if (cache.size() < maxScan) {
                cache.put(ck, SKIPPED_EVENT);
              }
              continue; // 未知类型与普通 usage 不展示、不计费
            }
            String sessionId = text(n, "sessionId");
            String title = sanitizePublicText(text(n, "title"));
            String body = sanitizePublicText(text(n, "body"));
            if ("tool".equals(type)) {
              // 只展示工具名，不引入原始参数
              String raw = text(n, "tool");
              title = "工具 " + (raw.isBlank() ? toolTitleName(title) : toolName(raw));
              body = "";
            } else if ("message".equals(type)) {
              body = body.length() > 4000 ? body.substring(0, 4000) : body;
            } else if (meter) {
              title = title.isBlank() ? "Codex 计量" : title;
              body = "";
            }
            v =
                new ExternalHubModels.EventView(
                    text(n, "eventId"),
                    text(n, "time"),
                    canonicalAgent(text(n, "agent")),
                    text(n, "stage"),
                    text(n, "attemptId"),
                    type,
                    title,
                    body,
                    text(n, "model"),
                    tokens(n.path("tokens")),
                    sessionId,
                    n.path("nativeSession").asBoolean(!sessionId.isEmpty()),
                    text(n, "provenance"),
                    text(n, "source"),
                    text(n, "nativeId"),
                    text(n, "reasonCode"),
                    0L);
            if (cache.size() < maxScan) {
              cache.put(ck, v);
            }
          } catch (RuntimeException e) {
            if (cache.size() < maxScan) {
              cache.put(ck, SKIPPED_EVENT);
            }
            continue;
          }
        }
        if (v == SKIPPED_EVENT) {
          continue;
        }
        all.add(v);
      }
    } catch (IOException ignored) {
      // 已读取的有效事件仍按既定排序、去重与上限返回。
    }
    all.sort(
        Comparator.comparing(ExternalHubModels.EventView::time)
            .thenComparing(ExternalHubModels.EventView::eventId));
    // 同一 eventId 只保留一条，持久列表不重复；并按首次观察顺序赋予单调 seq，确保同毫秒和迟到旧时间回执不丢。
    List<ExternalHubModels.EventView> uniq = new ArrayList<>();
    Set<String> seen = new java.util.HashSet<>();
    for (ExternalHubModels.EventView e : all) {
      String key = dedupKeyOf(e);
      if (seen.add(key)) {
        long seq = tracker.seqFor(key);
        uniq.add(withSeq(e, seq));
      }
    }
    return limitEventsWithMeta(uniq, rid, scanCapped);
  }

  private EventLoadResult limitEventsWithMeta(
      List<ExternalHubModels.EventView> uniq, String rid, boolean scanCapped) {
    String fullFromTime = "";
    String fullToTime = "";
    long fullFromSeq = 0L;
    long fullToSeq = 0L;
    for (ExternalHubModels.EventView e : uniq) {
      if (!e.time().isBlank()) {
        if (fullFromTime.isEmpty() || e.time().compareTo(fullFromTime) < 0) {
          fullFromTime = e.time();
        }
        if (fullToTime.isEmpty() || e.time().compareTo(fullToTime) > 0) {
          fullToTime = e.time();
        }
      }
      if (e.seq() > 0L) {
        if (fullFromSeq == 0L || e.seq() < fullFromSeq) {
          fullFromSeq = e.seq();
        }
        if (e.seq() > fullToSeq) {
          fullToSeq = e.seq();
        }
      }
    }
    if (uniq.size() <= maxEvents && !scanCapped) {
      return new EventLoadResult(
          uniq,
          uniq.size(),
          0,
          0,
          0,
          false,
          false,
          fullFromTime,
          fullToTime,
          fullFromSeq,
          fullToSeq,
          fullFromTime,
          fullToTime,
          fullFromSeq,
          fullToSeq,
          "");
    }
    List<Integer> core = new ArrayList<>();
    List<Integer> secondary = new ArrayList<>();
    List<Integer> ordinary = new ArrayList<>();
    for (int i = 0; i < uniq.size(); i++) {
      ExternalHubModels.EventView e = uniq.get(i);
      if (isCoreEssentialEvent(e)) {
        core.add(i);
      } else if (isSecondaryEssentialEvent(e)) {
        secondary.add(i);
      } else {
        ordinary.add(i);
      }
    }
    boolean needNotice =
        maxEvents > 1
            && (uniq.size() > maxEvents || scanCapped)
            && (core.size() + secondary.size()) < maxEvents;
    int budget = needNotice ? maxEvents - 1 : maxEvents;
    boolean[] keep = new boolean[uniq.size()];
    int remaining = budget;
    remaining -= markTail(core, keep, remaining);
    remaining -= markTail(secondary, keep, remaining);
    remaining -= markTail(ordinary, keep, remaining);

    int keptCount = budget - remaining;
    int omittedEssential =
        (core.size() + secondary.size()) - countKept(core, keep) - countKept(secondary, keep);
    int omittedOrdinary = ordinary.size() - countKept(ordinary, keep);
    int omittedTotal = uniq.size() - keptCount;
    if ((scanCapped || omittedEssential > 0 || (!needNotice && omittedTotal > 0))
        && eventsTruncated.get() != null) {
      eventsTruncated.set(Boolean.TRUE);
    }
    String noticeTime = "";
    String covFromTime = "";
    String covToTime = "";
    long covFromSeq = 0L;
    long covToSeq = 0L;
    String omitFromTime = "";
    String omitToTime = "";
    long omitFromSeq = 0L;
    long omitToSeq = 0L;
    for (int i = 0; i < uniq.size(); i++) {
      ExternalHubModels.EventView ev = uniq.get(i);
      if (keep[i]) {
        if (!ev.time().isBlank()) {
          if (covFromTime.isEmpty() || ev.time().compareTo(covFromTime) < 0) covFromTime = ev.time();
          if (covToTime.isEmpty() || ev.time().compareTo(covToTime) > 0) covToTime = ev.time();
        }
        if (ev.seq() > 0L) {
          if (covFromSeq == 0L || ev.seq() < covFromSeq) covFromSeq = ev.seq();
          if (ev.seq() > covToSeq) covToSeq = ev.seq();
        }
      } else {
        if (noticeTime.isEmpty()) {
          noticeTime = ev.time();
        }
        if (!ev.time().isBlank()) {
          if (omitFromTime.isEmpty() || ev.time().compareTo(omitFromTime) < 0) omitFromTime = ev.time();
          if (omitToTime.isEmpty() || ev.time().compareTo(omitToTime) > 0) omitToTime = ev.time();
        }
        if (ev.seq() > 0L) {
          if (omitFromSeq == 0L || ev.seq() < omitFromSeq) omitFromSeq = ev.seq();
          if (ev.seq() > omitToSeq) omitToSeq = ev.seq();
        }
      }
    }
    if (noticeTime.isEmpty() && !uniq.isEmpty()) {
      noticeTime = uniq.get(0).time();
    }
    String uncoveredRange = "";
    if (scanCapped) {
      uncoveredRange =
          "事件目录超过安全扫描上限"
              + (omittedTotal > 0 ? "且已省略 " + omittedTotal + " 条事件" : "")
              + "（部分文件未扫描，起止范围不完整）";
    } else if (omittedTotal > 0) {
      StringBuilder rb = new StringBuilder();
      if (omitFromSeq > 0L && omitToSeq > 0L) {
        rb.append("序号 #").append(omitFromSeq).append("–#").append(omitToSeq);
      }
      if (!omitFromTime.isEmpty()) {
        if (rb.length() > 0) rb.append(" · ");
        rb.append(omitFromTime);
        if (!omitToTime.isEmpty() && !omitToTime.equals(omitFromTime)) {
          rb.append(" ～ ").append(omitToTime);
        }
      }
      if (rb.length() > 0) rb.append(" · ");
      rb.append("省略 ").append(omittedTotal).append(" 条");
      uncoveredRange = rb.toString();
    }

    List<ExternalHubModels.EventView> out =
        new ArrayList<>(Math.min(maxEvents, keptCount + (needNotice ? 1 : 0)));
    for (int i = 0; i < uniq.size(); i++) {
      if (keep[i]) {
        out.add(uniq.get(i));
      }
    }
    if (needNotice) {
      String title =
          scanCapped
              ? (omittedTotal > 0
                  ? "事件列表已按上限裁剪且目录达扫描上限：有记录未显示，本页用量可能不全"
                  : "事件目录达到安全扫描上限：有记录未显示，本页用量可能不全")
              : (omittedEssential == 0
                  ? "事件列表已按上限裁剪：保留全部必要事件，省略 " + omittedOrdinary + " 条较早普通步骤"
                  : "事件列表已按上限裁剪：有记录未显示，本页用量可能不全");
      String body =
          "已扫描到 "
              + uniq.size()
              + " 条去重事件，当前上限 sayhi.hub.max-events="
              + maxEvents
              + (scanCapped ? "（目录已达安全扫描上限，未加载记录不一定是较早记录；有记录未显示，本页用量可能不全）" : "")
              + "；优先保留真实终态、复核、调度、计量、对话等必要事件"
              + (omittedOrdinary > 0 ? "，省略较早的 " + omittedOrdinary + " 条普通步骤" : "")
              + (omittedEssential > 0 ? "及 " + omittedEssential + " 条必要事件（有记录未显示，本页用量可能不全）" : "")
              + "。如需翻阅完整动作，请调大 sayhi.hub.max-events。";
      ExternalHubModels.EventView notice =
          new ExternalHubModels.EventView(
              "hub-events-limit-" + rid,
              noticeTime,
              "Hub",
              "",
              "",
              "meta",
              title,
              body,
              "",
              new ExternalHubModels.TokenView(false, 0, 0, 0, 0, 0, false, "列表超限提示无模型计量"),
              "",
              false,
              "hub",
              "hub-limit",
              "",
              "",
              0L);
      int insertAt = 0;
      if (!out.isEmpty()) {
        int pos = out.size() - 1;
        for (int i = 0; i < out.size(); i++) {
          if (out.get(i).time().compareTo(noticeTime) > 0) {
            pos = i;
            break;
          }
        }
        insertAt = Math.min(pos, out.size() - 1);
      }
      out.add(insertAt, notice);
    }
    return new EventLoadResult(
        out,
        uniq.size(),
        omittedTotal,
        omittedEssential,
        omittedOrdinary,
        true,
        scanCapped,
        fullFromTime,
        fullToTime,
        fullFromSeq,
        fullToSeq,
        covFromTime,
        covToTime,
        covFromSeq,
        covToSeq,
        uncoveredRange);
  }

  private static boolean isCoreEssentialEvent(ExternalHubModels.EventView e) {
    String type = e.type();
    return terminalEvent(e)
        || isStartEvent(e)
        || isCodexMeter(e)
        || "terminal".equals(type)
        || "review".equals(type)
        || "meta".equals(type)
        || "handoff".equals(type)
        || "usage".equals(type)
        || "hub-autonomy".equals(e.source())
        || (e.tokens() != null && e.tokens().known())
        || (e.reasonCode() != null && !e.reasonCode().isBlank());
  }

  private static boolean isSecondaryEssentialEvent(ExternalHubModels.EventView e) {
    String type = e.type();
    return "message".equals(type) || "file".equals(type);
  }

  private static int markTail(List<Integer> indices, boolean[] keep, int limit) {
    if (limit <= 0 || indices.isEmpty()) {
      return 0;
    }
    int take = Math.min(limit, indices.size());
    for (int i = indices.size() - take; i < indices.size(); i++) {
      keep[indices.get(i)] = true;
    }
    return take;
  }

  private static int countKept(List<Integer> indices, boolean[] keep) {
    int n = 0;
    for (int idx : indices) {
      if (keep[idx]) {
        n += 1;
      }
    }
    return n;
  }


  // ---------- 由真实终态推导阶段与用量（导入事件只用于展示，不作审批依据） ----------

  /** 统一归类：CLI 直调名与导入历史名映射到同一客户端。 */
  private static String canonicalAgent(String agent) {
    if (agent == null) {
      return "";
    }
    String a = agent.trim();
    switch (a.toLowerCase()) {
      case "claude":
      case "claude code":
      case "claude-code":
        return "Claude Code";
      case "mcode":
      case "minimax code":
      case "minimax-code":
        return "MiniMax Code";
      case "agy":
      case "antigravity":
        return "Antigravity";
      case "codex":
        return "Codex";
      default:
        return a;
    }
  }

  /** 只保留工具名，截断可能的原始参数。 */
  private static String toolName(String raw) {
    String s = raw == null ? "" : raw.trim();
    int cut = s.length();
    for (int i = 0; i < s.length(); i += 1) {
      char c = s.charAt(i);
      if (c == ' ' || c == '\t' || c == '(' || c == '{' || c == '[' || c == '=' || c == ':' || c == ',') {
        cut = i;
        break;
      }
    }
    s = s.substring(0, cut).trim();
    return s.length() > 64 ? s.substring(0, 64) : s;
  }

  /** 兼容“工具 1 · glob”和“工具 Read”，仍然只保留安全工具名。 */
  private static String toolTitleName(String title) {
    String s = title == null ? "" : title.trim();
    if (s.equals("工具") || s.startsWith("工具 ")) {
      s = s.substring(2).trim();
    }
    int separator = s.indexOf('·');
    if (separator >= 0) {
      s = s.substring(separator + 1).trim();
    }
    return toolName(s);
  }

  /** Codex PostModelRequest 公开计量：只有这一种 usage 放行。 */
  /** Codex 公开计量：真实 Hook 与受限导入用量（codex-meter）都只用于展示，不作审批凭证。 */
  private static boolean isCodexMeter(JsonNode n) {
    if (!"usage".equals(text(n, "type"))) {
      return false;
    }
    if (!"Codex".equals(canonicalAgent(text(n, "agent")))) {
      return false;
    }
    if (!"orchestrate".equals(text(n, "stage"))) {
      return false;
    }
    String prov = text(n, "provenance");
    String src = text(n, "source");
    if ("hook".equals(prov) && "codex-hook:PostModelRequest".equals(src)) {
      return true;
    }
    // 受限导入用量：必须带稳定 eventId；只展示，不更新阶段、不当审批凭证。
    return "import".equals(prov) && "codex-meter".equals(src) && !text(n, "eventId").isBlank();
  }

  private static boolean isCodexMeter(ExternalHubModels.EventView e) {
    if (!"usage".equals(e.type())) {
      return false;
    }
    if (!"Codex".equals(canonicalAgent(e.agent()))) {
      return false;
    }
    if (!"orchestrate".equals(e.stage())) {
      return false;
    }
    String prov = e.provenance();
    String src = e.source();
    if ("hook".equals(prov) && "codex-hook:PostModelRequest".equals(src)) {
      return true;
    }
    return "import".equals(prov) && "codex-meter".equals(src) && !e.eventId().isBlank();
  }

  /** 真实启动只认实时固定前缀、当前运行清单及导入桥接的固定标题。 */
  private static boolean isStartEvent(ExternalHubModels.EventView e) {
    String title = e.title() == null ? "" : e.title();
    if ("meta".equals(e.type()) && title.startsWith("阶段开始：")) {
      return true;
    }
    return "step".equals(e.type())
        && (title.startsWith("M4 开始处理")
            || title.startsWith("Claude Code 开始修订")
            || title.startsWith("开始独立复核")
            || title.startsWith("开始完整复核 · ")
            || title.equals("设计已发起 · 只读分析"));
  }

  /** 桥接 start 事件没有 stage 时按固定标题归阶段，其余按 stage。 */
  private static String stageOf(ExternalHubModels.EventView e) {
    String s = e.stage() == null ? "" : e.stage();
    if (STAGES.contains(s)) {
      return s;
    }
    String title = e.title() == null ? "" : e.title();
    if (title.startsWith("M4 开始处理") || title.startsWith("Claude Code 开始修订")) {
      return "develop";
    }
    if (title.startsWith("开始独立复核") || title.startsWith("开始完整复核 · ")) {
      return "review";
    }
    if (title.equals("设计已发起 · 只读分析")) {
      return "design";
    }
    return s;
  }

  private static boolean badText(String s) {
    if (s == null) {
      return false;
    }
    String t = s.toLowerCase();
    return t.contains("fail")
        || t.contains("error")
        || t.contains("abort")
        || t.contains("interrupt")
        || t.contains("cancel")
        || t.contains("timeout")
        || t.contains("失败")
        || t.contains("中断")
        || t.contains("超时");
  }

  /** 终态标题和正文首行可以给出明确结论，失败优先于需修改。 */
  private static boolean terminalEvent(ExternalHubModels.EventView e) {
    return "terminal".equals(e.type()) || "review".equals(e.type());
  }

  private static String firstLine(String s) {
    if (s == null) {
      return "";
    }
    String t = s.trim();
    int end = t.indexOf('\n');
    return end < 0 ? t : t.substring(0, end).trim();
  }

  private static boolean changesText(String s) {
    if (s == null) {
      return false;
    }
    String t = s.trim().toLowerCase();
    return t.matches("changes_requested|changes-requested|needs_changes|needs-changes|需修改|未通过");
  }

  private static boolean explicitFailureStatus(String s) {
    if (s == null) {
      return false;
    }
    String t = s.trim().toLowerCase();
    return t.matches("fail|failed|failure|error|abort|aborted|interrupt|interrupted|cancel|canceled|cancelled|timeout|timed_out|timed-out|失败|中断|超时");
  }

  /** 只接受明确结论或分隔符后的状态，不按普通标题中的 fail/error 猜测失败。 */
  private static boolean explicitFailureConclusion(String s) {
    String t = firstLine(s);
    if (explicitFailureStatus(t)) {
      return true;
    }
    int split = Math.max(t.lastIndexOf('：'), t.lastIndexOf(':'));
    return split >= 0 && explicitFailureStatus(t.substring(split + 1));
  }

  private static boolean badFinal(ExternalHubModels.EventView e) {
    return terminalEvent(e)
        && (explicitFailureConclusion(e.title()) || explicitFailureConclusion(e.body()));
  }

  private static boolean changesFinal(ExternalHubModels.EventView e) {
    if (!terminalEvent(e)) {
      return false;
    }
    String title = firstLine(e.title());
    int split =
        Math.max(Math.max(title.lastIndexOf('：'), title.lastIndexOf(':')), title.lastIndexOf('·'));
    String conclusion = split < 0 ? title : title.substring(split + 1);
    boolean review = "review".equals(e.type()) || "review".equals(stageOf(e));
    return changesText(firstLine(e.body())) || (review && changesText(conclusion));
  }

  /** 分组终态只代表局部结果，不能替代全量审批回执。 */
  private static int terminalRank(ExternalHubModels.EventView e) {
    if (badFinal(e)) {
      return 5;
    }
    if (changesFinal(e)) {
      return 4;
    }
    if (partialGroupFinal(e)) {
      return 1;
    }
    return "review".equals(e.type()) ? 3 : 2;
  }

  /** 同时刻让明确 review、需修改和失败优先于局部通过。 */
  private static boolean laterTerminal(
      ExternalHubModels.EventView e, ExternalHubModels.EventView current) {
    if (current == null) {
      return true;
    }
    int byTime = e.time().compareTo(current.time());
    return byTime > 0 || (byTime == 0 && terminalRank(e) > terminalRank(current));
  }

  private static boolean partialGroupFinal(ExternalHubModels.EventView e) {
    String title = e.title() == null ? "" : e.title();
    return terminalEvent(e) && title.matches(".*\\d+\\s*/\\s*\\d+\\s*(?:组|终态|[：:]).*");
  }

  /** 失败、需修改及局部组终态均不能当全量成功。 */
  private static boolean okFinal(ExternalHubModels.EventView e) {
    return isFinalEvent(e) && !badFinal(e) && !changesFinal(e) && !partialGroupFinal(e);
  }

  /** 清单里明确的失败、需修改等结论优先于事件推导。 */
  private static boolean manifestStatusWins(String status) {
    if (status == null || status.isBlank()) {
      return false;
    }
    String s = status.trim().toLowerCase();
    return !(s.equals("pending")
        || s.equals("running")
        || s.equals("waiting")
        || s.equals("done")
        || s.equals("completed")
        || s.equals("success")
        || s.equals("succeeded")
        || s.equals("finished"));
  }

  private static boolean isFinalEvent(ExternalHubModels.EventView e) {
    // 完成状态只看真实终态，不与用量是否上报耦合。
    return terminalEvent(e);
  }

  private static boolean currentReview(Bundle bundle) {
    ExternalHubModels.ReviewView review = bundle.review();
    return review.present()
        && !bundle.gate().patchSha256().isBlank()
        && bundle.gate().patchSha256().equals(review.patchSha256())
        && !bundle.gate().reviewSha256().isBlank()
        && bundle.gate().reviewSha256().equals(review.sha256());
  }

  private static boolean currentReviewPassed(Bundle bundle) {
    String verdict = bundle.review().verdict() == null ? "" : bundle.review().verdict().trim();
    return bundle.gate().ready() && currentReview(bundle) && bundle.review().blocking() == 0 && "PASS".equalsIgnoreCase(verdict);
  }

  private static boolean currentReviewChanges(Bundle bundle) {
    String verdict = bundle.review().verdict() == null ? "" : bundle.review().verdict().trim();
    return currentReview(bundle)
        && ("CHANGES_REQUESTED".equalsIgnoreCase(verdict) || bundle.review().blocking() > 0);
  }

  private static boolean canApproveSnapshot(
      JsonNode m, Bundle bundle, List<ExternalHubModels.DecisionView> decisions,
      List<ExternalHubModels.StageView> stages, ExternalHubModels.AutonomyView autonomy,
      boolean explicitReadOnly) {
    return bundle.gate().ready() && !bundle.gate().blocked()
        && (bundle.gate().problems() == null || bundle.gate().problems().isEmpty())
        && currentReviewPassed(bundle) && decisionState(decisions).isEmpty()
        && !hasExplicitHumanRejection(m, decisions) && !explicitReadOnly
        && text(m, "activeAttemptId").isBlank()
        && stages.stream().noneMatch(s -> s.status() != null && "running".equalsIgnoreCase(s.status().trim()))
        && STAGES.stream().noneMatch(name -> "running".equalsIgnoreCase(text(m.path("stages").path(name), "status").trim()))
        && (!autonomy.present() || !Set.of("queued", "launching", "running", "paused").contains(autonomy.status()));
  }

  /** 读取投影与调度写入分离。收件箱和详情只使用同一份清单、调度快照和当前摘要的回执。 */
  private record Activity(String state, String stage, String waitingOn, String reasonCode,
      String title, String kind, String detail) {
    String bucket(String original) {
      if ("approved".equals(state) || "rejected".equals(state)) return "history";
      if ("awaiting-approval".equals(state)) return "pending_approval";
      if ("running".equals(state) || "queued".equals(state)) return "running";
      if (Set.of("discussion-complete", "completed", "waiting", "created").contains(state)) return "history";
      if ("running".equals(original) || "failed".equals(state) || "interrupted".equals(state) || "paused".equals(state)
          || "patch-unready".equals(state) || "changes-requested".equals(state)) return "attention";
      return original;
    }

    ExternalHubModels.AutonomyView display(ExternalHubModels.AutonomyView raw) {
      String status = state;
      if ("awaiting-approval".equals(state)) status = "awaiting_user";
      if ("ARCHIVED".equals(reasonCode)) status = "archived";
      String action = "running".equals(state) ? stage : "queued".equals(state) ? raw.action() : "";
      return new ExternalHubModels.AutonomyView(raw.present(), status, waitingOn, stage, action,
          reasonCode, raw.route(), detail, raw.updatedAt());
    }
  }

  private static Activity needsCheck(String stage, String reason) {
    return new Activity("interrupted", stage, "human-check", reason, "待核对原会话", "handoff",
        "无法确认当前尝试及进程，请先核对原生终态，暂不重发");
  }

  private static Activity activity(String projectId, String runId, JsonNode m, Bundle bundle,
      String decision, AutonomyState scheduler, boolean canApprove) {
    var auto = scheduler.view();
    JsonNode steps = m.path("stages");
    String current = text(m, "currentStage");
    String attempt = text(m, "activeAttemptId");
    if (!STAGES.contains(current)) {
      current = STAGES.contains(auto.currentStage()) ? auto.currentStage() : "";
      for (String name : STAGES) {
        if (!attempt.isBlank() && attempt.equals(text(steps.path(name), "attemptId"))) current = name;
      }
    }
    if (!decision.isBlank()) {
      boolean approved = "approved".equals(decision);
      return new Activity(decision, current, "", "USER_DECIDED", approved ? "已同意" : "已驳回",
          approved ? "done" : "fail", approved ? "已保存当前版本的本人决定" : "当前补丁被驳回，需修订后重新复核");
    }
    if (canApprove) {
      return new Activity("awaiting-approval", "review", "user", "WAITING_APPROVAL", "待本人审批", "approval",
          "核对代码改动与独立复核结论后进行人工审批");
    }

    if (!attempt.isBlank()) {
      JsonNode step = steps.path(current);
      if (!STAGES.contains(current) || !attempt.equals(text(step, "attemptId"))
          || !"running".equals(text(step, "status")) || !text(step, "endedAt").isBlank()
          || !ownsProcess(projectId, runId, m, current, step, scheduler.launch())) {
        return needsCheck(current, "ATTEMPT_UNKNOWN");
      }
      String label = ExternalBudgetEvaluator.stageLabel(current);
      return new Activity("running", current, "agent", "", label + "进行中", "run",
          firstNonBlank(sanitizePublicText(text(step, "client")), "执行端") + " 正在" + label + "，等待本次回执");
    }
    // 展示只使用时间可核实的事实。缺失时间不冒充发生在最新一次操作之后。
    ArtifactRef patch = latest(m, "patch");
    ArtifactRef receipt = latest(m, "receipt");
    boolean verified = patch != null && !patch.sha256().isBlank()
        && patch.sha256().equals(bundle.gate().patchSha256()) && !hasPatchProblem(bundle.gate());
    Instant patchAt = verified ? observed(patch.createdAt()) : Instant.EPOCH;
    Instant receiptAt = receipt == null ? Instant.EPOCH : observed(receipt.createdAt());
    Instant progressAt = patchAt;
    if (currentReview(bundle) && receiptAt.isAfter(progressAt)) progressAt = receiptAt;
    Instant failedAt = Instant.EPOCH;
    String failedStage = "";
    String undatedFailure = "";
    int completedThrough = -1;
    if (verified) completedThrough = STAGES.indexOf(currentReview(bundle) ? "review" : "develop");
    String lastDone = "";
    String staleRunning = "";
    boolean complete = true;
    for (String name : STAGES) {
      JsonNode item = steps.path(name);
      String status = text(item, "status");
      Instant stamp = observed(text(item, "endedAt"), text(item, "startedAt"));
      if (isStageDoneStatus(status)) {
        completedThrough = Math.max(completedThrough, STAGES.indexOf(name));
        if (stamp.isAfter(progressAt)) {
          progressAt = stamp;
          lastDone = name;
        }
      } else {
        complete = false;
        if ("running".equals(status)) staleRunning = name;
        if (!explicitFailureStatus(status)) continue;
        if (stamp.equals(Instant.EPOCH)) {
          undatedFailure = name;
        } else if (!stamp.isBefore(failedAt)) {
          failedAt = stamp;
          failedStage = name;
        }
      }
    }
    boolean failure = !failedStage.isEmpty() && !failedAt.isBefore(progressAt);
    Instant latest = failure ? failedAt : progressAt;
    // 后序阶段明确失败但时间缺失时，前序完成的时间不能用作恢复成功的证据。
    if (!failure && !undatedFailure.isEmpty()
        && (STAGES.indexOf(undatedFailure) > completedThrough
            || (undatedFailure.equals(current) && explicitFailureStatus(text(m, "state"))))) {
      failedStage = undatedFailure;
      failure = true;
    }
    if (!lastDone.isEmpty() && !failure) current = lastDone;
    String target = STAGES.contains(auto.currentStage()) ? auto.currentStage() : current;
    Instant stamp = observed(scheduler.pausedAt(), auto.updatedAt());
    boolean paused = "paused".equals(auto.status())
        && (stamp.equals(Instant.EPOCH) ? !isStageDoneStatus(text(steps.path(target), "status"))
            : !latest.isAfter(stamp));
    String reason = paused ? auto.reasonCode() : "";

    Activity handoff = hubHandoff(scheduler, steps, target, staleRunning, latest);
    if (handoff != null) return handoff;
    if (patch == null && !failure && !paused
        && (complete || Set.of("completed", "discussion-complete").contains(text(m, "state")))) {
      return new Activity("discussion-complete", current, "", "", "已完成", "done", "可查阅讨论结论与产物");
    }
    if (!failure && verified && !currentReview(bundle) && !patch.sha256().equals(scheduler.lastPatchSha256())
        && patchAt.isAfter(failedAt) && patchAt.isAfter(receiptAt)
        && (!paused || patchAt.isAfter(stamp)) && isNewDelivery(m, patch, patchAt)) {
      return new Activity("patch-unready", "review", "review", "NEW_PATCH_PENDING",
          "待独立复核", "handoff", "已登记新补丁，下一步仅发起本版独立复核");
    }
    if ("BUDGET_PAUSED".equals(reason)) {
      return new Activity("paused", target, "human-check", reason, "预算暂停", "quota",
          firstNonBlank(sanitizePublicText(auto.detail()), "本单软预算暂停，请先核对用量和预算"));
    }
    // 新一轮修订尚未采集补丁时，前一轮退回回执依然合法，不能遮住当前的工具与环境阻断。
    if ("TOOL_REQUIRES_ACTION".equals(reason)) {
      return new Activity("paused", target, "tool-approval", reason, "待工具授权", "handoff",
          "请在工具授权中核对本次操作。本次决定不审批代码或发布");
    }
    if (reason.startsWith("TOOL_") || "ENVIRONMENT_UNAVAILABLE".equals(reason) || "CONFIGURATION".equals(reason)) {
      String title = reason.startsWith("TOOL_") ? "工具调用暂停" : "执行配置待核对";
      return new Activity("paused", target, "human-check", reason, title, "handoff",
          firstNonBlank(sanitizePublicText(auto.detail()), "请核对当前执行条件"));
    }
    if ("PENDING_CODEX".equals(reason)) {
      return new Activity("paused", target, "codex", reason, "待 Codex 接手", "handoff",
          "两条模型路线均已限额，等待 Codex 接续未完成阶段");
    }
    if (Set.of("QUOTA_EXHAUSTED", "QUOTA_5H").contains(reason)) {
      return new Activity("paused", target, "human-check", reason, "限额受阻", "quota",
          firstNonBlank(sanitizePublicText(auto.detail()), "额度不足，查看中断恢复建议"));
    }
    if (Set.of("ATTEMPT_UNKNOWN", "LAUNCH_UNKNOWN", "PROCESS_ALIVE", "STAGE_NOT_CONFIRMED",
        "MANIFEST_UNKNOWN", "GATE_UNKNOWN").contains(reason)) return needsCheck(target, reason);
    if (failure) {
      JsonNode failed = steps.path(failedStage);
      if ("interrupted".equals(text(failed, "status"))) return needsCheck(failedStage, "ATTEMPT_UNKNOWN");
      return new Activity("failed", failedStage, "human-check", firstNonBlank(text(failed, "reasonCode"), "STAGE_FAILED"),
          ExternalBudgetEvaluator.stageLabel(failedStage) + "失败", "fail", "请查看本次失败原因与恢复建议");
    }
    if (currentReviewChanges(bundle)) {
      return new Activity("changes-requested", "review", "develop", "CHANGES_REQUESTED",
          "复核需修改", "quota", "查看复核意见，修订补丁后重新复核");
    }
    if (paused) {
      return new Activity("paused", target, "human-check", reason, "已暂停", "handoff",
          firstNonBlank(sanitizePublicText(auto.detail()), "请先核对原工单暂停原因"));
    }
    if (patch != null) {
      return new Activity("patch-unready", "review", "human-check", "GATE_NOT_READY", "待核对审批条件",
          "handoff", "请核对当前补丁、复核回执与操作权限");
    }
    // 不回扫已被接管成果取代的失败记录。
    String raw = text(m, "state");
    if (explicitFailureStatus(raw) && progressAt.equals(Instant.EPOCH)) {
      return new Activity("failed", current, "human-check", "STAGE_FAILED", "执行失败", "fail", "请核对原工单");
    }
    String state = "created".equals(raw) && progressAt.equals(Instant.EPOCH) ? "created" : "waiting";
    return new Activity(state, current, "", "", "待后续安排", "handoff", "等待后续调度安排");
  }

  private static Activity hubHandoff(AutonomyState scheduler, JsonNode steps, String target,
      String staleRunning, Instant latest) {
    var auto = scheduler.view();
    // 排队尚未启动进程，不按交接超时处理。较新的手动交付仍优先于旧的排队记录。
    if ("queued".equals(auto.status()) && staleRunning.isEmpty()) {
      Instant queuedAt = observed(auto.updatedAt(), scheduler.lastRequestCreatedAt());
      if (queuedAt.equals(Instant.EPOCH) || !latest.isAfter(queuedAt)) {
        return new Activity("queued", target, "hub", "", "排队中", "handoff", "等待本机 Hub 分配执行位置，无需重复发起");
      }
    }
    // 顶层尝试可能尚未写入或刚刚清空。先核对同一阶段的启动与收尾，再判断残留标记。
    if (Set.of("running", "launching").contains(auto.status())) {
      JsonNode launch = scheduler.launch();
      Instant launchAt = observed(auto.updatedAt(), text(launch, "startedAt"));
      boolean sameStage = target.equals(text(launch, "stage"));
      boolean live = sameStage && liveLaunch(launch);
      Instant now = Instant.now();
      boolean recent = !launchAt.isAfter(now) && !launchAt.isBefore(now.minusSeconds(15));
      String launchId = text(launch, "attemptId");
      JsonNode launchedStep = steps.path(target);
      Instant finished = observed(text(launchedStep, "endedAt"));
      boolean sameAttempt = sameStage && !launchId.isBlank() && launchId.equals(text(launchedStep, "attemptId"));
      boolean collecting = sameAttempt && !finished.isAfter(now) && !finished.isBefore(now.minusSeconds(15))
          && !latest.isAfter(finished);
      boolean transitioning = staleRunning.isEmpty() || (staleRunning.equals(target) && sameAttempt);
      if (transitioning && (live || collecting || (recent && !latest.isAfter(launchAt)))) {
        return new Activity("queued", target, "hub", "", "等待 Hub 交接", "handoff", "等待本机调度，无需重复发起");
      }
      if (staleRunning.isEmpty() && !latest.isAfter(launchAt)) return needsCheck(target, "LAUNCH_UNKNOWN");
    }
    if (!staleRunning.isEmpty()) return needsCheck(staleRunning, "ATTEMPT_UNKNOWN");
    return null;
  }

  private static Instant observed(String... values) {
    for (String value : values) {
      if (value == null || value.isBlank()) continue;
      try {
        return Instant.parse(value);
      } catch (java.time.format.DateTimeParseException invalidTime) {
        // 旧记录可能缺少终态时间，继续核对同一尝试的其他时间戳。
      }
    }
    return Instant.EPOCH;
  }

  private static boolean isNewDelivery(JsonNode m, ArtifactRef patch, Instant patchAt) {
    JsonNode review = m.path("stages").path("review");
    if ((!text(review, "attemptId").isBlank() || isStageDoneStatus(text(review, "status")))
        && !patchAt.isAfter(observed(text(review, "endedAt"), text(review, "startedAt")))) return false;
    for (JsonNode artifact : m.path("artifacts")) {
      if ("patch".equals(text(artifact, "kind")) && patch.sha256().equals(text(artifact, "sha256"))
          && patchAt.isAfter(observed(text(artifact, "createdAt")))) return false;
    }
    return true;
  }

  private static boolean liveLaunch(JsonNode launch) {
    long pid = launch.path("pid").asLong();
    String started = text(launch, "processStartedAt");
    return !launch.path("exited").asBoolean() && pid > 0 && !started.isBlank()
        && ExternalRecoveryEvaluator.isProcessAlive(pid, started);
  }

  private static boolean ownsProcess(String projectId, String runId, JsonNode manifest,
      String stageName, JsonNode stage, JsonNode launch) {
    if (text(stage, "attemptId").equals(text(launch, "attemptId"))) {
      // 调度记录已核对项目和工单。同一次尝试以 Hub 的启动戳为准，清单 PID 可能还指向上一轮。
      return stageName.equals(text(launch, "stage")) && liveLaunch(launch);
    }
    long pid = manifest.path("pid").asLong();
    if (pid <= 0) return false;
    // 手工 CLI 接续没有 Hub 的启动戳。核对项目、工单、阶段及命令启动窗口，不能只看 PID。
    return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(p -> {
      var info = p.info();
      List<String> args = List.of(info.arguments().orElse(new String[0]));
      if (java.util.Collections.indexOfSubList(args, List.of("run", "start")) < 0
          || !matchesOption(args, "--attempt-id", text(stage, "attemptId"), true)
          || !matchesOption(args, "--project", projectId, false)
          || !matchesOption(args, "--run", runId, false)
          || !matchesOption(args, "--stage", stageName, false)) return false;
      try {
        Instant start = Instant.parse(text(stage, "startedAt"));
        return info.startInstant().map(t ->
            !t.isBefore(start.minusSeconds(120)) && !t.isAfter(start.plusSeconds(1))).orElse(false);
      } catch (java.time.format.DateTimeParseException invalidTime) {
        return false;
      }
    }).orElse(false);
  }

  private static boolean matchesOption(List<String> args, String option, String expected, boolean optional) {
    boolean found = false;
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (!arg.equals(option) && !arg.startsWith(option + "=")) continue;
      if (found || expected.isBlank()) return false;
      found = true;
      if (arg.equals(option)) {
        if (i + 1 >= args.size() || !expected.equals(args.get(i + 1))) return false;
      } else if (!arg.equals(option + "=" + expected)) return false;
    }
    return optional || found;
  }

  /** 原始状态仅用于既有归档指纹、门禁和恢复判定。 */
  private static String runState(
      JsonNode m,
      Bundle bundle,
      String decidedState,
      List<ExternalHubModels.StageView> stages,
      ExternalHubModels.EventView tail) {
    if (!decidedState.isBlank()) {
      return decidedState;
    }
    if (bundle.gate().ready()) {
      return "awaiting-approval";
    }
    String manifestState = text(m, "state").trim();
    // 审批状态只凭绑定当前补丁与复核回执的有效决定输出，忽略清单中失去绑定的 approved/rejected。
    if ("approved".equalsIgnoreCase(manifestState) || "rejected".equalsIgnoreCase(manifestState)) {
      manifestState = "";
    }
    int done = 0;
    boolean failed = false;
    boolean changes = currentReviewChanges(bundle);
    boolean attemptActive = !text(m, "activeAttemptId").isBlank();
    boolean working =
        stages.isEmpty() && attemptActive && "running".equalsIgnoreCase(manifestState);
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if (st.equals("done")
          || st.equals("completed")
          || st.equals("success")
          || st.equals("succeeded")
          || st.equals("finished")) {
        done += 1;
      } else if (st.equals("changes_requested")
          || st.equals("changes-requested")
          || st.equals("needs_changes")) {
        changes = true;
      } else if (explicitFailureStatus(st)) {
        failed = true;
      } else if (st.equals("running")) {
        working = true;
      }
    }
    if (explicitFailureStatus(manifestState) && (!working || !attemptActive)) {
      failed = true;
    }
    if (failed) {
      return "failed";
    }
    if (changes
        && tail != null
        && changesFinal(tail)
        && text(m, "activeAttemptId").isBlank()) {
      return "changes-requested";
    }
    if (working) {
      return "running";
    }
    if (changes) {
      return "changes-requested";
    }
    if (done == STAGES.size() && currentReviewPassed(bundle)) {
      return "completed";
    }
    if (done == STAGES.size() && latest(m, "patch") == null && !attemptActive) {
      return "discussion-complete";
    }
    if (latest(m, "patch") != null) {
      return "patch-unready";
    }
    if (manifestState.isBlank()) {
      return "created";
    }
    // 非活动阶段完成只表示等待下一步，不能沿用陈旧 in_progress 显示“进行中”。
    if (manifestState.equalsIgnoreCase("running") || manifestState.equalsIgnoreCase("in_progress")) {
      return "waiting";
    }
    return manifestState;
  }

  private static List<ExternalHubModels.StageView> deriveStages(
      JsonNode m,
      List<ExternalHubModels.EventView> all,
      List<ExternalHubModels.EventView> finals,
      boolean reviewPassed,
      boolean reviewChanges) {
    List<ExternalHubModels.StageView> out = new ArrayList<>();
    JsonNode stageNode = m.path("stages");
    boolean patchPresent = latest(m, "patch") != null;
    String activeAttemptId = text(m, "activeAttemptId");
    String currentStage = text(m, "currentStage");
    for (String name : STAGES) {
      JsonNode s = stageNode.path(name);
      String status = text(s, "status");
      String stageAttemptId = text(s, "attemptId");
      boolean currentReviewResult = name.equals("review") && (reviewPassed || reviewChanges);
      boolean hasActiveEvent = false;
      if (!activeAttemptId.isBlank()) {
        for (ExternalHubModels.EventView e : all) {
          if (name.equals(stageOf(e))
              && !isCodexMeter(e)
              && !"usage".equals(e.type())
              && activeAttemptId.equals(e.attemptId())) {
            hasActiveEvent = true;
            break;
          }
        }
      }
      boolean currentAttempt =
          !activeAttemptId.isBlank()
              && (activeAttemptId.equals(stageAttemptId)
                  || (stageAttemptId.isBlank() && (hasActiveEvent || name.equals(currentStage))));
      String attemptScope = currentAttempt ? activeAttemptId : stageAttemptId;
      boolean resetPending =
          !s.isMissingNode()
              && "pending".equalsIgnoreCase(status)
              && attemptScope.isBlank()
              && !currentReviewResult;
      ExternalHubModels.EventView last = null;
      ExternalHubModels.EventView lastStart = null;
      ExternalHubModels.EventView lastTerm = null;
      if (!resetPending) {
        for (ExternalHubModels.EventView e : all) {
          if (!name.equals(stageOf(e)) || isCodexMeter(e) || "usage".equals(e.type())) {
            continue;
          }
          if (!attemptScope.isBlank() && !attemptScope.equals(e.attemptId())) {
            continue;
          }
          if (last == null || e.time().compareTo(last.time()) >= 0) {
            last = e;
          }
          if (isStartEvent(e)
              && (lastStart == null || e.time().compareTo(lastStart.time()) >= 0)) {
            lastStart = e;
          }
          if (terminalEvent(e) && laterTerminal(e, lastTerm)) {
            lastTerm = e;
          }
        }
      }
      if (s.isMissingNode() && last == null) {
        continue;
      }
      String client = text(s, "client");
      String model = text(s, "model");
      String sessionId = text(s, "sessionId");
      String startedAt = text(s, "startedAt");
      String endedAt = text(s, "endedAt");
      Integer exit =
          s.path("exitCode").isNull() || s.path("exitCode").isMissingNode()
              ? null
              : s.path("exitCode").asInt();
      ExternalHubModels.TokenView tk = ExternalUsageLedgerBuilder.stageUsage(
          name, finals, client, model, tokens(s.path("tokens")));
      String source = "";
      if (lastTerm != null) {
        if (client.isBlank()) {
          client = canonicalAgent(lastTerm.agent());
        }
        if (model.isBlank()) {
          model = lastTerm.model();
        }
        if (sessionId.isBlank()) {
          sessionId = lastTerm.sessionId();
        }
        if (endedAt.isBlank() && !partialGroupFinal(lastTerm)) {
          endedAt = lastTerm.time();
        }
        source = "import".equals(lastTerm.provenance()) ? "import" : "live";
      } else if (last != null) {
        if (client.isBlank()) {
          client = canonicalAgent(last.agent());
        }
        if (model.isBlank()) {
          model = last.model();
        }
        if (sessionId.isBlank()) {
          sessionId = last.sessionId();
        }
        source = "import".equals(last.provenance()) ? "import" : "live";
      }
      if (!client.isBlank()) {
        client = canonicalAgent(client);
      }
      boolean activeRunning =
          currentAttempt
              && ("running".equalsIgnoreCase(status)
                  || "running".equalsIgnoreCase(text(m, "state")));
      String startTime = lastStart == null ? "" : lastStart.time();
      if (activeRunning
          && !startedAt.isBlank()
          && (startTime.isBlank() || startedAt.compareTo(startTime) > 0)) {
        startTime = startedAt;
      }
      boolean doneStatus =
          "done".equalsIgnoreCase(status)
              || "completed".equalsIgnoreCase(status)
              || "success".equalsIgnoreCase(status)
              || "succeeded".equalsIgnoreCase(status)
              || "finished".equalsIgnoreCase(status);
      boolean manifestFailure =
          explicitFailureStatus(status) || explicitFailureStatus(text(m, "state"));
      boolean abnormalExit = exit != null && exit != 0;
      boolean newActivity =
          !activeRunning
              && !doneStatus
              && !startTime.isBlank()
              && (endedAt.isBlank() || startTime.compareTo(endedAt) > 0)
              && (lastTerm == null || startTime.compareTo(lastTerm.time()) > 0)
              && !manifestFailure
              && !abnormalExit
              && !currentReviewResult;
      if (activeRunning
          && (lastTerm == null
              || startTime.isBlank()
              || startTime.compareTo(lastTerm.time()) > 0
              || partialGroupFinal(lastTerm))) {
        // 真实新尝试不受旧终态约束；晚于开始的完整终态仍可结束阶段。
        newActivity = true;
      }
      if (last != null || activeRunning) {
        // 无活动尝试时，只有严格晚于既有结束且未受失败、异常退出和当前复核约束的开始能重开。
        if (newActivity && !(name.equals("review") && reviewPassed)) {
          status = "running";
        } else if (name.equals("review") && reviewPassed) {
          status = "done";
        } else if (explicitFailureStatus(status) || (lastTerm != null && badFinal(lastTerm))) {
          status = "failed";
        } else if (name.equals("review") && reviewChanges) {
          status = "changes-requested";
        } else if (!manifestStatusWins(status)) {
          if (lastTerm == null) {
            if (newActivity) {
              status = "running";
            } else if (!doneStatus) {
              status = "waiting";
            }
          } else if (doneStatus && !patchPresent) {
            // 无补丁的普通讨论不按终态正文猜测审核结论，也不因重发终态重开已完成阶段。
            status = "done";
          } else if (changesFinal(lastTerm)) {
            status = "changes-requested";
          } else if (okFinal(lastTerm)) {
            status = "done";
          } else {
            status = "waiting"; // 局部组或用量未知的终态不算全量完成
          }
        }
      } else if (name.equals("review") && reviewPassed && !explicitFailureStatus(status)) {
        status = "done";
      } else if (name.equals("review") && reviewChanges && !explicitFailureStatus(status)) {
        status = "changes-requested";
      } else if (status.isBlank()) {
        status = "pending";
      }
      if (exit != null
          && exit != 0
          && !newActivity
          && !(name.equals("review") && reviewPassed)) {
        status = "failed";
      }
      if (startedAt.isBlank() && last != null) {
        startedAt = lastStart == null ? last.time() : lastStart.time();
      }
      out.add(
          new ExternalHubModels.StageView(
              name,
              status,
              client,
              model,
              sessionId,
              attemptScope,
              startedAt,
              endedAt,
              exit,
              text(s, "terminal"),
              text(s, "reason"),
              tk,
              source,
              text(s, "reasonCode")));
    }
    return out;
  }

  private record AutonomyState(
      ExternalHubModels.AutonomyView view,
      String lastPatchSha256,
      String lastRequestCreatedAt,
      String pauseId,
      String pausedAt,
      JsonNode launch) {}

  private ExternalHubModels.AutonomyView autonomy(String pid, String rid) {
    return autonomyState(pid, rid).view();
  }

  private AutonomyState autonomyState(String pid, String rid) {
    try {
      JsonNode n = readJson(safeResolve("autonomy", "state", pid, rid + ".json"));
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "调度状态不属于该运行");
      }
      return new AutonomyState(
          new ExternalHubModels.AutonomyView(
              true,
              text(n, "status"),
              text(n, "waitingOn"),
              text(n, "currentStage"),
              text(n.path("launch"), "action"),
              text(n, "reasonCode"),
              text(n, "route"),
              text(n, "pauseReason"),
              text(n, "updatedAt")),
          text(n, "lastPatchSha256"),
          text(n, "lastRequestCreatedAt"),
          text(n, "pauseId"), text(n, "pausedAt"), n.path("launch"));
    } catch (ResponseStatusException e) {
      return new AutonomyState(
          new ExternalHubModels.AutonomyView(false, "", "", "", "", "", "", "", ""), "", "", "",
          "", com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    }
  }

  private static ExternalHubModels.AutonomyView viewOf(
      ExternalHubModels.AutonomyView base,
      String status,
      String waitingOn,
      String stage,
      String reasonCode,
      String detail) {
    return new ExternalHubModels.AutonomyView(
        true, status, waitingOn, stage, "", reasonCode, base.route(), detail, base.updatedAt());
  }

  private static boolean isOldPatchReviewPause(String reasonCode) {
    return "CHANGES_REQUESTED".equals(reasonCode)
        || "PATCH_INVALID".equals(reasonCode)
        || "RECEIPT_MISSING".equals(reasonCode)
        || "RECEIPT_STALE".equals(reasonCode)
        || "RECEIPT_INVALID".equals(reasonCode);
  }

  private static boolean hasPatchProblem(ExternalHubModels.Gate gate) {
    if (gate == null || gate.problems() == null) {
      return false;
    }
    for (String p : gate.problems()) {
      if (p != null && (p.startsWith("补丁") || p.contains("补丁产物") || p.contains("缺少补丁"))) {
        return true;
      }
    }
    return false;
  }

  private static String shortSha(String sha) {
    return sha.length() <= 12 ? sha : sha.substring(0, 12);
  }

  private static ExternalHubModels.AutonomyView reconcileAutonomyView(
      AutonomyState state,
      JsonNode m,
      Bundle bundle,
      List<ExternalHubModels.StageView> stages,
      String currentStage) {
    ExternalHubModels.AutonomyView autonomy = state.view();
    if (!autonomy.present()) {
      return autonomy;
    }
    String status = autonomy.status();
    if (!"awaiting_user".equals(status) && !"paused".equals(status)) {
      return autonomy;
    }
    String runningStage = "";
    boolean hasInterrupted = false;
    for (ExternalHubModels.StageView sv : stages) {
      if ("running".equalsIgnoreCase(sv.status())) {
        runningStage = sv.stage();
      } else if ("interrupted".equalsIgnoreCase(sv.status())) {
        hasInterrupted = true;
      }
    }
    JsonNode manifestStages = m.path("stages");
    for (String stageName : STAGES) {
      String st = text(manifestStages.path(stageName), "status");
      if ("running".equalsIgnoreCase(st) && runningStage.isBlank()) {
        runningStage = stageName;
      } else if ("interrupted".equalsIgnoreCase(st)) {
        hasInterrupted = true;
      }
    }
    boolean liveRunning = !text(m, "activeAttemptId").isBlank() || !runningStage.isBlank();
    boolean hasUnresolved = liveRunning || hasInterrupted;
    String activeStage =
        !runningStage.isBlank()
            ? runningStage
            : STAGES.contains(text(m, "currentStage")) ? text(m, "currentStage") : currentStage;
    boolean gatePassReady =
        !hasUnresolved
            && bundle.gate().ready()
            && !bundle.gate().blocked()
            && (bundle.gate().problems() == null || bundle.gate().problems().isEmpty())
            && currentReviewPassed(bundle);
    ArtifactRef latestPatch = latest(m, "patch");
    String verifiedPatchSha = bundle.gate().patchSha256();
    String lastPatchSha = state.lastPatchSha256();
    boolean validNewPatch =
        !lastPatchSha.isBlank()
            && !verifiedPatchSha.isBlank()
            && latestPatch != null
            && verifiedPatchSha.equals(latestPatch.sha256())
            && !hasPatchProblem(bundle.gate())
            && !lastPatchSha.equals(verifiedPatchSha);
    JsonNode reviewStage = manifestStages.path("review");
    boolean reviewPending =
        !hasUnresolved
            && "in_progress".equalsIgnoreCase(text(m, "state"))
            && "pending".equalsIgnoreCase(text(reviewStage, "status"))
            && text(reviewStage, "attemptId").isBlank()
            && !currentReview(bundle);

    if ("awaiting_user".equals(status)) {
      if (gatePassReady) {
        return autonomy;
      }
      if (liveRunning) {
        return viewOf(
            autonomy, "stale", "", activeStage, "LIVE_RUNNING", "本机已有进行中的阶段尝试，原待审批调度状态已过时；未自动触发自主调度");
      }
      if (reviewPending) {
        String detailText =
            validNewPatch
                ? "本机已登记新补丁（摘要 " + shortSha(verifiedPatchSha) + "），复核待开始；原待审批调度状态已过时，未自动触发自主调度"
                : "当前补丁复核待开始，原待审批调度状态已过时；未自动触发自主调度";
        return viewOf(autonomy, "stale", "", "review", "NEW_PATCH_PENDING", detailText);
      }
      return viewOf(
          autonomy, "stale", "", currentStage, "GATE_NOT_READY", "当前审批闸门未就绪，原待审批调度状态已过时；请以当前补丁与复核状态为准");
    }

    if (!autonomy.action().isEmpty()
        || !isOldPatchReviewPause(autonomy.reasonCode())
        || !validNewPatch) {
      return autonomy;
    }
    if (liveRunning) {
      return viewOf(
          autonomy,
          "stale",
          "",
          activeStage,
          "LIVE_RUNNING",
          "本机正在执行新补丁（摘要 " + shortSha(verifiedPatchSha) + "）阶段尝试，原旧补丁暂停状态已过时；未自动触发自主调度");
    }
    if (gatePassReady) {
      return viewOf(
          autonomy,
          "awaiting_user",
          "user",
          "review",
          "WAITING_APPROVAL",
          "新补丁（摘要 " + shortSha(verifiedPatchSha) + "）已通过独立复核与审批闸门校验，等待人工审批；原旧补丁暂停状态已过时");
    }
    if (reviewPending) {
      return viewOf(
          autonomy,
          "stale",
          "",
          "review",
          "NEW_PATCH_PENDING",
          "本机已登记新补丁（摘要 " + shortSha(verifiedPatchSha) + "），复核待开始；原旧补丁暂停状态已过时，未自动触发自主调度");
    }
    return autonomy;
  }

  /** 与详情共用同一事件扫描、去重、游标和裁剪规则。指纹只用于本机通知，不对外发送。 */
  record ProgressPage(List<ExternalHubModels.EventView> events, String cursor, boolean reset,
      int eventStamp, int statusStamp) {}

  ProgressPage progressPage(String pid, String rid, String after) {
    requireQueueProjectAccess(pid);
    JsonNode manifest = readManifestReadOnly(pid, rid);
    if (manifest == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不可读");
    Path dir = safeResolve("projects", pid, "runs", rid);
    EventLoadResult load;
    eventsTruncated.set(Boolean.FALSE);
    try {
      load = loadEventsWithMeta(dir, pid, rid);
    } finally {
      eventsTruncated.remove();
    }
    boolean initial = after == null || after.isBlank();
    String cursor = initial ? "v2:init:limit=100" : after;
    var selected = selectEventWindow(pid, rid, load.events(), load, cursor, null);
    String next = selected.window().nextCursor();
    boolean reset = selected.window().cursorReset() || (!initial && !cursor.startsWith("v2:after:"));
    if (!initial && !reset) {
      // seq 是首次观察顺序，可出现迟到事件。无需假定相邻序号连续。
      String[] parts = cursor.split(":", 5);
      if (parts.length != 5) {
        reset = true;
      } else {
        long position = parsePositiveLong(parts[3], -1);
        String anchor = parts[4];
        reset = position == 0 ? !anchor.equals("|") : load.events().stream()
            .noneMatch(e -> e.seq() <= position && anchor.equals(eventAnchor(e)));
        if (load.truncated() && !next.equals(cursor) && load.events().stream().noneMatch(e -> e.seq() == position)) {
          reset = true;
        }
      }
    }
    int status = java.util.Objects.hash(manifest, readRawAutonomyState(pid, rid), decisions(pid, rid, "", "", false));
    return new ProgressPage(selected.events(), next, reset, load.events().hashCode(), status);
  }

  private static String eventAnchor(ExternalHubModels.EventView e) {
    String time = e.time() == null ? "" : e.time();
    String id = e.eventId() == null ? "" : e.eventId();
    if (time.matches("[0-9T:.Z+\\-]{1,48}") && id.matches("[a-f0-9]{32}")) return time + "|" + id;
    return "|" + previewEventId(e);
  }

  static String previewField(String value) {
    String safe = sanitizePublicText(value);
    return safe.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") ? safe : "";
  }

  List<ExternalHubModels.EventView> listAllEventsReadOnly(String pid, String rid) {
    requireEnabled();
    checkProjectAccess(pid);
    Path runDir = safeResolve("projects", pid, "runs", rid);
    eventsTruncated.set(Boolean.FALSE);
    try {
      return events(runDir, pid, rid);
    } finally {
      eventsTruncated.remove();
    }
  }

  public ExternalHubModels.RunDetail detail(String pid, String rid, String after) {
    requireEnabled();
    checkProjectAccess(pid);
    Path runDir;
    try {
      runDir = safeResolve("projects", pid, "runs", rid);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new ResponseStatusException(
            HttpStatus.NOT_FOUND, "工单不存在、已过期或不属于项目 " + pid);
      }
      throw e;
    }
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);

    List<ExternalHubModels.ArtifactView> artifacts = new ArrayList<>();
    for (JsonNode a : m.path("artifacts")) {
      artifacts.add(
          new ExternalHubModels.ArtifactView(
              text(a, "kind"),
              text(a, "sha256"),
              text(a, "file"),
              text(a, "stage"),
              text(a, "label"),
              a.path("bytes").asLong(0),
              text(a, "createdAt")));
    }

    eventsTruncated.set(Boolean.FALSE);
    EventLoadResult eventLoad;
    List<ExternalHubModels.EventView> all;
    boolean incompleteRecords;
    try {
      eventLoad = loadEventsWithMeta(runDir, pid, rid);
      all = eventLoad.events();
      incompleteRecords = Boolean.TRUE.equals(eventsTruncated.get());
    } finally {
      eventsTruncated.remove();
    }
    List<ExternalHubModels.EventView> finals =
        ExternalUsageLedgerBuilder.knownFinalEvents(pid, rid, all);
    Bundle bundle = review(runDir, m, all);
    boolean reviewPassed = currentReviewPassed(bundle);
    boolean reviewChanges = currentReviewChanges(bundle);
    List<ExternalHubModels.StageView> stages =
        deriveStages(m, all, finals, reviewPassed, reviewChanges);
    List<ExternalHubModels.DecisionView> decisionViews =
        decisions(
            pid,
            rid,
            bundle.gate().patchSha256(),
            bundle.gate().reviewSha256(),
            bundle.gate().ready());
    String decidedState = decisionState(decisionViews);

    ExternalHubModels.ProjectView project = new ExternalHubModels.ProjectView(pid, pid, "");
    for (ExternalHubModels.ProjectView p : listProjects()) {
      if (p.projectId().equals(pid)) {
        project = p;
        break;
      }
    }

    ExternalHubModels.EventView tail = null;
    for (ExternalHubModels.EventView e : all) {
      if ("usage".equals(e.type())
          || isCodexMeter(e)
          || (!isStartEvent(e) && !terminalEvent(e))
          || !STAGES.contains(stageOf(e))) {
        continue;
      }
      if (tail == null) {
        tail = e;
        continue;
      }
      int byTime = e.time().compareTo(tail.time());
      if (byTime > 0
          || (byTime == 0
              && terminalEvent(e)
              && (!terminalEvent(tail) || laterTerminal(e, tail)))) {
        tail = e;
      }
    }

    // 当前摘要已有有效决定时显示决定结果；其余状态与列表共用同一推导。
    String state = runState(m, bundle, decidedState, stages, tail);

    // 当前阶段只跟随最近的有效业务阶段，单纯调度计量不能覆盖开发或复核阶段。
    String currentStage = tail == null ? text(m, "currentStage") : stageOf(tail);
    if (!STAGES.contains(currentStage) && !stages.isEmpty()) {
      currentStage = stages.get(stages.size() - 1).stage();
    }

    String cursor =
        all.isEmpty()
            ? ""
            : all.get(all.size() - 1).time() + "|" + all.get(all.size() - 1).eventId();

    // 始终返回完整事件列表：晚到且时间早于游标的事件不会被漏掉，前端按 eventId 去重。
    AutonomyState autonomyState = autonomyState(pid, rid);
    ExternalHubModels.AutonomyView autonomy = autonomyState.view();
    if (!decidedState.isEmpty() && autonomy.present()) {
      String message = "USER_DECIDED".equals(autonomy.reasonCode()) && !autonomy.detail().isBlank()
          ? autonomy.detail() : "当前补丁与复核已有用户最终决定（" + decidedState + "），自主调度不再执行";
      autonomy = viewOf(autonomy, decidedState, "", autonomy.currentStage(), "USER_DECIDED", message);
    } else if (autonomy.present()) {
      autonomy = reconcileAutonomyView(autonomyState, m, bundle, stages, currentStage);
    }
    boolean archived = isRunArchivedReadOnly(pid, rid, m, bundle, decidedState, state);
    ResolvedBudget resolvedBudget = resolveEffectiveBudgetConfig(pid, rid, m);
    Long budgetLimit;
    if (resolvedBudget.config() != null) {
      budgetLimit = Long.valueOf(resolvedBudget.config().softLimitTokens());
    } else {
      budgetLimit = readOptionalBudgetTokens(m);
    }
    ExternalHubModels.UsageView usage =
        ExternalUsageLedgerBuilder.buildSingleUsage(
            new ExternalUsageLedgerBuilder.RunInput(
                pid,
                rid,
                text(m, "title"),
                false,
                archived,
                incompleteRecords,
                budgetLimit,
                stages,
                all));
    JsonNode rawAutonomyState = readRawAutonomyState(pid, rid);
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    boolean readOnly = isReadOnlyProject(pid, projectJson, "");
    boolean explicitReadOnly = isExplicitReadOnlyProject(projectJson);
    ExternalHubModels.BudgetSnapshot budgetSnapshot =
        evaluateBudgetSnapshotInternal(
            pid,
            rid,
            m,
            resolvedBudget,
            usage.ledger(),
            rawAutonomyState,
            autonomy,
            stages,
            all,
            decidedState,
            projectJson,
            "");
    ExternalHubModels.RecoveryView recovery =
        ExternalRecoveryEvaluator.evaluate(
            pid,
            rid,
            m,
            rawAutonomyState,
            autonomy,
            stages,
            all,
            bundle.gate(),
            bundle.review(),
            decisionViews,
            state,
            new ExternalRecoveryEvaluator.RuntimeContext(
                readOnly,
                false,
                false,
                false,
                false,
                ExternalBudgetEvaluator.isStageAllowed(
                    budgetSnapshot,
                    autonomy.present() && !autonomy.currentStage().isBlank()
                        ? autonomy.currentStage()
                        : currentStage)));
    List<ExternalHubModels.ReviewVersionView> reviewVersions =
        deriveReviewVersions(runDir, m, all, bundle);
    List<ExternalHubModels.RevisionRecord> revisions =
        deriveRevisions(runDir, m, all, bundle, decisionViews);
    ExternalHubModels.MeteringGap meteringGap = buildMeteringGap(eventLoad, usage);
    WindowSelection windowSel = selectEventWindow(pid, rid, all, eventLoad, after, meteringGap);
    // 和收件箱一样仅用轻量阶段元数据计算展示。完整事件继续用于复原历史、计量和恢复。
    var snapshotStages = deriveStages(m, List.of(), List.of(), reviewPassed, reviewChanges);
    var snapshotAutonomy = reconcileAutonomyView(autonomyState, m, bundle, snapshotStages, text(m, "currentStage"));
    boolean canApprove = canApproveSnapshot(m, bundle, decisionViews, snapshotStages, snapshotAutonomy, explicitReadOnly);
    Activity work = activity(pid, rid, m, bundle, decidedState, autonomyState, canApprove);
    if (archived) {
      work = new Activity(work.state(), work.stage(), "", "ARCHIVED", "已归档", "done", "本单已归档，可查阅历史记录");
    }
    ExternalHubModels.RunOverview overview =
        buildRunOverview(m, stages, all, usage, meteringGap, work);
    return new ExternalHubModels.RunDetail(
        project,
        summary(pid, rid, m, work.state(), work.stage()),
        sanitizePublicText(text(m, "brief")),
        stages,
        windowSel.events(),
        artifacts,
        bundle.diff(),
        bundle.review(),
        bundle.gate(),
        decisionViews,
        cursor,
        "/external.html?project=" + pid + "&run=" + rid,
        all.size(),
        usage,
        work.display(autonomy),
        work.waitingOn(),
        recovery,
        budgetSnapshot,
        explicitReadOnly,
        overview,
        reviewVersions,
        windowSel.window(),
        revisions,
        new ExternalHubModels.ControlState(state, currentStage, autonomy));
  }

  /** 在原根单内只读派生每一轮补丁修订谱系（摘要、基线、差异文件、复核覆盖、新增/遗留阻断与决定绑定）。 */
  private List<ExternalHubModels.RevisionRecord> deriveRevisions(
      Path runDir,
      JsonNode manifest,
      List<ExternalHubModels.EventView> allEvents,
      Bundle latestBundle,
      List<ExternalHubModels.DecisionView> decisionViews) {
    List<ArtifactRef> patchRefs = new ArrayList<>();
    List<ArtifactRef> receiptRefs = new ArrayList<>();
    for (JsonNode a : manifest.path("artifacts")) {
      String kind = text(a, "kind");
      if ("patch".equals(kind) && !text(a, "sha256").isBlank()) {
        patchRefs.add(
            new ArtifactRef(
                "patch",
                text(a, "sha256"),
                text(a, "file"),
                text(a, "stage"),
                text(a, "label"),
                a.path("bytes").asLong(0),
                text(a, "createdAt")));
      } else if ("receipt".equals(kind) && "review".equals(text(a, "stage"))) {
        receiptRefs.add(
            new ArtifactRef(
                "receipt",
                text(a, "sha256"),
                text(a, "file"),
                text(a, "stage"),
                text(a, "label"),
                a.path("bytes").asLong(0),
                text(a, "createdAt")));
      }
    }
    if (patchRefs.isEmpty()) {
      return List.of();
    }
    patchRefs.sort(Comparator.comparing(ArtifactRef::createdAt).thenComparing(ArtifactRef::sha256));
    receiptRefs.sort(Comparator.comparing(ArtifactRef::createdAt).thenComparing(ArtifactRef::sha256));

    // 按出现顺序按 sha256 去重，保留每份不同补丁的首次登记轮次。
    List<ArtifactRef> uniquePatches = new ArrayList<>();
    Set<String> seenPatchShas = new LinkedHashSet<>();
    for (ArtifactRef ref : patchRefs) {
      if (seenPatchShas.add(ref.sha256())) {
        uniquePatches.add(ref);
      }
    }

    String baseline = "";
    try {
      Path wtPath = safeChild(runDir, "autonomy-worktree.json");
      JsonNode wt = readJson(wtPath);
      baseline = text(wt, "baseRevision");
    } catch (RuntimeException ignored) {
      baseline = "";
    }

    Path artifactsDir = null;
    try {
      artifactsDir = safeChild(runDir, "artifacts");
    } catch (ResponseStatusException ignored) {
      artifactsDir = null;
    }

    record ReceiptSnapshot(String sha256, JsonNode doc) {}
    Map<String, ReceiptSnapshot> latestReceiptByPatch = new LinkedHashMap<>();
    if (artifactsDir != null) {
      for (ArtifactRef rec : receiptRefs) {
        if (!ARTIFACT_FILE.matcher(rec.file()).matches() || !rec.file().endsWith(".json")) {
          continue;
        }
        try {
          byte[] bytes = readBytes(safeChild(artifactsDir, rec.file()));
          String actualSha = sha256(bytes);
          JsonNode doc = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
          String ps = text(doc, "patchSha256").trim();
          if (!ps.isEmpty()) {
            latestReceiptByPatch.put(ps, new ReceiptSnapshot(actualSha, doc));
          }
        } catch (IOException | RuntimeException ignored) {
          // 忽略单个损坏回执
        }
      }
    }

    String latestPatchSha =
        latestBundle != null && latestBundle.gate() != null && !latestBundle.gate().patchSha256().isBlank()
            ? latestBundle.gate().patchSha256()
            : uniquePatches.get(uniquePatches.size() - 1).sha256();

    List<ExternalHubModels.RevisionRecord> records = new ArrayList<>(uniquePatches.size());
    Set<String> prevBlockerKeys = null;
    for (int i = 0; i < uniquePatches.size(); i++) {
      ArtifactRef p = uniquePatches.get(i);
      int round = i + 1;
      String revisionId = "rev-" + round;
      List<String> diffFiles = List.of();
      int diffFileCount = 0;
      int adds = 0;
      int dels = 0;
      String patchText = null;
      if (artifactsDir != null && ARTIFACT_FILE.matcher(p.file()).matches()) {
        try {
          byte[] bytes = readBytes(safeChild(artifactsDir, p.file()));
          patchText = new String(bytes, StandardCharsets.UTF_8);
          diffFiles = ExternalDiffParser.extractAllFiles(patchText);
          ExternalDiffParser.Summary sum = ExternalDiffParser.summarize(patchText, maxDiffLines);
          diffFileCount = diffFiles.isEmpty() ? sum.files() : diffFiles.size();
          adds = sum.adds();
          dels = sum.dels();
        } catch (RuntimeException ignored) {
          diffFiles = List.of();
        }
      }
      List<String> previewNames = new ArrayList<>();
      for (String df : diffFiles) {
        String shortName = shortDisplayFile(df);
        if (!shortName.isEmpty() && !previewNames.contains(shortName)) {
          previewNames.add(shortName);
          if (previewNames.size() >= 3) break;
        }
      }
      String filesBrief = previewNames.isEmpty() ? "" : String.join("、", previewNames);
      if (diffFileCount > previewNames.size() && !filesBrief.isEmpty()) {
        filesBrief += " 等 " + diffFileCount + " 个文件";
      }
      String statSuffix = diffFileCount > 0 ? ("（" + diffFileCount + " 个文件，+" + adds + " / −" + dels + "）") : "";
      String patchSummary =
          !filesBrief.isEmpty()
              ? (filesBrief + statSuffix)
              : (!p.label().isBlank() ? (p.label() + statSuffix) : ("补丁 " + shortSha(p.sha256())));

      String reviewSha = "";
      String reviewVerdict = "";
      String reviewCoverage = "未复核";
      boolean reviewMatchesPatch = false;
      boolean splitEarlyBlocked = false;
      String reviewBody = "";

      ReceiptSnapshot rec = latestReceiptByPatch.get(p.sha256());
      if (rec != null) {
        reviewSha = rec.sha256();
        reviewVerdict = text(rec.doc(), "verdict");
        reviewBody = sanitizePublicText(text(rec.doc(), "body"));
        reviewMatchesPatch = true;
        JsonNode cov = rec.doc().path("coverage");
        if (!cov.isMissingNode() && !cov.isNull()) {
          int parts = exactInt(cov, "parts", 0);
          JsonNode partArr = cov.path("partSha256");
          List<String> partShas = new ArrayList<>();
          boolean covShapeOk = "FULL_PATCH".equals(text(cov, "scope"))
              && parts >= 2 && parts <= 8 && partArr.isArray() && partArr.size() == parts;
          if (covShapeOk) {
            for (JsonNode ps : partArr) {
              String s = ps == null ? "" : ps.asText("");
              if (!s.matches("^[a-f0-9]{64}$")) {
                covShapeOk = false;
                break;
              }
              partShas.add(s);
            }
          }
          boolean covOk = covShapeOk && patchText != null
              && verifySplitCoverageAgainstPatch(patchText, partShas);
          reviewCoverage =
              covOk
                  ? ("分片全量复核（" + parts + "/" + parts + " 片已核验）")
                  : ("分片覆盖异常（声明 " + parts + " 片，待人工核对）");
          if (!covOk) {
            reviewMatchesPatch = false;
          }
        } else if (hasSplitPartEvent(allEvents, p.sha256())) {
          reviewCoverage = "分片覆盖异常（回执缺少覆盖清单，CHUNK_MISSING）";
          reviewMatchesPatch = false;
        } else {
          reviewCoverage = "整份实际差异单次独立复核";
        }
      } else if (allEvents != null) {
        String splitPrefix = "review-part|" + p.sha256() + "|";
        int seenParts = 0;
        boolean hasNegativePart = false;
        StringBuilder partBodies = new StringBuilder();
        for (ExternalHubModels.EventView ev : allEvents) {
          if (ev == null || ev.source() == null || !ev.source().startsWith(splitPrefix)) {
            continue;
          }
          seenParts += 1;
          String evVerdict = detectEventVerdict(ev);
          if ("CHANGES_REQUESTED".equals(ev.reasonCode()) || isNegativeVerdict(evVerdict)) {
            hasNegativePart = true;
            if (ev.body() != null && !ev.body().isBlank()) {
              if (partBodies.length() > 0) partBodies.append('\n');
              partBodies.append(ev.body());
            }
          }
        }
        if (seenParts > 0) {
          splitEarlyBlocked = hasNegativePart;
          reviewVerdict = hasNegativePart ? "CHANGES_REQUESTED" : "PARTIAL";
          reviewCoverage =
              hasNegativePart
                  ? ("分片独立复核提前阻断（已审 " + seenParts + " 片）")
                  : ("分片独立复核未完整收口（已见 " + seenParts + " 片）");
          reviewBody = sanitizePublicText(partBodies.toString());
        }
      }

      List<ExternalHubModels.BlockerItem> blockers =
          extractBlockers(reviewBody, diffFiles, prevBlockerKeys);
      int newCount = 0;
      int legacyCount = 0;
      Set<String> currentKeys = new LinkedHashSet<>();
      for (ExternalHubModels.BlockerItem b : blockers) {
        currentKeys.add(b.blockerKey());
        if ("LEGACY".equals(b.origin())) {
          legacyCount += 1;
        } else {
          newCount += 1;
        }
      }
      int resolvedCount = 0;
      boolean completeVerdict = reviewMatchesPatch
          && ("PASS".equals(reviewVerdict) || "CHANGES_REQUESTED".equals(reviewVerdict));
      if (prevBlockerKeys != null && completeVerdict) {
        for (String pk : prevBlockerKeys) {
          if (!currentKeys.contains(pk)) {
            resolvedCount += 1;
          }
        }
      }
      if (completeVerdict) {
        prevBlockerKeys = currentKeys;
      } else if (splitEarlyBlocked && !currentKeys.isEmpty()) {
        Set<String> merged = new LinkedHashSet<>();
        if (prevBlockerKeys != null) {
          merged.addAll(prevBlockerKeys);
        }
        merged.addAll(currentKeys);
        prevBlockerKeys = merged;
      }

      String revDecision = "";
      boolean revDecisionValid = false;
      if (decisionViews != null) {
        for (ExternalHubModels.DecisionView dv : decisionViews) {
          if (dv != null && p.sha256().equals(dv.patchSha256())) {
            revDecision = dv.decision();
            revDecisionValid = dv.valid();
          }
        }
      }

      records.add(
          new ExternalHubModels.RevisionRecord(
              round,
              revisionId,
              baseline,
              p.sha256(),
              p.label(),
              patchSummary,
              diffFileCount,
              diffFiles,
              reviewSha,
              reviewVerdict,
              reviewCoverage,
              reviewMatchesPatch,
              blockers,
              newCount,
              legacyCount,
              resolvedCount,
              revDecision,
              revDecisionValid,
              p.createdAt(),
              p.sha256().equals(latestPatchSha)));
    }
    return List.copyOf(records);
  }

  private record WindowSelection(
      List<ExternalHubModels.EventView> events, ExternalHubModels.EventWindow window) {}

  private static boolean isReviewPartEvent(ExternalHubModels.EventView e) {
    if (e == null) {
      return false;
    }
    if ("hub-autonomy".equals(e.source()) || "codex-dispatch".equals(e.source())) {
      return false;
    }
    if (e.source() != null && e.source().startsWith("review-part|")) {
      return true;
    }
    String title = e.title() == null ? "" : e.title().trim();
    return REVIEW_PART_TITLE.matcher(title).matches();
  }

  private static String detectEventVerdict(ExternalHubModels.EventView e) {
    if (e == null) {
      return "";
    }
    String body = e.body() == null ? "" : e.body();
    for (String rawLine : body.split("\\r?\\n")) {
      String tr = rawLine.trim();
      if (tr.isEmpty()) {
        continue;
      }
      if (tr.matches("^[0-9a-fA-F]{40,64}$")
          || tr.matches("(?i)^(?:[a-z0-9_.-]*(?:sha256|hash)\\s*[:=]|(?:COVERED|FULL_PATCH)\\s*[:=\\s]\\s*[0-9a-f]{32,64}).*$")) {
        continue;
      }
      String up = tr.toUpperCase();
      if (up.startsWith("CHANGES_REQUESTED")) return "CHANGES_REQUESTED";
      if (up.startsWith("BLOCK")) return "BLOCK";
      if (up.startsWith("FAIL")) return "FAIL";
      if (up.startsWith("PASS")) return "PASS";
      break;
    }
    String title = e.title() == null ? "" : e.title();
    if (title.contains("CHANGES_REQUESTED") || title.contains("需修改")) return "CHANGES_REQUESTED";
    if (title.contains("BLOCK") || title.contains("阻断")) return "BLOCK";
    if (title.contains("QUOTA") || "QUOTA_5H".equalsIgnoreCase(e.reasonCode()) || "QUOTA_EXHAUSTED".equalsIgnoreCase(e.reasonCode())) {
      return "QUOTA";
    }
    if (title.contains("FAIL") || title.contains("未通过") || title.contains("不通过") || badFinal(e)) {
      return "FAIL";
    }
    if (title.contains("PASS") || title.contains("通过")) return "PASS";
    return "";
  }

  private static int countBlockingLines(String body) {
    if (body == null || body.isBlank()) {
      return 0;
    }
    int count = 0;
    for (String line : body.split("\\r?\\n")) {
      if (line.trim().matches("(?i)^(?:[-*•]\\s*|\\d+[.)、]\\s*)?BLOCK\\s*[:：]\\s*.+$")) {
        count += 1;
      }
    }
    return count;
  }

  private static String summarizePublicBody(String body, String fallback) {
    String clean = sanitizePublicText(body);
    if (!clean.isBlank()) {
      for (String raw : clean.split("\\r?\\n")) {
        String tr = raw.trim();
        if (tr.isEmpty()) continue;
        if (tr.matches("^[0-9a-fA-F]{40,64}$")) continue;
        if (tr.matches("(?i)^(?:COVERED|FULL_PATCH|patch_?sha256|review_?sha256)\\b.*")) continue;
        if (tr.equals("@@REPORT") || tr.equals("@@END") || tr.startsWith("@@EDIT ")) continue;
        return tr.length() > 180 ? tr.substring(0, 178) + " …" : tr;
      }
    }
    String fb = sanitizePublicText(fallback).trim();
    return fb.length() > 180 ? fb.substring(0, 178) + " …" : fb;
  }

  private static final class MutableReviewRound {
    String time = "";
    long sortSeq = Long.MAX_VALUE;
    String verdict = "";
    int blocking = 0;
    String client = "";
    String model = "";
    String sessionId = "";
    String fallbackSessionId = "";
    String attemptId = "";
    String fallbackAttemptId = "";
    String patchSha256 = "";
    String reviewSha256 = "";
    String source = "";
    String eventId = "";
    String wholeReviewEventId = "";
    String terminalEventId = "";
    String body = "";
    String title = "";
    ExternalHubModels.TokenView tokens = null;
    boolean hasReceipt = false;
    int partCount = 0;
    int lastPartIndex = 0;
    int expectedPartTotal = 0;
    int reviewCycle = -1;
    boolean partRejected = false;
    boolean closed = false;
    final Set<Integer> seenPartIndices = new LinkedHashSet<>();
    final Set<String> partAttemptIds = new LinkedHashSet<>();
  }

  private static boolean isNegativeVerdict(String v) {
    if (v == null || v.isBlank()) return false;
    String u = v.trim().toUpperCase();
    return "CHANGES_REQUESTED".equals(u) || "BLOCK".equals(u) || "FAIL".equals(u)
        || "FAILED".equals(u) || "ERROR".equals(u) || "REJECTED".equals(u) || "QUOTA".equals(u);
  }

  private static boolean isPositiveVerdict(String v) {
    if (v == null || v.isBlank()) return false;
    String u = v.trim().toUpperCase();
    return "PASS".equals(u) || "APPROVED".equals(u) || "OK".equals(u);
  }

  private static boolean verdictsConflict(String a, String b) {
    return (isPositiveVerdict(a) && isNegativeVerdict(b))
        || (isNegativeVerdict(a) && isPositiveVerdict(b));
  }

  private static boolean isReviewCycleBoundary(ExternalHubModels.EventView e) {
    String st = stageOf(e);
    if (st.isBlank() || "review".equals(st)) return false;
    String tp = e.type() == null ? "" : e.type().trim().toLowerCase();
    return "implement".equals(st) || "revise".equals(st) || "develop".equals(st) || "fix".equals(st)
        || "patch".equals(tp) || "deliver".equals(tp) || "terminal".equals(tp);
  }

  private static String extractEventPatchSha(ExternalHubModels.EventView e) {
    String body = e == null || e.body() == null ? "" : e.body();
    String standalone = "";
    int seen = 0;
    for (String raw : body.split("\\r?\\n")) {
      String tr = raw.trim();
      if (tr.isEmpty()) continue;
      seen++;
      var m = PATCH_SHA_LINE.matcher(tr);
      if (m.matches()) return m.group(1).toLowerCase();
      if (standalone.isEmpty() && seen <= 6 && tr.matches("^[0-9a-fA-F]{64}$")) {
        standalone = tr.toLowerCase();
      }
      if (seen >= 40) break;
    }
    return standalone;
  }

  private static String extractEventReviewSha(ExternalHubModels.EventView e) {
    String body = e == null || e.body() == null ? "" : e.body();
    int seen = 0;
    for (String raw : body.split("\\r?\\n")) {
      String tr = raw.trim();
      if (tr.isEmpty()) continue;
      var m = REVIEW_SHA_LINE.matcher(tr);
      if (m.matches()) return m.group(1).toLowerCase();
      if (++seen >= 40) break;
    }
    return "";
  }

  private static int[] extractPartFraction(ExternalHubModels.EventView e) {
    for (String text : List.of(e.source() == null ? "" : e.source(), e.title() == null ? "" : e.title())) {
      var m = PART_FRACTION.matcher(text);
      while (m.find()) {
        int idx = Integer.parseInt(m.group(1));
        int total = Integer.parseInt(m.group(2));
        if (idx >= 1 && total >= idx && total <= 50) return new int[] {idx, total};
      }
    }
    return new int[] {0, 0};
  }

  private static boolean attemptConflicts(MutableReviewRound c, String evAttempt) {
    return !evAttempt.isBlank() && !c.attemptId.isBlank() && !evAttempt.equals(c.attemptId);
  }

  private static boolean shaConflicts(MutableReviewRound c, String patchSha, String reviewSha) {
    if (!patchSha.isBlank() && !c.patchSha256.isBlank() && !patchSha.equalsIgnoreCase(c.patchSha256)) {
      return true;
    }
    return !reviewSha.isBlank() && !c.reviewSha256.isBlank() && !reviewSha.equalsIgnoreCase(c.reviewSha256);
  }

  private static boolean receiptConflicts(MutableReviewRound c, MutableReviewRound r) {
    if (c.hasReceipt || attemptConflicts(c, r.attemptId) || shaConflicts(c, r.patchSha256, r.reviewSha256)) {
      return true;
    }
    if (isPositiveVerdict(r.verdict) && (c.partRejected || isNegativeVerdict(c.verdict))) return true;
    return (!c.wholeReviewEventId.isBlank() || c.partCount == 0) && verdictsConflict(r.verdict, c.verdict);
  }

  private static void applyReceipt(MutableReviewRound dst, MutableReviewRound r) {
    dst.hasReceipt = true;
    dst.closed = true;
    dst.reviewSha256 = r.reviewSha256;
    dst.patchSha256 = firstNonBlank(r.patchSha256, dst.patchSha256);
    dst.verdict = firstNonBlank(r.verdict, dst.verdict);
    dst.blocking = r.blocking;
    dst.client = firstNonBlank(r.client, dst.client);
    dst.model = firstNonBlank(r.model, dst.model);
    dst.sessionId = firstNonBlank(r.sessionId, dst.sessionId);
    dst.attemptId = firstNonBlank(r.attemptId, dst.attemptId);
    dst.source = firstNonBlank(r.source, dst.source);
    dst.time = firstNonBlank(r.time, dst.time);
    dst.body = firstNonBlank(r.body, dst.body);
    dst.title = firstNonBlank(r.title, dst.title);
  }

  private List<ExternalHubModels.ReviewVersionView> deriveReviewVersions(
      Path runDir,
      JsonNode manifest,
      List<ExternalHubModels.EventView> allEvents,
      Bundle latestBundle) {
    List<MutableReviewRound> receipts = new ArrayList<>();
    List<ArtifactRef> receiptRefs = new ArrayList<>();
    for (JsonNode a : manifest.path("artifacts")) {
      if ("receipt".equals(text(a, "kind")) && "review".equals(text(a, "stage"))) {
        receiptRefs.add(
            new ArtifactRef(
                "receipt", text(a, "sha256"), text(a, "file"), text(a, "stage"),
                text(a, "label"), a.path("bytes").asLong(0), text(a, "createdAt")));
      }
    }
    receiptRefs.sort(Comparator.comparing(ArtifactRef::createdAt).thenComparing(ArtifactRef::sha256));
    Path artifactsDir = null;
    try {
      artifactsDir = safeChild(runDir, "artifacts");
    } catch (ResponseStatusException ignored) {
      artifactsDir = null;
    }
    Set<String> seenReceiptShas = new LinkedHashSet<>();
    for (ArtifactRef rec : receiptRefs) {
      if (artifactsDir == null || !ARTIFACT_FILE.matcher(rec.file()).matches() || !rec.file().endsWith(".json")) {
        continue;
      }
      try {
        byte[] bytes = readBytes(safeChild(artifactsDir, rec.file()));
        String actualSha = sha256(bytes);
        if (!seenReceiptShas.add(actualSha)) continue;
        JsonNode n = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        MutableReviewRound r = new MutableReviewRound();
        r.hasReceipt = true;
        r.closed = true;
        r.reviewSha256 = actualSha;
        r.patchSha256 = text(n, "patchSha256").trim();
        r.verdict = text(n, "verdict");
        r.blocking = Math.max(0, n.path("blocking").asInt(0));
        r.model = text(n, "model");
        r.sessionId = text(n, "sessionId").trim();
        r.attemptId = text(n, "attemptId").trim();
        r.source = text(n, "source");
        String runtime = text(n, "runtime");
        String agent = text(n, "agent");
        if (!agent.isBlank()) r.client = canonicalAgent(agent);
        else if ("CLAUDE_CODE".equalsIgnoreCase(runtime)) r.client = "Claude Code";
        else if ("ANTIGRAVITY".equalsIgnoreCase(runtime)) r.client = "Antigravity";
        else r.client = runtime;
        r.time = firstNonBlank(text(n, "receivedAt"), rec.createdAt());
        r.body = sanitizePublicText(text(n, "body"));
        r.title = rec.label();
        receipts.add(r);
      } catch (IOException | RuntimeException ignored) {
        // 单份损坏回执不影响其余版本
      }
    }

    List<MutableReviewRound> rounds = new ArrayList<>();
    int reviewCycle = 0;
    boolean sawReviewInCycle = false;
    for (ExternalHubModels.EventView e : allEvents) {
      if (e == null || "usage".equals(e.type())) continue;
      boolean part = isReviewPartEvent(e);
      boolean wholeReview = "review".equals(e.type()) && !part;
      boolean reviewTerminal = "terminal".equals(e.type()) && "review".equals(stageOf(e)) && !part;
      if (!wholeReview && !reviewTerminal && !part) {
        if (sawReviewInCycle && isReviewCycleBoundary(e)) {
          reviewCycle += 1;
          sawReviewInCycle = false;
        }
        continue;
      }
      sawReviewInCycle = true;
      String evAttempt = e.attemptId() == null ? "" : e.attemptId().trim();
      String evSession = e.sessionId() == null ? "" : e.sessionId().trim();
      String evPatchSha = extractEventPatchSha(e);
      String evReviewSha = extractEventReviewSha(e);
      String evVerdict = detectEventVerdict(e);
      String evCleanBody = sanitizePublicText(e.body());
      int[] frac = part ? extractPartFraction(e) : new int[] {0, 0};
      int partIdx = frac[0];
      int partTotal = frac[1];

      MutableReviewRound match = null;
      if (wholeReview) {
        if (!evAttempt.isBlank()) {
          for (MutableReviewRound c : rounds) {
            if (c.wholeReviewEventId.isBlank()
                && (evAttempt.equals(c.attemptId) || c.partAttemptIds.contains(evAttempt))
                && !shaConflicts(c, evPatchSha, evReviewSha)
                && !(isPositiveVerdict(evVerdict) && c.partRejected)) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !evSession.isBlank()) {
          for (MutableReviewRound c : rounds) {
            if (c.wholeReviewEventId.isBlank()
                && evSession.equals(c.sessionId)
                && !attemptConflicts(c, evAttempt)
                && !shaConflicts(c, evPatchSha, evReviewSha)
                && !(isPositiveVerdict(evVerdict) && c.partRejected)) {
              match = c;
              break;
            }
          }
        }
        if (match == null) {
          for (int i = rounds.size() - 1; i >= 0; i--) {
            MutableReviewRound c = rounds.get(i);
            if (c.reviewCycle != reviewCycle || c.closed) break;
            if (c.partCount > 0 && c.wholeReviewEventId.isBlank()
                && !attemptConflicts(c, evAttempt)
                && !shaConflicts(c, evPatchSha, evReviewSha)
                && !(isPositiveVerdict(evVerdict) && c.partRejected)) {
              match = c;
              break;
            }
          }
        }
      } else if (reviewTerminal) {
        if (!evAttempt.isBlank()) {
          for (MutableReviewRound c : rounds) {
            if (c.terminalEventId.isBlank()
                && (evAttempt.equals(c.attemptId) || c.partAttemptIds.contains(evAttempt))
                && !shaConflicts(c, evPatchSha, evReviewSha)) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !evSession.isBlank()) {
          for (MutableReviewRound c : rounds) {
            if (c.terminalEventId.isBlank()
                && evSession.equals(c.sessionId)
                && !attemptConflicts(c, evAttempt)
                && !shaConflicts(c, evPatchSha, evReviewSha)) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !evReviewSha.isBlank()) {
          for (MutableReviewRound c : rounds) {
            if (c.terminalEventId.isBlank()
                && evReviewSha.equalsIgnoreCase(c.reviewSha256)
                && !attemptConflicts(c, evAttempt)) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !rounds.isEmpty()) {
          MutableReviewRound c = rounds.get(rounds.size() - 1);
          if (c.reviewCycle == reviewCycle && c.terminalEventId.isBlank()
              && !attemptConflicts(c, evAttempt)
              && (evSession.isBlank() || c.sessionId.isBlank() || evSession.equals(c.sessionId))
              && !shaConflicts(c, evPatchSha, evReviewSha)
              && !(isPositiveVerdict(evVerdict) && c.partRejected)
              && (!verdictsConflict(c.verdict, evVerdict)
                  || (c.partCount > 0 && c.wholeReviewEventId.isBlank() && isNegativeVerdict(evVerdict)))) {
            match = c;
          }
        }
      } else {
        if (!evAttempt.isBlank()) {
          for (int i = rounds.size() - 1; i >= 0; i--) {
            MutableReviewRound c = rounds.get(i);
            if ((evAttempt.equals(c.attemptId) || c.partAttemptIds.contains(evAttempt))
                && !shaConflicts(c, evPatchSha, evReviewSha)
                && (partIdx == 0 || !c.seenPartIndices.contains(partIdx))
                && !(isNegativeVerdict(evVerdict) && isPositiveVerdict(c.verdict) && !c.wholeReviewEventId.isBlank())) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !evPatchSha.isBlank()) {
          for (int i = rounds.size() - 1; i >= 0; i--) {
            MutableReviewRound c = rounds.get(i);
            if (c.reviewCycle != reviewCycle) break;
            if (!c.closed && evPatchSha.equalsIgnoreCase(c.patchSha256)
                && (partIdx == 0 || !c.seenPartIndices.contains(partIdx))
                && (partTotal == 0 || c.expectedPartTotal == 0 || partTotal == c.expectedPartTotal)
                && !(partIdx == 0 && c.partRejected && isPositiveVerdict(evVerdict))) {
              match = c;
              break;
            }
          }
        }
        if (match == null && !rounds.isEmpty()) {
          MutableReviewRound c = rounds.get(rounds.size() - 1);
          if (c.reviewCycle == reviewCycle && !c.closed && c.partCount > 0
              && c.wholeReviewEventId.isBlank() && c.terminalEventId.isBlank()
              && !shaConflicts(c, evPatchSha, evReviewSha)
              && (partTotal == 0 || c.expectedPartTotal == 0 || partTotal == c.expectedPartTotal)
              && !(c.partRejected && isPositiveVerdict(evVerdict))
              && (partIdx > 0
                  ? !c.seenPartIndices.contains(partIdx)
                  : (c.expectedPartTotal == 0 || c.partCount < c.expectedPartTotal))) {
            match = c;
          }
        }
      }

      if (match == null) {
        match = new MutableReviewRound();
        match.reviewCycle = reviewCycle;
        rounds.add(match);
      }
      if (e.seq() > 0L && e.seq() < match.sortSeq) match.sortSeq = e.seq();
      if (match.time.isBlank() || (!e.time().isBlank() && e.time().compareTo(match.time) > 0)) {
        match.time = e.time();
      }
      if (match.patchSha256.isBlank() && !evPatchSha.isBlank()) match.patchSha256 = evPatchSha;
      if (match.reviewSha256.isBlank() && !evReviewSha.isBlank()) match.reviewSha256 = evReviewSha;
      if (e.tokens() != null && e.tokens().known()
          && (match.tokens == null || !match.tokens.known() || wholeReview)) {
        match.tokens = e.tokens();
      }

      if (wholeReview) {
        match.closed = true;
        match.wholeReviewEventId = e.eventId();
        match.eventId = e.eventId();
        if (!evAttempt.isBlank()) match.attemptId = evAttempt;
        if (!evSession.isBlank()) match.sessionId = evSession;
        if (!e.agent().isBlank()) match.client = canonicalAgent(e.agent());
        if (!e.model().isBlank()) match.model = e.model();
        if (!e.source().isBlank()) match.source = e.source();
        if (!e.title().isBlank()) match.title = e.title();
        if (!evVerdict.isBlank()) match.verdict = evVerdict;
        match.blocking = countBlockingLines(e.body());
        if (!evCleanBody.isBlank()) match.body = evCleanBody;
      } else if (reviewTerminal) {
        match.closed = true;
        match.terminalEventId = e.eventId();
        if (match.eventId.isBlank()) match.eventId = e.eventId();
        if (match.attemptId.isBlank() && !evAttempt.isBlank()) match.attemptId = evAttempt;
        if (match.sessionId.isBlank() && !evSession.isBlank()) match.sessionId = evSession;
        if (match.client.isBlank() && !e.agent().isBlank()) match.client = canonicalAgent(e.agent());
        if (match.model.isBlank() && !e.model().isBlank()) match.model = e.model();
        if (match.source.isBlank() && !e.source().isBlank()) match.source = e.source();
        if (match.title.isBlank() && !e.title().isBlank()) match.title = e.title();
        if (match.wholeReviewEventId.isBlank()) {
          boolean incompletePart =
              match.partCount > 0 && (match.expectedPartTotal == 0 || match.partCount < match.expectedPartTotal);
          if (!evVerdict.isBlank() && !(isPositiveVerdict(evVerdict) && (match.partRejected || incompletePart))) {
            match.verdict = evVerdict;
          }
          int blks = countBlockingLines(e.body());
          if (blks > match.blocking) match.blocking = blks;
          if (match.body.isBlank() && !evCleanBody.isBlank()) match.body = evCleanBody;
        }
      } else {
        match.partCount += 1;
        if (partIdx > 0) {
          match.seenPartIndices.add(partIdx);
          match.lastPartIndex = Math.max(match.lastPartIndex, partIdx);
        }
        if (partTotal > 0 && match.expectedPartTotal == 0) match.expectedPartTotal = partTotal;
        if (!evAttempt.isBlank()) {
          match.partAttemptIds.add(evAttempt);
          if (match.fallbackAttemptId.isBlank()) match.fallbackAttemptId = evAttempt;
        }
        if (!evSession.isBlank() && match.fallbackSessionId.isBlank()) match.fallbackSessionId = evSession;
        if (match.eventId.isBlank()) match.eventId = e.eventId();
        if (match.client.isBlank() && !e.agent().isBlank()) match.client = canonicalAgent(e.agent());
        if (match.model.isBlank() && !e.model().isBlank()) match.model = e.model();
        if (match.source.isBlank() && !e.source().isBlank()) match.source = e.source();
        if (match.title.isBlank() && !e.title().isBlank()) match.title = e.title();
        if (isNegativeVerdict(evVerdict)) match.partRejected = true;
        if (match.wholeReviewEventId.isBlank()) {
          if (isNegativeVerdict(evVerdict)) match.verdict = evVerdict;
          match.blocking += countBlockingLines(e.body());
          String partLine =
              (e.title().isBlank() ? ("分片 " + match.partCount) : e.title())
                  + (evVerdict.isBlank() ? "" : "：" + evVerdict);
          match.body = match.body.isBlank() ? partLine : (match.body + "\n" + partLine);
        }
      }
    }

    for (MutableReviewRound r : receipts) {
      MutableReviewRound hit = null;
      for (MutableReviewRound c : rounds) {
        if (!receiptConflicts(c, r) && !r.reviewSha256.isBlank()
            && r.reviewSha256.equalsIgnoreCase(c.reviewSha256)) {
          hit = c;
          break;
        }
      }
      if (hit == null && !r.attemptId.isBlank()) {
        for (MutableReviewRound c : rounds) {
          if (!receiptConflicts(c, r)
              && (r.attemptId.equals(c.attemptId) || c.partAttemptIds.contains(r.attemptId))) {
            hit = c;
            break;
          }
        }
      }
      if (hit == null && !r.sessionId.isBlank()) {
        for (MutableReviewRound c : rounds) {
          if (!receiptConflicts(c, r) && r.sessionId.equals(c.sessionId)) {
            hit = c;
            break;
          }
        }
      }
      if (hit == null && !r.body.isBlank()) {
        String rb = r.body.trim();
        for (MutableReviewRound c : rounds) {
          if (!receiptConflicts(c, r)
              && (r.sessionId.isBlank() || c.sessionId.isBlank() || r.sessionId.equals(c.sessionId))
              && !c.body.isBlank() && rb.equals(c.body.trim())) {
            hit = c;
            break;
          }
        }
      }
      if (hit == null && !r.patchSha256.isBlank()) {
        MutableReviewRound fb = null;
        for (MutableReviewRound c : rounds) {
          if (!receiptConflicts(c, r)
              && (r.sessionId.isBlank() || c.sessionId.isBlank() || r.sessionId.equals(c.sessionId))
              && r.patchSha256.equalsIgnoreCase(c.patchSha256)) {
            if (!c.wholeReviewEventId.isBlank()) {
              hit = c;
              break;
            }
            if (fb == null) fb = c;
          }
        }
        if (hit == null) hit = fb;
      }
      if (hit != null) applyReceipt(hit, r);
      else rounds.add(r);
    }

    if (rounds.isEmpty()) return List.of();
    rounds.sort(
        Comparator.comparing((MutableReviewRound r) -> r.time == null ? "" : r.time)
            .thenComparingLong(r -> r.sortSeq)
            .thenComparing(r -> r.reviewSha256 == null ? "" : r.reviewSha256)
            .thenComparing(r -> r.eventId == null ? "" : r.eventId));

    String latestReviewSha =
        latestBundle != null && latestBundle.review() != null && latestBundle.review().present()
            ? latestBundle.review().sha256()
            : "";
    int currentIdx = -1;
    if (!latestReviewSha.isBlank()) {
      for (int i = 0; i < rounds.size(); i++) {
        if (latestReviewSha.equals(rounds.get(i).reviewSha256)) {
          currentIdx = i;
          break;
        }
      }
    }
    if (currentIdx < 0) currentIdx = rounds.size() - 1;

    List<ExternalHubModels.ReviewVersionView> out = new ArrayList<>(rounds.size());
    for (int i = 0; i < rounds.size(); i++) {
      MutableReviewRound r = rounds.get(i);
      int ver = i + 1;
      String bodyText = r.body == null ? "" : r.body;
      if (bodyText.length() > 8000) {
        bodyText = bodyText.substring(0, 8000) + "\n…（正文过长已截断）";
      }
      out.add(
          new ExternalHubModels.ReviewVersionView(
              ver,
              "复核 v" + ver,
              r.time,
              r.verdict,
              r.blocking,
              r.client,
              r.model,
              firstNonBlank(r.sessionId, r.fallbackSessionId),
              firstNonBlank(r.attemptId, r.fallbackAttemptId),
              r.patchSha256,
              r.reviewSha256,
              r.source,
              r.eventId,
              summarizePublicBody(bodyText, r.title),
              bodyText,
              r.tokens,
              i == currentIdx,
              ver > 1 ? ver - 1 : 0));
    }
    return List.copyOf(out);
  }

  private ExternalHubModels.MeteringGap buildMeteringGap(
      EventLoadResult eventLoad, ExternalHubModels.UsageView usage) {
    ExternalHubModels.UsageLedger ledger = usage == null ? null : usage.ledger();
    String usageSource = "服务端全量账本快照（客户端观测回执，按工单/会话/事件去重）";
    int unknownCount = ledger == null ? 0 : ledger.unknownCount();
    boolean incomplete =
        eventLoad.scanCapped()
            || eventLoad.omittedEssential() > 0
            || (ledger != null
                && ledger.reconciliation() != null
                && ledger.reconciliation().incompleteRecords());
    long unexplainedDelta =
        ledger != null && ledger.reconciliation() != null
            ? ledger.reconciliation().unexplainedDelta()
            : 0L;
    boolean hasGap = incomplete || unknownCount > 0 || unexplainedDelta != 0L;
    List<String> reasons = new ArrayList<>();
    if (eventLoad.scanCapped()) {
      reasons.add("事件目录触及安全扫描上限，部分记录未加载，当前用量可能不全");
    } else if (eventLoad.omittedEssential() > 0) {
      reasons.add("事件超限裁剪时省略了 " + eventLoad.omittedEssential() + " 条必要事件，当前用量可能不全");
    } else if (eventLoad.omittedOrdinary() > 0) {
      reasons.add("已按上限省略 " + eventLoad.omittedOrdinary() + " 条较早普通工具/步骤，必要计量回执均已保留");
    }
    if (unknownCount > 0) {
      reasons.add("另有 " + unknownCount + " 项调用未上报/未确认 Token（未按 0 计）");
    }
    if (unexplainedDelta != 0L) {
      reasons.add("既有总量与可追溯明细存在差额 " + unexplainedDelta + " Token");
    }
    String reasonText =
        reasons.isEmpty() ? "全量事件已覆盖，暂无已知计量缺口" : String.join("；", reasons);
    int uncoveredCount =
        eventLoad.scanCapped()
            ? Math.max(1, eventLoad.omittedTotal() + unknownCount)
            : (eventLoad.omittedEssential() + unknownCount);
    return new ExternalHubModels.MeteringGap(
        hasGap, usageSource, reasonText, uncoveredCount, eventLoad.uncoveredRange());
  }

  // 详情和 SSE 共用实例代号。Hub 重启后旧游标会走窗口重建，不能跨项目或工单复用。
  private String cursorScope(String pid, String rid) {
    String p = pid == null ? "" : pid;
    String r = rid == null ? "" : rid;
    String raw = p.length() + ":" + p + ":" + r;
    String enc =
        java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    return seqEpoch + "." + enc;
  }

  private WindowSelection selectEventWindow(
      String pid,
      String rid,
      List<ExternalHubModels.EventView> all,
      EventLoadResult eventLoad,
      String after,
      ExternalHubModels.MeteringGap meteringGap) {
    String scope = cursorScope(pid, rid);
    long maxSeq = 0L;
    String lastTime = "";
    String lastAnchor = "|";
    for (ExternalHubModels.EventView e : all) {
      if (e.seq() > maxSeq) {
        maxSeq = e.seq();
      }
      if (lastAnchor.equals("|") || e.time().compareTo(lastTime) >= 0) {
        lastTime = e.time();
        lastAnchor = eventAnchor(e);
      }
    }
    String nextCursor = "v2:after:" + scope + ":" + maxSeq + ":" + lastAnchor;

    String raw = after == null ? "" : after.trim();
    if (!raw.startsWith("v2:")) {
      // 原详情接口或旧格式游标：保持 100% 向后兼容，返回完整事件列表。
      return new WindowSelection(
          all,
          new ExternalHubModels.EventWindow(
              "full",
              false,
              false,
              nextCursor,
              "",
              false,
              eventLoad.totalUniqueScanned(),
              all.size(),
              all.size(),
              0,
              eventLoad.truncated(),
              eventLoad.scanCapped(),
              eventLoad.omittedTotal(),
              eventLoad.coveredFromTime(),
              eventLoad.coveredToTime(),
              eventLoad.coveredFromSeq(),
              eventLoad.coveredToSeq(),
              eventLoad.fullFromTime(),
              eventLoad.fullToTime(),
              eventLoad.fullFromSeq(),
              eventLoad.fullToSeq(),
              meteringGap));
    }

    if (raw.startsWith("v2:after:")) {
      String rest = raw.substring("v2:after:".length());
      String[] parts = rest.split(":", 3);
      if (parts.length >= 2 && scope.equals(parts[0])) {
        long afterSeq = parsePositiveLong(parts[1], -1L);
        if (afterSeq >= 0L && afterSeq <= maxSeq) {
          List<ExternalHubModels.EventView> delta = new ArrayList<>();
          for (ExternalHubModels.EventView e : all) {
            if (e.seq() > afterSeq) {
              delta.add(e);
            }
          }
          delta.sort(
              Comparator.comparing(ExternalHubModels.EventView::time)
                  .thenComparingLong(ExternalHubModels.EventView::seq)
                  .thenComparing(ExternalHubModels.EventView::eventId));
          String deltaNextCursor = nextCursor;
          return new WindowSelection(
              delta,
              new ExternalHubModels.EventWindow(
                  "after",
                  true,
                  false,
                  deltaNextCursor,
                  "",
                  false,
                  eventLoad.totalUniqueScanned(),
                  all.size(),
                  delta.size(),
                  0,
                  eventLoad.truncated(),
                  eventLoad.scanCapped(),
                  eventLoad.omittedTotal(),
                  eventLoad.coveredFromTime(),
                  eventLoad.coveredToTime(),
                  eventLoad.coveredFromSeq(),
                  eventLoad.coveredToSeq(),
                  eventLoad.fullFromTime(),
                  eventLoad.fullToTime(),
                  eventLoad.fullFromSeq(),
                  eventLoad.fullToSeq(),
                  meteringGap));
        }
      }
      // 服务端重启或游标失效：自动回落到结论优先初始化窗口并告知前端重置游标。
      return buildInitWindow(all, eventLoad, DEFAULT_INIT_ORDINARY_LIMIT, nextCursor, true, meteringGap, scope);
    }

    if (raw.startsWith("v2:before:")) {
      String rest = raw.substring("v2:before:".length());
      String[] parts = rest.split(":", 3);
      if (parts.length >= 2 && scope.equals(parts[0])) {
        long beforeSeq = parsePositiveLong(parts[1], -1L);
        int limit = DEFAULT_HISTORY_PAGE_LIMIT;
        if (parts.length >= 3 && parts[2].startsWith("limit=")) {
          limit = clampPageLimit(parsePositiveInt(parts[2].substring("limit=".length()), DEFAULT_HISTORY_PAGE_LIMIT));
        }
        if (beforeSeq > 0L && maxSeq > 0L && beforeSeq <= maxSeq + 1L) {
          List<ExternalHubModels.EventView> earlier = new ArrayList<>();
          for (ExternalHubModels.EventView e : all) {
            if (e.seq() > 0L && e.seq() < beforeSeq) {
              earlier.add(e);
            }
          }
          earlier.sort(Comparator.comparingLong(ExternalHubModels.EventView::seq));
          int totalEarlier = earlier.size();
          int fromIdx = Math.max(0, totalEarlier - limit);
          List<ExternalHubModels.EventView> page = new ArrayList<>(earlier.subList(fromIdx, totalEarlier));
          long minReturnedSeq = page.isEmpty() ? 0L : page.get(0).seq();
          int remainingBefore = fromIdx;
          boolean hasOlder = remainingBefore > 0 && minReturnedSeq > 1L;
          String nextBefore =
              hasOlder
                  ? ("v2:before:" + scope + ":" + minReturnedSeq + ":limit=" + limit)
                  : "";
          page.sort(
              Comparator.comparing(ExternalHubModels.EventView::time)
                  .thenComparingLong(ExternalHubModels.EventView::seq)
                  .thenComparing(ExternalHubModels.EventView::eventId));
          return new WindowSelection(
              page,
              new ExternalHubModels.EventWindow(
                  "before",
                  true,
                  false,
                  "",
                  nextBefore,
                  hasOlder,
                  eventLoad.totalUniqueScanned(),
                  all.size(),
                  page.size(),
                  remainingBefore,
                  eventLoad.truncated(),
                  eventLoad.scanCapped(),
                  eventLoad.omittedTotal(),
                  eventLoad.coveredFromTime(),
                  eventLoad.coveredToTime(),
                  eventLoad.coveredFromSeq(),
                  eventLoad.coveredToSeq(),
                  eventLoad.fullFromTime(),
                  eventLoad.fullToTime(),
                  eventLoad.fullFromSeq(),
                  eventLoad.fullToSeq(),
                  meteringGap));
        }
      }
      return buildInitWindow(all, eventLoad, DEFAULT_INIT_ORDINARY_LIMIT, nextCursor, true, meteringGap, scope);
    }

    int initLimit = DEFAULT_INIT_ORDINARY_LIMIT;
    int idx = raw.indexOf("limit=");
    if (idx >= 0) {
      initLimit = clampPageLimit(parsePositiveInt(raw.substring(idx + "limit=".length()), DEFAULT_INIT_ORDINARY_LIMIT));
    }
    return buildInitWindow(all, eventLoad, initLimit, nextCursor, false, meteringGap, scope);
  }

  /** 结论优先窗口：先返回全部主干/结论事件与最近 N 条工具/步骤，其余历史按 beforeCursor 增量展开。 */
  private WindowSelection buildInitWindow(
      List<ExternalHubModels.EventView> all,
      EventLoadResult eventLoad,
      int ordinaryLimit,
      String nextCursor,
      boolean cursorReset,
      ExternalHubModels.MeteringGap meteringGap,
      String scope) {
    List<Integer> ordinaryIndices = new ArrayList<>();
    for (int i = 0; i < all.size(); i++) {
      ExternalHubModels.EventView e = all.get(i);
      if (!isCoreEssentialEvent(e) && !isSecondaryEssentialEvent(e)) {
        ordinaryIndices.add(i);
      }
    }
    if (ordinaryIndices.size() <= ordinaryLimit) {
      return new WindowSelection(
          all,
          new ExternalHubModels.EventWindow(
              "init",
              true,
              cursorReset,
              nextCursor,
              "",
              false,
              eventLoad.totalUniqueScanned(),
              all.size(),
              all.size(),
              0,
              eventLoad.truncated(),
              eventLoad.scanCapped(),
              eventLoad.omittedTotal(),
              eventLoad.coveredFromTime(),
              eventLoad.coveredToTime(),
              eventLoad.coveredFromSeq(),
              eventLoad.coveredToSeq(),
              eventLoad.fullFromTime(),
              eventLoad.fullToTime(),
              eventLoad.fullFromSeq(),
              eventLoad.fullToSeq(),
              meteringGap));
    }
    ordinaryIndices.sort(Comparator.comparingLong(i -> all.get(i).seq()));
    int omittedCount = ordinaryIndices.size() - ordinaryLimit;
    boolean[] omitted = new boolean[all.size()];
    long maxOmittedSeq = 0L;
    for (int k = 0; k < omittedCount; k++) {
      int idx = ordinaryIndices.get(k);
      omitted[idx] = true;
      long sq = all.get(idx).seq();
      if (sq > maxOmittedSeq) {
        maxOmittedSeq = sq;
      }
    }
    List<ExternalHubModels.EventView> selected = new ArrayList<>(all.size() - omittedCount);
    for (int i = 0; i < all.size(); i++) {
      if (!omitted[i]) {
        selected.add(all.get(i));
      }
    }
    String beforeCursor =
        maxOmittedSeq > 0L
            ? ("v2:before:" + scope + ":" + (maxOmittedSeq + 1L) + ":limit=" + DEFAULT_HISTORY_PAGE_LIMIT)
            : "";
    return new WindowSelection(
        selected,
        new ExternalHubModels.EventWindow(
            "init",
            true,
            cursorReset,
            nextCursor,
            beforeCursor,
            omittedCount > 0 && !beforeCursor.isEmpty(),
            eventLoad.totalUniqueScanned(),
            all.size(),
            selected.size(),
            omittedCount,
            eventLoad.truncated(),
            eventLoad.scanCapped(),
            eventLoad.omittedTotal(),
            eventLoad.coveredFromTime(),
            eventLoad.coveredToTime(),
            eventLoad.coveredFromSeq(),
            eventLoad.coveredToSeq(),
            eventLoad.fullFromTime(),
            eventLoad.fullToTime(),
            eventLoad.fullFromSeq(),
            eventLoad.fullToSeq(),
            meteringGap));
  }

  private static int parsePositiveInt(String raw, int fallback) {
    try {
      int v = Integer.parseInt(raw.trim());
      return v > 0 ? v : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static long parsePositiveLong(String raw, long fallback) {
    try {
      long v = Long.parseLong(raw.trim());
      return v >= 0L ? v : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static int clampPageLimit(int limit) {
    return Math.max(20, Math.min(MAX_PAGE_LIMIT, limit));
  }

  private ExternalHubModels.RunOverview buildRunOverview(
      JsonNode m,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> all,
      ExternalHubModels.UsageView usage,
      ExternalHubModels.MeteringGap meteringGap,
      Activity work) {
    String currentStage = work.stage();
    String state = work.state();
    String title = sanitizePublicText(text(m, "title"));
    String goal = extractGoalSummary(sanitizePublicText(text(m, "brief")), title);
    String parentRunId = text(m, "parentRunId");
    String supersededByRunId =
        firstNonBlank(text(m, "supersededByRunId"), text(m, "supersededBy"), text(m, "successorRunId"));

    String activeStage = currentStage == null ? "" : currentStage.trim();
    String activeClient = "";
    String activeModel = "";
    String previousStage = "";
    String previousHandoffTarget = "";
    String blockedReason = "";
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if ("running".equals(state) && currentStage.equals(sv.stage()) && "running".equals(st)) {
        activeClient = sv.client() == null ? "" : sv.client();
        activeModel = sv.model() == null ? "" : sv.model();
        if ((!activeClient.isBlank() || activeStage.isEmpty())
            && sv.stage() != null
            && !sv.stage().isBlank()) {
          activeStage = sv.stage().trim();
        }
      }
      if (isStageDoneStatus(st) && !sv.stage().equals(currentStage)) {
        previousStage = sv.stage();
      }
      if ("failed".equals(state) && currentStage.equals(sv.stage()) && explicitFailureStatus(st) && blockedReason.isEmpty()
          && sv.reason() != null && !sv.reason().isBlank()) {
        blockedReason = sanitizePublicText(sv.reason());
      }
    }
    if ("running".equals(state) && activeClient.isEmpty()) {
      for (ExternalHubModels.StageView sv : stages) {
        if (currentStage.equals(sv.stage())) {
          activeClient = sv.client() == null ? "" : sv.client();
          activeModel = sv.model() == null ? "" : sv.model();
          break;
        }
      }
    }

    // 扫描全量事件：提取最后有效进展、上一阶段交接对象与真实调用次数
    boolean hasLastProgress = false;
    String lastProgressTitle = "";
    String lastProgressSummary = "";
    String lastProgressTime = "";
    String lastProgressEventId = "";
    Set<String> invocationKeys = new LinkedHashSet<>();
    String latestInvocationTime = "";
    for (int i = 0; i < all.size(); i++) {
      ExternalHubModels.EventView e = all.get(i);
      if (e == null) continue;
      if ("hub-limit".equals(e.source())) continue;
      if (!e.attemptId().isBlank()) {
        invocationKeys.add("att:" + e.attemptId());
        if (e.time().compareTo(latestInvocationTime) >= 0) latestInvocationTime = e.time();
      } else if ("review".equals(e.type()) || "terminal".equals(e.type()) || "usage".equals(e.type())) {
        invocationKeys.add("ev:" + dedupKeyOf(e));
        if (e.time().compareTo(latestInvocationTime) >= 0) latestInvocationTime = e.time();
      }
      if ("handoff".equals(e.type())
          || "codex-dispatch".equals(e.source())
          || "hub-autonomy".equals(e.source())) {
        if (!e.title().isBlank()) {
          previousHandoffTarget = e.title();
        }
      }
    }
    for (int i = all.size() - 1; i >= 0; i--) {
      ExternalHubModels.EventView e = all.get(i);
      if (e == null) continue;
      if ("tool".equals(e.type()) || "usage".equals(e.type()) || "hub-limit".equals(e.source())) {
        continue;
      }
      if ("step".equals(e.type())
          && !"hub-autonomy".equals(e.source())
          && (e.reasonCode() == null || e.reasonCode().isBlank())) {
        continue;
      }
      boolean sameStage =
          !activeStage.isEmpty()
              && e.stage() != null
              && activeStage.equalsIgnoreCase(e.stage().trim());
      if (sameStage && "running".equals(state) && text(m, "activeAttemptId").equals(e.attemptId())) {
        String evAgent = e.agent() == null ? "" : e.agent().trim();
        String evClient =
            !evAgent.isEmpty() && !"Hub".equalsIgnoreCase(evAgent) ? canonicalAgent(evAgent) : "";
        String evModel = e.model() == null ? "" : e.model().trim();
        if (!evClient.isEmpty()) {
          if (activeClient.isBlank()) {
            if (activeModel.isBlank() || activeModel.equalsIgnoreCase(evModel)) {
              activeClient = evClient;
              if (activeModel.isBlank() && !evModel.isEmpty()) {
                activeModel = evModel;
              }
            }
          } else if (activeModel.isBlank()
              && !evModel.isEmpty()
              && (canonicalAgent(activeClient).equalsIgnoreCase(evClient)
                  || activeClient.equalsIgnoreCase(evAgent))) {
            activeModel = evModel;
          }
        }
      }
      if (!hasLastProgress) {
        hasLastProgress = true;
        lastProgressEventId = e.eventId();
        lastProgressTime = e.time();
        lastProgressTitle = e.title();
        lastProgressSummary = summarizePublicBody(e.body(), e.title());
      }
      if (!activeClient.isEmpty() && !activeModel.isEmpty() && hasLastProgress) {
        break;
      }
    }

    String currentStatus = work.title();
    String statusKind = work.kind();
    String nextStep = work.detail();
    String nextAnchor = switch (state) {
      case "awaiting-approval", "approved", "rejected" -> "#approval";
      case "changes-requested", "patch-unready" -> "#review";
      case "interrupted", "failed", "blocked", "paused" -> "#recoveryPanel";
      default -> "#timeline";
    };
    if (work.reasonCode().startsWith("TOOL_")) {
      nextAnchor = "#toolAccess";
    } else if ("BUDGET_PAUSED".equals(work.reasonCode())) {
      nextAnchor = "#budgetPanel";
    }
    if ("ARCHIVED".equals(work.reasonCode())) {
      nextAnchor = "#timeline";
      blockedReason = "";
    } else if (Set.of("paused", "failed", "interrupted", "blocked").contains(state)) {
      blockedReason = firstNonBlank(blockedReason, work.detail());
    }

    String usageSummary = "暂无已知用量";
    ExternalHubModels.UsageLedger ledger = usage == null ? null : usage.ledger();
    if (ledger != null && ledger.total() != null) {
      String st = ledger.total().status();
      if ("KNOWN".equals(st)) {
        usageSummary = "合计 " + ledger.total().totalTokens() + " Token";
      } else if ("REPORTED_ZERO".equals(st)) {
        usageSummary = "0 Token（真实已报零）";
      } else if ("UNKNOWN".equals(st)) {
        usageSummary = "未上报 / 待确认（非 0）";
      } else {
        usageSummary = "暂无调用计量";
      }
    }

    return new ExternalHubModels.RunOverview(
        title,
        goal,
        parentRunId,
        supersededByRunId,
        currentStage,
        currentStatus,
        statusKind,
        blockedReason,
        activeClient,
        activeModel,
        previousStage,
        previousHandoffTarget,
        lastProgressTitle,
        lastProgressSummary,
        lastProgressTime,
        lastProgressEventId,
        invocationKeys.size(),
        latestInvocationTime,
        usageSummary,
        meteringGap.usageSource(),
        meteringGap.hasGap(),
        meteringGap.reason(),
        nextStep,
        nextAnchor);
  }

  private record ResolvedBudget(
      ExternalBudgetStore.BudgetRecord config, boolean inheritedFromParent) {}

  private ResolvedBudget resolveEffectiveBudgetConfig(String pid, String rid, JsonNode manifest) {
    Optional<ExternalBudgetStore.BudgetRecord> own = budgetStore.read(pid, rid);
    if (own.isPresent()) {
      return new ResolvedBudget(own.get(), false);
    }
    String parentRunId = text(manifest, "parentRunId").trim();
    if (!parentRunId.isEmpty()
        && !parentRunId.equals(rid)
        && UUID_RE.matcher(parentRunId).matches()) {
      Optional<ExternalBudgetStore.BudgetRecord> parentCfg = budgetStore.read(pid, parentRunId);
      if (parentCfg.isPresent()
          && parentCfg.get().includeLinkedRevisions()
          && !isRunDecidedReadOnly(pid, parentRunId)) {
        return new ResolvedBudget(parentCfg.get(), true);
      }
    }
    return new ResolvedBudget(null, false);
  }

  private boolean isRunDecidedReadOnly(String pid, String rid) {
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      String st = text(m, "state");
      if ("approved".equalsIgnoreCase(st) || "rejected".equalsIgnoreCase(st)) {
        return true;
      }
      Bundle b = review(runDir, m, null, false, true);
      List<ExternalHubModels.DecisionView> dvs =
          decisions(
              pid,
              rid,
              b.gate().patchSha256(),
              b.gate().reviewSha256(),
              b.gate().ready());
      return !decisionState(dvs).isEmpty();
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  private ExternalHubModels.UsageLedger buildLinkedBudgetLedger(
      String pid,
      String rootRunId,
      String currentRunId,
      ExternalUsageLedgerBuilder.RunInput currentRunInput) {
    try {
      Path runsDir = safeResolve("projects", pid, "runs");
      Map<String, JsonNode> manifests = new LinkedHashMap<>();
      List<String> childIds = new ArrayList<>();
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
        for (Path dirPath : ds) {
          String candidate = dirPath.getFileName().toString();
          if (!ID.matcher(candidate).matches()
              || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
            continue;
          }
          try {
            JsonNode manifest = readJson(safeChild(dirPath, "manifest.json"));
            checkOwnership(manifest, pid, candidate);
            manifests.put(candidate, manifest);
            if (rootRunId.equals(text(manifest, "parentRunId")) && !rootRunId.equals(candidate)) {
              childIds.add(candidate);
            }
          } catch (RuntimeException ignored) {
            // 忽略无关损坏 run
          }
        }
      }
      childIds.sort(
          Comparator.comparing((String id) -> text(manifests.get(id), "createdAt"))
              .thenComparing(id -> id));
      List<ExternalUsageLedgerBuilder.RunInput> inputs = new ArrayList<>();
      ExternalUsageLedgerBuilder.RunInput rootInput =
          rootRunId.equals(currentRunId) && currentRunInput != null
              ? currentRunInput
              : readRunInputForBudget(pid, rootRunId, false);
      if (rootInput == null) {
        return null;
      }
      inputs.add(rootInput);
      Set<String> visited = new java.util.HashSet<>();
      visited.add(rootRunId);
      for (String cid : childIds) {
        if (!visited.add(cid)) {
          continue;
        }
        ExternalUsageLedgerBuilder.RunInput childInput =
            cid.equals(currentRunId) && currentRunInput != null
                ? new ExternalUsageLedgerBuilder.RunInput(
                    currentRunInput.projectId(),
                    currentRunInput.runId(),
                    currentRunInput.runTitle(),
                    true,
                    currentRunInput.archived(),
                    currentRunInput.incompleteRecords(),
                    currentRunInput.budgetLimitTokens(),
                    currentRunInput.stages(),
                    currentRunInput.events())
                : readRunInputForBudget(pid, cid, true);
        if (childInput != null) {
          inputs.add(childInput);
        }
      }
      return ExternalUsageLedgerBuilder.buildGroupUsage(inputs).ledger();
    } catch (Exception ignored) {
      return null;
    }
  }

  private ExternalUsageLedgerBuilder.RunInput readRunInputForBudget(
      String pid, String rid, boolean isChildRun) {
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      eventsTruncated.set(Boolean.FALSE);
      List<ExternalHubModels.EventView> all;
      boolean incomplete;
      try {
        all = events(runDir, pid, rid);
        incomplete = Boolean.TRUE.equals(eventsTruncated.get());
      } finally {
        eventsTruncated.remove();
      }
      List<ExternalHubModels.EventView> finals =
          ExternalUsageLedgerBuilder.knownFinalEvents(pid, rid, all);
      Bundle b = review(runDir, m, all, false, true);
      List<ExternalHubModels.StageView> stgs =
          deriveStages(m, all, finals, currentReviewPassed(b), currentReviewChanges(b));
      return new ExternalUsageLedgerBuilder.RunInput(
          pid, rid, text(m, "title"), isChildRun, false, incomplete, null, stgs, all);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private ExternalHubModels.BudgetSnapshot evaluateBudgetSnapshotInternal(
      String pid,
      String rid,
      JsonNode manifest,
      ResolvedBudget resolved,
      ExternalHubModels.UsageLedger singleLedger,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events,
      String decidedState,
      JsonNode projectJson,
      String autonomyAllowedProject) {
    boolean readOnly = isReadOnlyProject(pid, projectJson, autonomyAllowedProject);
    String manifestState = text(manifest, "state");
    boolean decided =
        !decidedState.isEmpty()
            || "approved".equalsIgnoreCase(manifestState)
            || "rejected".equalsIgnoreCase(manifestState);
    boolean writable = !readOnly && !decided;
    String writeBlockedReason = "";
    if (readOnly) {
      writeBlockedReason = "历史附加或只读项目不开放预算写入";
    } else if (decided) {
      writeBlockedReason = "已审批或已决定工单不开放预算写入";
    }
    ExternalHubModels.UsageLedger effectiveLedger = singleLedger;
    if (resolved.config() != null && resolved.config().includeLinkedRevisions()) {
      boolean incomplete =
          singleLedger != null
              && singleLedger.reconciliation() != null
              && singleLedger.reconciliation().incompleteRecords();
      ExternalUsageLedgerBuilder.RunInput curInput =
          new ExternalUsageLedgerBuilder.RunInput(
              pid,
              rid,
              text(manifest, "title"),
              false,
              false,
              incomplete,
              resolved.config().softLimitTokens(),
              stages,
              events);
      ExternalHubModels.UsageLedger groupLedger =
          buildLinkedBudgetLedger(pid, resolved.config().runId(), rid, curInput);
      if (groupLedger != null) {
        effectiveLedger = groupLedger;
      }
    }
    return ExternalBudgetEvaluator.evaluate(
        new ExternalBudgetEvaluator.EvalInput(
            pid,
            rid,
            resolved.config(),
            resolved.inheritedFromParent(),
            writable,
            writeBlockedReason,
            effectiveLedger,
            manifest,
            rawAutonomyState,
            autonomy,
            stages,
            events));
  }

  /** 只读获取单工单可追溯软预算快照（不修改任何状态或额度）。 */
  public ExternalHubModels.BudgetSnapshot budgetSnapshot(
      String pid, String rid, String autonomyAllowedProject) {
    ExternalHubModels.RunDetail d = detail(pid, rid, null);
    return budgetSnapshotForDetail(d, autonomyAllowedProject);
  }

  ExternalHubModels.BudgetSnapshot budgetSnapshotForDetail(
      ExternalHubModels.RunDetail detail, String autonomyAllowedProject) {
    if (detail == null || detail.project() == null || detail.run() == null) {
      return null;
    }
    String pid = detail.project().projectId();
    String rid = detail.run().runId();
    JsonNode manifest = readManifestReadOnly(pid, rid);
    JsonNode rawState = readRawAutonomyState(pid, rid);
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    String decidedState = decisionState(detail.decisions() == null ? List.of() : detail.decisions());
    ResolvedBudget resolved = resolveEffectiveBudgetConfig(pid, rid, manifest);
    ExternalHubModels.UsageLedger singleLedger =
        detail.usage() == null ? null : detail.usage().ledger();
    List<ExternalHubModels.EventView> evalEvents =
        (detail.eventWindow() != null && detail.eventWindow().incremental())
            ? listAllEventsReadOnly(pid, rid)
            : detail.events();
    return evaluateBudgetSnapshotInternal(
        pid,
        rid,
        manifest,
        resolved,
        singleLedger,
        rawState,
        detail.control().autonomy(),
        detail.stages(),
        evalEvents,
        decidedState,
        projectJson,
        autonomyAllowedProject);
  }

  /** 单工单软预算显式调整（绝对值 + 乐观锁 expectedVersion + 变更依据 + 仅当前单生效）。 */
  public ExternalHubModels.BudgetSnapshot updateBudget(
      String pid,
      String rid,
      ExternalHubModels.BudgetUpdateRequest req,
      String autonomyAllowedProject) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    if (isReadOnlyProject(pid, projectJson, autonomyAllowedProject)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "历史附加或只读项目不开放预算写入");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少预算调整参数");
    }
    if (req.softLimitTokens() == null
        || req.softLimitTokens() <= 0L
        || req.softLimitTokens() > ExternalBudgetStore.MAX_BUDGET_TOKENS) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本单软上限必须为正整数（Token）");
    }
    long softLimit = req.softLimitTokens();
    long reviewReserve = req.reviewReserveTokens() == null ? 0L : req.reviewReserveTokens();
    if (reviewReserve < 0L || reviewReserve > softLimit) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "复核预留额度必须介于 0 与本单软上限之间");
    }
    if (req.expectedVersion() == null || req.expectedVersion() < 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的预算版本号，请刷新后重试");
    }
    int expectedVersion = req.expectedVersion();
    String reason = ExternalBudgetStore.normalizeReason(req.reason());

    budgetStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          JsonNode m = readJson(safeChild(runDir, "manifest.json"));
          checkOwnership(m, pid, rid);
          String manifestState = text(m, "state");
          Bundle b = review(runDir, m, null, false, true);
          List<ExternalHubModels.DecisionView> dvs =
              decisions(
                  pid,
                  rid,
                  b.gate().patchSha256(),
                  b.gate().reviewSha256(),
                  b.gate().ready());
          if ("approved".equalsIgnoreCase(manifestState)
              || "rejected".equalsIgnoreCase(manifestState)
              || !decisionState(dvs).isEmpty()) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "已审批或已决定工单不开放预算写入");
          }

          Optional<ExternalBudgetStore.BudgetRecord> existingOpt =
              budgetStore.readForWrite(pid, rid);
          int currentVersion = existingOpt.map(ExternalBudgetStore.BudgetRecord::version).orElse(0);
          if (expectedVersion != currentVersion) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "本单预算已被更新（当前版本 v"
                    + currentVersion
                    + "），已阻止旧页面或并发重复修改；请刷新核对最新额度后再保存");
          }

          boolean includeScheduling =
              req.includeScheduling() != null
                  ? req.includeScheduling()
                  : existingOpt
                      .map(ExternalBudgetStore.BudgetRecord::includeScheduling)
                      .orElse(false);
          boolean includeLinked =
              req.includeLinkedRevisions() != null
                  ? req.includeLinkedRevisions()
                  : existingOpt
                      .map(ExternalBudgetStore.BudgetRecord::includeLinkedRevisions)
                      .orElse(false);

          if (existingOpt.isPresent()) {
            ExternalBudgetStore.BudgetRecord prev = existingOpt.get();
            if (prev.softLimitTokens() == softLimit
                && prev.reviewReserveTokens() == reviewReserve
                && prev.includeScheduling() == includeScheduling
                && prev.includeLinkedRevisions() == includeLinked) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "本单预算数值与当前配置一致，未产生变更");
            }
          }

          int nextVersion = currentVersion + 1;
          String scope = ExternalBudgetStore.scopeFor(includeLinked);
          String now = Instant.now().toString();
          List<ExternalHubModels.BudgetHistoryEntry> history = new ArrayList<>();
          if (existingOpt.isPresent() && existingOpt.get().history() != null) {
            history.addAll(existingOpt.get().history());
          }
          history.add(
              new ExternalHubModels.BudgetHistoryEntry(
                  nextVersion,
                  now,
                  "local-user",
                  "web",
                  scope,
                  existingOpt.map(ExternalBudgetStore.BudgetRecord::softLimitTokens).orElse(null),
                  softLimit,
                  existingOpt.map(ExternalBudgetStore.BudgetRecord::reviewReserveTokens).orElse(null),
                  reviewReserve,
                  includeScheduling,
                  includeLinked,
                  reason));

          budgetStore.write(
              new ExternalBudgetStore.BudgetRecord(
                  ExternalBudgetStore.SCHEMA_VERSION,
                  pid,
                  rid,
                  scope,
                  softLimit,
                  reviewReserve,
                  includeScheduling,
                  includeLinked,
                  nextVersion,
                  now,
                  List.copyOf(history)));
          return null;
        });

    return budgetSnapshot(pid, rid, autonomyAllowedProject);
  }

  /** 仅用于队列任务显式声明软预算后首次派发到单个新工单时初始化；绝不覆盖已有配置或跨单继承。 */
  void initQueueRunSoftBudgetIfAbsent(
      String pid,
      String rid,
      long softLimitTokens,
      long reviewReserveTokens,
      boolean includeScheduling,
      String queueTaskId) {
    if (!budgetStore.isAvailable()
        || softLimitTokens <= 0L
        || softLimitTokens > ExternalBudgetStore.MAX_BUDGET_TOKENS
        || reviewReserveTokens < 0L
        || reviewReserveTokens > softLimitTokens) {
      return;
    }
    budgetStore.withRunLock(
        pid,
        rid,
        () -> {
          if (budgetStore.read(pid, rid).isPresent()) {
            return null;
          }
          String now = Instant.now().toString();
          String scope = ExternalBudgetStore.SCOPE_SINGLE_RUN;
          String reason =
              "队列任务 " + (queueTaskId == null ? "" : queueTaskId.trim()) + " 显式声明本单软上限与复核预留";
          List<ExternalHubModels.BudgetHistoryEntry> history =
              List.of(
                  new ExternalHubModels.BudgetHistoryEntry(
                      1,
                      now,
                      "queue-dispatch",
                      "queue",
                      scope,
                      null,
                      softLimitTokens,
                      null,
                      reviewReserveTokens,
                      includeScheduling,
                      false,
                      reason));
          budgetStore.write(
              new ExternalBudgetStore.BudgetRecord(
                  ExternalBudgetStore.SCHEMA_VERSION,
                  pid,
                  rid,
                  scope,
                  softLimitTokens,
                  reviewReserveTokens,
                  includeScheduling,
                  false,
                  1,
                  now,
                  history));
          return null;
        });
  }

  private boolean isRunArchivedReadOnly(
      String pid,
      String rid,
      JsonNode m,
      Bundle bundle,
      String decidedState,
      String state) {
    Optional<ExternalInboxArchiveStore.ArchiveRecord> loaded = archiveStore.read(pid, rid);
    if (loaded.isEmpty()) {
      return false;
    }
    ExternalInboxArchiveStore.ArchiveRecord rec = loaded.get();
    if (!pid.equals(rec.projectId())
        || !rid.equals(rec.runId())
        || !"attention".equals(rec.originalBucket())) {
      return false;
    }
    if (!decidedState.isEmpty()
        || bundle.gate().ready()
        || "running".equalsIgnoreCase(state)
        || !text(m, "activeAttemptId").isBlank()) {
      return false;
    }
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
      return isValidArchive(eval, rec);
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  private static Long readOptionalBudgetTokens(JsonNode m) {
    if (m == null) {
      return null;
    }
    JsonNode v = m.path("budgetTokens");
    if (v.isIntegralNumber() && v.asLong(-1L) >= 0L) {
      return v.asLong();
    }
    return null;
  }

  // ---------- 同项目单层主/子任务只读汇总 ----------

  private static ExternalHubModels.AggregateRun aggregateRun(ExternalHubModels.RunDetail d) {
    return new ExternalHubModels.AggregateRun(d.run(), d.gate(), d.url() + "#approval", d.eventsTotal());
  }

  private static ExternalUsageLedgerBuilder.RunInput toLedgerInput(
      ExternalHubModels.RunDetail detail, boolean isChildRun) {
    ExternalHubModels.UsageLedger existing =
        detail.usage() == null ? null : detail.usage().ledger();
    boolean archived =
        existing != null
            && existing.entries() != null
            && existing.entries().stream().anyMatch(ExternalHubModels.UsageTraceEntry::archived);
    boolean incomplete =
        existing != null
            && existing.reconciliation() != null
            && existing.reconciliation().incompleteRecords();
    Long budgetLimit =
        existing != null && existing.budget() != null && existing.budget().configured()
            ? existing.budget().limitTokens()
            : null;
    return new ExternalUsageLedgerBuilder.RunInput(
        detail.project() == null ? "" : detail.project().projectId(),
        detail.run().runId(),
        detail.run().title(),
        isChildRun,
        archived,
        incomplete,
        budgetLimit,
        detail.stages(),
        detail.events());
  }

  public ExternalHubModels.RunAggregate aggregate(String pid, String rid) {
    return aggregate(pid, rid, "", "", "");
  }

  public ExternalHubModels.RunAggregate aggregate(
      String pid, String rid, String mode, String clientVersion, String after) {
    boolean deltaMode = "delta".equalsIgnoreCase(mode == null ? "" : mode.trim());
    ExternalHubModels.RunDetail selected = detail(pid, rid, "");
    List<String> warnings = new ArrayList<>();
    Map<String, JsonNode> manifests = new LinkedHashMap<>();
    List<String> childIds = new ArrayList<>();
    Path runsDir = safeResolve("projects", pid, "runs");
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
      for (Path dirPath : ds) {
        String candidate = dirPath.getFileName().toString();
        if (!ID.matcher(candidate).matches()
            || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try {
          JsonNode manifest = readJson(safeChild(dirPath, "manifest.json"));
          checkOwnership(manifest, pid, candidate);
          manifests.put(candidate, manifest);
          if (rid.equals(text(manifest, "parentRunId")) && !rid.equals(candidate)) {
            childIds.add(candidate);
          } else if (rid.equals(candidate) && rid.equals(text(manifest, "parentRunId"))) {
            warnings.add("主任务不能指向自身，已忽略这条坏关联");
          }
        } catch (RuntimeException e) {
          if (rid.equals(candidate)) {
            throw e;
          }
          // 与现有列表一致，忽略无关的损坏 run；已识别的直接子任务在 detail 读取时单独降级。
        }
      }
    } catch (IOException e) {
      warnings.add("关联清单目录不可读，仅显示当前任务");
    }
    childIds.sort(
        Comparator.comparing((String id) -> text(manifests.get(id), "createdAt")).thenComparing(id -> id));
    if (!childIds.isEmpty() && selected.run().parentRunId() != null && !selected.run().parentRunId().isBlank()) {
      warnings.add("当前工单同时具有主任务与子任务，已按单层视图截断更深层关系");
    }

    // 只沿直接子边读取一次；visited 使手工成环或多层清单不会递归、死循环或重复计量。
    Set<String> visited = new java.util.HashSet<>();
    visited.add(rid);
    List<ExternalHubModels.AggregateRun> runs = new ArrayList<>();
    List<ExternalUsageLedgerBuilder.RunInput> ledgerInputs = new ArrayList<>();
    List<ExternalHubModels.AggregateEvent> timeline = new ArrayList<>();
    Map<String, List<ExternalHubModels.EventView>> childEvents = new LinkedHashMap<>();
    runs.add(aggregateRun(selected));
    ledgerInputs.add(toLedgerInput(selected, false));
    for (ExternalHubModels.EventView e : selected.events()) {
      timeline.add(new ExternalHubModels.AggregateEvent(rid, e));
    }
    for (String childId : childIds) {
      if (!visited.add(childId)) {
        warnings.add("子任务 " + childId + " 形成回环，已截断该边");
        continue;
      }
      try {
        ExternalHubModels.RunDetail child = detail(pid, childId, "");
        runs.add(aggregateRun(child));
        ledgerInputs.add(toLedgerInput(child, true));
        childEvents.put(childId, child.events());
        for (ExternalHubModels.EventView e : child.events()) {
          timeline.add(new ExternalHubModels.AggregateEvent(childId, e));
        }
        for (Map.Entry<String, JsonNode> entry : manifests.entrySet()) {
          if (childId.equals(text(entry.getValue(), "parentRunId"))) {
            warnings.add("检测到多层关联，仅汇总当前主任务与直接子任务；" + entry.getKey() + " 未并入");
            break;
          }
        }
      } catch (RuntimeException e) {
        warnings.add("子任务 " + childId + " 不可读，已从汇总跳过");
      }
    }

    // 父链只用于诊断，不向上合并；正常子任务仍可打开自己的原页面并返回主任务。
    Set<String> chain = new java.util.HashSet<>();
    chain.add(rid);
    String parent = selected.run().parentRunId();
    while (parent != null && !parent.isBlank()) {
      if (!UUID_RE.matcher(parent).matches()) {
        warnings.add("主任务标识损坏，已忽略向上关联");
        break;
      }
      if (!chain.add(parent)) {
        warnings.add("检测到 parentRunId 回环，已截断向上关联");
        break;
      }
      JsonNode parentManifest = manifests.get(parent);
      if (parentManifest == null) {
        warnings.add("主任务不存在或不可读，已忽略向上关联");
        break;
      }
      String next = text(parentManifest, "parentRunId");
      if (!next.isBlank() && chain.contains(next)) {
        warnings.add("检测到 parentRunId 回环，已截断向上关联");
        break;
      }
      if (!next.isBlank()) {
        warnings.add("检测到多层 parentRunId，仅保留当前层级的汇总");
        break;
      }
      parent = next;
    }
    ExternalHubModels.AggregateUsage usage = ExternalUsageLedgerBuilder.buildGroupUsage(ledgerInputs);
    if (!deltaMode) {
      return new ExternalHubModels.RunAggregate(selected.run(), runs, timeline, usage, warnings);
    }
    String ver = aggregateVersion(runs, timeline, usage, warnings);
    Map<String, Long> maxSeq = new LinkedHashMap<>();
    StringBuilder curSb = childEvents.isEmpty() ? null : new StringBuilder("v2:").append(seqEpoch).append(':');
    for (var e : childEvents.entrySet()) {
      long m = 0L;
      for (ExternalHubModels.EventView ev : e.getValue()) if (ev.seq() > m) m = ev.seq();
      if (!maxSeq.isEmpty()) curSb.append(',');
      maxSeq.put(e.getKey(), m);
      curSb.append(e.getKey()).append('=').append(m);
    }
    String nextCur = curSb == null ? "" : curSb.toString();
    Map<String, Long> afterSeq = new LinkedHashMap<>();
    boolean reset = parseChildCursor(after, maxSeq, afterSeq);
    String reqVer = clientVersion == null ? "" : clientVersion.trim();
    if (!reqVer.isBlank() && reqVer.equals(ver) && !reset && (childEvents.isEmpty() || !afterSeq.isEmpty())) {
      return new ExternalHubModels.RunAggregate(selected.run(), List.of(), List.of(), null, List.of(),
          new ExternalHubModels.AggregateWindow("unchanged", true, false, ver, nextCur));
    }
    if (childEvents.isEmpty()) {
      return new ExternalHubModels.RunAggregate(selected.run(), runs, List.of(), usage, warnings,
          new ExternalHubModels.AggregateWindow("none", false, reset, ver, ""));
    }
    boolean full = reset || afterSeq.isEmpty();
    List<ExternalHubModels.AggregateEvent> delta = new ArrayList<>();
    for (var e : childEvents.entrySet()) {
      Long prev = full ? null : afterSeq.get(e.getKey());
      for (ExternalHubModels.EventView ev : e.getValue()) {
        if (prev == null || prev <= 0L || ev.seq() > prev) {
          delta.add(new ExternalHubModels.AggregateEvent(e.getKey(), ev));
        }
      }
    }
    return new ExternalHubModels.RunAggregate(selected.run(), runs, delta, usage, warnings,
        new ExternalHubModels.AggregateWindow(full ? "children_full" : "children_delta", false, reset, ver, nextCur));
  }

  private boolean parseChildCursor(String raw, Map<String, Long> maxSeq, Map<String, Long> out) {
    String s = raw == null ? "" : raw.trim();
    if (s.isBlank()) return false;
    if (!s.startsWith("v2:")) return true;
    String rest = s.substring(3);
    int sep = rest.indexOf(':');
    if (sep <= 0 || !seqEpoch.equals(rest.substring(0, sep))) return true;
    String body = rest.substring(sep + 1);
    if (body.isBlank()) return false;
    for (String pair : body.split(",")) {
      int eq = pair.indexOf('=');
      if (eq <= 0) return true;
      String cid = pair.substring(0, eq).trim();
      String seqStr = pair.substring(eq + 1).trim();
      long seq = "0".equals(seqStr) ? 0L : parsePositiveLong(seqStr, -1L);
      if (!ID.matcher(cid).matches() || seq < 0L) return true;
      Long curMax = maxSeq.get(cid);
      if (curMax != null && seq > curMax) { out.clear(); return true; }
      out.put(cid, seq);
    }
    return false;
  }

  private String aggregateVersion(
      List<ExternalHubModels.AggregateRun> runs,
      List<ExternalHubModels.AggregateEvent> timeline,
      ExternalHubModels.AggregateUsage usage,
      List<String> warnings) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update(seqEpoch.getBytes(StandardCharsets.UTF_8));
      JsonNode runsNode = mapper.valueToTree(runs);
      stripVolatileStats(runsNode, false);
      md.update(mapper.writeValueAsBytes(runsNode));
      JsonNode usageNode = mapper.valueToTree(usage);
      if (usageNode != null && usageNode.isObject()) {
        stripVolatileStats(usageNode.get("ledger"), true);
        stripVolatileStats(usageNode, false);
      }
      md.update(mapper.writeValueAsBytes(usageNode));
      md.update(mapper.writeValueAsBytes(warnings));
      md.update(mapper.writeValueAsBytes(timeline));
      return "v2:" + seqEpoch + ":" + HexFormat.of().formatHex(md.digest()).substring(0, 24);
    } catch (Exception e) {
      return "";
    }
  }

  private static void stripVolatileStats(JsonNode node, boolean ledgerRoot) {
    if (node == null || node.isNull()) return;
    if (node.isObject()) {
      var obj = (com.fasterxml.jackson.databind.node.ObjectNode) node;
      obj.remove(List.of("generatedAt", "computedAt", "calculatedAt", "evaluatedAt", "refreshedAt",
          "collectedAt", "capturedAt", "observedAt", "checkedAt", "builtAt", "snapshotAt",
          "reconciledAt", "lastRefreshedAt", "asOf", "serverTime"));
      if (ledgerRoot) obj.remove(List.of("measuredAt", "updatedAt", "createdAt", "timestamp"));
      obj.fields().forEachRemaining(
          entry -> stripVolatileStats(entry.getValue(), "ledger".equals(entry.getKey())));
    } else if (node.isArray()) {
      for (JsonNode item : node) stripVolatileStats(item, false);
    }
  }

  // ---------- 审批 ----------

  public ExternalHubModels.DecisionView decide(
      String pid, String rid, ExternalHubModels.DecisionRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (req == null || req.decision() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 decision");
    }
    String decision = req.decision().trim();
    if (!decision.equals("approve") && !decision.equals("reject")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "decision 必须是 approve 或 reject");
    }
    if (!Boolean.TRUE.equals(req.acknowledged())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "必须显式确认摘要");
    }
    if (req.patchSha256() == null || req.reviewSha256() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少完整摘要");
    }
    String note = req.note() == null ? "" : req.note().trim();
    if (note.length() > 500) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "意见过长");
    }

    // 服务端重新核对真实补丁与回执，确认期间被替换即拒绝。
    Path runDir = safeResolve("projects", pid, "runs", rid);
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);
    Bundle bundle = review(runDir, m, events(runDir, pid, rid), false, false);
    ExternalHubModels.Gate gate = bundle.gate();
    List<ExternalHubModels.DecisionView> existingDecisions =
        decisions(pid, rid, gate.patchSha256(), gate.reviewSha256(), gate.ready());
    if (hasExplicitHumanRejection(m, existingDecisions)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "该工单已有明确人工拒绝决定并已终结，尊重拒绝决定，不可继续审批或重启");
    }
    if (!gate.ready()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "当前不满足审批条件：" + String.join("；", gate.problems()));
    }
    if (!gate.patchSha256().equals(req.patchSha256())
        || !gate.reviewSha256().equals(req.reviewSha256())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "摘要已变化，请重新核对后再提交");
    }

    // 确定性文件名 + 不可覆盖写入：同一项目/运行/补丁/复核组合只会有第一份意见。
    String id =
        sha256(
            (pid + "\n" + rid + "\n" + gate.patchSha256() + "\n" + gate.reviewSha256())
                .getBytes(StandardCharsets.UTF_8));
    String createdAt = Instant.now().toString();
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("version", 1);
    doc.put("namespace", "external");
    doc.put("decisionId", id);
    doc.put("projectId", pid);
    doc.put("runId", rid);
    doc.put("decision", decision);
    doc.put("note", note);
    doc.put("patchSha256", gate.patchSha256());
    doc.put("reviewSha256", gate.reviewSha256());
    doc.put("createdAt", createdAt);
    doc.put("operator", "local-user");

    Path dirPath = safeResolveCreate("decisions", pid, rid);
    Path target = dirPath.resolve(id + ".json");
    try {
      Files.writeString(
          target,
          mapper.writeValueAsString(doc) + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE);
      try {
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
      } catch (Exception ignored) {
        // 非 POSIX 文件系统忽略
      }
    } catch (java.nio.file.FileAlreadyExistsException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "该摘要组合已有决定，不可覆盖");
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入决定失败");
    }
    if (!target.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界写入");
    }
    return new ExternalHubModels.DecisionView(
        id, decision, note, gate.patchSha256(), gate.reviewSha256(), createdAt, true);
  }

  // ---------- SH-08 只读交付预检数据包（复用同一登记与产物校验，绝不写入任何文件） ----------

  record RawDecisionRecord(String fileName, JsonNode doc, boolean readable) {}

  record CompileArtifactCandidate(
      String source,
      String kind,
      String label,
      String manifestSha256,
      String actualSha256,
      boolean digestMatches,
      JsonNode doc,
      String rawText,
      boolean readable) {}

  record PreflightInput(
      ExternalHubModels.ProjectView project,
      JsonNode projectJson,
      Path runDir,
      JsonNode manifest,
      JsonNode worktreeJson,
      ExternalHubModels.Gate gate,
      ExternalHubModels.ReviewView review,
      List<ExternalHubModels.DecisionView> decisions,
      List<RawDecisionRecord> rawDecisions,
      String manifestPatchSha256,
      String actualPatchSha256,
      String patchFileName,
      String patchText,
      String manifestReceiptSha256,
      String actualReceiptSha256,
      JsonNode receiptDoc,
      List<ExternalHubModels.RevisionRecord> revisions,
      List<CompileArtifactCandidate> compileCandidates,
      boolean readOnlyProject) {}

  PreflightInput loadPreflightInput(String pid, String rid) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    JsonNode projectJson =
        readProjectRecord(pid)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "项目未在本地 Hub 登记"));
    ExternalHubModels.ProjectView project =
        new ExternalHubModels.ProjectView(pid, text(projectJson, "name"), text(projectJson, "externalId"));

    Path runDir;
    try {
      runDir = safeResolve("projects", pid, "runs", rid);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单未登记或不属于该项目");
      }
      throw e;
    }
    JsonNode manifest = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(manifest, pid, rid);

    JsonNode worktreeJson = null;
    try {
      worktreeJson = readJson(safeChild(runDir, "autonomy-worktree.json"));
    } catch (RuntimeException ignored) {
      worktreeJson = null;
    }

    List<ExternalHubModels.EventView> allEvents = events(runDir, pid, rid);
    Bundle bundle = review(runDir, manifest, allEvents, false, false);
    List<ExternalHubModels.DecisionView> decisionViews =
        decisions(
            pid,
            rid,
            bundle.gate().patchSha256(),
            bundle.gate().reviewSha256(),
            bundle.gate().ready());
    List<ExternalHubModels.RevisionRecord> revisions =
        deriveRevisions(runDir, manifest, allEvents, bundle, decisionViews);

    ArtifactRef patchRef = latest(manifest, "patch");
    String manifestPatchSha = patchRef == null ? "" : patchRef.sha256();
    String patchFileName = patchRef == null ? "" : patchRef.file();
    String actualPatchSha = "";
    String patchText = null;
    if (patchRef != null && ARTIFACT_FILE.matcher(patchRef.file()).matches()) {
      try {
        byte[] bytes = readBytes(safeChild(safeChild(runDir, "artifacts"), patchRef.file()));
        actualPatchSha = sha256(bytes);
        patchText = new String(bytes, StandardCharsets.UTF_8);
      } catch (RuntimeException ignored) {
        actualPatchSha = "";
        patchText = null;
      }
    }

    ArtifactRef receiptRef = latest(manifest, "receipt");
    String manifestReceiptSha = receiptRef == null ? "" : receiptRef.sha256();
    String actualReceiptSha = "";
    JsonNode receiptDoc = null;
    if (receiptRef != null && ARTIFACT_FILE.matcher(receiptRef.file()).matches()) {
      try {
        byte[] bytes = readBytes(safeChild(safeChild(runDir, "artifacts"), receiptRef.file()));
        actualReceiptSha = sha256(bytes);
        receiptDoc = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
      } catch (IOException | RuntimeException ignored) {
        actualReceiptSha = "";
        receiptDoc = null;
      }
    }

    List<RawDecisionRecord> rawDecisions = new ArrayList<>();
    try {
      Path decDir = safeResolve("decisions", pid, rid);
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(decDir, "*.json")) {
        for (Path f : ds) {
          String fn = f.getFileName().toString();
          try {
            Path safeFile = safeChild(decDir, fn);
            JsonNode doc = readJson(safeFile);
            rawDecisions.add(new RawDecisionRecord(fn, doc, true));
          } catch (RuntimeException ignored) {
            rawDecisions.add(new RawDecisionRecord(fn, null, false));
          }
        }
      } catch (IOException ignored) {
        // 决定目录不可读时按空处理，后续证据核对会如实标缺失
      }
    } catch (ResponseStatusException ignored) {
      // 尚无决定目录属正常情况
    }
    rawDecisions.sort(
        Comparator.comparing(
                (RawDecisionRecord r) -> r.doc() == null ? "" : text(r.doc(), "createdAt"))
            .thenComparing(RawDecisionRecord::fileName));

    List<CompileArtifactCandidate> compileCandidates = collectCompileCandidates(runDir, manifest);
    boolean explicitReadOnly = isExplicitReadOnlyProject(projectJson);

    return new PreflightInput(
        project,
        projectJson,
        runDir,
        manifest,
        worktreeJson,
        bundle.gate(),
        bundle.review(),
        decisionViews,
        List.copyOf(rawDecisions),
        manifestPatchSha,
        actualPatchSha,
        patchFileName,
        patchText,
        manifestReceiptSha,
        actualReceiptSha,
        receiptDoc,
        revisions,
        compileCandidates,
        explicitReadOnly);
  }

  private List<CompileArtifactCandidate> collectCompileCandidates(Path runDir, JsonNode manifest) {
    List<CompileArtifactCandidate> out = new ArrayList<>();
    Path artifactsDir = null;
    try {
      artifactsDir = safeChild(runDir, "artifacts");
    } catch (ResponseStatusException ignored) {
      artifactsDir = null;
    }

    // 1) manifest.artifacts 中的编译/构建摘要产物
    for (JsonNode a : manifest.path("artifacts")) {
      String kind = text(a, "kind").trim().toLowerCase();
      String label = text(a, "label");
      String file = text(a, "file");
      String expectedSha = text(a, "sha256");
      boolean explicitCompileKind =
          "compile".equals(kind)
              || "compile-summary".equals(kind)
              || "build".equals(kind)
              || "build-summary".equals(kind);
      boolean summaryCompileHint =
          "summary".equals(kind)
              && (label.toLowerCase().contains("compile")
                  || label.toLowerCase().contains("build")
                  || label.toLowerCase().contains("mvn")
                  || label.contains("编译"));
      if (!explicitCompileKind && !summaryCompileHint) {
        continue;
      }
      if (artifactsDir == null || !ARTIFACT_FILE.matcher(file).matches()) {
        out.add(
            new CompileArtifactCandidate(
                "manifest.artifacts", kind, label, expectedSha, "", false, null, "", false));
        continue;
      }
      try {
        byte[] bytes = readBytes(safeChild(artifactsDir, file));
        String actualSha = sha256(bytes);
        String rawText = new String(bytes, StandardCharsets.UTF_8);
        JsonNode doc = null;
        if (file.endsWith(".json")) {
          try {
            doc = mapper.readTree(rawText);
          } catch (IOException ignored) {
            doc = null;
          }
        }
        boolean digestOk = !expectedSha.isBlank() && expectedSha.equalsIgnoreCase(actualSha);
        out.add(
            new CompileArtifactCandidate(
                "manifest.artifacts", kind, label, expectedSha, actualSha, digestOk, doc, rawText, true));
      } catch (RuntimeException ignored) {
        out.add(
            new CompileArtifactCandidate(
                "manifest.artifacts", kind, label, expectedSha, "", false, null, "", false));
      }
    }

    // 2) 工单目录下独立的编译摘要 JSON 文件
    for (String fileName :
        List.of("compile-summary.json", "compile.json", "build-summary.json", "build.json")) {
      try {
        Path f = safeChild(runDir, fileName);
        byte[] bytes = readBytes(f);
        String actualSha = sha256(bytes);
        String rawText = new String(bytes, StandardCharsets.UTF_8);
        JsonNode doc = mapper.readTree(rawText);
        out.add(
            new CompileArtifactCandidate(
                "runDir:" + fileName, "compile", fileName, actualSha, actualSha, true, doc, rawText, true));
      } catch (IOException | RuntimeException ignored) {
        // 文件不存在则跳过
      }
    }

    // 3) manifest 内嵌的结构化编译摘要对象
    for (String field : List.of("compileSummary", "buildSummary", "compile")) {
      JsonNode embedded = manifest.path(field);
      if (embedded.isObject() && !embedded.isEmpty()) {
        out.add(
            new CompileArtifactCandidate(
                "manifest." + field, "compile", field, "", "", true, embedded, "", true));
      }
    }

    return List.copyOf(out);
  }
}
