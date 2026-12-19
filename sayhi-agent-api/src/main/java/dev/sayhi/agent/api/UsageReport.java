package dev.sayhi.agent.api;

import java.util.List;

/**
 * 单 Hub 跨话题用量汇总，时间均为 epochMillis。confirmed 只含最终确认的步骤增量，
 * unconfirmed 保留未确认步骤的记录值（含历史存量），未发送只统计步数。
 */
public record UsageReport(long from, long to, long generatedAt, String view, long steps, long finalSteps,
        long unconfirmedSteps, long notSentSteps, TokenUsage confirmed, TokenUsage unconfirmed, List<Group> groups) {

    /** 按历史记录的角色、提供方、模型和状态分组，缺值保持为空，不按当前配置回填。 */
    public record Group(String role, String provider, String model, UsageState usageState, long steps,
            TokenUsage tokens) {}
}
