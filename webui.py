#!/usr/bin/env python3
"""
Local web interface for the OpenJPA -> Hibernate migration.

    python webui.py                      # opens http://127.0.0.1:8765
    python webui.py --port 9000 --no-browser

Standard library only. Binds to 127.0.0.1, and every API call needs a per-start token embedded in the
page, so other websites cannot drive it. Files are written only by "Migrate", only after a preview,
and only if none of them changed since that preview.
"""
from __future__ import annotations

import argparse
import difflib
import hashlib
import json
import secrets
import sys
import threading
import traceback
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))
import autopilot  # noqa: E402
import migrate_openjpa as cli  # noqa: E402

UI_FILE = Path(__file__).resolve().parent / "webui" / "index.html"
TOKEN = secrets.token_urlsafe(24)
PLANS: dict = {}
LOCK = threading.Lock()


def project_root(body: dict) -> Path:
    raw = (body.get("project") or "").strip().strip('"')
    if not raw:
        raise ValueError("Enter the path of your project folder.")
    root = Path(raw).expanduser().resolve()
    if not root.is_dir():
        raise ValueError(f"Folder not found: {root}")
    return root


def rel(root: Path, p: Path) -> str:
    try:
        return p.relative_to(root).as_posix()
    except ValueError:
        return str(p)


def sha(text) -> str:
    return hashlib.sha256((text or "").encode("utf-8", errors="replace")).hexdigest()


def options(body: dict) -> SimpleNamespace:
    upgrades = [u.strip() for u in (body.get("upgrades") or "").replace(",", "\n").splitlines() if u.strip()]
    return SimpleNamespace(compat_package=(body.get("compatPackage") or "").strip() or None,
                           compat_module=(body.get("compatModule") or "").strip() or None,
                           no_enhancement=not body.get("enhancement", True), upgrade=upgrades)


def actions_json(plan) -> list:
    order = {s: i for i, s in enumerate(cli.SEVERITIES)}
    acts = sorted(plan.actions, key=lambda a: (order.get(a.severity, 9), a.file, a.line))
    return [{"severity": a.severity, "rule": a.rule, "file": a.file, "line": a.line, "message": a.message} for a in acts]


def api_scan(body: dict) -> dict:
    root = project_root(body)
    plan = cli.make_plan(root, options(body))
    jars = []
    if (body.get("jars") or "").strip():
        jar_dir = Path(body["jars"].strip().strip('"')).expanduser().resolve()
        if not jar_dir.is_dir():
            raise ValueError(f"Jar folder not found: {jar_dir}")
        for row in cli.scan_jars(jar_dir, (body.get("jarFilter") or "").strip() or None):
            jars.append({"jar": row["jar"], "verdict": row["verdict"][0], "note": row["verdict"][1], "enhanced": row["enhanced"],
                         "openjpaRefs": row["openjpa_refs"], "entities": row["entities"], "packages": row["packages"]})
    code, status = autopilot.git(root, "status", "--porcelain")
    return {
        "root": str(root),
        "actions": actions_json(plan),
        "counts": cli.summarize(plan),
        "severityDoc": cli.SEV_DOC,
        "state": {k: v for k, v in plan.state.items() if k != "blockers"},
        "changes": len(plan.changes), "deletions": len(plan.deletions),
        "git": "none" if code != 0 else ("dirty" if status.strip() else "clean"),
        "migrated": (root / ".openjpa-migration" / "state.json").exists(),
        "sql": cli.preflight_sql(root),
        "jars": jars,
    }


def api_snippet(body: dict) -> dict:
    root = project_root(body)
    p = (root / body.get("file", "")).resolve()
    if root not in p.parents or not p.is_file():
        raise ValueError("File outside the project.")
    lines = autopilot.read(p)[0].splitlines()
    line = int(body.get("line") or 1)
    start, end = max(1, line - 6), min(len(lines), line + 6)
    return {"start": start, "line": line, "lines": lines[start - 1:end]}


