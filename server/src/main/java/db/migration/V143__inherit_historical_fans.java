package db.migration;

import com.wuling.promotion.LegacyFanInheritance;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Run the data migration on Flyway's connection, including the attribution and its audit log. */
public class V143__inherit_historical_fans extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        boolean ownTransaction = connection.getAutoCommit();
        if (ownTransaction) connection.setAutoCommit(false);
        try {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            new LegacyFanInheritance(jdbc).migrateAll();
            if (ownTransaction) connection.commit();
        } catch (Exception | Error failure) {
            if (ownTransaction) {
                try {
                    connection.rollback();
                    connection.setAutoCommit(true);
                } catch (Exception cleanupFailure) {
                    // Restoring auto-commit must never commit a transaction whose rollback failed.
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
        if (ownTransaction) connection.setAutoCommit(true);
    }
}
