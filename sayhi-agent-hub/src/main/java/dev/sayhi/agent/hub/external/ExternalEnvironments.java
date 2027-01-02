package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** 目录只接受 Hub 启动配置。项目、模型和 HTTP 请求都不能提供运行命令或连接参数。 */
final class ExternalEnvironments {
  private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
  private static final Pattern COMMIT = Pattern.compile("[a-f0-9]{40}|[a-f0-9]{64}");
  private static final List<String> REQUIRED = List.of("design", "worktree", "develop", "review");
  private static final Set<String> TYPES = Set.of("local", "mac-air", "server", "cloud-sandbox");

  record Profile(String id, String type, String project, boolean enabled, List<String> capabilities) {}
  record Selection(String project, String id) {}
  record Catalog(List<Selection> selections, List<Profile> profiles) {}
  record Entry(String id, String type, boolean enabled, List<String> capabilities, String status, String reason) {}
  record Binding(String id, String type, String baseRevision, String workspaceId, String worktreeId, String boundAt) {}
  record View(String selected, List<Entry> entries, Binding binding, String blocked) {}
  record Check(View view, Binding candidate) {}
  record Location(Path home, Path project, String git, String pid, String rid, JsonNode worktree) {}

  static Catalog read(Environment environment) {
    return Binder.get(environment).bind("sayhi.hub.autonomy.environments", Catalog.class)
        .orElse(new Catalog(null, null));
  }

  private static List<Profile> defaults(String project) {
    return List.of(
        new Profile("local", "local", project, true, REQUIRED),
        new Profile("air", "mac-air", project, false, List.of()),
        new Profile("server", "server", project, false, List.of()),
        new Profile("sandbox", "cloud-sandbox", project, false, List.of()));
  }

  private static String clean(String value) {
    return value == null ? "" : value.trim();
  }

  static Check inspect(Catalog catalog, Location location, JsonNode state, String problem) {
    String pid = location.pid();
    List<Selection> choices = catalog.selections() == null ? List.of() : catalog.selections().stream()
        .filter(c -> c != null && pid.equals(clean(c.project()))).toList();
    String requested = choices.isEmpty() ? "" : clean(choices.get(0).id());
    String selected = requested.isEmpty() ? "local" : requested;
    List<Profile> declared = catalog.profiles() == null ? List.of()
        : catalog.profiles().stream().filter(java.util.Objects::nonNull).toList();
    List<Profile> profiles = declared.stream().filter(p -> pid.equals(clean(p.project()))).toList();
    // 选择只指定目标，不改动本项目的目录。默认目录仍须通过下方匹配和就绪检查。
    if (profiles.isEmpty()) profiles = defaults(pid);

    Binding previous = binding(state);
    String blocked = "";
    if (!ID.matcher(selected).matches()) blocked = "执行环境标识格式无效";
    if (choices.size() > 1) blocked = "本项目存在多项环境选择，不能确定执行目标";
    List<Entry> rows = new ArrayList<>();
    List<Entry> matches = new ArrayList<>();
    LocalProbe probe = null;
    String health = problem;
    for (Profile profile : profiles) {
      String id = clean(profile.id());
      if (!ID.matcher(id).matches()) continue;
      String type = clean(profile.type());
      if (!TYPES.contains(type)) type = "unknown";
      List<String> caps = profile.capabilities() == null ? List.of()
          : profile.capabilities().stream().map(ExternalEnvironments::clean).filter(REQUIRED::contains).distinct().toList();
      String status;
      String reason;
      if ("unknown".equals(type)) {
        status = "unknown";
        reason = "不支持该环境类型";
      } else if (!"local".equals(type)) {
        status = "not_connected";
        reason = "尚无受信任的运行器，不能派发到此环境";
      } else if (!profile.enabled()) {
        status = "disabled";
        reason = "本机环境已停用";
      } else if (!caps.containsAll(REQUIRED)) {
        status = "unsupported";
        reason = "缺少 " + String.join("、", REQUIRED.stream().filter(k -> !caps.contains(k)).toList());
      } else {
        if (probe == null && health.isEmpty()) {
          try {
            probe = probeLocal(location);
          } catch (IOException | IllegalArgumentException e) {
            health = "无法核实项目仓库或本机工作区根目录";
          }
        }
        status = health.isEmpty() ? "ready" : "unavailable";
        reason = health.isEmpty() ? "本机调度配置、Git 和隔离目录检查通过" : health;
      }
      Entry row = new Entry(id, type, profile.enabled(), caps, status, reason);
      rows.add(row);
      if (selected.equals(id)) matches.add(row);
    }
    if (blocked.isEmpty() && matches.isEmpty()) {
      boolean elsewhere = declared.stream().anyMatch(p -> selected.equals(clean(p.id())) && !pid.equals(clean(p.project())));
      blocked = elsewhere ? "选定环境不在本项目授权范围" : "本项目未登记选定的执行环境";
    }
    if (matches.size() > 1) blocked = "该项目的环境标识重复，不能确定执行目标";
    if (blocked.isEmpty() && !"ready".equals(matches.get(0).status())) blocked = matches.get(0).reason();
    if (state != null && state.has("environmentBinding") && previous == null) {
      blocked = "原工单绑定不可读，禁止重新绑定";
    }

    Binding candidate = null;
    if (blocked.isEmpty()) {
      try {
        candidate = localBinding(selected, location, probe);
        if (previous != null && (!previous.id().equals(candidate.id())
            || !previous.type().equals(candidate.type()) || !previous.baseRevision().equals(candidate.baseRevision())
            || !previous.workspaceId().equals(candidate.workspaceId())
            || !previous.worktreeId().isEmpty() && !previous.worktreeId().equals(candidate.worktreeId()))) {
          blocked = "当前工单的环境、基线或隔离目录与原绑定不符，未切换执行目标";
        }
      } catch (IOException | IllegalArgumentException e) {
        blocked = "当前工单的隔离目录、工作区登记或锁定基线无法核实";
      }
    }
    String display = ID.matcher(selected).matches() ? selected : "";
    return new Check(new View(display, List.copyOf(rows), previous, blocked), candidate);
  }

