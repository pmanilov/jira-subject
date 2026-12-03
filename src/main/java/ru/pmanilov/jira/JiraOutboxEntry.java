package ru.pmanilov.jira;

import java.time.OffsetDateTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "jira_outbox")
class JiraOutboxEntry {
    @Id
    @Column(name = "subject_id")
    private UUID subjectId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    private State state;

    @Column(name = "next_attempt_at", columnDefinition = "timestamptz")
    private OffsetDateTime nextAttemptAt;

    @Column(name = "jira_issue_key", columnDefinition = "text")
    private String jiraIssueKey;

    @Column(name = "lease_token")
    private UUID leaseToken;

    @Column(name = "lease_until", columnDefinition = "timestamptz")
    private OffsetDateTime leaseUntil;

    protected JiraOutboxEntry() {}

    enum State { READY, VERIFY, DELIVERED }
}
