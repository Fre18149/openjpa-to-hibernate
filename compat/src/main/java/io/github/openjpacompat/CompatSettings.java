package io.github.openjpacompat;

import java.util.Map;
import java.util.Properties;

/** Setting keys of the compatibility layer (all can be set as spring.jpa.properties.&lt;key&gt;). */
public final class CompatSettings {

    private CompatSettings() {
    }

    /** Prefix of all settings of this layer. */
    public static final String PREFIX = "idcompat.";

    /** Unproxy entities returned by find/merge/queries (default true). */
    public static final String UNPROXY = "idcompat.unproxy.enabled";
    /** Resolve table/column names against the real DB catalog (OpenJPA renamed reserved words etc.). Default true. */
    public static final String CATALOG_NAMING = "idcompat.naming.catalog-aware";
    /** Fail at startup on OpenJPA settings that cannot be reproduced (default true). */
    public static final String STRICT = "idcompat.strict";
    /** JDBC isolation level applied to every connection Hibernate uses (from openjpa.jdbc.TransactionIsolation). */
    public static final String ISOLATION = "idcompat.isolation";
    /** Jackson: load lazy state while serializing (default true = OpenJPA behaviour inside a transaction/OSIV). */
    public static final String JACKSON_FORCE_LAZY = "idcompat.jackson.force-lazy-loading";

    /** System sequence (openjpa.Sequence). */
    public static final String SYSTEM = "idcompat.system.";
    public static final String SYSTEM_TYPE = SYSTEM + "type";

    static String get(Map<?, ?> settings, String key, String def) {
        Object v = settings == null ? null : settings.get(key);
        if (v == null) {
            return def;
        }
        String s = v.toString().trim();
        return s.isEmpty() ? def : s;
    }

    static String get(Properties local, Map<?, ?> settings, String localKey, String globalKey, String def) {
        if (local != null) {
            String v = local.getProperty(localKey);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return get(settings, globalKey, def);
    }

    static boolean flag(Map<?, ?> settings, String key, boolean def) {
        return Boolean.parseBoolean(get(settings, key, Boolean.toString(def)));
    }
}
