package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "PKG_USER")
public class PkgUser {
    @Id @GeneratedValue(generator = "pkg-global") public Long id;
    public String text;
}
