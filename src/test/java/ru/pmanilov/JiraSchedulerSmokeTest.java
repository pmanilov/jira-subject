package ru.pmanilov;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static ru.pmanilov.JiraMockServer.JSON;
import static ru.pmanilov.JiraMockServer.reply;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "jira.poll-delay=50ms", "jira.personal-access-token=test-pat",
        "jira.project-key=DEMO", "jira.issue-type-id=10001"
})
@Import(TestDatabase.Owned.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class JiraSchedulerSmokeTest {

    private static final JiraMockServer JIRA = new JiraMockServer();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("jira.base-url", JIRA::baseUrl);
    }

    @AfterAll
    static void closeJira() {
        JIRA.close();
    }

    @AfterEach
    void resetJira() {
        JIRA.reset();
    }

    @Test
    void applicationStartsAndAcceptsSubmitWithJiraOffline() throws Exception {
        try (var nonListener = new Socket(); var http = HttpClient.newHttpClient()) {
            nonListener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (var application = new SpringApplicationBuilder(JiraSubjectApplication.class, TestDatabase.Owned.class)
                    .run("--server.port=0", "--server.address=127.0.0.1",
                            "--jira.base-url=http://127.0.0.1:" + nonListener.getLocalPort(),
                            "--jira.personal-access-token=test-pat", "--jira.project-key=DEMO",
                            "--jira.issue-type-id=10001")) {
                int offlinePort = application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                var id = createAndSubmit(http, offlinePort);
                var get = http.send(request(offlinePort, "/subjects/" + id).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(get.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(get.body()).get("status").stringValue()).isEqualTo("SUBMITTED");
                assertThat(JSON.readTree(get.body()).get("jiraIssueKey").isNull()).isTrue();
            }
        }
    }

    @Test
    void schedulerDeliversSubmittedSubjectWithoutAManualTick() throws Exception {
        CountDownLatch submitted = new CountDownLatch(1);
        JIRA.use((request, exchange) -> {
            if (request.method().equals("POST") && request.path().equals("/rest/api/2/issue")) {
                if (!submitted.await(5, SECONDS)) {
                    reply(exchange, 500, "{}");
                    return;
                }
                reply(exchange, 201, "{\"key\":\"DEMO-1\"}");
            } else {
                reply(exchange, 404, "{}");
            }
        });
        try (HttpClient http = HttpClient.newHttpClient()) {
            UUID id = createAndSubmit(http, port);
            submitted.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                var get = http.send(request(port, "/subjects/" + id).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(get.statusCode()).isEqualTo(200);
                var subject = JSON.readTree(get.body());
                assertThat(subject.get("status").stringValue()).isEqualTo("SUBMITTED");
                assertThat(subject.get("jiraIssueKey").stringValue()).isEqualTo("DEMO-1");
            });
            assertThat(JIRA.requests()).singleElement().satisfies(call -> {
                assertThat(call.method()).isEqualTo("POST");
                assertThat(call.path()).isEqualTo("/rest/api/2/issue");
                assertThat(call.json().at("/fields/labels/0").stringValue()).isEqualTo("subject-review-" + id);
            });
        } finally {
            submitted.countDown();
        }
    }

    private static UUID createAndSubmit(HttpClient http, int port) throws Exception {
        var create = http.send(request(port, "/subjects").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"Scheduler smoke\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(create.statusCode()).isEqualTo(201);
        UUID id = UUID.fromString(JSON.readTree(create.body()).get("id").stringValue());
        var submit = http.send(request(port, "/subjects/" + id + "/submit")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(submit.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(submit.body()).get("status").stringValue()).isEqualTo("SUBMITTED");
        return id;
    }

    private static HttpRequest.Builder request(int port, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(3));
    }
}
