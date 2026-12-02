package io.github.openjpacompat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.hibernate.boot.model.naming.Identifier;
import org.hibernate.boot.model.naming.PhysicalNamingStrategyStandardImpl;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Names exactly as written (like OpenJPA, no camelCase to snake_case). If a name does not exist in the
 * real schema, it is resolved to the variant OpenJPA's DBDictionary would have produced, as long as
 * exactly one such variant exists: reserved words get a numeric suffix (ORDER -> ORDER0), names longer
 * than the dictionary limit are truncated, and underscore/no-underscore variants are matched.
 * Every substitution is logged.
 */
public class CatalogAwarePhysicalNamingStrategy extends PhysicalNamingStrategyStandardImpl {

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(CatalogAwarePhysicalNamingStrategy.class);

    @Override
    public Identifier toPhysicalTableName(Identifier name, JdbcEnvironment context) {
        DbCatalog c = DbCatalog.current();
        return c == null ? name : resolve(name, c.tables, "table");
    }

    @Override
    public Identifier toPhysicalColumnName(Identifier name, JdbcEnvironment context) {
        DbCatalog c = DbCatalog.current();
        return c == null ? name : resolve(name, c.columns, "column");
    }

    @Override
    public Identifier toPhysicalSequenceName(Identifier name, JdbcEnvironment context) {
        DbCatalog c = DbCatalog.current();
        return c == null || c.sequences.isEmpty() ? name : resolve(name, c.sequences, "sequence");
    }

    static Identifier resolve(Identifier name, Set<String> known, String kind) {
        if (name == null || name.isQuoted() || known.isEmpty()) {
            return name;
        }
        String upper = name.getText().toUpperCase(Locale.ROOT);
        if (known.contains(upper)) {
            return name;
        }
        List<String> hits = new ArrayList<String>();
        for (String candidate : candidates(upper)) {
            if (known.contains(candidate)) {
                hits.add(candidate);
            }
        }
        if (hits.size() == 1) {
            LOG.warn("OpenJPA compat: {} {} not found in the schema, using {}", kind, upper, hits.get(0));
            return Identifier.toIdentifier(hits.get(0));
        }
        return name;
    }

    static Set<String> candidates(String upper) {
        Set<String> c = new LinkedHashSet<String>();
        for (int i = 0; i < 10; i++) {
            c.add(upper + i);
        }
        c.add(upper.replace("_", ""));
        for (int len : new int[] {18, 30, 128}) {
            if (upper.length() > len) {
                c.add(upper.substring(0, len));
            }
        }
        c.remove(upper);
        return c;
    }
}
