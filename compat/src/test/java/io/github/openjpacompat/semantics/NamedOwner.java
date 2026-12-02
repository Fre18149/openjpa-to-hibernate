package io.github.openjpacompat.semantics;
import javax.persistence.*;
import org.hibernate.annotations.GenericGenerator;
import org.hibernate.annotations.Parameter;
/** Declares the global generator once (class level); NamedUser only references it by name. */
@Entity @Table(name = "NAMED_OWNER")
@GenericGenerator(name = "globalByName", strategy = "io.github.openjpacompat.OpenJpaSequenceGenerator",
        parameters = @Parameter(name = "sequence", value = "GLOBAL_SEQ"))
public class NamedOwner {
    @Id @GeneratedValue(generator = "globalByName") public Long id;
    public String text;
}
