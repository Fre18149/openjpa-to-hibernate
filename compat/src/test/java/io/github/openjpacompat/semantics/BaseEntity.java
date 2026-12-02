package io.github.openjpacompat.semantics;
import javax.persistence.*;
import org.hibernate.annotations.GenericGenerator;
import org.hibernate.annotations.Parameter;
/** Typical OpenJPA code base: one base class carries the id and the global sequence for all entities. */
@MappedSuperclass
public abstract class BaseEntity {
    @Id
    @GenericGenerator(name = "base-global", strategy = "io.github.openjpacompat.OpenJpaSequenceGenerator",
            parameters = @Parameter(name = "sequence", value = "GLOBAL_SEQ"))
    @GeneratedValue(generator = "base-global")
    public Long id;
}
