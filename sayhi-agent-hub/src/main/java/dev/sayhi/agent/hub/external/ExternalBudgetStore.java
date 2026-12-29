package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 独立存储单工单软预算配置与变更留痕（&lt;externalRoot&gt;/budgets/&lt;projectId&gt;/&lt;runId&gt;.json）。
 *
 * <p>核心边界：
 * <ul>
 *   <li>与 manifest、events、artifacts、decisions、inbox-archives 完全隔离，绝不回写历史运行记录；</li>
 *   <li>单工单绑定，新建工单默认无配置，绝不从历史工单、示例或其他项目继承；</li>
 *   <li>按 (projectId, runId) 加 JVM 锁与跨进程协作锁文件，配合 expectedVersion 乐观锁杜绝并发或旧页面反复加额；</li>
 *   <li>所有路径逐段校验并拒绝符号链接与目录越界。</li>
 * </ul>
 */
final class ExternalBudgetStore {

  private static final Logger LOG = LoggerFactory.getLogger(ExternalBudgetStore.class);
  static final String BUDGETS_DIR = "budgets";
  static final String LOCKS_DIR = ".locks";
  static final int SCHEMA_VERSION = 1;
  static final String SCOPE_SINGLE_RUN = "SINGLE_RUN";
  static final String SCOPE_RUN_WITH_LINKED_REVISIONS = "RUN_WITH_LINKED_REVISIONS";
  static final long MAX_BUDGET_TOKENS = 1_000_000_000_000L;
  static final int MAX_REASON_LENGTH = 300;
  static final int MAX_HISTORY_ENTRIES = 100;
  private static final long MAX_FILE_BYTES = 256 * 1024L;
  private static final long LOCK_WAIT_MS = 1_500L;
  private static final long LOCK_POLL_MS = 25L;
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Pattern SECRET_RE =
      Pattern.compile(
          "sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{12,}|\\b(?:gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{16,})"
              + "|\\bxox[baprs]-[A-Za-z0-9-]{16,}|\\bBearer\\s+[A-Za-z0-9._~+/=-]{12,}"
              + "|-----BEGIN [A-Z ]*PRIVATE KEY-----",
          Pattern.CASE_INSENSITIVE);

  private final Path root;
  private final ObjectMapper mapper;
  private final long maxBytes;
  private final Object[] locks = new Object[256];

  record BudgetRecord(
      int schemaVersion,
      String projectId,
      String runId,
      String scope,
      long softLimitTokens,
      long reviewReserveTokens,
      boolean includeScheduling,
      boolean includeLinkedRevisions,
      int version,
      String updatedAt,
      List<ExternalHubModels.BudgetHistoryEntry> history) {}

  ExternalBudgetStore(Path root, ObjectMapper mapper, long maxFileBytes) {
    this.root = root;
    this.mapper = mapper;
    this.maxBytes = maxFileBytes > 0 ? Math.min(MAX_FILE_BYTES, maxFileBytes) : MAX_FILE_BYTES;
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
  }

  boolean isAvailable() {
    return root != null;
  }

  static String scopeFor(boolean includeLinkedRevisions) {
    return includeLinkedRevisions ? SCOPE_RUN_WITH_LINKED_REVISIONS : SCOPE_SINGLE_RUN;
  }

