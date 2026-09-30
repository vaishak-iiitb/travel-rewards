package com.travelrewards.rewards.config;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Publishes the {@link JdbcClient} bean used by every repository in this
 * service (ADR-03: JdbcClient over JPA - explicit SQL for explicit locking
 * and conflict handling). Wraps the {@link DataSource} that Spring Boot's
 * JDBC autoconfiguration already creates from {@code application.yml}.
 */
@Configuration
public class JdbcClientConfig {

    @Bean
    public JdbcClient jdbcClient(DataSource dataSource) {
        return JdbcClient.create(dataSource);
    }
}
