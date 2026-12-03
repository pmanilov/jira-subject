# Разработка

## Требования

- JDK 21.
- Docker с Compose v2 для PostgreSQL и WireMock. Вместо контейнеров можно использовать собственные PostgreSQL 16 и HTTP-мок Jira.
- Доступ к Maven Central, если локальный кеш Maven пуст.

Все команды выполняются из корня репозитория. Сборка идёт через Maven wrapper: `./mvnw` скачивает Maven при первом запуске.

## Запуск на хосте

В `compose.yaml` описаны три сервиса: `db`, `jira` и `app`. Запуск всех сервисов в контейнерах описан в [README → Быстрый старт](../README.md#быстрый-старт). Ниже — инструкция по запуску приложения на хосте: PostgreSQL и WireMock поднимаются из Compose, сервис `app` не используется.

1. Если вы уже запускали полный Compose, остановите контейнер `app`, чтобы освободить порт `8080`:

   ```sh
   docker compose stop app
   ```

2. Создайте `.env` из шаблона и поднимите PostgreSQL и WireMock:

   ```sh
   test -f .env || cp .env.example .env
   docker compose up -d --wait db jira
   ```

   `.env` не хранится в Git. Первая миграция рассчитана на пустую БД: Flyway создаёт таблицы при старте приложения.

3. Экспортируйте переменные и запустите приложение:

   ```sh
   set -a
   . ./.env
   set +a
   ./mvnw spring-boot:run
   ```

Приложение доступно на `http://127.0.0.1:8080`; PostgreSQL — на `127.0.0.1:55432`, WireMock — на `127.0.0.1:8081`. Если меняете `POSTGRES_HOST_PORT` или `JIRA_MOCK_HTTP_PORT`, обновите зависимые `SPRING_DATASOURCE_URL` и `JIRA_BASE_URL`.

Для IntelliJ IDEA подключите `.env` к конфигурации запуска через плагин EnvFile или запускайте приложение из терминала. Файл `.env` должен быть совместим с `sh`: без пробелов вокруг `=`, значения с пробелами — в кавычках.

## Тесты

```sh
./mvnw -q -Dtest=SubjectJiraIntegrationTest,JiraSchedulerSmokeTest,JiraHttpTest,SubjectInputTest test
```

По умолчанию Testcontainers запускает `postgres:16-alpine`. Если Docker недоступен, задайте `TEST_DATABASE_URL`, `TEST_DATABASE_USERNAME` и `TEST_DATABASE_PASSWORD` для отдельной тестовой PostgreSQL 16. Тесты не используют реквизиты приложения: каждый прогон создаёт свою схему, поэтому тестовой роли нужно право создавать схемы.

- `SubjectJiraIntegrationTest` — транзакции outbox, конкурирующий submit, восстановление аренды, обработка `429` и сверка с локальным HTTP-моком.
- `JiraSchedulerSmokeTest` — старт с недоступной Jira и доставка по расписанию через HTTP API.
- `JiraHttpTest` — протокол Jira: коды ответов, тело ошибки, сверка и проверка настроек.
- `SubjectInputTest` — валидация HTTP-входа.

## Реальная Jira Data Center

Для запуска вне Compose нужны PostgreSQL и настроенная Jira Software Data Center. Сервисная учётная запись с [PAT](https://confluence.atlassian.com/enterprise/using-personal-access-tokens-1026032365.html) должна видеть и создавать задачи (`Browse Projects`, `Create Issues`). Выбранные проект и тип должны принимать `summary` и `labels` без дополнительных обязательных полей.

| Переменные окружения | Значение |
| --- | --- |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | JDBC URL и доступ к PostgreSQL |
| `POSTGRES_SOCKET_TIMEOUT_SECONDS` | Таймаут чтения ответа PostgreSQL по JDBC: положительное целое число, по умолчанию 10 секунд |
| `JIRA_BASE_URL` | HTTP(S) URL сайта, включая context path при наличии, например `https://jira.example.test/jira`. Без user info, query и fragment; если порт указан явно, допустимы значения от 1 до 65535 |
| `JIRA_PERSONAL_ACCESS_TOKEN` | PAT сервисной учётной записи из хранилища секретов; только печатный ASCII без пробелов и управляющих символов |
| `JIRA_PROJECT_KEY`, `JIRA_ISSUE_TYPE_ID` | Ключ проекта и ID типа задачи |
| `JIRA_CONNECT_TIMEOUT`, `JIRA_POLL_DELAY` | По умолчанию `2s`, `1s`; таймаут подключения — не меньше 1 мс |
| `JIRA_REQUEST_TIMEOUT` | По умолчанию `30s`, минимум 1 мс. Лимит одного HTTP-запроса, включая чтение тела. Должен быть меньше `JIRA_LEASE_DURATION` |
| `JIRA_LEASE_DURATION` | По умолчанию `1m`, минимум 1 мс. Перед POST продлевается только действующая аренда; во время запроса аренда не продлевается |

После настройки окружения:

```sh
./mvnw -q -DskipTests clean package
SERVER_ADDRESS=127.0.0.1 java -jar target/jira-subject-*.jar
```

Flyway применяет миграции при старте, затем Hibernate проверяет соответствие схемы приложения. Доступность Jira при старте не проверяется. Отправленная карточка получает ключ задачи асинхронно: `GET /subjects/{id}` возвращает `jiraIssueKey`, как только Jira подтвердила создание.

Сервис не выполняет аутентификацию. При запуске за пределами loopback ограничьте доступ обратным прокси с аутентификацией или сетевыми правилами.
