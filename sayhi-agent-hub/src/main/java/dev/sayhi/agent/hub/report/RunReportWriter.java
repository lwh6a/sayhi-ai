package dev.sayhi.agent.hub.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
public class RunReportWriter {
    private static final Logger log = LoggerFactory.getLogger(RunReportWriter.class);
    private final ObjectMapper json;
    private final WorkspaceProvider workspace;
    private final ApplicationEventPublisher events;

    public RunReportWriter(ObjectMapper json, WorkspaceProvider workspace, ApplicationEventPublisher events) {
        this.json = json;
        this.workspace = workspace;
        this.events = events;
    }

    public void publish(RunDetail run) {
        try {
            save(run);
        } catch (IOException e) {
            log.error("任务 {} 无法导出文件，仍可从接口查询", run.runId());
        }
    }

    public void save(RunDetail run) throws IOException {
        Path directory = workspace.runDirectory(run.runId());
        Files.createDirectories(directory);
        var pretty = json.writerWithDefaultPrettyPrinter();
        // 本机开发入口会在 Hub 运行时读取这份回执，避免读到尚未写完的 JSON。
        Path receipt = Files.createTempFile(directory, "run-", ".tmp");
        try {
            Files.writeString(receipt, pretty.writeValueAsString(run));
            Files.move(receipt, directory.resolve("run.json"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(receipt);
        }
        Files.writeString(directory.resolve("usage.json"), pretty.writeValueAsString(usage(run)));
        Files.writeString(directory.resolve("dialogue.md"), markdown(run));
        Files.writeString(directory.resolve("report.html"), html(run));
        if (run.collaboration() != null && (run.status() == RunStatus.WAITING_USER || run.finishedAt() != null)) {
            events.publishEvent(new CollabReport(run.runId(), run.threadId(), run.status(), run.steps().size()));
        }
    }

    /** 用量明细不含需求正文、发言或附件内容，文件和查询接口使用同一份结构。 */
    public Map<String, Object> usage(RunDetail run) {
        Map<String, Object> result = new LinkedHashMap<>(roleUsage(run));
        result.put("total", run.usage());
        var steps = run.steps().stream().map(step -> Map.of("stepNo", step.stepNo(), "role", step.role(),
                "status", step.status(), "usageState", step.usageState(), "usage", step.usage())).toList();
        result.put("metering", Map.of("runId", run.runId(), "status", run.status(), "runTokenLimit", run.runTokenLimit(),
                "unconfirmedSteps", run.getUnconfirmedSteps(), "steps", steps));
        return result;
    }

    /** 整段对话仅保留用户可见的内容，避免重复导出每轮交接给模型的历史。 */
    public String conversation(List<RunDetail> runs) {
        var text = new StringBuilder("# SayHi AI · 话题对话\n\n");
        long tokens = 0;
        long unconfirmed = 0;
        int turn = 0;
        for (var run : runs) {
            tokens += run.usage().getTotal();
            unconfirmed += run.getUnconfirmedSteps();
            text.append("## 第 ").append(++turn).append(" 轮 · ").append(run.createdAt()).append("\n\n")
                    .append("### 我\n\n").append(block(run.message()));
            for (var file : run.attachments()) {
                text.append(block("附件 " + file.name() + " · " + file.characters() + " 字符"));
            }
            for (var step : run.steps()) {
                text.append("### ").append(speaker(step)).append(" · ").append(step.usage().getTotal())
                        .append(" token · ").append(step.getUsageLabel()).append("\n\n");
                if (step.answer() != null) text.append(block(step.answer()));
                appendQuestion(text, step);
                appendDecision(text, run, step);
            }
            appendPending(text, run);
            appendTasks(text, run);
            appendOutcome(text, run);
            text.append(run.status()).append(" · ").append(usageLine(run)).append("\n\n");
        }
        return text.append("共 ").append(turn).append(" 轮，已记录 ").append(tokens).append(" token，")
                .append(unconfirmed).append(" 步用量未确认。\n").toString();
    }

    private String usageLine(RunDetail run) {
        long total = run.usage().getTotal();
        long limit = run.runTokenLimit();
        String text = "本轮已记录 " + total + " token，含缓存读写";
        if (run.getUnconfirmedSteps() > 0) text += "，" + run.getUnconfirmedSteps() + " 步用量未确认";
        if (limit > 0) {
            text += "，软上限 " + limit;
            if (total > limit) text += "（单步执行后超出 " + (total - limit) + "）";
            else if (total == limit) text += "（已达到）";
        }
        return text;
    }

    public String markdown(RunDetail run) {
        StringBuilder text = new StringBuilder("# SayHi AI · ").append(run.projectId()).append(" · ")
                .append(run.type()).append(" · ").append(run.status()).append("\n\n")
                .append("话题 `").append(run.threadId()).append("`　任务 `").append(run.runId()).append("`\n\n")
                .append("代码 `").append(run.codeSha()).append("`　角色资料 `").append(run.agentSha()).append("`\n\n")
                .append("## 原始需求\n\n").append(block(run.message()));
        if (!run.attachments().isEmpty()) {
            text.append("## 本轮附件\n\n");
            for (var file : run.attachments()) {
                text.append(block(file.name() + " · " + file.characters() + " 字符"));
            }
        }
        appendOutcome(text, run);
        text.append("## 本次用量\n\n")
                .append("| 角色 | 模型轮次 | 工具次数 | 输入 | 输出 | 缓存读 | 缓存写 | 已记录 | 未确认步数 |\n")
                .append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        roleUsage(run).forEach((role, total) -> {
            var u = total.usage();
            text.append("| %s | %d | %d | %d | %d | %d | %d | %d | %d |\n".formatted(role, total.modelCalls(),
                    total.toolCalls(), u.input(), u.output(), u.cacheRead(), u.cacheWrite(), u.getTotal(),
                    total.unconfirmedSteps()));
        });
        text.append("\n").append(usageLine(run)).append("。\n\n");
        appendPending(text, run);
        appendTasks(text, run);
        for (var step : run.steps()) {
            text.append("## ").append(speaker(step)).append(" · ")
                    .append(step.status()).append("\n\n会话 `").append(step.sessionId()).append("`　")
                    .append(step.provider()).append("/").append(step.model()).append("\n\n")
                    .append("本步 ").append(step.usage().getTotal()).append(" token · ").append(step.getUsageLabel())
                    .append("，会话累计从 ").append(step.previousTokens()).append(" 到 ")
                    .append(step.sessionTokens()).append(" token。\n\n### 本步请求内容\n\n").append(block(step.prompt()));
            if (step.answer() != null) text.append("### 公开发言\n\n").append(block(step.answer()));
            appendQuestion(text, step);
            appendDecision(text, run, step);
            if (step.error() != null) text.append("### 中断原因\n\n").append(block(step.error()));
        }
        return text.toString();
    }

    private String block(String value) {
        return "    " + value.replace("\n", "\n    ") + "\n\n";
    }

    public String html(RunDetail run) throws IOException {
        Path trace = workspace.runDirectory(run.runId()).resolve("trace.jsonl");
        var events = json.createArrayNode();
        if (Files.exists(trace)) {
            try (var reader = Files.newBufferedReader(trace)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.endsWith("}")) events.add(json.readTree(line));
                }
            }
        }
        String template = new ClassPathResource("report.html").getContentAsString(StandardCharsets.UTF_8);
        // 禁止快照或模型正文中的 HTML 结束数据块。页面端所有动态正文均按纯文本插入。
        String data = json.writeValueAsString(Map.of("run", run, "events", events)).replace("<", "\\u003c");
        return template.replace("<!--RUN-->", data);
    }

