"""
OpenJPA -> Hibernate autopilot: computes every change needed to run an OpenJPA project on Hibernate
(Spring Boot 2.7 / Hibernate 5.6 / javax.persistence) and reports what could not be automated.

Strategy
  * Source rewrites only where the Hibernate equivalent is exact (ids, OpenJPA annotations, API imports,
    JPQL '?' parameters, equals/getClass, missing no-arg constructors, char-as-number columns, ...).
  * Everything that is configuration or runtime behaviour is handled by the compatibility layer that is
    copied into the project (compat/): provider swap, openjpa.* property translation, unproxying,
    OpenJPA API stand-ins, id generators that share OpenJPA's sequence tables.
  * Generated tests prove the result against the real database in the pipeline.
  * Anything else is reported as BLOCKER, never silently changed.
"""
from __future__ import annotations

import io
import json
import re
import shutil
import subprocess
import time
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

from javasrc import IDENT, Ann, JavaFile, Member, match_close

HERE = Path(__file__).resolve().parent
COMPAT_SRC = HERE / "compat" / "src" / "main"
COMPAT_TEST = HERE / "compat" / "src" / "test" / "java" / "io" / "github" / "openjpacompat" / "migrationtest"
COMPAT_PKG = "io.github.openjpacompat"
SYSTEM_GEN = "openjpa-system-seq"
HIB_VERSION = "5.6.15.Final"
JACKSON_VERSION = "2.13.5"
SKIP_DIRS = {".git", "target", "build", "out", "node_modules", ".idea", ".gradle", ".mvn", ".settings", "bin", ".openjpa-migration"}
TEXT_EXT = {".java", ".kt", ".groovy", ".xml", ".properties", ".yml", ".yaml", ".gradle", ".kts", ".sh", ".cmd", ".bat",
            ".ps1", ".conf", ".options", ".json", ".sql", ".txt", ".env", ".imports", ".factories", ".tsv"}
TEXT_NAMES = {"Dockerfile", "Jenkinsfile", "Containerfile", "jvm.options", "javax.persistence.spi.PersistenceProvider"}

UUID_GENERATORS = {"uuid-hex": "hex", "uuid-type4-hex": "hex", "uuid-string": "string", "uuid-type4-string": "string"}

# OpenJPA API types -> compat stand-ins (simple name in compat.openjpa)
API_MAP = {
    "OpenJPAEntityManager": "OpenJPAEntityManager", "OpenJPAEntityManagerSPI": "OpenJPAEntityManager",
    "OpenJPAEntityManagerFactory": "OpenJPAEntityManagerFactory", "OpenJPAEntityManagerFactorySPI": "OpenJPAEntityManagerFactory",
    "OpenJPAQuery": "OpenJPAQuery", "OpenJPAQuerySPI": "OpenJPAQuery", "OpenJPAPersistence": "OpenJPAPersistence",
    "FetchPlan": "FetchPlan", "JDBCFetchPlan": "JDBCFetchPlan", "FetchMode": "FetchMode",
    "StoreCache": "OpenJPAEntityManagerFactory.StoreCache", "QueryResultCache": "OpenJPAEntityManagerFactory.QueryResultCache",
}
# OpenJPA exceptions -> standard ones (OpenJPA's extend these)
EXC_MAP = {
    "EntityExistsException": "javax.persistence.EntityExistsException",
    "EntityNotFoundException": "javax.persistence.EntityNotFoundException",
    "NoResultException": "javax.persistence.NoResultException",
    "NonUniqueResultException": "javax.persistence.NonUniqueResultException",
    "OptimisticLockException": "javax.persistence.OptimisticLockException",
    "OptimisticException": "javax.persistence.OptimisticLockException",
    "PessimisticLockException": "javax.persistence.PessimisticLockException",
    "LockTimeoutException": "javax.persistence.LockTimeoutException",
    "QueryTimeoutException": "javax.persistence.QueryTimeoutException",
    "RollbackException": "javax.persistence.RollbackException",
    "TransactionRequiredException": "javax.persistence.TransactionRequiredException",
    "PersistenceException": "javax.persistence.PersistenceException",
    "ArgumentException": "java.lang.IllegalArgumentException",
    "InvalidStateException": "java.lang.IllegalStateException",
}
DDL_ONLY = {"Index", "ForeignKey", "Unique", "ElementForeignKey", "ElementIndex", "KeyForeignKey", "KeyIndex"}
PERF_ONLY = {"DataCache", "LoadFetchGroup", "EagerFetchMode", "SubclassFetchMode", "InverseLogical", "LRS", "Replicated",
             "ElementNonpolymorphic", "KeyNonpolymorphic"}
OPENJPA_ANNOTATIONS = DDL_ONLY | PERF_ONLY | {
    "ElementDependent", "Dependent", "KeyDependent", "ElementJoinColumn", "ElementJoinColumns", "ElementColumn", "ElementColumns",
    "ContainerTable", "XJoinColumn", "XJoinColumns", "PersistentCollection", "PersistentMap", "KeyColumn", "KeyColumns",
    "KeyJoinColumn", "KeyJoinColumns", "OrderColumn", "Persistent", "ReadOnly", "FetchGroup", "FetchGroups", "FetchAttribute",
    "Nonpolymorphic", "VersionColumn", "VersionColumns", "VersionStrategy", "DataStoreId", "DataStoreIdColumn", "ExternalValues",
    "Externalizer", "Factory", "Type", "ElementType", "KeyType", "Strategy", "Columns", "MappingOverride", "MappingOverrides",
    "EmbeddedMapping", "ElementEmbeddedMapping", "KeyEmbeddedMapping", "ClassCriteria", "ElementClassCriteria", "KeyClassCriteria",
    "DiscriminatorStrategy", "ElementStrategy", "KeyStrategy", "XEmbeddedMapping", "XMappingOverride", "XMappingOverrides",
    "XSecondaryTable", "XSecondaryTables", "XTable", "ManagedInterface", "Generator", "Detached",
}
JAVAX_NAMES = {"Index", "ForeignKey", "OrderColumn", "Version", "Column", "JoinColumn", "Table"}


@dataclass
class Action:
    severity: str  # AUTO | RUNTIME | REVIEW | BLOCKER
    rule: str
    file: str
    line: int
    message: str


@dataclass
class Plan:
    root: Path
    changes: Dict[Path, Tuple[str, str]] = field(default_factory=dict)  # path -> (new text, encoding)
    deletions: Set[Path] = field(default_factory=set)
    actions: List[Action] = field(default_factory=list)
    state: dict = field(default_factory=dict)
    originals: Dict[Path, Optional[str]] = field(default_factory=dict)

    def add(self, sev, rule, path: Path, line, msg):
        try:
            rel = path.relative_to(self.root).as_posix()
        except ValueError:
            rel = str(path)
        a = Action(sev, rule, rel, line, msg)
        if not any(x.rule == a.rule and x.file == a.file and x.message == a.message and (x.line == a.line or sev == "REVIEW")
                   for x in self.actions):
            self.actions.append(a)

    @property
    def blockers(self) -> List[Action]:
        return [a for a in self.actions if a.severity == "BLOCKER"]


# ======================================================================================
# helpers
# ======================================================================================
def read(p: Path) -> Tuple[str, str]:
    raw = p.read_bytes()
    for enc in ("utf-8", "cp1252", "latin-1"):
        try:
            return raw.decode(enc), enc
        except UnicodeDecodeError:
            continue
    return raw.decode("latin-1", errors="replace"), "latin-1"


def iter_files(root: Path):
    for p in root.rglob("*"):
        rel = p.relative_to(root).parts
        if any(part in SKIP_DIRS for part in rel[:-1]):
            continue
        if p.is_file() and (p.suffix.lower() in TEXT_EXT or p.name in TEXT_NAMES):
            yield p


def q(s: str) -> str:
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def unq(v: Optional[str]) -> Optional[str]:
    if v is None:
        return None
    v = v.strip()
    if len(v) >= 2 and v[0] == '"' and v[-1] == '"':
        return v[1:-1]
    return v


def strip_exclusions(xml: str) -> str:
    return re.sub(r"<exclusions>.*?</exclusions>", "", xml, flags=re.S)


@dataclass
class Module:
    dir: Path
    pom: Path
    artifact: str
    deps: Set[str]
    entity_files: List[Path] = field(default_factory=list)
    app_classes: List[Tuple[str, str]] = field(default_factory=list)  # (package, class)


# ======================================================================================
# project analysis
# ======================================================================================
class Project:
    def __init__(self, root: Path, files: Dict[Path, Tuple[str, str]]):
        self.root = root
        self.files = files  # current content (mutated by the plan)
        self.modules: Dict[Path, Module] = {}
        for p, (txt, _) in files.items():
            if p.name == "pom.xml":
                art = re.search(r"<artifactId>\s*([^<\s]+)\s*</artifactId>", re.sub(r"<parent>.*?</parent>", "", txt, flags=re.S))
                deps = set(re.findall(r"<dependency>.*?<artifactId>\s*([^<\s]+)\s*</artifactId>", strip_exclusions(txt), re.S))
                self.modules[p.parent] = Module(p.parent, p, art.group(1) if art else p.parent.name, deps)
        self.config_text = "\n".join(t for p, (t, _) in files.items()
                                     if p.suffix in (".xml", ".properties", ".yml", ".yaml", ".java") and "openjpa" in t.lower())

    def module_of(self, p: Path) -> Optional[Module]:
        for parent in [p.parent, *p.parents]:
            if parent in self.modules:
                return self.modules[parent]
            if parent == self.root:
                break
        return self.modules.get(self.root)

    def depends_on(self, a: Module, b: Module, seen=None) -> bool:
        if a is b:
            return True
        seen = seen or set()
        for d in a.deps:
            for m in self.modules.values():
                if m.artifact == d and m.artifact not in seen:
                    seen.add(m.artifact)
                    if self.depends_on(m, b, seen):
                        return True
        return False

    @property
    def has_boot_parent(self) -> bool:
        return any("spring-boot-starter-parent" in t for p, (t, _) in self.files.items() if p.name == "pom.xml")

    @property
    def has_boot_bom(self) -> bool:
        return any("spring-boot-dependencies" in t or "spring-boot-starter-parent" in t
                   for p, (t, _) in self.files.items() if p.name == "pom.xml")


