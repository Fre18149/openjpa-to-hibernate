package io.github.openjpacompat.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Proves the OpenJPA write semantics of the compat layer against the real Hibernate runtime (H2 in memory). */
class OpenJpaSemanticsTest {

    @Test
    void compatLayerBehavesLikeOpenJpa() {
        assertEquals(0, OpenJpaSemanticsScenarios.runAll("compat"), "scenarios failing with the compat layer (see output)");
    }

    @Test
    void plainHibernateReallyDiffers() {
        assertTrue(OpenJpaSemanticsScenarios.runAll("plain") > 0, "plain Hibernate passed everything - scenarios no longer test anything");
    }
}
