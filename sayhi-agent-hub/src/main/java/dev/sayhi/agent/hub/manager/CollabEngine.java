package dev.sayhi.agent.hub.manager;

import dev.sayhi.agent.api.CollabDecision;
import dev.sayhi.agent.api.CollabState;
import dev.sayhi.agent.api.CollabState.Event;
import dev.sayhi.agent.api.CollabState.Question;
import dev.sayhi.agent.api.CollabState.QuestionStatus;
import dev.sayhi.agent.api.CollabState.Task;
import dev.sayhi.agent.api.CollabState.TaskStatus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 协作状态机。纯内存裁决，不访问数据库：任务图、依赖、限额和每次唯一一次结构化决定都在这里判定。
 * 提议整批采纳或整批拒绝；拒绝时原任务图保持不变，只把当前任务记为失败并让依赖它的任务取消。
 * 模型给的编号一律视为批内临时编号，正式编号由这里分配。
 */
public final class CollabEngine {
    public static final int TASK_LIMIT = 12;
    public static final int CALL_LIMIT = 16;
    private static final int TEXT_LIMIT = 600;

    private CollabEngine() {}

    /** 一次决定的裁决结果。拒绝时不创建本批提议的任何任务。 */
    public record Applied(CollabState state, boolean rejected, String reason) {}

    public static CollabState initial() {
        return new CollabState(0, 0, TASK_LIMIT, CALL_LIMIT, null, null, List.of(), List.of(), List.of());
    }

    private static boolean terminal(TaskStatus status) {
        return status == TaskStatus.SUCCEEDED || status == TaskStatus.FAILED || status == TaskStatus.CANCELLED;
    }

    public static boolean hasOpenQuestion(CollabState state) {
        return state.questions().stream().anyMatch(question -> question.status() == QuestionStatus.OPEN);
    }

    /** 按任务顺序挑出本批可并行领取的任务：依赖全部成功、角色没有在途步骤、每角色至多一项。 */
    public static List<Task> ready(List<Task> tasks, int limit) {
        var status = new HashMap<String, TaskStatus>();
        var busy = new HashSet<String>();
        for (var task : tasks) {
            status.put(task.taskId(), task.status());
            if (task.status() == TaskStatus.RUNNING) busy.add(task.owner());
        }
        var picked = new ArrayList<Task>();
        for (var task : tasks) {
            if (picked.size() >= limit) break;
            if (task.status() != TaskStatus.READY || busy.contains(task.owner())) continue;
            if (!task.dependsOn().stream().allMatch(id -> status.get(id) == TaskStatus.SUCCEEDED)) continue;
            busy.add(task.owner());
            picked.add(task);
        }
        return List.copyOf(picked);
    }

    /** 与 agent_step 一起提交，运行中即可看到谁在处理哪个任务。每次只按显式 taskId 领取一项。 */
    public static CollabState start(CollabState state, int step, String role, String taskId, long now) {
        boolean decompose = taskId == null && step == 1 && state.tasks().isEmpty();
        boolean summarize = taskId == null && !state.tasks().isEmpty()
                && state.tasks().stream().allMatch(task -> task.status() == TaskStatus.SUCCEEDED);
        if (step != state.piCalls() + 1 || step > state.callLimit() || hasOpenQuestion(state)
                || (taskId == null && (!"pm".equals(role) || !(decompose || summarize)))) {
            throw new IllegalStateException("协作状态已改变，无法开始下一步");
        }
        var tasks = new ArrayList<>(state.tasks());
        if (taskId != null) {
            var eligible = ready(state.tasks(), state.tasks().size()).stream()
                    .filter(task -> task.owner().equals(role)).findFirst();
            if (eligible.isEmpty() || !eligible.get().taskId().equals(taskId)) {
                throw new IllegalStateException("协作状态已改变，无法开始下一步");
            }
            replace(tasks, taskId, task -> task.withStatus(TaskStatus.RUNNING));
        }
        // 普通任务和拆解至少给汇总留最后一步。
        if (!summarize && step >= state.callLimit()) {
            throw new IllegalStateException("协作状态已改变，无法开始下一步");
        }
        var events = new ArrayList<>(state.events());
        String action = taskId != null ? "执行任务" : decompose ? "拆解需求" : "汇总结果";
        events.add(event(events, taskId, step, "START", role, action, now));
        return new CollabState(state.cursorStep(), step, state.taskLimit(), state.callLimit(), null, null,
                tasks, state.questions(), events);
    }

