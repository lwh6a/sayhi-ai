import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.starter.ProjectAgentAutoConfiguration;
import dev.sayhi.agent.starter.ProjectAgentClient;
import java.time.Instant;
import java.util.Objects;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/** 通过 Starter 查看项目任务、用量或指定轮次。仅在 runId 后追加 ask 才会提交追问。 */
public class ReviewClient {
    public static void main(String[] args) {
        if (args.length == 0) {
            throw new IllegalArgumentException("请传入 tasks、usage [起始时刻 结束时刻] 或 runId [ask]");
        }
        System.setProperty("sayhi.agent.enabled", "true");
        try (var context = new AnnotationConfigApplicationContext(ProjectAgentAutoConfiguration.class)) {
            var client = context.getBean(ProjectAgentClient.class);
            if ("tasks".equals(args[0])) {
                showTasks(client);
                return;
            }
            if ("usage".equals(args[0])) {
                showUsage(client, args);
                return;
            }
            var run = client.getRun(args[0]);
            var thread = client.getThread(run.threadId());
            System.out.printf("%s / %s / %s / %d 个会话 / %d 次任务%n",
                    run.runId(), run.status(), run.threadId(), thread.sessions().size(), thread.runs().size());
            for (var step : run.steps()) {
                System.out.printf("#%d %s / %s / 本步 %d Token（%s），会话累计 %d → %d%n",
                        step.stepNo(), step.role(), step.sessionId(), step.usage().getTotal(),
                        step.getUsageLabel(), step.previousTokens(), step.sessionTokens());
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

    private static void showTasks(ProjectAgentClient client) {
        var page = client.runs(false, null, null, 20);
        if (page.items().isEmpty()) System.out.println("当前项目暂无待补答、待审批、排队、运行、中断或失败的任务");
        for (var item : page.items()) {
            System.out.printf("%s  %s  %s  #%s/%s%n", item.createdAt(), item.type(), item.status(),
                    item.threadId(), item.runId());
        }
        if (page.nextCursor() != null) System.out.println("仅显示最新 20 项，下一页游标 " + page.nextCursor());
    }

    private static void showUsage(ProjectAgentClient client, String[] args) {
        if (args.length != 1 && args.length != 3) {
            throw new IllegalArgumentException("用法 usage [起始时刻 结束时刻]，时刻须包含时区");
        }
        Instant to = args.length == 3 ? Instant.parse(args[2]) : Instant.now();
        Instant from = args.length == 3 ? Instant.parse(args[1]) : to.minusSeconds(86400);
        var report = client.usage(false, from, to);
        System.out.printf("[%s, %s)  共 %d 步，未发送 %d 步%n", from, to, report.steps(), report.notSentSteps());
        if (report.steps() == 0) return;
        if (report.finalSteps() > 0) {
            System.out.printf("最终确认 %d 步，%d Token%n", report.finalSteps(), report.confirmed().getTotal());
        }
        if (report.unconfirmedSteps() > 0) {
            System.out.printf("未确认 %d 步，记录值 %d Token%n", report.unconfirmedSteps(), report.unconfirmed().getTotal());
        }
        for (var group : report.groups()) {
            System.out.printf("%s  %s / %s  %s  %d 步  %d Token%n", Objects.toString(group.role(), "未知"),
                    Objects.toString(group.provider(), "未知"), Objects.toString(group.model(), "未知"),
                    group.usageState(), group.steps(), group.tokens().getTotal());
        }
    }
}
