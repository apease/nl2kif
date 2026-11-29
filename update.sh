#!/usr/bin/env bash
# update.sh: apply the newest nl2kif.zip from ~/Downloads to your nl2kif clone,
# build it, and commit and push the changes to GitHub.
#
# Usage: ./update.sh [OPTIONS] [ZIP]
#   ZIP              the zip to apply (default: the newest ~/Downloads/nl2kif*.zip,
#                    including browser copies such as "nl2kif (3).zip")
#   -C DIR           the clone to update (default: $NL2KIF_REPO, else ~/workspace/nl2kif)
#   -m MESSAGE       the commit message; the version number is added at its end, as
#                    "MESSAGE (nl2kif 2026-11-29.2)" (default MESSAGE: the version's own
#                    description, such as "Claude, the frontier model, as the default
#                    simplifier", else "Update")
#   --no-push        commit, but don't push
#   --no-commit      only update the files and build (no commit, no push)
#   --test           also run the regression tests after building (./build.sh --test)
#   --force          go on even if the clone has uncommitted changes to files the zip replaces
#   -n, --dry-run    show what would change, and change nothing
#   -h, --help       this help
#
# Steps:
#   1. The clone is brought up to date with GitHub first (git pull --ff-only).
#   2. The zip is unpacked and its files are copied over the clone. The clone's .git,
#      build/ and generated files are kept, and so are files the zip doesn't have.
#   3. ./build.sh compiles the new code, and builds the grammar if it is missing. A
#      failed build stops here, before anything is committed, so start.sh uses the new
#      code only after it compiles.
#   4. Exactly the files that came from the zip are staged (git add), committed and
#      pushed. Your own untracked files, such as .kif output, are left alone.

set -euo pipefail
# The zip usually holds a new update.sh, which this script copies over itself. bash reads a
# script as it runs, so the rest of the run would come from the new file at the wrong place
# ("syntax error near unexpected token"). So the script runs from a copy of itself.
if [ -z "${NL2KIF_UPDATE_COPY:-}" ]; then
  NL2KIF_UPDATE_COPY="$(mktemp "${TMPDIR:-/tmp}/nl2kif-update-sh.XXXXXX")"
  cp "$0" "$NL2KIF_UPDATE_COPY"
  export NL2KIF_UPDATE_COPY
  exec bash "$NL2KIF_UPDATE_COPY" "$@"
fi
if [ -t 1 ]; then B=$'\e[1m' G=$'\e[32m' R=$'\e[31m' Y=$'\e[33m' N=$'\e[0m'; else B="" G="" R="" Y="" N=""; fi
step() { echo "${B}==> $*${N}"; }
ok()   { echo "    ${G}✓${N} $*"; }
info() { echo "    $*"; }
warn() { echo "    ${Y}warning:${N} $*" >&2; }
die()  { echo "${R}error:${N} $1" >&2; shift; for h in "$@"; do echo "  -> $h" >&2; done; exit 1; }
usage() { sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; }

REPO="${NL2KIF_REPO:-$HOME/workspace/nl2kif}"
DOWNLOADS="${DOWNLOADS:-$HOME/Downloads}"
ZIP="" MESSAGE="" PUSH=1 COMMIT=1 TEST=0 FORCE=0 DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    -C) [ $# -ge 2 ] || die "-C needs a directory"; REPO="$2"; shift ;;
    -m) [ $# -ge 2 ] || die "-m needs a message"; MESSAGE="$2"; shift ;;
    --no-push) PUSH=0 ;;
    --no-commit) COMMIT=0; PUSH=0 ;;
    --test) TEST=1 ;;
    --force) FORCE=1 ;;
    -n|--dry-run) DRY=1 ;;
    -h|--help) usage; exit 0 ;;
    -*) die "unknown option $1" "see ./update.sh --help" ;;
    *) ZIP="$1" ;;
  esac
  shift
done

for t in git unzip; do command -v "$t" >/dev/null 2>&1 || die "'$t' is not installed" "install it (e.g. sudo apt install $t)"; done

# ---------------------------------------------------------------- the zip
step "Finding the zip"
if [ -z "$ZIP" ]; then
  [ -d "$DOWNLOADS" ] || die "no Downloads folder at $DOWNLOADS" "give the zip's path: ./update.sh PATH/nl2kif.zip"
  ZIP="$(ls -t "$DOWNLOADS"/nl2kif*.zip 2>/dev/null | head -n 1 || true)"
  [ -n "$ZIP" ] || die "no nl2kif*.zip in $DOWNLOADS" "download nl2kif.zip first, or give its path: ./update.sh PATH/nl2kif.zip"