ENTITY_RE = re.compile(r"@\s*(?:javax\.persistence\.)?(Entity|MappedSuperclass|Embeddable)\b")


def is_openjpa_ann(jf: JavaFile, a: Ann) -> bool:
    if a.name.startswith("org.apache.openjpa."):
        return True
    if "." in a.name:
        return False
    simple = a.name
    explicit = {n.rsplit(".", 1)[-1]: n for (n, st, _s, _e) in jf.imports() if not st and not n.endswith("*")}
    if simple in explicit:
        return explicit[simple].startswith("org.apache.openjpa.")
    wild = [n for (n, st, _s, _e) in jf.imports() if n.endswith(".*")]
    if any(w.startswith("org.apache.openjpa.") for w in wild) and simple in OPENJPA_ANNOTATIONS:
        if simple in JAVAX_NAMES and "javax.persistence.*" in wild:
            return False
        return True
    return False


# ======================================================================================
# Java transforms
# ======================================================================================
class JavaTransformer:
    def __init__(self, plan: Plan, proj: Project, path: Path, jf: JavaFile, compat: str, opts: dict, generators: Dict[str, str]):
        self.plan, self.proj, self.path, self.jf, self.compat, self.opts = plan, proj, path, jf, compat, opts
        self.generators = generators
        self.is_entityish = bool(ENTITY_RE.search(jf.masked)) or any(
            is_openjpa_ann(jf, a) for a in jf.annotations())

    def note(self, sev, rule, pos_or_line, msg, is_line=False):
        line = pos_or_line if is_line else self.jf.line_of(pos_or_line)
        self.plan.add(sev, rule, self.path, line, msg)

    def run(self):
        self.api_types()
        for _ in range(2000):  # one edit per pass, re-parse after each (positions shift)
            if not self.openjpa_annotations():
                break
        self.ids()
        if self.is_entityish:
            self.behaviour()
        self._jpql_pass(rewrite=True)
        self.spring_config()
        self.cleanup_imports()
        self._jpql_pass(rewrite=False)  # record final text + final line numbers for the compile test
        self.leftovers()

    # ------------------------------------------------------------------ API types / exceptions
    def api_types(self):
        jf = self.jf
        cpkg = self.compat + ".openjpa"
        edits = []
        renames: Dict[str, str] = {}
        wildcard_api = None
        for (name, static, s, e) in jf.imports():
            if not name.startswith("org.apache.openjpa."):
                continue
            simple = name.rsplit(".", 1)[-1]
            if name.endswith(".*"):
                pkgname = name[:-2]
                # keep the OpenJPA wildcard until its annotations are migrated (cleanup_imports removes it);
                # add the stand-in package if API types are used
                if pkgname in ("org.apache.openjpa.persistence", "org.apache.openjpa.persistence.jdbc") and \
                        re.search(r"(?<![\w$.])(" + "|".join(API_MAP) + r")(?![\w$])", jf.masked) and not jf.has_import(f"{cpkg}.*"):
                    wildcard_api = s
                continue
            if static:
                continue
            if simple in API_MAP:
                target = API_MAP[simple]
                edits.append((s, e, f"import {cpkg}.{target};{jf.nl}"))
                if target.split(".")[-1] != simple:
                    renames[simple] = target.split(".")[-1]
                self.note("AUTO", "openjpa-api", s, f"{simple} -> Hibernate-backed stand-in {cpkg}.{target}")
            elif simple in EXC_MAP:
                target = EXC_MAP[simple]
                tsimple = target.rsplit(".", 1)[-1]
                if target.startswith("java.lang."):
                    edits.append((s, e, ""))
                else:
                    edits.append((s, e, f"import {target};{jf.nl}"))
                if tsimple != simple:
                    renames[simple] = tsimple
                self.note("AUTO", "openjpa-exception", s, f"{simple} -> {target} (OpenJPA's exception extends it)")
        jf.apply(edits)
        if wildcard_api is not None:
            jf.add_import(f"{cpkg}.*")
            self.note("AUTO", "openjpa-api", wildcard_api, f"OpenJPA API types via wildcard -> import {cpkg}.*")
        # wildcard users: add explicit javax imports for exception names used
        if any(n.startswith("org.apache.openjpa.persistence") and n.endswith(".*") for (n, _st, _s, _e) in jf.imports()):
            for simple, target in EXC_MAP.items():
                if re.search(r"(?<![\w$.])" + simple + r"(?![\w$])", jf.masked) and not jf.has_import(target):
                    tsimple = target.rsplit(".", 1)[-1]
                    if tsimple != simple:
                        renames[simple] = tsimple
                    if not target.startswith("java.lang.") and not jf.has_import("javax.persistence.*"):
                        jf.add_import(target)
        # fully qualified references in code
        fq_edits = []
        for m in re.finditer(r"\borg\.apache\.openjpa\.persistence\.(?:jdbc\.)?(" + IDENT + r")\b", jf.masked):
            simple = m.group(1)
            if simple in API_MAP:
                fq_edits.append((m.start(), m.end(), f"{cpkg}.{API_MAP[simple]}"))
            elif simple in EXC_MAP:
                fq_edits.append((m.start(), m.end(), EXC_MAP[simple]))
            elif m.group(0) == "org.apache.openjpa.persistence.PersistenceProviderImpl":
                fq_edits.append((m.start(), m.end(), "org.hibernate.jpa.HibernatePersistenceProvider"))
        jf.apply(fq_edits)
        if renames:
            jf.apply([(m.start(), m.end(), renames[m.group(0)])
                      for m in re.finditer(r"(?<![\w.$])(" + "|".join(map(re.escape, renames)) + r")(?![\w$])", jf.masked)])

    # ------------------------------------------------------------------ OpenJPA annotations
    def openjpa_annotations(self) -> bool:
        jf = self.jf
        blocks = jf.blocks() + [[a] for a in jf.annotations() if not a.top]
        for block in blocks:
            for a in block:
                if not is_openjpa_ann(jf, a):
                    continue
                handler = getattr(self, "ann_" + a.simple, None)
                if a.simple in DDL_ONLY:
                    if jf.apply([jf.remove_ann(a)]):
                        self.note("AUTO", "openjpa-ddl-annotation", a.start, f"@{a.simple} only affected DDL generation -> removed")
                        return True
                elif a.simple in PERF_ONLY:
                    if jf.apply([jf.remove_ann(a)]):
                        self.note("AUTO", "openjpa-tuning-annotation", a.start, f"@{a.simple} only tuned caching/fetching -> removed")
                        return True
                elif handler:
                    if handler(a, block):
                        return True
        return False

    def _block_ann(self, block, *names) -> Optional[Ann]:
        for a in block:
            if a.simple in names and not is_openjpa_ann(self.jf, a):
                return a
        return None

    def _replace_ann(self, a: Ann, text: str) -> bool:
        return self.jf.apply([(a.start, a.end, text)])

    def _args_text(self, a: Ann, rename: Dict[str, Optional[str]]) -> str:
        """Re-emit the arguments, renaming keys (None = drop)."""
        parts = []
        for x in self.jf.args(a):
            k = rename.get(x.key, x.key)
            if k is None:
                continue
            parts.append(f"{k} = {x.value}" if not (k == "value" and x.key == "value") else x.value)
        return ", ".join(parts)

    def _rewrite_nested(self, text: str) -> str:
        text = re.sub(r"@(?:org\.apache\.openjpa\.persistence\.jdbc\.)?XJoinColumn\b", "@javax.persistence.JoinColumn", text)
        text = re.sub(r"@(?:org\.apache\.openjpa\.persistence\.jdbc\.)?ElementJoinColumn\b", "@javax.persistence.JoinColumn", text)
        text = re.sub(r"\btarget\s*=", "referencedColumnName =", text)
        text = re.sub(r",?\s*\btargetField\s*=\s*\"[^\"]*\"", "", text)
        return text

    def _add_cascade_remove(self, rel: Ann) -> Tuple[int, int, str]:
        c = self.jf.arg(rel, "cascade")
        if c is None:
            return self.jf.add_attr(rel, "cascade = javax.persistence.CascadeType.REMOVE")
        if "ALL" in c.value or "REMOVE" in c.value:
            return (c.vstart, c.vstart, "")
        v = c.value.strip()
        if v.startswith("{"):
            return (c.vend - 1, c.vend - 1, ", javax.persistence.CascadeType.REMOVE")
        return (c.vstart, c.vend, "{" + v + ", javax.persistence.CascadeType.REMOVE}")

    def ann_ElementDependent(self, a, block):
        jf = self.jf
        rel = self._block_ann(block, "OneToMany")
        if rel:
            edits = [jf.remove_ann(a)]
            if jf.arg(rel, "orphanRemoval") is None:
                edits.append(jf.add_attr(rel, "orphanRemoval = true"))
            jf.apply(edits)
            self.note("AUTO", "openjpa-dependent", a.start, "@ElementDependent -> orphanRemoval = true")
            return True
        rel = self._block_ann(block, "ManyToMany")
        if rel:
            jf.apply([self._add_cascade_remove(rel), jf.remove_ann(a)])
            self.note("REVIEW", "openjpa-dependent", a.start,
                      "@ElementDependent on @ManyToMany -> cascade REMOVE (elements removed from the collection are no longer deleted)")
            return True
        jf.apply([jf.remove_ann(a)])
        self.note("AUTO", "openjpa-dependent", a.start, "@ElementDependent on an element collection is implicit -> removed")
        return True

    def ann_Dependent(self, a, block):
        jf = self.jf
        rel = self._block_ann(block, "OneToOne")
        if rel:
            edit = jf.add_attr(rel, "orphanRemoval = true") if jf.arg(rel, "orphanRemoval") is None else None
            jf.apply([e for e in (edit, jf.remove_ann(a)) if e])
            self.note("AUTO", "openjpa-dependent", a.start, "@Dependent -> orphanRemoval = true")
            return True
        rel = self._block_ann(block, "ManyToOne")
        if rel:
            jf.apply([self._add_cascade_remove(rel), jf.remove_ann(a)])
            self.note("REVIEW", "openjpa-dependent", a.start, "@Dependent on @ManyToOne -> cascade REMOVE")
            return True
        return False

    def ann_KeyDependent(self, a, block):
        self.jf.apply([self.jf.remove_ann(a)])
        self.note("REVIEW", "openjpa-dependent", a.start, "@KeyDependent removed (map keys are not deleted automatically by Hibernate)")
        return True

    def _rename_ann(self, a, new_name, rename=None, rule="openjpa-annotation"):
        args = self._args_text(a, rename or {}) if a.open is not None else None
        text = "@" + new_name + (f"({self._rewrite_nested(args)})" if args is not None else "")
        self._replace_ann(a, text)
        self.note("AUTO", rule, a.start, f"@{a.simple} -> @{new_name.rsplit('.', 1)[-1]}")
        return True

    def ann_ElementJoinColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.JoinColumn", {"target": "referencedColumnName", "targetField": None})

    def ann_ElementJoinColumns(self, a, block):
        return self._rename_ann(a, "javax.persistence.JoinColumns")

    def ann_XJoinColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.JoinColumn", {"target": "referencedColumnName", "targetField": None})

    def ann_XJoinColumns(self, a, block):
        return self._rename_ann(a, "javax.persistence.JoinColumns")

    def ann_ElementColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.Column")

    def ann_KeyColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.MapKeyColumn")

    def ann_KeyJoinColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.MapKeyJoinColumn", {"target": "referencedColumnName", "targetField": None})

    def ann_OrderColumn(self, a, block):
        return self._rename_ann(a, "javax.persistence.OrderColumn", {"enabled": None, "updatable": "updatable", "insertable": "insertable"})

    def ann_ContainerTable(self, a, block):
        coll = self._block_ann(block, "ElementCollection") or any(x.simple in ("PersistentCollection", "PersistentMap") for x in block)
        target = "javax.persistence.CollectionTable" if coll else "javax.persistence.JoinTable"
        return self._rename_ann(a, target, {"joinForeignKey": None, "joinIndex": None})

    def ann_PersistentCollection(self, a, block):
        if self.jf.arg(a, "mappedBy"):
            return False
        return self._rename_ann(a, "javax.persistence.ElementCollection",
                                {"elementType": "targetClass", "elementCascade": None, "elementEmbedded": None})

    def ann_PersistentMap(self, a, block):
        if self.jf.arg(a, "mappedBy"):
            return False
        return self._rename_ann(a, "javax.persistence.ElementCollection",
                                {"elementType": "targetClass", "keyType": None, "elementCascade": None, "keyCascade": None,
                                 "elementEmbedded": None, "keyEmbedded": None})

    def ann_Persistent(self, a, block):
        jf = self.jf
        if jf.arg(a, "mappedBy") or jf.arg(a, "cascade"):
            return False
        emb = jf.arg(a, "embedded")
        new = self._args_text(a, {"embedded": None, "cascade": None}) if a.open is not None else ""
        text = "@javax.persistence.Basic" + (f"({new})" if new else "")
        if emb and "true" in emb.value:
            text = "@javax.persistence.Embedded"
        self._replace_ann(a, text)
        self.note("AUTO", "openjpa-annotation", a.start, f"@Persistent -> {text.split('(')[0]}")
        return True

    def ann_ReadOnly(self, a, block):
        jf = self.jf
        target = self._block_ann(block, "Column", "JoinColumn")
        if target:
            missing = [attr for attr in ("insertable", "updatable") if jf.arg(target, attr) is None]
            edits = [jf.remove_ann(a)]
            if missing:
                edits.append(jf.add_attr(target, ", ".join(f"{m} = false" for m in missing)))
            jf.apply(edits)
        else:
            rel = self._block_ann(block, "ManyToOne", "OneToOne")
            col = "javax.persistence.JoinColumn" if rel else "javax.persistence.Column"
            self._replace_ann(a, f"@{col}(insertable = false, updatable = false)")
        self.note("AUTO", "openjpa-annotation", a.start, "@ReadOnly -> insertable = false, updatable = false")
        return True

    def ann_FetchGroups(self, a, block):
        return self._rename_ann(a, "javax.persistence.NamedEntityGraphs")

    def ann_FetchGroup(self, a, block):
        text = self.jf.src[a.start:a.end]
        text = re.sub(r"^@(?:org\.apache\.openjpa\.persistence\.)?FetchGroup", "@javax.persistence.NamedEntityGraph", text)
        text = re.sub(r"\battributes\s*=", "attributeNodes =", text)
        text = re.sub(r"@(?:org\.apache\.openjpa\.persistence\.)?FetchAttribute\s*\(\s*(?:name\s*=\s*)?(\"[^\"]*\")[^)]*\)",
                      r"@javax.persistence.NamedAttributeNode(\1)", text)
        text = re.sub(r",?\s*\b(fetchGroups|postLoad)\s*=\s*(\{[^}]*\}|\"[^\"]*\"|true|false)", "", text)
        self._replace_ann(a, text)
        self.note("AUTO", "openjpa-fetchgroup", a.start, "@FetchGroup -> @NamedEntityGraph (FetchPlan.addFetchGroup uses it)")
        return True

    def ann_FetchAttribute(self, a, block):
        return False  # handled inside FetchGroup

    def ann_Nonpolymorphic(self, a, block):
        self._replace_ann(a, "@org.hibernate.annotations.Polymorphism(type = org.hibernate.annotations.PolymorphismType.EXPLICIT)")
        self.note("AUTO", "openjpa-annotation", a.start, "@Nonpolymorphic -> @Polymorphism(EXPLICIT)")
        return True

    def ann_ElementType(self, a, block):
        jf = self.jf
        rel = self._block_ann(block, "OneToMany", "ManyToMany")
        val = jf.arg(a, "value")
        if val is None:
            return False
        if rel and jf.arg(rel, "targetEntity") is None:
            jf.apply([jf.add_attr(rel, f"targetEntity = {val.value}"), jf.remove_ann(a)])
        else:
            coll = self._block_ann(block, "ElementCollection")
            if coll and jf.arg(coll, "targetClass") is None:
                jf.apply([jf.add_attr(coll, f"targetClass = {val.value}"), jf.remove_ann(a)])
            else:
                jf.apply([jf.remove_ann(a)])
        self.note("AUTO", "openjpa-annotation", a.start, "@ElementType -> targetEntity/targetClass")
        return True

    def ann_Type(self, a, block):
        jf = self.jf
        if any(x.simple in ("ExternalValues", "Externalizer") for x in block):
            return False  # consumed by the converter generation
        rel = self._block_ann(block, "ManyToOne", "OneToOne")
        val = jf.arg(a, "value")
        if rel and val is not None:
            if jf.arg(rel, "targetEntity") is None:
                jf.apply([jf.add_attr(rel, f"targetEntity = {val.value}"), jf.remove_ann(a)])
            else:
                jf.apply([jf.remove_ann(a)])
            self.note("AUTO", "openjpa-annotation", a.start, "@Type -> targetEntity")
            return True
        return False

    def ann_ExternalValues(self, a, block):
        return self._converter(a, block, external_values=True)

    def ann_Externalizer(self, a, block):
        return self._converter(a, block, external_values=False)

    def _member_for_block(self, block) -> Optional[Tuple[int, int, str]]:
        return self.jf.decl_after(block)

    def _decl_type_name(self, block) -> Tuple[Optional[str], Optional[str], bool]:
        s, e, text = self.jf.decl_after(block)
        mtext = self.jf.masked[s:e]
        if "(" in mtext:  # getter
            m = re.match(r"\s*(?:(?:public|protected|private|static|final|abstract)\s+)*([\w.<>\[\], ?]+?)\s+(" + IDENT + r")\s*\(", mtext)
            return (m.group(1).strip(), m.group(2), True) if m else (None, None, True)
        m = re.match(r"\s*(?:(?:public|protected|private|static|final|transient|volatile)\s+)*([\w.<>\[\], ?]+?)\s+(" + IDENT + r")\s*$", mtext)
        return (m.group(1).strip(), m.group(2), False) if m else (None, None, False)

    def _converter(self, a, block, external_values: bool) -> bool:
        jf = self.jf
        jtype, name, _getter = self._decl_type_name(block)
        if not jtype or "<" in jtype:
            return False
        box = {"int": "Integer", "long": "Long", "short": "Short", "byte": "Byte", "char": "Character", "boolean": "Boolean",
               "double": "Double", "float": "Float"}
        jbox = box.get(jtype, jtype)
        type_ann = next((x for x in block if x.simple == "Type" and is_openjpa_ann(jf, x)), None)
        dtype = "String"
        if type_ann is not None:
            v = jf.arg(type_ann, "value")
            if v:
                dtype = box.get(v.value.replace(".class", "").strip(), v.value.replace(".class", "").strip())
        cls_name = name[0].upper() + name[1:] + ("ExternalValuesConverter" if external_values else "ExternalizerConverter")
        if external_values:
            v = jf.arg(a, "value")
            pairs = re.findall(r'"([^"=]*)=([^"]*)"', v.value if v else "")
            if not pairs:
                return False

            def lit(val, t):
                if t == "String":
                    return q(val)
                if t == "Character" and len(val) == 1:
                    return "Character.valueOf('" + val.replace("\\", "\\\\").replace("'", "\\'") + "')"
                if t == "Boolean" and val.lower() in ("true", "false"):
                    return f"Boolean.{val.upper()}"
                if t in ("Integer", "Long", "Short", "Byte", "Double", "Float"):
                    return f"{t}.valueOf({q(val)})"
                return None
            if any(lit(j, jbox) is None or lit(d, dtype) is None for j, d in pairs):
                return False
            ind = "            "
            to_db = "".join(f"{ind}if ({lit(j, jbox)}.equals(v)) return {lit(d, dtype)};\n" for j, d in pairs)
            to_java = "".join(f"{ind}if ({lit(d, dtype)}.equals(v)) return {lit(j, jbox)};\n" for j, d in pairs)
            body_db = f"{ind}if (v == null) return null;\n{to_db}{ind}throw new IllegalArgumentException(\"No external value for \" + v);\n"
            body_java = f"{ind}if (v == null) return null;\n{to_java}{ind}throw new IllegalArgumentException(\"Unknown external value \" + v);\n"
        else:
            ext = unq(jf.arg(a, "value").value) if jf.arg(a, "value") else None
            fac_ann = next((x for x in block if x.simple == "Factory" and is_openjpa_ann(jf, x)), None)
            fac = unq(jf.arg(fac_ann, "value").value) if fac_ann is not None and jf.arg(fac_ann, "value") else None
            if not ext:
                return False
            to_db_expr = f"{ext}(v)" if "." in ext else f"v.{ext}()"
            if fac is None:
                to_java_expr = f"new {jbox}(v)"
            elif "." in fac:
                to_java_expr = f"{fac}(v)"
            else:
                to_java_expr = f"{jbox}.{fac}(v)"
            body_db = f"            return v == null ? null : {to_db_expr};\n"
            body_java = f"            return v == null ? null : {to_java_expr};\n"
        nl = jf.nl
        conv = (f"\n    /** Generated from OpenJPA @{a.simple} on {name}. */\n"
                f"    public static class {cls_name} implements javax.persistence.AttributeConverter<{jbox}, {dtype}> {{\n"
                f"        @Override\n        public {dtype} convertToDatabaseColumn({jbox} v) {{\n{body_db}        }}\n\n"
                f"        @Override\n        public {jbox} convertToEntityAttribute({dtype} v) {{\n{body_java}        }}\n    }}\n").replace("\n", nl)
        typ = jf.primary_type()
        if typ is None:
            return False
        owner = typ[1]
        edits = [(a.start, a.end, f"@javax.persistence.Convert(converter = {owner}.{cls_name}.class)")]
        for x in block:
            if x is not a and x.simple in ("Type", "Factory", "Externalizer", "ExternalValues") and is_openjpa_ann(jf, x):
                edits.append(jf.remove_ann(x))
        close = typ[4]
        edits.append((close, close, conv))
        jf.apply(edits)
        self.note("AUTO", "openjpa-converter", a.start,
                  f"@{a.simple} on {name} -> generated AttributeConverter {owner}.{cls_name}<{jbox}, {dtype}>")
        return True

    def ann_Factory(self, a, block):
        return False  # consumed by Externalizer

    def ann_VersionColumn(self, a, block):
        return self._surrogate_version(a, block)

    def ann_VersionStrategy(self, a, block):
        return self._surrogate_version(a, block)

    def _surrogate_version(self, a, block) -> bool:
        jf = self.jf
        if re.search(r"@\s*(?:javax\.persistence\.)?Version\b", jf.masked):
            jf.apply([jf.remove_ann(x) for x in block if x.simple in ("VersionColumn", "VersionStrategy") and is_openjpa_ann(jf, x)])
            return True
        vc = next((x for x in block if x.simple == "VersionColumn" and is_openjpa_ann(jf, x)), None)
        vs = next((x for x in block if x.simple == "VersionStrategy" and is_openjpa_ann(jf, x)), None)
        strategy = unq(jf.arg(vs, "value").value) if vs is not None and jf.arg(vs, "value") else "version-number"
        col = unq(jf.arg(vc, "name").value) if vc is not None and jf.arg(vc, "name") else "VERSN"
        typ = jf.primary_type()
        if typ is None:
            return False
        nl = jf.nl
        edits = [jf.remove_ann(x) for x in block if x.simple in ("VersionColumn", "VersionStrategy") and is_openjpa_ann(jf, x)]
        if strategy in ("version-number", "number"):
            edits.append((typ[3] + 1, typ[3] + 1, f"{nl}    @javax.persistence.Version{nl}    @javax.persistence.Column(name = {q(col)}){nl}"
                                                  f"    private int openjpaVersion;{nl}"))
        elif strategy in ("date", "timestamp"):
            edits.append((typ[3] + 1, typ[3] + 1, f"{nl}    @javax.persistence.Version{nl}    @javax.persistence.Column(name = {q(col)}){nl}"
                                                  f"    private java.sql.Timestamp openjpaVersion;{nl}"))
        elif strategy == "state-comparison":
            first = block[0]
            edits.append(jf.insert_before_block(block, "@org.hibernate.annotations.OptimisticLocking(type = org.hibernate.annotations.OptimisticLockType.ALL)"
                                                + nl + "@org.hibernate.annotations.DynamicUpdate"))
        elif strategy != "none":
            return False
        jf.apply(edits)
        self.note("AUTO", "openjpa-version", a.start, f"OpenJPA surrogate version ({strategy}, column {col}) -> mapped version")
        return True

    def ann_DataStoreId(self, a, block):
        return self._datastore_id(a, block)

    def ann_DataStoreIdColumn(self, a, block):
        return self._datastore_id(a, block)

    def _datastore_id(self, a, block) -> bool:
        jf = self.jf
        if re.search(r"@\s*(?:javax\.persistence\.)?(Id|EmbeddedId)\b", jf.masked):
            return False
        ds = next((x for x in block if x.simple == "DataStoreId" and is_openjpa_ann(jf, x)), None)
        dc = next((x for x in block if x.simple == "DataStoreIdColumn" and is_openjpa_ann(jf, x)), None)
        col = unq(jf.arg(dc, "name").value) if dc is not None and jf.arg(dc, "name") else "ID"
        strategy = "AUTO"
        gen_ref = None
        if ds is not None:
            st = jf.arg(ds, "strategy")
            if st:
                strategy = st.value.rsplit(".", 1)[-1]
            g = jf.arg(ds, "generator")
            gen_ref = unq(g.value) if g else None
        typ = jf.primary_type()
        if typ is None:
            return False
        nl = jf.nl
        if strategy == "IDENTITY":
            gen = "@javax.persistence.GeneratedValue(strategy = javax.persistence.GenerationType.IDENTITY)"
        elif gen_ref:
            gen = f"@javax.persistence.GeneratedValue(generator = {q(gen_ref)})"
        else:
            gen = (f"@org.hibernate.annotations.GenericGenerator(name = {q(SYSTEM_GEN)}, strategy = {q(self.compat + '.OpenJpaSystemGenerator')}){nl}"
                   f"    @javax.persistence.GeneratedValue(generator = {q(SYSTEM_GEN)})")
        field_text = (f"{nl}    /** OpenJPA datastore identity. */{nl}    @javax.persistence.Id{nl}    {gen}{nl}"
                      f"    @javax.persistence.Column(name = {q(col)}){nl}    private Long openjpaId;{nl}")
        edits = [jf.remove_ann(x) for x in block if x.simple in ("DataStoreId", "DataStoreIdColumn") and is_openjpa_ann(jf, x)]
        edits.append((typ[3] + 1, typ[3] + 1, field_text))
        jf.apply(edits)
        self.note("AUTO", "openjpa-datastore-id", a.start, f"OpenJPA datastore identity -> explicit @Id openjpaId (column {col})")
        return True

    # ------------------------------------------------------------------ ids
    def ids(self):
        jf = self.jf
        sysgen = f"@org.hibernate.annotations.GenericGenerator(name = {q(SYSTEM_GEN)}, strategy = {q(self.compat + '.OpenJpaSystemGenerator')})"
        for _ in range(50):
            done = True
            for block in jf.blocks():
                for a in block:
                    if a.simple == "GeneratedValue" and not is_openjpa_ann(jf, a):
                        strat = jf.arg(a, "strategy")
                        strat = strat.value.rsplit(".", 1)[-1] if strat else "AUTO"
                        gen = jf.arg(a, "generator")
                        gname = unq(gen.value) if gen else None
                        has_gg = any(x.simple == "GenericGenerator" for x in block)
                        if strat == "IDENTITY":
                            self.note("RUNTIME", "id-identity", a.start,
                                      "IDENTITY: INSERT deferred to flush with the final state, id assigned then (OpenJPA semantics, compat layer)")
                        if gname is None and strat in ("AUTO", "SEQUENCE", "TABLE"):
                            jf.apply([(a.start, a.end, f"@GeneratedValue(generator = {q(SYSTEM_GEN)})" if a.name == "GeneratedValue"
                                       else f"@{a.name}(generator = {q(SYSTEM_GEN)})"),
                                      jf.insert_before_block(block, sysgen)])
                            self.note("AUTO", "id-system-sequence", a.start,
                                      f"@GeneratedValue({strat}) used OpenJPA's system sequence -> OpenJpaSystemGenerator (same table/sequence, same blocks)")
                            done = False
                            break
                        if gname in UUID_GENERATORS and not has_gg:
                            fmt = UUID_GENERATORS[gname]
                            jf.apply([jf.insert_before_block(block,
                                      f"@org.hibernate.annotations.GenericGenerator(name = {q(gname)}, strategy = {q(self.compat + '.OpenJpaUuidGenerator')}, "
                                      f"parameters = @org.hibernate.annotations.Parameter(name = \"format\", value = {q(fmt)}))")])
                            self.note("AUTO", "id-uuid", a.start, f"OpenJPA '{gname}' -> OpenJpaUuidGenerator (same format)")
                            done = False
                            break
                        if gname and gname not in self.generators and gname not in UUID_GENERATORS and not has_gg:
                            self.note("REVIEW", "id-named-generator", a.start,
                                      f"generator '{gname}' is not declared in Java sources (orm.xml?): Hibernate uses it with pooled-lo; "
                                      "OpenJpaMigrationTest checks it does not reuse ids")
                    elif a.simple in ("SequenceGenerator", "TableGenerator") and not is_openjpa_ann(jf, a):
                        if self._rewrite_generator(a):
                            done = False
                            break
                    elif a.simple in ("SequenceGenerators", "TableGenerators") and not is_openjpa_ann(jf, a):
                        jf.apply([(a.start, a.name_end, "@org.hibernate.annotations.GenericGenerators")])
                        done = False
                        break
                if not done:
                    break
            # nested generators inside @SequenceGenerators(...)
            if done:
                for a in jf.annotations():
                    if not a.top and a.simple in ("SequenceGenerator", "TableGenerator") and self._rewrite_generator(a):
                        done = False
                        break
            if done:
                break

    def _rewrite_generator(self, a: Ann) -> bool:
        jf = self.jf
        name = unq(jf.arg(a, "name").value) if jf.arg(a, "name") else None
        if not name:
            return False
        get = lambda k: unq(jf.arg(a, k).value) if jf.arg(a, k) else None  # noqa: E731
        params = []
        if a.simple == "SequenceGenerator":
            seq = get("sequenceName")
            if not seq:
                seq = name
                self.note("REVIEW", "id-sequence", a.start, f"@SequenceGenerator '{name}' has no sequenceName; OpenJPA used the generator name")
            params.append(("sequence", seq))
            if get("schema"):
                params.append(("schema", get("schema")))
            strategy = self.compat + ".OpenJpaSequenceGenerator"
            msg = f"@SequenceGenerator '{name}' -> OpenJpaSequenceGenerator (block size = real DB INCREMENT, never overlaps OpenJPA)"
        else:
            params += [("table", get("table") or "OPENJPA_SEQUENCES_TABLE"), ("pk-column", get("pkColumnName") or "ID"),
                       ("value-column", get("valueColumnName") or "SEQUENCE_VALUE"), ("pk-value", get("pkColumnValue") or name),
                       ("allocate", get("allocationSize") or "50"), ("initial-value", get("initialValue") or "1")]
            if get("schema"):
                params.append(("schema", get("schema")))
            strategy = self.compat + ".OpenJpaTableGenerator"
            msg = f"@TableGenerator '{name}' -> OpenJpaTableGenerator (OpenJPA block semantics)"
        p = ", ".join(f"@org.hibernate.annotations.Parameter(name = {q(k)}, value = {q(v)})" for k, v in params)
        jf.apply([(a.start, a.end, f"@org.hibernate.annotations.GenericGenerator(name = {q(name)}, strategy = {q(strategy)}, parameters = {{{p}}})")])
        self.note("AUTO", "id-generator", a.start, msg)
        return True

    # ------------------------------------------------------------------ behaviour
    def behaviour(self):
        jf = self.jf
        # equals()/getClass(): proxies are subclasses
        edits = []
        for m in re.finditer(r"(?<![\w.])(?:this\s*\.\s*)?getClass\(\)\s*(!=|==)\s*(" + IDENT + r")\s*\.\s*getClass\(\)", jf.masked):
            edits.append((m.start(), m.end(), f"org.hibernate.Hibernate.getClass(this) {m.group(1)} org.hibernate.Hibernate.getClass({m.group(2)})"))
        for m in re.finditer(r"(?<![\w.])(?:this\s*\.\s*)?getClass\(\)\s*\.\s*equals\(\s*(" + IDENT + r")\s*\.\s*getClass\(\)\s*\)", jf.masked):
            edits.append((m.start(), m.end(), f"org.hibernate.Hibernate.getClass(this).equals(org.hibernate.Hibernate.getClass({m.group(1)}))"))
        if jf.apply(edits):
            self.note("AUTO", "equals-getclass", edits[0][0], "getClass() comparison -> Hibernate.getClass() (proxy-safe)")
        # per declaration
        for _ in range(200):
            changed = False
            for block in jf.blocks():
                names = {a.simple for a in block}
                s, e, decl = jf.decl_after(block)
                mdecl = jf.masked[s:e]
                lazy_to_one = [a for a in block if a.simple in ("ManyToOne", "OneToOne") and re.search(r"FetchType\s*\.\s*LAZY|\bLAZY\b", jf.masked[a.start:a.end])]
                if lazy_to_one and self.opts.get("enhancement", True) and "LazyToOne" not in names:
                    jf.apply([jf.insert_before_block(block, "@org.hibernate.annotations.LazyToOne(org.hibernate.annotations.LazyToOneOption.NO_PROXY)")])
                    self.note("AUTO", "lazy-to-one", lazy_to_one[0].start,
                              "LAZY to-one -> NO_PROXY with build-time enhancement: real entity class, like OpenJPA")
                    changed = True
                    break
                eager_bag = [a for a in block if a.simple in ("OneToMany", "ManyToMany", "ElementCollection")
                             and re.search(r"FetchType\s*\.\s*EAGER|\bEAGER\b", jf.masked[a.start:a.end])]
                if eager_bag and "Fetch" not in names and "OrderColumn" not in names and re.search(r"\b(List|Collection)\s*<", mdecl):
                    jf.apply([jf.insert_before_block(block, "@org.hibernate.annotations.Fetch(org.hibernate.annotations.FetchMode.SUBSELECT)")])
                    self.note("AUTO", "eager-bag", eager_bag[0].start,
                              "EAGER List/Collection -> @Fetch(SUBSELECT): avoids MultipleBagFetchException, same data")
                    changed = True
                    break
            if not changed:
                break
        self.char_fields()
        self.no_arg_ctor()

    def char_fields(self):
        jf = self.jf
        if not self.opts.get("chars_as_numbers", True):
            return
        typ = jf.primary_type()
        if typ is None or not ENTITY_RE.search(jf.masked):
            return
        members = jf.members(typ[3], typ[4])
        prop_access = any(m.kind == "method" and any(a.simple in ("Id", "EmbeddedId") for a in m.anns) for m in members)
        edits = []
        for m in members:
            want = (m.kind == "method" and prop_access and m.name.startswith("get") and not m.params) or (m.kind == "field" and not prop_access)
            if not want or m.type not in ("char", "Character", "java.lang.Character"):
                continue
            if "static" in m.modifiers or "transient" in m.modifiers:
                continue
            if any(a.simple in ("Transient", "Convert", "Id", "EmbeddedId", "Version", "Enumerated", "Lob")
                   or (a.simple == "Column" and "columnDefinition" in jf.src[a.start:a.end]) for a in m.anns):
                continue
            text = f"@javax.persistence.Convert(converter = {self.compat}.CharAsNumberConverter.class)"
            pos = m.anns[0].start if m.anns else m.start
            edits.append((pos, pos, text + jf.nl + jf.indent_at(pos)))
            self.note("AUTO", "char-as-number", pos, f"{m.name}: OpenJPA stored chars as numbers -> CharAsNumberConverter")
        jf.apply(edits)

    def no_arg_ctor(self):
        jf = self.jf
        for (kind, name, dstart, bopen, bclose) in jf.type_decls():
            if kind != "class":
                continue
            head = jf.masked[max(0, dstart - 600):dstart]
            if not ENTITY_RE.search(head.split(";")[-1].split("}")[-1]):
                continue
            members = jf.members(bopen, bclose)
            ctors = [m for m in members if m.kind == "ctor" and m.name == name]
            if not ctors or any(not m.params.strip() for m in ctors):
                continue
            finals = [m for m in members if m.kind == "field" and "final" in m.modifiers and "static" not in m.modifiers and not m.has_init]
            if finals:
                self.plan.add("BLOCKER", "no-arg-constructor", self.path, jf.line_of(dstart),
                              f"{name} has no no-arg constructor (OpenJPA's enhancer added one) and final fields "
                              f"{[m.name for m in finals]}: Hibernate cannot instantiate it")
                continue
            nl = jf.nl
            jf.apply([(bopen + 1, bopen + 1, f"{nl}{nl}    /** Required by Hibernate (OpenJPA's enhancer generated it). */{nl}"
                                             f"    protected {name}() {{{nl}    }}{nl}")])
            self.note("AUTO", "no-arg-constructor", dstart, f"{name}: added protected no-arg constructor (OpenJPA's enhancer generated it)")
            return self.no_arg_ctor()

    # ------------------------------------------------------------------ JPQL
    def jpql(self):
        self._jpql_pass(rewrite=True)
        self._jpql_pass(rewrite=False)

    def _jpql_targets(self) -> List[Tuple[int, int, str]]:
        jf = self.jf
        targets: List[Tuple[int, int, str]] = []  # (start, end, location kind)
        for a in jf.annotations():
            if a.simple == "NamedQuery":
                x = jf.arg(a, "query")
                if x:
                    targets.append((x.vstart, x.vend, "@NamedQuery"))
            elif a.simple == "Query" and a.open is not None:
                if re.search(r"nativeQuery\s*=\s*true", jf.masked[a.start:a.end]):
                    continue
                x = jf.arg(a, "value")
                if x:
                    targets.append((x.vstart, x.vend, "@Query"))
        for m in re.finditer(r"\bcreateQuery\s*\(", jf.masked):
            open_ = m.end() - 1
            close = match_close(jf.masked, open_)
            depth, end = 0, close
            for i in range(open_ + 1, close):
                ch = jf.masked[i]
                if ch in "({[":
                    depth += 1
                elif ch in ")}]":
                    depth -= 1
                elif ch == "," and depth == 0:
                    end = i
                    break
            targets.append((open_ + 1, end, "createQuery"))
        return targets

    def _jpql_pass(self, rewrite: bool):
        jf = self.jf
        edits = []
        for start, end, kind in self._jpql_targets():
            lits = jf.literals_in(start, end)
            if not lits:
                continue
            values = [JavaFile.literal_value(jf.src[s:e]) for s, e in lits]
            full = "".join(values)
            if not rewrite:
                if jf.only_literals(start, end):
                    self.plan.state.setdefault("jpql", []).append(
                        (f"{self.path.relative_to(self.plan.root).as_posix()}:{jf.line_of(start)}", full))
                continue
            if re.search(r"\?\d", full) or not re.search(r"\?(?!\d)", re.sub(r"'[^']*'", "", full)):
                continue
            n = 0
            for (s, e) in lits:
                lit = jf.src[s:e]
                if lit.startswith('"""'):
                    continue
                out, in_str = [], False
                for ch in lit[1:-1]:
                    if ch == "'":
                        in_str = not in_str
                    out.append(ch)
                    if ch == "?" and not in_str:
                        n += 1
                        out.append(str(n))
                edits.append((s, e, '"' + "".join(out) + '"'))
            self.note("AUTO", "jpql-positional", start, f"{kind}: JDBC-style '?' -> ?1..?{n} (Hibernate rejects plain '?')")
        jf.apply(edits)

    # ------------------------------------------------------------------ Spring config
    def spring_config(self):
        jf = self.jf
        edits = []
        for old, new in (("OpenJpaVendorAdapter", "org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter"),
                         ("OpenJpaDialect", "org.springframework.orm.jpa.vendor.HibernateJpaDialect")):
            for (n, st, s, e) in jf.imports():
                if n.endswith("." + old):
                    edits.append((s, e, ""))
            for m in re.finditer(r"(?<![\w$])(?:[\w]+\.)*" + old + r"(?![\w$])", jf.masked):
                if re.search(r"\bclass\s+$", jf.masked[max(0, m.start() - 20):m.start()]):
                    continue
                edits.append((m.start(), m.end(), new))
        if jf.apply(edits):
            self.note("AUTO", "spring-vendor-adapter", 0 if not edits else edits[0][0],
                      "OpenJPA vendor adapter/dialect -> Hibernate (the compat layer also enforces it at runtime)")

    # ------------------------------------------------------------------ imports / leftovers
    def cleanup_imports(self):
        jf = self.jf
        code = jf.masked
        for (n, st, s, e) in jf.imports():
            if n.startswith("org.apache.openjpa.") and not n.endswith("*"):
                simple = n.rsplit(".", 1)[-1]
                rest = code[:s] + code[e:]
                if not re.search(r"(?<![\w$])" + re.escape(simple) + r"(?![\w$])", rest):
                    jf.remove_import(n)
                    return self.cleanup_imports()
        # wildcard openjpa imports no longer needed
        for (n, st, s, e) in jf.imports():
            if n.startswith("org.apache.openjpa.") and n.endswith("*"):
                if not any(is_openjpa_ann(jf, a) for a in jf.annotations()):
                    jf.remove_import(n)
                    return self.cleanup_imports()

    def leftovers(self):
        jf = self.jf
        for a in jf.annotations():
            if is_openjpa_ann(jf, a):
                self.plan.add("BLOCKER", "openjpa-annotation", self.path, jf.line_of(a.start),
                              f"@{a.simple}: no exact Hibernate equivalent in this context")
        for m in re.finditer(r"org\.apache\.openjpa\.[\w.]*\w(\.\*)?", jf.masked):
            what = m.group(0)
            msg = (f"import {what} is still needed by the OpenJPA annotations reported above" if what.endswith("*")
                   else f"{what}: OpenJPA API without a Hibernate equivalent")
            self.plan.add("BLOCKER", "openjpa-reference", self.path, jf.line_of(m.start()), msg)


