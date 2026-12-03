package ru.pmanilov.jira;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.pmanilov.jira.JiraClient.Created;
import ru.pmanilov.jira.JiraClient.JiraRequestException;
import ru.pmanilov.jira.JiraClient.Rejected;
import ru.pmanilov.jira.JiraClient.Uncertain;
import ru.pmanilov.jira.JiraOutboxRepository.Claim;

@Component
public class JiraOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(JiraOutboxWorker.class);
    private static final int BACKOFF_BASE_SECONDS = 5;
    private static final int BACKOFF_MAX_SECONDS = 300;
    private static final int BACKOFF_MAX_SHIFT = 6;

    private final JiraOutboxRepository outbox;
    private final JiraClient jira;
    private final long leaseMillis;

    public JiraOutboxWorker(JiraOutboxRepository outbox, JiraClient jira, JiraSettings settings) {
        this.outbox = outbox;
        this.jira = jira;
        this.leaseMillis = settings.leaseDuration().toMillis();
    }

    // Воркер не запускается из открытой транзакции: аренда должна быть зафиксирована до запроса к Jira.
    @Transactional(propagation = Propagation.NEVER)
    public void processOne() {
        Claim claim = outbox.claimDue(leaseMillis);
        if (claim == null) {
            return;
        }
        if (claim.createIssue()) {
            create(claim);
        } else {
            verify(claim);
        }
    }

    // Создаёт задачу при действующей аренде; неизвестный исход оставляет запись в VERIFY для сверки.
    private void create(Claim claim) {
        // Аренда продлевается непосредственно перед POST, чтобы её срок покрывал HTTP-запрос.
        if (!outbox.renewCreateLease(claim.subjectId(), claim.leaseToken(), leaseMillis)) {
            retryCreate(claim, "dispatch not permitted", 0);
            return;
        }
        switch (jira.createIssue(claim.subjectId(), claim.title())) {
            case Created result -> deliver(claim, result.key());
            case Rejected result -> retryCreate(claim, result.reason(), result.retryAfterSeconds());
            case Uncertain result -> {
                log.warn("Jira create outcome unknown: subjectId={}, attempt={}, reason={}",
                        claim.subjectId(), claim.createAttempt(), result.reason());
                outbox.release(claim.subjectId(), claim.leaseToken());
            }
        }
    }

    // Планирует повтор CREATE; Retry-After задаёт общую паузу и нижнюю границу задержки.
    private void retryCreate(Claim claim, String reason, int retryAfterSeconds) {
        if (retryAfterSeconds > 0) {
            outbox.extendCooldown(retryAfterSeconds);
        }
        log.warn("Retrying Jira create: subjectId={}, attempt={}, reason={}",
                claim.subjectId(), claim.createAttempt(), reason);
        int delay = Math.max(createBackoffSeconds(claim.createAttempt()), retryAfterSeconds);
        outbox.rescheduleCreate(claim.subjectId(), claim.leaseToken(), delay);
    }

    // Ошибка или неполный ответ не считаются пустой сверкой; после двух пустых выдач запись возвращается в READY.
    private void verify(Claim claim) {
        if (!outbox.canDispatchSearch(claim.subjectId(), claim.leaseToken())) {
            outbox.release(claim.subjectId(), claim.leaseToken());
            return;
        }
        Optional<String> key;
        try {
            key = jira.findIssueKey(claim.subjectId());
        } catch (JiraRequestException e) {
            if (e.retryAfterSeconds() > 0) {
                outbox.extendCooldown(e.retryAfterSeconds());
            }
            log.warn("Jira verification failed: subjectId={}, attempt={}, reason={}",
                    claim.subjectId(), claim.verifyAttempt(), e.getMessage());
            if (e.retryAfterSeconds() > 0) {
                outbox.extendVerification(claim.subjectId(), claim.leaseToken(), e.retryAfterSeconds());
            } else {
                outbox.release(claim.subjectId(), claim.leaseToken());
            }
            return;
        }
        if (key.isPresent()) {
            deliver(claim, key.get());
        } else if (outbox.recordEmptyVerification(claim.subjectId(), claim.leaseToken(),
                createBackoffSeconds(claim.createAttempt()))) {
            log.warn("Retrying unconfirmed Jira create after two empty searches: subjectId={}, attempt={}",
                    claim.subjectId(), claim.createAttempt());
        }
    }

    private static int createBackoffSeconds(long attempt) {
        int exponent = (int) Math.min(attempt - 1, BACKOFF_MAX_SHIFT);
        return Math.min(BACKOFF_MAX_SECONDS, BACKOFF_BASE_SECONDS << exponent);
    }

    private void deliver(Claim claim, String key) {
        if (outbox.markDelivered(claim.subjectId(), claim.leaseToken(), key) != 0) {
            log.info("Jira issue delivered: subjectId={}, key={}", claim.subjectId(), key);
        } else {
            log.warn("Jira issue key ignored because the lease changed: subjectId={}, key={}",
                    claim.subjectId(), key);
        }
    }
}
