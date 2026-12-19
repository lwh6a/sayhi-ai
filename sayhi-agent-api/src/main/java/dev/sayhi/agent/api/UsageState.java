package dev.sayhi.agent.api;

/** 用量证据的可信状态，与步骤的执行结果相互独立。旧记录没有来源证据时为 UNKNOWN。 */
public enum UsageState {
    /** 步骤已建立，prompt 尚未送出。 */
    NOT_SENT,
    /** 已进入发送阶段，尚未收到任何有效用量。 */
    PENDING,
    /** 已收到 assistant message_end 的有效用量，只是暂计快照。 */
    PROVISIONAL,
    /** settled 后的会话差值已逐项校验，并覆盖暂计。 */
    FINAL,
    /** 已尝试但终止时没有最终统计，保留最后的暂计。 */
    INCOMPLETE,
    /** 历史记录没有用量来源证据，不回填推断。 */
    UNKNOWN;

    /** 只有未发送和最终统计可以作为确定结论对外展示。 */
    public boolean confirmed() {
        return this == NOT_SENT || this == FINAL;
    }
}
