package io.github.openjpacompat;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.hibernate.boot.Metadata;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.jpa.boot.spi.IntegratorProvider;
import org.hibernate.service.spi.SessionFactoryServiceRegistry;

/** Keeps the boot Metadata of each SessionFactory so the migration test can compare it with the real schema. */
public class MetadataCapture implements IntegratorProvider {

    private static final Map<SessionFactoryImplementor, Metadata> METADATA = new ConcurrentHashMap<SessionFactoryImplementor, Metadata>();

    public static Metadata of(Object sessionFactory) {
        return METADATA.get(sessionFactory);
    }

    public static Map<SessionFactoryImplementor, Metadata> all() {
        return Collections.unmodifiableMap(METADATA);
    }

    @Override
    public List<Integrator> getIntegrators() {
        return Collections.<Integrator>singletonList(new Integrator() {
            @Override
            public void integrate(Metadata metadata, SessionFactoryImplementor sessionFactory, SessionFactoryServiceRegistry serviceRegistry) {
                METADATA.put(sessionFactory, metadata);
            }

            @Override
            public void disintegrate(SessionFactoryImplementor sessionFactory, SessionFactoryServiceRegistry serviceRegistry) {
                METADATA.remove(sessionFactory);
            }
        });
    }
}