    /** 本步必须先由同一步的 START 领取过，角色和任务都要一致。 */
    private static boolean claimed(CollabState state, int step, String role, String taskId) {
        for (var item : state.events()) {
            if ("START".equals(item.type()) && item.stepNo() != null && item.stepNo() == step) {
                return Objects.equals(item.taskId(), taskId) && Objects.equals(item.actor(), role);
            }
        }
        return false;
    }

    /** 应用一次结构化决定。taskId 为空表示拆解或汇总步骤。 */
    public static Applied apply(CollabState state, String role, int step, String taskId, CollabDecision decision,
                                String answer, Set<String> roles, long now) {
        if (!claimed(state, step, role, taskId)) {
            throw new IllegalStateException("当前步骤与已领取的任务不一致");
        }
        List<Task> tasks = new ArrayList<>(state.tasks());
        var questions = new ArrayList<>(state.questions());
        var events = new ArrayList<>(state.events());
        if (decision == null && taskId == null && !tasks.isEmpty()
                && tasks.stream().allMatch(t -> t.status() == TaskStatus.SUCCEEDED)) {
            events.add(event(events, taskId, step, "SUMMARY", role, excerpt(answer), now));
            return new Applied(rebuild(state, tasks, questions, events, null, state.summary()), false, null);
        }
        String reason = decision == null ? "角色没有提交结构化决定"
                : validate(state, tasks, role, taskId, decision, roles);
        if (reason != null) {
            // 只有本步领取过的任务才判失败，别人的在途任务和尚未领取的任务不动。
            if (taskId != null) {
                replace(tasks, taskId, task -> task.withStatus(TaskStatus.FAILED));
            }
            events.add(event(events, taskId, step, "REJECTED", role, reason, now));
            tasks = recompute(tasks, questions);
            return new Applied(rebuild(state, tasks, questions, events, null, state.summary()), true, reason);
        }

        switch (decision.action()) {
            case PLAN, DELEGATE, HELP -> {
                // 先分配整批正式编号。即使先声明后继任务，也能解析它引用的前置任务。
                var assigned = new LinkedHashMap<String, String>();
                for (var proposal : decision.tasks()) {
                    assigned.put(proposal.id(), "T" + (tasks.size() + assigned.size() + 1));
                }
                for (var proposal : decision.tasks()) {
                    var deps = proposal.dependsOn().stream().map(id -> assigned.getOrDefault(id, id)).distinct().toList();
                    tasks.add(new Task(assigned.get(proposal.id()), taskId, proposal.owner(), proposal.goal(),
                            deps, TaskStatus.PENDING, null));
                }
                if (decision.action() == CollabDecision.Action.HELP) {
                    // 求助：当前任务显式依赖新建的子任务，子任务成功后才能继续。
                    var current = find(tasks, taskId);
                    var dependsOn = new ArrayList<>(current.dependsOn());
                    dependsOn.addAll(assigned.values());
                    replace(tasks, taskId, task -> new Task(task.taskId(), task.parentId(), task.owner(), task.goal(),
                            List.copyOf(dependsOn), TaskStatus.BLOCKED, task.outputStep()));
                } else if (taskId != null) {
                    replace(tasks, taskId, task -> task.withStatus(TaskStatus.READY));
                }
                events.add(event(events, taskId, step, decision.action().name(), role,
                        "新增任务 " + assigned, now));
            }
            case COMPLETE -> {
                replace(tasks, taskId, task -> new Task(task.taskId(), task.parentId(), task.owner(), task.goal(),
                        task.dependsOn(), TaskStatus.SUCCEEDED, step));
                events.add(event(events, taskId, step, "COMPLETE", role, decision.text(), now));
            }
            case ASK_USER -> {
                String questionId = UUID.randomUUID().toString();
                questions.add(new Question(questionId, taskId, step, decision.text(), null, null, null,
                        QuestionStatus.OPEN));
                replace(tasks, taskId, task -> task.withStatus(TaskStatus.WAITING_USER));
                events.add(event(events, taskId, step, "ASK_USER", role, questionId + "：" + excerpt(decision.text()), now));
            }
        }
        tasks = recompute(tasks, questions);
        return new Applied(rebuild(state, tasks, questions, events, null, state.summary()), false, null);
    }

