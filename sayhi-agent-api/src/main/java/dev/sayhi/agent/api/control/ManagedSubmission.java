package dev.sayhi.agent.api.control;

import dev.sayhi.agent.api.SubmitRunRequest;

public record ManagedSubmission(SubmitRunRequest request, ExecutionPolicy policy) {}
