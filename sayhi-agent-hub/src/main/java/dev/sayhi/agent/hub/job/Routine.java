package dev.sayhi.agent.hub.job;

import dev.sayhi.agent.api.RunType;
import java.time.Instant;

/** 每条规则只属于所在 Hub 的项目及环境。规则决定角色，外部事件只提供材料。 */
public record Routine(String name, Kind kind, String schedule, RunType type, String role, String instruction,
                      boolean enabled, boolean notifyGroup) {
    public enum Kind { HEARTBEAT, CRON, EVENT }

    public record State(Routine rule, Instant nextAt, Instant lastAt, String lastResult,
                        String lastRun, String lastThread, String lastStatus, String delivery) {}

    public record Trigger(String name, Kind kind, String destination) {}
}
