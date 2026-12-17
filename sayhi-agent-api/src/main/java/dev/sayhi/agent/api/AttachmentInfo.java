package dev.sayhi.agent.api;

/** 只公开文档信息，不把正文放进会话列表和轮询响应。 */
public record AttachmentInfo(String runId, int fileNo, String name, long sizeBytes, int characters) {}
