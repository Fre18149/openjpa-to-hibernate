package io.github.openjpacompat;

import java.util.Map;

import org.hibernate.boot.Metadata;
import org.hibernate.engine.config.spi.ConfigurationService;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.internal.DefaultAutoFlushEventListener;
import org.hibernate.event.internal.DefaultFlushEventListener;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.service.spi.JpaBootstrapSensitive;
import org.hibernate.event.spi.EventSource;
import org.hibernate.event.spi.EventType;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.mapping.PersistentClass;
import org.hibernate.service.spi.SessionFactoryServiceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Write semantics of OpenJPA on top of Hibernate (registered via META-INF/services, active for every
 * SessionFactory). Each part can be switched off with spring.jpa.properties.&lt;setting&gt;=false:
 * <table>
 *   <tr><td>idcompat.persist.references-at-flush</td><td>non-nullable references only need to be persistent at flush (Hibernate: within the same persist())</td></tr>
 *   <tr><td>idcompat.identity.deferred-insert</td><td>IDENTITY entities are INSERTed at flush, not at persist()</td></tr>
 *   <tr><td>idcompat.dynamic-update</td><td>UPDATE contains only the changed columns (Hibernate: all columns)</td></tr>
 *   <tr><td>idcompat.delete-order</td><td>DELETEs ordered by foreign keys (Hibernate: remove() call order)</td></tr>
 *   <tr><td>idcompat.cancel-insert-delete</td><td>persist + remove before flush = no SQL (Hibernate: INSERT + DELETE)</td></tr>
 *   <tr><td>idcompat.insert-final-state</td><td>one INSERT with the state at flush (Hibernate: state at persist() + UPDATE)</td></tr>
 *   <tr><td>idcompat.check-nullability</td><td>not-null check at flush, like OpenJPA (Hibernate: already at persist())</td></tr>
 * </table>
 */
public class OpenJpaSemantics implements Integrator {

    public static final String DYNAMIC_UPDATE = "idcompat.dynamic-update";
    public static final String DELETE_ORDER = "idcompat.delete-order";
    public static final String CANCEL_INSERT_DELETE = "idcompat.cancel-insert-delete";
    public static final String FINAL_STATE_INSERT = "idcompat.insert-final-state";
    public static final String CHECK_NULLABILITY = "idcompat.check-nullability";
    private static final Logger LOG = LoggerFactory.getLogger(OpenJpaSemantics.class);

    @Override
    public void integrate(Metadata metadata, SessionFactoryImplementor sessionFactory, SessionFactoryServiceRegistry serviceRegistry) {
        Map<String, Object> s = serviceRegistry.getService(ConfigurationService.class).getSettings();
        if (!CompatSettings.flag(s, "idcompat.enabled", true)) {
            return;
        }
        boolean jpa = sessionFactory.getSessionFactoryOptions().isJpaBootstrap();
        EventListenerRegistry registry = serviceRegistry.getService(EventListenerRegistry.class);

        if (CompatSettings.flag(s, DYNAMIC_UPDATE, true)) {
            // integrators run before the entity persisters are built, so this is equivalent to @DynamicUpdate everywhere
            for (PersistentClass pc : metadata.getEntityBindings()) {
                pc.setDynamicUpdate(true);
            }
        }
        boolean defer = CompatSettings.flag(s, DeferredIdentityInserts.SETTING, true);
        boolean lenient = CompatSettings.flag(s, DeferredIdentityInserts.LENIENT, true);
        registry.setListeners(EventType.PERSIST, sensitive(new DeferredIdentityInserts.PersistListener(defer, lenient), jpa));
        registry.setListeners(EventType.MERGE, sensitive(new DeferredIdentityInserts.MergeListener(defer, lenient), jpa));
        Options o = new Options(CompatSettings.flag(s, DELETE_ORDER, true), CompatSettings.flag(s, CANCEL_INSERT_DELETE, true),
                CompatSettings.flag(s, FINAL_STATE_INSERT, true), CompatSettings.flag(s, CHECK_NULLABILITY, true));
        registry.setListeners(EventType.FLUSH, sensitive(new FlushListener(o), jpa));
        registry.setListeners(EventType.AUTO_FLUSH, sensitive(new AutoFlushListener(o), jpa));
        LOG.info("OpenJPA compat: write semantics active (deferred identity insert, dynamic update, FK delete order)");
    }

    private static <T> T sensitive(T listener, boolean jpa) {
        if (listener instanceof JpaBootstrapSensitive) {
            ((JpaBootstrapSensitive) listener).wasJpaBootstrap(jpa);
        }
        return listener;
    }

    @Override
    public void disintegrate(SessionFactoryImplementor sessionFactory, SessionFactoryServiceRegistry serviceRegistry) {
        // nothing to release
    }

    static final class Options implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        final boolean order;
        final boolean cancel;
        final boolean finalState;
        final boolean checkNulls;

        Options(boolean order, boolean cancel, boolean finalState, boolean checkNulls) {
            this.order = order;
            this.cancel = cancel;
            this.finalState = finalState;
            this.checkNulls = checkNulls;
        }

        void prepare(EventSource session) {
            FlushOrdering.prepare(session, cancel, order, finalState, checkNulls);
        }
    }

    /** Explicit flush / commit. */
    public static class FlushListener extends DefaultFlushEventListener {
        private static final long serialVersionUID = 1L;
        private final Options options;

        FlushListener(Options options) {
            this.options = options;
        }

        @Override
        protected void performExecutions(EventSource session) {
            options.prepare(session);
            super.performExecutions(session);
        }
    }

    /** Flush before queries. */
    public static class AutoFlushListener extends DefaultAutoFlushEventListener {
        private static final long serialVersionUID = 1L;
        private final Options options;

        AutoFlushListener(Options options) {
            this.options = options;
        }

        @Override
        protected void performExecutions(EventSource session) {
            options.prepare(session);
            super.performExecutions(session);
        }
    }
}
