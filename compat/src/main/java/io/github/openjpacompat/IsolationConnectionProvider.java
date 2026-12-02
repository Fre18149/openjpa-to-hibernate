package io.github.openjpacompat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;

import org.hibernate.engine.jdbc.connections.internal.DatasourceConnectionProviderImpl;

/** Applies openjpa.jdbc.TransactionIsolation to every connection Hibernate obtains (like OpenJPA did). */
public class IsolationConnectionProvider extends DatasourceConnectionProviderImpl {

    private static final long serialVersionUID = 1L;
    private int level = -1;

    @Override
    @SuppressWarnings("rawtypes")
    public void configure(Map configValues) {
        super.configure(configValues);
        level = parse(CompatSettings.get(configValues, CompatSettings.ISOLATION, ""));
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection c = super.getConnection();
        if (level >= 0 && c.getTransactionIsolation() != level) {
            c.setTransactionIsolation(level);
        }
        return c;
    }

    static int parse(String v) {
        String s = v.toLowerCase(Locale.ROOT).replace('_', '-');
        switch (s) {
            case "none": return Connection.TRANSACTION_NONE;
            case "read-uncommitted": return Connection.TRANSACTION_READ_UNCOMMITTED;
            case "read-committed": return Connection.TRANSACTION_READ_COMMITTED;
            case "repeatable-read": return Connection.TRANSACTION_REPEATABLE_READ;
            case "serializable": return Connection.TRANSACTION_SERIALIZABLE;
            default: return -1;
        }
    }
}
