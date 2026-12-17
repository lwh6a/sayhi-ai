package dev.sayhi.agent.starter;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import java.nio.file.Path;
import java.util.List;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

record HttpProjectAgentClient(RestClient http) implements ProjectAgentClient {
    @Override
    public List<String> roles() {
        return http.get().uri("/api/v1/roles").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    @Override
    public RunAccepted submit(SubmitRunRequest request) {
        return http.post().uri("/api/v1/runs").body(request).retrieve().body(RunAccepted.class);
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
        return http.post().uri("/api/v1/runs").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form).retrieve().body(RunAccepted.class);
    }

    @Override
    public RunDetail getRun(String runId) {
        return http.get().uri("/api/v1/runs/{id}", runId).retrieve().body(RunDetail.class);
    }

    @Override
    public List<ThreadSummary> threads() {
        return http.get().uri("/api/v1/threads").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    @Override
    public ThreadDetail getThread(String threadId) {
        return http.get().uri("/api/v1/threads/{id}", threadId).retrieve().body(ThreadDetail.class);
    }

    @Override
    public void closeThread(String threadId) {
        http.post().uri("/api/v1/threads/{id}/close", threadId).retrieve().toBodilessEntity();
    }

    @Override
    public String getReport(String runId) {
        return http.get().uri("/api/v1/runs/{id}/report", runId).retrieve().body(String.class);
    }
}
