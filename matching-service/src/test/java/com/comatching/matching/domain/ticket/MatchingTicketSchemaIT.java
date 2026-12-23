package com.comatching.matching.domain.ticket;

import static org.assertj.core.api.Assertions.*;

import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 운영은 ddl-auto=validate 로 뜬다. 마이그레이션과 엔티티가 어긋나면 배포가 실패한다. */
@Tag("integration")
@Testcontainers
class MatchingTicketSchemaIT {

    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("comatching_matching").withInitScript("20261223_02_matching_ticket_usage.sql");

    @Test
    @DisplayName("마이그레이션으로 만든 테이블이 엔티티 검증을 통과한다")
    void migrationMatchesEntity() {
        var registry = new StandardServiceRegistryBuilder()
                .applySetting("hibernate.connection.url", mysql.getJdbcUrl())
                .applySetting("hibernate.connection.username", mysql.getUsername())
                .applySetting("hibernate.connection.password", mysql.getPassword())
                .applySetting("hibernate.hbm2ddl.auto", "validate").build();
        try {
            assertThatCode(() -> new MetadataSources(registry).addAnnotatedClass(MatchingTicketUsage.class)
                    .buildMetadata().buildSessionFactory().close()).doesNotThrowAnyException();
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }
}