# ======================================================================================
# non-Java transforms
# ======================================================================================
def transform_pom(plan: Plan, proj: Project, p: Path, txt: str, opts: dict) -> str:
    mod = proj.modules.get(p.parent)
    n_before = txt

    def drop_dep(m):
        return "" if "org.apache.openjpa" in strip_exclusions(m.group(0)) else m.group(0)

    txt = re.sub(r"[ \t]*<dependency>.*?</dependency>[ \t]*\r?\n?", drop_dep, txt, flags=re.S)
    def drop_plugin(m):
        own = re.search(r"<artifactId>\s*([^<\s]+)\s*</artifactId>", m.group(0))
        return "" if own and "openjpa" in own.group(1) else m.group(0)

    txt = re.sub(r"[ \t]*<plugin>.*?</plugin>[ \t]*\r?\n?", drop_plugin, txt, flags=re.S)
    txt = re.sub(r"[ \t]*<exclusion>\s*<groupId>\s*org\.hibernate(?:\.orm)?\s*</groupId>\s*<artifactId>\s*hibernate-core\s*</artifactId>\s*</exclusion>[ \t]*\r?\n?", "", txt)
    txt = re.sub(r"[ \t]*<exclusions>\s*</exclusions>[ \t]*\r?\n?", "", txt)
    txt = re.sub(r"[ \t]*<(openjpa[\w.-]*)>[^<]*</\1>[ \t]*\r?\n?", "", txt)
    if txt != n_before:
        plan.add("AUTO", "pom-openjpa", p, 1, "removed OpenJPA dependencies, enhancer plugin, version properties, hibernate-core exclusions")
    return txt


