package io.github.openjpacompat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Translates OpenJPA configuration properties (from persistence.xml, application.properties,
 * custom JpaBaseConfiguration#getVendorProperties, ...) into Hibernate settings at runtime,
 * and adds the Hibernate defaults that reproduce OpenJPA behaviour.
 *
 * <p>Explicit Hibernate settings always win over translated ones; translated ones win over defaults.
 */
public final class OpenJpaPropertyTranslator {

    private static final Logger LOG = LoggerFactory.getLogger(OpenJpaPropertyTranslator.class);

    private static final String BOOT_PHYSICAL_1 = "org.springframework.boot.orm.jpa.hibernate.SpringPhysicalNamingStrategy";
    private static final String BOOT_PHYSICAL_2 = "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy";
    private static final String BOOT_IMPLICIT = "org.springframework.boot.orm.jpa.hibernate.SpringImplicitNamingStrategy";

    /** OpenJPA keys that only tune caching/performance/enhancement and have no functional Hibernate equivalent. */
    private static final String[] IGNORED_PREFIXES = {
        "openjpa.Log", "openjpa.DataCache", "openjpa.QueryCache", "openjpa.RemoteCommitProvider", "openjpa.QueryCompilationCache",
        "openjpa.jdbc.QuerySQLCache", "openjpa.jdbc.FinderCache", "openjpa.Multithreaded", "openjpa.RetainState",
        "openjpa.RestoreState", "openjpa.Optimistic", "openjpa.AutoClear", "openjpa.AutoDetach", "openjpa.DetachState",
        "openjpa.IgnoreChanges", "openjpa.NontransactionalRead", "openjpa.NontransactionalWrite", "openjpa.FlushBeforeQueries",
        "openjpa.RuntimeUnenhancedClasses", "openjpa.DynamicEnhancementAgent", "openjpa.MetaDataFactory",
        "openjpa.MetaDataRepository", "openjpa.InitializeEagerly", "openjpa.BrokerImpl", "openjpa.BrokerFactory",
        "openjpa.ClassResolver", "openjpa.Id", "openjpa.ConnectionRetainMode", "openjpa.jdbc.EagerFetchMode",
        "openjpa.jdbc.SubclassFetchMode", "openjpa.jdbc.ResultSetType", "openjpa.jdbc.FetchDirection", "openjpa.jdbc.LRSSize",
        "openjpa.jdbc.UpdateManager", "openjpa.jdbc.SchemaFactory", "openjpa.jdbc.Schemas", "openjpa.jdbc.SQLFactory",
        "openjpa.jdbc.DriverDataSource", "openjpa.ReadLockLevel", "openjpa.WriteLockLevel", "openjpa.FetchGroups",
        "openjpa.OrphanedKeyAction", "openjpa.Compatibility", "openjpa.Specification", "openjpa.InverseManager",
        "openjpa.ProxyManager", "openjpa.DataCacheMode", "openjpa.DataCacheManager", "openjpa.DataCacheTimeout",
        "openjpa.EntityManagerFactoryPool", "openjpa.ManagedRuntime", "openjpa.ConnectionFactoryMode", "openjpa.ConnectionFactoryName",
        "openjpa.ConnectionFactory2", "openjpa.Connection2", "openjpa.jdbc.QueryCompilationCache", "openjpa.LockManager",
        "openjpa.SavepointManager", "openjpa.jdbc.MappingDefaults", "openjpa.Callbacks", "openjpa.Instrumentation",
        "openjpa.PostLoadOnMerge", "openjpa.RefreshFromDataCache", "openjpa.ConnectionProperties", "openjpa.jdbc.DBDictionary",
    };

    private OpenJpaPropertyTranslator() {
    }

    /** Result of a translation: new settings + problems that cannot be reproduced. */
    public static final class Result {
        public final Map<String, Object> settings;
        public final List<String> blockers;

        Result(Map<String, Object> settings, List<String> blockers) {
            this.settings = settings;
            this.blockers = blockers;
        }
    }

    public static Properties translate(Properties in) {
        Properties out = new Properties();
        Map<String, Object> asMap = new LinkedHashMap<String, Object>();
        for (String k : in.stringPropertyNames()) {
            asMap.put(k, in.getProperty(k));
        }
        for (Map.Entry<?, ?> e : in.entrySet()) {
            asMap.put(String.valueOf(e.getKey()), e.getValue());
        }
        Result r = translate(asMap);
        failOnBlockers(r, asMap);
        for (Map.Entry<String, Object> e : r.settings.entrySet()) {
            if (e.getValue() != null) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    /** Translates openjpa.* keys; all other keys are copied unchanged. */
    public static Result translate(Map<?, ?> in) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        Map<String, Object> translated = new LinkedHashMap<String, Object>();
        List<String> blockers = new ArrayList<String>();
        if (in != null) {
            for (Map.Entry<?, ?> e : in.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (key.startsWith("openjpa.")) {
                    translateOne(key, e.getValue(), translated, blockers);
                } else {
                    out.put(key, e.getValue());
                }
            }
        }
        for (Map.Entry<String, Object> e : translated.entrySet()) {
            if (!out.containsKey(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return new Result(out, blockers);
    }

    static void failOnBlockers(Result r, Map<?, ?> settings) {
        if (r.blockers.isEmpty()) {
            return;
        }
        String msg = "OpenJPA settings that Hibernate cannot reproduce: " + r.blockers
                + " (set " + CompatSettings.STRICT + "=false to start anyway)";
        if (CompatSettings.flag(settings, CompatSettings.STRICT, true) && CompatSettings.flag(r.settings, CompatSettings.STRICT, true)) {
            throw new IllegalStateException(msg);
        }
        LOG.warn(msg);
    }

    /**
     * Adds Hibernate defaults that reproduce OpenJPA behaviour unless the user configured them.
     * {@code existing} are the settings already known to Hibernate (e.g. persistence.xml properties).
     */
    public static void applyDefaults(Map<String, Object> map, Map<?, ?> existing) {
        // names exactly as OpenJPA: no camelCase -> snake_case (Boot default), JPA-spec implicit names
        Object physical = lookup(map, existing, "hibernate.physical_naming_strategy");
        if (physical == null || isBootDefault(physical, BOOT_PHYSICAL_1) || isBootDefault(physical, BOOT_PHYSICAL_2)) {
            map.put("hibernate.physical_naming_strategy", CatalogAwarePhysicalNamingStrategy.class.getName());
        }
        Object implicit = lookup(map, existing, "hibernate.implicit_naming_strategy");
        if (implicit == null || isBootDefault(implicit, BOOT_IMPLICIT)) {
            map.put("hibernate.implicit_naming_strategy", "org.hibernate.boot.model.naming.ImplicitNamingStrategyLegacyJpaImpl");
        }
        def(map, existing, "hibernate.id.new_generator_mappings", "true");
        // sequence/table blocks [value, value + allocationSize) like OpenJPA
        def(map, existing, "hibernate.id.optimizer.pooled.preferred", "pooled-lo");
        // OpenJPA orders statements by foreign keys -> persist order does not matter
        def(map, existing, "hibernate.order_inserts", "true");
        def(map, existing, "hibernate.order_updates", "true");
        def(map, existing, "hibernate.jdbc.batch_versioned_data", "true");
        // OpenJPA checks not-null fields at flush, Hibernate at persist(): the compat flush listener checks instead
        def(map, existing, "hibernate.check_nullability", "false");
        // OpenJPA returns an empty instance for an @Embedded whose columns are all NULL
        def(map, existing, "hibernate.create_empty_composites.enabled", "true");
        // OpenJPA never throws on lazy state outside a transaction
        def(map, existing, "hibernate.enable_lazy_load_no_trans", "true");
        // with build-time enhancement: real entity classes instead of proxies (like OpenJPA)
        def(map, existing, "hibernate.bytecode.allow_enhancement_as_proxy", "true");
        // lets the migration test inspect the mapping
        def(map, existing, "hibernate.integrator_provider", MetadataCapture.class.getName());
    }

    private static boolean isBootDefault(Object value, String className) {
        String s = value instanceof Class ? ((Class<?>) value).getName()
                : value instanceof String ? (String) value : value.getClass().getName();
        return className.equals(s);
    }

    private static Object lookup(Map<String, Object> map, Map<?, ?> existing, String key) {
        Object v = map.get(key);
        if (v == null && existing != null) {
            v = existing.get(key);
        }
        return v;
    }

    private static void def(Map<String, Object> map, Map<?, ?> existing, String key, Object value) {
        if (lookup(map, existing, key) == null) {
            map.put(key, value);
        }
    }

    private static void translateOne(String key, Object rawValue, Map<String, Object> out, List<String> blockers) {
        String value = rawValue == null ? "" : rawValue.toString().trim();
        switch (key) {
            case "openjpa.ConnectionURL":
                out.put("javax.persistence.jdbc.url", value);
                return;
            case "openjpa.ConnectionUserName":
                out.put("javax.persistence.jdbc.user", value);
                return;
            case "openjpa.ConnectionPassword":
                out.put("javax.persistence.jdbc.password", value);
                return;
            case "openjpa.ConnectionDriverName":
                out.put("javax.persistence.jdbc.driver", value);
                return;
            case "openjpa.ConnectionFactoryProperties": {
                Map<String, String> p = PluginString.parse(value).props;
                String qt = p.get("QueryTimeout");
                if (qt != null) {
                    out.put("javax.persistence.query.timeout", qt);
                }
                return;
            }
            case "openjpa.jdbc.Schema":
                out.put("hibernate.default_schema", value);
                return;
            case "openjpa.Sequence":
                translateSequence(value, out, blockers);
                return;
            case "openjpa.jdbc.SynchronizeMappings": {
                String action = PluginString.parse(value).name.toLowerCase(Locale.ROOT);
                if (action.startsWith("buildschema") || action.contains("add")) {
                    out.put("hibernate.hbm2ddl.auto", "update");
                } else if (action.contains("validate")) {
                    out.put("hibernate.hbm2ddl.auto", "validate");
                }
                return;
            }
            case "openjpa.jdbc.TransactionIsolation":
                if (!value.isEmpty() && !"default".equalsIgnoreCase(value)) {
                    out.put(CompatSettings.ISOLATION, value);
                    out.put("hibernate.connection.provider_class", IsolationConnectionProvider.class.getName());
                }
                return;
            case "openjpa.LockTimeout":
                out.put("javax.persistence.lock.timeout", value);
                return;
            case "openjpa.QueryTimeout":
                out.put("javax.persistence.query.timeout", value);
                return;
            case "openjpa.FetchBatchSize":
                if (!value.startsWith("-") && !"0".equals(value)) {
                    out.put("hibernate.jdbc.fetch_size", value);
                }
                return;
            case "openjpa.MaxFetchDepth":
                if (!value.startsWith("-")) {
                    out.put("hibernate.max_fetch_depth", value);
                }
                return;
            case "openjpa.TransactionMode":
                if ("managed".equalsIgnoreCase(value)) {
                    blockers.add(key + "=managed (JTA): configure Hibernate JTA explicitly");
                }
                return;
            default:
                break;
        }
        if (key.equals("openjpa.LockManager") && value.toLowerCase(Locale.ROOT).contains("pessimistic")) {
            blockers.add(key + "=" + value + " (every read takes a DB lock in OpenJPA; Hibernate is optimistic by default)");
            return;
        }
        if (key.equals("openjpa.jdbc.MappingDefaults")) {
            Map<String, String> p = PluginString.parse(value).props;
            for (String k : p.keySet()) {
                if (!k.endsWith("DeleteAction") && !k.endsWith("ForeignKeyDeleteAction") && !k.equals("IndexLogicalForeignKeys")
                        && !k.equals("IndexDiscriminator") && !k.equals("IndexVersion") && !k.equals("ForeignKeyDeleteAction")) {
                    blockers.add(key + " option " + k + "=" + p.get(k) + " changes the mapping");
                }
            }
            return;
        }
        if (key.equals("openjpa.jdbc.DBDictionary")) {
            String name = PluginString.parse(value).name.toLowerCase(Locale.ROOT);
            if (name.contains("db2")) {
                out.put("hibernate.dialect", "org.hibernate.dialect.DB297Dialect");
            }
            return;
        }
        for (String prefix : IGNORED_PREFIXES) {
            if (key.startsWith(prefix)) {
                LOG.debug("OpenJPA setting {} has no functional Hibernate equivalent, ignored", key);
                return;
            }
        }
        LOG.warn("Unknown OpenJPA setting {}={} ignored", key, value);
    }

    private static void translateSequence(String value, Map<String, Object> out, List<String> blockers) {
        PluginString ps = PluginString.parse(value);
        String type = ps.name.toLowerCase(Locale.ROOT);
        Map<String, String> p = ps.props;
        if (type.isEmpty() || type.equals("table") || type.endsWith("tablejdbcseq") && !type.contains("class") && !type.contains("value")) {
            out.put(CompatSettings.SYSTEM_TYPE, "table");
        } else if (type.equals("class-table") || type.endsWith("classtablejdbcseq")) {
            out.put(CompatSettings.SYSTEM_TYPE, "class-table");
        } else if (type.equals("native") || type.endsWith("nativejdbcseq")) {
            out.put(CompatSettings.SYSTEM_TYPE, "native");
        } else if (type.equals("time") || type.endsWith("timeseededseq")) {
            out.put(CompatSettings.SYSTEM_TYPE, "time");
        } else {
            blockers.add("openjpa.Sequence=" + value + " (custom sequence implementation)");
            return;
        }
        copy(p, "Table", out, CompatSettings.SYSTEM + "table");
        copy(p, "PrimaryKeyColumn", out, CompatSettings.SYSTEM + "pk-column");
        copy(p, "SequenceColumn", out, CompatSettings.SYSTEM + "value-column");
        copy(p, "PrimaryKeyValue", out, CompatSettings.SYSTEM + "pk-value");
        copy(p, "Allocate", out, CompatSettings.SYSTEM + "allocate");
        copy(p, "InitialValue", out, CompatSettings.SYSTEM + "initial-value");
        copy(p, "Sequence", out, CompatSettings.SYSTEM + "sequence");
        copy(p, "UseAliases", out, CompatSettings.SYSTEM + "use-aliases");
        copy(p, "IgnoreUnmapped", out, CompatSettings.SYSTEM + "ignore-unmapped");
        if (p.containsKey("Increment") && !p.containsKey("Allocate") && !"native".equals(out.get(CompatSettings.SYSTEM_TYPE))) {
            out.put(CompatSettings.SYSTEM + "allocate", p.get("Increment"));
        }
    }

    private static void copy(Map<String, String> p, String from, Map<String, Object> out, String to) {
        String v = p.get(from);
        if (v != null && !v.isEmpty()) {
            out.put(to, v);
        }
    }

    /** OpenJPA plugin string: {@code name(Key=Value, Key2=Value2)}. */
    static final class PluginString {
        final String name;
        final Map<String, String> props;

        private PluginString(String name, Map<String, String> props) {
            this.name = name;
            this.props = props;
        }

        static PluginString parse(String s) {
            s = s == null ? "" : s.trim();
            Map<String, String> props = new LinkedHashMap<String, String>();
            int open = s.indexOf('(');
            String name = open < 0 ? s : s.substring(0, open).trim();
            String body = open < 0 ? (s.contains("=") ? s : "") : s.substring(open + 1, s.lastIndexOf(')') > open ? s.lastIndexOf(')') : s.length());
            if (open < 0 && s.contains("=")) {
                name = "";
            }
            int depth = 0;
            StringBuilder cur = new StringBuilder();
            List<String> parts = new ArrayList<String>();
            for (char c : body.toCharArray()) {
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                if ((c == ',' || c == ' ') && depth == 0 && cur.indexOf("=") > 0 && endsValue(cur, c)) {
                    parts.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
                cur.append(c);
            }
            if (cur.length() > 0) {
                parts.add(cur.toString());
            }
            for (String part : parts) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    props.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim().replaceAll("^\"|\"$", ""));
                }
            }
            return new PluginString(name, props);
        }

        private static boolean endsValue(StringBuilder cur, char c) {
            if (c == ',') {
                return true;
            }
            // space separates "A=1 B=2" style, but not "A = 1"
            String t = cur.toString().trim();
            return !t.endsWith("=") && t.indexOf('=') < t.length() - 1;
        }
    }
}
