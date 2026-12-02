package io.github.openjpacompat.openjpa;

import java.util.Map;

import javax.persistence.Cache;
import javax.persistence.EntityGraph;
import javax.persistence.EntityManagerFactory;
import javax.persistence.PersistenceUnitUtil;
import javax.persistence.Query;
import javax.persistence.SynchronizationType;
import javax.persistence.criteria.CriteriaBuilder;
import javax.persistence.metamodel.Metamodel;

/** OpenJPAEntityManagerFactory on top of any EntityManagerFactory. */
public class OpenJpaEntityManagerFactoryAdapter implements OpenJPAEntityManagerFactory {

    private static final StoreCache NO_STORE_CACHE = new StoreCache() {
        @Override public boolean contains(Class<?> cls, Object oid) { return false; }
        @Override public void evict(Class<?> cls, Object oid) { }
        @Override public void evictAll() { }
        @Override public void evictAll(Class<?> cls) { }
        @Override public void pin(Class<?> cls, Object oid) { }
        @Override public void unpin(Class<?> cls, Object oid) { }
    };

    private static final QueryResultCache NO_QUERY_CACHE = new QueryResultCache() {
        @Override public void evictAll() { }
        @Override public void evictAll(Class<?> cls) { }
    };

    private final EntityManagerFactory emf;

    public OpenJpaEntityManagerFactoryAdapter(EntityManagerFactory emf) {
        this.emf = emf;
    }

    @Override public OpenJPAEntityManager createEntityManager() { return new OpenJpaEntityManagerAdapter(emf.createEntityManager()); }
    @Override @SuppressWarnings("rawtypes") public OpenJPAEntityManager createEntityManager(Map map) { return new OpenJpaEntityManagerAdapter(emf.createEntityManager(map)); }
    @Override public javax.persistence.EntityManager createEntityManager(SynchronizationType t) { return new OpenJpaEntityManagerAdapter(emf.createEntityManager(t)); }
    @Override @SuppressWarnings("rawtypes") public javax.persistence.EntityManager createEntityManager(SynchronizationType t, Map map) { return new OpenJpaEntityManagerAdapter(emf.createEntityManager(t, map)); }
    @Override public StoreCache getStoreCache() { return NO_STORE_CACHE; }
    @Override public QueryResultCache getQueryResultCache() { return NO_QUERY_CACHE; }
    @Override public CriteriaBuilder getCriteriaBuilder() { return emf.getCriteriaBuilder(); }
    @Override public Metamodel getMetamodel() { return emf.getMetamodel(); }
    @Override public boolean isOpen() { return emf.isOpen(); }
    @Override public void close() { emf.close(); }
    @Override public Map<String, Object> getProperties() { return emf.getProperties(); }
    @Override public Cache getCache() { return emf.getCache(); }
    @Override public PersistenceUnitUtil getPersistenceUnitUtil() { return emf.getPersistenceUnitUtil(); }
    @Override public void addNamedQuery(String name, Query query) { emf.addNamedQuery(name, query); }
    @Override public <T> void addNamedEntityGraph(String graphName, EntityGraph<T> entityGraph) { emf.addNamedEntityGraph(graphName, entityGraph); }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> cls) {
        if (cls.isInstance(this)) {
            return (T) this;
        }
        return emf.unwrap(cls);
    }
}
