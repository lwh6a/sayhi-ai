package dev.sayhi.agent.hub.bot;

import dev.sayhi.agent.hub.external.ExternalHubModels;
import dev.sayhi.agent.hub.external.ExternalHubService;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * SH-10 群内按精确短号只读查询外部开发工单进度。
 *
 * <p>只读契约：只调用 {@link ExternalHubService} 的只读查询（列表与详情），不持有、不调用任何创建、更新、
 * 审批、触发或模型调用接口；群内不产生任何状态变更。输出按白名单字段组装，只取标题、阶段、已知用量、
 * 安全阻断类别与当前补丁短号，绝不输出需求原文、日志、密钥、路径、身份资料、代码或权限外信息。
 */
@Component
@ConditionalOnProperty(name = "sayhi.hub.feishu.enabled", havingValue = "true")
class FeishuTicketProgress {

    /** 本命令形态；与既有命令词不重叠，未命中时完全按原行为处理。 */
    static final String COMMAND = "/工单进度";

    // 固定话术集中一处，便于复核。
    private static final String DISABLED = "进度查询未启用。";
    private static final String BAD_FORMAT = "短号格式不正确，仅支持 SH 编号或工单短号。";
    private static final String NOT_FOUND = "未在获准项目内找到该短号。";
    private static final String UNAVAILABLE = "查询暂时不可用，请稍后在桌面工作台查看。";
    private static final String INDISTINCT = "本项目内存在多个无法区分的工单，请在桌面工作台核对。";
    private static final String DESKTOP = "审批与操作请在桌面工作台由人工完成。";
    private static final String TITLE_HIDDEN = "（主题已隐去）";

    private static final int MAX_REPLY = 800;
    private static final int MAX_CANDIDATES = 5;
    private static final int MAX_TITLE_POINTS = 40;
    private static final int SHORT_ID_LENGTH = 12;

    private static final Pattern SH_INPUT = Pattern.compile("(?i)^SH-(\\d{1,9})$");
    /** 任何 SH-<数字> 写法；用于把非法编号写法挡在原始短号之外，不做静默降级。 */
    private static final Pattern SH_SHAPED = Pattern.compile("(?i)^SH-\\d+$");
    private static final Pattern SHORT_INPUT = Pattern.compile("^[A-Za-z0-9_-]{4,64}$");
    private static final Pattern SH_TITLE = Pattern.compile("^\\s*(?i:SH)-(\\d{1,9})(?![0-9A-Za-z])");
    private static final Pattern TITLE_REJECT = Pattern.compile(
            "(?i)(https?://|[a-z]:\\\\|/(users|home|private|tmp|root|var|etc|opt|srv|app|data)/"
                    + "|(?<![A-Za-z0-9._-])/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+"
                    + "|`|<[^>]*>"
                    + "|\\b[\\w.+-]+@[\\w-]+\\.[\\w.-]+\\b"
                    + "|(?:token|secret|password|api[_-]?key)\\s*[:=]"
                    + "|[0-9a-f]{16,}|[A-Za-z0-9+/]{24,}={0,2})");

    private final ExternalHubService external;
    private final FeishuTicketProgressConfig config;
    /**
     * 本机器人绑定的唯一外部项目标识，取自服务端启动期配置 {@code sayhi.hub.project-id}。
     *
     * <p>该键与 {@link ExternalHubService} 的项目授权用的是同一个键，业务项目与外部项目属同一命名空间，
     * 因此这里做精确相等比对即可。绝不来信、当前存在的第一个项目或任何运行时来源推断。
     */
    private final String boundProjectId;

    FeishuTicketProgress(
            ExternalHubService external, FeishuTicketProgressConfig config, ProjectProperties project) {
        this.external = external;
        this.config = config;
        String id = project == null || project.projectId() == null ? "" : project.projectId().trim();
        this.boundProjectId = id;
    }

    /** 命中本命令形态时返回群内回复；不属于本命令时返回 null，交还原有处理。 */
    String reply(String text) {
        if (!isCommand(text)) {
            return null;
        }
        if (!config.enabled()) {
            // 开关关闭：不查询 Hub，不透露任何工单信息。
            return DISABLED;
        }
        String token = argument(text);
        if (token == null) {
            // 不回显用户原文。
            return BAD_FORMAT;
        }
        try {
            return lookup(token);
        } catch (RuntimeException e) {
            // 只读查询失败：固定一句，不输出异常信息。
            return UNAVAILABLE;
        }
    }

