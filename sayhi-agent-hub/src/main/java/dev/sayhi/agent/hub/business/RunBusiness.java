package dev.sayhi.agent.hub.business;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.hub.business.DocumentReader.Document;
import dev.sayhi.agent.hub.manager.RunManager;
import dev.sayhi.agent.hub.job.Routine.Trigger;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RunBusiness {
    private final ProjectProperties settings;
    private final RunManager manager;
    private final ObjectMapper json;
    private final HubAuthority authority;

    public RunBusiness(ProjectProperties settings, RunManager manager, ObjectMapper json, HubAuthority authority) {
        this.settings = settings;
        this.manager = manager;
        this.json = json;
        this.authority = authority;
    }

    public RunAccepted submit(SubmitRunRequest request, List<Document> files) {
        return submitAs(request, files, authority.user());
    }

    public RunAccepted submitAs(SubmitRunRequest request, List<Document> files, Subject subject) {
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求");
        return save(request, files, subject, authority.policy(subject, request.type(), request.role()), null);
    }

    public RunAccepted trigger(SubmitRunRequest request, Subject subject, Trigger trigger) {
        return save(request, List.of(), subject, authority.policy(subject, request.type(), request.role()), trigger);
    }

    // 提交和关闭在同一把锁内完成短事务，避免并发关闭后仍插入任务。
    private synchronized RunAccepted save(SubmitRunRequest request, List<Document> files, Subject subject,
                                          ExecutionPolicy policy, Trigger trigger) {
        if (request == null || policy == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求或执行策略");
        }
        if (request.requestId() == null || !request.requestId().matches("[A-Za-z0-9_.:-]{1,100}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供有效的 requestId");
        }
        if (!files.isEmpty() && (request.message() == null || request.message().isBlank())) {
            String prompt = "请阅读附件 " + files.getFirst().name() + (files.size() > 1 ? " 等文档" : "")
                    + "，梳理需求、风险和待确认的问题。";
            request = new SubmitRunRequest(request.requestId(), request.threadId(), request.type(), request.role(),
                    prompt, request.runTokenLimit());
        }
        if (request.type() == null || request.message() == null || request.message().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务类型和消息不能为空");
        }
        validateMessage(request.message());
        if (request.type() == RunType.ASK && (request.role() == null || !settings.roles().containsKey(request.role()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择可用的提问角色");
        }
        if (request.type() != RunType.ASK && request.role() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "多人评审不需要指定单个角色");
        }
        if (request.runTokenLimit() != null && request.runTokenLimit() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本轮 Token 软上限须为正整数，可留空");
        }
        try {
            ObjectNode body = json.valueToTree(request);
            // 未选择上限时保持已受理请求的幂等摘要不变。
            if (request.runTokenLimit() == null) body.remove("runTokenLimit");
            StringBuilder payload = new StringBuilder(json.writeValueAsString(body));
            if (!"local".equals(policy.actor())) payload.append('\n').append(policy.actor());
            for (Document file : files) {
                payload.append('\n').append(file.name()).append(':').append(file.sha256());
            }
            return manager.submit(request, ContentHash.sha256(payload.toString()), files, subject, policy, trigger);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public synchronized void closeThread(String id) {
        manager.closeThread(id);
    }

    public RunAccepted submitDevelopment(SubmitRunRequest request, Subject subject, ExecutionPolicy policy) {
        return save(request, List.of(), subject, policy, null);
    }

    public static void validateMessage(String message) {
        if (message.length() > 12000 || !SecretRedactor.redact(message).equals(message)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息过长或含疑似凭据，请先精简和脱敏");
        }
    }
}
