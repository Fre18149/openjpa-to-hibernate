package io.github.openjpacompat;

import java.io.Serializable;
import java.util.Map;

import org.hibernate.LockMode;
import org.hibernate.action.internal.AbstractEntityInsertAction;
import org.hibernate.action.internal.DelayedPostInsertIdentifier;
import org.hibernate.action.internal.EntityIdentityInsertAction;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.EntityEntryExtraState;
import org.hibernate.engine.spi.EntityKey;
import org.hibernate.engine.spi.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.event.internal.DefaultMergeEventListener;
import org.hibernate.event.internal.DefaultPersistEventListener;
import org.hibernate.event.spi.EventSource;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.type.Type;
import org.hibernate.type.TypeHelper;

/**
 * OpenJPA semantics for IDENTITY ids: {@code persist()} / {@code merge()} of a new entity does not execute an
 * INSERT; the INSERT runs at flush (explicit flush, commit, or before a query) with the entity's final state,
 * and the generated id is set on the entity then (OpenJPA: same; {@code getObjectId()} flushes).
 *
 * <p>Hibernate inserts immediately inside transactions to obtain the id. It already supports the deferred
 * variant ("delayed identity insert", used outside transactions); these listeners use it inside transactions
 * too. The identity branch of Hibernate 5.6's {@code AbstractSaveEventListener.performSaveOrReplicate} is
 * re-implemented here with that single decision changed; every other case is delegated to Hibernate.
 * Ids from sequences/tables (incl. OpenJPA's system sequence) are unaffected: assigned inside persist().
 * Installed by {@link OpenJpaSemantics}.
 */
public final class DeferredIdentityInserts {

    public static final String SETTING = "idcompat.identity.deferred-insert";
    public static final String LENIENT = "idcompat.persist.references-at-flush";

    private DeferredIdentityInserts() {
    }

    /** True if the entity is managed by the session and its IDENTITY insert has not been executed yet. */
    public static boolean isPending(SharedSessionContractImplementor session, Object entity) {
        EntityEntry entry = session.getPersistenceContextInternal().getEntry(entity);
        return entry != null && (entry.getId() == null || entry.getId() instanceof DelayedPostInsertIdentifier);
    }

    /** Access to the protected steps of Hibernate's save listener. */
    interface Steps {
        void cascadeBeforeSave(EventSource source, EntityPersister persister, Object entity, Object anything);

        void cascadeAfterSave(EventSource source, EntityPersister persister, Object entity, Object anything);

        Map<?, ?> mergeMap(Object anything);

        boolean substitute(Object entity, Serializable id, Object[] values, EntityPersister persister, SessionImplementor source);

        boolean visitCollections(Object entity, Serializable id, Object[] values, Type[] types, EventSource source);

        boolean versionIncrementDisabled();

        boolean deferIdentity();

        boolean lenientReferences();
    }

    private static final java.lang.reflect.Method ADD_RESOLVED = resolvedAdder();

