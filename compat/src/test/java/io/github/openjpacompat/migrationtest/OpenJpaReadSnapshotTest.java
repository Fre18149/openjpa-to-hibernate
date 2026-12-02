package io.github.openjpacompat.migrationtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Writes target/openjpa-migration/snapshot-&lt;provider&gt;-&lt;n&gt;.tsv. Plain JPA only, so the same class runs on the
 * OpenJPA version (baseline, done by "migrate_openjpa.py compare") and on the Hibernate version.
 */
@SpringBootTest
class OpenJpaReadSnapshotTest {

    static final int MAX_ROWS = Integer.getInteger("openjpa.migration.snapshot.rows", 25);

    @Autowired
    List<EntityManagerFactory> factories;

    @Test
    void writeSnapshot() throws IOException {
        int i = 0;
        for (EntityManagerFactory emf : factories) {
            EntityManager em = emf.createEntityManager();
            try {
                List<String> lines = EntityReadSnapshot.capture(em, MAX_ROWS);
                Path out = Paths.get("target", "openjpa-migration", "snapshot-" + provider(emf) + "-" + i++ + ".tsv");
                Files.createDirectories(out.getParent());
                Files.write(out, lines, StandardCharsets.UTF_8);
            } finally {
                em.close();
            }
        }
    }

    static String provider(EntityManagerFactory emf) {
        try {
            emf.unwrap(Class.forName("org.hibernate.SessionFactory"));
            return "hibernate";
        } catch (Throwable notHibernate) {
            return "openjpa";
        }
    }
}