    private String speaker(StepResult step) {
        String name = "#" + step.stepNo() + " " + step.role();
        if (step.turn() == null) return name;
        return name + switch (step.turn().phase()) {
            case OPENING -> " · 首轮观点";
            case REPLY -> " · 回复 #" + step.turn().replyTo();
            case SUMMARY -> " · 最终评审结论";
        };
    }

    private void appendQuestion(StringBuilder text, StepResult step) {
        if (step.turn() == null || step.turn().question() == null) return;
        var question = step.turn().question();
        text.append(block("提问 @" + question.to() + "　" + question.text()));
    }

    private void appendOutcome(StringBuilder text, RunDetail run) {
        if (run.stopAt() != null) {
            text.append(block(run.stopBy() + " 于 " + run.stopAt() + " 请求停止，已开始的步骤按实际用量记录。"));
        } else if (run.error() != null) {
            text.append(block(run.error()));
        }
    }

    private void appendPending(StringBuilder text, RunDetail run) {
        if (run.discussion() == null || run.discussion().pendingQuestions().isEmpty()) return;
        text.append("**待确认的问题**\n\n");
        for (int number : run.discussion().pendingQuestions()) {
            var step = run.steps().get(number - 1);
            var question = step.turn().question();
            text.append(block("#" + number + " " + step.role() + " → " + question.to() + "　" + question.text()));
        }
    }

