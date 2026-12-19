package dev.sayhi.agent.hub.manager;

/** 在分配下一步之前中断，不把本轮软上限与项目额度或 Pi 步数混在一起。 */
public final class RunTokenLimitReached extends RuntimeException {
    public static final String CODE = "RUN_TOKEN_LIMIT_REACHED";
}
