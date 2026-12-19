package dev.sayhi.agent.worker;

import dev.sayhi.agent.api.control.HubAccess;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sayhi.hub")
public record ProjectProperties(String projectId, String environment, HubAccess.Mode mode, Path dataDir, Path sourceDir,
                                Path definitionsDir, Path piExecutable, Duration stepTimeout,
                                List<String> requiredDocs, Map<String, Role> roles, int discussionReplyLimit,
                                long runTokenLimit) {
    public record Role(String directory, String model, boolean includeProjectGuide) {}

    public ProjectProperties {
        if (discussionReplyLimit < 1 || discussionReplyLimit > 12) {
            throw new IllegalArgumentException("群聊答疑次数须在 1 到 12 之间");
        }
        if (runTokenLimit < 0) throw new IllegalArgumentException("每轮 Token 软上限不能为负数");
    }
}
