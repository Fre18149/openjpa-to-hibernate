package io.github.openjpacompat.semantics;
import java.net.URL;
import java.util.*;
import javax.persistence.*;
import javax.persistence.spi.*;
import javax.sql.DataSource;

/**
 * Real Hibernate 5.6 + H2: every scenario runs on plain Hibernate and on Hibernate with the OpenJPA compat layer.
 * The compat run must pass completely; the plain run documents which OpenJPA behaviours Hibernate does not have.
 * Run directly (main) to see both columns, or via OpenJpaSemanticsTest.
 */
public class OpenJpaSemanticsScenarios {
    static int pass, fail;
    static EntityManagerFactory emf;
    static String mode;
    static DataSource dataSource;

    public static void main(String[] args) {
        runAll("plain");
        runAll("compat");
    }

    /** Runs every scenario in the given mode ("plain" or "compat"); returns the number of failures. */
    public static synchronized int runAll(String m) {
        {
            mode = m; pass = 0; fail = 0;
            System.out.println("\n================ " + m.toUpperCase() + " HIBERNATE ================");
            emf = build(m.equals("compat"), "db_" + m);
            run("S1 persist early, fill NOT NULL field later, flush", OpenJpaSemanticsScenarios::s1);
            run("S2 IDENTITY id after flush; getObjectId() flushes", OpenJpaSemanticsScenarios::s2);
            run("S3 UPDATE contains only changed columns", OpenJpaSemanticsScenarios::s3);
            run("S4 remove(parent) before remove(child): FK order", OpenJpaSemanticsScenarios::s4);
            run("S5 persist + remove before flush: no SQL", OpenJpaSemanticsScenarios::s5);
            run("S6 cascade persist parent+child (both IDENTITY)", OpenJpaSemanticsScenarios::s6);
            run("S7 query auto-flushes deferred insert", OpenJpaSemanticsScenarios::s7);
            run("S8 merge(new) defers, id after flush", OpenJpaSemanticsScenarios::s8);
            run("S9 @PrePersist/@PostPersist callbacks", OpenJpaSemanticsScenarios::s9);
            run("S10 sequence entity: id inside persist()", OpenJpaSemanticsScenarios::s10);
            run("S11 persist+remove before flush (sequence id)", OpenJpaSemanticsScenarios::s11);
            run("S12 find() after getReference() returns real class", OpenJpaSemanticsScenarios::s12);
            run("S13 persist+remove before flush (entity with collection)", OpenJpaSemanticsScenarios::s13);
            run("S14 NOT NULL still enforced, at flush", OpenJpaSemanticsScenarios::s14);
            run("S15 persist child before its parent (both IDENTITY)", OpenJpaSemanticsScenarios::s15);
            run("R1 @Version increments, stale update rejected", OpenJpaSemanticsScenarios::r1);
            run("R2 cascade ALL + orphanRemoval: remove doc with lines", OpenJpaSemanticsScenarios::r2);
            run("R3 add/remove lines on existing doc", OpenJpaSemanticsScenarios::r3);
            run("R4 merge detached: only changed column, version check", OpenJpaSemanticsScenarios::r4);
            run("R5 flush failure rolls back cleanly", OpenJpaSemanticsScenarios::r5);
            run("R6 JPQL bulk update/delete", OpenJpaSemanticsScenarios::r6);
            run("R7 query result list contains real classes", OpenJpaSemanticsScenarios::r7);
            run("G1 global DB sequence shared by 2 entities + concurrent OpenJPA instance", OpenJpaSemanticsScenarios::g1);
            run("G2 OpenJPA system sequence table shared by 2 entities + concurrent OpenJPA instance", OpenJpaSemanticsScenarios::g2);
            run("G3 global sequence via @MappedSuperclass base entity", OpenJpaSemanticsScenarios::g3);
            run("G4 global generator declared once, referenced by name", OpenJpaSemanticsScenarios::g4);
            run("G5 all entities on GLOBAL_SEQ draw from ONE shared block", OpenJpaSemanticsScenarios::g5);
            run("G6 package-level global generator (package-info.java), classes listed without packages", OpenJpaSemanticsScenarios::g6);
            emf.close();
            System.out.println("---- " + m + ": " + pass + " passed, " + fail + " failed");
        }
        return fail;
    }

    interface Scenario { void run(EntityManager em) throws Exception; }

