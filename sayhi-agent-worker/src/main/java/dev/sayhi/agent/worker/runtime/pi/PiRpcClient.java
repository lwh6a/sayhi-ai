package dev.sayhi.agent.worker.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.tools.pi.ReadOnlyTools;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.StepRecorder.Progress;
import dev.sayhi.agent.worker.StepRecorder.Session;
import dev.sayhi.agent.worker.WorkerException;
import dev.sayhi.agent.worker.report.RunTrace;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

@Component
public class PiRpcClient {
    private final PiCommand command;
    private final ProjectProperties settings;
    private final ObjectMapper json;
    private final WorkspaceProvider workspace;

    public PiRpcClient(PiCommand command, ProjectProperties settings, ObjectMapper json, WorkspaceProvider workspace) {
        this.command = command;
        this.settings = settings;
        this.json = json;
        this.workspace = workspace;
    }

    public record Reply(String answer, long sessionTokens) {}

    public Reply ask(String runId, int step, String role, String model, Session session, String prompt,
                     List<String> attachments, Consumer<Progress> onProgress) throws InterruptedException, IOException {
        try (var trace = new RunTrace(json, workspace.runDirectory(runId), step, role);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Process process = command.build(session.id(), role, model, attachments).start();
            try {
                var future = executor.submit(() -> exchange(process, session, prompt, trace, onProgress));
                Reply reply = future.get(settings.stepTimeout().toMillis(), TimeUnit.MILLISECONDS);
                process.waitFor(3, TimeUnit.SECONDS);
                return reply;
            } catch (TimeoutException e) {
                throw new WorkerException("Pi 执行超时，已停止本次角色任务");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof WorkerException failure) {
                    throw failure;
                }
                throw new IOException("Pi 事件处理失败", e.getCause());
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        }
    }

    private Reply exchange(Process process, Session session, String prompt, RunTrace trace,
                           Consumer<Progress> onProgress) throws IOException {
        try (var reader = process.inputReader(StandardCharsets.UTF_8);
             var writer = process.outputWriter(StandardCharsets.UTF_8)) {
            send(writer, Map.of("id", "scope", "type", "get_commands"));
            TokenUsage before = null;
            TokenUsage current = TokenUsage.ZERO;
            String provider = "", model = "", answer = "", reason = "";
            int calls = 0, tools = 0, failed = 0, compactions = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode event = json.readTree(line);
                switch (event.path("type").asText()) {
                    case "response" -> {
                        if (!event.path("success").asBoolean()) {
                            throw new WorkerException("Pi 拒绝 RPC 请求，请检查模型名称、Pi 登录和授权");
                        }
                        JsonNode data = event.path("data");
                        switch (event.path("id").asText()) {
                            case "scope" -> {
                                if (!data.path("commands").findValuesAsText("name").contains(ReadOnlyTools.SCOPE_COMMAND)) {
                                    throw new WorkerException("Pi 未加载只读目录限制，已取消请求");
                                }
                                send(writer, Map.of("id", "before", "type", "get_session_stats"));
                            }
                            case "before" -> {
                                before = tokens(data.required("tokens"));
                                if (!session.id().equals(data.path("sessionId").asText())
                                        || session.exchanges() != data.path("userMessages").asInt()
                                        || session.previousTokens() != before.getTotal()) {
                                    throw new WorkerException("Pi 历史与本地会话记录不一致，请检查会话目录");
                                }
                                trace.write("prompt", 0, Map.of("sessionId", session.id(),
                                        "previous", before, "text", prompt));
                                send(writer, Map.of("id", "ask", "type", "prompt", "message", prompt));
                            }
                            case "ask" -> {
                                if (!"started".equals(data.path("disposition").asText())) {
                                    throw new WorkerException("Pi 未按普通对话启动");
                                }
                            }
                            case "after" -> {
                                TokenUsage total = tokens(data.required("tokens"));
                                TokenUsage delta = total.since(before);
                                trace.write("usage", calls, Map.of("usage", delta, "session", total,
                                        "userMessages", data.path("userMessages").asInt()));
                                onProgress.accept(new Progress(provider, model, calls, tools, failed, compactions,
                                        delta, total.getTotal()));
                                if (!"stop".equals(reason) || answer.isBlank()) {
                                    throw new WorkerException("Pi 未返回完整答复，结束原因 " + reason);
                                }
                                return new Reply(answer, total.getTotal());
                            }
                        }
                        continue;
                    }
                    case "message_end" -> {
                        JsonNode message = event.path("message");
                        if (!"assistant".equals(message.path("role").asText())) {
                            continue;
                        }
                        calls++;
                        provider = message.path("provider").asText();
                        model = message.path("model").asText();
                        reason = message.path("stopReason").asText();
                        answer = visibleText(message);
                        TokenUsage usage = tokens(message.path("usage"));
                        current = current.plus(usage);
                        trace.write("model", calls, Map.of("model", model, "provider", provider, "stopReason", reason,
                                "usage", usage, "text", answer, "durationMs", message.path("durationMs").asLong()));
                    }
                    case "tool_execution_start" -> {
                        String args = SecretRedactor.redact(json.writeValueAsString(event.path("args")));
                        trace.write("tool_start", calls, Map.of("id", event.path("toolCallId").asText(),
                                "name", event.path("toolName").asText(), "arguments", args));
                        continue;
                    }
                    case "tool_execution_end" -> {
                        boolean error = event.path("isError").asBoolean();
                        tools++;
                        if (error) failed++;
                        trace.write("tool_end", calls, Map.of("id", event.path("toolCallId").asText(),
                                "name", event.path("toolName").asText(), "failed", error,
                                "durationMs", event.path("durationMs").asLong(), "text", visibleText(event.path("result"))));
                    }
                    case "compaction_end" -> {
                        compactions++;
                        trace.write("compaction", calls, Map.of("aborted", event.path("aborted").asBoolean()));
                    }
                    case "agent_settled" -> {
                        // agent_end 后 Pi 还可能重试。settled 后再读取会话累计，包含压缩等额外用量。
                        if (event.path("aborted").asBoolean()) {
                            throw new WorkerException("Pi 已中断");
                        }
                        send(writer, Map.of("id", "after", "type", "get_session_stats"));
                        continue;
                    }
                    default -> {
                        continue;
                    }
                }
                onProgress.accept(new Progress(provider, model, calls, tools, failed, compactions, current,
                        session.previousTokens() + current.getTotal()));
            }
            throw new WorkerException("Pi 在任务完成前退出，请检查本机运行环境");
        }
    }

    private void send(BufferedWriter writer, Map<String, String> request) throws IOException {
        writer.write(json.writeValueAsString(request));
        writer.write('\n');
        writer.flush();
    }

    private static String visibleText(JsonNode message) {
        StringJoiner text = new StringJoiner("\n");
        for (JsonNode block : message.path("content")) {
            if ("text".equals(block.path("type").asText())) {
                text.add(block.path("text").asText());
            }
        }
        return SecretRedactor.redact(text.toString());
    }

    private static TokenUsage tokens(JsonNode usage) {
        return new TokenUsage(usage.path("input").asLong(), usage.path("output").asLong(),
                usage.path("cacheRead").asLong(), usage.path("cacheWrite").asLong());
    }
}
