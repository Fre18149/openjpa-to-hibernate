package io.github.openjpacompat;

/**
 * Implemented by the OpenJPA-compatible id generators: identifies the database object the ids come from
 * (sequence table row, DB sequence). Entities with the same key share one source - e.g. a global sequence
 * used by all entities - and therefore one JVM-wide block allocator, as with OpenJPA. The migration test uses
 * it to check that the next id lies above the highest existing id of every entity sharing the source.
 */
public interface SharedIdSource {

    String idSourceKey();
}