def add_dependency(txt: str, xml: str) -> str:
    m = re.search(r"(\n([ \t]*)</dependencies>)", re.sub(r"<dependencyManagement>.*?</dependencyManagement>",
                                                          lambda x: " " * len(x.group(0)), txt, flags=re.S))
    if m:
        indent = m.group(2) + "    "
        block = "\n".join(indent + l if l.strip() else l for l in xml.strip("\n").split("\n"))
        return txt[:m.start(1)] + "\n" + block + txt[m.start(1):]
    pm = re.search(r"\n([ \t]*)</project>", txt)
    block = "\n    <dependencies>\n" + "\n".join("        " + l for l in xml.strip("\n").split("\n")) + "\n    </dependencies>"
    return txt[:pm.start()] + block + txt[pm.start():] if pm else txt


def add_plugin(txt: str, xml: str) -> str:
    stripped = re.sub(r"<pluginManagement>.*?</pluginManagement>", lambda x: " " * len(x.group(0)), txt, flags=re.S)
    stripped = re.sub(r"<profiles>.*?</profiles>", lambda x: " " * len(x.group(0)), stripped, flags=re.S)
    m = re.search(r"<build>.*?(\n([ \t]*)</plugins>)", stripped, re.S)
    if m:
        indent = m.group(2) + "    "
        block = "\n".join(indent + l for l in xml.strip("\n").split("\n"))
        return txt[:m.start(1)] + "\n" + block + txt[m.start(1):]
    b = re.search(r"<build>", stripped)
    plugins = "\n        <plugins>\n" + "\n".join("            " + l for l in xml.strip("\n").split("\n")) + "\n        </plugins>"
    if b:
        return txt[:b.end()] + plugins + txt[b.end():]
    pm = re.search(r"\n([ \t]*)</project>", txt)
    return txt[:pm.start()] + "\n    <build>" + plugins + "\n    </build>" + txt[pm.start():] if pm else txt


