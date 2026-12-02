# OpenJPA → Hibernate migration kit

Automatic migration of OpenJPA projects to Hibernate for **Spring Boot 2.7 / Hibernate 5.6 (javax.persistence) / DB2 LUW**, built so that every change can be proven in your pipeline.

```powershell
python migrate_openjpa.py migrate C:\dev\my-app
```

That one command rewrites the code, the poms and the configuration. It copies a compatibility layer into the project and generates tests that compare Hibernate's behaviour with the real database. Anything it cannot migrate exactly is reported as a **BLOCKER**; it is never changed silently.

Prefer a UI? `python webui.py` opens a local web interface with the same functions: analyse, preview every diff, migrate, verify and a checklist.

Requirements: Python 3.8+ (standard library only), Maven, git. Nothing else is installed.

---

## How it avoids breaking functionality

| Layer | What it does |
|---|---|
| **1. Exact source rewrites** | Only where the Hibernate equivalent behaves identically (see the table below). Everything else becomes a BLOCKER. |
| **2. Runtime compatibility layer** (`compat/`, copied into your project) | Swaps the JPA provider to Hibernate however the EntityManagerFactory is defined (Boot auto-config, a custom `JpaBaseConfiguration`, an own `LocalContainerEntityManagerFactoryBean`, `persistence.xml`). It translates every `openjpa.*` property at runtime, **unproxies** entities, provides Hibernate-backed stand-ins for the OpenJPA API, and adds ID generators that keep using OpenJPA's sequence tables. |
| **3. Generated `OpenJpaMigrationTest`** (runs in the normal `mvn test` against your DB2 test database) | Checks that every mapped table and column exists; that every ID generator continues above the existing IDs; that every JPQL string found in the sources compiles on Hibernate; that loading entities causes no spurious UPDATEs (the type mapping round-trips); that no OpenJPA is left on the classpath; and that the values read match the OpenJPA baseline. |
| **4. `compare`** | Reads the first N rows of **every entity** with OpenJPA (the old commit, in a git worktree) and with Hibernate (your working tree) from the same database. It diffs every basic value, embedded value, to-one target ID and collection, stores the OpenJPA result as a baseline, and the pipeline re-checks it on every build. |
| **5. `verify`** | Pipeline gate: fails while anything is left to migrate, any blocker is open, OpenJPA is still in a pom, or (with `--require-baseline`) the comparison is missing. |
| **6. Safe rollout** | No DDL changes. IDs come from the same tables and sequences with the same block semantics, so OpenJPA and Hibernate instances can run side by side and rollback is just redeploying the old artifact. `migrate` refuses a dirty git tree and writes a backup zip. |

### What is migrated automatically

