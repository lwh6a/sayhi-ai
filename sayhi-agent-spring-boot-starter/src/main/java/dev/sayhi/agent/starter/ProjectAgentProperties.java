package dev.sayhi.agent.starter;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("sayhi.agent")
public record ProjectAgentProperties(
        boolean enabled,
        @DefaultValue("http://127.0.0.1:8098") URI endpoint,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("10s") Duration readTimeout) {}