    static boolean isCommand(String text) {
        if (text == null) {
            return false;
        }
        String body = text.replace('\u00a0', ' ').strip();
        if (!body.startsWith(COMMAND)) {
            return false;
        }
        if (body.length() == COMMAND.length()) {
            return true;
        }
        char next = body.charAt(COMMAND.length());
        return Character.isWhitespace(next) || next == ':' || next == '：';
    }

    /** 恰好一个参数且符合短号字符集时才返回；否则按格式非法处理。 */
    private static String argument(String text) {
        String body = text.replace('\u00a0', ' ').strip();
        String rest = body.substring(COMMAND.length()).strip();
        if (rest.isEmpty()) {
            return null;
        }
        String[] parts = rest.split("[\\s:：]+");
        if (parts.length != 1) {
            return null;
        }
        String token = parts[0];
        if (SH_SHAPED.matcher(token).matches()) {
            // SH 编号写法只有一种合法形态；位数超限等写法按格式非法，不静默降级成原始短号去比对。
            return SH_INPUT.matcher(token).matches() ? token : null;
        }
        return SHORT_INPUT.matcher(token).matches() ? token : null;
    }

    private String lookup(String token) {
        if (!external.isEnabled()) {
            return UNAVAILABLE;
        }
        if (boundProjectId.isEmpty()) {
            // 未绑定项目：不枚举、不推断任何项目，直接安全失败。
            return UNAVAILABLE;
        }
        List<ExternalHubModels.RunSummary> allowed = new ArrayList<>();
        List<ExternalHubModels.RunSummary> matches = new ArrayList<>();
        // 只读本机器人绑定的这一个项目，不列举其它项目；项目未获授权时服务端校验抛错，转成固定话术。
        for (ExternalHubModels.RunSummary run : external.listRuns(boundProjectId)) {
            if (!boundProjectId.equals(run.projectId())) {
                continue;
            }
            allowed.add(run);
            if (matchesToken(token, run)) {
                matches.add(run);
            }
        }
        if (matches.isEmpty()) {
            // 不区分「不存在」与「在其他项目」。
            return NOT_FOUND;
        }
        if (matches.size() > 1) {
            return ambiguous(matches);
        }
        ExternalHubModels.RunSummary only = matches.getFirst();
        // 项目标识固定用绑定值，不采用工单记录里带回的字段。
        ExternalHubModels.RunDetail detail = external.detail(boundProjectId, only.runId(), null);
        return card(only, detail, allowed);
    }

    /** 只做精确匹配：SH 编号按标题前缀的完整编号比对，原始短号按 runId 或其前 12 位精确比对。 */
    private static boolean matchesToken(String token, ExternalHubModels.RunSummary run) {
        String runId = run.runId() == null ? "" : run.runId();
        Matcher sh = SH_INPUT.matcher(token);
        if (sh.matches()) {
            Matcher title = SH_TITLE.matcher(run.title() == null ? "" : run.title());
            // 编号按数值比对：业务里 1..9 写作 SH-01、10 起写作 SH-10，前导零差异既不漏配也不误配。
            return title.find() && canonicalNumber(title.group(1)).equals(canonicalNumber(sh.group(1)));
        }
        return runId.equals(token) || shortId(runId).equals(token);
    }

    /** 去掉前导零后的规范写法；数值相同即视为同一编号，SH-1 与 SH-10 数值不同不会互相命中。 */
    private static String canonicalNumber(String digits) {
        int start = 0;
        while (start < digits.length() - 1 && digits.charAt(start) == '0') {
            start++;
        }
        return digits.substring(start);
    }

