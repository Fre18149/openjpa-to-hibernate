"""
Small, dependency-free Java source model used by the autopilot:
masking of comments/literals, annotations with balanced arguments, annotation blocks,
class bodies, members (fields/methods/constructors), imports and string literals.
It is not a full parser, but every edit is position-based on masked code, so comments
and string contents can never be matched by accident.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import List, Optional, Tuple

IDENT = r"[A-Za-z_$][\w$]*"


def mask(src: str) -> Tuple[str, List[Tuple[int, int]]]:
    """Returns (masked, literal_spans). Comments and literal contents become spaces (newlines kept).
    literal_spans are (start, end) of every string literal incl. quotes (text blocks too)."""
    out = list(src)
    spans: List[Tuple[int, int]] = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            j = src.find("\n", i)
            j = n if j < 0 else j
            for k in range(i, j):
                out[k] = " "
            i = j
        elif c == "/" and i + 1 < n and src[i + 1] == "*":
            j = src.find("*/", i + 2)
            j = n if j < 0 else j + 2
            for k in range(i, j):
                if src[k] != "\n":
                    out[k] = " "
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            spans.append((i, j))
            for k in range(i, j):
                if src[k] != "\n":
                    out[k] = " "
            out[i] = '"'
            out[j - 1] = '"'
            i = j
        elif c == '"' or c == "'":
            j = i + 1
            while j < n and src[j] != c and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            j = min(j + 1, n)
            if c == '"':
                spans.append((i, j))
            for k in range(i + 1, j - 1):
                out[k] = " "
            i = j
        else:
            i += 1
    return "".join(out), spans


def match_close(masked: str, open_idx: int) -> int:
    pairs = {"(": ")", "{": "}", "[": "]"}
    depth = 0
    for i in range(open_idx, len(masked)):
        ch = masked[i]
        if ch in pairs:
            depth += 1
        elif ch in ")}]":
            depth -= 1
            if depth == 0:
                return i
    return len(masked) - 1


@dataclass
class Arg:
    key: str
    value: str
    start: int  # absolute span of the whole "key = value" part
    end: int
    vstart: int  # absolute span of the value
    vend: int


@dataclass
class Ann:
    start: int
    end: int  # exclusive
    name: str  # as written (maybe qualified)
    name_end: int
    open: Optional[int] = None
    close: Optional[int] = None
    top: bool = True

    @property
    def simple(self) -> str:
        return self.name.rsplit(".", 1)[-1]


@dataclass
class Member:
    kind: str  # field | method | ctor | other
    start: int  # start of declaration header (after annotations)
    end: int  # exclusive end of header (';' or '{' position)
    header: str
    name: str = ""
    type: str = ""
    params: str = ""
    anns: List[Ann] = field(default_factory=list)
    modifiers: List[str] = field(default_factory=list)
    has_init: bool = False


class JavaFile:
    def __init__(self, path, src: str):
        self.path = path
        self.src = src
        self.refresh()

    def refresh(self):
        self.masked, self.literals = mask(self.src)

    # ------------------------------------------------------------------ edits
    def apply(self, edits: List[Tuple[int, int, str]]) -> bool:
        if not edits:
            return False
        edits = sorted(set(edits), key=lambda e: (e[0], e[1]), reverse=True)
        last_start = None
        s = self.src
        for start, end, text in edits:
            if last_start is not None and end > last_start:
                continue  # overlapping edit, skip (caller re-runs passes)
            s = s[:start] + text + s[end:]
            last_start = start
        changed = s != self.src
        self.src = s
        self.refresh()
        return changed

    @property
    def nl(self) -> str:
        return "\r\n" if "\r\n" in self.src else "\n"

    def line_of(self, pos: int) -> int:
        return self.src.count("\n", 0, pos) + 1

    def indent_at(self, pos: int) -> str:
        ls = self.src.rfind("\n", 0, pos) + 1
        m = re.match(r"[ \t]*", self.src[ls:pos])
        return m.group(0) if m else ""

    def starts_line(self, pos: int) -> bool:
        ls = self.src.rfind("\n", 0, pos) + 1
        return self.src[ls:pos].strip() == ""

    # ------------------------------------------------------------------ imports
    def imports(self) -> List[Tuple[str, bool, int, int]]:
        """(name, static, start, end_incl_newline)"""
        out = []
        for m in re.finditer(r"^[ \t]*import\s+(static\s+)?([\w$.]+(?:\.\*)?)\s*;[ \t]*\r?\n?", self.masked, re.M):
            out.append((m.group(2), bool(m.group(1)), m.start(), m.end()))
        return out

    def has_import(self, name: str) -> bool:
        return any(i[0] == name for i in self.imports())

    def add_import(self, name: str):
        if self.has_import(name) or self.has_import(name.rsplit(".", 1)[0] + ".*") and not name.rsplit(".", 1)[0].endswith("openjpa"):
            return
        nl = self.nl
        imps = self.imports()
        if imps:
            pos = imps[-1][3]
            text = f"import {name};{nl}"
            if pos > 0 and self.src[pos - 1] not in "\r\n":
                text = nl + f"import {name};"
        else:
            m = re.search(r"^[ \t]*package\s+[\w.]+\s*;[ \t]*\r?\n?", self.masked, re.M)
            pos = m.end() if m else 0
            text = f"{nl}import {name};{nl}"
        self.apply([(pos, pos, text)])

    def remove_import(self, name: str):
        edits = [(s, e, "") for (n, _st, s, e) in self.imports() if n == name]
        self.apply(edits)

    def package(self) -> str:
        m = re.search(r"^\s*package\s+([\w.]+)\s*;", self.masked, re.M)
        return m.group(1) if m else ""

    # ------------------------------------------------------------------ annotations
    def annotations(self) -> List[Ann]:
        anns: List[Ann] = []
        for m in re.finditer(r"@\s*(" + IDENT + r"(?:\s*\.\s*" + IDENT + r")*)", self.masked):
            name = re.sub(r"\s+", "", m.group(1))
            if name == "interface":
                continue
            a = Ann(start=m.start(), end=m.end(), name=name, name_end=m.end())
            j = m.end()
            while j < len(self.masked) and self.masked[j] in " \t\r\n":
                j += 1
            if j < len(self.masked) and self.masked[j] == "(":
                a.open = j
                a.close = match_close(self.masked, j)
                a.end = a.close + 1
            anns.append(a)
        for a in anns:
            for b in anns:
                if b is not a and b.open is not None and b.open < a.start < b.close:
                    a.top = False
                    break
        return anns

    def args(self, a: Ann) -> List[Arg]:
        if a.open is None:
            return []
        out: List[Arg] = []
        body_start = a.open + 1
        depth = 0
        part_start = body_start
        pairs = "({["
        for i in range(body_start, a.close + 1):
            ch = self.masked[i] if i < a.close else ","
            if ch in pairs:
                depth += 1
            elif ch in ")}]":
                depth -= 1
            if (ch == "," and depth == 0) or i == a.close:
                part = self.src[part_start:i]
                mpart = self.masked[part_start:i]
                if part.strip():
                    eq = re.match(r"\s*(" + IDENT + r")\s*=(?!=)", mpart)
                    lead = len(part) - len(part.lstrip())
                    trail = len(part.rstrip())
                    if eq:
                        vs = part_start + eq.end()
                        vs += len(self.src[vs:part_start + trail]) - len(self.src[vs:part_start + trail].lstrip())
                        out.append(Arg(eq.group(1), self.src[vs:part_start + trail], part_start + lead, part_start + trail, vs, part_start + trail))
                    else:
                        out.append(Arg("value", part.strip(), part_start + lead, part_start + trail, part_start + lead, part_start + trail))
                part_start = i + 1
        return out

    def arg(self, a: Ann, key: str) -> Optional[Arg]:
        for x in self.args(a):
            if x.key == key:
                return x
        return None

    def blocks(self) -> List[List[Ann]]:
        """Runs of top-level annotations separated only by whitespace (= annotations of one declaration)."""
        tops = [a for a in self.annotations() if a.top]
        blocks: List[List[Ann]] = []
        for a in tops:
            if blocks and self.masked[blocks[-1][-1].end:a.start].strip() == "":
                blocks[-1].append(a)
            else:
                blocks.append([a])
        return blocks

    def decl_after(self, block: List[Ann]) -> Tuple[int, int, str]:
        """Declaration header following an annotation block: (start, end, text) up to ; { or = at depth 0."""
        i = block[-1].end
        n = len(self.masked)
        while i < n and self.masked[i] in " \t\r\n":
            i += 1
        start = i
        depth = 0
        while i < n:
            ch = self.masked[i]
            if ch in "(<[":
                depth += 1
            elif ch in ")>]":
                depth -= 1
            elif depth <= 0 and ch in ";{=":
                break
            i += 1
        return start, i, self.src[start:i]

    # ------------------------------------------------------------------ add/remove helpers
    def add_attr(self, a: Ann, text: str) -> Tuple[int, int, str]:
        if a.open is None:
            return (a.name_end, a.name_end, f"({text})")
        args = self.args(a)
        if not args:
            return (a.open + 1, a.open + 1, text)
        if len(args) == 1 and args[0].key == "value" and "=" not in self.masked[args[0].start:args[0].end]:
            # single unnamed value -> must become value = ...
            v = args[0]
            return (v.start, v.end, f"value = {v.value}, {text}")
        return (a.close, a.close, f", {text}")

    def insert_before_block(self, block: List[Ann], text: str) -> Tuple[int, int, str]:
        first = block[0]
        if self.starts_line(first.start):
            return (first.start, first.start, text + self.nl + self.indent_at(first.start))
        return (first.start, first.start, text + " ")

    def remove_ann(self, a: Ann) -> Tuple[int, int, str]:
        start, end = a.start, a.end
        ls = self.src.rfind("\n", 0, start) + 1
        le = self.src.find("\n", end)
        le = len(self.src) if le < 0 else le
        if self.src[ls:start].strip() == "" and self.src[end:le].strip() == "":
            return (ls, min(le + 1, len(self.src)), "")
        while end < len(self.src) and self.src[end] in " \t":
            end += 1
        return (start, end, "")

    # ------------------------------------------------------------------ classes / members
    def type_decls(self) -> List[Tuple[str, str, int, int, int]]:
        """(kind, name, decl_start, body_open, body_close) for every class/enum/interface (incl. nested)."""
        out = []
        for m in re.finditer(r"\b(class|interface|enum|record)\s+(" + IDENT + r")", self.masked):
            if m.group(1) == "interface" and self.masked[max(0, m.start() - 1)] == "@":
                continue
            j = m.end()
            depth = 0
            while j < len(self.masked):
                ch = self.masked[j]
                if ch == "<":
                    depth += 1
                elif ch == ">":
                    depth -= 1
                elif ch == "{" and depth <= 0:
                    break
                elif ch == ";" and depth <= 0:
                    j = -1
                    break
                j += 1
            if j <= 0 or j >= len(self.masked):
                continue
            out.append((m.group(1), m.group(2), m.start(), j, match_close(self.masked, j)))
        return out

    def primary_type(self):
        decls = self.type_decls()
        if not decls:
            return None
        decls.sort(key=lambda d: d[2])
        return decls[0]

    def members(self, body_open: int, body_close: int) -> List[Member]:
        """Members at depth 1 of a type body."""
        anns = [a for a in self.annotations() if a.top and body_open < a.start < body_close]
        ann_spans = [(a.start, a.end) for a in anns]
        out: List[Member] = []
        i = body_open + 1
        start = None
        cur_anns: List[Ann] = []
        while i < body_close:
            ch = self.masked[i]
            span = next((s for s in ann_spans if s[0] == i), None)
            if span:
                cur_anns.append(next(a for a in anns if a.start == i))
                i = span[1]
                continue
            if start is None and ch not in " \t\r\n;":
                start = i
            if ch == ";" and start is not None:
                out.append(self._member(start, i, cur_anns))
                start, cur_anns = None, []
            elif ch == ";":
                cur_anns = []
            elif ch == "{":
                close = match_close(self.masked, i)
                if start is not None:
                    out.append(self._member(start, i, cur_anns))
                start, cur_anns = None, []
                i = close + 1
                continue
            elif ch == "=" and start is not None and self.masked[i + 1] != "=":
                # field initializer: skip to ; at depth 0
                j = i + 1
                depth = 0
                while j < body_close:
                    c2 = self.masked[j]
                    if c2 in "({[":
                        depth += 1
                    elif c2 in ")}]":
                        depth -= 1
                    elif c2 == ";" and depth == 0:
                        break
                    j += 1
                m = self._member(start, i, cur_anns)
                m.has_init = True
                out.append(m)
                start, cur_anns = None, []
                i = j + 1
                continue
            i += 1
        return out

    def _member(self, start: int, end: int, anns: List[Ann]) -> Member:
        header = self.src[start:end]
        mh = self.masked[start:end]
        mods = re.findall(r"\b(public|protected|private|static|final|transient|abstract|synchronized|native|volatile|default)\b", mh)
        m = Member(kind="other", start=start, end=end, header=header, anns=list(anns), modifiers=mods)
        par = mh.find("(")
        if par >= 0:
            before = mh[:par].strip()
            name = re.findall(IDENT, before)
            m.name = name[-1] if name else ""
            close = match_close(mh, par)
            m.params = header[par + 1:close].strip()
            rest = re.sub(r"\b(public|protected|private|static|final|abstract|synchronized|native|default)\b", "", before)
            rest = re.sub(r"<[^>]*>\s*(?=" + IDENT + r"\s*$)", "", rest).strip()
            parts = rest.rsplit(None, 1)
            m.type = parts[0].strip() if len(parts) == 2 else ""
            m.kind = "method" if m.type else "ctor"
        else:
            stripped = re.sub(r"\b(public|protected|private|static|final|transient|volatile)\b", "", mh)
            mm = re.match(r"\s*(.*?)\s*(" + IDENT + r")\s*((?:\[\s*\])*)\s*$", stripped, re.S)
            if mm and mm.group(1).strip():
                m.kind = "field"
                m.name = mm.group(2)
                m.type = re.sub(r"\s+", " ", mm.group(1).strip()) + (mm.group(3) or "").replace(" ", "")
        return m

    # ------------------------------------------------------------------ literals
    @staticmethod
    def literal_value(lit: str) -> str:
        if lit.startswith('"""'):
            body = lit[3:-3]
            if body.startswith("\n") or body.startswith("\r\n"):
                body = body.split("\n", 1)[1] if "\n" in body else body
            lines = body.split("\n")
            ind = min((len(l) - len(l.lstrip()) for l in lines if l.strip()), default=0)
            return "\n".join(l[ind:] for l in lines).replace("\r", "")
        body = lit[1:-1]
        return (body.replace('\\"', '"').replace("\\n", "\n").replace("\\t", "\t").replace("\\'", "'").replace("\\\\", "\\"))

    def literals_in(self, start: int, end: int) -> List[Tuple[int, int]]:
        return [s for s in self.literals if start <= s[0] and s[1] <= end]

    def only_literals(self, start: int, end: int) -> bool:
        """True if the masked range contains only string literals, '+' and whitespace."""
        m = list(self.masked[start:end])
        for s, e in self.literals_in(start, end):
            for k in range(s - start, e - start):
                m[k] = " "
        return "".join(m).replace("+", "").strip() == ""
