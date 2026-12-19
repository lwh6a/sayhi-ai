package dev.sayhi.agent.bot;

import dev.sayhi.agent.api.DiscussionTurn;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.api.SubmitRunRequest;
import java.util.Locale;
import java.util.Map;

/** 飞书里只有一个机器人身份，各次发言保留角色、提问及引用关系。 */
public record BotCommand(Action action, RunType type, String role, String prompt) {
    public enum Action { SUBMIT, NEW, HELP, STATUS, SUMMARIZE }
    private static final Map<String, String> NAMES = Map.of("pm", "产品", "backend", "后端", "qa", "QA");
    public static final String HELP = """
            @我 + 需求 → 产品、后端、QA 群聊评审
            /产品、/后端、/QA + 问题 → 指定一位角色
            /新话题 + 需求 → 另开一轮独立讨论
            /顺序 + 需求 → 三人依次评审
            /状态、/汇总 → 查看进度、提前结束答疑
            /开发帮助 → 查看独立开发任务、版本审批与 PR 跟踪命令
            每次请 @我。直接发言延续群内最近话题，回复原话题可回到对应讨论。支持文本和富文本中的文字。""";

    public static BotCommand parse(String text) {
        String[] parts = text.strip().split("[\\s　:：]+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String message = parts.length == 2 ? parts[1].strip() : "";
        return switch (command) {
            case "/帮助", "/help", "" -> new BotCommand(Action.HELP, null, null, "");
            case "/状态" -> new BotCommand(Action.STATUS, null, null, "");
            case "/汇总", "/提前汇总" -> new BotCommand(Action.SUMMARIZE, null, null, "");
            case "/新话题" -> new BotCommand(Action.NEW, RunType.DISCUSS, null, message);
            case "/顺序" -> new BotCommand(Action.SUBMIT, RunType.REVIEW, null, message);
            case "/讨论", "/评审" -> new BotCommand(Action.SUBMIT, RunType.DISCUSS, null, message);
            case "/产品", "/pm" -> new BotCommand(Action.SUBMIT, RunType.ASK, "pm", message);
            case "/后端", "/backend" -> new BotCommand(Action.SUBMIT, RunType.ASK, "backend", message);
            case "/qa", "/测试" -> new BotCommand(Action.SUBMIT, RunType.ASK, "qa", message);
            default -> command.startsWith("/") ? new BotCommand(Action.HELP, null, null, "")
                    : new BotCommand(Action.SUBMIT, RunType.DISCUSS, null, text);
        };
    }

    public SubmitRunRequest request(String id, String thread) {
        return new SubmitRunRequest(id, action == Action.NEW ? null : thread, type, role, prompt);
    }

    public static String speech(StepResult step) {
        var turn = step.turn();
        String heading = "#" + step.stepNo() + " " + NAMES.getOrDefault(step.role(), step.role());
        if (turn != null && turn.replyTo() != null) heading += " · 回复 #" + turn.replyTo();
        if (turn != null && turn.phase() == DiscussionTurn.Phase.SUMMARY) heading += " · 最终评审结论";
        String text = "【" + heading + "】\n" + step.answer();
        if (turn != null && turn.question() != null) {
            text += "\n\n提问 @" + NAMES.get(turn.question().to()) + "　" + turn.question().text();
        }
        return text + "\n\n本次发言 " + step.usage().getTotal() + " Token · " + step.getUsageLabel();
    }
}