    private String ambiguous(List<ExternalHubModels.RunSummary> matches) {
        Set<String> ids = new HashSet<>();
        for (ExternalHubModels.RunSummary run : matches) {
            ids.add(shortId(run.runId()));
        }
        if (ids.size() != matches.size()) {
            // 连短号都不可分辨时不列表。
            return INDISTINCT + "\n" + DESKTOP;
        }
        StringBuilder sb = new StringBuilder("该短号匹配到多个工单，请用完整短号重新查询：");
        int shown = Math.min(matches.size(), MAX_CANDIDATES);
        for (int i = 0; i < shown; i++) {
            ExternalHubModels.RunSummary run = matches.get(i);
            sb.append("\n· ")
                    .append(shortId(run.runId()))
                    .append("（")
                    .append(kind(run))
                    .append("）· ")
                    .append(safeTitle(run.title(), MAX_TITLE_POINTS, run.runId()));
        }
        if (matches.size() > shown) {
            sb.append("\n请使用更精确的短号。");
        }
        // 歧义时不选第一张，也不生成任何链接。
        sb.append("\n").append(DESKTOP);
        return limit(sb.toString());
    }

    private String card(
            ExternalHubModels.RunSummary only,
            ExternalHubModels.RunDetail detail,
            List<ExternalHubModels.RunSummary> allowed) {
        ExternalHubModels.RunSummary run =
                detail != null && detail.run() != null ? detail.run() : only;
        String runId = run.runId() == null ? "" : run.runId();
        boolean child = isChild(run);
        String link = FeishuTicketProgressLink.anchor(config.workbenchUrl(), runId);
        // 链接必须整条完整或整行省略：超长时先缩短主题，仍放不下就不给链接，绝不截成半条锚点。
        for (int points : new int[] {MAX_TITLE_POINTS, MAX_TITLE_POINTS / 2, 0}) {
            String text = body(run, runId, child, detail, allowed, points);
            if (link.isEmpty()) {
                return limit(text);
            }
            if (text.length() + 1 + link.length() <= MAX_REPLY) {
                return text + "\n" + link;
            }
        }
        return limit(body(run, runId, child, detail, allowed, 0));
    }

    private static String body(
            ExternalHubModels.RunSummary run,
            String runId,
            boolean child,
            ExternalHubModels.RunDetail detail,
            List<ExternalHubModels.RunSummary> allowed,
            int titlePoints) {
        StringBuilder sb = new StringBuilder("工单 ")
                .append(shortId(runId))
                .append("（")
                .append(child ? "修订单" : "主单")
                .append("）");
        sb.append("\n阶段：").append(stageLabel(run.currentStage()));
        sb.append("\n当前补丁：").append(currentPatch(runId, child, allowed));
        String usage = usageLine(detail);
        if (usage != null) {
            sb.append("\n").append(usage);
        }
        sb.append("\n安全阻断：").append(blockerLine(detail));
        sb.append("\n主题：").append(safeTitle(run.title(), titlePoints, runId));
        sb.append("\n").append(DESKTOP);
        return sb.toString();
    }

    /**
     * 修订单本身取自身短号；主单取获准项目内的当前修订单，无法唯一判定时不取第一张。
     *
     * <p>前提：外部工单模型为单层树（修订单不再派生子修订单），因此修订单的「当前补丁」即其自身；
     * 若出现多层派生，需按同一规则继续向下解析。
     */
    private static String currentPatch(
            String runId, boolean child, List<ExternalHubModels.RunSummary> allowed) {
        if (child) {
            return shortId(runId);
        }
        List<String> children = new ArrayList<>();
        for (ExternalHubModels.RunSummary run : allowed) {
            String parent = run.parentRunId();
            if (parent != null && parent.equals(runId) && !runId.equals(run.runId())) {
                children.add(shortId(run.runId()));
            }
        }
        if (children.isEmpty()) {
            return "无";
        }
        return children.size() == 1 ? children.getFirst() : "多项，请在工作台核对";
    }

    /** 未知用量整行省略，绝不写 0。 */
    private static String usageLine(ExternalHubModels.RunDetail detail) {
        if (detail == null || detail.usage() == null) {
            return null;
        }
        ExternalHubModels.TokenView total = detail.usage().total();
        if (total == null || !total.known() || total.total() < 0) {
            return null;
        }
        String summary = "已知用量：合计 " + total.total() + " Token";
        // 混合口径或明细缺失时，账本只确认总量。
        if (total.input() == null || total.output() == null) {
            return summary;
        }
        if (total.input() < 0 || total.output() < 0) {
            return null;
        }
        return summary + "（输入 " + total.input() + " / 输出 " + total.output() + "）";
    }

