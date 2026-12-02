package io.github.openjpacompat;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hibernate.action.internal.AbstractEntityInsertAction;
import org.hibernate.PropertyValueException;
import org.hibernate.action.internal.EntityDeleteAction;
import org.hibernate.action.internal.EntityUpdateAction;
import org.hibernate.engine.internal.ForeignKeys;
import org.hibernate.engine.spi.ActionQueue;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.ExecutableList;
import org.hibernate.engine.spi.PersistenceContext;
import org.hibernate.event.spi.EventSource;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.proxy.HibernateProxy;
import org.hibernate.type.ManyToOneType;
import org.hibernate.type.Type;
import org.hibernate.type.TypeHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adjusts the queued actions right before Hibernate executes a flush, to behave like OpenJPA's UpdateManager:
 * <ul>
 *   <li>an entity that was persisted and removed again before the flush produces no SQL at all
 *       (Hibernate would INSERT and then DELETE it)</li>
 *   <li>DELETEs run in foreign-key order (rows that reference others first), whatever order remove() was
 *       called in. DB2 has no deferred constraints, so Hibernate's call order would fail with SQLCODE -532.</li>
 * </ul>
 */
final class FlushOrdering {

    private static final Logger LOG = LoggerFactory.getLogger(FlushOrdering.class);
    private static final Field INSERTIONS = field("insertions");
    private static final Field DELETIONS = field("deletions");
    private static final Field UPDATES = field("updates");

    private FlushOrdering() {
    }

