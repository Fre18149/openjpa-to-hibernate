package io.github.openjpacompat.migrationtest;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Blob;
import java.sql.Clob;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.persistence.EntityManager;
import javax.persistence.PersistenceUnitUtil;
import javax.persistence.Query;
import javax.persistence.metamodel.Attribute;
import javax.persistence.metamodel.EmbeddableType;
import javax.persistence.metamodel.EntityType;
import javax.persistence.metamodel.ManagedType;
import javax.persistence.metamodel.PluralAttribute;
import javax.persistence.metamodel.SingularAttribute;
import javax.persistence.metamodel.Type;

/**
 * Provider-neutral read snapshot (plain JPA 2.0 API, runs on OpenJPA and on Hibernate).
 * For the first N rows of every entity it records, via JPQL projections only (no lazy loading, no proxies):
 * the concrete type, every basic attribute (also inside embeddables), the id of every to-one target
 * and the sorted ids/values of every collection. Two snapshots of the same database taken with OpenJPA
 * and with Hibernate must be identical; any difference is a mapping difference.
 *
 * Line format: entity TAB id TAB attribute-path TAB value
 */
public final class EntityReadSnapshot {

    private EntityReadSnapshot() {
    }

    public static List<String> capture(EntityManager em, int maxRows) {
        List<String> lines = new ArrayList<String>();
        List<EntityType<?>> types = new ArrayList<EntityType<?>>(em.getMetamodel().getEntities());
        Collections.sort(types, new Comparator<EntityType<?>>() {
            @Override
            public int compare(EntityType<?> a, EntityType<?> b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (EntityType<?> et : types) {
            captureEntity(em, et, maxRows, lines);
        }
        Collections.sort(lines);
        return lines;
    }

    private static void captureEntity(EntityManager em, EntityType<?> et, int maxRows, List<String> lines) {
        String ent = et.getName();
        SingularAttribute<?, ?> id = idAttribute(et);
        if (id == null || id.getType().getPersistenceType() != Type.PersistenceType.BASIC) {
            lines.add(ent + "\t-\t-\tSKIPPED composite id");
            return;
        }
        String idName = id.getName();
        List<?> ids;
        try {
            ids = em.createQuery("select e." + idName + " from " + ent + " e order by e." + idName).setMaxResults(maxRows).getResultList();
        } catch (RuntimeException ex) {
            lines.add(ent + "\t-\t-\tERROR " + describe(ex));
            return;
        }
        if (ids.isEmpty()) {
            return;
        }
        String from = " from " + ent + " e ";
        String where = " where e." + idName + " in :ids";
        run(em, lines, ent, "@type", "select e." + idName + ", TYPE(e)" + from + where, ids, false);
        for (Attribute<?, ?> a : sorted(et.getAttributes())) {
            if (a.getName().equals(idName)) {
                continue;
            }
            String n = a.getName();
            if (a instanceof PluralAttribute) {
                PluralAttribute<?, ?, ?> pa = (PluralAttribute<?, ?, ?>) a;
                Type<?> el = pa.getElementType();
                String join = from + "join e." + n + " c" + where;
                if (pa.getCollectionType() == PluralAttribute.CollectionType.MAP) {
                    String value = el.getPersistenceType() == Type.PersistenceType.ENTITY
                            ? "VALUE(c)." + idName((EntityType<?>) el) : "VALUE(c)";
                    run(em, lines, ent, n + "{map}", "select e." + idName + ", KEY(c), " + value + join, ids, true);
                } else if (el.getPersistenceType() == Type.PersistenceType.ENTITY) {
                    run(em, lines, ent, n + "[]", "select e." + idName + ", c." + idName((EntityType<?>) el) + join, ids, true);
                } else if (el.getPersistenceType() == Type.PersistenceType.EMBEDDABLE) {
                    for (String[] leaf : leaves((ManagedType<?>) el, "c", n + "[]")) {
                        run(em, lines, ent, leaf[1], "select e." + idName + ", " + leaf[0] + join, ids, true);
                    }
                } else {
                    run(em, lines, ent, n + "[]", "select e." + idName + ", c" + join, ids, true);
                }
            } else {
                SingularAttribute<?, ?> sa = (SingularAttribute<?, ?>) a;
                Type.PersistenceType pt = sa.getType().getPersistenceType();
                if (pt == Type.PersistenceType.ENTITY) {
                    run(em, lines, ent, n + ".id", "select e." + idName + ", t." + idName((EntityType<?>) sa.getType())
                            + from + "left join e." + n + " t" + where, ids, false);
                } else if (pt == Type.PersistenceType.EMBEDDABLE) {
                    for (String[] leaf : leaves((ManagedType<?>) sa.getType(), "e." + n, n)) {
                        run(em, lines, ent, leaf[1], "select e." + idName + ", " + leaf[0] + from + where, ids, false);
                    }
                } else {
                    run(em, lines, ent, n, "select e." + idName + ", e." + n + from + where, ids, false);
                }
            }
        }
    }

    /** {jpql-expression, label} for every basic leaf of an embeddable (nested embeddables flattened). */
    private static List<String[]> leaves(ManagedType<?> type, String path, String label) {
        List<String[]> out = new ArrayList<String[]>();
        for (Attribute<?, ?> a : sorted(type.getAttributes())) {
            if (a instanceof PluralAttribute) {
                continue;
            }
            SingularAttribute<?, ?> sa = (SingularAttribute<?, ?>) a;
            if (sa.getType() instanceof EmbeddableType) {
                out.addAll(leaves((ManagedType<?>) sa.getType(), path + "." + a.getName(), label + "." + a.getName()));
            } else if (sa.getType().getPersistenceType() == Type.PersistenceType.ENTITY) {
                out.add(new String[] {path + "." + a.getName() + "." + idName((EntityType<?>) sa.getType()), label + "." + a.getName() + ".id"});
            } else {
                out.add(new String[] {path + "." + a.getName(), label + "." + a.getName()});
            }
        }
        return out;
    }

    private static void run(EntityManager em, List<String> lines, String ent, String attr, String jpql, List<?> ids, boolean multi) {
        List<?> rows;
        try {
            Query q = em.createQuery(jpql);
            q.setParameter("ids", ids);
            rows = q.getResultList();
        } catch (RuntimeException ex) {
            lines.add(ent + "\t*\t" + attr + "\tERROR " + describe(ex));
            return;
        }
        PersistenceUnitUtil util = em.getEntityManagerFactory().getPersistenceUnitUtil();
        Map<String, List<String>> byId = new TreeMap<String, List<String>>();
        for (Object row : rows) {
            Object[] r = (Object[]) row;
            String id = norm(r[0], util);
            String value = r.length == 3 ? norm(r[1], util) + "=" + norm(r[2], util) : norm(r[1], util);
            List<String> l = byId.get(id);
            if (l == null) {
                l = new ArrayList<String>();
                byId.put(id, l);
            }
            l.add(value);
        }
        if (multi) {
            for (Object idObj : ids) {
                String id = norm(idObj, util);
                if (!byId.containsKey(id)) {
                    byId.put(id, new ArrayList<String>());
                }
            }
        }
        for (Map.Entry<String, List<String>> e : byId.entrySet()) {
            List<String> v = e.getValue();
            Collections.sort(v);
            lines.add(ent + "\t" + e.getKey() + "\t" + attr + "\t" + (multi ? v.toString() : v.isEmpty() ? "<null>" : v.get(0)));
        }
    }

    static String norm(Object v, PersistenceUnitUtil util) {
        if (v == null) {
            return "<null>";
        }
        if (v instanceof BigDecimal) {
            BigDecimal d = ((BigDecimal) v).stripTrailingZeros();
            return d.signum() == 0 ? "0" : d.toPlainString();
        }
        if (v instanceof Number) {
            if (v instanceof Double || v instanceof Float) {
                return norm(new BigDecimal(v.toString()), util);
            }
            return new BigInteger(v.toString()).toString();
        }
        if (v instanceof java.sql.Date || v instanceof java.sql.Time) {
            return v.toString();
        }
        if (v instanceof java.util.Date) {
            return "t" + ((java.util.Date) v).getTime();
        }
        if (v instanceof Calendar) {
            return "t" + ((Calendar) v).getTimeInMillis();
        }
        if (v instanceof Enum) {
            return ((Enum<?>) v).name();
        }
        if (v instanceof Class) {
            return ((Class<?>) v).getSimpleName();
        }
        if (v instanceof byte[]) {
            return "bytes:" + ((byte[]) v).length + ":" + sha((byte[]) v);
        }
        if (v instanceof char[]) {
            return new String((char[]) v);
        }
        if (v instanceof Character || v instanceof Boolean || v instanceof String) {
            return v.toString().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        }
        try {
            if (v instanceof Blob) {
                Blob b = (Blob) v;
                return norm(b.getBytes(1, (int) b.length()), util);
            }
            if (v instanceof Clob) {
                Clob c = (Clob) v;
                return norm(c.getSubString(1, (int) c.length()), util);
            }
        } catch (Exception e) {
            return "<lob unreadable>";
        }
        if (v instanceof Collection) {
            List<String> l = new ArrayList<String>();
            for (Object o : (Collection<?>) v) {
                l.add(norm(o, util));
            }
            Collections.sort(l);
            return l.toString();
        }
        try {
            Object id = util.getIdentifier(v);
            if (id != null) {
                return "ref:" + norm(id, util);
            }
        } catch (RuntimeException notAnEntity) {
            // fall through
        }
        String s = v.toString();
        int last = s.lastIndexOf('.');
        return v.getClass().getName().startsWith("java.") ? s : s.substring(last + 1);
    }

    private static String sha(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return new String(b, StandardCharsets.ISO_8859_1).hashCode() + "";
        }
    }

    private static SingularAttribute<?, ?> idAttribute(EntityType<?> et) {
        if (!et.hasSingleIdAttribute()) {
            return null;
        }
        for (SingularAttribute<?, ?> a : et.getSingularAttributes()) {
            if (a.isId()) {
                return a;
            }
        }
        return null;
    }

    private static String idName(EntityType<?> et) {
        SingularAttribute<?, ?> a = idAttribute(et);
        return a == null ? "id" : a.getName();
    }

    private static <A extends Attribute<?, ?>> List<A> sorted(Collection<A> in) {
        List<A> l = new ArrayList<A>(in);
        Collections.sort(l, new Comparator<A>() {
            @Override
            public int compare(A a, A b) {
                return a.getName().compareTo(b.getName());
            }
        });
        return l;
    }

    private static String describe(Throwable ex) {
        Throwable t = ex;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = String.valueOf(t.getMessage()).replace('\t', ' ').replace('\n', ' ');
        return t.getClass().getSimpleName() + ": " + (m.length() > 200 ? m.substring(0, 200) : m);
    }

    /** Compares two snapshots; returns human-readable differences (empty = identical). */
    public static List<String> diff(List<String> baseline, List<String> current) {
        Map<String, String> a = index(baseline);
        Map<String, String> b = index(current);
        List<String> out = new ArrayList<String>();
        for (Map.Entry<String, String> e : a.entrySet()) {
            String now = b.get(e.getKey());
            String before = e.getValue();
            if (before.startsWith("ERROR") || before.startsWith("SKIPPED")) {
                continue; // OpenJPA could not read it either
            }
            if (now == null) {
                out.add(e.getKey() + ": OpenJPA=" + before + " Hibernate=<missing>");
            } else if (!now.equals(before)) {
                out.add(e.getKey() + ": OpenJPA=" + before + " Hibernate=" + now);
            }
        }
        return out;
    }

    private static Map<String, String> index(List<String> lines) {
        Map<String, String> m = new TreeMap<String, String>();
        for (String l : lines) {
            int last = l.lastIndexOf('\t');
            if (last > 0) {
                m.put(l.substring(0, last), l.substring(last + 1));
            }
        }
        return m;
    }
}
