package dev.sayhi.agent.hub.business;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.hub.business.DocumentReader.Document;
import dev.sayhi.agent.hub.manager.RunManager;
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

    public RunBusiness(ProjectProperties settings, RunManager manager, ObjectMapper json) {
        this.settings = settings;
        this.manager = manager;
        this.json = json;
    }

    public RunAccepted submit(SubmitRunRequest request, List<Document> files) {
        return submit(request, files, ExecutionPolicy.LOCAL);
    }

    // 提交和关闭在同一把锁内完成短事务，避免并发关闭后仍插入任务。
    public synchronized RunAccepted submit(SubmitRunRequest request, List<Document> files, ExecutionPolicy policy) {
        if (request == null || policy == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求或执行策略");
        }
        if (request.requestId() == null || !request.requestId().matches("[A-Za-z0-9_.:-]{1,100}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供有效的 requestId");
        }
        if (!files.isEmpty() && (request.message() == null || request.message().isBlank())) {
            String prompt = "请阅读附件 " + files.getFirst().name() + (files.size() > 1 ? " 等文档" : "")
                    + "，梳理需求、风险和待确认的问题。";
            request = new SubmitRunRequest(request.requestId(), request.threadId(), request.type(), request.role(), prompt);
        }
        if (request.type() == null || request.message() == null || request.message().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务类型和消息不能为空");
        }
        if (request.message().length() > 12000 || !SecretRedactor.redact(request.message()).equals(request.message())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息过长或含疑似凭据，请先精简和脱敏");
        }
        if (request.type() == RunType.ASK && (request.role() == null || !settings.roles().containsKey(request.role()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择可用的提问角色");
        }
        if (request.type() == RunType.REVIEW && request.role() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "三方评审不需要指定单个角色");
        }
        try {
            StringBuilder payload = new StringBuilder(json.writeValueAsString(request));
            for (Document file : files) {
                payload.append('\n').append(file.name()).append(':').append(file.sha256());
            }
            return manager.submit(request, ContentHash.sha256(payload.toString()), files, policy);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public synchronized void closeThread(String id) {
        manager.closeThread(id);
    }
}
