"""Compare Lulu's permanent text and source markers without an Android build."""

import argparse
from collections import defaultdict
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]
DOCUMENT = "LOGIC_CONTRACTS.md"
SOURCE = "app/src/main"
# Only the implementation notes after the permanent rules are editable independently.
NOTES = re.compile(r"^## (?:实现核对入口（非契约条文）|已知实现冲突（待修复，不是例外）)$", re.M)
ROW = re.compile(r"^\| (L-\d{2}) \|", re.M)
REQUIRED_IDS = {f"L-{n:02d}" for n in range(1, 11)}
MARKER = re.compile(r"^(?://+|/\*+|\*)\s*@LOCKED-LOGIC\s+\[(L-\d{2})\](?=\s|$)")


def git(root, *args):
    return subprocess.check_output(
        ["git", *args], cwd=root, encoding="utf-8", stderr=subprocess.PIPE
    )


def commit(root, ref):
    return git(root, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}").strip()


def read(root, revision, path):
    if revision is None:
        return (root / path).read_text(encoding="utf-8")
    # The empty Git prefix reads the index (:path), not the working tree.
    return git(root, "show", f"{revision}:{path}")


def permanent(root, revision):
    text = NOTES.split(read(root, revision, DOCUMENT), maxsplit=1)[0].rstrip()
    ids = ROW.findall(text)
    if not REQUIRED_IDS.issubset(ids) or len(set(ids)) != len(ids):
        raise ValueError(f"{DOCUMENT}: missing or duplicate contract rows")
    return text, set(ids)


def marker_files(root, revision):
    if revision is None:
        scope = "--untracked"
    else:
        scope = revision or "--cached"
    try:
        files = git(root, "grep", "-Ilz", "-F", "-e", "@LOCKED-LOGIC", scope, "--", SOURCE)
    except subprocess.CalledProcessError as error:
        if error.returncode == 1 and not error.stderr:  # git grep found no matches
            return []
        raise
    prefix = f"{revision}:" if revision else ""
    return [p.removeprefix(prefix) for p in files.split("\0") if p]


def snapshot(root, revision, ids):
    """Keep path, marker text, order and the next code line, ignoring line numbers."""
    result = defaultdict(list)
    for path in marker_files(root, revision):
        lines = read(root, revision, path).splitlines()
        for number, raw in enumerate(lines, 1):
            if "@LOCKED-LOGIC" not in raw:
                continue
            label = raw.strip()
            match = MARKER.match(label)
            if not match or label.count("@LOCKED-LOGIC") != 1 or match[1] not in ids:
                raise ValueError(f"{path}:{number}: malformed or unknown @LOCKED-LOGIC")
            anchor = next(
                (line.strip() for line in lines[number:]
                 if line.strip() and not line.lstrip().startswith(("//", "/*", "*"))),
                None,
            )
            if not anchor:
                raise ValueError(f"{path}:{number}: {match[1]} has no following code")
            result[path].append((label, anchor, number))
    if not result:
        raise ValueError(f"{SOURCE}: no @LOCKED-LOGIC markers found")
    return result


def verify(root, base, head=None, staged=False):
    before = commit(root, base)
    after = commit(root, head) if head else None
    if staged:
        after = ""
    text, ids = permanent(root, before)
    if permanent(root, after)[0] != text:
        raise ValueError(f"{DOCUMENT}: permanent contract text changed, review authorization")
    old = snapshot(root, before, ids)
    new = snapshot(root, after, ids)
    for path, markers in old.items():
        # New references may be interleaved. All prior occurrences must survive in order.
        remaining = iter(new.get(path, ()))
        for label, anchor, number in markers:
            if not any((name, line) == (label, anchor) for name, line, _ in remaining):
                raise ValueError(
                    f"{path}:{number} (base): {MARKER.match(label)[1]} marker or following "
                    "code deleted, moved or changed"
                )
    return len(ids), sum(map(len, new.values())), len(new)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="HEAD", help="trusted baseline commit (default HEAD)")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--head", help="compare a commit instead of the working tree")
    target.add_argument("--staged", action="store_true", help="compare the Git index only")
    args = parser.parse_args()
    try:
        ids, markers, files = verify(ROOT, args.base, args.head, args.staged)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        print("Contract check failed:", getattr(error, "stderr", None) or error, file=sys.stderr)
        return 1
    print(f"Static check passed: {ids} contracts, {markers} markers in {files} files.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