    private static java.lang.reflect.Method resolvedAdder() {
        try {
            java.lang.reflect.Method m = org.hibernate.engine.spi.ActionQueue.class
                    .getDeclaredMethod("addResolvedEntityInsertAction", AbstractEntityInsertAction.class);
            m.setAccessible(true);
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Queues the insert. OpenJPA only requires referenced entities to be persistent at flush; Hibernate requires
     * non-nullable references to be persisted within the same persist() call (TransientPropertyValueException).
     * So an insert whose non-nullable references are still transient is queued as resolved; at flush the compat
     * flush listener re-reads the state and fails with a PropertyValueException if they are still transient.
     */
    static void enqueue(EventSource source, AbstractEntityInsertAction insert, boolean lenient) {
        if (lenient && ADD_RESOLVED != null && !insert.isEarlyInsert() && insert.findNonNullableTransientEntities() != null) {
            try {
                ADD_RESOLVED.invoke(source.getActionQueue(), insert);
                return;
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable c = e.getTargetException();
                throw c instanceof RuntimeException ? (RuntimeException) c : new IllegalStateException(c);
            } catch (IllegalAccessException e) {
                // fall through to Hibernate's default
            }
        }
        if (insert instanceof EntityIdentityInsertAction) {
            source.getActionQueue().addAction((EntityIdentityInsertAction) insert);
        } else {
            source.getActionQueue().addAction((org.hibernate.action.internal.EntityInsertAction) insert);
        }
    }

    static Serializable save(Steps steps, Object entity, EntityKey key, EntityPersister persister, boolean useIdentityColumn,
            Object anything, EventSource source) {
        Serializable id = key == null ? null : key.getIdentifier();
        PersistenceContext pc = source.getPersistenceContextInternal();
        EntityEntry original = pc.addEntry(entity, Status.SAVING, null, null, id, null, LockMode.WRITE, useIdentityColumn, persister, false);
        steps.cascadeBeforeSave(source, persister, entity, anything);
        @SuppressWarnings("unchecked")
        Object[] values = persister.getPropertyValuesToInsert(entity, (Map) steps.mergeMap(anything), source);
        Type[] types = persister.getPropertyTypes();
        boolean substitute = steps.substitute(entity, id, values, persister, source);
        if (persister.hasCollections()) {
            substitute = steps.visitCollections(entity, id, values, types, source) || substitute;
        }
        if (substitute) {
            persister.setPropertyValues(entity, values);
        }
        TypeHelper.deepCopy(values, types, persister.getPropertyUpdateability(), values, source);
        AbstractEntityInsertAction action;
        if (useIdentityColumn) {
            // difference to Hibernate: identity inserts are delayed inside transactions as well (deferred = OpenJPA)
            action = new EntityIdentityInsertAction(values, entity, persister, steps.versionIncrementDisabled(), source, steps.deferIdentity());
        } else {
            action = new org.hibernate.action.internal.EntityInsertAction(id, values, entity,
                    org.hibernate.engine.internal.Versioning.getVersion(values, persister), persister, steps.versionIncrementDisabled(), source);
        }
        enqueue(source, action, steps.lenientReferences());
        steps.cascadeAfterSave(source, persister, entity, anything);
        if (useIdentityColumn && action.isEarlyInsert()) {
            id = ((EntityIdentityInsertAction) action).getGeneratedId();
            action.handleNaturalIdPostSaveNotifications(id);
        }
        EntityEntry newEntry = pc.getEntry(entity);
        if (newEntry != original && newEntry != null && original != null) {
            EntityEntryExtraState extra = newEntry.getExtraState(EntityEntryExtraState.class);
            if (extra == null && original.getExtraState(EntityEntryExtraState.class) != null) {
                newEntry.addExtraState(original.getExtraState(EntityEntryExtraState.class));
            }
        }
        return id;
    }

    /** Persist listener (also used for cascaded persists). */
    public static class PersistListener extends DefaultPersistEventListener implements Steps {
        private static final long serialVersionUID = 1L;
        private final boolean defer;
        private final boolean lenient;

        public PersistListener(boolean defer, boolean lenient) {
            this.defer = defer;
            this.lenient = lenient;
        }

        @Override
        protected Serializable performSaveOrReplicate(Object entity, EntityKey key, EntityPersister persister, boolean useIdentityColumn,
                Object anything, EventSource source, boolean requiresImmediateIdAccess) {
            if (!requiresImmediateIdAccess) {
                return save(this, entity, key, persister, useIdentityColumn, anything, source);
            }
            return super.performSaveOrReplicate(entity, key, persister, useIdentityColumn, anything, source, requiresImmediateIdAccess);
        }

        @Override public void cascadeBeforeSave(EventSource s, EntityPersister p, Object e, Object a) { super.cascadeBeforeSave(s, p, e, a); }
        @Override public void cascadeAfterSave(EventSource s, EntityPersister p, Object e, Object a) { super.cascadeAfterSave(s, p, e, a); }
        @Override public Map<?, ?> mergeMap(Object a) { return getMergeMap(a); }
        @Override public boolean substitute(Object e, Serializable id, Object[] v, EntityPersister p, SessionImplementor s) { return substituteValuesIfNecessary(e, id, v, p, s); }
        @Override public boolean visitCollections(Object e, Serializable id, Object[] v, Type[] t, EventSource s) { return visitCollectionsBeforeSave(e, id, v, t, s); }
        @Override public boolean versionIncrementDisabled() { return isVersionIncrementDisabled(); }
        @Override public boolean deferIdentity() { return defer; }
        @Override public boolean lenientReferences() { return lenient; }
    }

    /** Merge listener: merging a new entity saves a copy, which is deferred the same way. */
    public static class MergeListener extends DefaultMergeEventListener implements Steps {
        private static final long serialVersionUID = 1L;
        private final boolean defer;
        private final boolean lenient;

        public MergeListener(boolean defer, boolean lenient) {
            this.defer = defer;
            this.lenient = lenient;
        }

        @Override
        protected Serializable performSaveOrReplicate(Object entity, EntityKey key, EntityPersister persister, boolean useIdentityColumn,
                Object anything, EventSource source, boolean requiresImmediateIdAccess) {
            if (!requiresImmediateIdAccess) {
                return save(this, entity, key, persister, useIdentityColumn, anything, source);
            }
            return super.performSaveOrReplicate(entity, key, persister, useIdentityColumn, anything, source, requiresImmediateIdAccess);
        }

        @Override public void cascadeBeforeSave(EventSource s, EntityPersister p, Object e, Object a) { super.cascadeBeforeSave(s, p, e, a); }
        @Override public void cascadeAfterSave(EventSource s, EntityPersister p, Object e, Object a) { super.cascadeAfterSave(s, p, e, a); }
        @Override public Map<?, ?> mergeMap(Object a) { return getMergeMap(a); }
        @Override public boolean substitute(Object e, Serializable id, Object[] v, EntityPersister p, SessionImplementor s) { return substituteValuesIfNecessary(e, id, v, p, s); }
        @Override public boolean visitCollections(Object e, Serializable id, Object[] v, Type[] t, EventSource s) { return visitCollectionsBeforeSave(e, id, v, t, s); }
        @Override public boolean versionIncrementDisabled() { return isVersionIncrementDisabled(); }
        @Override public boolean deferIdentity() { return defer; }
        @Override public boolean lenientReferences() { return lenient; }
    }
}
