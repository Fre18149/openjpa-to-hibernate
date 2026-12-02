package io.github.openjpacompat.openjpa;

import java.util.Map;

import javax.persistence.EntityManagerFactory;

/** Stand-in for {@code org.apache.openjpa.persistence.OpenJPAEntityManagerFactory}. */
public interface OpenJPAEntityManagerFactory extends EntityManagerFactory {

    @Override
    OpenJPAEntityManager createEntityManager();

    @Override
    @SuppressWarnings("rawtypes")
    OpenJPAEntityManager createEntityManager(Map map);

    /** No second-level data cache is used after the migration: every operation is a no-op and reads are always fresh. */
    StoreCache getStoreCache();

    QueryResultCache getQueryResultCache();

    /** Stand-in for OpenJPA's StoreCache (data cache). */
    interface StoreCache {
        boolean contains(Class<?> cls, Object oid);

        void evict(Class<?> cls, Object oid);

        void evictAll();

        void evictAll(Class<?> cls);

        void pin(Class<?> cls, Object oid);

        void unpin(Class<?> cls, Object oid);
    }

    /** Stand-in for OpenJPA's QueryResultCache. */
    interface QueryResultCache {
        void evictAll();

        void evictAll(Class<?> cls);
    }
}
