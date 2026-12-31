package com.wuling.promotion;

import db.migration.V143__inherit_historical_fans;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LegacyFanInheritanceTest {
    @Test
    void migrationRollsBackOnErrorBeforeRestoringAutoCommit() throws Exception {
        Context context = mock(Context.class);
        Connection connection = mock(Connection.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.createStatement()).thenThrow(new AssertionError("migration failed"));

        assertThatThrownBy(() -> new V143__inherit_historical_fans().migrate(context))
                .isInstanceOf(AssertionError.class);

        var order = inOrder(connection);
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).rollback();
        order.verify(connection).setAutoCommit(true);
        verify(connection, never()).commit();
    }

    @Test
    void migratesByPriorityAndPreservesExistingOwnersWhileRecordingExceptions() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:legacy-fans-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        createSchema(jdbc);
        for (int i = 1; i <= 14; i++) jdbc.update("INSERT INTO app_user(id) VALUES(?)", i);
        jdbc.update("INSERT INTO app_user(id,status) VALUES(19,0)");
        jdbc.update("INSERT INTO biz_subject(id,subject_type,status) VALUES(22,'LEADER','active')");
        jdbc.update("INSERT INTO user_role_grant(user_id,subject_id,role_code,status) VALUES(2,22,'LEADER','active')");

        jdbc.update("INSERT INTO user_fan_relation VALUES(4,1,'ADMIN','2025-01-01 00:00:00')");
        jdbc.update("INSERT INTO user_leader(user_id,leader_user_id,leader_subject_id,create_time,bound_at) VALUES"
                + "(4,2,22,'2025-01-02 00:00:00','2025-02-01 00:00:00'),"
                + "(5,2,22,'2025-01-02 00:00:00','2025-02-02 00:00:00'),"
                + "(8,3,33,'2025-01-02 00:00:00','2025-02-03 00:00:00'),"
                + "(14,2,22,'2025-01-04 00:00:00',NULL)");
        jdbc.update("UPDATE app_user SET referrer_id=3 WHERE id=5");
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id IN (6,8)");
        jdbc.update("UPDATE app_user SET referrer_id=id WHERE id=9");
        jdbc.update("UPDATE app_user SET referrer_id=11 WHERE id=10");
        jdbc.update("UPDATE app_user SET referrer_id=10 WHERE id IN (11,13)");
        jdbc.update("UPDATE app_user SET referrer_id=19 WHERE id=12");
        jdbc.update("INSERT INTO referral_record(invitee_user_id,inviter_user_id,create_time) VALUES"
                + "(6,3,'2025-03-01 00:00:00'),(7,3,'2025-03-02 00:00:00')");

        // Test the same migrations discovered by production Flyway, skipping the pre-existing schema.
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .baselineOnMigrate(true).baselineVersion("141").target("143").load().migrate();

        assertThat(parents(jdbc)).containsExactlyInAnyOrderEntriesOf(Map.of(
                4L, 1L, 5L, 2L, 6L, 1L, 7L, 3L, 8L, 1L, 14L, 2L));
        assertThat(jdbc.queryForObject("SELECT bound_at FROM user_fan_relation WHERE fan_user_id=4", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2025-01-01 00:00:00"));
        assertThat(jdbc.queryForObject("SELECT bound_at FROM user_fan_relation WHERE fan_user_id=5", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2025-02-02 00:00:00"));
        assertThat(jdbc.queryForObject("SELECT bound_at FROM user_fan_relation WHERE fan_user_id=6", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2025-01-01 00:00:00"));
        assertThat(jdbc.queryForObject("SELECT bound_at FROM user_fan_relation WHERE fan_user_id=7", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2025-03-02 00:00:00"));
        assertThat(jdbc.queryForObject("SELECT bound_at FROM user_fan_relation WHERE fan_user_id=14", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2025-01-04 00:00:00"));
        assertThat(jdbc.queryForList("SELECT binding_source FROM user_fan_relation_log", String.class))
                .containsExactlyInAnyOrder("LEGACY_LEADER", "LEGACY_LEADER", "LEGACY_REFERRER", "LEGACY_REFERRER", "LEGACY_REFERRAL");
        assertThat(jdbc.queryForList("SELECT reason FROM promotion_fan_migration_review", String.class))
                .contains("LOWER_PRIORITY", "INACTIVE_LEADER", "SELF_BINDING", "CYCLE", "INVALID_USER", "ESTIMATED_TIME");

        Long issues = jdbc.queryForObject("SELECT COUNT(*) FROM promotion_fan_migration_review", Long.class);
        // Re-running the data migration does not replace an owner or duplicate a log.
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.executeWithoutResult(status -> new LegacyFanInheritance(jdbc).migrateAll());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promotion_fan_migration_review", Long.class)).isEqualTo(issues);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_fan_relation_log", Long.class)).isEqualTo(5L);
        assertThat(parents(jdbc)).containsExactlyInAnyOrderEntriesOf(Map.of(
                4L, 1L, 5L, 2L, 6L, 1L, 7L, 3L, 8L, 1L, 14L, 2L));
    }

    private static Map<Long, Long> parents(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT fan_user_id,parent_user_id FROM user_fan_relation").stream()
                .collect(Collectors.toMap(row -> ((Number) row.get("fan_user_id")).longValue(),
                        row -> ((Number) row.get("parent_user_id")).longValue()));
    }

    static void createSchema(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE app_user(id BIGINT PRIMARY KEY,status INT DEFAULT 1,deleted INT DEFAULT 0,"
                + "referrer_id BIGINT,create_time DATETIME DEFAULT '2025-01-01 00:00:00')");
        jdbc.execute("CREATE TABLE biz_subject(id BIGINT PRIMARY KEY,subject_type VARCHAR(32),status VARCHAR(16),deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE user_role_grant(user_id BIGINT,subject_id BIGINT,role_code VARCHAR(32),status VARCHAR(16),deleted INT DEFAULT 0)");
        createLegacyTables(jdbc);
        jdbc.execute("CREATE TABLE user_fan_relation(fan_user_id BIGINT PRIMARY KEY,parent_user_id BIGINT,binding_source VARCHAR(16),bound_at DATETIME)");
        jdbc.execute("CREATE TABLE user_fan_relation_log(id BIGINT AUTO_INCREMENT PRIMARY KEY,fan_user_id BIGINT,old_parent_user_id BIGINT,"
                + "parent_user_id BIGINT,binding_source VARCHAR(16),operator VARCHAR(64),reason VARCHAR(255),create_time DATETIME DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE promotion_rule_state(id INT PRIMARY KEY,rule_version BIGINT,platform_min_bps INT)");
        jdbc.update("INSERT INTO promotion_rule_state VALUES(1,1,500)");
    }

    static void createLegacyTables(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE user_leader(user_id BIGINT PRIMARY KEY,leader_user_id BIGINT,leader_subject_id BIGINT,"
                + "create_time DATETIME,bound_at DATETIME,deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE referral_record(invitee_user_id BIGINT PRIMARY KEY,inviter_user_id BIGINT,create_time DATETIME,deleted INT DEFAULT 0)");
    }
}
