package dev.sayhi.agent.hub.config;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 已有数据库只补两列，旧步骤没有计量凭证，保留 NULL。 */
@Component
@DependsOnDatabaseInitialization
final class UsageSchema {
    UsageSchema(JdbcTemplate db) {
        addColumn(db, "agent_step", "usage_state", "VARCHAR(16)");
        addColumn(db, "agent_run_policy", "run_token_limit", "BIGINT");
    }

    private void addColumn(JdbcTemplate db, String table, String column, String type) {
        boolean present = db.query("SELECT * FROM " + table + " WHERE 1=0", rows -> {
            var meta = rows.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                if (column.equalsIgnoreCase(meta.getColumnName(i))) return true;
            }
            return false;
        });
        if (!present) db.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }
}