    private record RoleUsage(TokenUsage usage, int modelCalls, int toolCalls, long previousTokens, long sessionTokens,
                             int unconfirmedSteps) {}

    private Map<String, RoleUsage> roleUsage(RunDetail run) {
        var totals = new LinkedHashMap<String, RoleUsage>();
        for (var step : run.steps()) {
            var next = new RoleUsage(step.usage(), step.modelCalls(), step.toolCalls(), step.previousTokens(),
                    step.sessionTokens(), step.usageState().confirmed() ? 0 : 1);
            // 同一角色可能发言多次。消耗按步相加，会话累计值只取首尾。
            totals.merge(step.role(), next, (first, last) -> new RoleUsage(first.usage().plus(last.usage()),
                    first.modelCalls() + last.modelCalls(), first.toolCalls() + last.toolCalls(),
                    first.previousTokens(), last.sessionTokens(), first.unconfirmedSteps() + last.unconfirmedSteps()));
        }
        return totals;
    }

    private void appendDecision(StringBuilder text, RunDetail run, StepResult step) {
        if (run.collaboration() == null) return;
        for (var question : run.collaboration().questions()) {
            if (question.stepNo() != step.stepNo()) continue;
            text.append(block("请求确认 · " + question.taskId() + "　" + question.question()));
            if (question.answer() != null) {
                text.append(block(question.responder() + " 补答　" + question.answer()));
            }
        }
    }

    private void appendTasks(StringBuilder text, RunDetail run) {
        var info = run.collaboration();
        if (info == null) return;
        text.append("### 协作任务\n\n");
        for (var task : info.tasks()) {
            String label = task.taskId() + " " + task.owner() + " · " + task.status();
            if (task.parentId() != null) label += " · 来自 " + task.parentId();
            if (!task.dependsOn().isEmpty()) label += " · 依赖 " + String.join("、", task.dependsOn());
            if (task.outputStep() != null) label += " · 产出 #" + task.outputStep();
            text.append(block(label + "\n" + task.goal()));
            info.events().stream().filter(e -> task.taskId().equals(e.taskId()) && "COMPLETE".equals(e.type()))
                    .findFirst().ifPresent(e -> text.append(block("任务结论　" + e.payload())));
        }
        if (info.exitReason() != null) text.append(block("结束原因　" + info.exitReason()));
        text.append("### 任务流转\n\n");
        for (var event : info.events()) {
            String label = event.seq() + ". " + event.actor() + " · " + event.type();
            if (event.stepNo() != null) label += " · #" + event.stepNo();
            if (event.taskId() != null) label += " · " + event.taskId();
            if (event.payload() != null && !"COMPLETE".equals(event.type())) label += "　" + event.payload();
            text.append(block(label));
        }
    }

    /** 通知只携带状态和定位信息，不携带问题、补答、需求或源码。 */
    public record CollabReport(String runId, String threadId, RunStatus status, int steps) {}
}
