package dev.sayhi.agent.api.control;

import dev.sayhi.agent.api.RunType;
import java.util.Set;

/** 控制面协议。授权和服务发现只用身份与操作信息，不携带需求、对话、附件。 */
public final class HubAccess {
    private HubAccess() {}

    public enum Mode { STANDALONE, MANAGED }
    public enum Source { USER, FEISHU, JOB, EVENT }

    public record Subject(Source source, String id) {
        public String actor() {
            return source == Source.USER ? id : source.name().toLowerCase(java.util.Locale.ROOT) + ":" + id;
        }
    }
    public record Operation(Subject subject, RunType type, String role) {}
    public record Scope(RunType type, String role) {}
    public record Identity(String account, boolean canSubmit, boolean admin,
                           Set<String> roles, String askMode, String reviewMode, boolean codeReview) {}
    public record Grant(String token, long expiresAt) {}
    public record Route(String projectKey, int port, Grant grant) {}
    public record DevelopmentAccess(String account, boolean submit, boolean approve, boolean publish) {}
}
