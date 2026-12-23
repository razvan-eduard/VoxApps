#!/usr/bin/env python3
"""Check that no list of plain values an app ships has an entry that the published copy lacks.

The two copies are alternatives, not layers: an install runs the copy it has fetched while that one
can be read and used, and the one in the APK otherwise. With repository updates turned off it runs
only the one in the APK. That is the design — one source in force, and a visible setting choosing
which.

What the design assumes, and this script enforces, is that the published copy is never *behind* the
shipped one. A term added to an app's assets alone reaches no install: each build of the app writes
them anew from remote-schemas/ (copyShippedSchemas in its build file), so the term is neither in the
APK nor in the copy an install fetches. It looks added until that build, which drops it silently.

So the rule is one-directional. Publishing more than you ship is how a term is added without a
release and stays allowed; shipping more than you publish is the mistake.

Only lists of plain values are compared: a field with a single value can be missing from the
published copy, or differ there, and pass.

    python3 scripts/check_schema_parity.py

Exit code is 1 if any shipped list has an entry its published twin lacks.
"""

from __future__ import annotations

import json
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PUBLISHED = ROOT / "remote-schemas"

# Only the manifest is legitimately shipped without a published twin: it describes the published
# files rather than being one of them.
NOT_PUBLISHED = {"manifest.json"}

# The fields that name an object within its list, in the order they are tried.
IDENTITY = ("id", "name", "category", "code", "pattern", "label")

problems: list[str] = []


def identity(value) -> str:
    """The name an object goes by within its list, or "" for a value that has none."""
    if isinstance(value, dict):
        for field in IDENTITY:
            if value.get(field):
                return f"{field}={value[field]}"
    return ""


def entries(value, path: str = "") -> dict[str, list]:
    """Every list of scalars in a document, keyed by where it sits.

    Comparing per list rather than per file is what makes the message useful — "banks is missing
    Pluxee" instead of "the files differ".

    An object in a list is placed by its identity, so its index in either copy does not matter.
    Those that share an identity, or have none, are numbered in their order.
    """
    found: dict[str, list] = {}
    if isinstance(value, dict):
        for key, child in value.items():
            found.update(entries(child, f"{path}.{key}" if path else key))
    elif isinstance(value, list) and all(not isinstance(x, (dict, list)) for x in value):
        found[path] = value
    elif isinstance(value, list):
        seen: Counter[str] = Counter()
        for child in value:
            name = identity(child)
            place = f"{name}#{seen[name]}" if seen[name] or not name else name
            seen[name] += 1
            found.update(entries(child, f"{path}[{place}]"))
    return found


# Core modules that ship their own copy of an app's schema, and which remote-schemas folder that
# copy is published under. core/docread's battery templates are byte-for-byte expenses' file — this
# mapping is what keeps a drift between the two copies from going unnoticed.
CORE_SCHEMA_FOLDERS = {
    "core/docread/src/main/assets/schemas": "expenses",
}


def app_name(app_dir: Path) -> str:
    """`vox-expenses/src/main/assets/schemas` -> `expenses`, the folder name used under remote-schemas."""
    rel = app_dir.relative_to(ROOT).as_posix() if app_dir.is_absolute() else app_dir.as_posix()
    if rel in CORE_SCHEMA_FOLDERS:
        return CORE_SCHEMA_FOLDERS[rel]
    for parent in app_dir.parents:
        if parent.name.startswith("vox-"):
            return parent.name[len("vox-"):]
    raise ValueError(f"not inside a vox-* module: {app_dir}")


def check(app_dir: Path) -> None:
    for shipped_file in sorted(app_dir.glob("*.json")):
        if shipped_file.name in NOT_PUBLISHED:
            continue
        published_file = PUBLISHED / app_name(app_dir) / shipped_file.name
        if not published_file.exists():
            problems.append(f"{shipped_file}: nothing published at {published_file}")
            continue
        shipped = entries(json.loads(shipped_file.read_text(encoding="utf-8")))
        published = entries(json.loads(published_file.read_text(encoding="utf-8")))
        for key, values in shipped.items():
            missing = [v for v in values if v not in published.get(key, [])]
            if missing:
                problems.append(
                    f"{published_file}: '{key}' is missing {missing} — present in {shipped_file}. "
                    "An install that has fetched will never see them."
                )


def main() -> int:
    app_dirs = sorted(ROOT.glob("vox-*/src/main/assets/schemas")) + [
        ROOT / folder for folder in CORE_SCHEMA_FOLDERS if (ROOT / folder).is_dir()
    ]
    if not app_dirs:
        print("No shipped schema folders found — nothing to check.")
        return 0
    for app_dir in app_dirs:
        check(app_dir)

    if problems:
        print("Published schemas are behind what an app ships:\n")
        for problem in problems:
            print(f"  - {problem}")
        print("\nAdd the missing entries to remote-schemas/ and re-sign: ./scripts/vox schemas sign")
        return 1

    print(f"✅ Every shipped schema entry is published ({len(app_dirs)} app(s) checked).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
