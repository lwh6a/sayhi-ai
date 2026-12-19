package dev.sayhi.agent.starter;

import dev.sayhi.agent.api.AuditPage;
import dev.sayhi.agent.api.CancelRunRequest;
import dev.sayhi.agent.api.CollabReceipt;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunPage;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.StopRunRequest;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.UsageReport;
import dev.sayhi.agent.api.control.HubAccess;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

final class HttpProjectAgentClient implements ProjectAgentClient {
    private final RestClient endpoint;
    private final ClientHttpRequestFactory requests;
    private final String projectKey;
    private RestClient direct;
    private long expiresAt;

    HttpProjectAgentClient(RestClient endpoint, ClientHttpRequestFactory requests, String projectKey) {
        this.endpoint = endpoint;
        this.requests = requests;
        this.projectKey = projectKey;
    }

    // 只把账号令牌发给平台。访问项目时使用 Hub 自己签发的短期凭据。
    private synchronized RestClient http() {
        if (projectKey == null) return endpoint;
        if (direct != null && expiresAt > System.currentTimeMillis() + 5000) return direct;
        var route = endpoint.post().uri("/access").retrieve().body(HubAccess.Route.class);
        if (route == null || !projectKey.equals(route.projectKey()) || route.port() < 1024 || route.port() > 65535) {
            throw new IllegalStateException("平台返回的 Hub 地址与项目不符");
        }
        direct = RestClient.builder().baseUrl("http://127.0.0.1:" + route.port()).requestFactory(requests)
                .defaultHeader("X-SayHi-Project", projectKey)
                .defaultHeaders(headers -> headers.setBearerAuth(route.grant().token())).build();
        expiresAt = route.grant().expiresAt();
        return direct;
    }

    @Override
    public List<String> roles() {
        return http().get().uri("/api/v1/roles").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    @Override
    public RunAccepted submit(SubmitRunRequest request) {
        return http().post().uri("/api/v1/runs").body(request).retrieve().body(RunAccepted.class);
    }

    @Override
    public RunAccepted submit(SubmitRunRequest request, List<Path> files) {
        if (files.isEmpty()) {
            return submit(request);
        }
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("request", request);
        for (Path file : files) {
            form.add("files", new FileSystemResource(file));
        }
        return http().post().uri("/api/v1/runs").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form).retrieve().body(RunAccepted.class);
    }

    @Override
    public RunDetail getRun(String runId) {
        return http().get().uri("/api/v1/runs/{id}", runId).retrieve().body(RunDetail.class);
    }

    @Override
    public List<ThreadSummary> threads() {
        return http().get().uri("/api/v1/threads").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    @Override
    public ThreadDetail getThread(String threadId) {
        return http().get().uri("/api/v1/threads/{id}", threadId).retrieve().body(ThreadDetail.class);
    }

    @Override
    public void closeThread(String threadId) {
        http().post().uri("/api/v1/threads/{id}/close", threadId).retrieve().toBodilessEntity();
    }

    @Override
    public String getReport(String runId) {
        return http().get().uri("/api/v1/runs/{id}/report", runId).retrieve().body(String.class);
    }

    @Override
    public void requestSummary(String runId) {
        http().post().uri("/api/v1/runs/{id}/summarize", runId).retrieve().toBodilessEntity();
    }

    @Override
    public RunAccepted cancel(RunDetail run) {
        Integer version = run.collaboration() == null ? null : run.collaboration().stateVersion();
        return http().post().uri("/api/v1/runs/{id}/cancel", run.runId())
                .body(new CancelRunRequest(run.status(), version)).retrieve().body(RunAccepted.class);
    }

    @Override
    public CollabReceipt answerQuestion(String runId, String questionId, String answer) {
        return http().post().uri("/api/v1/runs/{id}/collab/questions/{question}/answer", runId, questionId)
                .body(Map.of("answer", answer)).retrieve().body(CollabReceipt.class);
    }

    @Override
    public void terminate(String runId, String questionId) {
        http().post().uri("/api/v1/runs/{id}/collab/terminate", runId)
                .body(Map.of("questionId", questionId)).retrieve().toBodilessEntity();
    }

    @Override
    public RunPage runs(boolean mine, RunStatus status, String cursor, int limit) {
        return http().get().uri(uri -> {
            uri.path("/api/v1/runs").queryParam("view", mine ? "mine" : "activity").queryParam("limit", limit);
            if (status != null) uri.queryParam("status", status);
            if (cursor != null) uri.queryParam("cursor", cursor);
            return uri.build();
        }).retrieve().body(RunPage.class);
    }

    @Override
    public UsageReport usage(boolean mine, Instant from, Instant to) {
        return http().get().uri(uri -> uri.path("/api/v1/usage")
                .queryParam("view", mine ? "mine" : "activity")
                .queryParam("from", from.toEpochMilli()).queryParam("to", to.toEpochMilli())
                .build()).retrieve().body(UsageReport.class);
    }

    @Override
    public RunAccepted stop(RunDetail run) {
        return http().post().uri("/api/v1/runs/{id}/stop", run.runId())
                .body(new StopRunRequest(run.executionId())).retrieve().body(RunAccepted.class);
    }

    @Override
    public AuditPage audit(String runId, Long before, int limit) {
        return http().get().uri(uri -> {
            uri.path("/api/v1/audit").queryParam("limit", limit);
            if (runId != null) uri.queryParam("runId", runId);
            if (before != null) uri.queryParam("before", before);
            return uri.build();
        }).retrieve().body(AuditPage.class);
    }
}
