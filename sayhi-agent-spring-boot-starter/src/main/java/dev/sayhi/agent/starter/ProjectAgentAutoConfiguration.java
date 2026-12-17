package dev.sayhi.agent.starter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@AutoConfiguration
@EnableConfigurationProperties(ProjectAgentProperties.class)
@ConditionalOnProperty(prefix = "sayhi.agent", name = "enabled", havingValue = "true")
public class ProjectAgentAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(ProjectAgentClient.class)
    public ProjectAgentClient projectAgentClient(ProjectAgentProperties properties,
                                                 @Value("${sayhi.agent.token:}") String token) {
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(properties.connectTimeout());
        requests.setReadTimeout(properties.readTimeout());
        var builder = RestClient.builder()
                .baseUrl(properties.endpoint().toString())
                .requestFactory(requests);
        if (!token.isBlank()) {
            builder.defaultHeaders(headers -> headers.setBearerAuth(token));
        }
        return new HttpProjectAgentClient(builder.build());
    }
}
