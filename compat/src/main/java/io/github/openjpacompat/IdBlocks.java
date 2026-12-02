package io.github.openjpacompat;

import java.io.Serializable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.hibernate.HibernateException;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.jdbc.AbstractReturningWork;

/** Id block allocation shared by the OpenJPA-compatible generators (one block per sequence per JVM, like OpenJPA). */
final class IdBlocks {

    /**
     * One allocator per id source per EntityManagerFactory (the service registry identifies the factory being built),
     * like OpenJPA's one system sequence per factory: all entities of a factory that share a sequence share its
     * reserved block, while factories on other databases never hand out a block reserved elsewhere.
     */
    private static final Map<Object, Map<String, Allocator>> ALLOCATORS = new java.util.WeakHashMap<Object, Map<String, Allocator>>();

    private IdBlocks() {
    }

    interface Source {
        /** Reserves a block in its own transaction; returns {first id, block size}. */
        long[] reserve(Connection c) throws SQLException;

        String key();
    }

    static Allocator allocator(Object factoryScope, Source source) {
        Map<String, Allocator> perFactory;
        synchronized (ALLOCATORS) {
            perFactory = ALLOCATORS.get(factoryScope);
            if (perFactory == null) {
                perFactory = new ConcurrentHashMap<String, Allocator>();
                ALLOCATORS.put(factoryScope, perFactory);
            }
        }
        Allocator a = perFactory.get(source.key());
        if (a == null) {
            perFactory.putIfAbsent(source.key(), new Allocator(source));
            a = perFactory.get(source.key());
        }
        return a;
    }

    static final class Allocator {
        private final Source source;
        private long next;
        private long max; // exclusive

        Allocator(Source source) {
            this.source = source;
        }

        String key() {
            return source.key();
        }

        synchronized long next(SharedSessionContractImplementor session) {
            if (next >= max) {
                long[] block = session.getTransactionCoordinator().createIsolationDelegate().delegateWork(
                        new AbstractReturningWork<long[]>() {
                            @Override
                            public long[] execute(Connection connection) throws SQLException {
                                return source.reserve(connection);
                            }
                        }, true);
                next = block[0];
                max = block[0] + Math.max(1, block[1]);
            }
            return next++;
        }
    }

    /** OpenJPA TableJDBCSeq / ClassTableJDBCSeq / ValueTableJDBCSeq semantics: value = first id of the next free block. */
    static final class TableSource implements Source {
        final String table;
        final String pkColumn;
        final String valueColumn;
        final String pkValue;
        final int allocate;
        final long initialValue;

        TableSource(String table, String pkColumn, String valueColumn, String pkValue, int allocate, long initialValue) {
            this.table = table;
            this.pkColumn = pkColumn;
            this.valueColumn = valueColumn;
            this.pkValue = pkValue;
            this.allocate = Math.max(1, allocate);
            this.initialValue = initialValue;
        }

        @Override
        public String key() {
            return ("table:" + table + "#" + pkColumn + "=" + pkValue).toUpperCase(Locale.ROOT);
        }

        private void bindPk(PreparedStatement ps, int index) throws SQLException {
            try {
                ps.setLong(index, Long.parseLong(pkValue));
            } catch (NumberFormatException e) {
                ps.setString(index, pkValue);
            }
        }