def dep_xml(group: str, artifact: str, version: Optional[str], scope: Optional[str] = None, optional=False) -> str:
    s = f"<dependency>\n    <groupId>{group}</groupId>\n    <artifactId>{artifact}</artifactId>\n"
    if version:
        s += f"    <version>{version}</version>\n"
    if scope:
        s += f"    <scope>{scope}</scope>\n"
    if optional:
        s += "    <optional>true</optional>\n"
    return s + "</dependency>"


def transform_text(plan: Plan, p: Path, txt: str) -> str:
    before = txt
    # -javaagent:...openjpa...jar (surefire argLine, Dockerfile, scripts) would fail without OpenJPA
    txt = re.sub(r"[ \t]*-javaagent:[^\s\"'<]*openjpa[^\s\"'<]*", "", txt)
    if txt != before:
        plan.add("AUTO", "openjpa-javaagent", p, 1, "removed -javaagent for the OpenJPA enhancer")
    b2 = txt
    txt = re.sub(r"org\.apache\.openjpa\.persistence\.PersistenceProviderImpl", "org.hibernate.jpa.HibernatePersistenceProvider", txt)
    if p.suffix in (".properties", ".yml", ".yaml"):
        txt = re.sub(r"((?:database-platform|databasePlatform)\s*[:=]\s*)\S*openjpa\S*", r"\1org.hibernate.dialect.DB297Dialect", txt)
    if txt != b2:
        plan.add("AUTO", "openjpa-provider", p, 1, "OpenJPA provider/dictionary class names -> Hibernate")
    if p.suffix == ".xml" and p.name != "pom.xml":
        def fix_query(m):
            body = m.group(2)
            if re.search(r"\?\d", body) or "?" not in body:
                return m.group(0)
            n = [0]

            def num(_):
                n[0] += 1
                return f"?{n[0]}"
            return m.group(1) + re.sub(r"\?(?!\d)", num, body) + m.group(3)
        b3 = txt
        txt = re.sub(r"(<named-query\b[^>]*>\s*<query>)(.*?)(</query>)", fix_query, txt, flags=re.S)
        if txt != b3:
            plan.add("AUTO", "jpql-positional", p, 1, "orm.xml named queries: '?' -> ?1..?n")
        for m in re.finditer(r"<named-query\b[^>]*>\s*<query>(.*?)</query>", txt, re.S):
            body = re.sub(r"<!\[CDATA\[(.*?)\]\]>", r"\1", m.group(1), flags=re.S).strip()
            plan.state.setdefault("jpql", []).append((f"{p.relative_to(plan.root).as_posix()}:{txt.count(chr(10), 0, m.start()) + 1}", body))
        if "openjpa-orm" in txt or "http://openjpa.apache.org/ns/orm" in txt:
            plan.add("BLOCKER", "openjpa-orm-xml", p, 1, "orm.xml uses OpenJPA's extended orm schema")
    if p.name == "javax.persistence.spi.PersistenceProvider" and "openjpa" in txt:
        txt = "\n".join(l for l in txt.splitlines() if "openjpa" not in l) + "\n"
        plan.add("AUTO", "openjpa-provider", p, 1, "removed OpenJPA from the PersistenceProvider service file")
    if p.suffix in (".properties", ".yml", ".yaml", ".xml") and p.name != "pom.xml":
        for i, line in enumerate(txt.splitlines(), 1):
            for m in re.finditer(r"\b(openjpa\.[A-Za-z][\w.]*)", line):
                key = m.group(1)
                plan.add("RUNTIME", "openjpa-property", p, i, f"{key}: translated to Hibernate at runtime by the compat layer")
                if key in ("openjpa.LockManager",) and "pessimistic" in line.lower():
                    plan.add("BLOCKER", "openjpa-pessimistic", p, i, "openjpa.LockManager=pessimistic: every read locked rows in OpenJPA")
                if key == "openjpa.TransactionMode" and "managed" in line.lower():
                    plan.add("BLOCKER", "openjpa-jta", p, i, "openjpa.TransactionMode=managed (JTA): configure Hibernate JTA explicitly")
    return txt


