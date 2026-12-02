#!/usr/bin/env python3
"""
OpenJPA -> Hibernate migration for Spring Boot 2.7 (Hibernate 5.6, javax.persistence) on DB2 LUW.

  scan     <project> [--jars DIR] [--report FILE]   dry run: everything migrate would do + what blocks
  migrate  <project> [--dry-run] [--upgrade g:a=v]  performs the migration (backup + state in .openjpa-migration/)
  verify   <project> [--require-baseline]           pipeline gate: exit 1 unless fully migrated
  compare  <project> [--base REF] [--mvn CMD]       reads every entity with OpenJPA (old commit) and Hibernate
                                                    (working tree) from the same database and diffs the values

No third-party Python packages. Needs git for compare and for the clean-tree check.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
import autopilot  # noqa: E402
from autopilot import Plan, build_plan, git, read, strip_exclusions, write_plan  # noqa: E402

SEVERITIES = ["BLOCKER", "REVIEW", "AUTO", "RUNTIME"]
SEV_DOC = {
    "BLOCKER": "Cannot be migrated automatically. migrate still runs, verify fails until resolved.",
    "REVIEW": "Migrated, but the equivalence is not exact. Covered by the generated tests.",
    "AUTO": "Rewritten automatically.",
    "RUNTIME": "Left as is; the compatibility layer handles it at runtime.",
}


# ======================================================================================
# state / options
# ======================================================================================
def load_state(root: Path) -> dict:
    p = root / ".openjpa-migration" / "state.json"
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def make_plan(root: Path, args) -> Plan:
    state = load_state(root)
    plan = build_plan(root,
                      compat_package=getattr(args, "compat_package", None) or state.get("compatPackage"),
                      compat_module=getattr(args, "compat_module", None) or (state.get("compatModule") if state.get("compatModule") not in (None, ".") else None),
                      enhancement=not getattr(args, "no_enhancement", False) and state.get("enhancement", True))
    upgrades = parse_upgrades(getattr(args, "upgrade", None) or [])
    if upgrades:
        apply_upgrades(plan, upgrades)
    return plan


def parse_upgrades(items: List[str]) -> Dict[Tuple[str, str], str]:
    out = {}
    for it in items:
        m = re.fullmatch(r"\s*([\w.\-]+):([\w.\-]+)=([\w.\-${}]+)\s*", it)
        if not m:
            raise SystemExit(f"--upgrade expects groupId:artifactId=version, got '{it}'")
        out[(m.group(1), m.group(2))] = m.group(3)
    return out


def apply_upgrades(plan: Plan, upgrades: Dict[Tuple[str, str], str]) -> None:
    """Sets the version of internal libraries (dependency, dependencyManagement or the property they use)."""
    poms = [p for p in autopilot.iter_files(plan.root) if p.name == "pom.xml"]
    texts = {p: plan.changes.get(p, read(p)) for p in poms}
    for (g, a), v in upgrades.items():
        found = False
        for p, (txt, enc) in list(texts.items()):
            def fix(m):
                nonlocal found
                block = m.group(0)
                if not re.search(r"<groupId>\s*" + re.escape(g) + r"\s*</groupId>", block) or \
                        not re.search(r"<artifactId>\s*" + re.escape(a) + r"\s*</artifactId>", block):
                    return block
                ver = re.search(r"<version>\s*([^<]+?)\s*</version>", strip_exclusions(block))
                if not ver:
                    return block
                found = True
                prop = re.fullmatch(r"\$\{([^}]+)\}", ver.group(1))
                if prop:
                    texts_props.append(prop.group(1))
                    return block
                return block.replace(ver.group(0), f"<version>{v}</version>", 1)
            texts_props: List[str] = []
            new = re.sub(r"<dependency>.*?</dependency>", fix, txt, flags=re.S)
            for prop in texts_props:
                for pp, (t2, e2) in list(texts.items()):
                    t3 = re.sub(r"(<" + re.escape(prop) + r">)[^<]*(</" + re.escape(prop) + r">)", r"\g<1>" + v + r"\g<2>", t2)
                    if t3 != t2:
                        texts[pp] = (t3, e2)
                        plan.changes[pp] = (t3, e2)
            if new != txt:
                texts[p] = (new, enc)
                plan.changes[p] = (new, enc)
        if found:
            plan.add("AUTO", "library-upgrade", plan.root / "pom.xml", 1, f"{g}:{a} -> {v}")
        else:
            plan.add("BLOCKER", "library-upgrade", plan.root / "pom.xml", 1, f"{g}:{a} with an explicit <version> not found in any pom")


# ======================================================================================
# jars (internal libraries)
# ======================================================================================
def scan_jars(jar_dir: Path, jar_filter: Optional[str]) -> List[dict]:
    rows = []
    rx = re.compile(jar_filter) if jar_filter else None
    for j in sorted(jar_dir.rglob("*.jar")):
        if rx and not rx.search(j.name) and not j.name.startswith("openjpa"):
            continue
        row = {"jar": j.name, "enhanced": 0, "openjpa_refs": 0, "entities": 0, "pxml_openjpa": False, "packages": set()}
        try:
            with zipfile.ZipFile(j) as z:
                for n in z.namelist():
                    if n == "META-INF/persistence.xml":
                        row["pxml_openjpa"] = b"openjpa" in z.read(n).lower()
                    if not n.endswith(".class"):
                        continue
                    data = z.read(n)
                    if b"org/apache/openjpa/enhance/PersistenceCapable" in data:
                        row["enhanced"] += 1
                    if b"org/apache/openjpa" in data:
                        row["openjpa_refs"] += 1
                    if b"Ljavax/persistence/Entity;" in data:
                        row["entities"] += 1
                        row["packages"].add(n.rsplit("/", 1)[0].replace("/", "."))
        except (zipfile.BadZipFile, OSError):
            continue
        if j.name.startswith("openjpa"):
            row["verdict"] = ("BLOCKER", "OpenJPA arrives transitively. `mvn dependency:tree -Dincludes=org.apache.openjpa` shows "
                                         "which library pulls it: upgrade it with --upgrade or add an <exclusion>.")
        elif row["enhanced"]:
            row["verdict"] = ("BLOCKER", "built with the OpenJPA enhancer (classes implement PersistenceCapable): cannot load without "
                                         "OpenJPA. Use its Hibernate-ready version: --upgrade group:artifact=version.")
        elif row["openjpa_refs"]:
            row["verdict"] = ("BLOCKER", "calls OpenJPA APIs. Use its Hibernate-ready version: --upgrade group:artifact=version.")
        elif row["pxml_openjpa"]:
            row["verdict"] = ("RUNTIME", "ships a persistence.xml with openjpa.* properties: translated at runtime.")
        elif row["entities"]:
            row["verdict"] = ("OK", "plain javax.persistence entities: work on Hibernate unchanged. Upgrade later, one library per change.")
        else:
            continue
        row["packages"] = sorted(row["packages"])
        rows.append(row)
    return rows


# ======================================================================================
# DB2 preflight SQL
# ======================================================================================
def preflight_sql(root: Path) -> str:
    seqs, autos = [], []
    for p in autopilot.iter_files(root):
        if p.suffix != ".java":
            continue
        src, _ = read(p)
        for m in re.finditer(r"@\s*(?:javax\.persistence\.)?SequenceGenerator\s*\(([^)]*)\)", src):
            name = re.search(r'sequenceName\s*=\s*"([^"]+)"', m.group(1)) or re.search(r'name\s*=\s*"([^"]+)"', m.group(1))
            alloc = re.search(r"allocationSize\s*=\s*(\d+)", m.group(1))
            seqs.append((name.group(1) if name else "?", alloc.group(1) if alloc else "50", p.name))
        if re.search(r"@\s*(?:javax\.persistence\.)?GeneratedValue\s*(\(\s*(strategy\s*=\s*(GenerationType\.)?AUTO\s*)?\))?(?!\s*\()", src) \
                and re.search(r"@\s*(?:javax\.persistence\.)?Entity\b", src):
            t = re.search(r'@\s*(?:javax\.persistence\.)?Table\s*\([^)]*?name\s*=\s*"([^"]+)"', src)
            cls = re.search(r"\bclass\s+(\w+)", src)
            autos.append(((t.group(1) if t else (cls.group(1) if cls else "?")).upper(), p.name))
    s = ["-- 1) OpenJPA sequence tables (the compat layer keeps using them)",
         "SELECT TABSCHEMA, TABNAME FROM SYSCAT.TABLES WHERE TABNAME LIKE 'OPENJPA%';",
         "SELECT * FROM OPENJPA_SEQUENCE_TABLE;",
         "",
         "-- 2) DB sequences: the compat generator uses the real INCREMENT as block size (never overlaps)",
         "SELECT SEQSCHEMA, SEQNAME, INCREMENT, CACHE, NEXTCACHEFIRSTVALUE FROM SYSCAT.SEQUENCES WHERE SEQTYPE = 'S' ORDER BY 1, 2;"]
    for name, alloc, f in seqs:
        s.append(f"--    {name:<40} allocationSize={alloc:<5} ({f})")
    s += ["", "-- 3) Identity columns", "SELECT TABSCHEMA, TABNAME, COLNAME, GENERATED FROM SYSCAT.COLUMNS WHERE IDENTITY = 'Y' ORDER BY 1, 2;"]
    if autos:
        s += ["", "-- 4) Ids from OpenJPA's system sequence must be below SEQUENCE_VALUE (OpenJpaMigrationTest checks this automatically)",
              "SELECT (SELECT SEQUENCE_VALUE FROM OPENJPA_SEQUENCE_TABLE WHERE ID = 0) AS SEQUENCE_VALUE, MAX(MAX_ID) AS MAX_ID FROM ("]
        s.append("\n  UNION ALL\n".join(f"  SELECT MAX(ID) AS MAX_ID FROM {t}  -- {f} (id column guessed)" for t, f in autos))
        s.append(") X;")
    return "\n".join(s)


# ======================================================================================
# scan / migrate / verify
# ======================================================================================
def summarize(plan: Plan) -> Dict[str, int]:
    return {s: sum(1 for a in plan.actions if a.severity == s) for s in SEVERITIES}


def cmd_scan(args) -> int:
    root = Path(args.project).resolve()
    plan = make_plan(root, args)
    jars = scan_jars(Path(args.jars), args.jar_filter) if args.jars else []
    c = summarize(plan)
    r = ["# OpenJPA -> Hibernate migration plan", "", f"Project: `{root}`", "",
         f"Compat layer: `{plan.state.get('compatPackage')}` in module `{plan.state.get('compatModule')}` | "
         f"files to change: **{len(plan.changes)}** | to delete: **{len(plan.deletions)}**", "",
         "| Severity | Count | Meaning |", "|---|---|---|"]
    r += [f"| {s} | {c[s]} | {SEV_DOC[s]} |" for s in SEVERITIES]
    if jars:
        r += ["", "## Dependency jars", "", "| Jar | Verdict | Enhanced | OpenJPA refs | @Entity | Note |", "|---|---|---|---|---|---|"]
        r += [f"| {x['jar']} | **{x['verdict'][0]}** | {x['enhanced']} | {x['openjpa_refs']} | {x['entities']} | {x['verdict'][1]} |" for x in jars]
    for s in SEVERITIES:
        items = [a for a in plan.actions if a.severity == s]
        if items:
            r += ["", f"## {s}", ""] + [f"- `{a.file}:{a.line}` **{a.rule}**: {a.message}" for a in items]
    r += ["", "## DB2 preflight SQL", "", "```sql", preflight_sql(root), "```", ""]
    Path(args.report).write_text("\n".join(r), encoding="utf-8")
    print(f"Report: {Path(args.report).resolve()}")
    for s in SEVERITIES:
        print(f"  {s:<8} {c[s]}")
    if jars:
        print(f"  jars     {sum(1 for x in jars if x['verdict'][0] == 'BLOCKER')} library(ies) must be upgraded")
    return 0


def cmd_migrate(args) -> int:
    root = Path(args.project).resolve()
    code, out = git(root, "status", "--porcelain")
    if code == 0 and out.strip() and not args.allow_dirty and not args.dry_run:
        print("The working tree has uncommitted changes. Commit or stash them first (or pass --allow-dirty).")
        return 3
    plan = make_plan(root, args)
    c = summarize(plan)
    for a in plan.actions:
        if a.severity in ("BLOCKER", "REVIEW") or args.verbose:
            print(f"{a.severity:8} {a.file}:{a.line}  {a.message}")
    print(f"\n{len(plan.changes)} file(s) to write, {len(plan.deletions)} to delete | " + " | ".join(f"{k} {v}" for k, v in c.items()))
    if args.dry_run:
        for p in sorted(plan.changes):
            print("  [dry-run] " + p.relative_to(root).as_posix())
        return 2 if plan.blockers else 0
    backup = write_plan(plan)
    print(f"Written. Backup of the original files: {backup.relative_to(root).as_posix()}")
    if plan.blockers:
        print(f"\n{len(plan.blockers)} BLOCKER(s) remain (listed above). `verify` fails until they are resolved.")
        return 2
    print("\nNext: build + run the tests (the generated OpenJpaMigrationTest runs against your test database),"
          "\nthen `compare` once for the OpenJPA-vs-Hibernate value comparison.")
    return 0


def verify_problems(root: Path, require_baseline: bool = False) -> List[str]:
    state = load_state(root)
    plan = build_plan(root, compat_package=state.get("compatPackage"),
                      compat_module=state.get("compatModule") if state.get("compatModule") not in (None, ".") else None,
                      enhancement=state.get("enhancement", True))
    problems = [f"BLOCKER {a.file}:{a.line}: {a.message}" for a in plan.blockers]
    problems += [f"{p.relative_to(root).as_posix()}: not migrated yet (run migrate)" for p in sorted(plan.changes)]
    problems += [f"{p.relative_to(root).as_posix()}: should be deleted (run migrate)" for p in sorted(plan.deletions)]
    for p in autopilot.iter_files(root):
        if p.name == "pom.xml":
            txt = strip_exclusions(read(p)[0])
            for i, line in enumerate(txt.splitlines(), 1):
                if "org.apache.openjpa" in line or "openjpa-maven-plugin" in line:
                    problems.append(f"{p.relative_to(root).as_posix()}:{i}: OpenJPA still in the build: {line.strip()}")
    if require_baseline:
        for app in state.get("appModules", []):
            base = root / app["module"] / "src" / "test" / "resources" / "openjpa-migration" / "baseline-snapshot-0.tsv"
            if not base.exists():
                problems.append(f"{base.relative_to(root).as_posix()}: missing OpenJPA baseline (run compare)")
    return problems


def cmd_verify(args) -> int:
    problems = verify_problems(Path(args.project).resolve(), args.require_baseline)
    if problems:
        print("OpenJPA migration NOT complete:\n  " + "\n  ".join(problems[:300]))
        print(f"\n{len(problems)} problem(s).")
        return 1
    print("verify: migration complete, nothing left to change.")
    return 0


# ======================================================================================
# compare
# ======================================================================================
def snapshot_diff(baseline: List[str], current: List[str]) -> List[str]:
    def index(lines):
        m = {}
        for l in lines:
            k, _, v = l.rpartition("\t")
            if k:
                m[k] = v
        return m
    a, b = index(baseline), index(current)
    out = []
    for k, before in sorted(a.items()):
        if before.startswith("ERROR") or before.startswith("SKIPPED"):
            continue
        now = b.get(k)
        if now != before:
            out.append(f"{k.replace(chr(9), ' | ')}: OpenJPA={before} Hibernate={now if now is not None else '<missing>'}")
    return out


def find_mvn(root: Path, explicit: Optional[str]) -> List[str]:
    if explicit:
        return explicit.split()
    for name in (("mvnw.cmd",) if os.name == "nt" else ()) + ("mvnw",):
        if (root / name).exists():
            return [str(root / name)]
    exe = shutil.which("mvn") or shutil.which("mvn.cmd")
    if not exe:
        raise SystemExit("Maven not found: pass --mvn \"path/to/mvn\"")
    return [exe]


def run_snapshot(dir_: Path, mvn: List[str], modules: List[str], extra: List[str]) -> int:
    cmd = mvn + ["-B", "-q"] + (["-pl", ",".join(modules), "-am"] if modules and modules != ["."] else []) + \
        ["test", "-Dtest=OpenJpaReadSnapshotTest", "-Dsurefire.failIfNoSpecifiedTests=false", "-DfailIfNoTests=false"] + extra
    print("  $ " + " ".join(cmd) + f"   (in {dir_})")
    return subprocess.run(cmd, cwd=dir_).returncode


def cmd_compare(args) -> int:
    root = Path(args.project).resolve()
    state = load_state(root)
    apps = state.get("appModules") or []
    if not apps:
        print("No migration state found: run migrate first.")
        return 2
    base = args.base or state.get("baseCommit")
    if not base:
        print("No base commit known: pass --base <commit of the OpenJPA version>.")
        return 2
    mvn = find_mvn(root, args.mvn)
    extra = args.mvn_args.split() if args.mvn_args else []
    wt = root / ".openjpa-migration" / "worktree"
    git(root, "worktree", "remove", "--force", str(wt))
    code, out = git(root, "worktree", "add", "--detach", str(wt), base)
    if code != 0:
        print(out)
        return 2
    try:
        tests = sorted(autopilot.COMPAT_TEST.glob("*.java"))
        for app in apps:
            pkg = (app["package"] + "." if app["package"] else "") + "openjpamigration"
            tdir = wt / app["module"] / "src" / "test" / "java" / Path(*pkg.split("."))
            tdir.mkdir(parents=True, exist_ok=True)
            for f in tests:
                if f.name in ("EntityReadSnapshot.java", "OpenJpaReadSnapshotTest.java"):
                    (tdir / f.name).write_text(f.read_text(encoding="utf-8").replace(autopilot.COMPAT_PKG + ".migrationtest", pkg), encoding="utf-8")
            pom = wt / app["module"] / "pom.xml"
            txt, enc = read(pom)
            if "spring-boot-starter-test" not in txt:
                pom.write_bytes(autopilot.add_dependency(txt, autopilot.dep_xml("org.springframework.boot", "spring-boot-starter-test", None, "test")).encode(enc))
        modules = [a["module"] for a in apps]
        print("1/2 OpenJPA snapshot (old version)")
        if run_snapshot(wt, mvn, modules, extra) != 0:
            print("The OpenJPA snapshot run failed (see Maven output above).")
            return 2
        print("2/2 Hibernate snapshot (working tree)")
        if run_snapshot(root, mvn, modules, extra) != 0:
            print("The Hibernate snapshot run failed (see Maven output above).")
            return 2
        report, total = ["# OpenJPA vs Hibernate read comparison", ""], 0
        for app in apps:
            outdir = wt / app["module"] / "target" / "openjpa-migration"
            resdir = root / app["module"] / "src" / "test" / "resources" / "openjpa-migration"
            resdir.mkdir(parents=True, exist_ok=True)
            for snap in sorted(outdir.glob("snapshot-openjpa-*.tsv")):
                i = snap.stem.rsplit("-", 1)[-1]
                shutil.copyfile(snap, resdir / f"baseline-snapshot-{i}.tsv")
                cur = root / app["module"] / "target" / "openjpa-migration" / f"snapshot-hibernate-{i}.tsv"
                before = snap.read_text(encoding="utf-8").splitlines()
                after = cur.read_text(encoding="utf-8").splitlines() if cur.exists() else []
                diffs = snapshot_diff(before, after)
                total += len(diffs)
                report += [f"## {app['module']} / persistence unit {i}: {len(before)} values compared, {len(diffs)} differ", ""]
                report += [f"- {d}" for d in diffs[:1000]] + [""]
        rp = root / ".openjpa-migration" / "compare-report.md"
        rp.write_text("\n".join(report), encoding="utf-8")
        print(f"\n{total} difference(s). Report: {rp}")
        print("Baseline stored in src/test/resources/openjpa-migration/ (commit it: OpenJpaMigrationTest re-checks it on every build).")
        return 1 if total else 0
    finally:
        git(root, "worktree", "remove", "--force", str(wt))


# ======================================================================================
def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    def common(p):
        p.add_argument("project")
        p.add_argument("--compat-package", help="package for the compatibility layer (default: <common entity package>.openjpacompat)")
        p.add_argument("--compat-module", help="module dir for the compatibility layer (default: module all others depend on)")
        p.add_argument("--no-enhancement", action="store_true", help="do not add Hibernate build-time enhancement")
        p.add_argument("--upgrade", action="append", metavar="GROUP:ARTIFACT=VERSION", help="set an internal library to its Hibernate-ready version")

    s = sub.add_parser("scan")
    common(s)
    s.add_argument("--report", default="openjpa-migration-report.md")
    s.add_argument("--jars", help="dir with dependency jars (mvn dependency:copy-dependencies -DoutputDirectory=target/deps)")
    s.add_argument("--jar-filter", help="regex on jar names, e.g. '^(acme|corp)-'")
    m = sub.add_parser("migrate", aliases=["apply"])
    common(m)
    m.add_argument("--dry-run", action="store_true")
    m.add_argument("--allow-dirty", action="store_true")
    m.add_argument("--verbose", "-v", action="store_true")
    v = sub.add_parser("verify")
    v.add_argument("project")
    v.add_argument("--require-baseline", action="store_true")
    c = sub.add_parser("compare")
    c.add_argument("project")
    c.add_argument("--base", help="commit of the OpenJPA version (default: recorded by migrate)")
    c.add_argument("--mvn", help="Maven command (default: mvnw or mvn)")
    c.add_argument("--mvn-args", help="extra Maven arguments, e.g. \"-Pdb2 -s settings.xml\"")
    args = ap.parse_args(argv)
    cmd = {"scan": cmd_scan, "migrate": cmd_migrate, "apply": cmd_migrate, "verify": cmd_verify, "compare": cmd_compare}[args.cmd]
    return cmd(args)


if __name__ == "__main__":
    sys.exit(main())
