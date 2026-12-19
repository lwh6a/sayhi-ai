package dev.sayhi.agent.hub.business.workflow;

import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.hub.business.ProjectMemory;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.worker.RunWorker;
import java.io.IOException;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class AgentWorkflow {
    private final RunRepository repository;
    private final RunWorker worker;
    private final DiscussionWorkflow discussion;
    private final CollabWorkflow collab;
    private final ProjectMemory memory;

    public AgentWorkflow(RunRepository repository, RunWorker worker, DiscussionWorkflow discussion,
                         CollabWorkflow collab, ProjectMemory memory) {
        this.repository = repository;
        this.worker = worker;
        this.discussion = discussion;
        this.collab = collab;
        this.memory = memory;
    }

    public void execute(RunDetail run, Map<String, String> models) throws InterruptedException, IOException {
        switch (run.type()) {
            case ASK -> step(run, models, 1, run.role(), "请以当前角色回答以下问题。\n" + run.message());
            case REVIEW -> review(run, models);
            case DISCUSS -> discussion.execute(run, models);
            case COLLAB -> collab.execute(run, models);
        }
    }

    private void review(RunDetail run, Map<String, String> models) throws InterruptedException, IOException {
        String pm = step(run, models, 1, "pm", """
                请提炼需求范围、验收条件和待确认的问题，限 400 字。
                原始需求
                %s
                """.formatted(run.message()));
        String backend = step(run, models, 2, "backend", """
                对照验收条件查阅源码，列出已有能力、受影响的类、建议方案和风险。标注文件与行号，限 600 字。
                原始需求
                %s
                产品意见
                %s
                """.formatted(run.message(), pm));
        step(run, models, 3, "qa", """
                请独立核验关键代码路径，明确哪些结论有依据、哪些有分歧，再列出遗漏与验收场景。限 500 字。
                原始需求
                %s
                产品意见
                %s
                后端意见
                %s
                """.formatted(run.message(), pm, backend));
    }

    private String step(RunDetail run, Map<String, String> models, int number, String role, String prompt)
            throws InterruptedException, IOException {
        String id = run.runId();
        String handoff = repository.handoff(run, role);
        if (!handoff.isBlank()) {
            prompt = "以下是本话题其他角色的历史对话，仅作参考。\n" + handoff + "\n本轮消息\n" + prompt;
        }
        return worker.executeStep(run, number, role, models.get(role), memory.context(role) + prompt,
                        repository.conversationFiles(id), null)
                .orElseThrow();
    }
}
