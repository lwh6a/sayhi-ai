package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 顺序队列持久化存储（<externalRoot>/queue/）：
 * <ul>
 *   <li>与现有单工单目录、收件箱归档、审批决定完全隔离；</li>
 *   <li>全部读写做逐段标识校验、拒绝软链接与目录越界检查；</li>
 *   <li>CLI 与 Hub 共用同一项目级原子锁文件协议（CREATE_NEW + 死 PID 保护恢复），避免并发竞态。</li>
 * </ul>
 */
final class ExternalQueueStore {

  private static final Logger LOG = LoggerFactory.getLogger(ExternalQueueStore.class);
  private static final String QUEUE_DIR = "queue";
  private static final String STATE_DIR = "state";
  private static final String ITEMS_DIR = "items";
  private static final String LOCKS_DIR = "locks";
  private static final long MAX_JSON_BYTES = 256 * 1024L;
  private static final long LOCK_WAIT_MS = 1_500L;
  private static final long LOCK_POLL_MS = 25L;
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

  private final Path root;
  private final ObjectMapper mapper;
  private final Object[] jvmLocks = new Object[128];

  @FunctionalInterface
  interface LockAction<T> {
    T run() throws IOException;
  }

  ExternalQueueStore(Path root, ObjectMapper mapper) {
    this.root = root;
    this.mapper = mapper;
    for (int i = 0; i < jvmLocks.length; i++) {
      jvmLocks[i] = new Object();
    }
  }

  boolean isAvailable() {
    return root != null;
  }

  static boolean isValidId(String id) {
    return id != null && ID.matcher(id).matches();
  }

  /**
   * 规范化规格指纹（与 CLI queue-store.mts 完全一致）：
   * 用于幂等提交判定与防同键不同内容静默覆盖。
   */
  String computeSpecHash(ExternalQueueModels.QueueTaskRecord task) {
    if (task == null) {
      return "";
    }
    List<ExternalQueueModels.DependencySpec> deps =
        task.dependsOn() == null ? List.of() : new ArrayList<>(task.dependsOn());
    deps =
        deps.stream()
            .filter(d -> d != null && d.taskId() != null && !d.taskId().isBlank())
            .sorted(Comparator.comparing(d -> d.taskId().trim()))
            .toList();
    StringBuilder depBuf = new StringBuilder();
    for (int i = 0; i < deps.size(); i++) {
      if (i > 0) depBuf.append(',');
      depBuf.append(deps.get(i).taskId().trim()).append(':').append(deps.get(i).normalizedRequire());
    }
    ExternalQueueModels.BudgetSpec b = task.budget();
    ExternalQueueModels.BaseVersionSpec bv = task.baseVersion();
    String canonical =
        "v1\n"
            + "projectId=" + jsonStr(task.projectId()) + "\n"
            + "repoKey=" + jsonStr(task.repoKey()) + "\n"
            + "title=" + jsonStr(task.title()) + "\n"
            + "goal=" + jsonStr(task.goal()) + "\n"
            + "scope=" + jsonStr(task.scope()) + "\n"
            + "priority=" + jsonStr(normalizePriority(task.priority())) + "\n"
            + "deliverables=" + jsonStr(task.deliverables()) + "\n"
            + "dependsOn=" + depBuf + "\n"
            + "budget.maxTokens=" + (b != null && b.maxTokens() != null ? b.maxTokens() : "") + "\n"
            + "budget.maxRuns=" + (b != null && b.maxRuns() != null ? b.maxRuns() : "") + "\n"
            + "budget.costLimit=" + jsonStr(b == null ? "" : b.costLimit()) + "\n"
            + "budget.note=" + jsonStr(b == null ? "" : b.note()) + "\n"
            + (b != null
                    && (b.softLimitTokens() != null
                        || b.reviewReserveTokens() != null
                        || Boolean.TRUE.equals(b.includeScheduling()))
                ? ("budget.softLimitTokens="
                        + (b.softLimitTokens() != null ? b.softLimitTokens() : "")
                        + "\n"
                        + "budget.reviewReserveTokens="
                        + (b.reviewReserveTokens() != null ? b.reviewReserveTokens() : "")
                        + "\n"
                        + "budget.includeScheduling="
                        + Boolean.TRUE.equals(b.includeScheduling())
                        + "\n")
                : "")
            + "baseVersion.branch=" + jsonStr(bv == null ? "" : bv.branch()) + "\n"
            + "baseVersion.commit=" + jsonStr(bv == null ? "" : bv.commit()) + "\n";
    return sha256(canonical);
  }

