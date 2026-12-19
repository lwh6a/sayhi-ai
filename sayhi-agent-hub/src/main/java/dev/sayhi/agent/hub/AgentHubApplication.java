package dev.sayhi.agent.hub;

import dev.sayhi.agent.bot.AgentBot;
import dev.sayhi.agent.hub.business.RunBusiness;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.RunWorker;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackageClasses = {AgentHubApplication.class, RunWorker.class})
@EnableConfigurationProperties(ProjectProperties.class)
@EnableScheduling
public class AgentHubApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentHubApplication.class, args);
    }

    @Bean
    AgentBot agentBot(RunBusiness business, RunRepository repository) {
        return new AgentBot(request -> business.submit(request, List.of()), repository::getRun,
                (request, sender) -> business.submitAs(request, List.of(), sender));
    }
}
