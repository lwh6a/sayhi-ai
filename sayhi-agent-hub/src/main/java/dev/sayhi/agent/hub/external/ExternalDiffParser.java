package dev.sayhi.agent.hub.external;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把统一格式的 Git diff 文本解析成行级差异，供页面直接展示 +/-。 */
public final class ExternalDiffParser {

  private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@");

  private ExternalDiffParser() {}

  /** 解析结果：行级差异、是否被截断、文件数与增删行数。 */
  public record Parsed(
      List<ExternalHubModels.DiffLine> lines, boolean truncated, int files, int adds, int dels) {}

  /** 轻量补丁统计：不构造全量行级差异，供列表与收件箱快速辨识改动。 */
  public record Summary(
      boolean truncated, int files, int adds, int dels, List<String> sampleFiles) {}

  public static Summary summarize(String patch, int maxLines) {
    int lineCount = 0;
    int oldLine = 0;
    int newLine = 0;
    int files = 0;
    int adds = 0;
    int dels = 0;
    boolean truncated = false;
    boolean fileHeader = true;
    List<String> sampleFiles = new ArrayList<>();
    int len = patch.length();
    int pos = 0;
    while (pos <= len) {
      int nl = patch.indexOf('\n', pos);
      boolean last = nl < 0;
      String line = last ? patch.substring(pos) : patch.substring(pos, nl);
      if (last && line.isEmpty()) {
        break;
      }
      if (lineCount >= maxLines) {
        truncated = true;
        break;
      }
      if (line.startsWith("diff --git")) {
        fileHeader = true;
      }
      if (line.startsWith("@@")) {
        fileHeader = false;
        Matcher m = HUNK.matcher(line);
        if (m.find()) {
          oldLine = Integer.parseInt(m.group(1));
          newLine = Integer.parseInt(m.group(2));
        }
        lineCount += 1;
      } else if (line.startsWith("diff --git")
          || line.startsWith("index ")
          || (fileHeader && (line.startsWith("--- ") || line.startsWith("+++ ")))
          || line.startsWith("new file")
          || line.startsWith("deleted file")
          || line.startsWith("rename ")
          || line.startsWith("similarity ")
          || line.startsWith("Binary files")
          || line.startsWith("\\")) {
        if (line.startsWith("diff --git ")) {
          files += 1;
          if (sampleFiles.size() < 3) {
            String name = extractFileName(line);
            if (!name.isEmpty()) {
              sampleFiles.add(name);
            }
          }
        }
        lineCount += 1;
      } else if (line.startsWith("+")) {
        newLine += 1;
        adds += 1;
        lineCount += 1;
      } else if (line.startsWith("-")) {
        oldLine += 1;
        dels += 1;
        lineCount += 1;
      } else if (oldLine != 0 || newLine != 0) {
        oldLine += 1;
        newLine += 1;
        lineCount += 1;
      }
      if (last) {
        break;
      }
      pos = nl + 1;
    }
    return new Summary(truncated, files, adds, dels, List.copyOf(sampleFiles));
  }

  public static String extractFileName(String diffGitLine) {
    if (diffGitLine == null || !diffGitLine.startsWith("diff --git ")) {
      return "";
    }
    int idx = diffGitLine.indexOf(" b/");
    if (idx >= 0 && idx + 3 < diffGitLine.length()) {
      String raw = diffGitLine.substring(idx + 3).trim();
      if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
        raw = raw.substring(1, raw.length() - 1);
      }
      return raw;
    }
    return "";
  }

  public static Parsed parseAll(String patch, int maxLines) {
    List<ExternalHubModels.DiffLine> out = new ArrayList<>();
    int oldLine = 0;
    int newLine = 0;
    int files = 0;
    int adds = 0;
    int dels = 0;
    boolean truncated = false;
    boolean fileHeader = true;
    String[] lines = patch.split("\n", -1);
    for (int i = 0; i < lines.length; i += 1) {
      String line = lines[i];
      boolean last = i == lines.length - 1;
      if (last && line.isEmpty()) {
        break; // 补丁尾部换行
      }
      if (out.size() >= maxLines) {
        truncated = true;
        out.add(new ExternalHubModels.DiffLine("meta", null, null, "…（差异过长，已截断）"));
        break;
      }
      if (line.startsWith("diff --git")) fileHeader = true;
      if (line.startsWith("@@")) {
        fileHeader = false;
        Matcher m = HUNK.matcher(line);
        if (m.find()) {
          oldLine = Integer.parseInt(m.group(1));
          newLine = Integer.parseInt(m.group(2));
        }
        out.add(new ExternalHubModels.DiffLine("hunk", null, null, line));
        continue;
      }
      if (line.startsWith("diff --git")
          || line.startsWith("index ")
          || (fileHeader && (line.startsWith("--- ") || line.startsWith("+++ ")))
          || line.startsWith("new file")
          || line.startsWith("deleted file")
          || line.startsWith("rename ")
          || line.startsWith("similarity ")
          || line.startsWith("Binary files")
          || line.startsWith("\\")) {
        if (line.startsWith("diff --git ")) {
          files += 1;
        }
        out.add(new ExternalHubModels.DiffLine("meta", null, null, line));
        continue;
      }
      if (line.startsWith("+")) {
        out.add(new ExternalHubModels.DiffLine("add", null, newLine, line.substring(1)));
        newLine += 1;
        adds += 1;
        continue;
      }
      if (line.startsWith("-")) {
        out.add(new ExternalHubModels.DiffLine("del", oldLine, null, line.substring(1)));
        oldLine += 1;
        dels += 1;
        continue;
      }
      if (oldLine == 0 && newLine == 0) {
        continue; // 首个 hunk 之前的杂项行
      }
      String text = line.startsWith(" ") ? line.substring(1) : line;
      out.add(new ExternalHubModels.DiffLine("ctx", oldLine, newLine, text));
      oldLine += 1;
      newLine += 1;
    }
    return new Parsed(out, truncated, files, adds, dels);
  }

  public static int countFiles(String patch) {
    int n = 0;
    for (String line : patch.split("\n")) {
      if (line.startsWith("diff --git ")) {
        n += 1;
      }
    }
    return n;
  }

  /** 按出现顺序提取统一 diff 中全部变更文件路径（去重）。 */
  public static List<String> extractAllFiles(String patch) {
    if (patch == null || patch.isEmpty()) {
      return List.of();
    }
    Set<String> files = new LinkedHashSet<>();
    int len = patch.length();
    int pos = 0;
    while (pos <= len) {
      int nl = patch.indexOf('\n', pos);
      boolean last = nl < 0;
      String line = last ? patch.substring(pos) : patch.substring(pos, nl);
      if (line.startsWith("diff --git ")) {
        String name = extractFileName(line);
        if (!name.isEmpty()) {
          files.add(name);
        }
      }
      if (last) {
        break;
      }
      pos = nl + 1;
    }
    return List.copyOf(files);
  }
}
