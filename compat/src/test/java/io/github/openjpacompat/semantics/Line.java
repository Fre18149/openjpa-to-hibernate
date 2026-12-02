package io.github.openjpacompat.semantics;
import javax.persistence.*;
@Entity @Table(name = "LINE")
public class Line {
    @Id @GeneratedValue(strategy = GenerationType.SEQUENCE) public Long id;
    @ManyToOne(optional = false) @JoinColumn(name = "DOC_ID", nullable = false) public Doc doc;
    public String text;
    static Line of(Doc d, String t) { Line l = new Line(); l.doc = d; l.text = t; d.lines.add(l); return l; }
}
