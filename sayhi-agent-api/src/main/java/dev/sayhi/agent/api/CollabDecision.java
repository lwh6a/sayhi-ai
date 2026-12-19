package dev.sayhi.agent.api;

import java.util.List;

/**
 * 协作专用工具提交的一次结构化提议。工具只返回草稿，不写库、不启动 Agent，
 * 由 Hub 校验角色、引用、防环和限额后整批采纳或整批拒绝。
 */
public record CollabDecision(Action action, String text, List<Proposal> tasks) {
    public enum Action {
        /** 仅 pm 可用：拆解出一批任务。 */
        PLAN,
        /** 把子任务交给别的角色，当前任务不隐含依赖它。 */
        DELEGATE,
        /** 求助：新建子任务，并让当前任务显式依赖它。 */
        HELP,
        /** 当前任务完成，text 为产出摘要。 */
        COMPLETE,
        /** 缺用户决策：释放 Pi 并等待补答。 */
        ASK_USER
    }

    /** id 是批内临时编号，Hub 分配正式编号并记录映射。dependsOn 只认本批临时编号或已存在的正式编号。 */
    public record Proposal(String id, String owner, String goal, List<String> dependsOn) {}
}
