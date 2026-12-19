package dev.sayhi.agent.bot;

import java.util.Locale;
import java.util.regex.Pattern;

/** 只解析开发指令。群范围、身份、版本和审批条件由 Hub 重新核对。 */
public record DevelopmentCommand(Action action, String task, String digest, String argument) {

    public enum Action { SUBMIT, PROGRESS, DISCUSSION, CHANGES, APPROVE, REJECT, PR, HELP }

    private static final Pattern TASK_ID = Pattern.compile(
            "[0-9a-f]{8}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final String SEP = "(?U)[\\s:：]+";

    public static final String HELP = """
            开发工作台 · 每次请 @我
            /开发 <需求>  提交多行需求，会使用模型额度
            /开发进度 <编号>  查看各阶段与用量
            /开发讨论 <编号> [角色]  查看本群讨论节选
            /代码变更 <编号>  查看文件、复核意见和审查版本
            /批准代码 <编号> <完整摘要>  批准本版并离线编译
            /驳回代码 <编号> <完整摘要> <原因>  结束本次交付
            /跟踪PR <编号>  查询上次核对的 PR 状态
            /开发帮助  显示本帮助
            可按产品、后端、QA、Kun、设计复核、实施、补丁复核筛选。回复在群内可见。
            编号为 8 位小写十六进制短编号或完整 UUID。请先在工作台核对差异，再复制 64 位完整审查摘要。改动后须重新审批，群内不能发布、建 PR 或合并。""";

    /** 无关消息交还普通评审。开发指令参数有误时只返回帮助。 */
    public static DevelopmentCommand parse(String text) {
        if (text == null) return null;
        String body = text.replace('\u00a0', ' ').strip();
        if (!body.startsWith("/")) return null;
        String[] parts = body.split(SEP, 2);
        String head = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length == 2 ? parts[1].strip() : "";
        return switch (head) {
            case "/开发帮助" -> help();
            case "/开发" -> rest.isEmpty() ? help() : new DevelopmentCommand(Action.SUBMIT, null, null, rest);
            case "/开发进度" -> idOnly(Action.PROGRESS, rest);
            case "/代码变更" -> idOnly(Action.CHANGES, rest);
            case "/跟踪pr" -> idOnly(Action.PR, rest);
            case "/开发讨论" -> discussion(rest);
            case "/批准代码" -> decide(Action.APPROVE, rest);
            case "/驳回代码" -> decide(Action.REJECT, rest);
            default -> null;
        };
    }

    private static DevelopmentCommand help() {
        return new DevelopmentCommand(Action.HELP, null, null, null);
    }

    private static DevelopmentCommand idOnly(Action action, String rest) {
        return TASK_ID.matcher(rest).matches() ? new DevelopmentCommand(action, rest, null, null) : help();
    }

    private static DevelopmentCommand discussion(String rest) {
        String[] parts = rest.split(SEP, 3);
        if (!TASK_ID.matcher(parts[0]).matches() || parts.length > 2) return help();
        if (parts.length == 2 && parts[1].isBlank()) return help();
        return new DevelopmentCommand(Action.DISCUSSION, parts[0], null, parts.length == 2 ? parts[1] : null);
    }

    private static DevelopmentCommand decide(Action action, String rest) {
        String[] parts = rest.split(SEP, 3);
        boolean reject = action == Action.REJECT;
        if (parts.length != (reject ? 3 : 2)) return help();
        if (!TASK_ID.matcher(parts[0]).matches() || !DIGEST.matcher(parts[1]).matches()) return help();
        if (reject && parts[2].isBlank()) return help();
        return new DevelopmentCommand(action, parts[0], parts[1], reject ? parts[2].strip() : null);
    }
}
