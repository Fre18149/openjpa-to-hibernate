package io.github.openjpacompat.semantics;
import java.util.*;
import javax.persistence.*;
@Entity @Table(name = "DOC")
public class Doc {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Version public int version;
    @Column(nullable = false) public String title;
    public String body;
    @OneToMany(mappedBy = "doc", cascade = CascadeType.ALL, orphanRemoval = true) public List<Line> lines = new ArrayList<>();
}
