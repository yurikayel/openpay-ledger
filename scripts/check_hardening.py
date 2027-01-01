#!/usr/bin/env python3
"""Enforce Hardening v3.2 file and function non-comment line limits for backend Kotlin sources."""

from __future__ import annotations

import re
import sys
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

RULES = (
    ("backend/src/main", 350, 30),
    ("backend/src/test", 350, 45),
)

FUN_DECL_RE = re.compile(
    r"\bfun\s+(?:<[^>{}=]+>\s+)?(?:[A-Za-z0-9_?.,<>]+\.)?(`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)\s*\("
)


@dataclass(frozen=True)
class Violation:
    kind: str
    path: str
    symbol: str
    start_line: int
    end_line: int
    count: int
    limit: int


def mask_kotlin(source: str) -> str:
    """Replace comments, strings, and char literals with spaces while preserving newlines."""
    chars = list(source)
    n = len(chars)
    i = 0
    while i < n:
        c = chars[i]
        nxt = chars[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            i = _mask_line_comment(chars, i)
        elif c == "/" and nxt == "*":
            i = _mask_block_comment(chars, i)
        elif source.startswith('"""', i):
            i = _mask_raw_string(chars, source, i)
        elif c == '"':
            i = _mask_quoted(chars, i, '"')
        elif c == "'":
            i = _mask_quoted(chars, i, "'")
        else:
            i += 1
    return "".join(chars)


def _mask_line_comment(chars: list[str], start: int) -> int:
    i = start
    n = len(chars)
    while i < n and chars[i] != "\n":
        chars[i] = " "
        i += 1
    return i


def _mask_block_comment(chars: list[str], start: int) -> int:
    i = start
    n = len(chars)
    depth = 0
    while i < n:
        nxt = chars[i + 1] if i + 1 < n else ""
        if chars[i] == "/" and nxt == "*":
            chars[i] = " "
            chars[i + 1] = " "
            depth += 1
            i += 2
        elif chars[i] == "*" and nxt == "/":
            chars[i] = " "
            chars[i + 1] = " "
            depth -= 1
            i += 2
            if depth == 0:
                return i
        else:
            if chars[i] != "\n":
                chars[i] = " "
            i += 1
    return i


def _mask_raw_string(chars: list[str], source: str, start: int) -> int:
    i = start
    n = len(chars)
    for j in range(start, min(start + 3, n)):
        chars[j] = " "
    i += 3
    while i < n:
        if source.startswith('"""', i):
            for j in range(i, min(i + 3, n)):
                chars[j] = " "
            return i + 3
        if chars[i] != "\n":
            chars[i] = " "
        i += 1
    return i


def _mask_quoted(chars: list[str], start: int, quote: str) -> int:
    i = start
    n = len(chars)
    chars[i] = " "
    i += 1
    while i < n:
        c = chars[i]
        if c == "\\" and i + 1 < n:
            chars[i] = " "
            if chars[i + 1] != "\n":
                chars[i + 1] = " "
            i += 2
        elif c == quote:
            chars[i] = " "
            return i + 1
        else:
            if c != "\n":
                chars[i] = " "
            i += 1
    return i


def code_line_flags(source: str) -> list[bool]:
    """Return a boolean per 0-indexed line indicating non-comment, non-blank code."""
    masked_lines = mask_kotlin(source).splitlines()
    raw_lines = source.splitlines()
    flags: list[bool] = []
    for raw, masked in zip(raw_lines, masked_lines):
        stripped_raw = raw.strip()
        if not stripped_raw or stripped_raw.startswith(("//", "/*", "*", "*/")):
            flags.append(False)
            continue
        if masked.strip():
            flags.append(True)
        else:
            # Lines containing string literals (masked to spaces) still count as code.
            flags.append('"' in stripped_raw or "'" in stripped_raw)
    return flags


def find_matching_delim(masked: str, start: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    for idx in range(start, len(masked)):
        ch = masked[idx]
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return idx
    return -1


def find_function_spans(masked: str) -> list[tuple[str, int, int]]:
    spans: list[tuple[str, int, int]] = []
    for match in FUN_DECL_RE.finditer(masked):
        name = match.group(1).strip("`")
        close_paren = find_matching_delim(masked, match.end() - 1, "(", ")")
        if close_paren == -1:
            continue
        open_brace = _find_body_brace(masked, close_paren + 1)
        if open_brace == -1:
            continue
        close_brace = find_matching_delim(masked, open_brace, "{", "}")
        if close_brace == -1:
            continue
        start_line = masked.count("\n", 0, match.start()) + 1
        end_line = masked.count("\n", 0, close_brace) + 1
        spans.append((name, start_line, end_line))
    return spans


def _find_body_brace(masked: str, pos: int) -> int:
    n = len(masked)
    i = pos
    saw_newline = False
    while i < n:
        ch = masked[i]
        if ch == "\n":
            saw_newline = True
            i += 1
        elif ch.isspace():
            i += 1
        elif ch == "{":
            return i
        elif ch == "=":
            return _find_expr_block_brace(masked, i + 1)
        elif ch in (";", "}"):
            return -1
        elif ch == ":":
            i = _skip_return_type(masked, i + 1)
            saw_newline = False
        elif masked.startswith("where", i) and (i + 5 == n or not masked[i + 5].isalnum()):
            i = _skip_where_clause(masked, i + 5)
            saw_newline = False
        elif saw_newline:
            return -1
        else:
            return -1
    return -1


def _find_expr_block_brace(masked: str, pos: int) -> int:
    n = len(masked)
    i = pos
    while i < n and masked[i] in (" ", "\t", "\r"):
        i += 1
    if i < n and masked[i] == "\n":
        i += 1
        while i < n and masked[i] in (" ", "\t", "\r"):
            i += 1
    while i < n:
        ch = masked[i]
        if ch == "{":
            return i
        if ch in (";", "}", "\n"):
            return -1
        if ch == "(":
            end = find_matching_delim(masked, i, "(", ")")
            if end == -1:
                return -1
            i = end + 1
            continue
        i += 1
    return -1


def _skip_return_type(masked: str, pos: int) -> int:
    n = len(masked)
    i = pos
    angle = 0
    paren = 0
    while i < n:
        ch = masked[i]
        if ch == "<":
            angle += 1
        elif ch == ">":
            angle = max(0, angle - 1)
        elif ch == "(":
            paren += 1
        elif ch == ")":
            paren = max(0, paren - 1)
        elif angle == 0 and paren == 0:
            if ch in ("{", "=", ";", "}", "\n"):
                return i
            if masked.startswith("where", i) and (i + 5 == n or not masked[i + 5].isalnum()):
                return i
        i += 1
    return i


def _skip_where_clause(masked: str, pos: int) -> int:
    n = len(masked)
    i = pos
    while i < n:
        ch = masked[i]
        if ch in ("{", "=", ";", "}"):
            return i
        i += 1
    return i


def scan_file(path: Path, rel_path: str, file_limit: int, fn_limit: int) -> tuple[list[Violation], int]:
    source = path.read_text(encoding="utf-8")
    flags = code_line_flags(source)
    violations: list[Violation] = []
    file_count = sum(flags)
    if file_count > file_limit:
        violations.append(Violation("FILE", rel_path, path.name, 1, len(flags), file_count, file_limit))
    masked = mask_kotlin(source)
    spans = find_function_spans(masked)
    for name, start_line, end_line in spans:
        fn_count = sum(flags[start_line - 1 : end_line])
        if fn_count > fn_limit:
            violations.append(Violation("FN", rel_path, name, start_line, end_line, fn_count, fn_limit))
    return violations, len(spans)


def main() -> int:
    all_violations: list[Violation] = []
    summary: list[str] = []
    for rel_dir, file_limit, fn_limit in RULES:
        target = ROOT / rel_dir
        files = sorted(target.rglob("*.kt"))
        fn_total = 0
        file_viols = 0
        fn_viols = 0
        for kt_file in files:
            rel = kt_file.relative_to(ROOT).as_posix()
            viols, fn_count = scan_file(kt_file, rel, file_limit, fn_limit)
            fn_total += fn_count
            for v in viols:
                if v.kind == "FILE":
                    file_viols += 1
                else:
                    fn_viols += 1
            all_violations.extend(viols)
        summary.append(
            f"{rel_dir}: {len(files)} files ({file_viols} > {file_limit}), "
            f"{fn_total} functions ({fn_viols} > {fn_limit})"
        )

    for line in summary:
        print(line)
    if all_violations:
        print("\nHardening v3.2 violations:")
        for v in all_violations:
            loc = f"{v.path}:{v.start_line}-{v.end_line}"
            print(f"  [{v.kind}] {loc} {v.symbol}: {v.count} > {v.limit}")
        return 1
    print("OK: 0 Hardening v3.2 violations.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
