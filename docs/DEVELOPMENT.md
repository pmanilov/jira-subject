# Разработка и настройка

Все команды приведены для корня репозитория. Нужна Java 21+, Maven устанавливает `mvnw`; при холодном кеше требуется доступ к Maven Central.

## Локальный запуск приложения

Если демостенд уже запущен, выполните `docker compose stop app`, чтобы освободить порт приложения. Создайте `.env` из шаблона, если его ещё нет, и поднимите PostgreSQL и WireMock:

```sh
test -f .env || cp .env.example .env
docker compose up -d --wait db jira
```

Для запуска из IntelliJ IDEA укажите `.env` в поле **Environment variables** конфигурации `JiraSubjectApplication`. Для запуска из терминала `.env` должен быть совместим с `sh`: без пробелов вокруг `=`, значения с пробелами — в кавычках.

```sh
set -a
. ./.env
set +a
./mvnw spring-boot:run
```

Приложение будет доступно на `http://127.0.0.1:8080`. PostgreSQL и WireMock слушают на `127.0.0.1:55432` и `127.0.0.1:8081` соответственно. Если меняете порты сервисов в `.env`, обновите и соответствующие адреса подключения. `.env` не хранится в Git.

Для первого запуска нужна пустая БД.

## Тесты

Из корня репозитория:

```sh
./mvnw -q -Dtest=SubjectJiraIntegrationTest,JiraSchedulerSmokeTest,JiraHttpTest,SubjectInputTest test
```

По умолчанию Testcontainers запускает `postgres:16-alpine`. Если Docker недоступен, задайте `TEST_DATABASE_URL`, `TEST_DATABASE_USERNAME` и `TEST_DATABASE_PASSWORD` для отдельной тестовой PostgreSQL 16. Тесты не используют реквизиты приложения. Тестовой роли нужно право создавать схемы: каждый прогон использует свою схему.

Интеграционные тесты проверяют атомарный откат, конкурирующий submit и восстановление после сбоя Jira с локальным HTTP-моком. Smoke-тест проверяет доставку по расписанию через HTTP API.

## Реальная Jira Data Center

Для запуска приложения вне Compose нужны PostgreSQL и уже настроенная Jira Software Data Center. Сервисная учётная запись с [PAT](https://confluence.atlassian.com/enterprise/using-personal-access-tokens-1026032365.html) должна видеть и создавать задачи (`Browse Projects`, `Create Issues`). Выбранные проект и тип должны принимать `summary` и `labels` без дополнительных обязательных полей.

| Переменные окружения | Значение |
| --- | --- |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | JDBC URL и доступ к PostgreSQL |
| `POSTGRES_SOCKET_TIMEOUT_SECONDS` | Таймаут чтения ответа PostgreSQL по JDBC: положительное целое число, по умолчанию 10 секунд |
| `JIRA_BASE_URL` | HTTPS URL сайта, включая context path при наличии, например `https://jira.example.test/jira`. Если порт указан явно, допустимы значения от 1 до 65535 |
| `JIRA_PERSONAL_ACCESS_TOKEN` | PAT сервисной учётной записи из хранилища секретов; только печатный ASCII без пробелов и управляющих символов |
| `JIRA_PROJECT_KEY`, `JIRA_ISSUE_TYPE_ID` | Ключ проекта и ID типа задачи |
| `JIRA_CONNECT_TIMEOUT`, `JIRA_POLL_DELAY` | По умолчанию `2s`, `1s`; таймаут подключения — не меньше 1 мс |
| `JIRA_REQUEST_TIMEOUT` | По умолчанию `30s`, минимум 1 мс. Лимит одного HTTP-запроса, включая чтение тела. Должен быть меньше `JIRA_LEASE_DURATION` |
| `JIRA_LEASE_DURATION` | По умолчанию `1m`. Перед POST продлевается только действующая аренда; во время запроса аренда не продлевается |

После настройки окружения:

```sh
./mvnw -q -DskipTests package
SERVER_ADDRESS=127.0.0.1 java -jar target/jira-subject-0.1.0-SNAPSHOT.jar
```

Flyway применяет миграции при старте, затем Hibernate проверяет соответствие схемы приложения. Доступность Jira при старте не проверяется. С установленной Jira отправленная карточка получает ключ задачи через тот же GET, что и на [демостенде](../README.md#запуск-демостенда).

Локальный пример слушает только loopback. При сетевом запуске требуется ограничить доступ к API.
