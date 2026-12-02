package io.github.openjpacompat.openjpa;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import javax.persistence.AttributeNode;
import javax.persistence.EntityGraph;
import javax.persistence.EntityManager;
import javax.persistence.LockModeType;
import javax.persistence.metamodel.Attribute;
import javax.persistence.metamodel.EntityType;

/** Fetch plan state; turned into JPA hints (load graph, lock mode, timeouts) when an operation runs. */
public class FetchPlanImpl implements JDBCFetchPlan {

    private final Set<String> groups = new LinkedHashSet<String>(Collections.singleton(GROUP_DEFAULT));
    private final Set<String> fields = new LinkedHashSet<String>();
    private final Map<String, Object> hints = new LinkedHashMap<String, Object>();
    private int maxFetchDepth = -1;
    private int fetchBatchSize = -1;
    private LockModeType readLockMode;
    private LockModeType writeLockMode;
    private int lockTimeout = -1;
    private int queryTimeout = -1;
    private FetchMode eagerFetchMode = FetchMode.PARALLEL;
    private FetchMode subclassFetchMode = FetchMode.JOIN;

    public FetchPlanImpl copy() {
        FetchPlanImpl c = new FetchPlanImpl();
        c.groups.clear();
        c.groups.addAll(groups);
        c.fields.addAll(fields);
        c.hints.putAll(hints);
        c.maxFetchDepth = maxFetchDepth;
        c.fetchBatchSize = fetchBatchSize;
        c.readLockMode = readLockMode;
        c.writeLockMode = writeLockMode;
        c.lockTimeout = lockTimeout;
        c.queryTimeout = queryTimeout;
        c.eagerFetchMode = eagerFetchMode;
        c.subclassFetchMode = subclassFetchMode;
        return c;
    }

    /** Hints for an operation whose root entity type is {@code root} (may be null). */
    public Map<String, Object> hints(EntityManager em, Class<?> root) {
        Map<String, Object> h = new LinkedHashMap<String, Object>(hints);
        if (lockTimeout >= 0) {
            h.put("javax.persistence.lock.timeout", lockTimeout);
        }
        if (queryTimeout >= 0) {
            h.put("javax.persistence.query.timeout", queryTimeout);
        }
        if (em != null && root != null) {
            EntityGraph<?> g = graph(em, root);
            if (g != null) {
                h.put("javax.persistence.loadgraph", g);
            }
        }
        return h;
    }

    public LockModeType readLock() {
        return readLockMode == null || readLockMode == LockModeType.NONE ? null : readLockMode;
    }

