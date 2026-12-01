#!/bin/sh
# Deterministically embeds scripts/install-common.sh into standalone install.sh
# and install-desktop.sh. Supports --check for CI / boundary verification.
set -eu

check_mode=0
if [ "$#" -eq 1 ] && [ "$1" = "--check" ]; then
    check_mode=1
elif [ "$#" -ne 0 ]; then
    echo "Usage: $0 [--check]" >&2
    exit 2
fi

repo_root="$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)"

exec python3 - "${repo_root}" "${check_mode}" <<'PY'
import difflib
import os
import sys
from pathlib import Path

repo_root = Path(sys.argv[1])
check_mode = sys.argv[2] == "1"

common_path = repo_root / "scripts" / "install-common.sh"
common_text = common_path.read_text(encoding="utf-8")

src_begin = "# >>> BEGIN INSTALL COMMON\n"
src_end = "# <<< END INSTALL COMMON\n"

b_idx = common_text.find(src_begin)
e_idx = common_text.find(src_end)
if b_idx == -1 or e_idx == -1 or e_idx <= b_idx:
    sys.exit(f"Missing or malformed markers in {common_path}")
if common_text.count(src_begin) != 1 or common_text.count(src_end) != 1:
    sys.exit(f"Duplicate markers in {common_path}")

common_body = common_text[b_idx + len(src_begin) : e_idx]

dst_begin = "# >>> BEGIN GENERATED: scripts/install-common.sh (do not edit; run ./scripts/sync_install_scripts.sh)\n"
dst_end = "# <<< END GENERATED: scripts/install-common.sh\n"

targets = [
    repo_root / "install.sh",
    repo_root / "install-desktop.sh",
]

drift_found = False
for target in targets:
    original = target.read_text(encoding="utf-8")
    if original.count(dst_begin) != 1 or original.count(dst_end) != 1:
        sys.exit(f"Missing or duplicate generated block markers in {target}")
    start = original.index(dst_begin) + len(dst_begin)
    end = original.index(dst_end)
    if end < start:
        sys.exit(f"Invalid marker order in {target}")

    updated = original[:start] + common_body + original[end:]
    if updated != original:
        if check_mode:
            drift_found = True
            diff = "".join(
                difflib.unified_diff(
                    original.splitlines(keepends=True),
                    updated.splitlines(keepends=True),
                    fromfile=str(target.relative_to(repo_root)),
                    tofile=f"{target.relative_to(repo_root)} (expected)",
                )
            )
            sys.stderr.write(diff)
        else:
            mode = os.stat(target).st_mode
            target.write_text(updated, encoding="utf-8")
            os.chmod(target, mode)
            print(f"Synced {target.relative_to(repo_root)}")

if check_mode:
    if drift_found:
        sys.exit(
            "Install scripts are out of sync with scripts/install-common.sh. "
            "Run ./scripts/sync_install_scripts.sh"
        )
    print("Install scripts match scripts/install-common.sh")
PY
