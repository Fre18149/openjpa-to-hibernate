package io.github.openjpacompat.openjpa;

import java.util.Collection;

import javax.persistence.EntityManager;
import javax.persistence.criteria.CriteriaQuery;

/**
 * Hibernate-backed stand-in for {@code org.apache.openjpa.persistence.OpenJPAEntityManager}.
 * Only methods with an exact Hibernate equivalent are offered; any other OpenJPA method fails at
 * compile time instead of behaving differently at runtime.
 */
public interface OpenJPAEntityManager extends EntityManager {

    /** OpenJPA: the object id; here: the entity's identifier (PersistenceUnitUtil.getIdentifier). */
    Object getObjectId(Object entity);

    /** Class of the identifier of the given entity type. */
    Class<?> getObjectIdClass(Class<?> cls);

    boolean isDetached(Object entity);

    boolean isPersistent(Object entity);

    boolean isTransactional(Object entity);

    boolean isDirty(Object entity);

    /** Returns a detached copy; the original stays managed. */
    <T> T detachCopy(T entity);

    void detachAll(Object... entities);

    void detachAll(Collection<?> entities);

    /** Re-reads the state from the database on next access unless the entity has pending changes. */
    void evict(Object entity);

    void evictAll(Object... entities);

    void evictAll(Collection<?> entities);

    void evictAll();

    void persistAll(Object... entities);

    void persistAll(Collection<?> entities);

    void removeAll(Object... entities);

    void removeAll(Collection<?> entities);

    Object[] mergeAll(Object... entities);

    Collection<?> mergeAll(Collection<?> entities);

    void refreshAll(Object... entities);

    void refreshAll(Collection<?> entities);

    void refreshAll();

    <T> T[] findAll(Class<T> cls, Object... ids);

    <T> Collection<T> findAll(Class<T> cls, Collection<?> ids);

    FetchPlan getFetchPlan();

    FetchPlan pushFetchPlan();

    void popFetchPlan();

    boolean isTransactionActive();

    void begin();

    void commit();

    void rollback();

    @Override
    OpenJPAEntityManagerFactory getEntityManagerFactory();

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAQuery createQuery(String query);

    @Override
    <T> OpenJPAQuery<T> createQuery(String query, Class<T> resultClass);

    @Override
    <T> OpenJPAQuery<T> createQuery(CriteriaQuery<T> criteriaQuery);

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAQuery createNamedQuery(String name);

    @Override
    <T> OpenJPAQuery<T> createNamedQuery(String name, Class<T> resultClass);

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAQuery createNativeQuery(String sql);

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAQuery createNativeQuery(String sql, Class resultClass);

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAQuery createNativeQuery(String sql, String resultSetMapping);
}
