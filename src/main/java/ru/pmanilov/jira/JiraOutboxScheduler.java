package ru.pmanilov.jira;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class JiraOutboxScheduler {

    private final JiraOutboxWorker worker;

    JiraOutboxScheduler(JiraOutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${jira.poll-delay}")
    void poll() {
        worker.processOne();
    }
}
