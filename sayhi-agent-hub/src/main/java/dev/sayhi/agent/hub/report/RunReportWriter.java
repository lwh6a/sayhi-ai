package dev.sayhi.agent.hub.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
public class RunReportWriter {
    private final ObjectMapper json;
    private final WorkspaceProvider workspace;

    public RunReportWriter(ObjectMapper json, WorkspaceProvider workspace) {
        this.json = json;
        this.workspace = workspace;
    }

    public void save(RunDetail run) throws IOException {
        Path directory = workspace.runDirectory(run.runId());
        Files.createDirectories(directory);
        var pretty = json.writerWithDefaultPrettyPrinter();
        Files.writeString(directory.resolve("run.json"), pretty.writeValueAsString(run));
        Map<String, Object> usage = new LinkedHashMap<>();
        for (StepResult step : run.steps()) {
            usage.put(step.role(), Map.of("usage", step.usage(), "modelCalls", step.modelCalls(),
                    "toolCalls", step.toolCalls(), "previousTokens", step.previousTokens(),
                    "sessionTokens", step.sessionTokens()));
        }
        usage.put("total", run.usage());
        Files.writeString(directory.resolve("usage.json"), pretty.writeValueAsString(usage));
        Files.writeString(directory.resolve("dialogue.md"), markdown(run));
        Files.writeString(directory.resolve("report.html"), html(run));
    }

    /** 整段对话仅保留用户可见的内容，避免重复导出每轮交接给模型的历史。 */
    public String conversation(List<RunDetail> runs) {
        var text = new StringBuilder("# SayHi AI · 话题对话\n\n");
        long tokens = 0;
        int turn = 0;
        for (var run : runs) {
            tokens += run.usage().getTotal();
            text.append("## 第 ").append(++turn).append(" 轮 · ").append(run.createdAt()).append("\n\n")
                    .append("### 我\n\n").append(block(run.message()));
            for (var file : run.attachments()) {
                text.append(block("附件 " + file.name() + " · " + file.characters() + " 字符"));
            }
            for (var step : run.steps()) {
                text.append("### ").append(step.role()).append(" · ").append(step.usage().getTotal()).append(" token\n\n");
                if (step.answer() != null) text.append(block(step.answer()));
            }
            if (run.error() != null) text.append(block(run.error()));
            text.append(run.status()).append(" · 本轮 ").append(run.usage().getTotal()).append(" token\n\n");
        }
        return text.append("共 ").append(turn).append(" 轮，累计 ").append(tokens).append(" token。\n").toString();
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
        if (run.error() != null) {
            text.append("任务未完成，以下只统计已确认用量。\n\n").append(block(run.error()));
        }
        text.append("## 本次用量\n\n")
                .append("| 角色 | 模型轮次 | 工具次数 | 输入 | 输出 | 缓存读 | 缓存写 | 合计 |\n")
                .append("|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (var step : run.steps()) {
            var u = step.usage();
            text.append("| %s | %d | %d | %d | %d | %d | %d | %d |\n".formatted(step.role(), step.modelCalls(),
                    step.toolCalls(), u.input(), u.output(), u.cacheRead(), u.cacheWrite(), u.getTotal()));
        }
        text.append("\n本次任务共 ").append(run.usage().getTotal()).append(" token，已计入缓存读取与写入。\n\n");
        for (var step : run.steps()) {
            text.append("## ").append(step.stepNo()).append(". ").append(step.role()).append(" · ")
                    .append(step.status()).append("\n\n会话 `").append(step.sessionId()).append("`　")
                    .append(step.provider()).append("/").append(step.model()).append("\n\n")
                    .append("累计用量从 ").append(step.previousTokens()).append(" 到 ")
                    .append(step.sessionTokens()).append(" token。\n\n### 实际发送的消息\n\n").append(block(step.prompt()));
            if (step.answer() != null) text.append("### 角色结论\n\n").append(block(step.answer()));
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
}