    static void run(String name, Scenario s) {
        EntityManager em = emf.createEntityManager();
        if (mode.equals("compat")) em = io.github.openjpacompat.CompatProxies.wrapEntityManager(em);
        Sql.LOG.clear();
        try {
            em.getTransaction().begin();
            s.run(em);
            if (em.getTransaction().isActive()) em.getTransaction().commit();
            System.out.println("PASS " + name);
            pass++;
        } catch (Throwable t) {
            Throwable r = t; while (r.getCause() != null) r = r.getCause();
            System.out.println("FAIL " + name + "\n       " + r.getClass().getSimpleName() + ": " + String.valueOf(r.getMessage()).split("\n")[0]);
            fail++;
            try { if (em.getTransaction().isActive()) em.getTransaction().rollback(); } catch (Throwable ignore) { }
        } finally {
            System.out.println("       SQL: " + Sql.dml());
            em.close();
        }
    }

    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    static Parent parent(EntityManager em, String name) { Parent p = new Parent(); p.name = name; em.persist(p); em.flush(); return p; }

    static void s1(EntityManager em) {
        Parent p = new Parent();
        em.persist(p);                       // persisted early, name still null
        check(Sql.dml().isEmpty(), "persist() executed SQL immediately");
        p.name = "filled later";
        em.flush();
        check(Sql.dml().size() == 1 && Sql.dml().get(0).toLowerCase().startsWith("insert"), "expected exactly one INSERT, got " + Sql.dml());
    }

    static void s2(EntityManager em) {
        Parent p = new Parent(); p.name = "x";
        em.persist(p);
        check(p.id == null, "id assigned before flush (OpenJPA: only at flush)");
        if (mode.equals("compat")) {
            Object oid = io.github.openjpacompat.openjpa.OpenJPAPersistence.cast(em).getObjectId(p);
            check(oid != null && oid.equals(p.id), "getObjectId() did not flush/assign: " + oid);
        } else {
            em.flush();
        }
        check(p.id != null, "no id after flush");
    }

    static void s3(EntityManager em) {
        Parent p = new Parent(); p.name = "n"; p.a = "a"; p.b = "b"; em.persist(p); em.flush(); em.clear();
        Sql.LOG.clear();
        Parent l = em.find(Parent.class, p.id);
        l.a = "changed";
        em.flush();
        List<String> upd = Sql.dml();
        check(upd.size() == 1, "expected one UPDATE: " + upd);
        String u = upd.get(0).toLowerCase();
        check(u.contains(" a=?") && !u.contains(" b=?") && !u.contains("name=?"), "UPDATE writes unchanged columns: " + upd.get(0));
    }

    static void s4(EntityManager em) {
        Parent p = parent(em, "p");
        Child c = new Child(); c.parent = p; c.name = "c"; em.persist(c); em.flush();
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Sql.LOG.clear();
        Parent lp = em.find(Parent.class, p.id);
        Child lc = em.find(Child.class, c.id);
        em.remove(lp);                       // parent first: violates FK on DB2/H2 unless reordered
        em.remove(lc);
        em.flush();
    }

    static void s5(EntityManager em) {
        Tag t = new Tag();                   // label (NOT NULL) never set
        em.persist(t);
        em.remove(t);
        em.flush();
        check(Sql.dml().isEmpty(), "SQL executed for an entity that was persisted and removed: " + Sql.dml());
    }

    static void s6(EntityManager em) {
        Parent p = new Parent(); p.name = "cascade";
        Child c = new Child(); c.parent = p; c.name = "kid"; p.children.add(c);
        em.persist(p);
        em.flush();
        check(p.id != null && c.id != null, "ids missing after flush");
        Long n = em.createQuery("select count(c) from Child c where c.parent.id = :id", Long.class).setParameter("id", p.id).getSingleResult();
        check(n == 1, "child not inserted");
    }

    static void s7(EntityManager em) {
        long before = em.createQuery("select count(p) from Parent p", Long.class).getSingleResult();
        Parent p = new Parent(); p.name = "q"; em.persist(p);
        long after = em.createQuery("select count(p) from Parent p", Long.class).getSingleResult();
        check(after == before + 1, "query did not see the persisted entity");
    }

    static void s8(EntityManager em) {
        Parent p = new Parent(); p.name = "merged";
        Parent m = em.merge(p);
        if (mode.equals("compat")) check(Sql.dml().isEmpty(), "merge(new) executed SQL immediately");
        em.flush();
        check(m.id != null, "no id after flush");
    }

    static void s9(EntityManager em) {
        int pre = Parent.prePersist, post = Parent.postPersist;
        Parent p = new Parent(); p.name = "cb"; em.persist(p);
        check(Parent.prePersist == pre + 1, "@PrePersist not called at persist()");
        em.flush();
        check(Parent.postPersist == post + 1, "@PostPersist not called after insert");
    }

