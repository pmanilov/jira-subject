package ru.pmanilov.jira;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import static org.springframework.http.HttpHeaders.ACCEPT;
import static org.springframework.http.HttpHeaders.ACCEPT_ENCODING;
import static org.springframework.http.HttpHeaders.RETRY_AFTER;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@Component
public class JiraClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JiraClient.class);
    private static final Pattern SUMMARY_LINE_BREAKS = Pattern.compile("[\\r\\n]+");
    private static final Pattern ISSUE_KEY = Pattern.compile("[A-Z][A-Z0-9_]*-[0-9]+");
    private static final int ERROR_BODY_LIMIT = 512;

    private final HttpClient http;
    private final RestClient rest;
    private final ObjectReader responseReader;
    private final URI createUrl;
    private final URI searchUrl;
    private final Map<String, String> project;
    private final Map<String, String> issueType;

    public JiraClient(JiraSettings settings, JsonMapper json) {
        responseReader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        createUrl = settings.baseUrl().resolve("rest/api/2/issue");
        searchUrl = settings.baseUrl().resolve("rest/api/2/search");
        project = Map.of("key", settings.projectKey());
        issueType = Map.of("id", settings.issueTypeId());
        http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        // Поддержка сжатия отключена, чтобы повреждённый gzip не мешал прочитать статус и Retry-After.
        factory.enableCompression(false);
        factory.setReadTimeout(settings.requestTimeout());
        rest = RestClient.builder()
                .requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(settings.personalAccessToken()))
                .defaultHeader(ACCEPT, APPLICATION_JSON_VALUE)
                .defaultHeader(ACCEPT_ENCODING, "identity")
                .build();
    }

    public CreateResult createIssue(UUID subjectId, String title) {
        try {
            return rest.post().uri(createUrl).contentType(APPLICATION_JSON)
                    .body(Map.of("fields", Map.of(
                            "project", project,
                            "issuetype", issueType,
                            "summary", "Review subject: " + SUMMARY_LINE_BREAKS.matcher(title).replaceAll(" "),
                            "labels", List.of(label(subjectId)))))
                    .exchange((ignored, response) -> readCreateResult(response));
        } catch (ResourceAccessException e) {
            return classifyCreateFailure(e.getCause());
        } catch (JacksonException e) {
            return new Uncertain("invalid create response");
        }
    }

    private CreateResult readCreateResult(ClientHttpResponse response) throws IOException {
        int code = response.getStatusCode().value();
        if (code == 201) {
            String key = key(responseReader.readTree(response.getBody()));
            return key == null ? new Uncertain("invalid create response") : new Created(key);
        }
        if (code == 429) {
            // Тело 429 не читается: Retry-After доступен из заголовка, а оборванное тело не должно задерживать ответ.
            discardBody(response);
            return new Rejected("HTTP 429", retryAfter(response));
        }
        String detail = readErrorBody(response);
        return switch (code) {
            case 400, 401, 403 -> new Rejected("HTTP " + code + detail, 0);
            default -> new Uncertain("HTTP " + code + detail);
        };
    }

    private static CreateResult classifyCreateFailure(Throwable e) {
        if (e instanceof UnknownHostException) {
            return new Rejected("DNS failure", 0);
        }
        if (e instanceof ConnectException || e instanceof HttpConnectTimeoutException) {
            return new Rejected("connection failure", 0);
        }
        return new Uncertain("I/O failure");
    }

    public Optional<String> findIssueKey(UUID subjectId) throws JiraRequestException {
        String jql = "labels = \"" + label(subjectId) + "\" ORDER BY id ASC";
        JsonNode response;
        try {
            response = rest.post().uri(searchUrl).contentType(APPLICATION_JSON)
                    .body(Map.of("jql", jql, "fields", List.of("labels"), "maxResults", 1))
                    .exchange((ignored, result) -> readSearchResult(result));
        } catch (ResourceAccessException e) {
            throw new JiraRequestException("I/O failure", 0, e);
        } catch (JacksonException e) {
            throw new JiraRequestException("invalid search response", 0, e);
        }

        // Запрашиваем первую страницу из одной задачи; Jira может не вернуть total.
        JsonNode issues = response == null ? null : response.get("issues");
        if (issues == null || !issues.isArray() || pageInt(response, "startAt", -1) != 0) {
            throw new JiraRequestException("invalid search response", 0);
        }
        int total = pageInt(response, "total", -1);
        int maxResults = pageInt(response, "maxResults", 1);
        if (issues.size() > 1 || (total >= 0 && issues.size() != Math.min(total, 1))
                || (maxResults == 0 && total != 0)) {
            throw new JiraRequestException("invalid search response", 0);
        }
        if (issues.isEmpty()) {
            return Optional.empty();
        }
        String key = key(issues.get(0));
        if (key == null) {
            throw new JiraRequestException("invalid search key", 0);
        }
        if (total > 1) {
            log.warn("Multiple Jira issues match the subject: subjectId={}, key={}, total={}", subjectId, key, total);
        }
        return Optional.of(key);
    }

    private JsonNode readSearchResult(ClientHttpResponse response) throws IOException {
        int code = response.getStatusCode().value();
        if (code == 200) {
            return responseReader.readTree(response.getBody());
        }
        if (code == 429) {
            int retryAfter = retryAfter(response);
            discardBody(response);
            throw new JiraRequestException("HTTP 429", retryAfter);
        }
        throw new JiraRequestException("HTTP " + code + readErrorBody(response), 0);
    }

    private static String readErrorBody(ClientHttpResponse response) {
        try (var body = response.getBody()) {
            String text = new String(body.readNBytes(ERROR_BODY_LIMIT), StandardCharsets.UTF_8)
                    .strip().replaceAll("\\s+", " ");
            return text.isEmpty() ? "" : ": " + text;
        } catch (IOException e) {
            return "";
        }
    }

    private static void discardBody(ClientHttpResponse response) {
        try {
            response.getBody().close();
        } catch (IOException ignored) {
            // Статус и заголовки уже известны; ошибка закрытия тела игнорируется.
        }
    }

    private static String key(JsonNode issue) {
        JsonNode key = issue == null ? null : issue.get("key");
        if (key == null || !key.isString()) {
            return null;
        }
        String value = key.stringValue();
        return ISSUE_KEY.matcher(value).matches() ? value : null;
    }

    private static int pageInt(JsonNode page, String field, int ifMissing) {
        JsonNode value = page.get(field);
        if (value == null) {
            return ifMissing;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw new JiraRequestException("invalid search response", 0);
        }
        return value.intValue();
    }

    private static int retryAfter(ClientHttpResponse response) {
        String header = response.getHeaders().getFirst(RETRY_AFTER);
        if (header != null) {
            try {
                return Math.max(0, Integer.parseInt(header.strip()));
            } catch (NumberFormatException ignored) {
                // Если Retry-After не удалось разобрать, действует обычная задержка outbox.
            }
        }
        return 0;
    }

    private static String label(UUID subjectId) {
        return "subject-review-" + subjectId;
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    public sealed interface CreateResult permits Created, Rejected, Uncertain {}

    public record Created(String key) implements CreateResult {}

    public record Rejected(String reason, int retryAfterSeconds) implements CreateResult {}

    public record Uncertain(String reason) implements CreateResult {}

    public static final class JiraRequestException extends RuntimeException {
        private final int retryAfterSeconds;

        private JiraRequestException(String reason, int retryAfterSeconds) {
            this(reason, retryAfterSeconds, null);
        }

        private JiraRequestException(String reason, int retryAfterSeconds, Throwable cause) {
            super(reason, cause);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public int retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
