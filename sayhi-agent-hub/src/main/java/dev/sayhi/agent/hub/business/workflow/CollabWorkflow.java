package dev.sayhi.agent.hub.business.workflow;

import dev.sayhi.agent.api.AttachmentInfo;
import dev.sayhi.agent.api.CollabInfo;
import dev.sayhi.agent.api.CollabState.QuestionStatus;
import dev.sayhi.agent.api.CollabState.Task;
import dev.sayhi.agent.api.CollabState.TaskStatus;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.hub.business.ProjectMemory;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.manager.CollabEngine;
import dev.sayhi.agent.hub.manager.RunManager;
import dev.sayhi.agent.worker.RunWorker;
import dev.sayhi.agent.worker.RunWorker.CollabCall;
import dev.sayhi.agent.worker.RunWorker.CollabResult;
import dev.sayhi.agent.worker.RunWorker.CollabStep;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * 产品负责拆解和汇总。不同角色可以并行处理独立任务，依赖和用户补答都由 Hub 控制。
 */
@Component
public class CollabWorkflow {
    private final RunRepository repository;
    private final RunWorker worker;
    private final ProjectMemory memory;
    private final RunManager manager;
    private final RunPolicies policies;
    private final int parallelism;

    public CollabWorkflow(RunRepository repository, RunWorker worker, ProjectMemory memory, RunManager manager,
                          RunPolicies policies,
                          @Value("${sayhi.hub.collab-parallelism:${SAYHI_COLLAB_PARALLELISM:1}}") int parallelism) {
        this.repository = repository;
        this.worker = worker;
        this.memory = memory;
        this.manager = manager;
        this.policies = policies;
        if (parallelism < 1 || parallelism > 3) throw new IllegalArgumentException("协作并发数须在 1 到 3 之间");
        this.parallelism = parallelism;
    }

