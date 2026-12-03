package ru.pmanilov;

import java.sql.Driver;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.jdbc.ContainerDatabaseDriver;

final class TestDatabase {

    private final String schema = "jira_it_" + UUID.randomUUID().toString().replace("-", "");
    private final HikariDataSource dataSource;

    private TestDatabase() throws SQLException {
        Map<String, String> env = System.getenv();
        String url = env.get("TEST_DATABASE_URL");
        if (url == null || url.isBlank()) {
            url = "jdbc:tc:postgresql:16-alpine:///jira_subject";
        }
        String user = env.getOrDefault("TEST_DATABASE_USERNAME", "test");
        String password = env.getOrDefault("TEST_DATABASE_PASSWORD", "test");
        Driver driver = url.startsWith("jdbc:tc:") ? new ContainerDatabaseDriver() : new org.postgresql.Driver();
        dataSource = new HikariDataSource();
        // Hikari использует переданный DataSource напрямую и не создаёт DriverDataSource из JDBC URL.
        dataSource.setDataSource(new SimpleDriverDataSource(driver, url, user, password));
        dataSource.setMinimumIdle(1);
        dataSource.setMaximumPoolSize(4);
        dataSource.setSchema(schema);
        try {
            execute("CREATE SCHEMA " + schema);
        } catch (SQLException | RuntimeException e) {
            dataSource.close();
            throw e;
        }
    }

    private void execute(String sql) throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    void close() throws SQLException {
        try (dataSource) {
            execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    static <T> T inTransaction(EntityManager entities, PlatformTransactionManager transactions,
            Function<Session, T> operation) {
        return new TransactionTemplate(transactions).execute(tx -> operation.apply(entities.unwrap(Session.class)));
    }

    static void deleteSubjects(EntityManager entities, PlatformTransactionManager transactions, Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return;
        }
        inTransaction(entities, transactions, session -> {
            session.createMutationQuery("delete from JiraOutboxEntry where subjectId in :ids")
                    .setParameterList("ids", ids)
                    .executeUpdate();
            return session.createMutationQuery("delete from Subject where id in :ids")
                    .setParameterList("ids", ids)
                    .executeUpdate();
        });
    }

    static class Owned {
        @Bean(destroyMethod = "close")
        TestDatabase testDatabase() throws SQLException {
            return new TestDatabase();
        }

        @Bean(destroyMethod = "")
        HikariDataSource dataSource(TestDatabase database) {
            return database.dataSource;
        }
    }
}
