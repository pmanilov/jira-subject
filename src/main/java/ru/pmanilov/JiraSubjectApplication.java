package ru.pmanilov;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;
import ru.pmanilov.jira.JiraSettings;

@SpringBootApplication
@EnableConfigurationProperties(JiraSettings.class)
@EnableScheduling
public class JiraSubjectApplication {

    public static void main(String[] args) {
        SpringApplication.run(JiraSubjectApplication.class, args);
    }
}