    /** 步骤执行失败：只结算本步，后继按依赖重算，其他在途任务保持不动。 */
    public static CollabState fail(CollabState state, int step, String taskId, String role, String reason, long now) {
        if (!claimed(state, step, role, taskId)) {
            throw new IllegalStateException("协作状态已改变，无法记录本步失败");
        }
        var tasks = new ArrayList<>(state.tasks());
        if (taskId != null) {
            replace(tasks, taskId, task -> task.withStatus(TaskStatus.FAILED));
        }
        var events = new ArrayList<>(state.events());
        events.add(event(events, taskId, step, "FAILED", role, excerpt(reason), now));
        return rebuild(state, recompute(tasks, state.questions()), state.questions(), events, null, state.summary());
    }

    /** 用户补答：只写答案并让等待中的任务重新可调度，不重放原步骤。 */
    public static CollabState answer(CollabState state, String questionId, String answer,
                                     String responder, String receipt, long now) {
        var questions = new ArrayList<>(state.questions());
        String taskId = null;
        for (int index = 0; index < questions.size(); index++) {
            var question = questions.get(index);
            if (question.questionId().equals(questionId)) {
                taskId = question.taskId();
                questions.set(index, new Question(question.questionId(), question.taskId(), question.stepNo(),
                        question.question(), answer, responder, receipt, QuestionStatus.ANSWERED));
            }
        }
        var tasks = recompute(new ArrayList<>(state.tasks()), questions);
        var events = new ArrayList<>(state.events());
        events.add(event(events, taskId, null, "ANSWERED", responder, questionId + "：" + excerpt(answer), now));
        return rebuild(state, tasks, questions, events, null, state.summary());
    }

    /** 用户终止等待中的协作轮：未完成的任务全部取消，已完成的结果保留。 */
    public static CollabState terminate(CollabState state, String actor, long now) {
        var events = new ArrayList<>(state.events());
        events.add(event(events, null, null, "TERMINATED", actor, "用户终止了等待中的协作轮", now));
        return closed(state, events, "USER_TERMINATED", null);
    }

    /** 进入终态：记录退出原因与汇总，并释放话题冻结。 */
    public static CollabState conclude(CollabState state, String exitReason, String summary, long now) {
        var events = new ArrayList<>(state.events());
        events.add(event(events, null, null, "EXIT", "hub", exitReason == null ? "已完成" : exitReason, now));
        return closed(state, events, exitReason, summary);
    }

    private static CollabState closed(CollabState state, List<Event> events, String reason, String summary) {
        var tasks = state.tasks().stream().map(task -> {
            if (terminal(task.status())) return task;
            boolean failed = task.status() == TaskStatus.RUNNING && !"USER_STOPPED".equals(reason);
            return task.withStatus(failed ? TaskStatus.FAILED : TaskStatus.CANCELLED);
        }).toList();
        var questions = state.questions().stream().map(q -> q.status() != QuestionStatus.OPEN ? q :
                new Question(q.questionId(), q.taskId(), q.stepNo(), q.question(), null, null, null,
                        QuestionStatus.CANCELLED)).toList();
        var result = rebuild(state, tasks, questions, events, reason, summary);
        if (reason == null) return result;
        return rebuild(state, tasks, questions, events, reason, partialSummary(result, reason));
    }