    private static Field field(String name) {
        try {
            Field f = ActionQueue.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Exception e) {
            LOG.warn("OpenJPA compat: ActionQueue.{} not accessible, flush ordering disabled: {}", name, e.toString());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T get(Field f, ActionQueue q) {
        try {
            return f == null ? null : (T) f.get(q);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    static void prepare(EventSource session, boolean cancelInsertDelete, boolean orderDeletes, boolean finalStateInsert, boolean checkNulls) {
        ActionQueue q = session.getActionQueue();
        ExecutableList<AbstractEntityInsertAction> insertions = get(INSERTIONS, q);
        ExecutableList<EntityDeleteAction> deletions = get(DELETIONS, q);
        ExecutableList<EntityUpdateAction> updates = get(UPDATES, q);
        boolean hasDeletes = deletions != null && !deletions.isEmpty();
        if (cancelInsertDelete && hasDeletes) {
            cancelInsertDeletePairs(session, q, insertions, deletions);
        }
        if (orderDeletes && hasDeletes) {
            dropForeignKeyNulling(deletions, updates);
        }
        if (finalStateInsert) {
            refreshInserts(session, insertions, updates, checkNulls);
        }
        if (orderDeletes && deletions != null && deletions.size() > 1) {
            orderDeletes(session, deletions);
        }
    }

    /**
     * Removing a parent before its child makes Hibernate UPDATE the child's foreign key to NULL before deleting
     * both (fails for NOT NULL foreign keys). OpenJPA instead orders the DELETEs. Updates of rows that are deleted
     * in the same flush anyway are therefore dropped; orderDeletes() takes care of the order.
     */
    private static void dropForeignKeyNulling(ExecutableList<EntityDeleteAction> deletions, ExecutableList<EntityUpdateAction> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Set<Object> deleted = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (int i = 0; i < deletions.size(); i++) {
            deleted.add(deletions.get(i).getInstance());
        }
        for (int i = updates.size() - 1; i >= 0; i--) {
            if (deleted.contains(updates.get(i).getInstance())) {
                updates.remove(i);
            }
        }
    }

    // ------------------------------------------------------------------ INSERT with the final state
    /**
     * Hibernate's queued INSERT carries the state captured at persist(); changes made afterwards become an extra
     * UPDATE in the same flush (and a NOT NULL column filled in after persist() fails the INSERT). OpenJPA writes
     * one INSERT with the state at flush time. So: refresh every pending INSERT with the current values, check
     * nullability now (OpenJPA checks at flush, not at persist), and drop UPDATEs that became redundant.
     */
    private static void refreshInserts(EventSource s, ExecutableList<AbstractEntityInsertAction> insertions,
            ExecutableList<EntityUpdateAction> updates, boolean checkNulls) {
        Map<Object, AbstractEntityInsertAction> pending = new IdentityHashMap<Object, AbstractEntityInsertAction>();
        if (insertions != null) {
            for (int i = 0; i < insertions.size(); i++) {
                AbstractEntityInsertAction a = insertions.get(i);
                EntityPersister p = a.getPersister();
                Object[] state = a.getState();
                Object[] current = p.getPropertyValuesToInsert(a.getInstance(), Collections.emptyMap(), s);
                new ForeignKeys.Nullifier(a.getInstance(), false, a.isEarlyInsert(), s, p).nullifyTransientReferences(current);
                TypeHelper.deepCopy(current, p.getPropertyTypes(), p.getPropertyUpdateability(), current, s);
                System.arraycopy(current, 0, state, 0, Math.min(current.length, state.length));
                if (checkNulls) {
                    checkNullability(p, state, p.getPropertyInsertability());
                }
                pending.put(a.getInstance(), a);
            }
        }
        if (updates == null) {
            return;
        }
        for (int i = updates.size() - 1; i >= 0; i--) {
            EntityUpdateAction u = updates.get(i);
            AbstractEntityInsertAction a = pending.get(u.getInstance());
            if (a != null && sameState(u.getPersister(), a.getState(), u.getState(), s)) {
                updates.remove(i);
            } else if (checkNulls && u.getState() != null) {
                checkNullability(u.getPersister(), u.getState(), u.getPersister().getPropertyUpdateability());
            }
        }
    }

    private static boolean sameState(EntityPersister p, Object[] a, Object[] b, EventSource s) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        Type[] types = p.getPropertyTypes();
        for (int i = 0; i < a.length; i++) {
            if (types[i].isCollectionType()) {
                continue; // collection changes are separate actions
            }
            try {
                if (!types[i].isEqual(a[i], b[i], s.getFactory())) {
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    /** Same rule as Hibernate's Nullability check, but applied at flush time. */
    static void checkNullability(EntityPersister p, Object[] state, boolean[] checked) {
        boolean[] nullable = p.getPropertyNullability();
        int version = p.isVersioned() ? p.getVersionProperty() : -1;
        for (int i = 0; i < state.length && i < nullable.length; i++) {
            if (!nullable[i] && (checked == null || checked[i]) && i != version && state[i] == null) {
                throw new PropertyValueException("not-null property references a null or transient value", p.getEntityName(),
                        p.getPropertyNames()[i]);
            }
        }
    }

    // ------------------------------------------------------------------ persist + remove before flush
    private static final String[] COLLECTION_LISTS = {"collectionCreations", "collectionUpdates", "collectionRemovals", "collectionQueuedOps"};
    private static final java.lang.reflect.Method GET_COLLECTION = collectionGetter();

    private static java.lang.reflect.Method collectionGetter() {
        try {
            java.lang.reflect.Method m = org.hibernate.action.internal.CollectionAction.class.getDeclaredMethod("getCollection");
            m.setAccessible(true);
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    private static Object ownerOf(Object collectionAction) {
        try {
            Object c = GET_COLLECTION.invoke(collectionAction);
            return c instanceof org.hibernate.collection.spi.PersistentCollection ? ((org.hibernate.collection.spi.PersistentCollection) c).getOwner() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void dropCollectionActions(ActionQueue q, Set<Object> owners) {
        if (GET_COLLECTION == null || owners.isEmpty()) {
            return;
        }
        for (String name : COLLECTION_LISTS) {
            ExecutableList<?> list = get(field(name), q);
            for (int i = list == null ? -1 : list.size() - 1; i >= 0; i--) {
                if (owners.contains(ownerOf(list.get(i)))) {
                    list.remove(i);
                }
            }
        }
    }

    private static void cancelInsertDeletePairs(EventSource session, ActionQueue q, ExecutableList<AbstractEntityInsertAction> insertions,
            ExecutableList<EntityDeleteAction> deletions) {
        if (insertions == null || insertions.isEmpty()) {
            return;
        }
        Map<Object, Integer> inserted = new IdentityHashMap<Object, Integer>();
        for (int i = 0; i < insertions.size(); i++) {
            inserted.put(insertions.get(i).getInstance(), i);
        }
        List<Integer> dropInserts = new ArrayList<Integer>();
        Set<Object> owners = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        PersistenceContext pc = session.getPersistenceContextInternal();
        for (int i = deletions.size() - 1; i >= 0; i--) {
            EntityDeleteAction d = deletions.get(i);
            Integer ins = inserted.get(d.getInstance());
            if (ins == null || d.getPersister().hasCollections() && GET_COLLECTION == null) {
                continue;
            }
            deletions.remove(i);
            dropInserts.add(ins);
            owners.add(d.getInstance());
            EntityEntry e = pc.getEntry(d.getInstance());
            if (e != null) {
                pc.removeEntity(e.getEntityKey());
                pc.removeEntry(d.getInstance());
            }
        }
        Collections.sort(dropInserts, Collections.<Integer>reverseOrder());
        for (int idx : dropInserts) {
            insertions.remove(idx);
        }
        dropCollectionActions(q, owners);
    }

    // ------------------------------------------------------------------ FK-aware delete order
    private static void orderDeletes(EventSource session, ExecutableList<EntityDeleteAction> deletions) {
        int n = deletions.size();
        List<EntityDeleteAction> actions = new ArrayList<EntityDeleteAction>(n);
        Map<String, Integer> byKey = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            EntityDeleteAction d = deletions.get(i);
            actions.add(d);
            byKey.put(key(d.getPersister().getRootEntityName(), d.getId()), i);
        }
        // refs.get(i) = indexes of actions whose row the row of action i references
        List<Set<Integer>> refs = new ArrayList<Set<Integer>>(n);
        boolean any = false;
        for (int i = 0; i < n; i++) {
            Set<Integer> r = new LinkedHashSet<Integer>();
            EntityDeleteAction d = actions.get(i);
            EntityEntry entry = session.getPersistenceContextInternal().getEntry(d.getInstance());
            Object[] state = entry != null && entry.getLoadedState() != null ? entry.getLoadedState() : d.getState();
            Type[] types = d.getPersister().getPropertyTypes();
            for (int p = 0; state != null && p < types.length && p < state.length; p++) {
                if (!(types[p] instanceof ManyToOneType) || state[p] == null) {
                    continue; // ManyToOneType = FK in this row (incl. owning @OneToOne)
                }
                String target = ((ManyToOneType) types[p]).getAssociatedEntityName();
                Integer j = byKey.get(key(rootOf(session, target), idOf(session, state[p])));
                if (j != null && j != i) {
                    r.add(j);
                    any = true;
                }
            }
            refs.add(r);
        }
        if (!any) {
            return;
        }
        // stable topological order: an action runs once no remaining action references its row
        List<Integer> order = new ArrayList<Integer>(n);
        boolean[] done = new boolean[n];
        while (order.size() < n) {
            int pick = -1;
            for (int i = 0; i < n && pick < 0; i++) {
                if (done[i]) {
                    continue;
                }
                boolean referenced = false;
                for (int k = 0; k < n && !referenced; k++) {
                    referenced = !done[k] && k != i && refs.get(k).contains(i);
                }
                if (!referenced) {
                    pick = i;
                }
            }
            if (pick < 0) { // cycle: keep the remaining ones in call order
                for (int i = 0; i < n; i++) {
                    if (!done[i]) {
                        pick = i;
                        break;
                    }
                }
            }
            done[pick] = true;
            order.add(pick);
        }
        for (int i = n - 1; i >= 0; i--) {
            deletions.remove(i);
        }
        for (int i : order) {
            deletions.add(actions.get(i));
        }
    }

    private static String rootOf(EventSource s, String entityName) {
        try {
            return s.getFactory().getMetamodel().entityPersister(entityName).getRootEntityName();
        } catch (RuntimeException e) {
            return entityName;
        }
    }

    private static Serializable idOf(EventSource s, Object value) {
        if (value instanceof HibernateProxy) {
            return ((HibernateProxy) value).getHibernateLazyInitializer().getInternalIdentifier();
        }
        Serializable id = s.getContextEntityIdentifier(value);
        if (id != null) {
            return id;
        }
        try {
            EntityPersister p = s.getEntityPersister(null, value);
            return p.getIdentifier(value, s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String key(String root, Object id) {
        return root + "#" + id;
    }
}
