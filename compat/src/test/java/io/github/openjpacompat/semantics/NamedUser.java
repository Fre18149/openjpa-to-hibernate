package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "NAMED_USER")
public class NamedUser {
    @Id @GeneratedValue(generator = "globalByName") public Long id;
    public String text;
}