    /** 只输出封闭枚举类别，不输出原因原文、阻断文本或操作者。 */
    private static String blockerLine(ExternalHubModels.RunDetail detail) {
        if (detail == null || detail.gate() == null || !detail.gate().blocked()) {
            return "无";
        }
        String autonomyCode =
                detail.autonomy() != null && detail.autonomy().present() ? detail.autonomy().reasonCode() : "";
        String recoveryCode = detail.recovery() != null ? detail.recovery().recoveryCategory() : "";
        return blockerCategory(autonomyCode, recoveryCode);
    }

    private static String blockerCategory(String... codes) {
        for (String code : codes) {
            if (code == null || code.isBlank()) {
                continue;
            }
            String c = code.toUpperCase(Locale.ROOT);
            if (c.contains("CREDENTIAL")
                    || c.contains("SECRET")
                    || c.contains("TOKEN")
                    || c.contains("PASSWORD")
                    || c.contains("API_KEY")
                    || c.contains("AUTH")) {
                return "凭据";
            }
            if (c.contains("NETWORK") || c.contains("OFFLINE") || c.contains("DNS") || c.contains("PROXY")) {
                return "联网";
            }
            if (c.contains("DEPLOY")
                    || c.contains("PUBLISH")
                    || c.contains("PUSH")
                    || c.contains("MERGE")
                    || c.contains("RELEASE")) {
                return "部署";
            }
            if (c.contains("PERMISSION")
                    || c.contains("DENIED")
                    || c.contains("FORBIDDEN")
                    || c.contains("POLICY")) {
                return "权限";
            }
        }
        return "未分类";
    }

    private static String stageLabel(String stage) {
        String s = stage == null ? "" : stage.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "design" -> "设计";
            case "develop" -> "开发";
            case "review" -> "复核";
            default -> "未知";
        };
    }

    private static boolean isChild(ExternalHubModels.RunSummary run) {
        String parent = run.parentRunId();
        return parent != null && !parent.isBlank() && !parent.equals(run.runId());
    }

    private static String kind(ExternalHubModels.RunSummary run) {
        return isChild(run) ? "修订单" : "主单";
    }

    /**
     * 只取标题字段并净化；命中任一拒绝规则即整体隐去，不做黑名单式局部替换。
     *
     * <p>标题里出现本单自己的 runId 不属于泄露：它是本单标识（短号本就对外给出），不是凭据，
     * 因此在判定前把这一段去掉，其余长十六进制、Base64、凭据上下文等仍然照旧整体隐去，
     * 不靠放大脱敏阈值来换取显示。
     */
    private static String safeTitle(String raw, int maxPoints, String ownRunId) {
        if (raw == null || maxPoints <= 0) {
            return TITLE_HIDDEN;
        }
        String text = raw.replaceAll("\\s+", " ").strip();
        if (text.isEmpty()
                || TITLE_REJECT.matcher(withoutOwnRunId(text, ownRunId)).find()
                || !SecretRedactor.redact(text).equals(text)) {
            return TITLE_HIDDEN;
        }
        if (text.codePointCount(0, text.length()) > maxPoints) {
            text = text.substring(0, text.offsetByCodePoints(0, maxPoints)) + "…";
        }
        return text;
    }

    private static String withoutOwnRunId(String text, String ownRunId) {
        if (ownRunId == null || ownRunId.length() < 16) {
            return text;
        }
        // 用空格替换而非删空串，避免 runId 两侧相邻字符黏连后意外凑满拒绝规则的长度阈值。
        return Pattern.compile(Pattern.quote(ownRunId), Pattern.CASE_INSENSITIVE)
                .matcher(text)
                .replaceAll(" ");
    }

    private static String shortId(String runId) {
        if (runId == null) {
            return "";
        }
        return runId.length() <= SHORT_ID_LENGTH ? runId : runId.substring(0, SHORT_ID_LENGTH);
    }

    private static String limit(String text) {
        if (text.length() <= MAX_REPLY) {
            return text;
        }
        int end = MAX_REPLY - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "…";
    }
}
