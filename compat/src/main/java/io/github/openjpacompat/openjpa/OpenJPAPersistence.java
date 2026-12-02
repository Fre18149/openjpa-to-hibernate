package io.github.openjpacompat.openjpa;

import java.util.Map;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.Query;

import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Stand-in for {@code org.apache.openjpa.persistence.OpenJPAPersistence}. */
public final class OpenJPAPersistence {

    private OpenJPAPersistence() {
    }

    public static OpenJPAEntityManager cast(EntityManager em) {
        if (em == null) {
            return null;
        }
        return em instanceof OpenJPAEntityManager ? (OpenJPAEntityManager) em : new OpenJpaEntityManagerAdapter(em);
    }

    public static OpenJPAEntityManagerFactory cast(EntityManagerFactory emf) {
        if (emf == null) {
            return null;
        }
        return emf instanceof OpenJPAEntityManagerFactory ? (OpenJPAEntityManagerFactory) emf : new OpenJpaEntityManagerFactoryAdapter(emf);
    }

    @SuppressWarnings("rawtypes")
    public static OpenJPAQuery cast(Query q) {
        if (q == null) {
            return null;
        }
        return q instanceof OpenJPAQuery ? (OpenJPAQuery) q : new OpenJpaQueryAdapter<Object>(null, q, null, new FetchPlanImpl());
    }

    /** The entity manager of the current transaction that manages {@code entity}, or null. */
    public static OpenJPAEntityManager getEntityManager(Object entity) {
        if (entity == null) {
            return null;
        }
        for (Map.Entry<Object, Object> e : TransactionSynchronizationManager.getResourceMap().entrySet()) {
            if (e.getValue() instanceof EntityManagerHolder) {
                EntityManager em = ((EntityManagerHolder) e.getValue()).getEntityManager();
                try {
                    if (em.isOpen() && em.contains(entity)) {
                        return cast(em);
                    }
                } catch (IllegalArgumentException notAnEntity) {
                    return null;
                }
            }
        }
        return null;
    }

    public static boolean isManagedType(EntityManager em, Object entity) {
        try {
            Class<?> type = entity instanceof Class ? (Class<?>) entity : entity.getClass();
            em.getMetamodel().managedType(type);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
