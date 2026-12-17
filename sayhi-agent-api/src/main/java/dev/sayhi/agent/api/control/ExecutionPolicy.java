package dev.sayhi.agent.api.control;

import java.util.Map;

/** 随任务提交的项目策略。models 仅包含需要覆盖 Hub 默认模型的角色。 */
public record ExecutionPolicy(String actor, boolean approvalRequired, long tokenLimit,
                              String agentSha, Map<String, String> models) {
    public static final ExecutionPolicy LOCAL = new ExecutionPolicy("local", false, 0, "", Map.of());
}
