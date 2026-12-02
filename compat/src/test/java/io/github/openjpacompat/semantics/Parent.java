package io.github.openjpacompat.semantics;
import java.util.*;
import javax.persistence.*;
@Entity @Table(name = "PARENT")
public class Parent {
    public static int prePersist, postPersist;
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(nullable = false) public String name;
    public String a;
    public String b;
    @OneToMany(mappedBy = "parent", cascade = CascadeType.PERSIST) public List<Child> children = new ArrayList<>();
    @PrePersist void pre() { prePersist++; }
    @PostPersist void post() { postPersist++; }
}
