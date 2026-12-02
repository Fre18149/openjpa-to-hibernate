package io.github.openjpacompat.openjpa;

import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import javax.persistence.EntityGraph;
import javax.persistence.EntityManager;
import javax.persistence.EntityTransaction;
import javax.persistence.FlushModeType;
import javax.persistence.LockModeType;
import javax.persistence.Query;
import javax.persistence.StoredProcedureQuery;
import javax.persistence.criteria.CriteriaBuilder;
import javax.persistence.criteria.CriteriaDelete;
import javax.persistence.criteria.CriteriaQuery;
import javax.persistence.criteria.CriteriaUpdate;
import javax.persistence.metamodel.Metamodel;

import org.hibernate.Hibernate;
import org.hibernate.collection.spi.PersistentCollection;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.type.CollectionType;
import org.hibernate.type.EntityType;
import org.hibernate.type.Type;

/** OpenJPAEntityManager on top of any EntityManager (Spring's shared one included). */
public class OpenJpaEntityManagerAdapter implements OpenJPAEntityManager {

    private final EntityManager em;
    private final Deque<FetchPlanImpl> plans = new ArrayDeque<FetchPlanImpl>();

    public OpenJpaEntityManagerAdapter(EntityManager em) {
        this.em = em;
        plans.push(new FetchPlanImpl());
    }

    public EntityManager getTarget() {
        return em;
    }

    private FetchPlanImpl plan() {
        return plans.peek();
    }

    private SessionImplementor session() {
        return em.unwrap(SessionImplementor.class);
    }

    // ---------------------------------------------------------------- OpenJPA API

    @Override
    public Object getObjectId(Object entity) {
        if (entity == null) {
            return null;
        }
        Object id = em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(entity);
        if ((id == null || id instanceof org.hibernate.action.internal.DelayedPostInsertIdentifier) && isPersistent(entity)
                && io.github.openjpacompat.DeferredIdentityInserts.isPending(session(), Hibernate.unproxy(entity))) {
            em.flush(); // like OpenJPA: the generated id is assigned by flushing
            id = em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(entity);
        }
        return id;
    }

    @Override
    public Class<?> getObjectIdClass(Class<?> cls) {
        return em.getMetamodel().entity(cls).getIdType().getJavaType();
    }

    @Override
    public boolean isDetached(Object entity) {
        if (entity == null) {
            return false;
        }
        try {
            return !em.contains(entity) && getObjectId(entity) != null;
        } catch (IllegalArgumentException notAnEntity) {
            return false;
        }
    }

    @Override
    public boolean isPersistent(Object entity) {
        try {
            return entity != null && em.contains(entity);
        } catch (IllegalArgumentException notAnEntity) {
            return false;
        }
    }

    @Override
    public boolean isTransactional(Object entity) {
        return isPersistent(entity) && isTransactionActive();
    }

