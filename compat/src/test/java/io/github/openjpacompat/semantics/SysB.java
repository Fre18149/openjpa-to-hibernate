package io.github.openjpacompat.semantics;
import javax.persistence.*;
import org.hibernate.annotations.GenericGenerator;
/** Entity using OpenJPA's system sequence (OPENJPA_SEQUENCE_TABLE), as rewritten from @GeneratedValue/AUTO. */
@Entity @Table(name = "SYSB")
public class SysB {
    @Id
    @GenericGenerator(name = "openjpa-system-seq", strategy = "io.github.openjpacompat.OpenJpaSystemGenerator")
    @GeneratedValue(generator = "openjpa-system-seq")
    public Long id;
    public String text;
}