        @Override
        public long[] reserve(Connection c) throws SQLException {
            String select = "SELECT " + valueColumn + " FROM " + table + " WHERE " + pkColumn + " = ?";
            String update = "UPDATE " + table + " SET " + valueColumn + " = ? WHERE " + pkColumn + " = ? AND " + valueColumn + " = ?";
            String insert = "INSERT INTO " + table + " (" + pkColumn + ", " + valueColumn + ") VALUES (?, ?)";
            for (int attempt = 0; attempt < 100; attempt++) {
                Long current = null;
                try (PreparedStatement ps = c.prepareStatement(select)) {
                    bindPk(ps, 1);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            current = rs.getLong(1);
                        }
                    }
                }
                if (current == null) {
                    try (PreparedStatement ps = c.prepareStatement(insert)) {
                        bindPk(ps, 1);
                        ps.setLong(2, initialValue + allocate);
                        ps.executeUpdate();
                        return new long[] {initialValue, allocate};
                    } catch (SQLException e) {
                        if (e.getSQLState() != null && e.getSQLState().startsWith("23")) {
                            continue; // created concurrently -> retry
                        }
                        throw e;
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(update)) {
                    ps.setLong(1, current + allocate);
                    bindPk(ps, 2);
                    ps.setLong(3, current);
                    if (ps.executeUpdate() == 1) {
                        return new long[] {current, allocate};
                    }
                }
            }
            throw new SQLException("Could not reserve an id block in " + table + " after 100 attempts");
        }
    }

    /**
     * DB sequence. The block size is the sequence's real INCREMENT (read from the DB2 catalog), so blocks
     * can never overlap with those of OpenJPA instances or other JVMs; falls back to 1 if unknown.
     */
    static final class SequenceSource implements Source {
        final String sequence;
        final String schema;
        private volatile Long increment;

        SequenceSource(String sequence, String schema) {
            this.sequence = sequence;
            this.schema = schema;
        }

        @Override
        public String key() {
            return ("seq:" + qualified()).toUpperCase(Locale.ROOT);
        }

        String qualified() {
            return schema == null || schema.isEmpty() || sequence.contains(".") ? sequence : schema + "." + sequence;
        }

        @Override
        public long[] reserve(Connection c) throws SQLException {
            if (increment == null) {
                increment = readIncrement(c);
            }
            long v;
            try (PreparedStatement ps = c.prepareStatement("VALUES NEXT VALUE FOR " + qualified());
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                v = rs.getLong(1);
            }
            return new long[] {v, increment};
        }

        private long readIncrement(Connection c) {
            String name = sequence;
            String sch = schema;
            int dot = sequence.lastIndexOf('.');
            if (dot > 0) {
                sch = sequence.substring(0, dot);
                name = sequence.substring(dot + 1);
            }
            String sql = "SELECT INCREMENT FROM SYSCAT.SEQUENCES WHERE SEQNAME = ? AND SEQSCHEMA = "
                    + (sch == null || sch.isEmpty() ? "CURRENT SCHEMA" : "?");
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, name.toUpperCase(Locale.ROOT));
                if (sch != null && !sch.isEmpty()) {
                    ps.setString(2, sch.toUpperCase(Locale.ROOT));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long inc = rs.getLong(1);
                        return inc > 0 ? inc : 1;
                    }
                }
            } catch (SQLException e) {
                // not DB2: try the SQL-standard catalog below
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES WHERE UPPER(SEQUENCE_NAME) = ?")) {
                ps.setString(1, name.toUpperCase(Locale.ROOT));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long inc = Long.parseLong(rs.getString(1).trim());
                        return inc > 0 ? inc : 1;
                    }
                }
            } catch (SQLException | RuntimeException e) {
                // no catalog access: one value per call is always safe
            }
            return 1;
        }
    }

    /** OpenJPA TimeSeededSeq. */
    static final class TimeSource {
        private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis());

        static long next() {
            return SEQ.incrementAndGet();
        }
    }

    static Serializable convert(long id, Class<?> idType) {
        if (idType == Long.class || idType == long.class) {
            return id;
        }
        if (idType == Integer.class || idType == int.class) {
            return Math.toIntExact(id);
        }
        if (idType == BigInteger.class) {
            return BigInteger.valueOf(id);
        }
        if (idType == BigDecimal.class) {
            return BigDecimal.valueOf(id);
        }
        if (idType == Short.class || idType == short.class) {
            if (id > Short.MAX_VALUE) {
                throw new HibernateException("id " + id + " does not fit into short");
            }
            return (short) id;
        }
        if (idType == String.class) {
            return Long.toString(id);
        }
        throw new HibernateException("Unsupported id type " + idType);
    }

    static String qualify(String schema, String table) {
        return schema == null || schema.isEmpty() || table.contains(".") ? table : schema + "." + table;
    }
}
