package dev.sayhi.agent.starter;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import java.nio.file.Path;
import java.util.List;

public interface ProjectAgentClient {
    List<String> roles();

    RunAccepted submit(SubmitRunRequest request);

    RunAccepted submit(SubmitRunRequest request, List<Path> files);

    RunDetail getRun(String runId);

    List<ThreadSummary> threads();

    ThreadDetail getThread(String threadId);

    void closeThread(String threadId);

    String getReport(String runId);

    void requestSummary(String runId);
}