  static Binding binding(JsonNode state) {
    if (state == null || !state.has("environmentBinding")) return null;
    JsonNode b = state.path("environmentBinding");
    String id = b.path("id").asText("");
    String base = b.path("baseRevision").asText("");
    String workspace = b.path("workspaceId").asText("");
    String worktree = b.path("worktreeId").asText("");
    if (!worktree.isEmpty() && !worktree.matches("[a-f0-9]{64}")) return null;
    if (!ID.matcher(id).matches() || !"local".equals(b.path("type").asText())
        || !COMMIT.matcher(base).matches() || !workspace.matches("[a-f0-9]{64}")) return null;
    try {
      return new Binding(id, "local", base, workspace, worktree, Instant.parse(b.path("boundAt").asText("")).toString());
    } catch (DateTimeParseException invalidTime) {
      return null;
    }
  }

  static void bind(ObjectNode state, Binding binding) {
    if (state.has("environmentBinding")) {
      if (!binding.worktreeId().isEmpty() && !state.path("environmentBinding").has("worktreeId")) {
        ((ObjectNode) state.get("environmentBinding")).put("worktreeId", binding.worktreeId());
      }
      return;
    }
    state.putObject("environmentBinding").put("id", binding.id()).put("type", binding.type())
        .put("baseRevision", binding.baseRevision()).put("workspaceId", binding.workspaceId())
        .put("boundAt", binding.boundAt());
    if (!binding.worktreeId().isEmpty()) {
      ((ObjectNode) state.get("environmentBinding")).put("worktreeId", binding.worktreeId());
    }
  }

  private record LocalProbe(Path home, Path project, String sourceHead) {}

  private static LocalProbe probeLocal(Location location) throws IOException {
    if (location.home() == null || location.project() == null || !location.project().isAbsolute()) {
      throw new IOException();
    }
    Path home = location.home().toRealPath();
    Path project = location.project().toRealPath();
    if (!Files.isDirectory(home) || !Files.isWritable(home) || !Files.isDirectory(project)) throw new IOException();
    Path trees = home.resolve("worktrees");
    if (project.startsWith(trees) || trees.startsWith(project)) throw new IOException();
    for (Path dir : List.of(trees, trees.resolve(location.pid()))) {
      if (!Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)
          && (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(dir))) {
        throw new IOException();
      }
    }
    return new LocalProbe(home, project, head(location.git(), project));
  }

  private static Binding localBinding(String selected, Location location, LocalProbe probe) throws IOException {
    Path home = probe.home();
    Path project = probe.project();
    Path target = home.resolve("worktrees").resolve(location.pid()).resolve(location.rid());
    JsonNode existing = location.worktree();
    String base = probe.sourceHead();
    if (existing != null) {
      // 已建立的隔离开发依附自己的提交。主线可继续前进，不能据此替换或作废隔离副本基线。
      base = existing.path("baseRevision").asText("");
      if (!COMMIT.matcher(base).matches() || !location.pid().equals(existing.path("projectId").asText())
          || !location.rid().equals(existing.path("runId").asText())
          || !project.toString().equals(existing.path("projectRoot").asText())
          || !target.toString().equals(existing.path("cwd").asText())
          || !target.toRealPath().equals(target) || !Files.isWritable(target)
          || !base.equals(head(location.git(), target))) throw new IOException();
    } else if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException();
    }
    String workspace = workspaceId(home, project, target);
    String worktreeId = existing == null ? "" : workspaceId(home, target, project);
    return new Binding(selected, "local", base, workspace, worktreeId, Instant.now().toString());
  }

  // 绑定实际目录身份及每单保留位置，目录已存在时还要核对 CLI 的登记和当前 HEAD。
  private static String workspaceId(Path home, Path project, Path target) throws IOException {
    Object installation = Files.readAttributes(home, BasicFileAttributes.class).fileKey();
    Object source = Files.readAttributes(project, BasicFileAttributes.class).fileKey();
    if (installation == null || source == null) throw new IOException();
    String key = String.join("\0", installation.toString(), project.toString(), source.toString(), target.toString());
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String head(String gitBin, Path directory) throws IOException {
    ProcessBuilder builder = new ProcessBuilder(gitBin, "-C", directory.toString(),
        "rev-parse", "--show-toplevel", "HEAD");
    builder.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
    builder.environment().put("GIT_NO_LAZY_FETCH", "1");
    Process git = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      if (!git.waitFor(3, TimeUnit.SECONDS) || git.exitValue() != 0) throw new IOException();
      List<String> fields = new String(git.getInputStream().readNBytes(8192), StandardCharsets.UTF_8).lines().toList();
      if (fields.size() != 2 || !directory.toString().equals(fields.get(0))
          || !COMMIT.matcher(fields.get(1)).matches()) throw new IOException();
      return fields.get(1);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new IOException(stopped);
    } finally {
      if (git.isAlive()) git.destroyForcibly();
    }
  }
}