# ======================================================================================
# planning
# ======================================================================================
def common_package(pkgs: List[str]) -> str:
    if not pkgs:
        return ""
    parts = [p.split(".") for p in pkgs]
    out = []
    for segs in zip(*parts):
        if len(set(segs)) == 1:
            out.append(segs[0])
        else:
            break
    return ".".join(out)


def build_plan(root: Path, compat_package: Optional[str] = None, compat_module: Optional[str] = None,
               enhancement: bool = True) -> Plan:
    root = root.resolve()
    plan = Plan(root)
    files: Dict[Path, Tuple[str, str]] = {p: read(p) for p in iter_files(root)}
    for p, (t, _) in files.items():
        plan.originals[p] = t
    proj = Project(root, files)
    cfg = proj.config_text
    opts = {
        "enhancement": enhancement,
        "chars_as_numbers": not re.search(r"StoreCharsAsNumbers\s*=\s*false", cfg, re.I),
        "inverse_manager": bool(re.search(r"openjpa\.InverseManager[^\n]{0,40}?\b(true|1)\b", cfg, re.I)),
    }

    # ---- modules, entities, apps
    java_files = {p: JavaFile(p, t) for p, (t, _) in files.items() if p.suffix == ".java"}
    entity_pkgs = []
    for p, jf in java_files.items():
        if "/src/test/" in p.as_posix():
            continue
        mod = proj.module_of(p)
        if ENTITY_RE.search(jf.masked) or re.search(r"@\s*(?:org\.apache\.openjpa\.persistence\.)?PersistenceCapable", jf.masked):
            entity_pkgs.append(jf.package())
            if mod:
                mod.entity_files.append(p)
        if re.search(r"@\s*(?:org\.springframework\.boot\.autoconfigure\.)?SpringBootApplication\b", jf.masked) and mod:
            typ = jf.primary_type()
            mod.app_classes.append((jf.package(), typ[1] if typ else "Application"))
    entity_mods = [m for m in proj.modules.values() if m.entity_files]
    app_mods = [m for m in proj.modules.values() if m.app_classes]
    if not proj.modules:
        plan.add("BLOCKER", "no-maven", root / "pom.xml", 1, "no pom.xml found (Gradle builds are not supported by the autopilot)")
        return plan

    # ---- compat module/package
    cmod = None
    if compat_module:
        cmod = proj.modules.get((root / compat_module).resolve())
    if cmod is None:
        needs = entity_mods + app_mods
        candidates = [m for m in entity_mods if all(proj.depends_on(x, m) for x in needs)]
        if not candidates and len(app_mods) == 1 and len(entity_mods) <= 1:
            candidates = app_mods
        if not candidates:
            candidates = [m for m in proj.modules.values() if all(proj.depends_on(x, m) for x in needs) and m.dir != root
                          or (len(proj.modules) == 1)]
        cmod = candidates[0] if candidates else None
    if cmod is None:
        plan.add("BLOCKER", "compat-module", root / "pom.xml", 1,
                 "no module that all entity/app modules depend on; pass --compat-module <dir>")
        return plan
    cpkg = compat_package or ((common_package(entity_pkgs) or (app_mods[0].app_classes[0][0] if app_mods else "app")) + ".openjpacompat")
    plan.state.update({"compatPackage": cpkg, "compatModule": cmod.dir.relative_to(root).as_posix() or ".",
                       "appModules": [{"module": m.dir.relative_to(root).as_posix() or ".", "package": m.app_classes[0][0]} for m in app_mods],
                       "enhancement": enhancement, "options": opts})

    # ---- global generator names
    generators: Dict[str, str] = {}
    for p, jf in java_files.items():
        for a in jf.annotations():
            if a.simple in ("SequenceGenerator", "TableGenerator", "GenericGenerator"):
                x = jf.arg(a, "name")
                if x:
                    generators[unq(x.value)] = a.simple

    # ---- Java
    for p, jf in java_files.items():
        before = jf.src
        if "openjpa" not in before.lower() and not ENTITY_RE.search(jf.masked) and "createQuery" not in before \
                and "@Query" not in before and "@NamedQuery" not in before and "OpenJpa" not in before \
                and "GeneratedValue" not in before and "Generator" not in before:
            continue  # package-info.java / mapped superclasses with generators are processed too
        JavaTransformer(plan, proj, p, jf, cpkg, opts, generators).run()
        if jf.src != before:
            files[p] = (jf.src, files[p][1])
            # vendor adapter/dialect copies of Spring 4 classes: delete them
        typ = jf.primary_type()
        if typ and typ[1] in ("OpenJpaVendorAdapter", "OpenJpaDialect") and "org.apache.openjpa" in plan.originals[p]:
            plan.deletions.add(p)
            plan.add("AUTO", "spring-vendor-adapter", p, 1, f"deleted project copy of Spring's {typ[1]} (replaced by Hibernate's)")

    # ---- id sources (global sequences): which classes draw from which database object
    sources: Dict[str, str] = {}
    users: Dict[str, List[str]] = {}
    for p, jf in java_files.items():
        for a in jf.annotations():
            if a.simple == "GenericGenerator":
                name = unq(jf.arg(a, "name").value) if jf.arg(a, "name") else None
                strat = unq(jf.arg(a, "strategy").value) if jf.arg(a, "strategy") else ""
                text = jf.src[a.start:a.end]
                seq = re.search(r'name\s*=\s*"sequence"\s*,\s*value\s*=\s*"([^"]+)"', text)
                tab = re.search(r'name\s*=\s*"table"\s*,\s*value\s*=\s*"([^"]+)"', text)
                pk = re.search(r'name\s*=\s*"pk-value"\s*,\s*value\s*=\s*"([^"]+)"', text)
                if strat.endswith("OpenJpaSystemGenerator"):
                    sources[name] = "OpenJPA system sequence (openjpa.Sequence)"
                elif strat.endswith("OpenJpaSequenceGenerator") and seq:
                    sources[name] = f"DB sequence {seq.group(1).upper()}"
                elif strat.endswith("OpenJpaTableGenerator") and tab:
                    sources[name] = f"table {tab.group(1).upper()} row {pk.group(1) if pk else '?'}"
    for p, jf in java_files.items():
        typ = jf.primary_type()
        for a in jf.annotations():
            if a.simple == "GeneratedValue" and jf.arg(a, "generator"):
                src_name = sources.get(unq(jf.arg(a, "generator").value))
                if src_name and typ:
                    users.setdefault(src_name, []).append(typ[1])
    plan.state["idSources"] = {k: sorted(set(v)) for k, v in users.items()}
    for src_name, classes in plan.state["idSources"].items():
        if len(classes) > 1:
            plan.add("RUNTIME", "id-shared-source", root / "pom.xml", 1,
                     f"{src_name} is shared by {len(classes)} classes ({', '.join(classes[:8])}{', ...' if len(classes) > 8 else ''}): one block "
                     "allocator per EntityManagerFactory, blocks never overlap with OpenJPA instances; OpenJpaMigrationTest checks the next id is "
                     "above the highest id of all of them")

    # ---- other text files
    for p, (txt, enc) in list(files.items()):
        if p.suffix == ".java":
            continue
        new = txt
        if p.name == "pom.xml":
            new = transform_pom(plan, proj, p, new, opts)
        new = transform_text(plan, p, new)
        if new != txt:
            files[p] = (new, enc)

    # ---- pom additions
    bom = proj.has_boot_bom
    hv = None if bom else HIB_VERSION
    for m in entity_mods:
        txt, enc = files[m.pom]
        if enhancement and "hibernate-enhance-maven-plugin" not in txt:
            version = "${hibernate.version}" if proj.has_boot_parent else HIB_VERSION
            assoc = "true" if opts["inverse_manager"] else "false"
            txt = add_plugin(txt, f"""<!-- OpenJPA -> Hibernate: build-time enhancement, like OpenJPA's enhancer (real classes instead of proxies) -->
<plugin>
    <groupId>org.hibernate.orm.tooling</groupId>
    <artifactId>hibernate-enhance-maven-plugin</artifactId>
    <version>{version}</version>
    <executions>
        <execution>
            <configuration>
                <failOnError>true</failOnError>
                <enableLazyInitialization>true</enableLazyInitialization>
                <enableDirtyTracking>false</enableDirtyTracking>
                <enableAssociationManagement>{assoc}</enableAssociationManagement>
            </configuration>
            <goals>
                <goal>enhance</goal>
            </goals>
        </execution>
    </executions>
</plugin>""")
            plan.add("AUTO", "pom-enhancement", m.pom, 1, "added Hibernate build-time enhancement" + (" (+ association management, was openjpa.InverseManager)" if opts["inverse_manager"] else ""))
        if "hibernate-core" not in strip_exclusions(txt) and "spring-boot-starter-data-jpa" not in txt:
            txt = add_dependency(txt, dep_xml("org.hibernate", "hibernate-core", hv))
            plan.add("AUTO", "pom-hibernate", m.pom, 1, "added hibernate-core")
        files[m.pom] = (txt, enc)
    # compat module needs
    txt, enc = files[cmod.pom]
    has_starter_jpa = "spring-boot-starter-data-jpa" in txt
    for g, a, v, opt in (("org.hibernate", "hibernate-core", hv, False),
                         ("org.springframework", "spring-orm", None if bom else "5.3.31", False),
                         ("org.springframework.boot", "spring-boot-autoconfigure", None if bom else "2.7.18", False),
                         ("com.fasterxml.jackson.datatype", "jackson-datatype-hibernate5", None if bom else JACKSON_VERSION, True)):
        if a in ("hibernate-core", "spring-orm") and has_starter_jpa:
            continue
        if a == "spring-boot-autoconfigure" and re.search(r"spring-boot-starter(-[\w-]+)?</artifactId>", txt):
            continue
        if a not in strip_exclusions(txt):
            txt = add_dependency(txt, dep_xml(g, a, v, optional=opt))
            plan.add("AUTO", "pom-compat", cmod.pom, 1, f"added {a} for the compat layer")
    files[cmod.pom] = (txt, enc)
    # apps: jackson module, test starter
    for m in app_mods:
        txt, enc = files[m.pom]
        web = any(x in "\n".join(t for (t, _) in [files[mm.pom] for mm in proj.modules.values()])
                  for x in ("spring-boot-starter-web", "webflux", "jersey", "jackson-databind"))
        if web and "jackson-datatype-hibernate5" not in txt and m is not cmod:
            txt = add_dependency(txt, dep_xml("com.fasterxml.jackson.datatype", "jackson-datatype-hibernate5", None if bom else JACKSON_VERSION))
            plan.add("AUTO", "pom-jackson", m.pom, 1, "added jackson-datatype-hibernate5 (serializes lazy state like OpenJPA)")
        if "spring-boot-starter-test" not in txt:
            txt = add_dependency(txt, dep_xml("org.springframework.boot", "spring-boot-starter-test", None if bom else "2.7.18", "test"))
            plan.add("AUTO", "pom-test", m.pom, 1, "added spring-boot-starter-test for the generated migration tests")
        files[m.pom] = (txt, enc)

    # ---- compat sources
    src_root = cmod.dir / "src" / "main" / "java" / Path(*cpkg.split("."))
    for f in sorted((COMPAT_SRC / "java" / "io" / "github" / "openjpacompat").rglob("*.java")):
        rel = f.relative_to(COMPAT_SRC / "java" / "io" / "github" / "openjpacompat")
        target = src_root / rel
        content = f.read_text(encoding="utf-8").replace(COMPAT_PKG, cpkg)
        files[target] = (content, "utf-8")
    res = cmod.dir / "src" / "main" / "resources" / "META-INF"
    for reg_file, line in (
            (res / "spring" / "org.springframework.boot.autoconfigure.AutoConfiguration.imports", f"{cpkg}.OpenJpaCompatAutoConfiguration"),
            (res / "services" / "org.hibernate.integrator.spi.Integrator", f"{cpkg}.OpenJpaSemantics")):
        cur = files.get(reg_file, (reg_file.read_text(encoding="utf-8") if reg_file.exists() else "", "utf-8"))[0]
        if line not in cur:
            files[reg_file] = ((cur.rstrip("\n") + "\n" if cur.strip() else "") + line + "\n", "utf-8")
    plan.add("AUTO", "compat-layer", src_root, 1, f"compat layer -> {cpkg} (module {plan.state['compatModule']}), registered as "
             "Spring Boot auto-configuration + Hibernate integrator (OpenJPA write semantics)")

    # ---- generated tests + extracted JPQL
    jpql = plan.state.pop("jpql", [])
    for m in app_mods:
        app_pkg = m.app_classes[0][0]
        tpkg = (app_pkg + "." if app_pkg else "") + "openjpamigration"
        tdir = m.dir / "src" / "test" / "java" / Path(*tpkg.split("."))
        for f in sorted(COMPAT_TEST.glob("*.java")):
            content = f.read_text(encoding="utf-8").replace(COMPAT_PKG + ".migrationtest", tpkg).replace(COMPAT_PKG, cpkg)
            files[tdir / f.name] = (content, "utf-8")
        tsv = "".join(f"{loc}\t{qtext.replace(chr(9), ' ').replace(chr(13), '').replace(chr(10), chr(92) + 'n')}\n" for loc, qtext in jpql)
        files[m.dir / "src" / "test" / "resources" / "openjpa-migration" / "jpql.tsv"] = (tsv, "utf-8")
        plan.add("AUTO", "migration-tests", tdir, 1, f"generated OpenJpaMigrationTest + snapshot test ({len(jpql)} JPQL strings to compile-check)")
    plan.state["jpqlCount"] = len(jpql)
    if not app_mods:
        plan.add("REVIEW", "migration-tests", root, 1, "no @SpringBootApplication found: migration tests not generated")

    # ---- result
    for p, (txt, enc) in files.items():
        if plan.originals.get(p) != txt:
            plan.changes[p] = (txt, enc)
    for p in plan.deletions:
        plan.changes.pop(p, None)
    plan.state["blockers"] = [a.__dict__ for a in plan.blockers]
    return plan


