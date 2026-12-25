#!/usr/bin/env bash
# Turn a TailRemote release into a commit that merges cleanly into this fork.
#
#   git fetch https://github.com/LewisOrton/tailremote.git refs/tags/vX.Y.Z:refs/tailremote/vX.Y.Z
#   scripts/import-tailremote.sh refs/tailremote/vX.Y.Z <previous import commit>
#   git merge <the commit it prints>
#
# The commit holds the TailRemote tree with this fork's names, without the parts
# this fork does not carry. Its parents are the previous import and the TailRemote
# release itself, so git merges only what TailRemote changed since the last import
# and the TailRemote history stays reachable. Nothing is checked out or merged here.
#
# Find the previous import with: git log --grep='^Import TailRemote' --format='%h %s'
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || "$1" == -* ]]; then
  echo "usage: scripts/import-tailremote.sh <TailRemote ref> [previous import commit]" >&2
  exit 2
fi

# Not carried by this fork.
DROP=(
  linux tests/linux docs/assets docs/i18n
  .github/FUNDING.yml .github/ISSUE_TEMPLATE .github/PULL_REQUEST_TEMPLATE.md
  .github/workflows/build-windows.yml .github/workflows/close-prs.yml .github/workflows/release.yml
)
# Kept exactly as TailRemote has them. Remove an entry once this fork renames it.
RAW=(windows tests/windows tests/gui)

cd "$(git rev-parse --show-toplevel)"
upstream="$(git rev-parse --verify "$1^{commit}")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/tree" "$work/raw"
git archive "$upstream" | tar -x -C "$work/tree"

for path in "${DROP[@]}"; do rm -rf "${work:?}/tree/$path"; done
for path in "${RAW[@]}"; do
  [[ -e "$work/tree/$path" ]] || continue
  mkdir -p "$work/raw/$(dirname "$path")"
  mv "$work/tree/$path" "$work/raw/$path"
done

# Names in file contents. Addresses of the TailRemote project stay as they are,
# and so do the root documents, which credit TailRemote by name.
named="$work/named"
find "$work/tree" -mindepth 2 -type f -print0 | { xargs -0 grep -lIi --null -e tailremote || true; } > "$named"
xargs -0 perl -pi -e '
  s{https://tailremote\.com/SKILL\.md}{https://github.com/kstost/cokactail/blob/main/SKILL.md}g;
  s{com\.(?:reddawn\.)?tailremote(?=\.|\b)}{com.cokacdir.cokacremote}g;
  s{(?<!LewisOrton/)tailremote(?!\.com)}{cokacremote}g;
  s{TAILREMOTE}{COKACREMOTE}g;
  s{TailRemote}{CokacRemote}g;
' < "$named"
# Names in paths, deepest first.
find "$work/tree" -depth -iname '*tailremote*' -print0 | while IFS= read -r -d '' path; do
  name="$(basename "$path")"
  name="${name//com.reddawn.tailremote/com.cokacdir.cokacremote}"
  name="${name//TailRemote/CokacRemote}"
  mv "$path" "$(dirname "$path")/${name//tailremote/cokacremote}"
done

cp -R "$work/raw/." "$work/tree/"
export GIT_INDEX_FILE="$work/index"
git --work-tree="$work/tree" add -A -f .
tree="$(git write-tree)"
parents=()
[[ $# -lt 2 ]] || parents+=(-p "$(git rev-parse --verify "$2^{commit}")")
git commit-tree "$tree" "${parents[@]+"${parents[@]}"}" -p "$upstream" \
  -m "Import TailRemote ${1##*/} with this fork's names" \
  -m "Made by scripts/import-tailremote.sh from TailRemote commit $upstream."