    /** 预算、故障或终止时的部分结果说明，由 Hub 生成，不再加跑 Pi。 */
    private static String partialSummary(CollabState state, String exitReason) {
        var text = new StringBuilder("协作轮未完成，退出原因 ").append(exitReason).append("。\n");
        text.append("已完成任务\n");
        state.tasks().stream().filter(task -> task.status() == TaskStatus.SUCCEEDED).forEach(task ->
                text.append("- ").append(task.taskId()).append(' ').append(task.owner()).append("：")
                        .append(task.goal()).append("（步骤 #").append(task.outputStep()).append("）\n"));
        text.append("未完成任务\n");
        state.tasks().stream().filter(task -> task.status() != TaskStatus.SUCCEEDED).forEach(task ->
                text.append("- ").append(task.taskId()).append(' ').append(task.owner()).append("：")
                        .append(task.goal()).append("（").append(task.status()).append("）\n"));
        return text.toString();
    }

    private static String validate(CollabState state, List<Task> tasks, String role,
                                   String taskId, CollabDecision decision, Set<String> roles) {
        if (decision.action() == CollabDecision.Action.PLAN) {
            if (!"pm".equals(role)) return "只有 pm 可以拆解任务";
            if (taskId != null || !tasks.isEmpty()) return "拆解只能在任务图为空时提交";
        } else if (taskId == null) {
            return "当前步骤没有可操作的任务";
        } else {
            var current = find(tasks, taskId);
            if (current == null || !current.owner().equals(role) || current.status() != TaskStatus.RUNNING) {
                return "只能处理本步骤已领取的任务";
            }
        }
        if (decision.action() == CollabDecision.Action.ASK_USER) {
            // 并行时允许不同任务各自提问，只禁止同一任务重复提问。
            if (state.questions().stream().anyMatch(question -> question.status() == QuestionStatus.OPEN
                    && taskId.equals(question.taskId()))) return "该任务已有待用户回答的问题";
            if (decision.text() == null || decision.text().isBlank()) return "问题内容为空";
            return null;
        }
        if (decision.action() == CollabDecision.Action.COMPLETE) {
            if (decision.text() == null || decision.text().isBlank()) return "任务结论为空";
            return null;
        }
        var proposals = decision.tasks();
        if (proposals == null || proposals.isEmpty()) return "没有可执行的任务提议";
        if (tasks.size() + proposals.size() > state.taskLimit()) return "任务数超过上限 " + state.taskLimit();
        var temporary = new HashSet<String>();
        for (var proposal : proposals) {
            if (proposal.id() == null || proposal.id().isBlank() || !temporary.add(proposal.id())) {
                return "任务临时编号重复或为空";
            }
            if (proposal.id().length() > 16) return "任务临时编号过长";
            if (proposal.owner() == null || !Set.of("pm", "backend", "qa").contains(proposal.owner())
                    || !roles.contains(proposal.owner())) return "负责人不是可用角色";
            if (proposal.goal() == null || proposal.goal().isBlank() || proposal.goal().length() > TEXT_LIMIT) {
                return "任务目标为空或过长";
            }
            if (decision.action() != CollabDecision.Action.PLAN && proposal.owner().equals(role)) {
                return "不能把子任务交给自己";
            }
            if (find(tasks, proposal.id()) != null) return "临时编号与已有任务编号冲突：" + proposal.id();
        }
        for (var proposal : proposals) {
            for (String dependency : proposal.dependsOn()) {
                if (dependency.equals(proposal.id())) return "任务不能依赖自己";
                if (find(tasks, dependency) == null && !temporary.contains(dependency)) {
                    return "依赖的任务不存在：" + dependency;
                }
            }
        }
        // 按最终依赖关系做防环校验，非法变更整批拒绝。
        var graph = new HashMap<String, List<String>>();
        for (var task : tasks) {
            var dependsOn = new ArrayList<>(task.dependsOn());
            if (decision.action() == CollabDecision.Action.HELP && task.taskId().equals(taskId)) {
                for (var proposal : proposals) dependsOn.add(proposal.id());
            }
            graph.put(task.taskId(), dependsOn);
        }
        for (var proposal : proposals) {
            graph.put(proposal.id(), proposal.dependsOn());
        }
        return cyclic(graph) ? "任务依赖成环" : null;
    }

