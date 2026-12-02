package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "NOTE")
public class Note {
    @Id @GeneratedValue(strategy = GenerationType.SEQUENCE) public Long id;
    @Column(nullable = false) public String text;
}