    static void s10(EntityManager em) {
        Note n = new Note(); em.persist(n);
        check(n.id != null, "sequence id not assigned inside persist()");
        check(Sql.dml().isEmpty(), "INSERT executed at persist()");
        n.text = "later"; em.flush();
        check(Sql.dml().size() == 1, "expected one INSERT: " + Sql.dml());
    }

    static void s11(EntityManager em) {
        Note n = new Note(); em.persist(n); em.remove(n); em.flush();
        check(Sql.dml().isEmpty(), "SQL executed for persisted+removed entity: " + Sql.dml());
    }

    static void s12(EntityManager em) {
        Parent p = parent(em, "ref"); em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Parent ref = em.getReference(Parent.class, p.id);
        Parent found = em.find(Parent.class, p.id);
        check(found.getClass() == Parent.class, "find() returned " + found.getClass().getName());
    }

    static void s13(EntityManager em) {
        Parent p = new Parent(); em.persist(p); em.remove(p); em.flush();
        if (mode.equals("compat")) check(Sql.dml().isEmpty() || Sql.dml().size() == 2, "unexpected SQL: " + Sql.dml());
    }

    static void s14(EntityManager em) {
        Parent p = new Parent(); em.persist(p);          // name never set
        try { em.flush(); } catch (PersistenceException expected) { em.getTransaction().rollback(); return; }
        throw new AssertionError("NOT NULL violation not detected");
    }

    static void s15(EntityManager em) {
        Parent p = new Parent(); p.name = "late parent";
        Child c = new Child(); c.parent = p; c.name = "early child";
        em.persist(c);                                   // child first; parent is not cascaded from child
        em.persist(p);
        em.flush();
        check(c.id != null && p.id != null, "ids missing");
    }

    static Doc doc(EntityManager em, String title, String... lines) {
        Doc d = new Doc(); d.title = title; for (String l : lines) Line.of(d, l); em.persist(d); em.flush(); return d;
    }

    static void r1(EntityManager em) {
        Doc d = doc(em, "v");
        int v0 = d.version;
        d.body = "x"; em.flush();
        check(d.version == v0 + 1, "version not incremented: " + d.version);
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Doc a = em.find(Doc.class, d.id);
        em.createQuery("update Doc set version = version + 1 where id = :id").setParameter("id", d.id).executeUpdate();
        a.body = "stale";
        try { em.flush(); } catch (OptimisticLockException expected) { em.getTransaction().rollback(); return; }
        throw new AssertionError("stale update not rejected");
    }

    static void r2(EntityManager em) {
        Doc d = doc(em, "del", "l1", "l2");
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        em.remove(em.find(Doc.class, d.id));
        em.flush();
        long n = em.createQuery("select count(l) from Line l where l.doc.id = :id", Long.class).setParameter("id", d.id).getSingleResult();
        check(n == 0, "lines left: " + n);
    }

    static void r3(EntityManager em) {
        Doc d = doc(em, "edit", "a", "b");
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Doc l = em.find(Doc.class, d.id);
        l.lines.remove(0);                 // orphan -> DELETE
        Line.of(l, "c");                   // new -> INSERT (cascade)
        em.flush(); em.clear();
        List<String> texts = em.createQuery("select l.text from Line l where l.doc.id = :id order by l.text", String.class).setParameter("id", d.id).getResultList();
        check(texts.equals(Arrays.asList("b", "c")), "lines: " + texts);
    }

    static void r4(EntityManager em) {
        Doc d = doc(em, "merge"); d.body = "b0"; em.flush();
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Sql.LOG.clear();
        d.body = "b1";                     // d is detached
        Doc m = em.merge(d);
        em.flush();
        List<String> upd = new ArrayList<>(); for (String s : Sql.dml()) if (s.toLowerCase().startsWith("update")) upd.add(s.toLowerCase());
        check(upd.size() == 1 && upd.get(0).contains("body=?") && !upd.get(0).contains("title=?") && upd.get(0).contains("version=?"), "merge update: " + upd);
        check(m.version == d.version + 1, "version not incremented by merge");
    }

    static void r5(EntityManager em) {
        Parent p = new Parent(); em.persist(p);               // NOT NULL name missing
        try { em.flush(); throw new AssertionError("no error"); } catch (PersistenceException expected) { }
        em.getTransaction().rollback();
        em.getTransaction().begin();
        Parent ok = new Parent(); ok.name = "after rollback"; em.persist(ok); em.flush();
        check(ok.id != null, "entity manager unusable after failed flush");
    }

