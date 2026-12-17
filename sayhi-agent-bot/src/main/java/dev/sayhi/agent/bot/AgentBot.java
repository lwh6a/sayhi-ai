package dev.sayhi.agent.bot;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import java.util.StringJoiner;
import java.util.function.Function;

/** 渠道层负责验签和话题映射，Bot 只处理已授权的消息，不直接连接外部服务。 */
public final class AgentBot {
    private final Function<SubmitRunRequest, RunAccepted> submit;
    private final Function<String, RunDetail> getRun;

    public AgentBot(Function<SubmitRunRequest, RunAccepted> submit, Function<String, RunDetail> getRun) {
        this.submit = submit;
        this.getRun = getRun;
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
        var text = new StringJoiner("\n\n");
        for (var step : run.steps()) {
            if (step.answer() != null) {
                text.add(step.role() + "\n" + step.answer());
            }
        }
        return new Reply(run.status(), text.toString());
    }
}