def api_plan(body: dict) -> dict:
    root = project_root(body)
    plan = cli.make_plan(root, options(body))
    files, originals = [], {}
    for p in sorted(set(plan.changes) | plan.deletions):
        old = autopilot.read(p)[0] if p.exists() else ""
        originals[str(p)] = sha(old) if p.exists() else None
        new = "" if p in plan.deletions else plan.changes[p][0]
        diff = "".join(difflib.unified_diff(old.splitlines(True), new.splitlines(True), "a/" + rel(root, p), "b/" + rel(root, p), n=3))
        files.append({"path": rel(root, p), "status": "deleted" if p in plan.deletions else ("new" if not p.exists() else "modified"),
                      "diff": diff if len(diff) < 150_000 else diff[:150_000] + "\n... (truncated)"})
    plan_id = secrets.token_urlsafe(12)
    with LOCK:
        PLANS.clear()
        PLANS[plan_id] = {"plan": plan, "originals": originals}
    return {"planId": plan_id, "files": files, "counts": cli.summarize(plan), "blockers": len(plan.blockers),
            "state": {k: v for k, v in plan.state.items() if k != "blockers"}}


def api_apply(body: dict) -> dict:
    with LOCK:
        entry = PLANS.pop(body.get("planId", ""), None)
    if not entry:
        raise ValueError("This preview has expired. Create a new preview first.")
    plan = entry["plan"]
    stale = [rel(plan.root, Path(p)) for p, h in entry["originals"].items()
             if (sha(autopilot.read(Path(p))[0]) if Path(p).exists() else None) != h]
    if stale:
        raise ValueError("These files changed after the preview, nothing was written: " + ", ".join(stale))
    backup = autopilot.write_plan(plan)
    return {"written": [rel(plan.root, p) for p in sorted(plan.changes)], "deleted": [rel(plan.root, p) for p in sorted(plan.deletions)],
            "backup": rel(plan.root, backup), "blockers": len(plan.blockers)}


def api_verify(body: dict) -> dict:
    return {"problems": cli.verify_problems(project_root(body), bool(body.get("requireBaseline")))}


ROUTES = {"/api/scan": api_scan, "/api/snippet": api_snippet, "/api/plan": api_plan, "/api/apply": api_apply, "/api/verify": api_verify}


class Handler(BaseHTTPRequestHandler):
    server_version = "openjpa-migration-ui"

    def log_message(self, fmt, *args):
        if args and "/api/" in str(args[0]):
            sys.stderr.write("  " + (fmt % args) + "\n")

    def _send(self, code: int, payload: bytes, ctype: str):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.end_headers()
        self.wfile.write(payload)

    def _json(self, code: int, obj) -> None:
        self._send(code, json.dumps(obj).encode("utf-8"), "application/json; charset=utf-8")

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            html = UI_FILE.read_text(encoding="utf-8").replace("__TOKEN__", TOKEN)
            self._send(200, html.encode("utf-8"), "text/html; charset=utf-8")
        else:
            self._send(404, b"not found", "text/plain")

    def do_POST(self):
        fn = ROUTES.get(self.path)
        if fn is None:
            return self._send(404, b"not found", "text/plain")
        host = (self.headers.get("Host") or "").split(":")[0]
        if self.headers.get("X-Token") != TOKEN or host not in ("127.0.0.1", "localhost"):
            return self._json(403, {"error": "forbidden"})
        try:
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length) or b"{}")
            self._json(200, fn(body))
        except (ValueError, SystemExit) as e:
            self._json(400, {"error": str(e)})
        except Exception as e:  # pragma: no cover
            traceback.print_exc()
            self._json(500, {"error": f"{type(e).__name__}: {e}"})


def main() -> int:
    ap = argparse.ArgumentParser(description="Web interface for the OpenJPA -> Hibernate migration")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--no-browser", action="store_true")
    args = ap.parse_args()
    httpd = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    url = f"http://127.0.0.1:{args.port}/"
    print(f"Migration UI running at {url}  (Ctrl+C to stop)")
    if not args.no_browser:
        threading.Timer(0.5, lambda: webbrowser.open(url)).start()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