    /** 求助让当前任务依赖新任务，新任务若又依赖当前任务即成环。 */
    private static boolean cyclic(Map<String, List<String>> graph) {
        var visiting = new HashSet<String>();
        var done = new HashSet<String>();
        for (String node : graph.keySet()) {
            if (walk(node, graph, visiting, done)) return true;
        }
        return false;
    }

    private static boolean walk(String node, Map<String, List<String>> graph, Set<String> visiting, Set<String> done) {
        if (done.contains(node)) return false;
        if (!visiting.add(node)) return true;
        for (String next : graph.getOrDefault(node, List.of())) {
            if (walk(next, graph, visiting, done)) return true;
        }
        visiting.remove(node);
        done.add(node);
        return false;
    }

    /** 依赖成功才释放后继；依赖失败或取消的任务直接取消，避免空转。 */
    private static List<Task> recompute(List<Task> tasks, List<Question> questions) {
        var waiting = new HashSet<String>();
        for (var question : questions) {
            if (question.status() == QuestionStatus.OPEN) waiting.add(question.taskId());
        }
        var status = new HashMap<String, TaskStatus>();
        tasks.forEach(task -> status.put(task.taskId(), task.status()));
        boolean changed;
        do {
            changed = false;
            for (int index = 0; index < tasks.size(); index++) {
                var task = tasks.get(index);
                if (terminal(task.status()) || task.status() == TaskStatus.RUNNING) continue;
                boolean cancelled = false;
                boolean blocked = false;
                for (String dependency : task.dependsOn()) {
                    var state = status.get(dependency);
                    if (state == null || state == TaskStatus.FAILED || state == TaskStatus.CANCELLED) cancelled = true;
                    else if (state != TaskStatus.SUCCEEDED) blocked = true;
                }
                TaskStatus next;
                if (waiting.contains(task.taskId())) next = TaskStatus.WAITING_USER;
                else if (cancelled) next = TaskStatus.CANCELLED;
                else if (blocked) next = TaskStatus.BLOCKED;
                else next = TaskStatus.READY;
                if (next != task.status()) {
                    tasks.set(index, task.withStatus(next));
                    changed = true;
                    status.put(task.taskId(), next);
                }
            }
        } while (changed);
        return tasks;
    }

    private static CollabState rebuild(CollabState state, List<Task> tasks, List<Question> questions,
                                       List<Event> events, String exitReason, String summary) {
        return new CollabState(cursor(state, events), state.piCalls(), state.taskLimit(),
                state.callLimit(), exitReason, summary, List.copyOf(tasks), List.copyOf(questions),
                List.copyOf(events));
    }

    /** 游标只推进连续已提交的前缀：逆序回执不倒拨，也不重号。 */
    private static int cursor(CollabState state, List<Event> events) {
        var settled = new HashSet<Integer>();
        for (var item : events) {
            if (item.stepNo() != null && !"START".equals(item.type())) settled.add(item.stepNo());
        }
        int cursor = state.cursorStep();
        while (settled.contains(cursor + 1)) cursor++;
        return cursor;
    }

    private static Event event(List<Event> events, String taskId, Integer step, String type, String actor,
                               String payload, long now) {
        long seq = events.isEmpty() ? 1 : events.getLast().seq() + 1;
        return new Event(seq, taskId, step, type, actor, payload, now);
    }

    private static Task find(List<Task> tasks, String taskId) {
        return tasks.stream().filter(task -> task.taskId().equals(taskId)).findFirst().orElse(null);
    }

    private static void replace(List<Task> tasks, String taskId, java.util.function.UnaryOperator<Task> change) {
        for (int index = 0; index < tasks.size(); index++) {
            if (tasks.get(index).taskId().equals(taskId)) {
                tasks.set(index, change.apply(tasks.get(index)));
                return;
            }
        }
    }

    private static String excerpt(String text) {
        if (text == null) return "";
        String value = text.strip();
        return value.length() <= 300 ? value : value.substring(0, 300) + "…";
    }

    /** 待办各至少一步，另外给产品留一步汇总。 */
    public static boolean canResume(CollabState state) {
        long remaining = state.tasks().stream().filter(task -> !terminal(task.status())).count();
        return state.piCalls() + remaining + 1 <= state.callLimit();
    }
}