fi
[ -f "$ZIP" ] || die "no such file: $ZIP"
unzip -tq "$ZIP" >/dev/null 2>&1 || die "$ZIP is not a complete zip file" "download it again (the download may not have finished)"
ok "$ZIP ($(du -h "$ZIP" | cut -f1), downloaded $(date -r "$ZIP" '+%Y-%m-%d %H:%M'))"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/nl2kif-update.XXXXXX")"
trap 'rm -rf "$WORK"; rm -f "$NL2KIF_UPDATE_COPY"' EXIT
unzip -q "$ZIP" -d "$WORK"
# the zip holds an nl2kif/ folder (or the files directly)
SRC="$WORK"
if [ ! -f "$SRC/src/englishtokif/Main.java" ]; then
  SRC="$(dirname "$(dirname "$(dirname "$(find "$WORK" -path '*/src/englishtokif/Main.java' -print -quit)")")")"
fi
[ -f "$SRC/src/englishtokif/Main.java" ] || die "$ZIP does not contain nl2kif (no src/englishtokif/Main.java)"
VERSION="$(sed -n 's/.*static final String VERSION = "\([^"]*\)".*/\1/p' "$SRC/src/englishtokif/Main.java" | head -n 1)"
info "nl2kif ${VERSION:-(no version stamp)}"

# the zip's files, without generated ones and anything git ignores in the clone
(cd "$SRC" && find . -type f ! -path './build/*' ! -path './.git/*' ! -name 'status.html' ! -name 'selftest.html' \
               ! -name 'translation.log' ! -name 'nl2kif.zip' ! -name 'nl2kif.jar' ! -name '*.class' | sed 's|^\./||' | sort) > "$WORK/files"

# ---------------------------------------------------------------- the clone
step "Checking the clone $REPO"
[ -d "$REPO/.git" ] || die "$REPO is not a git clone" \
  "clone it first: git clone https://github.com/apease/nl2kif $REPO" "or give another with -C DIR (or NL2KIF_REPO=DIR)"
cd "$REPO"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[ "$BRANCH" != "HEAD" ] || die "the clone is not on a branch (detached HEAD)" "check out a branch first: git checkout main"
# uncommitted changes to files the zip would overwrite. No conflict: a file that is already as
# in the zip, or one that an earlier update copied and did not commit (it stopped, or the build
# failed): .git/nl2kif-update-copied lists the git hashes of the files it copied
COPIED_LIST="$REPO/.git/nl2kif-update-copied"
DIRTY=""
while IFS= read -r f; do
  [ -n "$f" ] || continue
  cmp -s "$SRC/$f" "$f" 2>/dev/null && continue
  if [ -f "$COPIED_LIST" ] && [ -f "$f" ] && grep -qxF "$(git hash-object -- "$f") $f" "$COPIED_LIST"; then continue; fi
  DIRTY="${DIRTY:+$DIRTY$'\n'}$f"
done <<< "$(git status --porcelain --untracked-files=no | sed 's/^...//' | grep -Fxf "$WORK/files" || true)"
if [ -n "$DIRTY" ] && [ "$FORCE" = 0 ] && [ "$DRY" = 0 ]; then
  echo "$DIRTY" | sed 's/^/      /' >&2
  die "the clone has uncommitted changes to files the zip replaces (above)" \
      "commit or stash them first (git stash), or run with --force to overwrite them"
fi
ok "branch $BRANCH${DIRTY:+ (uncommitted changes will be overwritten: --force)}"

if [ "$DRY" = 0 ] && git remote get-url origin >/dev/null 2>&1; then
  step "Bringing the clone up to date with $(git remote get-url origin)"
  if git pull --ff-only --quiet origin "$BRANCH" 2>"$WORK/pull.err"; then ok "up to date ($(git log -1 --format='%h %s' | cut -c1-60))"
  else
    sed 's/^/      /' "$WORK/pull.err" >&2
    die "git pull failed" "fix it in $REPO (git status; git pull), then run update.sh again"
  fi
fi

# ---------------------------------------------------------------- copy
step "Copying the zip's files into $REPO"
changed=() added=()
while IFS= read -r f; do
  if [ ! -e "$REPO/$f" ]; then added+=("$f")
  elif ! cmp -s "$SRC/$f" "$REPO/$f"; then changed+=("$f")
  elif [ -x "$SRC/$f" ] && [ ! -x "$REPO/$f" ]; then changed+=("$f")       # git tracks only the executable bit
  fi
done < "$WORK/files"
for f in ${changed[@]+"${changed[@]}"}; do info "changed: $f"; done
for f in ${added[@]+"${added[@]}"}; do info "new:     $f"; done
if [ ${#changed[@]} -eq 0 ] && [ ${#added[@]} -eq 0 ]; then ok "no files differ: the clone already has this version"; fi
if [ "$DRY" = 1 ]; then echo "${B}dry run:${N} nothing was changed"; exit 0; fi
for f in ${changed[@]+"${changed[@]}"} ${added[@]+"${added[@]}"}; do
  mkdir -p "$REPO/$(dirname "$f")"
  # a new file put in place with mv, so a program reading the old one (such as this
  # script's caller) keeps reading the old one; the clone's own permissions stay
  cp "$SRC/$f" "$REPO/$f.update-tmp"
  if [ -e "$REPO/$f" ]; then chmod --reference="$REPO/$f" "$REPO/$f.update-tmp" 2>/dev/null || true; fi
  if [ -x "$SRC/$f" ]; then chmod +x "$REPO/$f.update-tmp"; fi
  mv -f "$REPO/$f.update-tmp" "$REPO/$f"
done
for s in start.sh build.sh wiki2kif.sh update.sh; do [ -f "$REPO/$s" ] && chmod +x "$REPO/$s"; done
# note what was copied, until it is committed, so that a rerun after a stop is not refused
for f in ${changed[@]+"${changed[@]}"} ${added[@]+"${added[@]}"}; do
  echo "$(git hash-object -- "$REPO/$f") $f"
done >> "$COPIED_LIST"
ok "$(( ${#changed[@]} + ${#added[@]} )) files updated"

# ---------------------------------------------------------------- build
step "Building"
[ -x "$REPO/build.sh" ] || die "the clone has no build.sh" "the zip is older than build.sh; build with ./start.sh --setup-only"
BUILD_ARGS=()
[ "$TEST" = 1 ] && BUILD_ARGS+=(--test)
if ! "$REPO/build.sh" ${BUILD_ARGS[@]+"${BUILD_ARGS[@]}"} 2>&1 | sed 's/^/    /'; then
  die "the build failed, so nothing was committed or pushed" \
      "the new files are in $REPO: fix the problem and run ./build.sh, or go back with" \
      "git checkout -- . (and delete the zip's new files that git status lists as untracked)"
fi

# ---------------------------------------------------------------- commit and push
if [ "$COMMIT" = 0 ]; then echo "${B}done:${N} files updated and built (not committed)"; exit 0; fi
step "Committing"
# each file explicitly, so the user's own untracked files (.kif output, notes) are not swept in
while IFS= read -r f; do
  if [ -e "$f" ] && ! git check-ignore -q "$f"; then git add -- "$f"; fi
done < "$WORK/files"
if git diff --cached --quiet; then
  ok "nothing to commit: GitHub already has these files"
else
  git diff --cached --stat | tail -n 1 | sed 's/^/    /'
  # the version stamp is "NUMBER (DESCRIPTION)": the message first, the version number at its end
  VERSION_NUMBER="${VERSION%% *}"
  VERSION_TEXT=""
  case "$VERSION" in *"("*")"*) VERSION_TEXT="${VERSION#*(}"; VERSION_TEXT="${VERSION_TEXT%)*}" ;; esac
  SUBJECT="${MESSAGE:-${VERSION_TEXT:-Update}}"
  [ -n "$VERSION_NUMBER" ] && SUBJECT="$SUBJECT (nl2kif $VERSION_NUMBER)"
  git commit -q -m "$SUBJECT" -m "Applied from $(basename "$ZIP") with update.sh."
  ok "committed $(git log -1 --format='%h')"
fi
rm -f "$COPIED_LIST"                    # committed (or already there): nothing is pending
if [ "$PUSH" = 1 ]; then
  step "Pushing to $(git remote get-url origin 2>/dev/null || echo origin)"
  if [ -n "$(git log "origin/$BRANCH..$BRANCH" --oneline 2>/dev/null)" ] || ! git rev-parse -q --verify "origin/$BRANCH" >/dev/null; then
    git push -q origin "$BRANCH" || die "git push failed" "check your GitHub credentials (gh auth login, or an SSH key), then: cd $REPO && git push origin $BRANCH"
    ok "pushed $BRANCH"
  else
    ok "GitHub is already up to date"
  fi
fi
echo "${B}done:${N} $REPO has nl2kif ${VERSION:-?}; start.sh will use it"