  static String normalizePriority(String raw) {
    String s = raw == null ? "" : raw.trim().toLowerCase();
    return switch (s) {
      case ExternalQueueModels.PRIORITY_HIGH -> ExternalQueueModels.PRIORITY_HIGH;
      case ExternalQueueModels.PRIORITY_LOW -> ExternalQueueModels.PRIORITY_LOW;
      default -> ExternalQueueModels.PRIORITY_NORMAL;
    };
  }

  private String jsonStr(String value) {
    String clean = value == null ? "" : value.trim();
    try {
      return mapper.writeValueAsString(clean);
    } catch (Exception e) {
      return "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /**
   * 在项目级跨进程协作锁下执行写操作。
   * 返回 Optional.empty() 表示锁被其它存活进程占用或锁状态无法确认，调用方应放弃本轮而非强行覆盖。
   */
  <T> Optional<T> tryWithProjectLock(String projectId, LockAction<T> action) {
    if (root == null || !isValidId(projectId)) {
      return Optional.empty();
    }
    Object monitor = jvmLocks[(projectId.hashCode() & 0x7fffffff) % jvmLocks.length];
    synchronized (monitor) {
      Path lockDir;
      try {
        lockDir = ensureSafeDir(QUEUE_DIR, LOCKS_DIR);
      } catch (IOException e) {
        LOG.warn("Queue lock dir unavailable for project={}", projectId);
        return Optional.empty();
      }
      Path lockFile = lockDir.resolve(projectId + ".op.lock");
      String token = ProcessHandle.current().pid() + ":" + UUID.randomUUID();
      if (!acquireLockFile(lockFile, token)) {
        return Optional.empty();
      }
      try {
        return Optional.ofNullable(action.run());
      } catch (IOException e) {
        LOG.warn("Queue locked operation failed for project={} ({})", projectId, e.getMessage());
        return Optional.empty();
      } finally {
        releaseLockFile(lockFile, token);
      }
    }
  }

  private boolean acquireLockFile(Path lockFile, String token) {
    long deadline = System.currentTimeMillis() + LOCK_WAIT_MS;
    while (true) {
      if (tryCreateExclusive(lockFile, token)) {
        return true;
      }
      if (tryReclaimDeadPidLock(lockFile, token)) {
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

  private boolean tryCreateExclusive(Path file, String content) {
    try (FileChannel ch =
        FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      ByteBuffer buf = ByteBuffer.wrap((content + "\n").getBytes(StandardCharsets.UTF_8));
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
      setPrivatePermissions(file);
      return true;
    } catch (FileAlreadyExistsException e) {
      return false;
    } catch (IOException e) {
      return false;
    }
  }

  /** 仅在确凿证实原锁持有 PID 已死亡且通过 recovery guard 独占保护时才清理死锁。 */
  private boolean tryReclaimDeadPidLock(Path lockFile, String newToken) {
    Path guardFile = lockFile.resolveSibling(lockFile.getFileName() + ".recover");
    String guardToken = ProcessHandle.current().pid() + ":" + UUID.randomUUID();
    if (!tryCreateExclusive(guardFile, guardToken)) {
      return false;
    }
    try {
      String existing = readPlainSmallFile(lockFile, 128);
      if (existing == null || existing.isBlank()) {
        return false;
      }
      long pid = parsePidPrefix(existing);
      if (pid <= 0 || pid == ProcessHandle.current().pid()) {
        return false;
      }
      Optional<ProcessHandle> ph = ProcessHandle.of(pid);
      if (ph.isPresent() && ph.get().isAlive()) {
        return false;
      }
      String again = readPlainSmallFile(lockFile, 128);
      if (!existing.equals(again)) {
        return false;
      }
      Files.deleteIfExists(lockFile);
      return tryCreateExclusive(lockFile, newToken);
    } catch (IOException e) {
      return false;
    } finally {
      releaseLockFile(guardFile, guardToken);
    }
  }

  private static long parsePidPrefix(String text) {
    String trimmed = text.trim();
    int sep = trimmed.indexOf(':');
    String head = sep >= 0 ? trimmed.substring(0, sep) : trimmed;
    try {
      return Long.parseLong(head.trim());
    } catch (NumberFormatException e) {
      return -1L;
    }
  }

  private void releaseLockFile(Path lockFile, String token) {
    try {
      String current = readPlainSmallFile(lockFile, 128);
      if (current != null && token.equals(current.trim())) {
        Files.deleteIfExists(lockFile);
      }
    } catch (IOException ignored) {
      // 忽略释放失败
    }
  }

  // ---------- 读取（严格只读、不改盘、不跟随软链） ----------

  ExternalQueueModels.QueueControlState readControlState(String projectId) {
    if (root == null || !isValidId(projectId)) {
      return ExternalQueueModels.QueueControlState.defaultOff(projectId == null ? "" : projectId);
    }
    Path file = safeExistingFile(QUEUE_DIR, STATE_DIR, projectId + ".json");
    if (file == null) {
      return ExternalQueueModels.QueueControlState.defaultOff(projectId);
    }
    try {
      String text = readPlainSmallFile(file, MAX_JSON_BYTES);
      if (text == null) {
        return ExternalQueueModels.QueueControlState.defaultOff(projectId);
      }
      ExternalQueueModels.QueueControlState parsed =
          mapper.readValue(text, ExternalQueueModels.QueueControlState.class);
      if (parsed == null || !projectId.equals(parsed.projectId())) {
        return ExternalQueueModels.QueueControlState.defaultOff(projectId);
      }
      return parsed;
    } catch (Exception e) {
      LOG.warn("Ignoring unreadable queue control state for project={}", projectId);
      return ExternalQueueModels.QueueControlState.defaultOff(projectId);
    }
  }

  Optional<ExternalQueueModels.QueueTaskRecord> readTask(String projectId, String taskId) {
    if (root == null || !isValidId(projectId) || !isValidId(taskId)) {
      return Optional.empty();
    }
    Path file = safeExistingFile(QUEUE_DIR, ITEMS_DIR, projectId, taskId + ".json");
    if (file == null) {
      return Optional.empty();
    }
    try {
      String text = readPlainSmallFile(file, MAX_JSON_BYTES);
      if (text == null) {
        return Optional.empty();
      }
      ExternalQueueModels.QueueTaskRecord task =
          mapper.readValue(text, ExternalQueueModels.QueueTaskRecord.class);
      if (task == null || !projectId.equals(task.projectId()) || !taskId.equals(task.taskId())) {
        return Optional.empty();
      }
      return Optional.of(task);
    } catch (Exception e) {
      LOG.warn("Ignoring unreadable queue task project={} task={}", projectId, taskId);
      return Optional.empty();
    }
  }

  List<ExternalQueueModels.QueueTaskRecord> listTasks(String projectId) {
    if (root == null || !isValidId(projectId)) {
      return List.of();
    }
    Path dir = safeExistingDir(QUEUE_DIR, ITEMS_DIR, projectId);
    if (dir == null) {
      return List.of();
    }
    List<ExternalQueueModels.QueueTaskRecord> out = new ArrayList<>();
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
      for (Path entry : ds) {
        String name = entry.getFileName().toString();
        if (!name.endsWith(".json")) {
          continue;
        }
        String taskId = name.substring(0, name.length() - ".json".length());
        if (!isValidId(taskId)) {
          continue;
        }
        readTask(projectId, taskId).ifPresent(out::add);
      }
    } catch (IOException ignored) {
      return List.of();
    }
    out.sort(
        Comparator.comparing(
                (ExternalQueueModels.QueueTaskRecord t) ->
                    t.enqueuedAt() == null ? "" : t.enqueuedAt())
            .thenComparing(t -> t.createdAt() == null ? "" : t.createdAt())
            .thenComparing(ExternalQueueModels.QueueTaskRecord::taskId));
    return out;
  }

  /** 列出 queue/items 下出现过的合法 projectId（仅作内部核对，展示时必须过滤白名单）。 */
  List<String> listQueueProjectIds() {
    if (root == null) {
      return List.of();
    }
    Path dir = safeExistingDir(QUEUE_DIR, ITEMS_DIR);
    if (dir == null) {
      return List.of();
    }
    List<String> ids = new ArrayList<>();
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
      for (Path p : ds) {
        String name = p.getFileName().toString();
        if (isValidId(name) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          ids.add(name);
        }
      }
    } catch (IOException ignored) {
      return List.of();
    }
    ids.sort(Comparator.naturalOrder());
    return ids;
  }

  // ---------- 原子写入 ----------

  void saveControlState(ExternalQueueModels.QueueControlState state) throws IOException {
    if (root == null || state == null || !isValidId(state.projectId())) {
      throw new IOException("invalid queue control state");
    }
    Path dir = ensureSafeDir(QUEUE_DIR, STATE_DIR);
    Path target = dir.resolve(state.projectId() + ".json");
    writeJsonAtomic(target, state);
  }

  void saveTask(ExternalQueueModels.QueueTaskRecord task) throws IOException {
    if (root == null || task == null || !isValidId(task.projectId()) || !isValidId(task.taskId())) {
      throw new IOException("invalid queue task");
    }
    Path dir = ensureSafeDir(QUEUE_DIR, ITEMS_DIR, task.projectId());
    Path target = dir.resolve(task.taskId() + ".json");
    writeJsonAtomic(target, task);
  }

  void writeJsonAtomic(Path target, Object value) throws IOException {
    if (!target.normalize().startsWith(root)) {
      throw new IOException("out of root");
    }
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && isSymlink(target)) {
      throw new IOException("refuse symlink target");
    }
    byte[] bytes = (mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n")
        .getBytes(StandardCharsets.UTF_8);
    Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
    try (FileChannel ch =
        FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      ByteBuffer buf = ByteBuffer.wrap(bytes);
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
    } catch (IOException e) {
      Files.deleteIfExists(tmp);
      throw e;
    }
    setPrivatePermissions(tmp);
    try {
      try {
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  // ---------- 安全路径辅助 ----------

  private Path safeExistingDir(String... parts) {
    if (root == null) return null;
    Path p = root;
    for (String part : parts) {
      if (part == null || part.isBlank() || part.contains("/") || part.contains("\\") || part.contains("..")) {
        return null;
      }
      p = p.resolve(part);
      if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)
          || isSymlink(p)
          || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
        return null;
      }
    }
    try {
      Path real = p.toRealPath();
      return real.startsWith(root) ? real : null;
    } catch (IOException e) {
      return null;
    }
  }

  private Path safeExistingFile(String... parts) {
    if (root == null || parts.length == 0) return null;
    Path p = root;
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part == null || part.isBlank() || part.contains("/") || part.contains("\\") || part.contains("..")) {
        return null;
      }
      p = p.resolve(part);
      if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS) || isSymlink(p)) {
        return null;
      }
      if (i < parts.length - 1) {
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          return null;
        }
      } else {
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          return null;
        }
      }
    }
    try {
      Path real = p.toRealPath();
      return real.startsWith(root) ? real : null;
    } catch (IOException e) {
      return null;
    }
  }

  private Path ensureSafeDir(String... parts) throws IOException {
    Path p = root;
    for (String part : parts) {
      if (part == null || part.isBlank() || part.contains("/") || part.contains("\\") || part.contains("..")) {
        throw new IOException("invalid path segment");
      }
      p = p.resolve(part);
      if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
        if (isSymlink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException("unsafe dir segment");
        }
      } else {
        Files.createDirectory(p);
        setPrivateDirPermissions(p);
      }
    }
    Path real = p.toRealPath();
    if (!real.startsWith(root)) {
      throw new IOException("path escapes root");
    }
    return real;
  }

  private static boolean isSymlink(Path p) {
    try {
      return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
          .isSymbolicLink();
    } catch (IOException e) {
      return true;
    }
  }

  private String readPlainSmallFile(Path file, long maxBytes) {
    try {
      BasicFileAttributes attrs =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink() || !attrs.isRegularFile() || attrs.size() > maxBytes) {
        return null;
      }
      Path real = file.toRealPath();
      if (!real.startsWith(root)) {
        return null;
      }
      return Files.readString(real, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  private static void setPrivatePermissions(Path file) {
    try {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    } catch (Exception ignored) {
      // 非 POSIX 忽略
    }
  }

  private static void setPrivateDirPermissions(Path dir) {
    try {
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    } catch (Exception ignored) {
      // 非 POSIX 忽略
    }
  }
}
