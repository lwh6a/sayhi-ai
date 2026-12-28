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
import java.util.LinkedHashMap;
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
 * 独立存储统一收件箱的可撤销归档标记（<externalRoot>/inbox-archives/<projectId>/<runId>.json）。
 * 不触碰运行目录、manifest、事件、会话、回执、审批或自主调度状态。
 */
final class ExternalInboxArchiveStore {

  private static final Logger LOG = LoggerFactory.getLogger(ExternalInboxArchiveStore.class);
  private static final String ARCHIVE_DIR = "inbox-archives";
  private static final int SCHEMA_VERSION = 1;
  private static final long MAX_ARCHIVE_BYTES = 65_536L;
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

  private final Path root;
  private final ObjectMapper mapper;
  private final long maxBytes;
  private final Object[] locks = new Object[256];

  record ArchiveRecord(
      int schemaVersion,
      String projectId,
      String runId,
      String stateVersion,
      String originalBucket,
      String originalStatus,
      String reason,
      String archivedAt) {}

  ExternalInboxArchiveStore(Path root, ObjectMapper mapper, long maxFileBytes) {
    this.root = root;
    this.mapper = mapper;
    this.maxBytes = maxFileBytes > 0 ? Math.min(MAX_ARCHIVE_BYTES, maxFileBytes) : MAX_ARCHIVE_BYTES;
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
  }

  /** 按 (projectId, runId) 串行化归档/恢复写入，避免并发交错覆盖。 */
  <T> T withRunLock(String projectId, String runId, Supplier<T> action) {
    String key = projectId + "\n" + runId;
    Object lock = locks[(key.hashCode() & 0x7fffffff) % locks.length];
    synchronized (lock) {
      return action.get();
    }
  }

  /** 只读读取归档标记；任何路径异常、软链或内容损坏均降级返回 empty，不影响工单与列表展示。 */
  Optional<ArchiveRecord> read(String projectId, String runId) {
    if (root == null
        || projectId == null
        || runId == null
        || !ID.matcher(projectId).matches()
        || !ID.matcher(runId).matches()) {
      return Optional.empty();
    }
    Path base = root.resolve(ARCHIVE_DIR);
    Path projDir = base.resolve(projectId);
    Path file = projDir.resolve(runId + ".json");
    if (!file.normalize().startsWith(root)) {
      return Optional.empty();
    }
    try {
      if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(base) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
        LOG.warn("Ignoring archive marker under unsafe archive root for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      if (!Files.exists(projDir, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(projDir) || !Files.isDirectory(projDir, LinkOption.NOFOLLOW_LINKS)) {
        LOG.warn("Ignoring archive marker under unsafe project dir for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(file)) {
        LOG.warn("Ignoring symlink archive marker for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      BasicFileAttributes attrs =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile()) {
        LOG.warn("Ignoring non-regular archive marker for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      Path real = file.toRealPath();
      if (!real.startsWith(root)) {
        LOG.warn("Ignoring out-of-root archive marker for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      if (attrs.size() <= 0 || attrs.size() > maxBytes) {
        LOG.warn("Ignoring oversized or empty archive marker for project={} run={}", projectId, runId);
        return Optional.empty();
      }
      byte[] bytes = Files.readAllBytes(real);
      JsonNode n = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
      return parseRecord(n, projectId, runId);
    } catch (Exception e) {
      LOG.warn(
          "Ignoring unreadable archive marker for project={} run={} ({})",
          projectId,
          runId,
          e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /**
   * 写入前读取现有标记：路径含软链或越界时拒绝（403）；文件不存在或内容损坏时返回 empty 以便重新原子写入。
   */
  Optional<ArchiveRecord> readForWrite(String projectId, String runId) {
    requireSafeIds(projectId, runId);
    Path base = root.resolve(ARCHIVE_DIR);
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
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法归档目录");
      }
      if (!base.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (!Files.exists(projDir, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      if (isSymbolicLink(projDir) || !Files.isDirectory(projDir, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法归档目录");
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
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "归档路径不可写入");
      }
      Path real = file.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (attrs.size() <= 0 || attrs.size() > maxBytes) {
        return Optional.empty();
      }
      byte[] bytes = Files.readAllBytes(real);
      JsonNode n = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
      return parseRecord(n, projectId, runId);
    } catch (ResponseStatusException e) {
      throw e;
    } catch (Exception e) {
      return Optional.empty();
    }
  }

  /** 防软链、原子落盘写入归档标记；须在 withRunLock 内调用。 */
  ArchiveRecord write(ArchiveRecord record) {
    requireSafeIds(record.projectId(), record.runId());
    Path base = ensureDirectory(root, ARCHIVE_DIR);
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
      doc.put("stateVersion", record.stateVersion());
      doc.put("originalBucket", record.originalBucket());
      doc.put("originalStatus", record.originalStatus());
      doc.put("reason", record.reason());
      doc.put("archivedAt", record.archivedAt());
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
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入归档标记失败");
    }
  }

  /** 防软链移除归档标记；不存在时幂等返回 false；须在 withRunLock 内调用。 */
  boolean delete(String projectId, String runId) {
    requireSafeIds(projectId, runId);
    Path base = root.resolve(ARCHIVE_DIR);
    Path projDir = base.resolve(projectId);
    Path target = projDir.resolve(runId + ".json");
    if (!target.normalize().startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    try {
      if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      if (isSymbolicLink(base) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法归档目录");
      }
      if (!base.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (!Files.exists(projDir, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      if (isSymbolicLink(projDir) || !Files.isDirectory(projDir, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接或非法归档目录");
      }
      if (!projDir.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      if (isSymbolicLink(target)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
      }
      if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "归档路径不可删除");
      }
      if (!target.toRealPath().startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      return Files.deleteIfExists(target);
    } catch (ResponseStatusException e) {
      throw e;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "移除归档标记失败");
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
          // 首次并发创建同一目录时，按已存在路径继续复核
        }
      }
      if (isSymbolicLink(p)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
      }
      if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "归档目录不可访问");
      }
      Path real = p.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      return real;
    } catch (ResponseStatusException e) {
      throw e;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "归档目录不可访问");
    }
  }

  private void checkTargetWritable(Path target) throws IOException {
    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (isSymbolicLink(target)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
    }
    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "归档路径不可写入");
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
      // 非 POSIX 文件系统忽略
    }
  }

  private static Optional<ArchiveRecord> parseRecord(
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
    String stateVersion = text(n, "stateVersion").trim();
    String originalBucket = text(n, "originalBucket").trim();
    String originalStatus = text(n, "originalStatus").trim();
    String reason = text(n, "reason").trim();
    String archivedAt = text(n, "archivedAt").trim();
    if (!expectedProjectId.equals(pid)
        || !expectedRunId.equals(rid)
        || stateVersion.isEmpty()
        || !"attention".equals(originalBucket)
        || reason.isEmpty()
        || archivedAt.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new ArchiveRecord(
            SCHEMA_VERSION,
            pid,
            rid,
            stateVersion,
            originalBucket,
            originalStatus,
            reason,
            archivedAt));
  }

  private static String text(JsonNode n, String field) {
    return n == null ? "" : n.path(field).asText("");
  }
}
