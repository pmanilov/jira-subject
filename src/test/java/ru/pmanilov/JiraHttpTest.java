package ru.pmanilov;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import ru.pmanilov.jira.JiraClient;
import ru.pmanilov.jira.JiraSettings;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static ru.pmanilov.JiraMockServer.JSON;
import static ru.pmanilov.JiraMockServer.reply;

class JiraHttpTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final Duration LEASE = Duration.ofMinutes(1);

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 429})
    void truncatedErrorBodyDoesNotHideTheCreateRejection(int status) {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) -> {
                exchange.getResponseHeaders().set("Connection", "close");
                if (status == 429) {
                    exchange.getResponseHeaders().set("Retry-After", "17");
                }
                exchange.sendResponseHeaders(status, 100);
                exchange.getResponseBody().write('{');
            });

            assertThat(client.createIssue(UUID.randomUUID(), "Example"))
                    .isInstanceOfSatisfying(JiraClient.Rejected.class, rejection -> {
                        assertThat(rejection.reason()).startsWith("HTTP " + status);
                        assertThat(rejection.retryAfterSeconds()).isEqualTo(status == 429 ? 17 : 0);
                    });
        }
    }

    @Test
    void includesBoundedJiraErrorBodyInCreateRejection() {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            String detail = "{\"errorMessages\":[\"field required\"]}";
            jira.use((request, exchange) -> reply(exchange, 400, detail));
            assertThat(client.createIssue(UUID.randomUUID(), "Example"))
                    .isEqualTo(new JiraClient.Rejected("HTTP 400: " + detail, 0));

            jira.use((request, exchange) -> reply(exchange, 400,
                    "{\"errorMessages\":[\"" + "x".repeat(2000) + "\"]}"));
            String prefix = "HTTP 400: ";
            assertThat(client.createIssue(UUID.randomUUID(), "Example"))
                    .isInstanceOfSatisfying(JiraClient.Rejected.class, rejection -> {
                        assertThat(rejection.reason()).startsWith(prefix + "{");
                        assertThat(rejection.reason().length()).isLessThanOrEqualTo(prefix.length() + 512);
                    });
        }
    }

    @Test
    void includesJiraErrorBodyInSearchFailure() {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            String detail = "{\"errorMessages\":[\"bad JQL\"]}";
            jira.use((request, exchange) -> reply(exchange, 400, detail));

            assertThatThrownBy(() -> client.findIssueKey(UUID.randomUUID()))
                    .isInstanceOfSatisfying(JiraClient.JiraRequestException.class, failure -> {
                        assertThat(failure.getMessage()).isEqualTo("HTTP 400: " + detail);
                        assertThat(failure.retryAfterSeconds()).isZero();
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rateLimitReturnsRetryAfterWithoutWaitingForTheBody(boolean compressed) {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, Duration.ofSeconds(4)), JSON)) {
            var release = new CountDownLatch(1);
            jira.use((request, exchange) -> {
                exchange.getResponseHeaders().set("Retry-After", "17");
                if (compressed) {
                    exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                }
                exchange.sendResponseHeaders(429, 0);
                if (compressed) {
                    exchange.getResponseBody().write(new byte[]{0x1f, (byte) 0x8b});
                } else {
                    exchange.getResponseBody().write('{');
                }
                exchange.getResponseBody().flush();
                release.await(5, SECONDS);
            });
            try {
                assertTimeoutPreemptively(TIMEOUT, () -> {
                    UUID id = UUID.randomUUID();
                    assertThat(client.createIssue(id, "Example"))
                            .isEqualTo(new JiraClient.Rejected("HTTP 429", 17));
                    assertThatThrownBy(() -> client.findIssueKey(id))
                            .isInstanceOfSatisfying(JiraClient.JiraRequestException.class,
                                    failure -> assertThat(failure.retryAfterSeconds()).isEqualTo(17));
                });
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{", "{\"issues\":[]}", "{\"startAt\":0}", "{\"startAt\":0,\"maxResults\":0,\"issues\":[]}",
            "{\"startAt\":0,\"total\":-2,\"issues\":[]}",
            "{\"startAt\":0,\"total\":\"2\",\"issues\":[]}", "{\"startAt\":0,\"total\":2,\"issues\":[]}",
            "{\"startAt\":0,\"total\":1,\"issues\":[]}",
            "{\"startAt\":1,\"total\":1,\"issues\":[{\"key\":\"DEMO-8\"}]}",
            "{\"startAt\":0,\"total\":0,\"issues\":[{\"key\":\"DEMO-8\"}]}",
            "{\"startAt\":0,\"total\":null,\"issues\":[{\"key\":\"DEMO-8\"}]}",
            "{\"startAt\":0,\"total\":1,\"total\":0,\"issues\":[]}",
            "{\"startAt\":0,\"total\":2,\"issues\":[{\"key\":\"DEMO-8\"}]} {}",
            "{\"startAt\":0,\"total\":2,\"issues\":[{\"key\":\"DEMO-8\"},{\"key\":\"DEMO-9\"}]}"
    })
    void rejectsMalformedOrInconsistentSearchResponses(String body) {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) -> reply(exchange, 200, body));

            assertThatThrownBy(() -> client.findIssueKey(UUID.randomUUID()))
                    .isInstanceOf(JiraClient.JiraRequestException.class)
                    .hasMessage("invalid search response");
            assertThat(jira.requests()).hasSize(1);
        }
    }

    @Test
    void acceptsAValidHitWithoutTotal() {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) -> reply(exchange, 200, "{\"startAt\":0,\"issues\":[{\"key\":\"DEMO-8\"}]}"));

            assertThat(client.findIssueKey(UUID.randomUUID())).contains("DEMO-8");
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void returnsFirstKeyAndWarnsWhenJiraReportsDuplicates(CapturedOutput output) {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) ->
                    reply(exchange, 200, "{\"startAt\":0,\"total\":2,\"issues\":[{\"key\":\"DEMO-7\"}]}"));

            UUID id = UUID.randomUUID();
            assertThat(client.findIssueKey(id)).contains("DEMO-7");
            assertThat(output.getAll().lines()).anySatisfy(line ->
                    assertThat(line).contains("WARN", "subjectId=" + id, "key=DEMO-7", "total=2"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 503})
    void treatsUnrecognizedCreateStatusAsUncertain(int status) {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) -> {
                exchange.getResponseHeaders().set("Location", jira.baseUrl() + "/moved");
                reply(exchange, status, "{}");
            });

            assertThat(client.createIssue(UUID.randomUUID(), "Example"))
                    .isEqualTo(new JiraClient.Uncertain("HTTP " + status + ": {}"));
        }
    }

    @Test
    void doesNotTrustAnAmbiguousCreateKey() {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            jira.use((request, exchange) -> reply(exchange, 201, "{\"key\":\"DEMO-8\",\"key\":\"DEMO-9\"}"));

            assertThat(client.createIssue(UUID.randomUUID(), "Example"))
                    .isInstanceOf(JiraClient.Uncertain.class);
        }
    }

    @Test
    void rejectsNonIssueKeysInBothCreateAndSearchResponses() {
        try (var jira = new JiraMockServer();
             var client = new JiraClient(settings(URI.create(jira.baseUrl()), TIMEOUT, TIMEOUT), JSON)) {
            UUID id = UUID.randomUUID();
            jira.use((request, exchange) -> reply(exchange, 201, "{\"key\":\"not-a-jira-key\"}"));
            assertThat(client.createIssue(id, "Example"))
                    .isInstanceOf(JiraClient.Uncertain.class);

            jira.use((request, exchange) ->
                    reply(exchange, 200, "{\"startAt\":0,\"total\":1,\"issues\":[{\"key\":\"not-a-jira-key\"}]}"));
            assertThatThrownBy(() -> client.findIssueKey(id))
                    .isInstanceOf(JiraClient.JiraRequestException.class).hasMessage("invalid search key");

            jira.use((request, exchange) ->
                    reply(exchange, 200, "{\"startAt\":0,\"total\":2,\"issues\":[{\"key\":42}]}"));
            assertThatThrownBy(() -> client.findIssueKey(id))
                    .isInstanceOf(JiraClient.JiraRequestException.class).hasMessage("invalid search key");

            jira.use((request, exchange) ->
                    reply(exchange, 200, "{\"startAt\":0,\"total\":1,\"issues\":[{\"key\":\"R2_D2-1\"}]}"));
            assertThat(client.findIssueKey(id)).contains("R2_D2-1");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 65536})
    void rejectsPortsOutsideTheTcpEndpointRange(int port) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> settings(URI.create("http://localhost:" + port), TIMEOUT, TIMEOUT))
                .withMessageContaining("jira.base-url");
    }

    @ParameterizedTest
    @ValueSource(strings = {"connect-timeout", "request-timeout"})
    void rejectsHttpTimeoutsThatWouldRoundDownToZero(String property) {
        Duration tooShort = Duration.ofNanos(999_999);
        Duration connect = property.equals("connect-timeout") ? tooShort : TIMEOUT;
        Duration request = property.equals("request-timeout") ? tooShort : TIMEOUT;

        assertThatIllegalArgumentException()
                .isThrownBy(() -> settings(URI.create("http://localhost"), connect, request))
                .withMessageContaining("jira." + property);
    }

    @Test
    void requestTimeoutMustBeShorterThanTheLease() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> settings(URI.create("http://localhost"), TIMEOUT, LEASE))
                .withMessageContaining("jira.request-timeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3cr3t\nline", "s3cr3t\rline", "s3cr3t\tline", "s3cr3t line", "s3cr3t\u0001line",
            "s3cr3t\u007fline", "s3cr3t\u00a0line", "s3cr3t-токен"})
    void rejectsTokensThatCannotBeSentAsABearerHeader(String token) {
        assertThatThrownBy(() -> new JiraSettings(URI.create("http://localhost/"), token, "DEMO", "10001",
                TIMEOUT, TIMEOUT, LEASE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jira.personal-access-token")
                .hasMessageNotContaining("s3cr3t");
    }

    private static JiraSettings settings(URI baseUrl, Duration connect, Duration request) {
        return new JiraSettings(baseUrl, "test-pat", "DEMO", "10001", connect, request, LEASE);
    }
}
