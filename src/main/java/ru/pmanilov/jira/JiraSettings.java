package ru.pmanilov.jira;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("jira")
public record JiraSettings(URI baseUrl, String personalAccessToken, String projectKey, String issueTypeId,
                           Duration connectTimeout, Duration requestTimeout, Duration leaseDuration) {

    private static final Duration MIN_MILLISECOND_DURATION = Duration.ofMillis(1);

    public JiraSettings {
        if (baseUrl == null || baseUrl.getHost() == null || baseUrl.getRawUserInfo() != null
                || !("http".equalsIgnoreCase(baseUrl.getScheme()) || "https".equalsIgnoreCase(baseUrl.getScheme()))
                || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null) {
            throw new IllegalArgumentException("jira.base-url must be an absolute HTTP(S) URL without user info, query or fragment");
        }
        if (baseUrl.getPort() == 0 || baseUrl.getPort() > 65535) {
            throw new IllegalArgumentException("jira.base-url port must be between 1 and 65535");
        }
        baseUrl = URI.create(baseUrl.toString().replaceFirst("/+$", "") + "/");
        requireHeaderToken(personalAccessToken, "personal-access-token");
        requireText(projectKey, "project-key");
        requireText(issueTypeId, "issue-type-id");
        requireMillisecondDuration(connectTimeout, "connect-timeout");
        requireMillisecondDuration(requestTimeout, "request-timeout");
        requireMillisecondDuration(leaseDuration, "lease-duration");
        if (requestTimeout.compareTo(Duration.ofMillis(leaseDuration.toMillis())) >= 0) {
            throw new IllegalArgumentException("jira.request-timeout must be shorter than jira.lease-duration");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("jira." + name + " must not be blank");
        }
    }

    // Значение уходит в заголовок Authorization. JDK отклоняет управляющие символы и не-ASCII,
    // а в тексте исключения печатает всё значение, включая токен. Поэтому проверка выполняется заранее.
    private static void requireHeaderToken(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("jira." + name + " must not be blank");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c >= 0x7f) {
                throw new IllegalArgumentException(
                        "jira." + name + " must contain only printable ASCII characters without spaces");
            }
        }
    }

    private static void requireMillisecondDuration(Duration value, String name) {
        if (value == null || value.compareTo(MIN_MILLISECOND_DURATION) < 0) {
            throw new IllegalArgumentException("jira." + name + " must be at least 1 ms");
        }
    }
}
