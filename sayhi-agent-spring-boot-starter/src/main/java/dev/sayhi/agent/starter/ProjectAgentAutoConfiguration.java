package dev.sayhi.agent.starter;

import java.net.http.HttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@AutoConfiguration
@EnableConfigurationProperties(ProjectAgentProperties.class)
@ConditionalOnProperty(prefix = "sayhi.agent", name = "enabled", havingValue = "true")
public class ProjectAgentAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(ProjectAgentClient.class)
    public ProjectAgentClient projectAgentClient(ProjectAgentProperties properties,
                                                 @Value("${sayhi.agent.token:}") String token) {
        var client = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(properties.readTimeout());
        var builder = RestClient.builder()
                .baseUrl(properties.endpoint().toString())
                .requestFactory(requests);
        if (!token.isBlank()) {
            builder.defaultHeaders(headers -> headers.setBearerAuth(token));
        }
        var path = properties.endpoint().getPath();
        String key = path.startsWith("/projects/") ? path.substring("/projects/".length()).replaceFirst("/$", "") : null;
        return new HttpProjectAgentClient(builder.build(), requests, key);
    }
}
