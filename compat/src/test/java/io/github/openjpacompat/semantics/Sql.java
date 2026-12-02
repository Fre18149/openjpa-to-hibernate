package io.github.openjpacompat.semantics;
import java.util.*;
public class Sql implements org.hibernate.resource.jdbc.spi.StatementInspector {
    public static final List<String> LOG = Collections.synchronizedList(new ArrayList<>());
    public String inspect(String sql) { LOG.add(sql.replaceAll("\\s+", " ").trim()); return sql; }
    public static List<String> dml() { List<String> o = new ArrayList<>(); for (String s : LOG) { String l = s.toLowerCase(); if (l.startsWith("insert") || l.startsWith("update") || l.startsWith("delete")) o.add(s); } return o; }
}