# ======================================================================================
# execution
# ======================================================================================
def git(root: Path, *args) -> Tuple[int, str]:
    try:
        r = subprocess.run(["git", *args], cwd=root, capture_output=True, text=True, timeout=120)
        return r.returncode, (r.stdout + r.stderr).strip()
    except (OSError, subprocess.TimeoutExpired) as e:
        return 1, str(e)


def write_plan(plan: Plan) -> Path:
    root = plan.root
    stamp = time.strftime("%Y%m%d-%H%M%S")
    state_dir = root / ".openjpa-migration"
    state_dir.mkdir(exist_ok=True)
    backup = state_dir / f"backup-{stamp}.zip"
    with zipfile.ZipFile(backup, "w", zipfile.ZIP_DEFLATED) as z:
        for p in list(plan.changes) + list(plan.deletions):
            if p.exists():
                z.write(p, p.relative_to(root).as_posix())
    for p, (txt, enc) in plan.changes.items():
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(txt.encode(enc))
    for p in plan.deletions:
        if p.exists():
            p.unlink()
    code, head = git(root, "rev-parse", "HEAD")
    state = dict(plan.state)
    state["baseCommit"] = head if code == 0 else None
    state["migratedAt"] = stamp
    state["backup"] = backup.relative_to(root).as_posix()
    (state_dir / "state.json").write_text(json.dumps(state, indent=2), encoding="utf-8")
    gi = state_dir / ".gitignore"
    gi.write_text("backup-*.zip\nworktree/\n", encoding="utf-8")
    return backup