    private EntityGraph<?> graph(EntityManager em, Class<?> root) {
        EntityType<?> type;
        try {
            type = em.getMetamodel().entity(root);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Set<String> names = new LinkedHashSet<String>();
        for (String g : groups) {
            if (GROUP_DEFAULT.equals(g)) {
                continue;
            }
            if (GROUP_ALL.equals(g)) {
                for (Attribute<?, ?> a : type.getAttributes()) {
                    names.add(a.getName());
                }
                continue;
            }
            try {
                for (AttributeNode<?> n : em.getEntityGraph(g).getAttributeNodes()) {
                    names.add(n.getAttributeName());
                }
            } catch (IllegalArgumentException ignore) {
                // unknown group: nothing to fetch eagerly
            }
        }
        for (String f : fields) {
            int dot = f.lastIndexOf('.');
            String owner = dot < 0 ? null : f.substring(0, dot);
            String attr = dot < 0 ? f : f.substring(dot + 1);
            if (owner == null || isAssignable(owner, root)) {
                names.add(attr);
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        EntityGraph<?> graph = em.createEntityGraph(root);
        for (String n : names) {
            try {
                type.getAttribute(n);
                graph.addAttributeNodes(n);
            } catch (IllegalArgumentException ignore) {
                // attribute of a subclass / other type
            }
        }
        return graph.getAttributeNodes().isEmpty() ? null : graph;
    }

    private static boolean isAssignable(String owner, Class<?> root) {
        for (Class<?> c = root; c != null; c = c.getSuperclass()) {
            if (c.getName().equals(owner) || c.getSimpleName().equals(owner)) {
                return true;
            }
        }
        return false;
    }

    public boolean isEmpty() {
        return fields.isEmpty() && (groups.isEmpty() || groups.equals(Collections.singleton(GROUP_DEFAULT)))
                && readLock() == null && lockTimeout < 0 && queryTimeout < 0 && hints.isEmpty();
    }

    @Override public int getMaxFetchDepth() { return maxFetchDepth; }
    @Override public FetchPlan setMaxFetchDepth(int depth) { maxFetchDepth = depth; return this; }
    @Override public int getFetchBatchSize() { return fetchBatchSize; }
    @Override public FetchPlan setFetchBatchSize(int size) { fetchBatchSize = size; return this; }
    @Override public Set<String> getFetchGroups() { return Collections.unmodifiableSet(groups); }
    @Override public FetchPlan addFetchGroup(String group) { groups.add(group); return this; }
    @Override public FetchPlan addFetchGroups(String... gs) { groups.addAll(Arrays.asList(gs)); return this; }
    @Override public FetchPlan addFetchGroups(Collection<String> gs) { groups.addAll(gs); return this; }
    @Override public FetchPlan removeFetchGroup(String group) { groups.remove(group); return this; }
    @Override public FetchPlan removeFetchGroups(String... gs) { groups.removeAll(Arrays.asList(gs)); return this; }
    @Override public FetchPlan removeFetchGroups(Collection<String> gs) { groups.removeAll(gs); return this; }
    @Override public FetchPlan clearFetchGroups() { groups.clear(); return this; }
    @Override public FetchPlan resetFetchGroups() { groups.clear(); groups.add(GROUP_DEFAULT); return this; }
    @Override public Set<String> getFields() { return Collections.unmodifiableSet(fields); }
    @Override public boolean hasField(String field) { return fields.contains(field); }
    @Override public FetchPlan addField(String field) { fields.add(field); return this; }
    @Override public FetchPlan addField(Class<?> cls, String field) { fields.add(cls.getName() + "." + field); return this; }
    @Override public FetchPlan addFields(String... fs) { fields.addAll(Arrays.asList(fs)); return this; }
    @Override public FetchPlan addFields(Class<?> cls, String... fs) { for (String f : fs) { addField(cls, f); } return this; }
    @Override public FetchPlan addFields(Collection<String> fs) { fields.addAll(fs); return this; }
    @Override public FetchPlan removeField(String field) { fields.remove(field); return this; }
    @Override public FetchPlan removeField(Class<?> cls, String field) { fields.remove(cls.getName() + "." + field); return this; }
    @Override public FetchPlan removeFields(String... fs) { fields.removeAll(Arrays.asList(fs)); return this; }
    @Override public FetchPlan clearFields() { fields.clear(); return this; }
    @Override public LockModeType getReadLockMode() { return readLockMode; }
    @Override public FetchPlan setReadLockMode(LockModeType mode) { readLockMode = mode; return this; }
    @Override public LockModeType getWriteLockMode() { return writeLockMode; }
    @Override public FetchPlan setWriteLockMode(LockModeType mode) { writeLockMode = mode; return this; }
    @Override public int getLockTimeout() { return lockTimeout; }
    @Override public FetchPlan setLockTimeout(int timeout) { lockTimeout = timeout; return this; }
    @Override public int getQueryTimeout() { return queryTimeout; }
    @Override public FetchPlan setQueryTimeout(int timeout) { queryTimeout = timeout; return this; }
    @Override public FetchPlan setHint(String key, Object value) { hints.put(key, value); return this; }
    @Override public FetchMode getEagerFetchMode() { return eagerFetchMode; }
    @Override public JDBCFetchPlan setEagerFetchMode(FetchMode mode) { eagerFetchMode = mode; return this; }
    @Override public FetchMode getSubclassFetchMode() { return subclassFetchMode; }
    @Override public JDBCFetchPlan setSubclassFetchMode(FetchMode mode) { subclassFetchMode = mode; return this; }
}
