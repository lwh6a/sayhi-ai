package dev.sayhi.agent.worker.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.CollabDecision;
import dev.sayhi.agent.api.DiscussionTurn.Question;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.api.UsageState;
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
import java.util.ArrayList;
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

    public record Reply(String answer, long sessionTokens, Question question, CollabDecision decision) {}

    /** 协作轮每次步骤只接受一次结构化决定，工具名与动作必须一致。 */
    private static final Map<String, CollabDecision.Action> COLLAB_TOOLS = Map.of(
            "propose_tasks", CollabDecision.Action.PLAN,
            "delegate", CollabDecision.Action.DELEGATE,
            "request_help", CollabDecision.Action.HELP,
            "complete_task", CollabDecision.Action.COMPLETE,
            "ask_user", CollabDecision.Action.ASK_USER);

    public Reply ask(String runId, int step, String role, String model, Session session, String prompt,
                     List<String> attachments, boolean allowQuestions, boolean collab, Consumer<Progress> onProgress)
            throws InterruptedException, IOException {
        try (var trace = new RunTrace(json, workspace.runDirectory(runId), step, role);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Process process = command.build(session.id(), role, model, attachments, allowQuestions, collab).start();
            try {
                var future = executor.submit(() -> exchange(process, session, prompt, trace, onProgress,
                        allowQuestions ? role : null, collab ? role : null));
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
                           Consumer<Progress> onProgress, String discussionRole, String collabRole) throws IOException {
        try (var reader = process.inputReader(StandardCharsets.UTF_8);
             var writer = process.outputWriter(StandardCharsets.UTF_8)) {
            send(writer, Map.of("id", "scope", "type", "get_commands"));
            TokenUsage before = null;
            Question question = null;
            CollabDecision decision = null;
            TokenUsage current = TokenUsage.ZERO;
            UsageState state = UsageState.NOT_SENT;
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
                                TokenUsage baseline = usageOf(data.get("tokens"));
                                if (baseline == null) {
                                    throw new WorkerException("Pi 会话基线用量无效，无法核对本轮增量");
                                }
                                before = baseline;
                                if (!session.id().equals(data.path("sessionId").asText())
                                        || session.exchanges() != data.path("userMessages").asInt()
                                        || session.previousTokens() != before.getTotal()) {
                                    throw new WorkerException("Pi 历史与本地会话记录不一致，请检查会话目录");
                                }
                                trace.write("prompt", 0, Map.of("sessionId", session.id(),
                                        "previous", before, "text", prompt, "pid", process.pid()));
                                state = UsageState.PENDING;
                                onProgress.accept(new Progress(provider, model, calls, tools, failed, compactions,
                                        current, session.previousTokens() + current.getTotal(), state));
                                send(writer, Map.of("id", "ask", "type", "prompt", "message", prompt));
                            }
                            case "ask" -> {
                                if (!"started".equals(data.path("disposition").asText())) {
                                    throw new WorkerException("Pi 未按普通对话启动");
                                }
                            }
                            case "after" -> {
                                TokenUsage total = usageOf(data.get("tokens"));
                                if (total == null || before == null || !session.id().equals(data.path("sessionId").asText())
                                        || total.input() < before.input() || total.output() < before.output()
                                        || total.cacheRead() < before.cacheRead()
                                        || total.cacheWrite() < before.cacheWrite()) {
                                    throw new WorkerException("Pi 最终用量回执无效，无法确认本轮最终统计");
                                }
                                TokenUsage delta = total.since(before);
                                // 先把最终差值交给 Hub，答复校验失败时也能保留最终统计。
                                onProgress.accept(new Progress(provider, model, calls, tools, failed, compactions,
                                        delta, total.getTotal(), UsageState.FINAL));
                                trace.write("usage", calls, Map.of("usage", delta, "session", total,
                                        "userMessages", data.path("userMessages").asInt()));
                                if (!"stop".equals(reason) || answer.isBlank()) {
                                    throw new WorkerException("Pi 未返回完整答复，结束原因 " + reason);
                                }
                                return new Reply(answer, total.getTotal(), question, decision);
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
                        TokenUsage usage = usageOf(message.get("usage"));
                        if (usage != null) {
                            current = current.plus(usage);
                            state = UsageState.PROVISIONAL;
                        }
                        Object evidence = usage == null ? json.nullNode() : usage;
                        trace.write("model", calls, Map.of("model", model, "provider", provider, "stopReason", reason,
                                "usage", evidence, "text", answer, "durationMs", message.path("durationMs").asLong()));
                    }
                    case "tool_execution_start" -> {
                        String args = SecretRedactor.redact(json.writeValueAsString(event.path("args")));
                        trace.write("tool_start", calls, Map.of("id", event.path("toolCallId").asText(),
                                "name", event.path("toolName").asText(), "arguments", args));
                        continue;
                    }
                    case "tool_execution_end" -> {
                        boolean error = event.path("isError").asBoolean();
                        if (!error && "ask_peer".equals(event.path("toolName").asText())) {
                            JsonNode details = event.path("result").path("details");
                            String to = details.path("to").asText("");
                            String text = details.path("text").asText("").strip();
                            if (discussionRole == null || question != null || to.equals(discussionRole)
                                    || !List.of("pm", "backend", "qa").contains(to)
                                    || text.isBlank() || text.codePointCount(0, text.length()) > 400) {
                                throw new WorkerException("群聊提问的发言人、接收人或内容无效");
                            }
                            question = new Question(to, SecretRedactor.redact(text));
                        }
                        if (!error && collabRole != null && COLLAB_TOOLS.containsKey(event.path("toolName").asText())) {
                            if (decision != null) {
                                throw new WorkerException("每次协作步骤只接受一次结构化决定");
                            }
                            decision = collabDecision(COLLAB_TOOLS.get(event.path("toolName").asText()),
                                    event.path("result").path("details"));
                        }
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
                        session.previousTokens() + current.getTotal(), state));
            }
            throw new WorkerException("Pi 在任务完成前退出，请检查本机运行环境");
        }
    }

    /** 只做结构校验：角色、引用、防环和限额由 Hub 决定，模型给的编号一律不采信为正式编号。 */
    private CollabDecision collabDecision(CollabDecision.Action action, JsonNode details) {
        if (!action.name().equals(details.path("action").asText())) {
            throw new WorkerException("协作提议的动作与工具不一致");
        }
        if (action == CollabDecision.Action.COMPLETE || action == CollabDecision.Action.ASK_USER) {
            String text = SecretRedactor.redact(details.path("text").asText("").strip());
            if (text.isBlank() || text.length() > 1200) {
                throw new WorkerException("协作提议的内容为空或过长");
            }
            return new CollabDecision(action, text, List.of());
        }
        var proposals = new ArrayList<CollabDecision.Proposal>();
        for (JsonNode item : details.path("tasks")) {
            String id = item.path("id").asText("").strip();
            String owner = item.path("owner").asText("").strip();
            String goal = SecretRedactor.redact(item.path("goal").asText("").strip());
            if (id.isBlank() || id.length() > 16 || owner.isBlank() || goal.isBlank() || goal.length() > 600) {
                throw new WorkerException("协作提议的任务编号、负责人或目标无效");
            }
            var dependsOn = new ArrayList<String>();
            for (JsonNode dependency : item.path("dependsOn")) {
                String value = dependency.asText("").strip();
                if (!value.isBlank()) dependsOn.add(value);
            }
            proposals.add(new CollabDecision.Proposal(id, owner, goal, List.copyOf(dependsOn)));
        }
        if (proposals.isEmpty() || proposals.size() > 12) {
            throw new WorkerException("协作提议的任务数量无效");
        }
        return new CollabDecision(action, null, List.copyOf(proposals));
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

    /** 四项必须齐全且各为非负整数；缺失、布尔、小数、货币格式或负值一律无效，返回 null 由调用方决定处置。 */
    private static TokenUsage usageOf(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return null;
        }
        Long input = amount(usage.get("input")), output = amount(usage.get("output")),
                cacheRead = amount(usage.get("cacheRead")), cacheWrite = amount(usage.get("cacheWrite"));
        if (input == null || output == null || cacheRead == null || cacheWrite == null) {
            return null;
        }
        return new TokenUsage(input, output, cacheRead, cacheWrite);
    }

    /** 只接受非负整数节点或纯数字字符串，不做静默截断，也不把缺失读成零。 */
    private static Long amount(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long value = node.longValue();
            return value < 0 ? null : value;
        }
        String text = node.isTextual() ? node.asText() : "";
        if (!text.matches("\\d+")) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
