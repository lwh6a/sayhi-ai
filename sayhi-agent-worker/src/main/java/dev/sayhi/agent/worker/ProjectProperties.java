package dev.sayhi.agent.worker;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sayhi.hub")
public record ProjectProperties(String projectId, String environment, Path dataDir, Path sourceDir,
                                Path definitionsDir, Path piExecutable, Duration stepTimeout,
                                List<String> requiredDocs, Map<String, Role> roles) {
    public record Role(String directory, String model, boolean includeProjectGuide) {}
}
