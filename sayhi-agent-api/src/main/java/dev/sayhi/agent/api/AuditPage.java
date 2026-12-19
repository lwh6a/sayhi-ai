package dev.sayhi.agent.api;

import java.time.Instant;
import java.util.List;

/** 审计分页只含白名单元数据，不含正文、附件、审批意见或凭据。 */
public record AuditPage(List<Item> items, Long nextBefore) {

    public record Item(long eventId, String runId, Instant occurredAt, Action action, String actor, RunStatus status,
                       Integer stepNo, String code) {}

    public enum Action {
        SUBMIT, APPROVE, REJECT, CLAIM, STEP_START, STEP_FINISH, STEP_FAIL, STOP, CANCEL, WAIT, ANSWER, TERMINATE,
        SUMMARY, FINISH, RECOVER
    }
}
