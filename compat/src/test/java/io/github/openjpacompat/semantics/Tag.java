package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "TAG")
public class Tag {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(nullable = false) public String label;
}