    @Override
    public boolean isDirty(Object entity) {
        if (!isPersistent(entity)) {
            return false;
        }
        SessionImplementor s = session();
        EntityEntry entry = s.getPersistenceContext().getEntry(Hibernate.unproxy(entity));
        if (entry == null) {
            return false;
        }
        if (!entry.isExistsInDatabase() || entry.getStatus() == Status.DELETED) {
            return true;
        }
        Object real = Hibernate.unproxy(entity);
        EntityPersister p = entry.getPersister();
        Object[] loaded = entry.getLoadedState();
        return loaded == null || p.findDirty(p.getPropertyValues(real), loaded, real, s) != null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T detachCopy(T entity) {
        if (entity == null || !isPersistent(entity)) {
            return entity;
        }
        SessionImplementor s = session();
        Object real = Hibernate.unproxy(entity);
        EntityPersister p = s.getEntityPersister(null, real);
        Object id = p.getIdentifier(real, s);
        Object copy = p.instantiate((java.io.Serializable) id, s);
        Object[] values = p.getPropertyValues(real);
        Type[] types = p.getPropertyTypes();
        Object[] copied = new Object[values.length];
        for (int i = 0; i < values.length; i++) {
            copied[i] = copyValue(values[i], types[i], s);
        }
        p.setPropertyValues(copy, copied);
        p.setIdentifier(copy, (java.io.Serializable) id, s);
        return (T) copy;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object copyValue(Object v, Type type, SessionImplementor s) {
        if (v == null) {
            return null;
        }
        if (type instanceof CollectionType || v instanceof PersistentCollection) {
            if (v instanceof PersistentCollection && !((PersistentCollection) v).wasInitialized()) {
                Hibernate.initialize(v);
            }
            if (v instanceof Map) {
                return new LinkedHashMap((Map) v);
            }
            if (v instanceof java.util.SortedSet) {
                return new java.util.TreeSet((java.util.SortedSet) v);
            }
            if (v instanceof java.util.Set) {
                return new LinkedHashSet((Collection) v);
            }
            if (v instanceof Collection) {
                return new ArrayList((Collection) v);
            }
            return v;
        }
        if (type instanceof EntityType) {
            return v;
        }
        return type.deepCopy(v, s.getFactory());
    }

    @Override
    public void detachAll(Object... entities) {
        for (Object e : entities) {
            em.detach(e);
        }
    }

    @Override
    public void detachAll(Collection<?> entities) {
        for (Object e : entities) {
            em.detach(e);
        }
    }

    @Override
    public void evict(Object entity) {
        if (isPersistent(entity) && !isDirty(entity)) {
            em.refresh(entity);
        }
    }

    @Override
    public void evictAll(Object... entities) {
        for (Object e : entities) {
            evict(e);
        }
    }

    @Override
    public void evictAll(Collection<?> entities) {
        for (Object e : entities) {
            evict(e);
        }
    }

    @Override
    public void evictAll() {
        for (Object e : managedEntities()) {
            evict(e);
        }
    }

    private List<Object> managedEntities() {
        return new ArrayList<Object>(session().getPersistenceContext().getEntitiesByKey().values());
    }

    @Override
    public void persistAll(Object... entities) {
        for (Object e : entities) {
            em.persist(e);
        }
    }

    @Override
    public void persistAll(Collection<?> entities) {
        for (Object e : entities) {
            em.persist(e);
        }
    }

    @Override
    public void removeAll(Object... entities) {
        for (Object e : entities) {
            em.remove(e);
        }
    }

    @Override
    public void removeAll(Collection<?> entities) {
        for (Object e : entities) {
            em.remove(e);
        }
    }

    @Override
    public Object[] mergeAll(Object... entities) {
        Object[] out = new Object[entities.length];
        for (int i = 0; i < entities.length; i++) {
            out[i] = em.merge(entities[i]);
        }
        return out;
    }

    @Override
    public Collection<?> mergeAll(Collection<?> entities) {
        List<Object> out = new ArrayList<Object>();
        for (Object e : entities) {
            out.add(em.merge(e));
        }
        return out;
    }

    @Override
    public void refreshAll(Object... entities) {
        for (Object e : entities) {
            em.refresh(e);
        }
    }

    @Override
    public void refreshAll(Collection<?> entities) {
        for (Object e : entities) {
            em.refresh(e);
        }
    }

    @Override
    public void refreshAll() {
        for (Object e : managedEntities()) {
            em.refresh(e);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] findAll(Class<T> cls, Object... ids) {
        T[] out = (T[]) Array.newInstance(cls, ids.length);
        for (int i = 0; i < ids.length; i++) {
            out[i] = find(cls, ids[i]);
        }
        return out;
    }

    @Override
    public <T> Collection<T> findAll(Class<T> cls, Collection<?> ids) {
        List<T> out = new ArrayList<T>();
        for (Object id : ids) {
            out.add(find(cls, id));
        }
        return out;
    }

    @Override
    public FetchPlan getFetchPlan() {
        return plan();
    }

    @Override
    public FetchPlan pushFetchPlan() {
        plans.push(plan().copy());
        return plan();
    }

    @Override
    public void popFetchPlan() {
        if (plans.size() > 1) {
            plans.pop();
        }
    }

    @Override
    public boolean isTransactionActive() {
        return em.isJoinedToTransaction();
    }

    @Override
    public void begin() {
        em.getTransaction().begin();
    }

    @Override
    public void commit() {
        em.getTransaction().commit();
    }

    @Override
    public void rollback() {
        em.getTransaction().rollback();
    }

    @Override
    public OpenJPAEntityManagerFactory getEntityManagerFactory() {
        return OpenJPAPersistence.cast(em.getEntityManagerFactory());
    }

    private <X> OpenJpaQueryAdapter<X> wrap(Query q, Class<?> root) {
        return new OpenJpaQueryAdapter<X>(this, q, root, plan().copy());
    }

    @Override
    @SuppressWarnings("rawtypes")
    public OpenJPAQuery createQuery(String query) {
        return wrap(em.createQuery(query), null);
    }

    @Override
    public <T> OpenJPAQuery<T> createQuery(String query, Class<T> resultClass) {
        return wrap(em.createQuery(query, resultClass), resultClass);
    }

    @Override
    public <T> OpenJPAQuery<T> createQuery(CriteriaQuery<T> criteriaQuery) {
        return wrap(em.createQuery(criteriaQuery), criteriaQuery.getResultType());
    }

    @Override
    @SuppressWarnings("rawtypes")
    public OpenJPAQuery createNamedQuery(String name) {
        return wrap(em.createNamedQuery(name), null);
    }

    @Override
    public <T> OpenJPAQuery<T> createNamedQuery(String name, Class<T> resultClass) {
        return wrap(em.createNamedQuery(name, resultClass), resultClass);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public OpenJPAQuery createNativeQuery(String sql) {
        return wrap(em.createNativeQuery(sql), null);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public OpenJPAQuery createNativeQuery(String sql, Class resultClass) {
        return wrap(em.createNativeQuery(sql, resultClass), null);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public OpenJPAQuery createNativeQuery(String sql, String resultSetMapping) {
        return wrap(em.createNativeQuery(sql, resultSetMapping), null);
    }

    // ---------------------------------------------------------------- EntityManager

    @Override
    public <T> T find(Class<T> entityClass, Object primaryKey) {
        FetchPlanImpl p = plan();
        if (p.isEmpty()) {
            return em.find(entityClass, primaryKey);
        }
        LockModeType lock = p.readLock();
        Map<String, Object> hints = p.hints(em, entityClass);
        return lock == null ? em.find(entityClass, primaryKey, hints) : em.find(entityClass, primaryKey, lock, hints);
    }

    @Override public void persist(Object entity) { em.persist(entity); }
    @Override public <T> T merge(T entity) { return em.merge(entity); }
    @Override public void remove(Object entity) { em.remove(entity); }
    @Override public <T> T find(Class<T> c, Object pk, Map<String, Object> props) { return em.find(c, pk, props); }
    @Override public <T> T find(Class<T> c, Object pk, LockModeType lock) { return em.find(c, pk, lock); }
    @Override public <T> T find(Class<T> c, Object pk, LockModeType lock, Map<String, Object> props) { return em.find(c, pk, lock, props); }
    @Override public <T> T getReference(Class<T> c, Object pk) { return em.getReference(c, pk); }
    @Override public void flush() { em.flush(); }
    @Override public void setFlushMode(FlushModeType flushMode) { em.setFlushMode(flushMode); }
    @Override public FlushModeType getFlushMode() { return em.getFlushMode(); }
    @Override public void lock(Object entity, LockModeType lockMode) { em.lock(entity, lockMode); }
    @Override public void lock(Object entity, LockModeType lockMode, Map<String, Object> props) { em.lock(entity, lockMode, props); }
    @Override public void refresh(Object entity) { em.refresh(entity); }
    @Override public void refresh(Object entity, Map<String, Object> props) { em.refresh(entity, props); }
    @Override public void refresh(Object entity, LockModeType lockMode) { em.refresh(entity, lockMode); }
    @Override public void refresh(Object entity, LockModeType lockMode, Map<String, Object> props) { em.refresh(entity, lockMode, props); }
    @Override public void clear() { em.clear(); }
    @Override public void detach(Object entity) { em.detach(entity); }
    @Override public boolean contains(Object entity) { return em.contains(entity); }
    @Override public LockModeType getLockMode(Object entity) { return em.getLockMode(entity); }
    @Override public void setProperty(String name, Object value) { em.setProperty(name, value); }
    @Override public Map<String, Object> getProperties() { return em.getProperties(); }
    @Override @SuppressWarnings("rawtypes") public Query createQuery(CriteriaUpdate updateQuery) { return em.createQuery(updateQuery); }
    @Override @SuppressWarnings("rawtypes") public Query createQuery(CriteriaDelete deleteQuery) { return em.createQuery(deleteQuery); }
    @Override public StoredProcedureQuery createNamedStoredProcedureQuery(String name) { return em.createNamedStoredProcedureQuery(name); }
    @Override public StoredProcedureQuery createStoredProcedureQuery(String name) { return em.createStoredProcedureQuery(name); }
    @Override @SuppressWarnings("rawtypes") public StoredProcedureQuery createStoredProcedureQuery(String name, Class... resultClasses) { return em.createStoredProcedureQuery(name, resultClasses); }
    @Override public StoredProcedureQuery createStoredProcedureQuery(String name, String... mappings) { return em.createStoredProcedureQuery(name, mappings); }
    @Override public void joinTransaction() { em.joinTransaction(); }
    @Override public boolean isJoinedToTransaction() { return em.isJoinedToTransaction(); }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> cls) {
        if (cls.isInstance(this)) {
            return (T) this;
        }
        return em.unwrap(cls);
    }

    @Override public Object getDelegate() { return em.getDelegate(); }
    @Override public void close() { em.close(); }
    @Override public boolean isOpen() { return em.isOpen(); }
    @Override public EntityTransaction getTransaction() { return em.getTransaction(); }
    @Override public CriteriaBuilder getCriteriaBuilder() { return em.getCriteriaBuilder(); }
    @Override public Metamodel getMetamodel() { return em.getMetamodel(); }
    @Override public <T> EntityGraph<T> createEntityGraph(Class<T> rootType) { return em.createEntityGraph(rootType); }
    @Override public EntityGraph<?> createEntityGraph(String graphName) { return em.createEntityGraph(graphName); }
    @Override public EntityGraph<?> getEntityGraph(String graphName) { return em.getEntityGraph(graphName); }
    @Override public <T> List<EntityGraph<? super T>> getEntityGraphs(Class<T> entityClass) { return em.getEntityGraphs(entityClass); }

    @Override
    public boolean equals(Object o) {
        return o instanceof OpenJpaEntityManagerAdapter && ((OpenJpaEntityManagerAdapter) o).em.equals(em);
    }

    @Override
    public int hashCode() {
        return em.hashCode();
    }
}
