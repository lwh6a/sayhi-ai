package dev.sayhi.agent.bot;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.function.BiFunction;

/** 渠道层负责验签和话题映射，Bot 只处理已授权的消息，不直接连接外部服务。 */
public final class AgentBot {
    private final Function<SubmitRunRequest, RunAccepted> submit;
    private final Function<String, RunDetail> getRun;
    private final BiFunction<SubmitRunRequest, Subject, RunAccepted> submitAs;

    public AgentBot(Function<SubmitRunRequest, RunAccepted> submit, Function<String, RunDetail> getRun,
                    BiFunction<SubmitRunRequest, Subject, RunAccepted> submitAs) {
        this.submit = submit;
        this.getRun = getRun;
        this.submitAs = submitAs;
    }

    public RunAccepted receive(String requestId, String threadId, String role, String text) {
        boolean review = role == null || role.isBlank();
        return submit.apply(new SubmitRunRequest(requestId, threadId, review ? RunType.REVIEW : RunType.ASK,
                review ? null : role, text));
    }

    public record Reply(RunStatus status, String text) {}

    /** 只返回角色公开答复和任务状态，省略内部提示词、工具记录和附件路径。 */
    public Reply reply(String runId) {
        RunDetail run = getRun.apply(runId);
        if (run.discussion() != null && run.discussion().conclusion() != null) {
            return new Reply(run.status(), run.discussion().conclusion());
        }
        var text = new StringJoiner("\n\n");
        for (var step : run.steps()) {
            if (step.answer() != null) {
                text.add(step.role() + "\n" + step.answer());
            }
            if (step.turn() != null && step.turn().question() != null) {
                var question = step.turn().question();
                text.add(step.role() + " → @" + question.to() + " " + question.text());
            }
        }
        return new Reply(run.status(), text.toString());
    }

    public RunAccepted discuss(String requestId, String threadId, String text) {
        return submit.apply(new SubmitRunRequest(requestId, threadId, RunType.DISCUSS, null, text));
    }

    public RunAccepted receive(String requestId, String threadId, BotCommand command, Subject sender) {
        return submitAs.apply(command.request(requestId, threadId), sender);
    }
}