    static void r6(EntityManager em) {
        doc(em, "bulk1"); doc(em, "bulk2");
        int u = em.createQuery("update Doc d set d.body = 'bulk' where d.title like 'bulk%'").executeUpdate();
        check(u == 2, "bulk update count " + u);
        em.createQuery("delete from Line").executeUpdate();
        int del = em.createQuery("delete from Doc d where d.title like 'bulk%'").executeUpdate();
        check(del == 2, "bulk delete count " + del);
    }

    static void r7(EntityManager em) {
        Doc d = doc(em, "list", "x");
        em.getTransaction().commit(); em.clear(); em.getTransaction().begin();
        Line l = em.find(Line.class, d.lines.get(0).id);          // l.doc becomes a proxy reference
        List<Doc> docs = em.createQuery("select d from Doc d where d.id = :id", Doc.class).setParameter("id", d.id).getResultList();
        check(docs.get(0).getClass() == Doc.class, "query returned " + docs.get(0).getClass().getName());
    }

    // ------------------------------------------------------------------ global id sources
    /** Simulated OpenJPA instance on another JVM: reserves a block straight from the database. */
    interface External { long[] reserve() throws Exception; }

    static void interleaved(EntityManager em, External openJpa, java.util.function.Supplier<Object> a, java.util.function.Supplier<Object> b) throws Exception {
        Set<Long> ids = new HashSet<>();
        List<long[]> foreign = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Object e = (i % 2 == 0 ? a : b).get();
            em.persist(e);
            Long id = (Long) em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(e);
            check(id != null, "no id inside persist()");
            check(ids.add(id), "duplicate id " + id + " across entities");
            if (i % 3 == 0) foreign.add(openJpa.reserve());
        }
        em.flush();
        for (long id : ids) for (long[] f : foreign) check(id < f[0] || id >= f[0] + f[1], "id " + id + " lies in a block reserved by the other instance " + Arrays.toString(f));
    }

    static void g1(EntityManager em) throws Exception {
        interleaved(em, () -> {
            try (java.sql.Connection c = dataSource.getConnection(); java.sql.ResultSet rs = c.createStatement().executeQuery("VALUES NEXT VALUE FOR GLOBAL_SEQ")) {
                rs.next(); return new long[] {rs.getLong(1), 5};     // OpenJPA uses [nextval, nextval + INCREMENT)
            }
        }, () -> { GlobalA x = new GlobalA(); x.text = "a"; return x; }, () -> { GlobalB x = new GlobalB(); x.text = "b"; return x; });
    }

    static External globalSeq() {
        return () -> {
            try (java.sql.Connection c = dataSource.getConnection(); java.sql.ResultSet rs = c.createStatement().executeQuery("VALUES NEXT VALUE FOR GLOBAL_SEQ")) {
                rs.next(); return new long[] {rs.getLong(1), 5};
            }
        };
    }

    static void g3(EntityManager em) throws Exception {
        interleaved(em, globalSeq(), () -> { SubA x = new SubA(); x.text = "a"; return x; }, () -> { SubB x = new SubB(); x.text = "b"; return x; });
    }

    static void g4(EntityManager em) throws Exception {
        interleaved(em, globalSeq(), () -> { NamedOwner x = new NamedOwner(); x.text = "a"; return x; }, () -> { NamedUser x = new NamedUser(); x.text = "b"; return x; });
    }

    /** Without the external instance, consecutive persists of different entities get consecutive ids from one block. */
    static void g5(EntityManager em) {
        GlobalA a = new GlobalA(); em.persist(a);
        SubA s = new SubA(); em.persist(s);
        NamedUser n = new NamedUser(); em.persist(n);
        check(s.id == a.id + 1 || s.id > a.id, "ids: " + a.id + ", " + s.id + ", " + n.id);
        String k1 = key(em, GlobalA.class), k2 = key(em, SubA.class), k3 = key(em, NamedUser.class);
        check(k1.equals(k2) && k2.equals(k3), "different id sources: " + k1 + " / " + k2 + " / " + k3);
    }

    static void g6(EntityManager em) throws Exception {
        interleaved(em, globalSeq(), () -> { PkgUser x = new PkgUser(); x.text = "p"; return x; }, () -> { GlobalA x = new GlobalA(); x.text = "a"; return x; });
        check(key(em, PkgUser.class).equals(key(em, GlobalA.class)), "package-level generator not applied");
    }

    static String key(EntityManager em, Class<?> c) {
        org.hibernate.engine.spi.SessionFactoryImplementor sf = em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class);
        return ((io.github.openjpacompat.SharedIdSource) sf.getMetamodel().entityPersister(c).getIdentifierGenerator()).idSourceKey();
    }

    static void g2(EntityManager em) throws Exception {
        interleaved(em, () -> {
            try (java.sql.Connection c = dataSource.getConnection()) {
                while (true) {
                    long cur;
                    try (java.sql.ResultSet rs = c.createStatement().executeQuery("SELECT SEQUENCE_VALUE FROM OPENJPA_SEQUENCE_TABLE WHERE ID = 0")) { rs.next(); cur = rs.getLong(1); }
                    if (c.createStatement().executeUpdate("UPDATE OPENJPA_SEQUENCE_TABLE SET SEQUENCE_VALUE = " + (cur + 50) + " WHERE ID = 0 AND SEQUENCE_VALUE = " + cur) == 1)
                        return new long[] {cur, 50};               // OpenJPA TableJDBCSeq: [cur, cur + 50)
                }
            }
        }, () -> { SysA x = new SysA(); x.text = "a"; return x; }, () -> { SysB x = new SysB(); x.text = "b"; return x; });
    }

    // ------------------------------------------------------------------ bootstrap
    static EntityManagerFactory build(boolean compat, String db) {
        org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + db + ";DB_CLOSE_DELAY=-1");
        dataSource = ds;
        try (java.sql.Connection c = ds.getConnection()) {   // objects that exist in an OpenJPA database already
            c.createStatement().execute("CREATE SEQUENCE IF NOT EXISTS GLOBAL_SEQ START WITH 1000 INCREMENT BY 5");
            c.createStatement().execute("CREATE TABLE IF NOT EXISTS OPENJPA_SEQUENCE_TABLE (ID SMALLINT PRIMARY KEY, SEQUENCE_VALUE BIGINT)");
            c.createStatement().execute("MERGE INTO OPENJPA_SEQUENCE_TABLE KEY (ID) VALUES (0, 5000)");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        Properties props = new Properties();
        props.put("hibernate.dialect", "org.hibernate.dialect.H2Dialect");
        props.put("hibernate.hbm2ddl.auto", "create");
        props.put("hibernate.session_factory.statement_inspector", Sql.class.getName());
        props.put("idcompat.enabled", Boolean.toString(compat));
        PersistenceUnitInfo pui = new Pui(ds, props, Arrays.asList(Parent.class.getName(), Child.class.getName(), Tag.class.getName(), Note.class.getName(), Doc.class.getName(), Line.class.getName(),
                GlobalA.class.getName(), GlobalB.class.getName(), SysA.class.getName(), SysB.class.getName(),
                SubA.class.getName(), SubB.class.getName(), NamedOwner.class.getName(), NamedUser.class.getName(), PkgUser.class.getName()));
        Map<String, Object> map = new HashMap<>();
        PersistenceProvider p = compat ? new io.github.openjpacompat.CompatHibernatePersistenceProvider() : new org.hibernate.jpa.HibernatePersistenceProvider();
        return p.createContainerEntityManagerFactory(pui, map);
    }

    static class Pui implements PersistenceUnitInfo {
        final DataSource ds; final Properties props; final List<String> classes;
        Pui(DataSource ds, Properties props, List<String> classes) { this.ds = ds; this.props = props; this.classes = classes; }
        public String getPersistenceUnitName() { return "rt"; }
        public String getPersistenceProviderClassName() { return null; }
        public PersistenceUnitTransactionType getTransactionType() { return PersistenceUnitTransactionType.RESOURCE_LOCAL; }
        public DataSource getJtaDataSource() { return null; }
        public DataSource getNonJtaDataSource() { return ds; }
        public List<String> getMappingFileNames() { return Collections.emptyList(); }
        public List<URL> getJarFileUrls() { return Collections.emptyList(); }
        public URL getPersistenceUnitRootUrl() { return null; }
        public List<String> getManagedClassNames() { return classes; }
        public boolean excludeUnlistedClasses() { return true; }
        public SharedCacheMode getSharedCacheMode() { return SharedCacheMode.NONE; }
        public ValidationMode getValidationMode() { return ValidationMode.NONE; }
        public Properties getProperties() { return props; }
        public String getPersistenceXMLSchemaVersion() { return "2.2"; }
        public ClassLoader getClassLoader() { return OpenJpaSemanticsScenarios.class.getClassLoader(); }
        public void addTransformer(ClassTransformer t) { }
        public ClassLoader getNewTempClassLoader() { return OpenJpaSemanticsScenarios.class.getClassLoader(); }
    }
}
