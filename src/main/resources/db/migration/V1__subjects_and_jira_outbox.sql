CREATE TABLE subjects (
    id uuid PRIMARY KEY,
    title text NOT NULL,
    status text NOT NULL CHECK (status IN ('DRAFT', 'SUBMITTED'))
);

CREATE TABLE jira_outbox (
    subject_id uuid PRIMARY KEY REFERENCES subjects(id),
    state text NOT NULL DEFAULT 'READY' CHECK (state IN ('READY', 'VERIFY', 'DELIVERED')),
    create_attempt bigint NOT NULL DEFAULT 0,
    verify_attempt bigint NOT NULL DEFAULT 0,
    empty_verification_count integer NOT NULL DEFAULT 0 CHECK (empty_verification_count BETWEEN 0 AND 2),
    next_attempt_at timestamptz DEFAULT now(),
    jira_issue_key text,
    lease_token uuid,
    lease_until timestamptz,
    CONSTRAINT jira_outbox_issue_key_check CHECK ((state = 'DELIVERED') = (jira_issue_key IS NOT NULL)),
    CONSTRAINT jira_outbox_next_attempt_check CHECK ((state IN ('READY', 'VERIFY')) = (next_attempt_at IS NOT NULL)),
    CONSTRAINT jira_outbox_lease_check CHECK (
        (lease_token IS NULL) = (lease_until IS NULL)
        AND (lease_token IS NULL OR state = 'VERIFY')
    )
);

CREATE INDEX jira_outbox_due ON jira_outbox (next_attempt_at, subject_id)
    WHERE state IN ('READY', 'VERIFY');

CREATE TABLE jira_outbox_cooldown (
    singleton boolean PRIMARY KEY CHECK (singleton),
    not_before timestamptz NOT NULL
);

INSERT INTO jira_outbox_cooldown (singleton, not_before) VALUES (TRUE, '-infinity');