    /** 只有调度者处理回执。撤权时停止分配，保留所有已领取步骤的结算结果。 */
    public void execute(RunDetail run, Map<String, String> models) throws IOException, InterruptedException {
        String id = run.runId();
        var files = repository.conversationFiles(id);
        int active = 0;
        String failure = null;
        String interruption = null;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ExecutorCompletionService<CollabResult>(pool);
            while (run.status() == RunStatus.RUNNING) {
                var state = run.collaboration();
                boolean waiting = state.questions().stream().anyMatch(q -> q.status() == QuestionStatus.OPEN);
                if (failure == null && interruption == null && run.stopAt() == null && !waiting && active < parallelism) {
                    var steps = nextSteps(run, models, files, parallelism - active);
                    if (steps.isEmpty() && active == 0) {
                        boolean partial = state.tasks().stream().anyMatch(t -> t.status() == TaskStatus.FAILED);
                        failure = state.piCalls() >= state.callLimit() - 1 ? "BUDGET_EXHAUSTED"
                                : partial ? "PARTIAL_FAILURE" : "NO_PROGRESS";
                    }
                    if (!steps.isEmpty()) {
                        try {
                            for (var call : claimSteps(run, steps, active)) {
                                results.submit(() -> worker.executeCollabStep(id, call));
                                active++;
                            }
                        } catch (ResponseStatusException e) {
                            interruption = RunPolicies.interruption(e);
                        }
                    }
                }
                if (active == 0) {
                    if (interruption != null) manager.finish(id, RunStatus.INTERRUPTED, interruption);
                    else if (failure != null) manager.finish(id, RunStatus.FAILED, failure);
                    return;
                }
                var result = results.take().get();
                active--;
                if (failure == null) failure = result.failure();
                manager.finishCollabStep(run, result, failure != null || interruption != null);
                run = repository.getRun(id);
            }
        } catch (ExecutionException e) {
            throw new IOException("无法收取协作步骤结果", e.getCause());
        }
    }

    private List<CollabCall> claimSteps(RunDetail run, List<CollabStep> steps, int active) {
        var policy = policies.refresh(run);
        boolean limited = run.runTokenLimit() > 0 || policy.tokenLimit() > 0;
        // 管理员可能刚收紧额度。先等在途步骤结算，下次领取时复核最新账面。
        if (limited && active > 0) return List.of();
        var batch = limited ? List.of(steps.getFirst()) : steps;
        return manager.startCollabBatch(run, batch, policy);
    }

    private List<CollabStep> nextSteps(RunDetail run, Map<String, String> models, List<AttachmentInfo> files, int slots) {
        var state = run.collaboration();
        boolean planning = state.tasks().isEmpty() && state.piCalls() == 0;
        boolean summary = !state.tasks().isEmpty() && state.tasks().stream().allMatch(t -> t.status() == TaskStatus.SUCCEEDED);
        int next = state.piCalls() + 1;
        if (next > state.callLimit()) return List.of();
        if (planning || summary) {
            String prompt = planning ? planningPrompt(run) : summaryPrompt(run, state);
            return List.of(prepare(run, next, "pm", models, files, prompt, null));
        }
        // 预留最后一次调用给产品汇总。相同角色串行使用本话题的 Pi 会话。
        int limit = Math.min(slots, state.callLimit() - next);
        var steps = new ArrayList<CollabStep>();
        for (var task : CollabEngine.ready(state.tasks(), limit)) {
            steps.add(prepare(run, next++, task.owner(), models, files, taskPrompt(run, state, task), task.taskId()));
        }
        return steps;
    }

    private CollabStep prepare(RunDetail run, int number, String role, Map<String, String> models,
                               List<AttachmentInfo> files, String prompt, String taskId) {
        String history = repository.handoff(run, role);
        if (!history.isBlank()) prompt = "本话题上轮资料，仅作参考。\n" + history + "\n" + prompt;
        return worker.prepareCollabStep(run, number, role, models.get(role), prompt, files, taskId);
    }

    private String planningPrompt(RunDetail run) {
        return memory.context("pm") + """
                这是协作轮，你是 pm，成员有 pm（产品经理）、backend（后端工程师）、qa（QA 工程师）。
                请把需求拆成可验收的任务，至少各安排一项给 backend 和 qa。调用一次 propose_tasks 提交，每项写明负责人、目标和依赖。
                优先 2 至 4 个任务，暂时无需重复安排产品汇总。没有前置任务时 dependsOn 传空数组。
                依赖只写本批临时编号或已存在的正式编号，不能成环，也不能把任务交给自己的角色重复执行。
                最多 %d 项任务。之后只用正文说明拆解理由，不等待执行结果，不代写别人的结论。

                本轮用户需求
                %s
                """.formatted(CollabEngine.TASK_LIMIT, run.message());
    }

    private String taskPrompt(RunDetail run, CollabInfo state, Task task) {
        var prompt = new StringBuilder(memory.context(task.owner()));
        prompt.append("这是协作轮，你是 ").append(task.owner())
                .append("，成员有 pm、backend、qa。只代表自己发言，只做只读查阅。\n本轮用户需求\n")
                .append(run.message()).append("\n\n你的任务 ").append(task.taskId()).append("：")
                .append(task.goal()).append('\n');
        for (String dependency : task.dependsOn()) {
            state.tasks().stream().filter(item -> item.taskId().equals(dependency)).findFirst().ifPresent(item ->
                    prompt.append("前置任务 ").append(item.taskId()).append(' ').append(item.owner()).append("：")
                            .append(item.goal()).append('\n').append(output(run, item)).append('\n'));
        }
        for (var question : state.questions()) {
            if (question.status() == QuestionStatus.ANSWERED && task.taskId().equals(question.taskId())) {
                prompt.append("用户补答（问题 ").append(question.questionId()).append("：").append(question.question())
                        .append("）\n").append(question.answer()).append('\n');
            }
        }
        prompt.append("""

                本次必须调用且仅调用一个协作工具。一般使用 complete_task 提交结论，只有缺少必要信息时才等待其他人。
                complete_task 完成任务并写明结论与依据；delegate 把独立子任务交给别的角色（不隐含依赖）；
                request_help 需要别人先给出结果（当前任务会等待它）；ask_user 缺少只有用户能决定的信息。
                普通正文不是指令，也不会改变任务图。不写文件、不执行命令、不联系外部系统。
                工具调用之后只输出你的结论正文，不等待、不模拟别人的回答。
                """);
        return prompt.toString();
    }

    private String summaryPrompt(RunDetail run, CollabInfo state) {
        var prompt = new StringBuilder("""
                协作轮的全部任务已完成，你是 pm，请汇总最终结论。不要再调用任何协作工具。
                按下列小标题输出中文结论，并引用任务编号与步骤编号作为证据。
                **结论** 一句话说明可交付的判断。
                **任务与证据** 逐项列出任务编号、负责人、结论和对应步骤。
                **风险与待确认** 列出仍缺证据的事项，没有则写无。
                不声称已执行检查，不把沉默视为同意。

                本轮用户需求
                """).append(run.message()).append("\n\n任务与产出\n");
        for (var q : state.questions()) {
            if (q.status() == QuestionStatus.ANSWERED) {
                prompt.append("已确认 ").append(q.question()).append("　").append(q.answer()).append('\n');
            }
        }
        for (var task : state.tasks()) {
            prompt.append(task.taskId()).append(' ').append(task.owner()).append("：").append(task.goal())
                    .append('\n').append(output(run, task)).append('\n');
        }
        return prompt.toString();
    }

    private String output(RunDetail run, Task task) {
        if (task.outputStep() == null) return "（尚无产出）";
        String conclusion = run.collaboration().events().stream()
                .filter(e -> "COMPLETE".equals(e.type()) && task.taskId().equals(e.taskId()))
                .map(e -> e.payload()).findFirst().orElse("");
        String speech = run.steps().stream().filter(step -> step.stepNo() == task.outputStep()).findFirst()
                .map(CollabWorkflow::excerpt).orElse("（尚无产出）");
        return speech.contains(conclusion) ? speech : speech + "\n任务结论　" + conclusion;
    }

    private static String excerpt(StepResult step) {
        String answer = step.answer() == null ? "" : step.answer().strip();
        return "#" + step.stepNo() + " " + step.role() + "：" + (answer.length() <= 1200 ? answer : answer.substring(0, 1200) + "…");
    }
}
