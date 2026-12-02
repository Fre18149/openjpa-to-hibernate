package io.github.openjpacompat;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Snapshot of table, column and sequence names of the target schema, used for name resolution at bootstrap. */
public final class DbCatalog {

    private static final Logger LOG = LoggerFactory.getLogger(DbCatalog.class);
    private static final ThreadLocal<DbCatalog> CURRENT = new ThreadLocal<DbCatalog>();

    final Set<String> tables = new HashSet<String>();
    final Set<String> columns = new HashSet<String>();
    final Set<String> sequences = new HashSet<String>();

    private DbCatalog() {
    }

    static void bind(DbCatalog c) {
        if (c != null) {
            CURRENT.set(c);
        }
    }

    static void unbind() {
        CURRENT.remove();
    }

    static DbCatalog current() {
        return CURRENT.get();
    }

    static DbCatalog load(DataSource ds, String schema) {
        DbCatalog c = new DbCatalog();
        try (Connection con = ds.getConnection()) {
            String s = schema;
            if (s == null) {
                try {
                    s = con.getSchema();
                } catch (Throwable ignore) {
                    s = null;
                }
            }
            String pattern = s == null ? null : s.toUpperCase(Locale.ROOT);
            DatabaseMetaData md = con.getMetaData();
            try (ResultSet rs = md.getTables(null, pattern, "%", new String[] {"TABLE", "VIEW", "ALIAS", "SYNONYM"})) {
                while (rs.next()) {
                    c.tables.add(rs.getString("TABLE_NAME").toUpperCase(Locale.ROOT));
                }
            }
            try (ResultSet rs = md.getColumns(null, pattern, "%", "%")) {
                while (rs.next()) {
                    c.columns.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (md.getDatabaseProductName() != null && md.getDatabaseProductName().toUpperCase(Locale.ROOT).contains("DB2")) {
                String sql = "SELECT SEQNAME FROM SYSCAT.SEQUENCES" + (pattern == null ? "" : " WHERE SEQSCHEMA = ?");
                try (PreparedStatement ps = con.prepareStatement(sql)) {
                    if (pattern != null) {
                        ps.setString(1, pattern);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            c.sequences.add(rs.getString(1).trim().toUpperCase(Locale.ROOT));
                        }
                    }
                } catch (Exception e) {
                    LOG.debug("Could not read DB2 sequences", e);
                }
            }
            LOG.info("OpenJPA compat: catalog of schema {} loaded ({} tables, {} distinct column names)", s, c.tables.size(), c.columns.size());
            return c;
        } catch (Exception e) {
            LOG.warn("OpenJPA compat: could not read the DB catalog, catalog-aware naming disabled: {}", e.toString());
            return null;
        }
    }
}
