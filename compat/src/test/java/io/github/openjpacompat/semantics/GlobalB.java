package io.github.openjpacompat.semantics;
import javax.persistence.*;
import org.hibernate.annotations.GenericGenerator;
import org.hibernate.annotations.Parameter;
/** Entity using the global sequence GLOBAL_SEQ (as rewritten from @SequenceGenerator by the migration). */
@Entity @Table(name = "GLOBALB")
public class GlobalB {
    @Id
    @GenericGenerator(name = "global", strategy = "io.github.openjpacompat.OpenJpaSequenceGenerator",
            parameters = @Parameter(name = "sequence", value = "GLOBAL_SEQ"))
    @GeneratedValue(generator = "global")
    public Long id;
    public String text;
}
