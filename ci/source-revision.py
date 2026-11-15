"""Resolve Git or git-archive provenance before packaging."""
import os
from pathlib import Path
import re
import subprocess


def revision(root, expected):
    if (root / ".git").exists():
        value = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    else:
        value = (root / ".git_archival.txt").read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[0-9a-f]{40}", value):
        raise ValueError("source_revision_missing")
    if expected and expected != value:
        raise ValueError("source_revision_mismatch")
    return value


if __name__ == "__main__":
    print(revision(Path(__file__).resolve().parent.parent, os.environ.get("SOURCE_SHA", "")))
