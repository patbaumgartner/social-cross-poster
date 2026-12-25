#!/usr/bin/env python3
"""Repository documentation consistency checker.

Validates the Markdown documentation tree:

1. Every relative link in a ``*.md`` file resolves to an existing file.
2. Every in-file anchor (``#section``) of a relative Markdown link exists.

Exit code 0 means the documentation is consistent; 1 lists every problem found.
Used by ``.githooks/pre-commit`` and the ``docs`` job in ``.github/workflows/ci.yml``.
"""

from __future__ import annotations

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

LINK_RE = re.compile(r"\[[^\]]*\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")
HEADING_RE = re.compile(r"^#{1,6}\s+(.*?)\s*$", re.M)


def slugify(heading: str) -> str:
    """GitHub-style anchor slug for a Markdown heading."""
    slug = heading.lower().strip()
    slug = re.sub(r"[^\w\s-]", "", slug, flags=re.UNICODE)
    return slug.replace(" ", "-")


def markdown_files() -> list[str]:
    files = []
    skip_dirs = {".git", "node_modules"}
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in skip_dirs and not d.startswith(".")]
        for name in filenames:
            if name.endswith(".md"):
                files.append(os.path.relpath(os.path.join(dirpath, name), ROOT))
    return sorted(files)


def main() -> int:
    problems: list[str] = []
    files = markdown_files()

    for rel in files:
        path = os.path.join(ROOT, rel)
        with open(path, encoding="utf-8") as fh:
            text = fh.read()

        for match in LINK_RE.finditer(text):
            target = match.group(1)
            if target.startswith(("http://", "https://", "mailto:", "#")):
                continue
            link_path, _, anchor = target.partition("#")
            if link_path:
                resolved = os.path.normpath(os.path.join(os.path.dirname(path), link_path))
                if not os.path.exists(resolved):
                    problems.append(f"BROKEN LINK  {rel} -> {target}")
                    continue
                if anchor and link_path.endswith(".md"):
                    with open(resolved, encoding="utf-8") as fh:
                        heads = {slugify(h) for h in HEADING_RE.findall(fh.read())}
                    if anchor not in heads:
                        problems.append(f"BROKEN ANCHOR {rel} -> {target}")

    if problems:
        print(f"check-docs: {len(problems)} problem(s) found:")
        for problem in problems:
            print(f"  {problem}")
        return 1

    print(f"check-docs: OK — {len(files)} Markdown files, all links/anchors resolve")
    return 0


if __name__ == "__main__":
    sys.exit(main())