| OpenJPA | After migration |
|---|---|
| `@GeneratedValue` / `AUTO` / SEQUENCE or TABLE without a generator (OpenJPA's **system sequence**) | `OpenJpaSystemGenerator`: same `OPENJPA_SEQUENCE_TABLE` row (or class-table / native / time, read from `openjpa.Sequence`), same blocks of 50. **The ID is assigned inside `persist()`**, so "persist early to get the ID" keeps working. |
| `@SequenceGenerator` | `OpenJpaSequenceGenerator`: uses the sequence's real DB2 `INCREMENT` as block size, so it never overlaps with OpenJPA instances whatever `allocationSize` says |
| `@TableGenerator` | `OpenJpaTableGenerator`: OpenJPA's block semantics |
| `uuid-hex`, `uuid-string`, `uuid-type4-*` | `OpenJpaUuidGenerator`: same format and length |
| `OpenJPAPersistence`, `OpenJPAEntityManager(SPI)`, `OpenJPAQuery`, `FetchPlan`, `JDBCFetchPlan`, `StoreCache`, `QueryResultCache` | Hibernate-backed stand-ins with the same names (imports rewritten). Fetch plans and fetch groups are applied as JPA load graphs. `em.unwrap(OpenJPAEntityManager.class)` works. Methods without an exact equivalent are deliberately missing, so the build fails instead of the behaviour changing. |
| OpenJPA exceptions (`OptimisticException`, `EntityExistsException`, …) | the `javax.persistence` / `java.lang` types they extend |
| `@ElementDependent`, `@Dependent` | `orphanRemoval = true` (or cascade REMOVE, flagged REVIEW) |
| `@ElementJoinColumn(s)`, `@XJoinColumn(s)`, `@ElementColumn`, `@ContainerTable`, `@KeyColumn`, `@KeyJoinColumn`, `@OrderColumn` | `@JoinColumn(s)`, `@Column`, `@CollectionTable` / `@JoinTable`, `@MapKey*`, `@OrderColumn` |
| `@PersistentCollection`, `@PersistentMap`, `@Persistent` | `@ElementCollection`, `@Basic` / `@Embedded` |
| `@ReadOnly` | `insertable = false, updatable = false` |
| `@ExternalValues` (+ `@Type`), `@Externalizer` / `@Factory` | a generated `AttributeConverter` |
| `@FetchGroup(s)` / `@FetchAttribute` | `@NamedEntityGraph(s)` / `@NamedAttributeNode` |
| `@VersionColumn` / `@VersionStrategy` (surrogate version) | a mapped `@Version` field, or `@OptimisticLocking(ALL)` for state comparison |
| `@DataStoreId` / `@DataStoreIdColumn` | an explicit `@Id` field using the system sequence |
| `@Nonpolymorphic`, `@ElementType`, `@Type` on relations | `@Polymorphism(EXPLICIT)`, `targetEntity` |
| `@Index`, `@ForeignKey`, `@Unique`, `@DataCache`, `@LoadFetchGroup`, `@EagerFetchMode`, … | removed (they only affected DDL or tuning) |
| JDBC-style `?` in JPQL (`@NamedQuery`, `@Query`, `createQuery`, orm.xml) | `?1, ?2, …`; dynamically built queries are rewritten at runtime |
| char/Character fields (OpenJPA stored them as numbers) | `CharAsNumberConverter` (skipped if `StoreCharsAsNumbers=false`) |
| entities without a no-arg constructor (the OpenJPA enhancer added one) | a `protected` no-arg constructor (BLOCKER if final fields prevent it) |
| `equals()` with `getClass()` | `Hibernate.getClass(...)` |
| several EAGER `List`s on one entity (`MultipleBagFetchException`) | `@Fetch(SUBSELECT)` |
| custom `OpenJpaVendorAdapter` / `OpenJpaDialect`, `PersistenceProviderImpl`, OpenJPA `database-platform` | Hibernate equivalents (copies of the Spring 4 classes are deleted) |
| poms | OpenJPA dependencies, enhancer plugin, `-javaagent` and `hibernate-core` exclusions removed; `hibernate-core`, the **Hibernate enhancement plugin**, `jackson-datatype-hibernate5` and test dependencies added |
| `-javaagent:…openjpa…` in Dockerfiles and scripts | removed |
| `openjpa.*` properties (persistence.xml, application.properties, vendor-property maps) | left in place and translated at runtime. Settings that cannot be reproduced (pessimistic lock manager, JTA, mapping-changing `MappingDefaults`) stop the startup with a clear message. |

### Global ID sequence (one sequence for all entities)
A global sequence is fully supported, whichever way it is declared:
- `@GeneratedValue` / `AUTO` everywhere (OpenJPA's system sequence, table or `native(Sequence=…)`)
- one `@SequenceGenerator` / `@TableGenerator` declared once and referenced by name from all entities
- a `@MappedSuperclass` base entity that carries `@Id` and the generator
- a package-level generator in `package-info.java`

What Hibernate gets wrong without the kit, and what the kit does instead:

| Risk with plain Hibernate | With the kit |
|---|---|
| every entity gets its own generator and block cache; with `pooled` and `allocationSize` ≠ DB `INCREMENT`, the blocks of different entities and JVMs overlap, causing **duplicate keys across entities** | one allocator per sequence **per EntityManagerFactory**, shared by all entities (like OpenJPA's single system sequence). The block size is the sequence's real `INCREMENT`, so blocks never overlap with each other or with OpenJPA instances during a rolling deployment. |
| `AUTO` silently switches to `hibernate_sequence` | `AUTO` keeps using OpenJPA's sequence table or sequence |
| package-level generators are ignored unless the package is registered | package-info packages are always passed to Hibernate (Spring-scanned and listed classes) |
| two persistence units or datasources with the same sequence name could share a block | allocators are scoped per factory, so a block is only used in the database it was reserved in |

`migrate` lists every shared ID source and its entities in the plan (`id-shared-source`). The generated `OpenJpaMigrationTest` groups entities by ID source and checks that the next ID is above the highest existing ID of **all** entities on that source. It also checks that any remaining standard Hibernate sequence generator (e.g. from `orm.xml`) has `allocationSize` equal to the DB `INCREMENT`. `OpenJpaSemanticsTest` proves the sharing on real Hibernate (scenarios G1 to G6), including a simulated OpenJPA instance reserving blocks from the same sequence or table at the same time.

### Unproxying (`EntityManager.find` & co.)
OpenJPA hands out real entity instances. Hibernate uses proxies, which differ in `getClass()`, `instanceof` checks on subclasses, reflection and JSON. Three things together reproduce OpenJPA's behaviour:
1. **Build-time enhancement** (`hibernate-enhance-maven-plugin`, the counterpart of OpenJPA's enhancer) with `allow_enhancement_as_proxy` and `@LazyToOne(NO_PROXY)` on lazy to-one relations: lazy references are real instances of the real class.
2. Every `EntityManager` Spring hands out (shared, transactional, `@PersistenceContext`, Spring Data) is wrapped. `find()`, `merge()`, `getResultList()`, `getSingleResult()` and `getResultStream()` return unproxied entities, including inside `Object[]` rows.
3. Jackson gets `Hibernate5Module` (lazy state is loaded like OpenJPA did inside a transaction, and `@Transient` getters are still serialized).

`getReference()` intentionally keeps returning a reference, as in OpenJPA. Switch the wrapper off with `spring.jpa.properties.idcompat.unproxy.enabled=false`.

### Write semantics (persist, update, delete) like OpenJPA
Hibernate writes differently from OpenJPA in several ways that break typical OpenJPA code. A Hibernate integrator (`OpenJpaSemantics`, registered automatically) changes each of them:

| Situation | OpenJPA | Plain Hibernate 5.6 | With the compat layer |
|---|---|---|---|
| `persist()` early, set required fields afterwards, flush | one INSERT with the final values | fails at `persist()` (not-null check) or INSERTs old values plus an UPDATE | **one INSERT with the final values** |
| IDENTITY id | INSERT at flush, id assigned then (`getObjectId()` flushes) | INSERT immediately at `persist()` | **INSERT at flush** (`getObjectId()` flushes) |
| sequence/table id | assigned inside `persist()` | same | same |
| UPDATE | only changed columns | all columns | **only changed columns** (dynamic update for every entity) |
| `remove(parent)` before `remove(child)` | DELETEs ordered by foreign key | NULLs the child FK first, then deletes in call order (fails on NOT NULL FKs / DB2) | **DELETEs ordered by foreign key** |
| `persist()` + `remove()` before flush | no SQL | INSERT + DELETE (fails if required fields are empty) | **no SQL** |
| child persisted before its (not cascaded) parent | fine if the parent is persistent at flush | `TransientPropertyValueException` at `persist()` | **checked at flush** |
| `@Column(nullable=false)` / `optional=false` violated | error at flush | error at `persist()` | **error at flush** |

These are proven by `compat/src/test/.../semantics/OpenJpaSemanticsTest`. It runs 28 scenarios on the real Hibernate 5.6.15 runtime (H2 in memory), once on plain Hibernate (14 of them fail there, which documents the differences) and once with the compat layer (all 28 pass). The scenarios include regressions for `@Version`/optimistic locking, cascade ALL with orphan removal, collection changes, merging detached entities, rollback after a failed flush and JPQL bulk operations. Run it with `mvn -f compat/pom.xml verify`.

Each part can be switched off (`spring.jpa.properties.<key>=false`): `idcompat.identity.deferred-insert`, `idcompat.insert-final-state`, `idcompat.dynamic-update`, `idcompat.delete-order`, `idcompat.cancel-insert-delete`, `idcompat.persist.references-at-flush`, `idcompat.check-nullability`.

### Runtime defaults that reproduce OpenJPA
Applied automatically unless you set them yourself:
- naming exactly as written (no camelCase → snake_case), with **catalog-aware resolution**: a name missing from DB2 is matched to OpenJPA's variant (`ORDER` → `ORDER0`, truncated names), and every substitution is logged
- `pooled-lo` blocks
- FK-aware insert/update ordering (persist order no longer matters, like OpenJPA's UpdateManager)
- empty instead of null embeddables
- lazy loading outside transactions (no `LazyInitializationException`)
- `openjpa.jdbc.TransactionIsolation` applied to every connection

---

## Usage

### 1. Analyse (read-only)
```powershell
mvn -q dependency:copy-dependencies "-DoutputDirectory=target/deps" "-DincludeScope=runtime"
```
```powershell
python migrate_openjpa.py scan C:\dev\my-app --jars C:\dev\my-app\target\deps --jar-filter "^(acme|corp)-"
```
The report lists every action (AUTO / RUNTIME / REVIEW / BLOCKER), the library verdicts and optional DB2 queries.

### 2. Internal libraries
Libraries built with the OpenJPA enhancer or calling OpenJPA APIs **must** use their Hibernate-ready version. Libraries with plain JPA entities keep working unchanged. Let `migrate` set the versions (it also handles version properties):
```powershell
python migrate_openjpa.py migrate C:\dev\my-app --upgrade com.acme:acme-audit=2.0.0 --upgrade com.acme:acme-core=5.1.0
```

### 3. Migrate
```powershell
python migrate_openjpa.py migrate C:\dev\my-app --dry-run
```
```powershell
python migrate_openjpa.py migrate C:\dev\my-app
```
The compatibility layer goes into the module every other module depends on, in the package `<common entity package>.openjpacompat`; override with `--compat-module` / `--compat-package`. It is registered as Spring Boot auto-configuration, so no application code changes. Running `migrate` again on a migrated project changes nothing.

### 4. Prove it
```powershell
mvn verify
```
```powershell
python migrate_openjpa.py compare C:\dev\my-app --mvn-args "-Pyour-db2-profile"
```
`compare` uses the commit recorded by `migrate` (or `--base`), runs the OpenJPA version in a temporary git worktree, then the Hibernate version, both against the same database. It writes `.openjpa-migration/compare-report.md` and stores the baseline in `src/test/resources/openjpa-migration/`. Commit the baseline.

### 5. Pipeline
```
python migrate_openjpa.py verify . --require-baseline
mvn -B verify
```

### Web interface
```powershell
python webui.py
```
It binds to 127.0.0.1 only and uses a per-start token. Writing happens only after a preview and is refused if a file changed in between.

---

## Limits (please read)
- **No tool can promise that any OpenJPA project migrates without behaviour changes.** This kit migrates what has an exact equivalent, refuses the rest (BLOCKER), and proves the result with the generated tests and `compare`. Those tests cover the mapping, IDs, JPQL compilation and read values. They do not cover your business logic: keep running your own test suite and an E2E run on a test stage.
- Remaining semantic differences, kept on purpose:
  - Unloaded lazy state of a detached entity returns data instead of `null`.
  - `evict()` refreshes the entity (skipped if it has pending changes).
  - Not-null violations surface as Hibernate's `PropertyValueException` (Spring: `DataIntegrityViolationException`) instead of OpenJPA's `InvalidStateException`.
  - The write-semantics integrator relies on Hibernate 5.6 internals (the action queue, one re-implemented listener branch). It is tested against 5.6.15, the version Spring Boot 2.7.18 manages. Re-run `OpenJpaSemanticsTest` when upgrading Hibernate.
  - Exceptions translated by Spring may be more specific (`DataIntegrityViolationException` instead of `JpaSystemException`).
- Typical BLOCKERs: custom OpenJPA strategies/value handlers (`@Strategy`, `@Columns`, `MappingOverride`), OpenJPA's extended orm.xml schema, OpenJPA kernel APIs, a pessimistic lock manager, JTA.
- Maven only (Gradle is reported, not rewritten). Needs Spring Boot auto-configuration.
- The source parser is purpose-built (comments and strings are masked, edits are position-based), not a full Java compiler. Every run is shown as a diff first, and the build plus `verify` catch anything unusual.
- The Java code was compiled against Hibernate 5.6.15 / Spring Boot 2.7.18 (`--release 8`). The write semantics were tested on the real Hibernate runtime with H2, and the tool was run end to end on generated demo projects (`examples/make_demo_project.py`). It has not been run against a real DB2 or a full Spring Boot application context here. That is exactly what the generated tests and `compare` do in your environment.

## Layout
```
migrate_openjpa.py   CLI: scan, migrate, verify, compare
autopilot.py         the migration engine
javasrc.py           Java source model (masking, annotations, members)
webui.py, webui/     local web interface
compat/              compatibility layer + generated tests (copied into the project, package rewritten)
examples/            demo OpenJPA project generator for trying the tool
```

## Settings (`spring.jpa.properties.<key>`)
| Key | Default | Meaning |
|---|---|---|
| `idcompat.unproxy.enabled` | true | unproxy results of find/merge/queries |
| `idcompat.naming.catalog-aware` | true | resolve names against the DB catalog at startup |
| `idcompat.strict` | true | fail on OpenJPA settings Hibernate cannot reproduce |
| `idcompat.jackson.force-lazy-loading` | true | Jackson loads lazy state while serializing |
| `idcompat.system.*` | from `openjpa.Sequence` | system sequence: `type`, `table`, `schema`, `pk-column`, `value-column`, `pk-value`, `allocate`, `sequence` |
