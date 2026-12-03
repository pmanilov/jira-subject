package ru.pmanilov.jira;

import java.util.UUID;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

@Transactional
public interface JiraOutboxRepository extends Repository<JiraOutboxEntry, UUID> {

    @Query(value = """
            WITH cooldown AS MATERIALIZED (
                SELECT not_before FROM jira_outbox_cooldown WHERE singleton FOR SHARE
            ), candidate AS (
                SELECT o.subject_id, s.title, o.state, o.verify_attempt
                FROM jira_outbox o JOIN subjects s ON s.id = o.subject_id
                WHERE o.state IN ('READY', 'VERIFY')
                    AND EXISTS (SELECT 1 FROM cooldown WHERE not_before <= clock_timestamp())
                    AND o.next_attempt_at <= now()
                    AND (o.lease_until IS NULL OR o.lease_until <= now())
                ORDER BY o.next_attempt_at, o.subject_id
                LIMIT 1
                FOR UPDATE OF o SKIP LOCKED
            ), claimed AS (
                UPDATE jira_outbox o
                SET state = 'VERIFY',
                    lease_token = gen_random_uuid(),
                    lease_until = clock_timestamp() + :leaseMillis * interval '1 millisecond',
                    create_attempt = o.create_attempt + CASE WHEN c.state = 'READY' THEN 1 ELSE 0 END,
                    verify_attempt = CASE WHEN c.state = 'READY' THEN 0 ELSE c.verify_attempt + 1 END,
                    empty_verification_count = CASE WHEN c.state = 'READY' THEN 0 ELSE o.empty_verification_count END,
                    next_attempt_at = clock_timestamp() + (CASE
                        WHEN c.state = 'READY' THEN 5
                        ELSE LEAST(300, 5 << CAST(LEAST(c.verify_attempt, 6) AS integer))
                    END) * interval '1 second'
                FROM candidate c
                WHERE o.subject_id = c.subject_id
                RETURNING o.subject_id, c.title, c.state = 'READY' AS create_issue,
                          o.create_attempt, o.verify_attempt, o.lease_token
            )
            SELECT subject_id, title, create_issue, create_attempt, verify_attempt, lease_token FROM claimed
            """, nativeQuery = true)
    Claim claimDue(@Param("leaseMillis") long leaseMillis);

    // Срок аренды проверяется после захвата блокировок: ожидание блокировки не продлевает просроченную аренду.
    @Query(value = """
            WITH locked AS MATERIALIZED (
                SELECT subject_id, lease_until FROM jira_outbox
                WHERE subject_id = :subjectId AND lease_token = :token
                FOR UPDATE
            ), cooldown AS MATERIALIZED (
                SELECT not_before FROM jira_outbox_cooldown
                WHERE singleton AND EXISTS (SELECT 1 FROM locked)
                FOR SHARE
            ), decision AS MATERIALIZED (
                SELECT l.subject_id, l.lease_until, c.not_before, clock_timestamp() AS checked_at
                FROM locked l CROSS JOIN cooldown c
            ), renewed AS (
                UPDATE jira_outbox o
                SET lease_until = d.checked_at + :leaseMillis * interval '1 millisecond'
                FROM decision d
                WHERE o.subject_id = d.subject_id AND d.lease_until > d.checked_at
                    AND d.not_before <= d.checked_at
                RETURNING o.subject_id
            )
            SELECT EXISTS (SELECT 1 FROM renewed)
            """, nativeQuery = true)
    boolean renewCreateLease(@Param("subjectId") UUID subjectId, @Param("token") UUID token,
            @Param("leaseMillis") long leaseMillis);

    @Query(value = """
            WITH cooldown AS MATERIALIZED (
                SELECT not_before FROM jira_outbox_cooldown WHERE singleton FOR SHARE
            ), dispatch AS MATERIALIZED (
                SELECT not_before, clock_timestamp() AS checked_at FROM cooldown
            )
            SELECT EXISTS (
                SELECT 1 FROM dispatch d CROSS JOIN jira_outbox o
                WHERE d.not_before <= d.checked_at
                    AND o.subject_id = :subjectId AND o.lease_token = :token
                    AND o.lease_until > d.checked_at
            )
            """, nativeQuery = true)
    boolean canDispatchSearch(@Param("subjectId") UUID subjectId, @Param("token") UUID token);

    @Modifying
    @Query(value = """
            UPDATE jira_outbox_cooldown
            SET not_before = GREATEST(not_before, clock_timestamp() + :retryAfterSeconds * interval '1 second')
            WHERE singleton
            """, nativeQuery = true)
    void extendCooldown(@Param("retryAfterSeconds") int retryAfterSeconds);

    @Modifying
    @Query("""
            update JiraOutboxEntry o
            set o.state = DELIVERED, o.jiraIssueKey = :key, o.nextAttemptAt = null,
                o.leaseToken = null, o.leaseUntil = null
            where o.subjectId = :subjectId and o.leaseToken = :token
            """)
    int markDelivered(@Param("subjectId") UUID subjectId, @Param("token") UUID token, @Param("key") String key);

    @Modifying
    @Query("""
            update JiraOutboxEntry o set o.leaseToken = null, o.leaseUntil = null
            where o.subjectId = :subjectId and o.leaseToken = :token
            """)
    void release(@Param("subjectId") UUID subjectId, @Param("token") UUID token);

    @Modifying
    @Query(value = """
            UPDATE jira_outbox
            SET state = 'READY',
                lease_token = NULL, lease_until = NULL,
                next_attempt_at = GREATEST(next_attempt_at, now() + :delaySeconds * interval '1 second')
            WHERE subject_id = :subjectId AND lease_token = :token
            """, nativeQuery = true)
    void rescheduleCreate(@Param("subjectId") UUID subjectId, @Param("token") UUID token,
            @Param("delaySeconds") int delaySeconds);

    @Query(value = """
            WITH verification AS (
                UPDATE jira_outbox
                SET empty_verification_count = empty_verification_count + 1,
                    lease_token = NULL, lease_until = NULL,
                    state = CASE WHEN empty_verification_count = 1 THEN 'READY' ELSE 'VERIFY' END,
                    next_attempt_at = CASE
                        WHEN empty_verification_count = 1
                            THEN now() + :delaySeconds * interval '1 second'
                        ELSE next_attempt_at
                    END
                WHERE subject_id = :subjectId AND lease_token = :token
                RETURNING state
            )
            SELECT EXISTS (SELECT 1 FROM verification WHERE state = 'READY')
            """, nativeQuery = true)
    boolean recordEmptyVerification(@Param("subjectId") UUID subjectId, @Param("token") UUID token,
            @Param("delaySeconds") int delaySeconds);

    @Modifying
    @Query(value = """
            UPDATE jira_outbox
            SET lease_token = NULL, lease_until = NULL,
                next_attempt_at = GREATEST(next_attempt_at, now() + :retryAfterSeconds * interval '1 second')
            WHERE subject_id = :subjectId AND lease_token = :token
            """, nativeQuery = true)
    void extendVerification(@Param("subjectId") UUID subjectId, @Param("token") UUID token,
            @Param("retryAfterSeconds") int retryAfterSeconds);

    record Claim(UUID subjectId, String title, boolean createIssue, long createAttempt, long verifyAttempt,
                 UUID leaseToken) {}
}