  static String normalizeReason(String raw) {
    if (raw == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写变更依据");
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
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "变更依据包含非法控制字符");
      } else {
        cleaned.append(c);
        inBreak = false;
      }
    }
    String normalized = cleaned.toString().trim();
    if (normalized.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "变更依据不能为空");
    }
    if (normalized.length() > MAX_REASON_LENGTH) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "变更依据不能超过 " + MAX_REASON_LENGTH + " 字");
    }
    if (SECRET_RE.matcher(normalized).find()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "变更依据疑似包含凭据，已拒绝写入");
    }
    return normalized;
  }

  /** 按 (projectId, runId) 串行化预算读写（JVM 锁 + 跨进程锁文件，与 CLI 共享同一锁路径）。 */
  <T> T withRunLock(String projectId, String runId, Supplier<T> action) {
    requireSafeIds(projectId, runId);
    String key = projectId + "\n" + runId;
    Object lock = locks[(key.hashCode() & 0x7fffffff) % locks.length];
    synchronized (lock) {
      Path base = ensureDirectory(root, BUDGETS_DIR);
      Path lockDir = ensureDirectory(base, LOCKS_DIR);
      Path lockFile = lockDir.resolve(projectId + "-" + runId + ".lock");
      String token = ProcessHandle.current().pid() + ":" + UUID.randomUUID();
      boolean acquired = acquireLockFile(lockFile, token);
      if (!acquired) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "本单预算正在被另一操作修改，请稍后刷新核对");
      }
      try {
        return action.get();
      } finally {
        releaseLockFile(lockFile, token);
      }
    }
  }

  /** 只读读取单工单预算配置；路径异常、软链或损坏时降级返回 empty，不影响工单查看。 */
  Optional<BudgetRecord> read(String projectId, String runId) {
    if (root == null
        || projectId == null
        || runId == null
        || !ID.matcher(projectId).matches()
        || !ID.matcher(runId).matches()) {
      return Optional.empty();
    }
    Path base = root.resolve(BUDGETS_DIR);
    Path projDir = base.resolve(projectId);
    Path file = projDir.resolve(runId + ".json");
    if (!file.normalize().startsWith(root)) {
      return Optional.empty();
    }
    try {
      if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)
          || isSymbolicLink(base)
          || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (!Files.exists(projDir, LinkOption.NOFOLLOW_LINKS)
          || isSymbolicLink(projDir)
          || !Files.isDirectory(projDir, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) || isSymbolicLink(file)) {
        return Optional.empty();
      }
      BasicFileAttributes attrs =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile() || attrs.size() <= 0 || attrs.size() > maxBytes) {
        return Optional.empty();
      }
      Path real = file.toRealPath();
      if (!real.startsWith(root)) {
        return Optional.empty();
      }
      JsonNode n = mapper.readTree(Files.readString(real, StandardCharsets.UTF_8));
      return parseRecord(n, projectId, runId);
    } catch (Exception e) {
      LOG.warn(
          "Ignoring unreadable budget config for project={} run={} ({})",
          projectId,
          runId,
          e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** 写入前读取现有预算配置；发现软链或越界时直接拒绝（403）。 */
  Optional<BudgetRecord> readForWrite(String projectId, String runId) {
    requireSafeIds(projectId, runId);
    Path base = root.resolve(BUDGETS_DIR);
    Path projDir = base.resolve(projectId);
    Path file = projDir.resolve(runId + ".json");
    if (!file.normalize().startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    try {
      if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(base) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法预算目录");
      }
      if (!base.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (!Files.exists(projDir, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(projDir) || !Files.isDirectory(projDir, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法预算目录");
      }
      if (!projDir.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(file)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
      }
      BasicFileAttributes attrs =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile()) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "预算路径不可写入");
      }
      Path real = file.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (attrs.size() <= 0 || attrs.size() > maxBytes) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "已有预算记录异常，拒绝覆盖");
      }
      JsonNode n = mapper.readTree(Files.readString(real, StandardCharsets.UTF_8));
      Optional<BudgetRecord> parsed = parseRecord(n, projectId, runId);
      if (parsed.isEmpty()) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "已有预算记录格式损坏，拒绝覆盖");
      }
      return parsed;
    } catch (ResponseStatusException e) {
      throw e;
    } catch (Exception e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "读取现有预算记录失败，拒绝覆盖");
    }
  }

  /** 防软链、原子写入单工单预算配置；须在 withRunLock 内调用。 */
  BudgetRecord write(BudgetRecord record) {
    requireSafeIds(record.projectId(), record.runId());
    Path base = ensureDirectory(root, BUDGETS_DIR);
    Path projDir = ensureDirectory(base, record.projectId());
    Path target = projDir.resolve(record.runId() + ".json");
    if (!target.normalize().startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界写入");
    }
    try {
      checkTargetWritable(target);
      Map<String, Object> doc = new LinkedHashMap<>();
      doc.put("schemaVersion", SCHEMA_VERSION);
      doc.put("projectId", record.projectId());
      doc.put("runId", record.runId());
      doc.put("scope", record.scope());
      doc.put("softLimitTokens", record.softLimitTokens());
      doc.put("reviewReserveTokens", record.reviewReserveTokens());
      doc.put("includeScheduling", record.includeScheduling());
      doc.put("includeLinkedRevisions", record.includeLinkedRevisions());
      doc.put("version", record.version());
      doc.put("updatedAt", record.updatedAt());
      List<ExternalHubModels.BudgetHistoryEntry> hist = record.history() == null ? List.of() : record.history();
      if (hist.size() > MAX_HISTORY_ENTRIES) {
        hist = hist.subList(hist.size() - MAX_HISTORY_ENTRIES, hist.size());
      }
      doc.put("history", hist);

      byte[] payload = (mapper.writeValueAsString(doc) + "\n").getBytes(StandardCharsets.UTF_8);
      Path tmp = projDir.resolve(".tmp-" + record.runId() + "-" + UUID.randomUUID() + ".json");
      boolean moved = false;
      try {
        try (FileChannel ch =
            FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
          ByteBuffer buf = ByteBuffer.wrap(payload);
          while (buf.hasRemaining()) {
            ch.write(buf);
          }
          ch.force(true);
        }
        setOwnerOnlyPermissions(tmp, "rw-------");
        checkTargetWritable(target);
        try {
          Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
          Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        moved = true;
      } finally {
        if (!moved) {
          try {
            Files.deleteIfExists(tmp);
          } catch (IOException ignored) {
            // 尽力清理临时文件
          }
        }
      }
      return record;
    } catch (ResponseStatusException e) {
      throw e;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入预算配置失败");
    }
  }

  private boolean acquireLockFile(Path lockFile, String token) {
    long deadline = System.currentTimeMillis() + LOCK_WAIT_MS;
    while (true) {
      if (tryCreateLock(lockFile, token) || tryReclaimDeadLock(lockFile, token)) {
        return true;
      }
      if (System.currentTimeMillis() >= deadline) {
        return false;
      }
      try {
        Thread.sleep(LOCK_POLL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  private boolean tryCreateLock(Path lockFile, String token) {
    try {
      if (isSymbolicLink(lockFile)) {
        return false;
      }
      try (FileChannel ch =
          FileChannel.open(lockFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer buf = ByteBuffer.wrap((token + "\n").getBytes(StandardCharsets.UTF_8));
        while (buf.hasRemaining()) {
          ch.write(buf);
        }
        ch.force(true);
      }
      setOwnerOnlyPermissions(lockFile, "rw-------");
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private boolean tryReclaimDeadLock(Path lockFile, String newToken) {
    Path guard = lockFile.resolveSibling(lockFile.getFileName() + ".recover");
    String guardToken = ProcessHandle.current().pid() + ":" + UUID.randomUUID();
    if (!tryCreateLock(guard, guardToken)) {
      return false;
    }
    try {
      if (isSymbolicLink(lockFile) || !Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      String existing = Files.readString(lockFile, StandardCharsets.UTF_8).trim();
      long pid = parsePid(existing);
      if (pid <= 0 || pid == ProcessHandle.current().pid()) {
        return false;
      }
      Optional<ProcessHandle> ph = ProcessHandle.of(pid);
      if (ph.isPresent() && ph.get().isAlive()) {
        return false;
      }
      String again = Files.readString(lockFile, StandardCharsets.UTF_8).trim();
      if (!existing.equals(again)) {
        return false;
      }
      Files.deleteIfExists(lockFile);
      return tryCreateLock(lockFile, newToken);
    } catch (IOException e) {
      return false;
    } finally {
      releaseLockFile(guard, guardToken);
    }
  }

  private static void releaseLockFile(Path lockFile, String token) {
    try {
      if (!Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS) || isSymbolicLink(lockFile)) {
        return;
      }
      String cur = Files.readString(lockFile, StandardCharsets.UTF_8).trim();
      if (token.equals(cur)) {
        Files.deleteIfExists(lockFile);
      }
    } catch (IOException ignored) {
      // 忽略锁清理异常
    }
  }

  private static long parsePid(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1L;
    }
    int sep = raw.indexOf(':');
    String head = (sep >= 0 ? raw.substring(0, sep) : raw).trim();
    try {
      long pid = Long.parseLong(head);
      return pid > 0 ? pid : -1L;
    } catch (NumberFormatException e) {
      return -1L;
    }
  }

  private void requireSafeIds(String projectId, String runId) {
    if (root == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "外部执行未启用");
    }
    if (projectId == null || !ID.matcher(projectId).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法项目标识");
    }
    if (runId == null || !ID.matcher(runId).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
  }

  private Path ensureDirectory(Path parent, String segment) {
    Path p = parent.resolve(segment);
    if (!p.normalize().startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    try {
      if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
        try {
          Files.createDirectory(p);
          setOwnerOnlyPermissions(p, "rwx------");
        } catch (FileAlreadyExistsException ignored) {
          // 并发创建忽略
        }
      }
      if (isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "预算目录不可访问");
      }
      Path real = p.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      return real;
    } catch (ResponseStatusException e) {
      throw e;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "预算目录不可访问");
    }
  }

  private void checkTargetWritable(Path target) throws IOException {
    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "预算路径不可写入");
    }
    if (!target.toRealPath().startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界写入");
    }
  }

  private static boolean isSymbolicLink(Path p) throws IOException {
    return Files.exists(p, LinkOption.NOFOLLOW_LINKS)
        && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
            .isSymbolicLink();
  }

  private static void setOwnerOnlyPermissions(Path p, String perms) {
    try {
      Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
    } catch (Exception ignored) {
      // 非 POSIX 忽略
    }
  }

  private static Optional<BudgetRecord> parseRecord(
      JsonNode n, String expectedProjectId, String expectedRunId) {
    if (n == null || !n.isObject()) {
      return Optional.empty();
    }
    JsonNode schema = n.path("schemaVersion");
    if (!schema.isIntegralNumber() || schema.intValue() != SCHEMA_VERSION) {
      return Optional.empty();
    }
    String pid = text(n, "projectId");
    String rid = text(n, "runId");
    if (!expectedProjectId.equals(pid) || !expectedRunId.equals(rid)) {
      return Optional.empty();
    }
    JsonNode softNode = n.path("softLimitTokens");
    JsonNode reserveNode = n.path("reviewReserveTokens");
    JsonNode verNode = n.path("version");
    if (!softNode.isIntegralNumber() || !verNode.isIntegralNumber()) {
      return Optional.empty();
    }
    long softLimit = softNode.asLong(-1L);
    long reserve = reserveNode.isIntegralNumber() ? reserveNode.asLong(-1L) : 0L;
    int version = verNode.asInt(-1);
    if (softLimit <= 0L
        || softLimit > MAX_BUDGET_TOKENS
        || reserve < 0L
        || reserve > softLimit
        || version < 1) {
      return Optional.empty();
    }
    boolean includeScheduling = n.path("includeScheduling").asBoolean(false);
    boolean includeLinkedRevisions = n.path("includeLinkedRevisions").asBoolean(false);
    String scope = text(n, "scope");
    if (!SCOPE_SINGLE_RUN.equals(scope) && !SCOPE_RUN_WITH_LINKED_REVISIONS.equals(scope)) {
      scope = scopeFor(includeLinkedRevisions);
    }
    String updatedAt = text(n, "updatedAt");
    List<ExternalHubModels.BudgetHistoryEntry> history = new ArrayList<>();
    JsonNode histNode = n.path("history");
    if (histNode.isArray()) {
      for (JsonNode h : histNode) {
        if (!h.isObject()) continue;
        history.add(
            new ExternalHubModels.BudgetHistoryEntry(
                h.path("version").asInt(0),
                text(h, "updatedAt"),
                text(h, "operator"),
                text(h, "source"),
                text(h, "scope"),
                nullableLong(h.path("prevSoftLimitTokens")),
                nullableLong(h.path("newSoftLimitTokens")),
                nullableLong(h.path("prevReviewReserveTokens")),
                nullableLong(h.path("newReviewReserveTokens")),
                h.path("includeScheduling").asBoolean(false),
                h.path("includeLinkedRevisions").asBoolean(false),
                text(h, "reason")));
      }
    }
    return Optional.of(
        new BudgetRecord(
            SCHEMA_VERSION,
            pid,
            rid,
            scope,
            softLimit,
            reserve,
            includeScheduling,
            includeLinkedRevisions,
            version,
            updatedAt,
            List.copyOf(history)));
  }

  private static Long nullableLong(JsonNode n) {
    return n != null && n.isIntegralNumber() ? n.asLong() : null;
  }

  private static String text(JsonNode n, String field) {
    return n == null ? "" : n.path(field).asText("").trim();
  }
}
