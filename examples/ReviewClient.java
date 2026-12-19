import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.starter.ProjectAgentAutoConfiguration;
import dev.sayhi.agent.starter.ProjectAgentClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/** 用 Starter 查询历史任务。传入第二个参数 ask 时，向原话题的后端角色追加一次复核。 */
public class ReviewClient {
    public static void main(String[] args) {
        if (args.length == 0) {
            throw new IllegalArgumentException("请传入 runId，可选第二个参数 ask");
        }
        System.setProperty("sayhi.agent.enabled", "true");
        try (var context = new AnnotationConfigApplicationContext(ProjectAgentAutoConfiguration.class)) {
            var client = context.getBean(ProjectAgentClient.class);
            var run = client.getRun(args[0]);
            var thread = client.getThread(run.threadId());
            System.out.printf("%s / %s / %s / %d 个会话 / %d 次任务%n",
                    run.runId(), run.status(), run.threadId(), thread.sessions().size(), thread.runs().size());
            for (var step : run.steps()) {
                System.out.printf("#%d %s / %s / %d + %d = %d token%n", step.stepNo(), step.role(), step.sessionId(),
                        step.previousTokens(), step.usage().getTotal(), step.sessionTokens());
                if (step.turn() != null) {
                    if (step.turn().replyTo() != null) System.out.println("回复 #" + step.turn().replyTo());
                    if (step.answer() != null) System.out.println(step.answer());
                    var question = step.turn().question();
                    if (question != null) System.out.println("@" + question.to() + " " + question.text());
                }
            }
            if (args.length > 1 && "ask".equals(args[1])) {
                if (run.type() == RunType.ASK || run.status() != RunStatus.SUCCEEDED) {
                    throw new IllegalArgumentException("请选择一次已完成的三方评审");
                }
                var request = new SubmitRunRequest(run.runId() + "-backend-1", run.threadId(), RunType.ASK,
                        "backend", "结合上轮方案与 QA 的核验，仅基于已有证据，不再读文件。请用 200 字以内回答"
                        + "哪些查询逻辑可以复用，哪些需要新增，最需要产品确认的一项是什么？");
                var accepted = client.submit(request);
                System.out.printf("后端追问 %s / %s%n", accepted.runId(), accepted.status());
            }
        }
    }
}
