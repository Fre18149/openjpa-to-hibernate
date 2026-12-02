package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "CHILD")
public class Child {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @ManyToOne(optional = false) @JoinColumn(name = "PARENT_ID", nullable = false) public Parent parent;
    public String name;
}
