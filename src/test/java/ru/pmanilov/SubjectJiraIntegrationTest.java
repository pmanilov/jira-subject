package ru.pmanilov;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import ru.pmanilov.jira.JiraClient;
import ru.pmanilov.jira.JiraOutboxRepository;
import ru.pmanilov.jira.JiraOutboxWorker;
import ru.pmanilov.jira.JiraSettings;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static ru.pmanilov.JiraMockServer.JSON;
import static ru.pmanilov.JiraMockServer.reply;
import static ru.pmanilov.TestDatabase.inTransaction;

@SpringBootTest(properties = {
        "jira.personal-access-token=test-pat", "jira.project-key=DEMO",
        "jira.issue-type-id=10001", "jira.request-timeout=30s", "jira.lease-duration=1m"
})
@AutoConfigureMockMvc
@Import(TestDatabase.Owned.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SubjectJiraIntegrationTest {

    private static final String CREATE_PATH = "/jira/rest/api/2/issue";
    private static final String SEARCH_PATH = "/jira/rest/api/2/search";
    private static final JiraMockServer JIRA = new JiraMockServer();

    @MockitoBean TaskScheduler taskScheduler;

    @Autowired MockMvc mvc;
    @PersistenceContext EntityManager entities;
    @Autowired PlatformTransactionManager transactions;
    @Autowired HikariDataSource dataSource;
    @Autowired JiraOutboxRepository outbox;
    @Autowired JiraOutboxWorker worker;
    @Autowired JiraClient jira;
    @Autowired JiraSettings settings;

    private final List<UUID> fixtures = new ArrayList<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("jira.base-url", () -> JIRA.baseUrl() + "/jira/");
    }

    @AfterEach
    void cleanFixtures() {
        TestDatabase.deleteSubjects(entities, transactions, fixtures);
        clearCooldown();
        JIRA.reset();
    }

    @AfterAll
    static void closeJira() {
        JIRA.close();
    }

    @Test
    void submitDoesNotCallJira() throws Exception {
        UUID submitted = create("Acme");
        submit(submitted).andExpect(jsonPath("$.jiraIssueKey").value(equalTo(null)));
        assertThat(row(submitted).state()).isEqualTo("READY");
        assertThat(JIRA.requests()).isEmpty();
    }

    @Test
    void outboxInsertFailureRollsBackHttpSubmit() throws Exception {
        UUID id = create("Rejected by the outbox");
        inTransaction(entities, transactions, session -> session.createNativeMutationQuery("""
                ALTER TABLE jira_outbox ADD CONSTRAINT reject_test_outbox_subject
                CHECK (subject_id <> '%s'::uuid) NOT VALID
                """.formatted(id)).executeUpdate());
        try {
            assertThatThrownBy(() -> mvc.perform(post("/subjects/{id}/submit", id)))
                    .rootCause().isInstanceOfSatisfying(PSQLException.class, failure ->
                            assertThat(failure.getServerErrorMessage().getConstraint())
                                    .isEqualTo("reject_test_outbox_subject"));

            assertSubject(id, "DRAFT", null);
            assertThat(outboxCount(id)).isZero();
        } finally {
            inTransaction(entities, transactions, session -> session.createNativeMutationQuery(
                    "ALTER TABLE jira_outbox DROP CONSTRAINT reject_test_outbox_subject").executeUpdate());
        }
        assertThat(JIRA.requests()).isEmpty();
    }

    @Test
    void rejectsInvalidInputAndUses404ForUnknownSubjects() throws Exception {
        for (String invalid : List.of("{}", "{\"title\":null}", "{\"title\":\"  \"}",
                JSON.writeValueAsString(Map.of("title", "X".repeat(121))))) {
            mvc.perform(post("/subjects").contentType(APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/subjects/not-a-uuid")).andExpect(status().isBadRequest());
        mvc.perform(post("/subjects/not-a-uuid/submit")).andExpect(status().isBadRequest());
        UUID missing = UUID.randomUUID();
        mvc.perform(get("/subjects/{id}", missing)).andExpect(status().isNotFound());
        mvc.perform(post("/subjects/{id}/submit", missing)).andExpect(status().isNotFound());
    }

    @Test
    void concurrentSubmitsEnqueueOnceAndALeasedCreateDoesNotBlockAnotherSubject() throws Exception {
        UUID first = create("First");
        UUID second = create("Second");
        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            var submitA = concurrent.submit(() -> { awaitRelease(start); return submit(first); });
            var submitB = concurrent.submit(() -> { awaitRelease(start); return submit(first); });
            start.countDown();
            submitA.get(5, SECONDS);
            submitB.get(5, SECONDS);
            assertThat(outboxCount(first)).isOne();

            CountDownLatch jiraReceivedFirst = new CountDownLatch(1);
            CountDownLatch answerFirst = new CountDownLatch(1);
            JIRA.use((request, exchange) -> {
                if (label(first).equals(request.json().at("/fields/labels/0").stringValue())) {
                    jiraReceivedFirst.countDown();
                    awaitRelease(answerFirst);
                    reply(exchange, 201, "{\"key\":\"DEMO-1\"}");
                } else {
                    reply(exchange, 201, "{\"key\":\"DEMO-2\"}");
                }
            });
            Instant beforeClaim = dbNow();
            var workerA = concurrent.submit(worker::processOne);
            try {
                assertThat(jiraReceivedFirst.await(5, SECONDS)).isTrue();
                assertThat(row(first).state()).isEqualTo("VERIFY");
                assertSubject(first, "SUBMITTED", null);
                assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
                makeDue(first);
                Row leased = row(first);
                assertThat(leased.leaseUntil()).isAfterOrEqualTo(beforeClaim.plus(settings.leaseDuration()));
                submit(second);
                // Первый Subject стоит раньше в очереди, но его ещё обрабатывает другой воркер.
                concurrent.submit(worker::processOne).get(5, SECONDS);
                assertSubject(second, "SUBMITTED", "DEMO-2");
                assertThat(row(first)).isEqualTo(leased);
            } finally {
                answerFirst.countDown();
            }
            workerA.get(5, SECONDS);
        }
        assertThat(row(first).leaseUntil()).isNull();
        submit(first).andExpect(jsonPath("$.jiraIssueKey").value("DEMO-1"));
        worker.processOne();
        assertThat(JIRA.requests()).allSatisfy(call -> assertThat(call.path()).isEqualTo(CREATE_PATH))
                .extracting(call -> call.json().at("/fields/labels/0").stringValue())
                .containsExactly(label(first), label(second));
        assertSubject(first, "SUBMITTED", "DEMO-1");
    }

    @Test
    void expiredCreateIsVerifiedAndThePreviousWorkerCannotOverwriteTheNewClaim() throws Exception {
        UUID id = enqueue("Expired lease");
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch answerCreate = new CountDownLatch(1);
        CountDownLatch searching = new CountDownLatch(1);
        CountDownLatch answerSearch = new CountDownLatch(1);
        JIRA.use((request, exchange) -> {
            if (request.path().equals(CREATE_PATH)) {
                creating.countDown();
                awaitRelease(answerCreate);
                reply(exchange, 201, "{\"key\":\"DEMO-1\"}");
            } else {
                searching.countDown();
                awaitRelease(answerSearch);
                reply(exchange, 200, searchResult(1, "DEMO-2"));
            }
        });

        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = concurrent.submit(worker::processOne);
            try {
                assertThat(creating.await(5, SECONDS)).isTrue();
                UUID oldToken = row(id).leaseToken();
                expireLease(id);
                makeDue(id);
                var successor = concurrent.submit(worker::processOne);
                assertThat(searching.await(5, SECONDS)).isTrue();
                Row claimed = row(id);
                assertThat(claimed.leaseToken()).isNotNull().isNotEqualTo(oldToken);
                assertThat(claimed.createAttempt()).isOne();
                answerCreate.countDown();
                old.get(5, SECONDS);
                assertThat(row(id)).isEqualTo(claimed);
                assertSubject(id, "SUBMITTED", null);
                answerSearch.countDown();
                successor.get(5, SECONDS);
            } finally {
                answerCreate.countDown();
                answerSearch.countDown();
            }
        }

        assertDelivered(id, "DEMO-2");
        assertThat(row(id).leaseUntil()).isNull();
        assertRequestPaths(CREATE_PATH, SEARCH_PATH);
    }

    @ParameterizedTest(name = "search={0}, reclaimed={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void expiredClaimCannotDispatch(boolean search, boolean reclaimed) throws Exception {
        UUID id = enqueue("Expired lease before dispatch");
        if (search) {
            abandonCreate(id);
            makeDue(id);
        }
        var stale = outbox.claimDue(settings.leaseDuration().toMillis());
        expireLease(id);
        if (reclaimed) {
            makeDue(id);
            var successor = outbox.claimDue(settings.leaseDuration().toMillis());
            assertThat(successor.leaseToken()).isNotEqualTo(stale.leaseToken());
        }
        Row before = row(id);
        var paused = mock(JiraOutboxRepository.class, delegatesTo(outbox));
        doReturn(stale).when(paused).claimDue(anyLong());

        new JiraOutboxWorker(paused, jira, settings).processOne();

        assertThat(JIRA.requests()).isEmpty();
        Row pending = row(id);
        boolean verifyNext = search || reclaimed;
        assertThat(pending.state()).isEqualTo(verifyNext ? "VERIFY" : "READY");
        if (reclaimed) {
            assertThat(pending).isEqualTo(before);
            expireLease(id);
        } else {
            assertThat(pending.leaseToken()).isNull();
        }

        JIRA.use((request, exchange) -> reply(exchange, verifyNext ? 200 : 201,
                verifyNext ? searchResult(1, "DEMO-3") : "{\"key\":\"DEMO-3\"}"));
        tickDue(id);
        assertDelivered(id, "DEMO-3");
        assertRequestPaths(verifyNext ? SEARCH_PATH : CREATE_PATH);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cooldownAfterClaimDefersDispatch(boolean search) throws Exception {
        UUID id = enqueue("Cooldown before dispatch");
        if (search) {
            abandonCreate(id);
            makeDue(id);
        }
        JiraOutboxRepository paused = mock(JiraOutboxRepository.class, delegatesTo(outbox));
        doAnswer(call -> {
            var claim = outbox.claimDue(call.getArgument(0, Long.class));
            outbox.extendCooldown(120);
            return claim;
        }).when(paused).claimDue(anyLong());
        JIRA.use((request, exchange) -> reply(exchange, search ? 200 : 201,
                search ? searchResult(1, "DEMO-3") : "{\"key\":\"DEMO-3\"}"));

        new JiraOutboxWorker(paused, jira, settings).processOne();
        assertThat(JIRA.requests()).isEmpty();
        Row pending = row(id);
        assertThat(pending.state()).isEqualTo(search ? "VERIFY" : "READY");
        assertThat(pending.leaseToken()).isNull();

        clearCooldown();
        tickDue(id);
        assertDelivered(id, "DEMO-3");
        assertRequestPaths(search ? SEARCH_PATH : CREATE_PATH);
    }

    @Test
    void skipsLockedCandidateAndDeliversTheNextSubject() throws Exception {
        UUID first = enqueue("Locked subject");
        UUID second = enqueue("Available subject");
        makeDue(first);
        JIRA.use((request, exchange) -> reply(exchange, 201, "{\"key\":\"DEMO-2\"}"));

        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            inTransaction(entities, transactions, session -> {
                session.createNativeQuery("""
                        SELECT subject_id FROM jira_outbox WHERE subject_id = :id FOR UPDATE
                        """, UUID.class).setParameter("id", first).getSingleResult();
                assertThat(concurrent.submit(worker::processOne)).succeedsWithin(Duration.ofSeconds(5));
                return null;
            });
        }

        assertSubject(first, "SUBMITTED", null);
        assertDelivered(second, "DEMO-2");
        assertThat(JIRA.requests()).singleElement().satisfies(call ->
                assertThat(call.json().at("/fields/labels/0").stringValue()).isEqualTo(label(second)));
    }

    @Test
    void aLeaseThatExpiresWhileRenewalWaitsForTheRowLockIsNotRenewed() throws Exception {
        UUID id = enqueue("Lease renewal blocked on row lock");
        var claim = outbox.claimDue(3000);
        assertThat(claim.subjectId()).isEqualTo(id);

        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            var renewal = inTransaction(entities, transactions, session -> {
                session.createNativeQuery("SELECT subject_id FROM jira_outbox WHERE subject_id = :id FOR UPDATE", UUID.class)
                        .setParameter("id", id)
                        .getSingleResult();
                var waiting = concurrent.submit(() -> outbox.renewCreateLease(id, claim.leaseToken(), 100));
                await().pollInSameThread().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(5))
                        .until(() -> session.createNativeQuery("""
                                SELECT EXISTS (
                                    SELECT 1 FROM pg_locks waiting
                                    JOIN pg_locks holding USING (locktype, transactionid)
                                    WHERE holding.pid = pg_backend_pid() AND holding.granted AND NOT waiting.granted
                                )
                                """, Boolean.class).getSingleResult());
                session.createNativeQuery("""
                        SELECT pg_sleep(GREATEST(0, EXTRACT(EPOCH FROM (lease_until - clock_timestamp()))))::text
                        FROM jira_outbox WHERE subject_id = :id
                        """, String.class).setParameter("id", id).getSingleResult();
                return waiting;
            });
            assertThat(renewal.get(5, SECONDS)).isFalse();
        }
    }

    @Test
    void keepsTheMultilineTitleVerbatimButSendsASingleLineJiraSummary() throws Exception {
        String title = "Acme \uD83D\uDE80\r\nNorth\nDivision\rTeam";
        UUID id = enqueue(title);
        JIRA.use((request, exchange) -> reply(exchange, 201, "{\"key\":\"DEMO-12\"}"));

        worker.processOne();

        mvc.perform(get("/subjects/{id}", id)).andExpect(jsonPath("$.title").value(title));
        assertDelivered(id, "DEMO-12");
        assertThat(JIRA.requests()).singleElement().satisfies(call ->
                assertThat(call.json().at("/fields/summary").stringValue())
                        .isEqualTo("Review subject: Acme \uD83D\uDE80 North Division Team"));
    }

    @Test
    void connectionRefusalCanBeRetriedWithoutVerification() throws Exception {
        UUID id = enqueue("Unavailable Jira");
        try (Socket nonListener = new Socket()) {
            nonListener.bind(new InetSocketAddress("127.0.0.1", 0));
            var offline = jiraSettingsAt(nonListener.getLocalPort(), settings.requestTimeout());
            try (var client = new JiraClient(offline, JSON)) {
                Instant before = dbNow();
                new JiraOutboxWorker(outbox, client, offline).processOne();
                Row rejected = row(id);
                assertThat(rejected.state()).isEqualTo("READY");
                assertThat(rejected.createAttempt()).isOne();
                assertThat(rejected.nextAttemptAt()).isAfterOrEqualTo(before.plusSeconds(5));
                assertSubject(id, "SUBMITTED", null);
            }
        }
        JIRA.use((request, exchange) -> reply(exchange, 201, "{\"key\":\"DEMO-3\"}"));
        tickDue(id);
        assertSubject(id, "SUBMITTED", "DEMO-3");
        assertRequestPaths(CREATE_PATH);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateRateLimitHonorsRetryAfterWithoutAnotherRequest(boolean search) throws Exception {
        UUID id = enqueue("Rate limited");
        if (search) {
            abandonCreate(id);
            JIRA.use((request, exchange) -> reply(exchange, 200, searchResult(0)));
            tickDue(id);
            assertThat(row(id).state()).isEqualTo("VERIFY");
        }

        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        JIRA.use((request, exchange) -> {
            if (first.getAndSet(false)) {
                received.countDown();
                awaitRelease(answer);
                exchange.getResponseHeaders().set("Retry-After", "120");
                reply(exchange, 429, "{}");
            } else if (request.path().equals(SEARCH_PATH)) {
                reply(exchange, 200, searchResult(1, "DEMO-4"));
            } else {
                reply(exchange, 201, "{\"key\":\"DEMO-4\"}");
            }
        });
        Instant before;
        Row locked;
        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            makeDue(id);
            var slow = concurrent.submit(worker::processOne);
            try {
                assertThat(received.await(5, SECONDS)).isTrue();
                makeDue(id);
                locked = row(id);
                concurrent.submit(worker::processOne).get(5, SECONDS);
                if (search) {
                    assertRequestPaths(SEARCH_PATH, SEARCH_PATH);
                } else {
                    assertRequestPaths(CREATE_PATH);
                }
                assertThat(row(id)).isEqualTo(locked);
                before = dbNow();
            } finally {
                answer.countDown();
            }
            slow.get(5, SECONDS);
        }

        Row limited = row(id);
        assertThat(limited.state()).isEqualTo(search ? "VERIFY" : "READY");
        if (search) {
            assertThat(limited.verifyAttempt()).isEqualTo(locked.verifyAttempt());
        }
        assertThat(limited.nextAttemptAt()).isAfterOrEqualTo(before.plusSeconds(120));
        assertThat(cooldownUntil()).isBetween(before.plusSeconds(120), dbNow().plusSeconds(120));

        UUID next = enqueue("Another create");
        makeDue(id);
        makeDue(next);
        worker.processOne();
        assertThat(row(next).createAttempt()).isZero();
        if (search) {
            assertRequestPaths(SEARCH_PATH, SEARCH_PATH);
        } else {
            assertRequestPaths(CREATE_PATH);
        }

        makeNotDue(next);
        clearCooldown();
        tickDue(id);
        assertDelivered(id, "DEMO-4");
        makeDue(next);
        worker.processOne();
        assertDelivered(next, "DEMO-4");
        if (search) {
            assertRequestPaths(SEARCH_PATH, SEARCH_PATH, SEARCH_PATH, CREATE_PATH);
        } else {
            assertRequestPaths(CREATE_PATH, CREATE_PATH, CREATE_PATH);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleRateLimitPausesOtherSubjectsWithoutChangingTheNewLease(boolean search) throws Exception {
        UUID id = enqueue("Rate limited after takeover");
        if (search) {
            abandonCreate(id);
            makeDue(id);
        }
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        JIRA.use((request, exchange) -> {
            received.countDown();
            awaitRelease(answer);
            exchange.getResponseHeaders().set("Retry-After", "120");
            reply(exchange, 429, "{}");
        });

        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            var oldWorker = concurrent.submit(worker::processOne);
            try {
                assertThat(received.await(5, SECONDS)).isTrue();
                UUID oldToken = row(id).leaseToken();
                expireLease(id);
                makeDue(id);
                var successor = outbox.claimDue(settings.leaseDuration().toMillis());
                assertThat(successor.subjectId()).isEqualTo(id);
                assertThat(successor.leaseToken()).isNotEqualTo(oldToken);
                Row newLease = row(id);
                UUID other = enqueue("Waiting for Jira");

                Instant before = dbNow();
                answer.countDown();
                oldWorker.get(5, SECONDS);

                assertThat(row(id)).isEqualTo(newLease);
                assertThat(cooldownUntil()).isBetween(before.plusSeconds(120), dbNow().plusSeconds(120));
                worker.processOne();
                assertThat(row(other).createAttempt()).isZero();
                assertRequestPaths(search ? SEARCH_PATH : CREATE_PATH);
            } finally {
                answer.countDown();
            }
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"later", "-120"})
    void unusableRetryAfterLeavesTheExponentialBackoff(String header) throws Exception {
        UUID id = enqueue("Unusable Retry-After");
        JIRA.use((request, exchange) -> {
            if (header != null) {
                exchange.getResponseHeaders().set("Retry-After", header);
            }
            reply(exchange, 429, "{}");
        });
        var delays = header == null ? List.of(5, 10, 20, 40, 80, 160, 300, 300) : List.of(5);
        for (int delay : delays) {
            makeDue(id);
            Instant before = dbNow();
            worker.processOne();
            Row rejected = row(id);
            assertThat(rejected.state()).isEqualTo("READY");
            assertThat(rejected.nextAttemptAt()).isBetween(before.plusSeconds(delay), dbNow().plusSeconds(delay));
        }
        assertThat(JIRA.requests()).hasSize(delays.size())
                .allSatisfy(call -> assertThat(call.path()).isEqualTo(CREATE_PATH));
    }

    @Test
    void lostCreateResponseReconcilesByLabelWithoutRepeatingPost() throws Exception {
        UUID id = enqueue("Lost create response");
        AtomicBoolean created = new AtomicBoolean();
        AtomicInteger searches = new AtomicInteger();
        JIRA.use((request, exchange) -> {
            if (request.path().equals(CREATE_PATH)) {
                created.set(true);
                // Jira создала задачу, но оборвала соединение, не отправив ответ.
            } else if (request.path().equals(SEARCH_PATH)) {
                boolean indexed = created.get() && searches.getAndIncrement() > 0;
                reply(exchange, 200, indexed ? searchResult(1, "DEMO-6") : searchResult(0));
            } else {
                reply(exchange, 404, "{}");
            }
        });
        worker.processOne();
        assertThat(row(id).state()).isEqualTo("VERIFY");
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("VERIFY");
        assertSubject(id, "SUBMITTED", null);
        tickDue(id);
        assertDelivered(id, "DEMO-6");

        assertRequestPaths(CREATE_PATH, SEARCH_PATH, SEARCH_PATH);
        assertThat(JIRA.requests()).allSatisfy(call -> {
            assertThat(call.method()).isEqualTo("POST");
            assertThat(call.headers().getFirst("Authorization")).isEqualTo("Bearer test-pat");
            assertThat(call.headers().getFirst("Content-Type")).startsWith("application/json");
        });
        assertThat(JIRA.requests().getFirst().json()).isEqualTo(JSON.readTree("""
                {"fields":{"project":{"key":"DEMO"},"issuetype":{"id":"10001"},
                    "summary":"Review subject: Lost create response","labels":["%s"]}}
                """.formatted(label(id))));
        assertThat(JIRA.requests().subList(1, 3)).allSatisfy(search ->
                assertThat(search.json()).isEqualTo(JSON.readTree("""
                        {"jql":"labels = \\"%s\\" ORDER BY id ASC","fields":["labels"],"maxResults":1}
                        """.formatted(label(id)))));
    }

    @Test
    void requestTimeoutWithAnUnindexedIssueCanDeliverADuplicateRatherThanLoseTheSubject() throws Exception {
        UUID id = enqueue("Request timeout");
        AtomicInteger createdIssues = new AtomicInteger();
        JIRA.use((request, exchange) -> {
            if (request.path().equals(CREATE_PATH)) {
                int issue = createdIssues.incrementAndGet();
                if (issue == 1) {
                    byte[] response = "{\"key\":\"DEMO-1\"}".getBytes(UTF_8);
                    exchange.sendResponseHeaders(201, response.length);
                    var body = exchange.getResponseBody();
                    // Каждый байт приходит раньше таймаута, полный ключ — позже.
                    for (byte b : response) {
                        body.write(b);
                        body.flush();
                        Thread.sleep(100);
                    }
                } else {
                    reply(exchange, 201, "{\"key\":\"DEMO-%d\"}".formatted(issue));
                }
            } else {
                reply(exchange, 200, searchResult(0));
            }
        });
        JiraSettings shortRequest = new JiraSettings(settings.baseUrl(), settings.personalAccessToken(), settings.projectKey(),
                settings.issueTypeId(), settings.connectTimeout(), Duration.ofMillis(750),
                settings.leaseDuration());
        try (JiraClient client = new JiraClient(shortRequest, JSON)) {
            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> new JiraOutboxWorker(outbox, client, shortRequest).processOne());
            assertThat(row(id).state()).isEqualTo("VERIFY");
            assertRequestPaths(CREATE_PATH);
        }
        retryAfterVerification(id);
        assertDelivered(id, "DEMO-2");
        assertThat(createdIssues.get()).isEqualTo(2);
        assertRequestPaths(CREATE_PATH, SEARCH_PATH, SEARCH_PATH, CREATE_PATH);
    }

    @Test
    void onlyCompletedEmptySearchesCountTowardAnotherCreate() throws Exception {
        UUID id = enqueue("Abandoned claim");
        abandonCreate(id);
        assertThat(JIRA.requests()).isEmpty();
        JIRA.use((request, exchange) -> reply(exchange, 503, "{}"));
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("VERIFY");
        assertThat(row(id).emptyVerificationCount()).isZero();

        JIRA.use((request, exchange) -> reply(exchange, 200, "{\"startAt\":0,\"maxResults\":1,\"issues\":[]}"));
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("VERIFY");
        assertThat(row(id).emptyVerificationCount()).isOne();
        assertSubject(id, "SUBMITTED", null);

        makeDue(id);
        var abandoned = outbox.claimDue(settings.leaseDuration().toMillis());
        assertThat(abandoned.subjectId()).isEqualTo(id);
        assertThat(abandoned.createIssue()).isFalse();
        assertThat(row(id).state()).isEqualTo("VERIFY");
        assertThat(row(id).emptyVerificationCount()).isOne();
        assertThat(row(id).leaseUntil()).isAfter(dbNow());
        tickDue(id);
        assertRequestPaths(SEARCH_PATH, SEARCH_PATH);

        JIRA.use((request, exchange) -> {
            if (request.path().equals(SEARCH_PATH)) {
                reply(exchange, 200, "{\"startAt\":0,\"issues\":[]}");
            } else {
                reply(exchange, 201, "{\"key\":\"DEMO-10\"}");
            }
        });
        expireLease(id);
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("READY");
        assertThat(row(id).emptyVerificationCount()).isEqualTo(2);
        worker.processOne();
        assertRequestPaths(SEARCH_PATH, SEARCH_PATH, SEARCH_PATH);
        tickDue(id);
        assertDelivered(id, "DEMO-10");
        assertThat(row(id).emptyVerificationCount()).isZero();
        assertRequestPaths(SEARCH_PATH, SEARCH_PATH, SEARCH_PATH, CREATE_PATH);
    }

    @Test
    void invalid201AndSearchFailureKeepVerifyUntilACompleteSearchFindsOneKey() throws Exception {
        UUID id = enqueue("Invalid create response");
        JIRA.use((request, exchange) -> reply(exchange, 201, "{\"key\":\" \"}"));
        worker.processOne();
        assertThat(row(id).state()).isEqualTo("VERIFY");
        JIRA.use((request, exchange) -> reply(exchange, 500, "{}"));
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("VERIFY");
        assertSubject(id, "SUBMITTED", null);
        JIRA.use((request, exchange) -> reply(exchange, 200, searchResult(1, "DEMO-9")));
        tickDue(id);
        assertDelivered(id, "DEMO-9");
        assertRequestPaths(CREATE_PATH, SEARCH_PATH, SEARCH_PATH);
    }

    private UUID create(String title) throws Exception {
        var response = mvc.perform(post("/subjects").contentType(APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("title", title))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value(title))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.jiraIssueKey").value(equalTo(null)));
        UUID id = UUID.fromString(JSON.readTree(response.andReturn().getResponse().getContentAsString()).get("id").stringValue());
        fixtures.add(id);
        response.andExpect(header().string("Location", "/subjects/" + id));
        return id;
    }

    private UUID enqueue(String title) throws Exception {
        UUID id = create(title);
        submit(id);
        return id;
    }

    private ResultActions submit(UUID id) throws Exception {
        return mvc.perform(post("/subjects/{id}/submit", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"));
    }

    private void assertSubject(UUID id, String state, String key) throws Exception {
        mvc.perform(get("/subjects/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(state))
                .andExpect(jsonPath("$.jiraIssueKey").value(equalTo(key)));
    }

    private void assertDelivered(UUID id, String key) throws Exception {
        assertSubject(id, "SUBMITTED", key);
        Row delivered = row(id);
        assertThat(delivered.state()).isEqualTo("DELIVERED");
        assertThat(delivered.nextAttemptAt()).isNull();
    }

    private static void assertRequestPaths(String... paths) {
        assertThat(JIRA.requests()).extracting(JiraMockServer.Request::path).containsExactly(paths);
    }

    private void retryAfterVerification(UUID id) throws Exception {
        tickDue(id);
        assertThat(row(id).state()).isEqualTo("VERIFY");
        Instant before = dbNow();
        tickDue(id);
        Row pending = row(id);
        assertThat(pending.state()).isEqualTo("READY");
        assertThat(pending.nextAttemptAt()).isAfterOrEqualTo(before.plusSeconds(5));
        worker.processOne();
        assertSubject(id, "SUBMITTED", null);
        tickDue(id);
    }

    private void abandonCreate(UUID id) {
        var abandoned = outbox.claimDue(settings.leaseDuration().toMillis());
        assertThat(abandoned.subjectId()).isEqualTo(id);
        assertThat(abandoned.createIssue()).isTrue();
        assertThat(row(id).state()).isEqualTo("VERIFY");
        expireLease(id);
    }

    private static void awaitRelease(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(8, SECONDS)) {
            throw new AssertionError("latch did not get released");
        }
    }

    private int outboxCount(UUID id) {
        return inTransaction(entities, transactions, session -> session.createSelectionQuery("""
                select count(o) from JiraOutboxEntry o where o.subjectId = :id
                """, Long.class)
                .setParameter("id", id)
                .getSingleResult()).intValue();
    }

    private Row row(UUID id) {
        return inTransaction(entities, transactions, session -> {
            Object[] result = session.createNativeQuery("""
                    SELECT state, create_attempt, verify_attempt, next_attempt_at, lease_token, lease_until,
                           empty_verification_count
                    FROM jira_outbox WHERE subject_id = :id
                    """, Object[].class)
                    .addScalar("state", String.class)
                    .addScalar("create_attempt", Long.class)
                    .addScalar("verify_attempt", Long.class)
                    .addScalar("next_attempt_at", OffsetDateTime.class)
                    .addScalar("lease_token", UUID.class)
                    .addScalar("lease_until", OffsetDateTime.class)
                    .addScalar("empty_verification_count", Integer.class)
                    .setParameter("id", id)
                    .getSingleResult();
            return new Row((String) result[0], (Long) result[1], (Long) result[2], instant(result[3]),
                    (UUID) result[4], instant(result[5]), (Integer) result[6]);
        });
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((OffsetDateTime) value).toInstant();
    }

    private Instant dbNow() {
        return inTransaction(entities, transactions, session ->
                session.createNativeQuery("SELECT now() AS db_now", OffsetDateTime.class)
                        .addScalar("db_now", OffsetDateTime.class)
                        .getSingleResult()).toInstant();
    }

    private Instant cooldownUntil() {
        return inTransaction(entities, transactions, session ->
                session.createNativeQuery("SELECT not_before FROM jira_outbox_cooldown WHERE singleton",
                        OffsetDateTime.class).getSingleResult().toInstant());
    }

    private void makeDue(UUID id) {
        inTransaction(entities, transactions, session -> session.createNativeMutationQuery("""
                UPDATE jira_outbox SET next_attempt_at = now() - interval '1 minute'
                WHERE subject_id = :id AND state IN ('READY', 'VERIFY')
                """)
                .setParameter("id", id)
                .executeUpdate());
    }

    private void makeNotDue(UUID id) {
        inTransaction(entities, transactions, session -> session.createNativeMutationQuery("""
                UPDATE jira_outbox SET next_attempt_at = now() + interval '1 hour'
                WHERE subject_id = :id AND state IN ('READY', 'VERIFY')
                """)
                .setParameter("id", id)
                .executeUpdate());
    }

    private void expireLease(UUID id) {
        inTransaction(entities, transactions, session -> session.createNativeMutationQuery("""
                UPDATE jira_outbox SET lease_until = now() - interval '1 second'
                WHERE subject_id = :id AND lease_token IS NOT NULL
                """)
                .setParameter("id", id)
                .executeUpdate());
    }

    private void clearCooldown() {
        inTransaction(entities, transactions, session -> session.createNativeMutationQuery(
                "UPDATE jira_outbox_cooldown SET not_before = '-infinity' WHERE singleton").executeUpdate());
    }

    private void tickDue(UUID id) {
        makeDue(id);
        worker.processOne();
    }

    private JiraSettings jiraSettingsAt(int port, Duration requestTimeout) {
        return new JiraSettings(URI.create("http://127.0.0.1:" + port + "/jira/"),
                settings.personalAccessToken(), settings.projectKey(), settings.issueTypeId(),
                settings.connectTimeout(), requestTimeout, settings.leaseDuration());
    }

    private static String label(UUID id) {
        return "subject-review-" + id;
    }

    private static String searchResult(int total, String... keys) {
        return JSON.writeValueAsString(Map.of("startAt", 0, "total", total,
                "issues", Arrays.stream(keys).map(key -> Map.of("key", key)).toList()));
    }

    private record Row(String state, long createAttempt, long verifyAttempt, Instant nextAttemptAt, UUID leaseToken,
                       Instant leaseUntil, int emptyVerificationCount) {}
}
